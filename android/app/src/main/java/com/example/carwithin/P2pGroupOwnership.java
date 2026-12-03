package com.example.carwithin;

import android.content.Context;
import android.content.SharedPreferences;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

final class P2pGroupOwnership {
    private static final String HOTSPOT_PREFS = "p2p_hotspot_ownership";
    private static boolean hotspotInUse;

    private P2pGroupOwnership() {}

    static boolean claimHotspot() {
        if (hotspotInUse) return false;
        hotspotInUse = true;
        return true;
    }

    static boolean hotspotInUse() {
        return hotspotInUse;
    }

    static void releaseHotspot() {
        hotspotInUse = false;
    }

    static boolean matchesHotspot(
            String expectedSsid, String expectedPassword, boolean isGroupOwner,
            String networkName, String password
    ) {
        return isGroupOwner && !expectedSsid.isBlank() && !expectedPassword.isBlank()
                && expectedSsid.equals(networkName) && expectedPassword.equals(password);
    }

    static boolean saveHotspot(Context context, String ssid, String password) {
        return hotspotPrefs(context).edit()
                .putBoolean(credentialKey(ssid, password), true).commit();
    }

    static boolean matchesSavedHotspot(
            Context context, boolean isGroupOwner, String ssid, String password
    ) {
        if (!isGroupOwner || ssid.isBlank() || password.isBlank()) return false;
        return hotspotPrefs(context).getBoolean(credentialKey(ssid, password), false);
    }

    static void forgetHotspot(Context context, String ssid, String password) {
        hotspotPrefs(context).edit().remove(credentialKey(ssid, password)).apply();
    }

    private static SharedPreferences hotspotPrefs(Context context) {
        return context.getSharedPreferences(HOTSPOT_PREFS, Context.MODE_PRIVATE);
    }

    private static String credentialKey(String ssid, String password) {
        try {
            byte[] input = (ssid + "\0" + password).getBytes(StandardCharsets.UTF_8);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input);
            return "group." + Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    static boolean matchesClient(
            String expectedSsid, String expectedAddress, boolean isGroupOwner,
            String networkName, String ownerAddress
    ) {
        return !isGroupOwner && expectedSsid != null && !expectedSsid.isBlank()
                && expectedSsid.equals(networkName) && usableAddress(expectedAddress)
                && expectedAddress.equalsIgnoreCase(ownerAddress);
    }

    static boolean usableAddress(String address) {
        return address != null && address.matches("(?i)(?:[0-9a-f]{2}:){5}[0-9a-f]{2}")
                && !address.equalsIgnoreCase("02:00:00:00:00:00");
    }
}
