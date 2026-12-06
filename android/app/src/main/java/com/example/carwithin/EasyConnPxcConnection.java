package com.example.carwithin;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.util.Base64;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.security.*;
import java.security.spec.*;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.Cipher;

/**
 * Generic EasyConn / PXC reverse TCP session (ported from CarWithin iOS PxcConnection.swift
 * and adapted for QJMotor Sai600 HYTY75-1025 & compatible Carbit/EasyConn motorcycle dashboards).
 *
 * Topology:
 * 1. Phone listens on TCP 10922 (control), 10921 (media config), 10920 (H.264 pull).
 * 2. Phone optionally resolves mDNS _EasyConn._tcp., then probes dash:10930 (or 10915..10935)
 *    with 0x70000010 {"phoneType":"Android","packageName":...}.
 * 3. Dash connects back to phone 10922/10921/10920, negotiates identity (RSA HUID + SN check),
 *    reports runtime capture area (e.g. 800x362), sends start (112), and pulls H.264 via 114.
 */
final class EasyConnPxcConnection implements AutoCloseable {
    record CaptureConfig(int width, int height, int fps, int encoder, byte extFlag) {}
    record ExtendConfig(StreamProfile.Viewport displayRect, StreamProfile.Viewport safeRect,
                        int supportFunction, boolean hasViewAreaConfig) {
        StreamProfile.Viewport contentViewport() {
            return safeRect != null ? safeRect : displayRect;
        }
    }
    private record NsdEndpoint(Inet4Address address, int port, String packageName) {}
    private record ProbeResult(boolean accepted, String detail, Inet4Address localAddress) {}
    interface ProbeCancellation {
        boolean isCancelled();
        void onSocket(Socket socket);
    }

    private static final int PORT_VIDEO = 10920;
    private static final int PORT_MEDIA = 10921;
    private static final int PORT_CONTROL = 10922;
    private static final int PORT_PROBE_DEFAULT = 10930;
    private static final String VRX150_CHANNEL = "21318";

    // Observed on QJMotor Sai600 (HYTY75-1025) mDNS and standard CFMOTO/EasyConn dashboards.
    private static final String PKG_EASYRIDE = "net.easyconn.carman.easyride";
    private static final String PKG_QJ_OBSERVED = "com.cfmoto.cfmotoint0rnstionsl";
    private static final String PKG_CFMOTO_STD = "com.cfmoto.cfmotointernational";
    private static final List<String> PROBE_PACKAGES = List.of(
            PKG_EASYRIDE, PKG_QJ_OBSERVED, PKG_CFMOTO_STD
    );

    private final Context context;
    private final P2pController.Route route;
    private final MirrorSession.Listener listener;
    private final List<Closeable> resources = new CopyOnWriteArrayList<>();
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private final CountDownLatch identified = new CountDownLatch(1);
    private final CountDownLatch configured = new CountDownLatch(1);
    private final CountDownLatch mediaStarted = new CountDownLatch(1);
    private final CountDownLatch videoArrived = new CountDownLatch(1);
    private final CountDownLatch stopServiceReply = new CountDownLatch(1);
    private final CountDownLatch stopServiceFinished = new CountDownLatch(1);
    private final Object frameLock = new Object();

    private KeyPair keys;
    private String phoneId;
    private volatile String acceptedPackage = PKG_EASYRIDE;
    private volatile Socket video;
    private volatile Socket reverseControl;
    private volatile boolean frameRequested;
    private long lastVideoRequestNs;
    private long maxVideoRequestGapNs;
    private volatile boolean videoSendingStopped;
    private volatile boolean closed;
    private volatile IOException failure;
    private volatile Socket stopServiceSocket;
    private volatile boolean stopServiceAcknowledged;

    private volatile int negotiatedWidth = 800;
    private volatile int negotiatedHeight = 362;
    private volatile int negotiatedFps = 25;
    private volatile StreamProfile.Viewport contentViewport;
    private volatile long framesSent;
    private record ClockFormat(boolean includesDateTime, String channel) {}
    private volatile ClockFormat clockFormat = new ClockFormat(false, "");
    private volatile int dashboardSupportFunction;
    private volatile int dashboardSupportFunctionEx = -1;
    private volatile boolean captureConfigured;
    private volatile boolean firstFrameSent;
    private volatile boolean switchedFrontAfterConfig;
    private volatile boolean switchedFrontAfterFrame;

    EasyConnPxcConnection(Context context, P2pController.Route route, MirrorSession.Listener listener) {
        this.context = context.getApplicationContext();
        this.route = route;
        this.listener = listener;
    }

