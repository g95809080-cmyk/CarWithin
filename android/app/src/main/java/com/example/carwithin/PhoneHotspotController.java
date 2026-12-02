package com.example.carwithin;

import android.annotation.SuppressLint;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.SoftApConfiguration;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Owns the phone-side Wi-Fi hotspot used by EasyConn's {@code status=2} provisioning mode.
 *
 * <p>Android's local-only hotspot is a controlled, app-scoped access point. Its credentials are
 * sent to the dashboard over BLE. The dashboard joins it and then reports its own address through
 * a {@code 0x53} notification. The AP interface is discovered by diffing IPv4 interfaces around
 * hotspot startup, so the BLE handshake is not answered until a real hotspot address exists and
 * both the probe and final PXC session are bound to that address.</p>
 */
@SuppressLint("MissingPermission")
public final class PhoneHotspotController {
    public record Credentials(
            String ssid,
            String password,
            String auth,
            Inet4Address local,
            String iface,
            int prefixLength
    ) {}

    public interface Listener {
        void log(String message);
        void ready(Credentials credentials);
        void failed(String message);
    }

    private static final long DISCOVERY_TIMEOUT_MS = 8_000;
    private static final long DISCOVERY_INTERVAL_MS = 250;

    private final Context context;
    private final Listener listener;
    private final WifiManager wifi;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable discoveryTick = this::discoverHotspotInterface;
    private final Set<String> baselineInterfaceNames = new HashSet<>();

