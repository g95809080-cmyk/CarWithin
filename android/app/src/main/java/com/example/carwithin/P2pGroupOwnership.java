package com.example.carwithin;

final class P2pGroupOwnership {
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