    int getNegotiatedWidth() { return negotiatedWidth; }
    int getNegotiatedHeight() { return negotiatedHeight; }
    int getNegotiatedFps() { return negotiatedFps; }
    StreamProfile.Viewport getContentViewport(int width, int height) {
        StreamProfile.Viewport viewport = contentViewport;
        if (viewport == null) return StreamProfile.Viewport.full(width, height);
        StreamProfile.Viewport clamped = StreamProfile.Viewport.clamped(
                viewport.left(), viewport.top(), viewport.right(), viewport.bottom(), width, height);
        return clamped != null ? clamped : StreamProfile.Viewport.full(width, height);
    }

    /** Pure parser shared with unit tests; aligns dimensions to even numbers. */
    static CaptureConfig parseCaptureConfig(byte[] body) throws IOException {
        if (body == null || body.length < 4) {
            throw new IOException("亿连媒体配置长度不足");
        }
        ByteBuffer buf = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
        int rawW = buf.getShort(0) & 0xFFFF;
        int rawH = buf.getShort(2) & 0xFFFF;
        if (rawW < 240 || rawW > 1920 || rawH < 200 || rawH > 1080) {
            throw new IOException("仪表上报尺寸超出范围：" + rawW + "×" + rawH);
        }
        int alignedW = rawW & ~1;
        int alignedH = (rawH % 2 == 0) ? rawH : (rawH + 1);
        int reportedFps = body.length >= 8 ? buf.getInt(4) : 0;
        int fps = (reportedFps >= 1 && reportedFps <= 60) ? reportedFps : ((alignedW == 800 && alignedH <= 480) ? 25 : 30);
        int rawEncoder = body.length >= 12 ? buf.getInt(8) : 2;
        int encoder = rawEncoder == 0 ? 1 : rawEncoder;
        byte ext = body.length >= 30 ? body[29] : 0;
        return new CaptureConfig(alignedW, alignedH, fps, encoder, ext);
    }

    static byte[] buildCaptureReply(CaptureConfig cfg) {
        ByteBuffer buffer = ByteBuffer.allocate(cfg.extFlag() == 0 ? 8 : 9).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(cfg.encoder())
                .putShort((short) cfg.width())
                .putShort((short) cfg.height());
        if (cfg.extFlag() != 0) buffer.put(cfg.extFlag());
        return buffer.array();
    }

    static ExtendConfig parseExtendConfig(byte[] body, int frameWidth, int frameHeight) {
        if (body == null || body.length == 0 || frameWidth <= 0 || frameHeight <= 0) {
            return new ExtendConfig(null, null, 0, false);
        }
        try {
            JSONObject root = new JSONObject(new String(body, StandardCharsets.UTF_8));
            int supportFunction = root.optInt("supportFunction", 0);
            JSONObject viewAreaConfig = root.optJSONObject("viewAreaConfig");
            if (viewAreaConfig == null) {
                return new ExtendConfig(null, null, supportFunction, false);
            }
            JSONArray viewAreas = viewAreaConfig.optJSONArray("viewAreas");
            JSONObject selected = viewAreas == null ? null : viewAreas.optJSONObject(0);
            StreamProfile.Viewport displayRect = null;
            StreamProfile.Viewport safeRect = null;
            if (selected != null) {
                int originX = selected.optInt("originX", 0);
                int originY = selected.optInt("originY", 0);
                int areaW = Math.min(selected.optInt("width", 0), frameWidth);
                int areaH = Math.min(selected.optInt("height", 0), frameHeight);
                if (areaW > 0 && areaH > 0) {
                    displayRect = StreamProfile.Viewport.clamped(
                            originX, originY, originX + areaW, originY + areaH, frameWidth, frameHeight);
                }
                JSONObject safe = selected.optJSONObject("safeArea");
                if (displayRect != null && safe != null) {
                    int safeW = safe.optInt("width", 0);
                    int safeH = safe.optInt("height", 0);
                    if (safeW > 0 && safeH > 0) {
                        int safeLeft = displayRect.left() + safe.optInt("originX", 0);
                        int safeTop = displayRect.top() + safe.optInt("originY", 0);
                        safeRect = StreamProfile.Viewport.clampedIn(
                                safeLeft, safeTop, safeLeft + safeW, safeTop + safeH, displayRect);
                    }
                }
            }
            return new ExtendConfig(displayRect, safeRect, supportFunction, true);
        } catch (Exception ignored) {
            return new ExtendConfig(null, null, 0, false);
        }
    }

    static byte[] buildExtendReply(ExtendConfig cfg) throws org.json.JSONException {
        JSONObject reply = new JSONObject();
        if (cfg.hasViewAreaConfig()) {
            reply.put("viewAreaConfig", new JSONObject().put("state", 0));
        }
        reply.put("supportFunction", cfg.supportFunction());
        return reply.toString().getBytes(StandardCharsets.UTF_8);
    }

