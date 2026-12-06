package com.example.carwithin;

import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.NetworkInfo;
import android.net.wifi.SoftApConfiguration;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pInfo;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.net.Inet4Address;
import java.security.SecureRandom;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Owns the phone-side Wi-Fi hotspot used by EasyConn's {@code status=2} provisioning mode.
 *
 * <p>Aligns with EasyRide's {@code WifiHotspotUtils}: prefers a Wi-Fi Direct Group Owner soft AP
 * ({@link WifiP2pManager#createGroup}) so Android's {@code LocalOnlyHotspot} restrictions and
 * OEM {@code ERROR_INCOMPATIBLE_MODE} failures are avoided, and falls back to
 * {@link WifiManager#startLocalOnlyHotspot} when Wi-Fi Direct is unavailable or fails. In both
 * modes, credentials are sent over BLE only after a real AP IPv4 address and prefix length are
 * confirmed on the OS interface.</p>
 */
@SuppressLint("MissingPermission")
public final class PhoneHotspotController {
    public enum Mode {
        P2P_GROUP,
        LOCAL_ONLY_HOTSPOT
    }

    enum Strategy {
        AUTO,
        P2P_GROUP_ONLY,
        LOCAL_ONLY_HOTSPOT_ONLY
    }

    public record Credentials(
            String ssid,
            String password,
            String auth,
            Inet4Address local,
            String iface,
            int prefixLength,
            Mode mode
    ) {
        public String bleIp() {
            return mode == Mode.P2P_GROUP && local != null ? local.getHostAddress() : "";
        }
    }

    public interface Listener {
        void log(String message);
        void ready(Credentials credentials);
        void failed(String message);
        default void onLocalHotspotRequiresForeground() {}
    }

    private static final long DISCOVERY_TIMEOUT_MS = 8_000;
    private static final long DISCOVERY_INTERVAL_MS = 250;
    private static final long P2P_STARTUP_TIMEOUT_MS = 10_000;
    private static final long P2P_POLL_INTERVAL_MS = 250;
    private static final long P2P_RETRY_DELAY_MS = 300;
    private static final long P2P_CLEANUP_TIMEOUT_MS = 5_000;
    private static final long P2P_CLEANUP_POLL_MS = 200;
    private static final long P2P_CANCEL_OBSERVATION_MS = 1_500;
    private static final long P2P_LATE_GROUP_TIMEOUT_MS = 125_000;

    private static final String P2P_SSID_PREFIX = "DIRECT-CW-";
    private static final char[] PASSPHRASE_ALPHABET =
            "abcdefghijklmnopqrstuvwxyz0123456789".toCharArray();
    private static final Pattern P2P_NAME_PATTERN =
            Pattern.compile("^DIRECT-[A-Za-z0-9]{2}-[A-Za-z0-9._-]{1,22}$");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Context context;
    private final Listener listener;
    private final WifiManager wifi;
    private final WifiP2pManager p2pManager;
    private final Strategy strategy;
    private final boolean deferLocalFallbackToForeground;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable discoveryTick = this::discoverHotspotInterface;
    private final Runnable p2pPollTick = () -> inspectP2pGroup(this.p2pOperationGen);
    private final Runnable p2pStartupTimeout = this::onP2pStartupTimedOut;
    private final Runnable p2pClaimRetry = this::startP2pGroupHotspot;
    private final Set<String> baselineInterfaceNames = new HashSet<>();

    private WifiManager.LocalOnlyHotspotReservation reservation;
    private WifiP2pManager.Channel p2pChannel;
    private BroadcastReceiver p2pReceiver;
    private Runnable p2pScheduledAction;
    private int p2pOperationGen;
    private boolean p2pClaimed;
    private long p2pClaimDeadline;
    private boolean recoveredPreviousGroup;
    private boolean p2pGroupAccepted;
    private boolean p2pGroupFormedObserved;
    private boolean p2pQueryInFlight;
    private boolean p2pTeardownCheckInFlight;
    private boolean localHotspotStartPending;
    private boolean localHotspotStarted;
    private P2pCleanup p2pCleanup;
    private String expectedP2pSsid = "";
    private String expectedP2pPassword = "";
    private String p2pFailureReason = "";
    private Mode activeMode;
    private boolean started;
    private boolean ready;
    private boolean closed;
    private boolean discovering;
    private long discoveryDeadline;
    private String pendingSsid = "";
    private String pendingPassword = "";
    private String pendingAuth = "WPA2";
    private Inet4Address hotspotLocal;
    private String hotspotIface = "";
    private int hotspotPrefix;

    public PhoneHotspotController(Context context, Listener listener) {
        this(context, listener, Strategy.AUTO, false);
    }

    public PhoneHotspotController(
            Context context,
            Listener listener,
            boolean deferLocalFallbackToForeground
    ) {
        this(context, listener, Strategy.AUTO, deferLocalFallbackToForeground);
    }

    PhoneHotspotController(Context context, Listener listener, Strategy strategy) {
        this(context, listener, strategy, false);
    }

    PhoneHotspotController(
            Context context,
            Listener listener,
            Strategy strategy,
            boolean deferLocalFallbackToForeground
    ) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        this.wifi = (WifiManager) this.context.getSystemService(Context.WIFI_SERVICE);
        this.p2pManager = (WifiP2pManager) this.context.getSystemService(Context.WIFI_P2P_SERVICE);
        this.strategy = strategy == null ? Strategy.AUTO : strategy;
        this.deferLocalFallbackToForeground = deferLocalFallbackToForeground;
    }

    public void startFromForeground() {
        if (closed || ready) return;
        if (!started) {
            start();
            return;
        }
        if (localHotspotStartPending) {
            localHotspotStartPending = false;
            startLocalOnlyHotspotNow();
        }
    }

    public void start() {
        if (started || closed) return;
        started = true;
        if (wifi == null) {
            fail("此手机无法创建 Wi-Fi 热点");
            return;
        }
        if (!AppPermissions.hasWifi(context)) {
            fail("请先授予附近 Wi-Fi / 定位权限");
            return;
        }
        if (strategy != Strategy.LOCAL_ONLY_HOTSPOT_ONLY) {
            startP2pGroupHotspot();
        } else {
            startLocalOnlyHotspotNow();
        }
    }

    private void startP2pGroupHotspot() {
        if (closed) return;
        if (p2pManager == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            fallbackOrFailFromP2p("此系统不支持带指定配置的 WLAN 直连热点");
            return;
        }
        if (!P2pGroupOwnership.claimHotspot()) {
            if (p2pClaimDeadline == 0) {
                listener.log("等待上一次 WLAN 直连热点清理…");
                p2pClaimDeadline = SystemClock.elapsedRealtime() + P2P_CLEANUP_TIMEOUT_MS;
            }
            if (SystemClock.elapsedRealtime() >= p2pClaimDeadline) {
                fail("上一个 WLAN 直连热点仍在使用或清理，请稍后重试");
            } else {
                main.postDelayed(p2pClaimRetry, P2P_CLEANUP_POLL_MS);
            }
            return;
        }
        p2pClaimDeadline = 0;
        p2pClaimed = true;
        final int gen = ++p2pOperationGen;
        WifiP2pManager.Channel channel;
        try {
            channel = p2pManager.initialize(
                    context,
                    Looper.getMainLooper(),
                    () -> onP2pChannelDisconnected(gen)
            );
        } catch (RuntimeException error) {
            fallbackOrFailFromP2p("初始化 WLAN 直连失败：" + safeMessage(error));
            return;
        }
        if (channel == null) {
            fallbackOrFailFromP2p("无法初始化 WLAN 直连通道");
            return;
        }
        p2pChannel = channel;
        registerP2pReceiver(gen);
        listener.log("仪表要求手机热点，正在创建 WLAN 直连热点…");
        main.removeCallbacks(p2pStartupTimeout);
        main.postDelayed(p2pStartupTimeout, P2P_STARTUP_TIMEOUT_MS);
        try {
            p2pManager.stopPeerDiscovery(channel, new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    createWhenNoGroup(gen, wifi.is5GHzBandSupported());
                }

                @Override
                public void onFailure(int reason) {
                    createWhenNoGroup(gen, wifi.is5GHzBandSupported());
                }
            });
        } catch (RuntimeException error) {
            fallbackOrFailFromP2p("启动 WLAN 直连热点失败：" + safeMessage(error));
        }
    }

    private void createWhenNoGroup(int gen, boolean use5Ghz) {
        if (!isP2pGenActive(gen) || p2pChannel == null) return;
        final WifiP2pManager.Channel channel = p2pChannel;
        try {
            p2pManager.requestGroupInfo(channel, group -> {
                if (!isP2pGenActive(gen) || p2pChannel != channel) return;
                if (group != null) {
                    recoverPreviousGroupOrFail(group);
                } else {
                    createP2pGroupAttempt(gen, use5Ghz);
                }
            });
        } catch (RuntimeException error) {
            fallbackOrFailFromP2p("查询 WLAN 直连组失败：" + safeMessage(error));
        }
    }

    private void recoverPreviousGroupOrFail(WifiP2pGroup group) {
        String ssid = stripQuotes(group.getNetworkName());
        String password = stripQuotes(group.getPassphrase());
        if (recoveredPreviousGroup
                || !P2pGroupOwnership.matchesSavedHotspot(context, group.isGroupOwner(), ssid, password)) {
            fail("检测到已有 WLAN 直连组，请先在系统设置断开后重试");
            return;
        }
        recoveredPreviousGroup = true;
        listener.log("发现 CarWithin 上次建立的 WLAN 直连热点，正在清理后重连…");
        expectedP2pSsid = ssid;
        expectedP2pPassword = password;
        p2pGroupFormedObserved = true;
        releaseP2p(this::startP2pGroupHotspot);
    }

    private void createP2pGroupAttempt(int gen, boolean use5Ghz) {
        if (!isP2pGenActive(gen) || p2pChannel == null) return;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            fallbackOrFailFromP2p("此系统不支持带指定配置的 WLAN 直连热点");
            return;
        }
        final WifiP2pManager.Channel channel = p2pChannel;
        expectedP2pSsid = generateP2pSsid();
        expectedP2pPassword = generateP2pPassphrase();
        String attemptSsid = expectedP2pSsid;
        if (!P2pGroupOwnership.saveHotspot(context, expectedP2pSsid, expectedP2pPassword)) {
            p2pCreateFailed(gen, use5Ghz, "无法保存 WLAN 直连热点归属");
            return;
        }
        try {
            WifiP2pConfig config = new WifiP2pConfig.Builder()
                    .setNetworkName(expectedP2pSsid)
                    .setPassphrase(expectedP2pPassword)
                    .setGroupOperatingBand(use5Ghz
                            ? WifiP2pConfig.GROUP_OWNER_BAND_5GHZ
                            : WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
                    .build();
            p2pManager.createGroup(channel, config, new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    if (!isP2pGenActive(gen) || p2pChannel != channel) return;
                    p2pGroupAccepted = true;
                    listener.log("系统已受理 WLAN 直连建组，正在等待热点地址…");
                    inspectP2pGroup(gen);
                }

                @Override
                public void onFailure(int reason) {
                    if (!isP2pGenActive(gen) || p2pChannel != channel) {
                        if (p2pCleanup != null && attemptSsid.equals(p2pCleanup.ssid)) {
                            p2pCleanup.creationRejected = true;
                        }
                        return;
                    }
                    p2pCreateFailed(gen, use5Ghz, p2pFailureLabel(reason));
                }
            });
        } catch (RuntimeException error) {
            p2pCreateFailed(gen, use5Ghz, safeMessage(error));
        }
    }

    private void p2pCreateFailed(int gen, boolean use5Ghz, String reason) {
        P2pGroupOwnership.forgetHotspot(context, expectedP2pSsid, expectedP2pPassword);
        expectedP2pSsid = "";
        expectedP2pPassword = "";
        if (use5Ghz) {
            listener.log("WLAN 直连热点尝试失败（" + reason + "），改用自动频段重试…");
            scheduleP2pAction(gen, P2P_RETRY_DELAY_MS, () -> createWhenNoGroup(gen, false));
        } else {
            checkForGroupBeforeFallback(gen, reason);
        }
    }

    private void checkForGroupBeforeFallback(int gen, String reason) {
        try {
            p2pManager.requestGroupInfo(p2pChannel, group -> {
                if (!isP2pGenActive(gen)) return;
                if (group == null) {
                    fallbackOrFailFromP2p("WLAN 直连热点创建失败（" + reason + "）");
                } else {
                    recoverPreviousGroupOrFail(group);
                }
            });
        } catch (RuntimeException error) {
            fail("无法确认 WLAN 直连组状态：" + safeMessage(error));
        }
    }

    private void inspectP2pGroup(int gen) {
        if (!isP2pGenActive(gen) || !p2pGroupAccepted || ready || p2pChannel == null || p2pQueryInFlight) {
            return;
        }
        final WifiP2pManager.Channel channel = p2pChannel;
        p2pQueryInFlight = true;
        try {
            p2pManager.requestConnectionInfo(channel, info -> {
                if (!isP2pGenActive(gen) || ready || p2pChannel != channel) {
                    p2pQueryInFlight = false;
                    return;
                }
                if (info == null || !info.groupFormed || !info.isGroupOwner
                        || !(info.groupOwnerAddress instanceof Inet4Address ownerIp)
                        || !HotspotSubnet.isUsableIpv4(ownerIp)) {
                    p2pQueryInFlight = false;
                    scheduleP2pPoll(gen);
                    return;
                }
                p2pManager.requestGroupInfo(channel, group -> {
                    p2pQueryInFlight = false;
                    if (!isP2pGenActive(gen) || ready || p2pChannel != channel) return;
                    if (!matchesHotspotGroup(group, expectedP2pSsid, expectedP2pPassword)) {
                        scheduleP2pPoll(gen);
                        return;
                    }
                    String ssid = stripQuotes(group.getNetworkName());
                    String password = stripQuotes(group.getPassphrase());
                    String iface = group.getInterface();
                    if (ssid.isBlank() || password.isBlank() || iface == null || iface.isBlank()) {
                        scheduleP2pPoll(gen);
                        return;
                    }
                    p2pGroupFormedObserved = true;
                    HotspotSubnet.HotspotInterface found = HotspotSubnet.findP2pInterface(iface, ownerIp);
                    if (found == null) {
                        scheduleP2pPoll(gen);
                        return;
                    }
                    main.removeCallbacks(p2pStartupTimeout);
                    main.removeCallbacks(p2pPollTick);
                    cancelScheduledP2pAction();
                    publishReady(
                            Mode.P2P_GROUP,
                            ssid,
                            password,
                            "WPA2",
                            found,
                            "手机 WLAN 直连热点已确认：" + found.name() + " "
                                    + found.address().getHostAddress() + "/" + found.prefixLength()
                                    + " (SSID=" + ssid + ")"
                    );
                });
            });
        } catch (RuntimeException error) {
            p2pQueryInFlight = false;
            fallbackOrFailFromP2p("读取 WLAN 直连热点信息失败：" + safeMessage(error));
        }
    }

    private void scheduleP2pPoll(int gen) {
        if (!isP2pGenActive(gen) || ready) return;
        main.removeCallbacks(p2pPollTick);
        main.postDelayed(p2pPollTick, P2P_POLL_INTERVAL_MS);
    }

    private void onP2pStartupTimedOut() {
        if (closed || ready || p2pChannel == null) return;
        fallbackOrFailFromP2p("WLAN 直连热点创建超时");
    }

    private void onP2pChannelDisconnected(int gen) {
        if (closed || gen != p2pOperationGen) return;
        p2pChannel = null;
        if (ready && activeMode == Mode.P2P_GROUP) {
            fail("手机热点已关闭，请重新连接仪表");
        } else {
            fallbackOrFailFromP2p("WLAN 直连通道已关闭");
        }
    }

    private void registerP2pReceiver(int gen) {
        unregisterP2pReceiver();
        p2pReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                if (isInitialStickyBroadcast() || !isP2pGenActive(gen)) return;
                String action = intent.getAction();
                if (WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION.equals(action)) {
                    boolean enabled = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                            == WifiP2pManager.WIFI_P2P_STATE_ENABLED;
                    if (!enabled) {
                        if (ready && activeMode == Mode.P2P_GROUP) {
                            fail("手机热点已关闭，请重新连接仪表");
                        } else {
                            fallbackOrFailFromP2p("WLAN 直连未启用");
                        }
                    }
                } else if (WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(action)) {
                    if (!ready) {
                        if (p2pGroupAccepted) {
                            inspectP2pGroup(gen);
                        }
                    } else if (activeMode == Mode.P2P_GROUP) {
                        @SuppressWarnings("deprecation")
                        NetworkInfo netInfo = intent.getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO);
                        @SuppressWarnings("deprecation")
                        WifiP2pInfo p2pInfo = intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO);
                        boolean disconnected = (p2pInfo != null && (!p2pInfo.groupFormed || !p2pInfo.isGroupOwner))
                                || (netInfo != null && !netInfo.isConnected());
                        if (disconnected) {
                            verifyP2pGroupStillAlive(gen);
                        }
                    }
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION);
        filter.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(p2pReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            context.registerReceiver(p2pReceiver, filter);
        }
    }

    private void verifyP2pGroupStillAlive(int gen) {
        if (!isP2pGenActive(gen) || !ready || p2pChannel == null || p2pTeardownCheckInFlight) return;
        final WifiP2pManager.Channel channel = p2pChannel;
        p2pTeardownCheckInFlight = true;
        try {
            p2pManager.requestGroupInfo(channel, group -> {
                p2pTeardownCheckInFlight = false;
                if (!isP2pGenActive(gen) || !ready || activeMode != Mode.P2P_GROUP) return;
                if (!matchesHotspotGroup(group, expectedP2pSsid, expectedP2pPassword)) {
                    fail("手机热点已关闭或变更，请重新连接仪表");
                }
            });
        } catch (RuntimeException ignored) {
            p2pTeardownCheckInFlight = false;
        }
    }

    private void fallbackOrFailFromP2p(String reason) {
        if (closed || ready) return;
        p2pFailureReason = reason == null ? "" : reason;
        if (strategy == Strategy.P2P_GROUP_ONLY) {
            fail(p2pFailureReason.isBlank() ? "创建 WLAN 直连热点失败" : p2pFailureReason);
            return;
        }
        listener.log(p2pFailureReason + "，改用系统本地热点重试…");
        releaseP2p(this::requestOrStartLocalHotspot);
    }

    private void requestOrStartLocalHotspot() {
        if (closed || ready || localHotspotStarted) return;
        if (deferLocalFallbackToForeground) {
            if (localHotspotStartPending) return;
            localHotspotStartPending = true;
            listener.onLocalHotspotRequiresForeground();
            return;
        }
        startLocalOnlyHotspotNow();
    }

    private void startLocalOnlyHotspotNow() {
        if (closed || ready || localHotspotStarted) return;
        localHotspotStarted = true;
        localHotspotStartPending = false;
        baselineInterfaceNames.clear();
        baselineInterfaceNames.addAll(HotspotSubnet.captureInterfaceNames());
        listener.log("仪表要求手机热点，正在创建本地热点…");
        try {
            wifi.startLocalOnlyHotspot(new WifiManager.LocalOnlyHotspotCallback() {
                @Override
                public void onStarted(WifiManager.LocalOnlyHotspotReservation value) {
                    handleStarted(value);
                }

                @Override
                public void onStopped() {
                    if (!closed && (ready || discovering)) {
                        fail("手机热点已关闭，请重新连接仪表");
                    }
                }

                @Override
                public void onFailed(int reason) {
                    String guidance = switch (reason) {
                        case ERROR_INCOMPATIBLE_MODE ->
                                "当前系统模式不允许创建本地热点。请关闭系统个人热点，留在 CarWithin 前台重试";
                        case ERROR_TETHERING_DISALLOWED -> "系统限制了热点功能，请检查设备管理限制";
                        case ERROR_NO_CHANNEL -> "系统没有可用的 Wi-Fi 热点信道，请检查 Wi-Fi 后重试";
                        default -> "系统未能启动本地热点，请检查 Wi-Fi 并重试";
                    };
                    String suffix = p2pFailureReason.isBlank()
                            ? ""
                            : "（此前 " + p2pFailureReason + "）";
                    fail("创建手机热点失败（reason=" + reason + "）：" + guidance + suffix);
                }
            }, main);
        } catch (RuntimeException error) {
            fail("创建手机热点失败：" + safeMessage(error));
        }
    }

    private void handleStarted(WifiManager.LocalOnlyHotspotReservation value) {
        if (closed) {
            closeReservation(value);
            return;
        }
        reservation = value;
        final String ssid;
        final String password;
        final String auth;
        try {
            HotspotConfig config = readConfig(value);
            ssid = config.ssid;
            password = config.password;
            auth = config.auth;
        } catch (RuntimeException error) {
            fail("读取手机热点信息失败：" + safeMessage(error));
            return;
        }
        if (ssid.isBlank()) {
            fail("系统没有返回手机热点名称，请关闭系统热点后重试");
            return;
        }
        if (password.isBlank()) {
            fail("系统没有返回手机热点密码，请关闭系统热点后重试");
            return;
        }
        pendingSsid = ssid;
        pendingPassword = password;
        pendingAuth = auth;
        listener.log("手机热点已创建：SSID=" + ssid + "，正在确认热点接口…");
        discovering = true;
        discoveryDeadline = SystemClock.elapsedRealtime() + DISCOVERY_TIMEOUT_MS;
        discoverHotspotInterface();
    }

    /** Probe route bound to the real AP address discovered before the BLE handshake. */
    public P2pController.Route probeRoute(String carIp, String targetName) {
        if (!ready || closed || hotspotLocal == null) {
            throw new IllegalStateException("手机热点接口尚未确认");
        }
        return buildRoute(carIp, hotspotLocal, targetName);
    }

    public boolean canRouteCandidate(String carIp, String mask) {
        return hotspotLocal != null && HotspotSubnet.inHotspotSubnet(carIp, mask, hotspotLocal, hotspotPrefix);
    }

    public boolean isConfirmedProbeAddress(String carIp, String mask, Inet4Address local) {
        return local != null
                && hotspotLocal != null
                && local.equals(hotspotLocal)
                && HotspotSubnet.inHotspotSubnet(carIp, mask, local, hotspotPrefix);
    }

    /**
     * Final hotspot route. {@code confirmedLocal} must come from the successful PXC probe socket,
     * and must fall inside the subnet the dashboard reported in 0x53. Android's private address
     * coordinator keeps that subnet off the phone's STA/VPN interfaces, so this is the evidence
     * that the probe and the final session stayed on this hotspot.
     */
    public P2pController.Route confirmedRoute(
            String carIp,
            String mask,
            Inet4Address confirmedLocal,
            String targetName
    ) {
        if (confirmedLocal == null || confirmedLocal.isAnyLocalAddress()) {
            throw new IllegalArgumentException("手机热点本机地址尚未通过仪表探测确认");
        }
        if (hotspotLocal == null || !confirmedLocal.equals(hotspotLocal)) {
            throw new IllegalArgumentException(
                    "探测本机地址 " + confirmedLocal.getHostAddress()
                            + " 不是本次手机热点接口地址"
            );
        }
        if (!HotspotSubnet.inHotspotSubnet(carIp, mask, confirmedLocal, hotspotPrefix)) {
            throw new IllegalArgumentException(
                    "探测本机地址 " + confirmedLocal.getHostAddress()
                            + " 不在仪表 0x53 子网 " + carIp + "/" + mask + " 内"
            );
        }
        return buildRoute(carIp, confirmedLocal, targetName);
    }

    static boolean inReportedSubnet(String carIp, String mask, Inet4Address local) {
        return HotspotSubnet.inReportedSubnet(carIp, mask, local);
    }

    static boolean inHotspotSubnet(
            String carIp,
            String mask,
            Inet4Address local,
            int apPrefix
    ) {
        return HotspotSubnet.inHotspotSubnet(carIp, mask, local, apPrefix);
    }

    private P2pController.Route buildRoute(
            String carIp,
            Inet4Address local,
            String targetName
    ) {
        if (!ready || closed) {
            throw new IllegalStateException("手机热点尚未就绪");
        }
        Inet4Address remote = HotspotSubnet.parseIpv4(carIp);
        if (!HotspotSubnet.isUsableIpv4(remote)) {
            throw new IllegalArgumentException("仪表回报的热点地址无效");
        }
        String name = targetName == null || targetName.isBlank() ? "EasyConn" : targetName.trim();
        Target target = new Target(name, "02:00:00:00:00:00");
        String iface = hotspotIface.isBlank() ? "wlan0" : hotspotIface;
        return new P2pController.Route(target, iface, local, remote, null);
    }

    private void discoverHotspotInterface() {
        if (closed || ready || !discovering) return;
        HotspotSubnet.HotspotInterface found =
                HotspotSubnet.findHotspotInterface(context, baselineInterfaceNames);
        if (found != null) {
            discovering = false;
            publishReady(
                    Mode.LOCAL_ONLY_HOTSPOT,
                    pendingSsid,
                    pendingPassword,
                    pendingAuth,
                    found,
                    "手机热点接口已确认：" + found.name() + " "
                            + found.address().getHostAddress() + "/" + found.prefixLength()
            );
            return;
        }
        if (SystemClock.elapsedRealtime() >= discoveryDeadline) {
            discovering = false;
            fail("无法确认手机热点接口，请关闭其他热点/VPN 后重试");
            return;
        }
        main.postDelayed(discoveryTick, DISCOVERY_INTERVAL_MS);
    }

    private void publishReady(
            Mode mode,
            String ssid,
            String password,
            String auth,
            HotspotSubnet.HotspotInterface found,
            String logMessage
    ) {
        activeMode = mode;
        hotspotLocal = found.address();
        hotspotIface = found.name();
        hotspotPrefix = found.prefixLength();
        ready = true;
        listener.log(logMessage);
        listener.ready(new Credentials(
                ssid,
                password,
                auth,
                hotspotLocal,
                hotspotIface,
                hotspotPrefix,
                mode
        ));
    }

    private boolean isP2pGenActive(int gen) {
        return !closed && gen == p2pOperationGen;
    }

    private void scheduleP2pAction(int gen, long delayMs, Runnable action) {
        cancelScheduledP2pAction();
        p2pScheduledAction = () -> {
            p2pScheduledAction = null;
            if (isP2pGenActive(gen)) {
                action.run();
            }
        };
        main.postDelayed(p2pScheduledAction, delayMs);
    }

    private void cancelScheduledP2pAction() {
        if (p2pScheduledAction != null) {
            main.removeCallbacks(p2pScheduledAction);
            p2pScheduledAction = null;
        }
    }

    private void unregisterP2pReceiver() {
        if (p2pReceiver != null) {
            try {
                context.unregisterReceiver(p2pReceiver);
            } catch (Exception ignored) {
            }
            p2pReceiver = null;
        }
    }

    private void releaseP2p(Runnable onReleased) {
        p2pOperationGen++;
        main.removeCallbacks(p2pClaimRetry);
        main.removeCallbacks(p2pPollTick);
        main.removeCallbacks(p2pStartupTimeout);
        cancelScheduledP2pAction();
        unregisterP2pReceiver();
        WifiP2pManager.Channel channel = p2pChannel;
        p2pChannel = null;
        boolean waitForLateGroup = !p2pGroupFormedObserved;
        p2pGroupAccepted = false;
        p2pGroupFormedObserved = false;
        p2pQueryInFlight = false;
        p2pTeardownCheckInFlight = false;
        if (!p2pClaimed) {
            if (onReleased != null) onReleased.run();
            return;
        }
        p2pClaimed = false;
        if (expectedP2pSsid.isBlank()) {
            closeP2pChannel(channel);
            P2pGroupOwnership.releaseHotspot();
            if (onReleased != null) onReleased.run();
            return;
        }
        if (channel == null) {
            try {
                channel = p2pManager.initialize(context, Looper.getMainLooper(), null);
            } catch (RuntimeException ignored) {
            }
        }
        p2pCleanup = new P2pCleanup(
                channel,
                expectedP2pSsid,
                expectedP2pPassword,
                waitForLateGroup,
                onReleased
        );
        expectedP2pSsid = "";
        expectedP2pPassword = "";
        p2pCleanup.start();
    }

    private static boolean matchesHotspotGroup(
            WifiP2pGroup group, String ssid, String password
    ) {
        return group != null && P2pGroupOwnership.matchesHotspot(
                ssid, password, group.isGroupOwner(), stripQuotes(group.getNetworkName()),
                stripQuotes(group.getPassphrase())
        );
    }

    private final class P2pCleanup {
        private final WifiP2pManager.Channel channel;
        private final String ssid;
        private final String password;
        private final Runnable onReleased;
        private Runnable closeWaiter;
        private final Runnable poll = this::pollGroup;
        private final Runnable responseTimeout = this::reportFailure;
        private final Runnable cleanupTimeout = () -> finish(false);
        private boolean waitForLateGroup;
        private boolean creationRejected;
        private boolean removeAccepted;
        private boolean reportedFailure;
        private boolean finished;
        private long observationEnds;

        P2pCleanup(WifiP2pManager.Channel channel, String ssid, String password,
                   boolean waitForLateGroup, Runnable onReleased) {
            this.channel = channel;
            this.ssid = ssid;
            this.password = password;
            this.waitForLateGroup = waitForLateGroup;
            this.onReleased = onReleased;
        }

        void start() {
            if (channel == null) {
                finish(false);
                return;
            }
            main.postDelayed(responseTimeout, P2P_CLEANUP_TIMEOUT_MS);
            main.postDelayed(cleanupTimeout,
                    waitForLateGroup ? P2P_LATE_GROUP_TIMEOUT_MS : P2P_CLEANUP_TIMEOUT_MS);
            pollGroup();
        }

        private void pollGroup() {
            if (finished) return;
            try {
                p2pManager.requestGroupInfo(channel, this::onGroupInfo);
            } catch (RuntimeException error) {
                finish(false);
            }
        }

        private void onGroupInfo(WifiP2pGroup group) {
            if (finished) return;
            if (group != null) {
                if (removeAccepted) {
                    schedulePoll();
                } else if (matchesHotspotGroup(group, ssid, password)) {
                    waitForLateGroup = false;
                    removeGroup();
                } else if (waitForLateGroup && !creationRejected) {
                    reportFailure();
                    schedulePoll();
                } else {
                    finish(false);
                }
            } else if (!waitForLateGroup || creationRejected
                    || (observationEnds > 0 && SystemClock.elapsedRealtime() >= observationEnds)) {
                finish(true);
            } else if (observationEnds == 0) {
                cancelCreation();
            } else {
                schedulePoll();
            }
        }

        private void cancelCreation() {
            observationEnds = Long.MAX_VALUE;
            try {
                p2pManager.cancelConnect(channel, new WifiP2pManager.ActionListener() {
                    @Override public void onSuccess() {
                        if (finished) return;
                        observationEnds = SystemClock.elapsedRealtime() + P2P_CANCEL_OBSERVATION_MS;
                        schedulePoll();
                    }

                    @Override public void onFailure(int reason) {
                        schedulePoll();
                    }
                });
            } catch (RuntimeException error) {
                schedulePoll();
            }
        }

        private void removeGroup() {
            try {
                p2pManager.removeGroup(channel, new WifiP2pManager.ActionListener() {
                    @Override public void onSuccess() {
                        removeAccepted = true;
                        schedulePoll();
                    }

                    @Override public void onFailure(int reason) {
                        schedulePoll();
                    }
                });
            } catch (RuntimeException error) {
                finish(false);
            }
        }

        private void schedulePoll() {
            if (!finished) main.postDelayed(poll, P2P_CLEANUP_POLL_MS);
        }

        private void reportFailure() {
            if (reportedFailure || onReleased == null || closed) return;
            reportedFailure = true;
            fail("无法确认 WLAN 直连组已清理，请在系统设置检查后重试");
        }

        private void finish(boolean cleared) {
            if (finished) return;
            finished = true;
            main.removeCallbacks(poll);
            main.removeCallbacks(responseTimeout);
            main.removeCallbacks(cleanupTimeout);
            if (p2pCleanup == this) p2pCleanup = null;
            closeP2pChannel(channel);
            if (cleared) {
                P2pGroupOwnership.forgetHotspot(context, ssid, password);
                listener.log("已确认 CarWithin 的 WLAN 直连热点断开");
            } else if (onReleased == null) {
                listener.log("未能确认 WLAN 直连热点断开，已保留归属以供下次重连清理");
            }
            P2pGroupOwnership.releaseHotspot();
            if (!cleared) reportFailure();
            else if (onReleased != null && !reportedFailure && !closed) onReleased.run();
            if (closeWaiter != null) closeWaiter.run();
        }
    }

    private static void closeP2pChannel(WifiP2pManager.Channel channel) {
        if (channel == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 27) {
                channel.close();
            }
        } catch (Exception ignored) {
        }
    }

    static String generateP2pSsid() {
        StringBuilder out = new StringBuilder(P2P_SSID_PREFIX);
        for (int i = 0; i < 6; i++) {
            out.append(RANDOM.nextInt(10));
        }
        return out.toString();
    }

    static String generateP2pPassphrase() {
        StringBuilder out = new StringBuilder(8);
        for (int i = 0; i < 8; i++) {
            out.append(PASSPHRASE_ALPHABET[RANDOM.nextInt(PASSPHRASE_ALPHABET.length)]);
        }
        return out.toString();
    }

    static boolean isValidP2pNetworkName(String name) {
        return name != null && name.length() <= 32 && P2P_NAME_PATTERN.matcher(name).matches();
    }

    private static String p2pFailureLabel(int reason) {
        return switch (reason) {
            case WifiP2pManager.P2P_UNSUPPORTED -> "系统不支持 WLAN 直连";
            case WifiP2pManager.BUSY -> "WLAN 直连忙";
            case WifiP2pManager.NO_SERVICE_REQUESTS -> "无服务请求";
            default -> "错误码=" + reason;
        };
    }

    public void close() {
        if (closed) return;
        closed = true;
        localHotspotStartPending = false;
        main.removeCallbacks(discoveryTick);
        discovering = false;
        releaseP2p(null);
        if (reservation != null) {
            closeReservation(reservation);
            reservation = null;
        }
        ready = false;
    }

    void afterClose(Runnable action) {
        if (p2pCleanup == null) {
            action.run();
        } else {
            p2pCleanup.closeWaiter = action;
        }
    }

    private static HotspotConfig readConfig(WifiManager.LocalOnlyHotspotReservation value) {
        if (Build.VERSION.SDK_INT >= 30) {
            SoftApConfiguration config = value.getSoftApConfiguration();
            if (config != null) {
                String auth = config.getSecurityType() == SoftApConfiguration.SECURITY_TYPE_OPEN
                        ? "NONE" : "WPA2";
                return new HotspotConfig(
                        stripQuotes(config.getSsid()),
                        config.getPassphrase() == null ? "" : config.getPassphrase(),
                        auth
                );
            }
        }
        @SuppressWarnings("deprecation")
        WifiConfiguration legacy = value.getWifiConfiguration();
        if (legacy == null) {
            throw new IllegalStateException("系统未返回热点配置");
        }
        String auth = legacy.allowedKeyManagement != null
                && legacy.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.NONE)
                ? "NONE" : "WPA2";
        return new HotspotConfig(
                stripQuotes(legacy.SSID),
                legacy.preSharedKey == null ? "" : stripQuotes(legacy.preSharedKey),
                auth
        );
    }

    private static String stripQuotes(String value) {
        if (value == null) return "";
        String clean = value.trim();
        if (clean.length() >= 2 && clean.startsWith("\"") && clean.endsWith("\"")) {
            clean = clean.substring(1, clean.length() - 1);
        }
        return clean;
    }

    private void fail(String message) {
        if (closed) return;
        close();
        listener.failed(message);
    }

    private static void closeReservation(WifiManager.LocalOnlyHotspotReservation value) {
        try {
            value.close();
        } catch (Exception ignored) {
        }
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank()
                ? error.getClass().getSimpleName() : message;
    }

    private record HotspotConfig(String ssid, String password, String auth) {}
}
