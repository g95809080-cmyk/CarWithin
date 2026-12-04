package com.example.carwithin;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;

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

/** IPv4 subnet math and OS interface discovery for PhoneHotspotController. */
final class HotspotSubnet {
    record HotspotInterface(String name, Inet4Address address, int prefixLength) {}

    private HotspotSubnet() {}

    static boolean isUsableIpv4(Inet4Address address) {
        return address != null && !address.isAnyLocalAddress() && !address.isLoopbackAddress();
    }

    static boolean sharesSubnet(Inet4Address local, int prefixLength, Inet4Address remote) {
        if (local == null || remote == null) return false;
        long mask = prefixToMask(prefixLength);
        return mask >= 0 && (ipv4ToLong(local) & mask) == (ipv4ToLong(remote) & mask);
    }

    static boolean inReportedSubnet(String carIp, String mask, Inet4Address local) {
        if (!isUsableIpv4(local)) return false;
        long car = ipv4ToLong(carIp);
        long netmask = ipv4ToLong(mask);
        if (car < 0 || netmask < 0 || !isContiguousMask(netmask)) return false;
        return (car & netmask) == (ipv4ToLong(local) & netmask);
    }

    static boolean inHotspotSubnet(String carIp, String mask, Inet4Address local, int apPrefix) {
        if (local == null) return false;
        long apMask = prefixToMask(apPrefix);
        if (apMask < 0) return false;
        long car = ipv4ToLong(carIp);
        if (car < 0) return false;
        long localValue = ipv4ToLong(local);
        if ((car & apMask) != (localValue & apMask)) return false;
        long reported = ipv4ToLong(mask);
        if (reported >= 0 && isContiguousMask(reported)) {
            return (car & reported) == (localValue & reported);
        }
        return true;
    }

    static Inet4Address parseIpv4(String value) {
        long numeric = ipv4ToLong(value);
        if (numeric < 0) return null;
        byte[] bytes = {
                (byte) (numeric >>> 24),
                (byte) (numeric >>> 16),
                (byte) (numeric >>> 8),
                (byte) numeric
        };
        try {
            return (Inet4Address) InetAddress.getByAddress(bytes);
        } catch (Exception ignored) {
            return null;
        }
    }

    static Set<String> captureInterfaceNames() {
        Set<String> names = new HashSet<>();
        try {
            for (NetworkInterface network : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (network == null || network.isLoopback()) continue;
                String name = network.getName();
                if (name != null && !name.isBlank()) {
                    names.add(name);
                }
            }
        } catch (Exception ignored) {
        }
        return names;
    }

    static HotspotInterface findHotspotInterface(Context context, Set<String> baselineInterfaceNames) {
        Set<String> staInterfaces = findStaInterfaces(context);
        List<HotspotInterface> fresh = new ArrayList<>();
        for (HotspotInterface candidate : allIpv4Interfaces()) {
            String name = candidate.name();
            if (isNonHotspotInterface(name.toLowerCase(Locale.ROOT))) continue;
            if (staInterfaces.contains(name)) continue;
            if (baselineInterfaceNames.contains(name)) continue;
            fresh.add(candidate);
        }
        return chooseWifiInterface(fresh);
    }

    static HotspotInterface findP2pInterface(String ifaceName, Inet4Address expectedIp) {
        if (!isUsableIpv4(expectedIp)) return null;
        try {
            if (ifaceName != null && !ifaceName.isBlank()) {
                HotspotInterface matched = matchInterfaceAddress(
                        NetworkInterface.getByName(ifaceName), expectedIp
                );
                if (matched != null) return matched;
            }
            for (NetworkInterface network : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (network == null) continue;
                String name = network.getName();
                if (name == null || !name.toLowerCase(Locale.ROOT).startsWith("p2p")) continue;
                HotspotInterface matched = matchInterfaceAddress(network, expectedIp);
                if (matched != null) return matched;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static HotspotInterface matchInterfaceAddress(
            NetworkInterface network,
            Inet4Address expectedIp
    ) {
        try {
            if (network == null || !network.isUp() || network.isLoopback()) return null;
            String name = network.getName();
            if (name == null || name.isBlank()) return null;
            for (InterfaceAddress address : network.getInterfaceAddresses()) {
                int prefix = address.getNetworkPrefixLength();
                if (expectedIp.equals(address.getAddress()) && prefix > 0 && prefix <= 30) {
                    return new HotspotInterface(name, expectedIp, prefix);
                }
            }
        } catch (Exception ignored) {
        }
        return null;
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

    private static boolean isNonHotspotInterface(String lowerName) {
        return lowerName.startsWith("rmnet")
                || lowerName.startsWith("ccmni")
                || lowerName.startsWith("pdp")
                || lowerName.startsWith("tun")
                || lowerName.startsWith("ppp")
                || lowerName.startsWith("p2p")
                || lowerName.startsWith("aware")
                || lowerName.startsWith("nan");
    }

    private static boolean isWifiLike(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.contains("wlan")
                || lower.startsWith("ap")
                || lower.startsWith("softap")
                || lower.contains("wifi");
    }

    private static Set<String> findStaInterfaces(Context context) {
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
                    if (address.getAddress() instanceof Inet4Address ipv4 && isUsableIpv4(ipv4)) {
                        result.add(new HotspotInterface(name, ipv4, address.getNetworkPrefixLength()));
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return result;
    }

    private static long ipv4ToLong(Inet4Address address) {
        byte[] bytes = address.getAddress();
        return ((bytes[0] & 0xFFL) << 24)
                | ((bytes[1] & 0xFFL) << 16)
                | ((bytes[2] & 0xFFL) << 8)
                | (bytes[3] & 0xFFL);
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
}
