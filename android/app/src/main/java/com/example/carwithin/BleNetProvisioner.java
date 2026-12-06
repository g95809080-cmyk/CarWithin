package com.example.carwithin;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;

/**
 * EasyConn BLE-Net first-time provisioning.
 *
 * <p>The dashboard QR only carries the BLE MAC. The phone connects to that GATT service, sends
 * a small client-info frame, then asks the dashboard to build a network. The dashboard replies
 * with the actual WLAN-direct MAC/SSID, which can then be handed to {@link P2pController}.</p>
 */
@SuppressLint("MissingPermission")
public final class BleNetProvisioner {
    public interface Listener {
        void onLog(String message);
        void onReady(BleProtocolCodec.CarNetDevice device);
        void onPhoneHotspotRequired();
        void onCarNetInfo(BleProtocolCodec.CarNetInfo info);
        void onError(String message);
    }

    private static final UUID SERVICE_PRIMARY = UUID.fromString("0000b360-d6d8-c7ec-bdf0-eab1bfc6bcbc");
    private static final UUID SERVICE_FFF0 = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb");
    private static final UUID SERVICE_6967 = UUID.fromString("00006967-0000-1000-8000-00805f9b34fb");
    private static final UUID CHARACTERISTIC_V1 = UUID.fromString("0000b362-d6d8-c7ec-bdf0-eab1bfc6bcbc");
    private static final UUID CHARACTERISTIC_V2_NOTIFY = UUID.fromString("0000b364-d6d8-c7ec-bdf0-eab1bfc6bcbc");
    private static final UUID CHARACTERISTIC_V2_WRITE = UUID.fromString("0000b363-d6d8-c7ec-bdf0-eab1bfc6bcbc");
    private static final UUID CHARACTERISTIC_V3 = UUID.fromString("0000b364-d6d8-c7ec-bdf0-eab1bfc6bcbc");
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private static final List<UUID> SERVICE_CANDIDATES = List.of(
            SERVICE_PRIMARY, SERVICE_FFF0, SERVICE_6967
    );

    private static final long TOTAL_TIMEOUT_MS = 45_000L;
    private static final long SERVICE_TIMEOUT_MS = 15_000L;
    private static final long HANDSHAKE_FALLBACK_MS = 4_500L;
    private static final long WRITE_TIMEOUT_MS = 5_000L;
    private static final long MTU_TIMEOUT_MS = 1_500L;
    private static final long DESCRIPTOR_WRITE_FALLBACK_MS = 2_500L;
    private static final long NOTIFICATION_TIMEOUT_MS = 15_000L;
    private static final long RESPONSE_TIMEOUT_MS = 12_000L;
    private static final long SETUP_WRITE_FALLBACK_MS = 3_000L;
    private static final long CLOCK_HANDOFF_MS = 1_800L;
    private static final long CLOCK_WRITE_GRACE_MS = 400L;
    private static final long EXIT_CLOCK_INTERVAL_MS = 2_000L;
    private static final long EXIT_CLOCK_WINDOW_MS = 6_000L;
    private static final long EXIT_CLOCK_WRITE_TIMEOUT_MS = 1_000L;

    private final Context context;
    private final String mac;
    private final Listener listener;
    private final boolean syncInstrumentClock;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final BleProtocolCodec.Parser parser = new BleProtocolCodec.Parser();
    private final ArrayDeque<QueuedWrite> writeQueue = new ArrayDeque<>();

    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic notifyCharacteristic;
    private BluetoothGattCharacteristic writeCharacteristic;
    private boolean notifyIndicates;
    private int mtu = 23;
    private int writeGeneration;
    private int writeBusyRetries;
    private boolean writeInFlight;
    private QueuedWrite activeWrite;
    private boolean gattCallbacksUnreliable;
    private boolean descriptorWriteStarted;
    private int descriptorWriteAttempts;
    private boolean notificationDataSeen;
    private boolean notificationsAssumed;
    private byte[] lastNotificationValue;
    private long lastNotificationAt;
    private boolean notificationsEnabled;
    private boolean phoneInfoSent;
    private boolean buildRequestSent;
    private int buildRequestRetries;
    private boolean phoneHotspotRequested;
    private boolean phoneHotspotProvided;
    private boolean started;
    private boolean ready;
    private boolean finished;
    private boolean binaryClockRequested;
    private boolean textClockRequested;
    private boolean clockLinkRetained;
    private boolean exitClockActive;
    private long lastBinaryClockRequest = -EXIT_CLOCK_INTERVAL_MS;
    private long lastTextClockRequest = -EXIT_CLOCK_INTERVAL_MS;
    private Runnable networkHandoff;