    private WifiManager.LocalOnlyHotspotReservation reservation;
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
        this.context = context.getApplicationContext();
        this.listener = listener;
        this.wifi = (WifiManager) this.context.getSystemService(Context.WIFI_SERVICE);
    }

    public void start() {
        if (started) return;
        started = true;
        if (wifi == null) {
            fail("此手机无法创建 Wi-Fi 热点");
            return;
        }
        captureInterfaceBaseline();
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
                    fail("创建手机热点失败（reason=" + reason
                            + "），请确认 Wi-Fi 和定位已开启");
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
        beginInterfaceDiscovery();
    }

    /** Probe route bound to the real AP address discovered before the BLE handshake. */
    public P2pController.Route probeRoute(String carIp, String targetName) {
        return buildRoute(carIp, requireHotspotLocal(), targetName);
    }

    public boolean canRouteCandidate(String carIp, String mask) {
        return hotspotLocal != null && inHotspotSubnet(carIp, mask, hotspotLocal);
    }

    public boolean isConfirmedProbeAddress(String carIp, String mask, Inet4Address local) {
        return local != null
                && hotspotLocal != null
                && local.equals(hotspotLocal)
                && inHotspotSubnet(carIp, mask, local);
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
        if (!inHotspotSubnet(carIp, mask, confirmedLocal)) {
            throw new IllegalArgumentException(
                    "探测本机地址 " + confirmedLocal.getHostAddress()
                            + " 不在仪表 0x53 子网 " + carIp + "/" + mask + " 内"
            );
        }
        return buildRoute(carIp, confirmedLocal, targetName);
    }

    private Inet4Address requireHotspotLocal() {
        if (!ready || closed || hotspotLocal == null) {
            throw new IllegalStateException("手机热点接口尚未确认");
        }
        return hotspotLocal;
    }

    static boolean inReportedSubnet(String carIp, String mask, Inet4Address local) {
        if (local == null || local.isAnyLocalAddress() || local.isLoopbackAddress()) return false;
        long car = ipv4ToLong(carIp);
        long netmask = ipv4ToLong(mask);
        long localValue = ipv4ToLong(local.getHostAddress());
        if (car < 0 || netmask < 0 || localValue < 0 || !isContiguousMask(netmask)) return false;
        return (car & netmask) == (localValue & netmask);
    }

    private boolean inHotspotSubnet(String carIp, String mask, Inet4Address local) {
        return inHotspotSubnet(carIp, mask, local, hotspotPrefix);
    }

    static boolean inHotspotSubnet(
            String carIp,
            String mask,
            Inet4Address local,
            int apPrefix
    ) {
        long apMask = prefixToMask(apPrefix);
        if (apMask < 0) return false;
        long car = ipv4ToLong(carIp);
        long localValue = ipv4ToLong(local.getHostAddress());
        if (car < 0 || localValue < 0) return false;
        if ((car & apMask) != (localValue & apMask)) return false;
        long reported = ipv4ToLong(mask);
        if (reported >= 0 && isContiguousMask(reported)) {
            return (car & reported) == (localValue & reported);
        }
        return true;
    }

    private P2pController.Route buildRoute(
            String carIp,
            Inet4Address local,
            String targetName
    ) {
        if (!ready || closed) {
            throw new IllegalStateException("手机热点尚未就绪");
        }
        Inet4Address remote = parseIpv4(carIp);
        if (remote == null || remote.isAnyLocalAddress() || remote.isLoopbackAddress()) {
            throw new IllegalArgumentException("仪表回报的热点地址无效");
        }
        String name = targetName == null || targetName.isBlank() ? "EasyConn" : targetName.trim();
        Target target = new Target(name, "02:00:00:00:00:00");
        String iface = hotspotIface.isBlank() ? "wlan0" : hotspotIface;
        return new P2pController.Route(target, iface, local, remote, null);
    }

    private static boolean isNonHotspotInterface(String name) {
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        return lower.startsWith("rmnet")
                || lower.startsWith("ccmni")
                || lower.startsWith("pdp")
                || lower.startsWith("tun")
                || lower.startsWith("ppp")
                || lower.startsWith("p2p")
                || lower.startsWith("aware")
                || lower.startsWith("nan");
    }

    private void captureInterfaceBaseline() {
        baselineInterfaceNames.clear();
        try {
            for (NetworkInterface network : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (network == null || network.isLoopback()) continue;
                String name = network.getName();
                if (name != null && !name.isBlank()) {
                    baselineInterfaceNames.add(name);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void beginInterfaceDiscovery() {
        discovering = true;
        discoveryDeadline = SystemClock.elapsedRealtime() + DISCOVERY_TIMEOUT_MS;
        discoverHotspotInterface();
    }

    private void discoverHotspotInterface() {
        if (closed || ready || !discovering) return;
        HotspotInterface found = findHotspotInterface();
        if (found != null) {
            hotspotLocal = found.address();
            hotspotIface = found.name();
            hotspotPrefix = found.prefixLength();
            ready = true;
            discovering = false;
            listener.log("手机热点接口已确认：" + hotspotIface + " "
                    + hotspotLocal.getHostAddress() + "/" + hotspotPrefix);
            listener.ready(new Credentials(
                    pendingSsid,
                    pendingPassword,
                    pendingAuth,
                    hotspotLocal,
                    hotspotIface,
                    hotspotPrefix
            ));
            return;
        }
        if (SystemClock.elapsedRealtime() >= discoveryDeadline) {
            discovering = false;
            fail("无法确认手机热点接口，请关闭其他热点/VPN 后重试");
            return;
        }
        main.postDelayed(discoveryTick, DISCOVERY_INTERVAL_MS);
    }

    private HotspotInterface findHotspotInterface() {
        Set<String> staInterfaces = findStaInterfaces();
        List<HotspotInterface> fresh = new ArrayList<>();
        for (HotspotInterface candidate : allIpv4Interfaces()) {
            String name = candidate.name();
            String lower = name.toLowerCase(Locale.ROOT);
            if (isNonHotspotInterface(lower)) continue;
            if (staInterfaces.contains(name)) continue;
            if (baselineInterfaceNames.contains(name)) continue;
            fresh.add(candidate);
        }
        return chooseWifiInterface(fresh);
    }

    private static HotspotInterface chooseWifiInterface(List<HotspotInterface> candidates) {
        HotspotInterface onlyWifi = null;
        for (HotspotInterface candidate : candidates) {
            if (!isWifiLike(candidate.name())) continue;
            if (onlyWifi != null) return null;
            onlyWifi = candidate;
        }
        return onlyWifi;
    }

    private static boolean isWifiLike(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.contains("wlan")
                || lower.startsWith("ap")
                || lower.startsWith("softap")
                || lower.contains("wifi");
    }

    private Set<String> findStaInterfaces() {
        Set<String> names = new HashSet<>();
        ConnectivityManager manager =
                (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (manager == null) return names;
        try {
            for (Network network : manager.getAllNetworks()) {
                NetworkCapabilities capabilities = manager.getNetworkCapabilities(network);
                if (capabilities == null
                        || !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    continue;
                }
                LinkProperties properties = manager.getLinkProperties(network);
                if (properties != null
                        && properties.getInterfaceName() != null
                        && !properties.getInterfaceName().isBlank()) {
                    names.add(properties.getInterfaceName());
                }
            }
        } catch (Exception ignored) {
        }
        return names;
    }

    private static List<HotspotInterface> allIpv4Interfaces() {
        List<HotspotInterface> result = new ArrayList<>();
        try {
            for (NetworkInterface network : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (network == null || !network.isUp() || network.isLoopback()) continue;
                String name = network.getName();
                if (name == null || name.isBlank()) continue;
                for (InterfaceAddress address : network.getInterfaceAddresses()) {
                    if (address.getAddress() instanceof Inet4Address ipv4
                            && !ipv4.isAnyLocalAddress() && !ipv4.isLoopbackAddress()) {
                        result.add(new HotspotInterface(name, ipv4, address.getNetworkPrefixLength()));
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return result;
    }

    public void close() {
        if (closed) return;
        closed = true;
        main.removeCallbacks(discoveryTick);
        discovering = false;
        if (reservation != null) {
            closeReservation(reservation);
            reservation = null;
        }
        ready = false;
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

    private static Inet4Address parseIpv4(String value) {
        if (value == null || !value.trim().matches("\\d{1,3}(?:\\.\\d{1,3}){3}")) {
            return null;
        }
        try {
            for (String part : value.trim().split("\\.")) {
                if (Integer.parseInt(part) > 255) return null;
            }
            InetAddress parsed = InetAddress.getByName(value.trim());
            return parsed instanceof Inet4Address address ? address : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static long ipv4ToLong(String value) {
        if (value == null || !value.trim().matches("\\d{1,3}(?:\\.\\d{1,3}){3}")) {
            return -1;
        }
        long result = 0;
        for (String part : value.trim().split("\\.")) {
            int octet;
            try {
                octet = Integer.parseInt(part);
            } catch (NumberFormatException error) {
                return -1;
            }
            if (octet > 255) return -1;
            result = (result << 8) | octet;
        }
        return result;
    }

    private static boolean isContiguousMask(long mask) {
        if (mask == 0) return false;
        long inverted = (~mask) & 0xFFFFFFFFL;
        return (inverted & (inverted + 1)) == 0;
    }

    private static long prefixToMask(int prefix) {
        if (prefix <= 0 || prefix > 32) return -1;
        return prefix == 32
                ? 0xFFFFFFFFL
                : (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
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
        closed = true;
        main.removeCallbacks(discoveryTick);
        discovering = false;
        if (reservation != null) {
            closeReservation(reservation);
            reservation = null;
        }
        ready = false;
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
    private record HotspotInterface(String name, Inet4Address address, int prefixLength) {}
}