    void start() throws Exception {
        loadIdentity();
        for (int port : new int[]{PORT_CONTROL, PORT_MEDIA, PORT_VIDEO}) {
            ServerSocket server = track(new ServerSocket());
            server.setReuseAddress(true);
            try {
                server.bind(new InetSocketAddress(route.local(), port));
            } catch (BindException e) {
                throw new IOException("亿连 TCP " + port + " 被占用，请退出官方亿连/MOTO-HUB 后重试", e);
            }
            threads.execute(() -> accept(server, port));
        }
        listener.log("亿连 PXC 已监听 " + route.local().getHostAddress() + ":10920/10921/10922");
        listener.stats("亿连仪表 Wi-Fi 已连接 · 正在探测 EasyConn");

        probe();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!closed && failure == null &&
                (identified.getCount() != 0 || configured.getCount() != 0 ||
                 mediaStarted.getCount() != 0 || videoArrived.getCount() != 0)) {
            if (System.nanoTime() >= deadline) {
                throw new SocketTimeoutException(
                        "亿连协商超时（身份=" + (identified.getCount() == 0) +
                        " 尺寸=" + (configured.getCount() == 0) +
                        " 开流=" + (mediaStarted.getCount() == 0) +
                        " 视频通道=" + (videoArrived.getCount() == 0) + "），请保持仪表停在投屏界面");
            }
            Thread.sleep(50);
        }
        check();
        listener.log("亿连 PXC 协商完成：" + negotiatedWidth + "×" + negotiatedHeight + "@" + negotiatedFps + "fps，等待逐帧拉取");
    }

    private void probe() throws Exception {
        NsdEndpoint nsd = discoverNsd(2200);
        Inet4Address targetIp = route.remote();
        List<Integer> ports = new ArrayList<>();
        List<String> packages = new ArrayList<>();

        if (nsd != null && nsd.address() != null && nsd.address().equals(targetIp)) {
            if (nsd.port() > 0 && nsd.port() <= 65535) ports.add(nsd.port());
            if (nsd.packageName() != null && !nsd.packageName().isBlank()) packages.add(nsd.packageName());
            listener.log("mDNS 发现 _EasyConn._tcp. → " + targetIp.getHostAddress() + ":" + nsd.port() + " (" + nsd.packageName() + ")");
        } else if (nsd != null) {
            listener.log("忽略 mDNS 记录，地址与已确认仪表 "
                    + targetIp.getHostAddress() + " 不一致");
        }
        if (!ports.contains(PORT_PROBE_DEFAULT)) ports.add(PORT_PROBE_DEFAULT);
        for (String fallbackPkg : PROBE_PACKAGES) {
            if (!packages.contains(fallbackPkg)) packages.add(fallbackPkg);
        }
        String selfPkg = context.getPackageName();
        if (!packages.contains(selfPkg)) packages.add(selfPkg);

        IOException lastError = null;
        for (int attempt = 0; attempt < 2 && !closed; attempt++) {
            for (int port : ports) {
                for (String pkg : packages) {
                    if (closed) throw new IOException("会话已停止");
                    try {
                        if (sendProbeOnce(targetIp, port, pkg)) {
                            acceptedPackage = pkg;
                            listener.log("仪表接受投屏探测：" + targetIp.getHostAddress() + ":" + port + " (" + pkg + ")");
                            return;
                        }
                    } catch (IOException e) {
                        lastError = e;
                    }
                }
            }
            if (attempt == 0) {
                // Fallback sweep across EasyConn range 10915..10935 if 10930 failed
                for (int p = 10915; p <= 10935 && !closed; p++) {
                    if (p == PORT_PROBE_DEFAULT || p == PORT_VIDEO || p == PORT_MEDIA || p == PORT_CONTROL) continue;
                    try {
                        if (sendProbeOnce(targetIp, p, packages.get(0))) {
                            acceptedPackage = packages.get(0);
                            listener.log("端口扫描命中 EasyConn：" + targetIp.getHostAddress() + ":" + p);
                            return;
                        }
                    } catch (IOException e) {
                        lastError = e;
                    }
                }
                Thread.sleep(600);
            }
        }
        throw lastError != null ? lastError : new IOException("未收到仪表 EasyConn 探测应答（" + targetIp.getHostAddress() + ":10930）");
    }

    private boolean sendProbeOnce(Inet4Address targetIp, int port, String pkg) throws IOException {
        ProbeResult result = probeOnce(route, targetIp, port, pkg, null);
        if (!result.accepted()) {
            listener.log("探测 " + port + " 未接受：" + result.detail());
        }
        return result.accepted();
    }

    /**
     * Probes an EasyConn endpoint and returns the local address the kernel actually used.
     * Hotspot mode starts with a wildcard route, so this is the evidence that both the probe
     * and the later PXC session use the hotspot interface that reached the confirmed dashboard.
     */
    static Inet4Address probePxcLocal(P2pController.Route route, int port) {
        return probePxcLocal(route, port, null);
    }

    static Inet4Address probePxcLocal(
            P2pController.Route route,
            int port,
            ProbeCancellation cancellation
    ) {
        for (String pkg : PROBE_PACKAGES) {
            if (cancellation != null && cancellation.isCancelled()) return null;
            try {
                ProbeResult result = probeOnce(route, route.remote(), port, pkg, cancellation);
                if (result.accepted() && result.localAddress() != null) {
                    return result.localAddress();
                }
            } catch (IOException ignored) {
            }
        }
        return null;
    }

    private static ProbeResult probeOnce(
            P2pController.Route route,
            Inet4Address targetIp,
            int port,
            String pkg,
            ProbeCancellation cancellation
    ) throws IOException {
        try (Socket s = new Socket()) {
            if (cancellation != null) {
                cancellation.onSocket(s);
                if (cancellation.isCancelled()) throw new IOException("探测已取消");
            }
            if (route.network() != null) route.network().bindSocket(s);
            s.bind(new InetSocketAddress(route.local(), 0));
            if (cancellation != null && cancellation.isCancelled()) throw new IOException("探测已取消");
            s.connect(new InetSocketAddress(targetIp, port), 2500);
            if (cancellation != null && cancellation.isCancelled()) throw new IOException("探测已取消");
            InetAddress local = s.getLocalAddress();
            Inet4Address local4 = local instanceof Inet4Address address && !address.isAnyLocalAddress()
                    ? address : null;
            s.setSoTimeout(3000);
            String payload = new JSONObject()
                    .put("phoneType", "Android")
                    .put("packageName", pkg)
                    .toString();
            s.getOutputStream().write(TailingProtocol.message(0x70000010, payload));
            s.getOutputStream().flush();
            if (cancellation != null && cancellation.isCancelled()) throw new IOException("探测已取消");
            TailingProtocol.Message reply = TailingProtocol.read(s.getInputStream(), true);
            String text = new String(reply.payload(), StandardCharsets.UTF_8);
            boolean accepted = reply.command() == 0x70000011
                    && new JSONObject(text).optBoolean("status");
            return new ProbeResult(accepted, text, local4);
        } catch (IOException error) {
            throw error;
        } catch (Exception error) {
            throw new IOException(error);
        } finally {
            if (cancellation != null) cancellation.onSocket(null);
        }
    }

    private NsdEndpoint discoverNsd(long timeoutMs) {
        try {
            NsdManager nsd = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
            if (nsd == null) return null;
            CompletableFuture<NsdEndpoint> future = new CompletableFuture<>();
            NsdManager.DiscoveryListener dl = new NsdManager.DiscoveryListener() {
                @Override public void onDiscoveryStarted(String regType) {}
                @Override public void onServiceFound(NsdServiceInfo info) {
                    if (future.isDone()) return;
                    try {
                        nsd.resolveService(info, new NsdManager.ResolveListener() {
                            @Override public void onResolveFailed(NsdServiceInfo si, int code) {}
                            @Override public void onServiceResolved(NsdServiceInfo si) {
                                InetAddress host = si.getHost();
                                Inet4Address v4 = (host instanceof Inet4Address a && !a.isLoopbackAddress()) ? a : null;
                                String pkg = null;
                                Map<String, byte[]> attrs = si.getAttributes();
                                if (attrs != null) {
                                    byte[] raw = attrs.get("packagename");
                                    if (raw == null) raw = attrs.get("packageName");
                                    if (raw != null) pkg = new String(raw, StandardCharsets.UTF_8).trim();
                                }
                                if (v4 != null || (pkg != null && !pkg.isEmpty())) {
                                    future.complete(new NsdEndpoint(v4, si.getPort(), pkg));
                                }
                            }
                        });
                    } catch (Exception ignored) {}
                }
                @Override public void onServiceLost(NsdServiceInfo info) {}
                @Override public void onDiscoveryStopped(String serviceType) {}
                @Override public void onStartDiscoveryFailed(String serviceType, int code) { future.complete(null); }
                @Override public void onStopDiscoveryFailed(String serviceType, int code) {}
            };
            nsd.discoverServices("_EasyConn._tcp.", NsdManager.PROTOCOL_DNS_SD, dl);
            try {
                return future.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
                return null;
            } finally {
                try { nsd.stopServiceDiscovery(dl); } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {
            return null;
        }
    }

    private void accept(ServerSocket server, int port) {
        try {
            while (!closed) {
                Socket accepted = server.accept();
                InetAddress peer = accepted.getInetAddress();
                if (!route.remote().equals(peer)) {
                    listener.log("拒绝非已确认仪表的回连 TCP " + port + " (" + peer.getHostAddress() + ")");
                    try {
                        accepted.close();
                    } catch (IOException ignored) {
                    }
                    continue;
                }
                Socket s = track(accepted);
                s.setTcpNoDelay(true);
                s.setSoTimeout(0);
                listener.log("仪表回连 TCP " + port + " (" + s.getInetAddress().getHostAddress() + ")");
                if (port == PORT_VIDEO) {
                    if (video != null) { s.close(); continue; }
                    video = s;
                    videoArrived.countDown();
                    threads.execute(() -> readVideoRequests(s));
                } else if (port == PORT_MEDIA) {
                    threads.execute(() -> handleMedia(s));
                } else {
                    threads.execute(() -> handleControl(s));
                }
            }
        } catch (Exception e) {
            fail(e);
        }
    }

    private void handleControl(Socket s) {
        try {
            InputStream in = s.getInputStream();
            while (!closed) {
                TailingProtocol.Message m = TailingProtocol.read(in, true);
                int cmd = m.command();
                switch (cmd) {
                    case 0x10000:
                    case 0x10690:
                    case 0x10740:
                    case 0x10040:
                    case 0x10780:
                    case 0x70000000:
                        sendControl(s, cmd + 1, null);
                        break;
                    case 0x20000:
                        sendControl(s, cmd + 1, null);
                        reverseControl = s;
                        threads.execute(() -> keepaliveLoop(s));
                        trySendSwitchFront(false);
                        trySendSwitchFront(true);
                        break;
                    case 0x10010: {
                        JSONObject info = new JSONObject(new String(m.payload(), StandardCharsets.UTF_8));
                        String huName = info.optString("HUName", info.optString("huName", "EasyConn"));
                        String huid = info.optString("HUID", info.optString("huid", ""));
                        if (huid.isEmpty()) throw new IOException("仪表身份缺少 HUID");
                        dashboardSupportFunction = info.optInt("supportFunction", 0);
                        dashboardSupportFunctionEx = info.has("supportFunctionEx")
                                ? info.optInt("supportFunctionEx", 0) : -1;
                        String channel = info.optString("channel", "");
                        clockFormat = new ClockFormat(info.optBoolean("supportSyncCorrectTime"), channel);
                        String carBrand = info.optString("carBrand", "");
                        String carModel = info.optString("carModel", "");
                        sendControl(s, cmd + 1, buildPhoneInfo(huid));
                        identified.countDown();
                        listener.log("仪表身份已验证：" + huName +
                                " (HUID=" + huid.substring(0, Math.min(8, huid.length())) + "…" +
                                "，channel=" + (channel.isEmpty() ? "-" : channel) +
                                "，车型=" + joinVehicle(carBrand, carModel) + ")");
                        if (VRX150_CHANNEL.equals(channel)) {
                            listener.log("PXC 仪表校时能力 supportSyncCorrectTime="
                                    + (info.has("supportSyncCorrectTime") ? clockFormat.includesDateTime() : "未提供")
                                    + "，currentHUTime=" + info.optLong("currentHUTime", -1));
                        }
                        break;
                    }
                    case 0x103e0: {
                        String sn = "";
                        try {
                            sn = new JSONObject(new String(m.payload(), StandardCharsets.UTF_8)).optString("sn", "");
                        } catch (Exception ignored) {}
                        sendControl(s, cmd + 1, null);
                        String ok = new JSONObject()
                                .put("isOk", true)
                                .put("errCode", 0)
                                .put("errMsg", "")
                                .put("id", sn)
                                .put("client_set", "easy_conn")
                                .toString();
                        sendControl(s, 0x201c0, ok);
                        listener.log("仪表 SN 校验已回应通过");
                        break;
                    }
                    case 0x10450: {
                        ClockFormat format = clockFormat;
                        String reply = timeReply(format.includesDateTime(), format.channel(),
                                System.currentTimeMillis(), TimeZone.getDefault());
                        sendControl(s, cmd + 1, reply);
                        listener.log("已回复 PXC 仪表时间查询（0x10450 → 0x10451，已发送 "
                                + framesSent + " 帧，查询载荷 " + m.payload().length + " 字节）" + reply);
                        break;
                    }
                    case 0x20151:
                        if (s == stopServiceSocket) {
                            stopServiceAcknowledged = true;
                            stopServiceReply.countDown();
                        }
                        break;
                    case 0x0:
                    case 0x70000001:
                    case 0x20591:
                    case 0x20021:
                    case 0x20031:
                    case 0x80000010:
                        break;
                    default:
                        if (needsGenericAck(cmd)) {
                            sendControl(s, cmd + 1, null);
                            listener.log("控制通道扩展命令 0x" + Integer.toHexString(cmd) + " 已默认应答");
                        }
                        break;
                }
            }
        } catch (Exception e) {
            if (!videoSendingStopped || s == reverseControl) fail(e);
        }
    }

    private void handleMedia(Socket s) {
        try {
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            while (!closed) {
                TailingProtocol.Auxiliary req = TailingProtocol.readAuxiliary(in);
                int cmd = req.command();
                int token = req.token();
                switch (cmd) {
                    case 16: {
                        CaptureConfig cfg = parseCaptureConfig(req.payload());
                        negotiatedWidth = cfg.width();
                        negotiatedHeight = cfg.height();
                        negotiatedFps = Math.max(15, Math.min(30, cfg.fps()));
                        contentViewport = null;
                        sendAuxiliary(s, out, 17, token, buildCaptureReply(cfg));
                        captureConfigured = true;
                        trySendSwitchFront(false);
                        configured.countDown();
                        listener.log("仪表协商画布：" + cfg.width() + "×" + cfg.height() + "@" + negotiatedFps
                                + "fps (enc=" + cfg.encoder() + ", ext=" + cfg.extFlag() + ")");
                        break;
                    }
                    case 48: {
                        byte[] ver = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(3).putInt(1).array();
                        sendAuxiliary(s, out, 49, token, ver);
                        break;
                    }
                    case 64:
                        sendAuxiliary(s, out, 65, token, null);
                        break;
                    case 96:
                    {
                        byte[] body = req.payload();
                        ExtendConfig ext = parseExtendConfig(body, negotiatedWidth, negotiatedHeight);
                        contentViewport = ext.contentViewport();
                        sendAuxiliary(s, out, 97, token, buildExtendReply(ext));
                        String raw = body == null ? "" : new String(body, StandardCharsets.UTF_8).replaceAll("\\s+", " ");
                        if (raw.length() > 240) raw = raw.substring(0, 240) + "…";
                        listener.log("仪表扩展配置(0x60)："
                                + (ext.contentViewport() != null
                                        ? "有效区=" + formatViewport(ext.contentViewport())
                                                + (ext.safeRect() != null && ext.displayRect() != null
                                                        ? " (display=" + formatViewport(ext.displayRect()) + ")" : "")
                                        : "无裁剪区")
                                + "，supportFunction=" + ext.supportFunction()
                                + (raw.isEmpty() ? "" : "，raw=" + raw));
                        break;
                    }
                    case 112:
                        sendAuxiliary(s, out, 113, token, null);
                        mediaStarted.countDown();
                        listener.log("仪表已请求开流（112 → 113）");
                        break;
                    case 32:
                        break;
                    default:
                        sendAuxiliary(s, out, 32514, token, null);
                        break;
                }
            }
        } catch (Exception e) {
            if (!videoSendingStopped) fail(e);
        }
    }

    private static void sendAuxiliary(Socket s, OutputStream out, int command, int token, byte[] payload) throws IOException {
        synchronized (s) {
            out.write(TailingProtocol.auxiliary(command, token, payload));
            out.flush();
        }
    }

    private void readVideoRequests(Socket s) {
        try {
            InputStream in = s.getInputStream();
            while (!closed) {
                TailingProtocol.Auxiliary req = TailingProtocol.readAuxiliary(in);
                if (req.command() == 114) {
                    synchronized (frameLock) {
                        long now = System.nanoTime();
                        if (lastVideoRequestNs != 0) {
                            maxVideoRequestGapNs = Math.max(maxVideoRequestGapNs, now - lastVideoRequestNs);
                        }
                        lastVideoRequestNs = now;
                        frameRequested = true;
                        frameLock.notifyAll();
                    }
                }
            }
        } catch (Exception e) {
            if (!videoSendingStopped) fail(e);
        }
    }

    boolean hasVideoRequest() throws IOException {
        check();
        return frameRequested;
    }

    long takeMaxVideoRequestGapNs() {
        synchronized (frameLock) {
            long observedGap = lastVideoRequestNs == 0 ? 0 : System.nanoTime() - lastVideoRequestNs;
            long maxGap = Math.max(observedGap, maxVideoRequestGapNs);
            maxVideoRequestGapNs = 0;
            return maxGap;
        }
    }

    void sendAvc(byte[] annexB) throws IOException {
        check();
        Socket s = video;
        if (s == null) throw new IOException("亿连视频通道未连接");
        if (annexB == null || annexB.length <= 4) return;
        long deadline = System.currentTimeMillis() + 10_000L;
        synchronized (frameLock) {
            while (!closed && failure == null && !videoSendingStopped && !frameRequested) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) throw new SocketTimeoutException("等待仪表逐帧拉取超时（10s）");
                try {
                    frameLock.wait(Math.min(left, 200));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("已中断");
                }
            }
            check();
            if (videoSendingStopped) throw new InterruptedIOException("已停止视频发送");
            frameRequested = false;
        }
        OutputStream out = s.getOutputStream();
        byte[] lenPrefix = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(annexB.length).array();
        synchronized (s) {
            out.write(lenPrefix);
            out.write(annexB);
            out.flush();
        }
        framesSent++;
        if (framesSent == 1) {
            firstFrameSent = true;
            trySendSwitchFront(true);
        }
        if (framesSent <= 3) listener.log("亿连已推送第 " + framesSent + " 帧 (" + annexB.length + " B)");
        else if (framesSent % 120 == 0) {
            listener.logPerformance("亿连已推送第 " + framesSent + " 帧 (" + annexB.length + " B)");
        }
    }

    private void keepaliveLoop(Socket s) {
        try {
            while (!closed && !s.isClosed()) {
                Thread.sleep(1000);
                if (!closed) sendControl(s, 0x70000000, null);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            fail(e);
        }
    }

    private void trySendSwitchFront(boolean afterFrame) {
        Socket ctrl = reverseControl;
        if (ctrl == null || closed || failure != null) return;
        if (afterFrame) {
            if (!firstFrameSent || switchedFrontAfterFrame) return;
            switchedFrontAfterFrame = true;
        } else {
            if (!captureConfigured || switchedFrontAfterConfig) return;
            switchedFrontAfterConfig = true;
        }
        try {
            sendControl(ctrl, 0x201d0, null);
            listener.log("→ 已发 0x000201d0 SWITCH_FRONT（" + (afterFrame ? "首帧后" : "配置后") + "）");
        } catch (IOException e) {
            if (afterFrame) switchedFrontAfterFrame = false;
            else switchedFrontAfterConfig = false;
            fail(e);
        }
    }

    private static boolean needsGenericAck(int command) {
        if ((command & 0x80000000) != 0 || (command & 0x60000000) == 0x60000000) return false;
        switch (command) {
            case 0x40010:
            case 0x30020:
            case 0x30030:
            case 0x30040:
            case 0x102b0:
                return false;
            default:
                return (command & 1) == 0;
        }
    }

    static String timeReply(boolean includesDateTime, String channel, long now, TimeZone zone) throws org.json.JSONException {
        JSONObject reply = new JSONObject().put("time", now)
                .put("currentTime", now + zone.getOffset(now))
                .put("currentTimeZone", zone.getID());
        if (includesDateTime) {
            String pattern = "21312".equals(channel) || "21313".equals(channel)
                    ? "dd:MM:yyyy HH:mm:ss:SSS" : "dd.MM.yyyy HH:mm:ss:SSS";
            SimpleDateFormat formatter = new SimpleDateFormat(pattern, Locale.US);
            formatter.setTimeZone(zone);
            reply.put("dateTime", formatter.format(new Date(now)));
        }
        return reply.toString();
    }

    private static String formatViewport(StreamProfile.Viewport v) {
        return v.left() + "," + v.top() + "+" + v.width() + "×" + v.height();
    }

    private void sendControl(Socket s, int command, String json) throws IOException {
        synchronized (s) {
            s.getOutputStream().write(TailingProtocol.message(command, json));
            s.getOutputStream().flush();
        }
    }

    private String buildPhoneInfo(String huid) throws Exception {
        Cipher rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        rsa.init(Cipher.ENCRYPT_MODE, keys.getPrivate());
        byte[] identity = huid.getBytes(StandardCharsets.UTF_8);
        if (identity.length > 117) throw new IOException("仪表 HUID 长度异常");
        byte[] sig = rsa.doFinal(identity);
        boolean easyRidePackage = PKG_EASYRIDE.equals(acceptedPackage);
        JSONObject info = new JSONObject()
                .put("pxcVersion", "1.0.2")
                .put("phoneUUID", phoneId)
                .put("phoneBrand", Build.BRAND)
                .put("phoneModel", Build.MODEL)
                .put("phoneOsVersion", Integer.toString(Build.VERSION.SDK_INT))
                .put("phoneOs", "Android")
                .put("package", acceptedPackage)
                .put("versionCode", easyRidePackage ? 37 : BuildConfig.VERSION_CODE)
                .put("token", 0)
                .put("pubkey", Base64.encodeToString(keys.getPublic().getEncoded(), Base64.NO_WRAP))
                .put("encryptedHUID", Base64.encodeToString(sig, Base64.NO_WRAP))
                .put("bluetoothName", "")
                .put("supportH264IFrame", true)
                .put("supportFunction", dashboardSupportFunction)
                .put("appVersionFingerPrint", easyRidePackage ? "5.2.0" : "carwithin");
        if (dashboardSupportFunctionEx >= 0) info.put("supportFunctionEx", dashboardSupportFunctionEx);
        return info.toString();
    }

    private static String joinVehicle(String brand, String model) {
        String b = brand == null ? "" : brand.trim();
        String m = model == null ? "" : model.trim();
        if (b.isEmpty()) return m.isEmpty() ? "-" : m;
        if (m.isEmpty()) return b;
        return b + " " + m;
    }

    private void loadIdentity() throws Exception {
        synchronized (EasyConnPxcConnection.class) {
            SharedPreferences prefs = context.getSharedPreferences("easyconn_identity", Context.MODE_PRIVATE);
            String pub = prefs.getString("public", null);
            String priv = prefs.getString("private", null);
            if (pub != null && priv != null) {
                KeyFactory f = KeyFactory.getInstance("RSA");
                keys = new KeyPair(
                        f.generatePublic(new X509EncodedKeySpec(Base64.decode(pub, Base64.NO_WRAP))),
                        f.generatePrivate(new PKCS8EncodedKeySpec(Base64.decode(priv, Base64.NO_WRAP))));
            } else {
                KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
                g.initialize(1024);
                keys = g.generateKeyPair();
            }
            phoneId = prefs.getString("phone_id", null);
            if (phoneId == null) phoneId = UUID.randomUUID().toString();
            prefs.edit()
                    .putString("public", Base64.encodeToString(keys.getPublic().getEncoded(), Base64.NO_WRAP))
                    .putString("private", Base64.encodeToString(keys.getPrivate().getEncoded(), Base64.NO_WRAP))
                    .putString("phone_id", phoneId)
                    .apply();
        }
    }

    private <T extends Closeable> T track(T c) throws IOException {
        resources.add(c);
        if (closed) {
            c.close();
            throw new IOException("亿连会话已停止");
        }
        return c;
    }

    void cancelVideoRead() {
        synchronized (frameLock) {
            frameLock.notifyAll();
        }
        Socket s = video;
        if (s != null) {
            try { s.shutdownInput(); } catch (IOException ignored) {}
        }
    }

    void finishMedia() {
        Socket ctrl = reverseControl;
        if (!closed && ctrl != null) {
            try { sendControl(ctrl, 0x20590, "{\"control\":0}"); } catch (IOException ignored) {}
        }
    }

    boolean requestServiceStop() {
        Socket ctrl = reverseControl;
        if (closed || failure != null || ctrl == null) return false;
        synchronized (frameLock) {
            if (videoSendingStopped) return true;
            videoSendingStopped = true;
            frameLock.notifyAll();
        }
        try {
            threads.execute(() -> finishService(ctrl));
            return true;
        } catch (RejectedExecutionException ignored) {
            return false;
        }
    }

    private void finishService(Socket ctrl) {
        stopServiceSocket = ctrl;
        try {
            sendControl(ctrl, 0x20150, null);
            stopServiceReply.await(600, TimeUnit.MILLISECONDS);
            listener.log(stopServiceAcknowledged
                    ? "仪表已确认退出投屏（0x20150 → 0x20151）"
                    : "已发送仪表退出投屏（0x20150），未收到确认");
        } catch (IOException error) {
            listener.log("发送仪表退出投屏失败：" + error.getMessage());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } finally {
            Socket s = video;
            if (s != null) {
                try { s.close(); } catch (IOException ignored) {}
            }
            stopServiceFinished.countDown();
        }
    }

    void awaitServiceStop() {
        try {
            stopServiceFinished.await(1, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    private void check() throws IOException {
        if (failure != null) throw failure;
        if (closed) throw new IOException("亿连会话已停止");
    }

    private void fail(Exception e) {
        if (!closed) {
            failure = (e instanceof IOException io) ? io : new IOException(e);
            synchronized (frameLock) { frameLock.notifyAll(); }
            close();
        }
    }

    @Override
    public void close() {
        closed = true;
        stopServiceReply.countDown();
        synchronized (frameLock) { frameLock.notifyAll(); }
        for (Closeable c : resources) {
            try { c.close(); } catch (IOException ignored) {}
        }
        threads.shutdownNow();
    }
}