    private final Runnable totalTimeout = () -> fail("蓝牙配网超时，请确认仪表通电并靠近手机后重试");
    private final Runnable serviceTimeout = () -> fail("蓝牙服务发现超时，请确认仪表蓝牙已开启");
    private final Runnable mtuTimeout = () -> {
        if (finished || notificationsEnabled) return;
        log("未收到 MTU 回调，继续订阅通知");
        beginNotificationSetup();
    };
    private final Runnable notificationTimeout = () ->
            fail("等待仪表蓝牙通知订阅超时，请重启仪表蓝牙后重试");
    private final Runnable descriptorWriteFallback = () -> {
        if (finished || notificationsEnabled) return;
        log("未收到 CCCD 写入回调，按已订阅继续（兼容部分系统蓝牙实现）");
        gattCallbacksUnreliable = true;
        descriptorWriteStarted = false;
        notificationsAssumed = true;
        onNotificationsReady();
    };
    private final Runnable responseTimeout = () -> {
        if (finished || notificationDataSeen) return;
        fail("仪表蓝牙已连接，但没有收到通知数据；请重启仪表蓝牙或换一台手机重试");
    };
    private final Runnable handshakeFallback = () -> {
        if (finished || buildRequestSent) return;
        log("未收到 0x30 握手响应，继续发送建网请求");
        sendBuildNetRequest();
    };

    public BleNetProvisioner(Context context, String mac, Listener listener, boolean syncInstrumentClock) {
        this.context = context.getApplicationContext();
        this.mac = mac == null ? "" : mac.trim().toLowerCase(Locale.ROOT);
        this.listener = listener;
        this.syncInstrumentClock = syncInstrumentClock;
    }

    public void start() {
        if (started) return;
        started = true;
        if (!AppPermissions.hasBle(context)) {
            fail("请先授予附近设备权限，再通过蓝牙连接仪表");
            return;
        }

        BluetoothManager manager = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null) {
            fail("此手机不支持蓝牙 LE");
            return;
        }
        if (!adapter.isEnabled()) {
            fail("请先打开手机蓝牙，再连接仪表");
            return;
        }
        if (!mac.matches("(?:[0-9a-f]{2}:){5}[0-9a-f]{2}")) {
            fail("二维码中的蓝牙地址无效：" + mac + "（长度 " + mac.length() + "）");
            return;
        }

        final BluetoothDevice device;
        try {
            device = adapter.getRemoteDevice(mac.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException error) {
            fail("系统无法解析蓝牙地址 " + mac + "：" + safeMessage(error));
            return;
        }

        log("正在通过蓝牙连接仪表 " + mac + "…");
        main.postDelayed(totalTimeout, TOTAL_TIMEOUT_MS);
        try {
            gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
        } catch (RuntimeException error) {
            fail("无法发起蓝牙连接：" + safeMessage(error));
            return;
        }
        if (gatt == null) {
            fail("蓝牙连接没有建立，请确认仪表已通电");
        }
    }

    public void close() {
        finished = true;
        networkHandoff = null;
        stopPendingWork();
        closeGatt();
    }

    boolean hasClockLink() {
        return clockLinkRetained && !finished && gatt != null;
    }

    void refreshInstrumentClock() {
        if (hasClockLink()) sendInstrumentClock(BleProtocolCodec.COMMAND_SYNC_TIME);
    }

    void finishClockAfterDisconnect(Runnable onDone) {
        if (!hasClockLink()) {
            onDone.run();
            return;
        }
        exitClockActive = true;
        if (writeInFlight) limitActiveClockWrite();
        log("仪表投屏已退出，保留蓝牙校时 6 秒");
        main.postDelayed(this::refreshInstrumentClock, 500L);
        main.postDelayed(this::refreshInstrumentClock, 500L + EXIT_CLOCK_INTERVAL_MS);
        main.postDelayed(this::refreshInstrumentClock, 500L + 2 * EXIT_CLOCK_INTERVAL_MS);
        main.postDelayed(() -> {
            close();
            onDone.run();
        }, EXIT_CLOCK_WINDOW_MS);
    }

    private void limitActiveClockWrite() {
        int generation = writeGeneration;
        main.postDelayed(() -> handleWriteTimeout(generation), EXIT_CLOCK_WRITE_TIMEOUT_MS);
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            main.post(() -> handleConnectionState(status, newState));
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            main.post(() -> handleServicesDiscovered(status));
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
            main.post(() -> handleDescriptorWrite(descriptor, status));
        }

        @Override
        public void onMtuChanged(BluetoothGatt gatt, int mtu, int status) {
            main.post(() -> {
                if (finished) return;
                main.removeCallbacks(mtuTimeout);
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    BleNetProvisioner.this.mtu = Math.max(23, mtu);
                    log("蓝牙 MTU 已协商为 " + BleNetProvisioner.this.mtu);
                } else {
                    log("蓝牙 MTU 协商失败（status=" + status + "），继续使用 " + BleNetProvisioner.this.mtu);
                }
                main.postDelayed(BleNetProvisioner.this::beginNotificationSetup, 120L);
            });
        }

        @Override
        public void onCharacteristicWrite(
                BluetoothGatt gatt,
                BluetoothGattCharacteristic characteristic,
                int status
        ) {
            main.post(() -> handleCharacteristicWrite(status));
        }

        @Override
        public void onCharacteristicChanged(
                BluetoothGatt gatt,
                BluetoothGattCharacteristic characteristic,
                byte[] value
        ) {
            if (Build.VERSION.SDK_INT >= 33) {
                final byte[] snapshot = value == null ? null : value.clone();
                main.post(() -> handleNotification(snapshot));
            }
        }

        @Override
        public void onCharacteristicChanged(
                BluetoothGatt gatt,
                BluetoothGattCharacteristic characteristic
        ) {
            // 部分兼容层在 API 33+ 仍只回调旧方法，不能只按 SDK_INT 过滤。
            final byte[] value = characteristic.getValue();
            final byte[] snapshot = value == null ? null : value.clone();
            main.post(() -> handleNotification(snapshot));
        }
    };

    private void handleConnectionState(int status, int newState) {
        if (finished) return;
        if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
            log("仪表蓝牙已连接，正在发现服务");
            try {
                gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);
            } catch (RuntimeException ignored) {
                // Some vendor stacks reject the priority request; service discovery can continue.
            }
            main.removeCallbacks(serviceTimeout);
            main.postDelayed(serviceTimeout, SERVICE_TIMEOUT_MS);
            if (!gatt.discoverServices()) {
                fail("无法读取仪表蓝牙服务");
            }
            return;
        }
        if (newState == BluetoothProfile.STATE_DISCONNECTED) {
            fail("仪表蓝牙连接已断开（status=" + status + "）");
        }
    }

    private void handleServicesDiscovered(int status) {
        if (finished) return;
        if (status != BluetoothGatt.GATT_SUCCESS) {
            fail("发现仪表蓝牙服务失败（status=" + status + "）");
            return;
        }
        main.removeCallbacks(serviceTimeout);

        Endpoint endpoint = selectEndpoint();
        if (endpoint == null) {
            fail("未找到亿连蓝牙服务，请确认仪表已打开蓝牙配对");
            return;
        }
        notifyCharacteristic = endpoint.notification;
        writeCharacteristic = endpoint.writer;
        notifyIndicates = endpoint.indicates;
        log("已选择 " + endpoint.label + " 通知=" + endpoint.notification.getUuid()
                + "(" + properties(endpoint.notification) + ")"
                + " 写入=" + endpoint.writer.getUuid()
                + "(" + properties(endpoint.writer) + ")");

        // Android 的 GATT 操作需要串行执行。部分系统（鸿蒙/卓易通、个别 MIUI 版本）
        // 在 MTU 协商尚未回调时继续写 CCCD，会把后续操作卡住且不返回 onDescriptorWrite。
        main.postDelayed(() -> {
            if (finished) return;
            if (gatt == null) {
                fail("仪表蓝牙连接已断开");
                return;
            }
            if (gatt.requestMtu(200)) {
                log("正在协商蓝牙 MTU");
                main.postDelayed(mtuTimeout, MTU_TIMEOUT_MS);
            } else {
                log("蓝牙 MTU 请求未发送，将使用默认 23");
                beginNotificationSetup();
            }
        }, 120L);
    }

    @SuppressWarnings("deprecation")
    private void beginNotificationSetup() {
        if (finished || notificationsEnabled || descriptorWriteStarted) return;
        if (gatt == null || notifyCharacteristic == null) {
            fail("仪表蓝牙连接已断开");
            return;
        }
        descriptorWriteStarted = true;
        descriptorWriteAttempts++;
        if (!gatt.setCharacteristicNotification(notifyCharacteristic, true)) {
            fail("无法开启仪表蓝牙通知");
            return;
        }
        BluetoothGattDescriptor descriptor = notifyCharacteristic.getDescriptor(CCCD);
        if (descriptor == null) {
            fail("仪表蓝牙通知缺少 CCCD");
            return;
        }
        byte[] value = notifyIndicates
                ? BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                : BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
        main.removeCallbacks(notificationTimeout);
        main.postDelayed(notificationTimeout, NOTIFICATION_TIMEOUT_MS);
        main.removeCallbacks(descriptorWriteFallback);
        main.postDelayed(descriptorWriteFallback, DESCRIPTOR_WRITE_FALLBACK_MS);

        boolean accepted;
        try {
            descriptor.setValue(value);
            accepted = gatt.writeDescriptor(descriptor);
        } catch (RuntimeException error) {
            clearDescriptorWritePending();
            log("CCCD 写入异常：" + safeMessage(error));
            accepted = false;
        }
        if (accepted) return;

        clearDescriptorWritePending();
        if (descriptorWriteAttempts < 2) {
            log("CCCD 写入被系统拒绝，稍后重试");
            main.postDelayed(this::beginNotificationSetup, 300L);
        } else {
            fail("无法订阅仪表蓝牙通知（系统拒绝了 CCCD 写入）");
        }
    }

    private void clearDescriptorWritePending() {
        main.removeCallbacks(notificationTimeout);
        main.removeCallbacks(descriptorWriteFallback);
        descriptorWriteStarted = false;
    }

    private void handleDescriptorWrite(BluetoothGattDescriptor descriptor, int status) {
        if (finished || notificationsEnabled) return;
        if (descriptor.getUuid() == null || !CCCD.equals(descriptor.getUuid())) return;
        clearDescriptorWritePending();
        if (status != BluetoothGatt.GATT_SUCCESS) {
            log("订阅仪表蓝牙通知失败（status=" + status + "）");
            if (descriptorWriteAttempts < 2) {
                main.postDelayed(this::beginNotificationSetup, 300L);
            } else {
                fail("订阅仪表蓝牙通知失败（status=" + status + "）");
            }
            return;
        }
        onNotificationsReady();
    }

    private void onNotificationsReady() {
        if (finished || notificationsEnabled) return;
        notificationsEnabled = true;
        main.removeCallbacks(notificationTimeout);
        main.removeCallbacks(descriptorWriteFallback);
        log(notificationsAssumed
                ? "仪表蓝牙通知按兼容模式继续（未收到订阅回调）"
                : "仪表蓝牙通知已开启，准备发送手机信息");
        main.postDelayed(this::sendPhoneInfo, 300L);
    }

    private void sendPhoneInfo() {
        if (finished || !notificationsEnabled || phoneInfoSent) return;
        phoneInfoSent = true;
        String androidId = Settings.Secure.getString(
                context.getContentResolver(), Settings.Secure.ANDROID_ID);
        String phoneId = androidId == null || androidId.isBlank()
                ? UUID.randomUUID().toString() : androidId;
        log("发送 0x30 手机信息");
        if (!enqueueFrame(BleProtocolCodec.COMMAND_CLIENT_INFO,
                BleProtocolCodec.phoneInfoPayload(phoneId))) {
            fail("无法发送 0x30 手机信息");
            return;
        }
        main.removeCallbacks(responseTimeout);
        main.postDelayed(responseTimeout, RESPONSE_TIMEOUT_MS);
        main.postDelayed(handshakeFallback, HANDSHAKE_FALLBACK_MS);
    }

    private void handleNotification(byte[] value) {
        if (finished || value == null || value.length == 0) return;
        long now = SystemClock.elapsedRealtime();
        if (lastNotificationValue != null
                && Arrays.equals(lastNotificationValue, value)
                && now - lastNotificationAt < 100L) {
            return;
        }
        lastNotificationValue = value.clone();
        lastNotificationAt = now;
        notificationDataSeen = true;
        main.removeCallbacks(responseTimeout);
        List<BleProtocolCodec.Frame> frames;
        try {
            frames = parser.feed(value);
        } catch (RuntimeException error) {
            log("蓝牙数据解析失败：" + safeMessage(error));
            return;
        }
        for (BleProtocolCodec.Frame frame : frames) {
            handleFrame(frame);
        }
    }

    private void handleFrame(BleProtocolCodec.Frame frame) {
        if (finished) return;
        int command = frame.command();
        if (command == BleProtocolCodec.COMMAND_QUERY_TIME) {
            if (clockLinkRetained) {
                long now = SystemClock.elapsedRealtime();
                if (now - lastTextClockRequest < 1_000L) return;
                lastTextClockRequest = now;
                log("收到仪表蓝牙校时查询（0x55）");
                sendInstrumentClock(command);
            } else if (!textClockRequested) {
                textClockRequested = true;
                if (ready && syncInstrumentClock) sendInstrumentClock(command);
            }
            return;
        }
        if (command == BleProtocolCodec.COMMAND_SYNC_TIME) {
            if (clockLinkRetained) {
                long now = SystemClock.elapsedRealtime();
                if (now - lastBinaryClockRequest < 1_000L) return;
                lastBinaryClockRequest = now;
            } else {
                if (binaryClockRequested || !syncInstrumentClock) return;
                binaryClockRequested = true;
            }
            log("收到仪表蓝牙校时请求（0x01，载荷 " + frame.payload().length + " 字节）");
            if (ready) sendInstrumentClock(command);
            return;
        }
        if (ready) return;
        switch (command) {
            case BleProtocolCodec.COMMAND_CLIENT_INFO -> handleClientInfo(frame.payload());
            case BleProtocolCodec.COMMAND_BUILD_NET -> {
                main.removeCallbacks(handshakeFallback);
                handleBuildNet(frame.payload());
            }
            case BleProtocolCodec.COMMAND_CAR_NET_INFO -> handleCarNetInfo(frame.payload());
            default -> {
            }
        }
    }

    private void handleClientInfo(byte[] payload) {
        main.removeCallbacks(handshakeFallback);
        int support;
        try {
            support = BleProtocolCodec.handshakeSupportFunction(payload);
        } catch (Exception error) {
            log("0x30 握手响应格式异常：" + safeMessage(error));
            if (!buildRequestSent) sendBuildNetRequest();
            return;
        }
        if (support < 0) {
            log("0x30 握手响应缺少 supportFunction，继续尝试建网");
        } else if ((support & 2) == 0) {
            fail("仪表未声明支持蓝牙建网（supportFunction=" + support + "）");
            return;
        } else {
            log("仪表支持蓝牙建网（supportFunction=" + support + "）");
        }
        sendBuildNetRequest();
    }

    private void handleCarNetInfo(byte[] payload) {
        if (!phoneHotspotProvided) {
            log("收到 0x53 车机网络信息，但尚未下发手机热点参数");
            return;
        }
        final BleProtocolCodec.CarNetInfo info;
        try {
            info = BleProtocolCodec.parseCarNetInfo(payload);
        } catch (Exception error) {
            log("0x53 车机网络信息格式异常：" + safeMessage(error));
            return;
        }
        log("收到 0x53 车机网络：" + carNetSummary(info));
        boolean hasIpv4 = info.endpoints().stream()
                .anyMatch(item -> BleProtocolCodec.isIpv4(item.ip()));
        if (!hasIpv4) {
            log("0x53 尚未包含有效仪表热点 IP，继续等待");
            return;
        }
        listener.onCarNetInfo(info);
    }

    private void sendInstrumentClock(int command) {
        if (activeWrite != null && activeWrite.clockCommand() == command) return;
        for (QueuedWrite write : writeQueue) {
            if (write.clockCommand() == command) return;
        }
        boolean binary = command == BleProtocolCodec.COMMAND_SYNC_TIME;
        long now = System.currentTimeMillis();
        TimeZone zone = TimeZone.getDefault();
        byte[] payload = binary ? BleProtocolCodec.syncTimePayload(now, zone)
                : BleProtocolCodec.queryTimePayload(now, zone, Locale.getDefault());
        if (enqueueFrame(command, payload)) {
            String clockValue = binary ? "0x01，本地毫秒值=" + (now + zone.getRawOffset())
                    : "0x55，" + new String(payload, StandardCharsets.UTF_8);
            log("已排队 BLE 仪表校时（" + clockValue + "）");
        }
    }

    private void sendBuildNetRequest() {
        if (finished || ready || buildRequestSent) return;
        if (!notificationsEnabled || writeCharacteristic == null) return;
        buildRequestSent = true;
        phoneInfoSent = true;
        log("发送 0x50 建网请求");
        if (!enqueueFrame(BleProtocolCodec.COMMAND_BUILD_NET, new byte[0])) {
            fail("无法发送 0x50 建网请求");
        }
    }

    private void handleBuildNet(byte[] payload) {
        final BleProtocolCodec.BuildNetStatus status;
        try {
            status = BleProtocolCodec.parseBuildNetStatus(payload);
        } catch (Exception error) {
            fail("0x50 建网响应格式异常：" + safeMessage(error));
            return;
        }
        log("0x50 建网状态=" + status.status()
                + (status.device() == null ? "" : " mode=" + status.device().mode()));
        if (status.status() == -1) {
            log("仪表正在等待授权，稍后重试建网请求");
            if (buildRequestRetries < 1) {
                buildRequestRetries++;
                buildRequestSent = false;
                main.postDelayed(this::sendBuildNetRequest, 2_000L);
            }
            return;
        }
        if (status.status() == -2) {
            fail("仪表拒绝了蓝牙建网授权");
            return;
        }
        if (status.status() == 2) {
            if (phoneHotspotRequested) {
                log("手机热点模式已启动，等待仪表加入热点");
                return;
            }
            phoneHotspotRequested = true;
            main.removeCallbacks(totalTimeout);
            main.postDelayed(totalTimeout, 90_000L);
            log("仪表要求连接手机热点，准备创建本地热点");
            listener.onPhoneHotspotRequired();
            return;
        }
        if (status.status() != 0 && status.status() != 1) {
            log("尚未收到建网成功状态，继续等待");
            return;
        }
        BleProtocolCodec.CarNetDevice device = status.device();
        if (device == null) {
            log("建网响应没有 carNetDeviceInfo，继续等待仪表返回 WLAN 直连信息");
            return;
        }
        if (device.mode() != 8) {
            log("仪表返回的网络模式不是 WLAN 直连（mode=" + device.mode() + "），继续等待");
            return;
        }
        String deviceMac = device.mac() == null ? "" : device.mac().trim().toLowerCase(Locale.ROOT);
        if (!P2pGroupOwnership.usableAddress(deviceMac)) {
            fail("仪表返回的 WLAN 直连地址无效");
            return;
        }
        if (ready) return;
        log("蓝牙配网成功：P2P " + deviceMac
                + (device.ssid().isBlank() ? "" : " SSID=" + device.ssid()));
        finishAfterClockSync(() -> listener.onReady(device));
    }

    public void providePhoneHotspot(String ssid, String password, String auth, String ip) {
        if (finished || ready) return;
        if (!phoneHotspotRequested) {
            log("忽略手机热点参数：仪表没有请求该模式");
            return;
        }
        if (phoneHotspotProvided) return;
        if (!notificationsEnabled || writeCharacteristic == null) {
            fail("蓝牙通知尚未就绪，无法下发手机热点参数");
            return;
        }
        String cleanSsid = ssid == null ? "" : ssid.trim();
        String cleanPassword = password == null ? "" : password;
        String cleanIp = ip == null ? "" : ip.trim();
        if (cleanSsid.isBlank() || cleanPassword.isBlank()) {
            fail("手机热点名称或密码为空，无法连接仪表");
            return;
        }
        phoneHotspotProvided = true;
        log("发送 0x52 手机热点参数：SSID=" + cleanSsid
                + (cleanIp.isBlank() ? "" : "，IP=" + cleanIp));
        if (!enqueueFrame(
                BleProtocolCodec.COMMAND_PHONE_AP_INFO,
                BleProtocolCodec.phoneApInfoPayload(cleanSsid, cleanPassword, auth, "", cleanIp)
        )) {
            fail("无法发送 0x52 手机热点参数");
        }
    }

    public void completePhoneHotspot(Runnable onReady) {
        if (finished || ready) return;
        log("手机热点 PXC 探测通过");
        finishAfterClockSync(onReady);
    }

    private void finishAfterClockSync(Runnable onReady) {
        ready = true;
        networkHandoff = onReady;
        if (!syncInstrumentClock || gatt == null || writeCharacteristic == null) {
            finishNetworkHandoff();
            return;
        }
        main.removeCallbacks(totalTimeout);
        main.removeCallbacks(responseTimeout);
        main.removeCallbacks(handshakeFallback);
        writeQueue.clear();
        main.postDelayed(this::finishNetworkHandoff, CLOCK_HANDOFF_MS);
        if (writeInFlight) {
            int previousWrite = writeGeneration;
            main.postDelayed(() -> {
                if (finished || !writeInFlight || writeGeneration != previousWrite) return;
                writeInFlight = false;
                activeWrite = null;
                ++writeGeneration;
                pumpWrites();
            }, CLOCK_WRITE_GRACE_MS);
        }
        if (binaryClockRequested) sendInstrumentClock(BleProtocolCodec.COMMAND_SYNC_TIME);
        if (textClockRequested) sendInstrumentClock(BleProtocolCodec.COMMAND_QUERY_TIME);
    }

    private void finishNetworkHandoff() {
        Runnable onReady = networkHandoff;
        if (finished || onReady == null) return;
        networkHandoff = null;
        clockLinkRetained = syncInstrumentClock && gatt != null && writeCharacteristic != null;
        if (!clockLinkRetained) {
            finished = true;
            stopPendingWork();
            main.postDelayed(this::closeGatt, 1_200L);
        } else {
            stopPendingWork();
            activeWrite = null;
            writeInFlight = false;
            log("蓝牙校时连接已保留，投屏期间继续响应仪表");
        }
        onReady.run();
    }

    private static String carNetSummary(BleProtocolCodec.CarNetInfo info) {
        StringBuilder out = new StringBuilder();
        out.append("cnt=").append(info.count());
        for (BleProtocolCodec.CarEndpoint endpoint : info.endpoints()) {
            out.append(" ").append(endpoint.name().isBlank() ? "-" : endpoint.name())
                    .append("@").append(endpoint.ip());
        }
        return out.toString();
    }

    private Endpoint selectEndpoint() {
        Endpoint endpoint = serviceEndpoint(SERVICE_PRIMARY, CHARACTERISTIC_V3,
                CHARACTERISTIC_V3, "EasyConn V3");
        if (endpoint != null) return endpoint;

        endpoint = serviceEndpoint(SERVICE_PRIMARY, CHARACTERISTIC_V2_NOTIFY,
                CHARACTERISTIC_V2_WRITE, "EasyConn V2");
        if (endpoint != null) return endpoint;

        endpoint = serviceEndpoint(SERVICE_PRIMARY, CHARACTERISTIC_V1,
                CHARACTERISTIC_V1, "EasyConn V1");
        if (endpoint != null) return endpoint;

        for (UUID serviceUuid : SERVICE_CANDIDATES) {
            BluetoothGattService service = gatt.getService(serviceUuid);
            if (service == null) continue;
            BluetoothGattCharacteristic notify = null;
            BluetoothGattCharacteristic write = null;
            for (BluetoothGattCharacteristic characteristic : service.getCharacteristics()) {
                if (canNotify(characteristic) && notify == null) notify = characteristic;
                if (canWrite(characteristic) && write == null) write = characteristic;
            }
            if (notify != null && write != null) {
                return new Endpoint("EasyConn " + serviceUuid, notify, write, false);
            }
        }
        return null;
    }

    private Endpoint serviceEndpoint(
            UUID serviceUuid,
            UUID notifyUuid,
            UUID writeUuid,
            String label
    ) {
        BluetoothGattService service = gatt.getService(serviceUuid);
        if (service == null) return null;
        BluetoothGattCharacteristic notify = service.getCharacteristic(notifyUuid);
        BluetoothGattCharacteristic write = service.getCharacteristic(writeUuid);
        if (notify == null || write == null || !canNotifyOrIndicate(notify) || !canWrite(write)) {
            return null;
        }
        return new Endpoint(label, notify, write, !hasProperty(notify, BluetoothGattCharacteristic.PROPERTY_NOTIFY)
                && hasProperty(notify, BluetoothGattCharacteristic.PROPERTY_INDICATE));
    }

    private static boolean hasProperty(BluetoothGattCharacteristic characteristic, int mask) {
        return (characteristic.getProperties() & mask) != 0;
    }

    private static boolean canNotify(BluetoothGattCharacteristic characteristic) {
        return hasProperty(characteristic, BluetoothGattCharacteristic.PROPERTY_NOTIFY);
    }

    private static boolean canNotifyOrIndicate(BluetoothGattCharacteristic characteristic) {
        return hasProperty(characteristic, BluetoothGattCharacteristic.PROPERTY_NOTIFY
                | BluetoothGattCharacteristic.PROPERTY_INDICATE);
    }

    private static boolean canWrite(BluetoothGattCharacteristic characteristic) {
        return hasProperty(characteristic, BluetoothGattCharacteristic.PROPERTY_WRITE
                | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE);
    }

    private static String properties(BluetoothGattCharacteristic characteristic) {
        int properties = characteristic.getProperties();
        StringBuilder out = new StringBuilder();
        if ((properties & BluetoothGattCharacteristic.PROPERTY_READ) != 0) out.append("read,");
        if ((properties & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) out.append("write,");
        if ((properties & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
            out.append("write_no_response,");
        }
        if ((properties & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) out.append("notify,");
        if ((properties & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) out.append("indicate,");
        if (out.length() == 0) out.append("none");
        else out.setLength(out.length() - 1);
        return out.toString();
    }

    private boolean enqueueFrame(int command, byte[] payload) {
        if (finished || writeCharacteristic == null) return false;
        byte[] packet;
        try {
            packet = BleProtocolCodec.frame(command, payload);
        } catch (IllegalArgumentException error) {
            return false;
        }
        boolean clockSync = command == BleProtocolCodec.COMMAND_SYNC_TIME
                || command == BleProtocolCodec.COMMAND_QUERY_TIME;
        int chunkSize = Math.max(20, Math.min(256, mtu) - 3);
        for (int offset = 0; offset < packet.length; offset += chunkSize) {
            int end = Math.min(packet.length, offset + chunkSize);
            writeQueue.add(new QueuedWrite(packet, Arrays.copyOfRange(packet, offset, end),
                    clockSync ? command : 0, end == packet.length));
        }
        pumpWrites();
        return true;
    }

    @SuppressWarnings("deprecation")
    private void pumpWrites() {
        if (finished || writeInFlight || writeCharacteristic == null || gatt == null) return;
        QueuedWrite write = writeQueue.peek();
        if (write == null) return;

        writeInFlight = true;
        activeWrite = write;
        int generation = ++writeGeneration;
        int properties = writeCharacteristic.getProperties();
        boolean supportsWrite = (properties & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0;
        boolean supportsNoResponse =
                (properties & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0;
        int writeType = supportsWrite && !(gattCallbacksUnreliable && supportsNoResponse)
                ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
        boolean accepted;
        try {
            writeCharacteristic.setWriteType(writeType);
            writeCharacteristic.setValue(write.chunk());
            accepted = gatt.writeCharacteristic(writeCharacteristic);
        } catch (RuntimeException error) {
            log("蓝牙写入异常：" + safeMessage(error));
            accepted = false;
        }
        if (!accepted) {
            writeInFlight = false;
            activeWrite = null;
            if (writeBusyRetries < 8) {
                writeBusyRetries++;
                main.postDelayed(this::pumpWrites, 80L);
                return;
            }
            handleWriteFailure(write, "系统拒绝写入");
            return;
        }
        writeQueue.removeFirst();
        writeBusyRetries = 0;
        if (writeType == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) {
            writeInFlight = false;
            activeWrite = null;
            main.postDelayed(this::pumpWrites, 80L);
            return;
        }
        long timeout = exitClockActive ? EXIT_CLOCK_WRITE_TIMEOUT_MS
                : gattCallbacksUnreliable ? SETUP_WRITE_FALLBACK_MS : WRITE_TIMEOUT_MS;
        main.postDelayed(() -> handleWriteTimeout(generation), timeout);
    }

    private void handleWriteTimeout(int generation) {
        if (finished || !writeInFlight || writeGeneration != generation) return;
        writeInFlight = false;
        activeWrite = null;
        log(gattCallbacksUnreliable
                ? "未收到蓝牙写入回调，按已发送继续"
                : "未收到蓝牙写入回调，改用兼容模式继续");
        gattCallbacksUnreliable = true;
        main.postDelayed(this::pumpWrites, 120L);
    }

    private void handleCharacteristicWrite(int status) {
        if (finished || !writeInFlight) return;
        QueuedWrite write = activeWrite;
        activeWrite = null;
        writeInFlight = false;
        if (status != BluetoothGatt.GATT_SUCCESS) {
            handleWriteFailure(write, "status=" + status);
            return;
        }
        if (write.clockCommand() != 0 && write.lastChunk()) {
            log("BLE 校时报文写入成功（0x" + Integer.toHexString(write.clockCommand()).toUpperCase(Locale.ROOT) + "）");
        }
        pumpWrites();
    }

    private void handleWriteFailure(QueuedWrite write, String reason) {
        if (!ready) {
            fail("仪表蓝牙写入失败（" + reason + "）");
            return;
        }
        while (!writeQueue.isEmpty() && writeQueue.peek().packet() == write.packet()) {
            writeQueue.removeFirst();
        }
        writeBusyRetries = 0;
        if (write.clockCommand() != 0) log("BLE 仪表校时发送失败（" + reason + "），继续投屏");
        pumpWrites();
    }

    private record QueuedWrite(byte[] packet, byte[] chunk, int clockCommand, boolean lastChunk) {}

    private void fail(String message) {
        if (finished) return;
        if (clockLinkRetained) {
            log("仪表蓝牙校时连接已断开（" + message + "）");
            clockLinkRetained = false;
            closeGatt();
            if (!exitClockActive) close();
            return;
        }
        if (networkHandoff != null) {
            log("建网成功后 BLE 已退出，继续投屏（" + message + "）");
            closeGatt();
            finishNetworkHandoff();
            return;
        }
        finished = true;
        stopPendingWork();
        listener.onError(message == null || message.isBlank()
                ? "蓝牙配网失败，请重试" : message);
        closeGatt();
    }

    private void stopPendingWork() {
        main.removeCallbacksAndMessages(null);
        writeQueue.clear();
    }

    private void closeGatt() {
        final BluetoothGatt current = gatt;
        gatt = null;
        notifyCharacteristic = null;
        writeCharacteristic = null;
        if (current == null) return;
        try {
            current.disconnect();
        } catch (RuntimeException ignored) {
        }
        try {
            current.close();
        } catch (RuntimeException ignored) {
        }
    }

    private void log(String message) {
        if (message == null || message.isBlank()) return;
        listener.onLog(message);
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }

    private record Endpoint(
            String label,
            BluetoothGattCharacteristic notification,
            BluetoothGattCharacteristic writer,
            boolean indicates
    ) {}
}
