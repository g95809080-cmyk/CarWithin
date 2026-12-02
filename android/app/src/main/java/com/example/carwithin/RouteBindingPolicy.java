package com.example.carwithin;

/** Decides whether a route may inherit or replace the QR identity binding. */
public final class RouteBindingPolicy {
    private RouteBindingPolicy() {}

    public static boolean staleRoute(
            boolean easyConn,
            boolean requestInFlight,
            String pendingQrKey,
            String currentQrKey
    ) {
        return easyConn && requestInFlight
                && currentQrKey != null && !currentQrKey.isBlank()
                && !currentQrKey.equals(pendingQrKey == null ? "" : pendingQrKey);
    }

    /**
     * A new request may bind only with explicit confirmation or a matching target.
     * A refresh keeps the binding captured when that connection session was accepted.
     */
    public static String sessionKey(
            boolean easyConn,
            boolean newRequest,
            boolean confirmed,
            boolean targetMatches,
            String currentQrKey,
            String previousSessionKey
    ) {
        if (!easyConn) return "";
        if (newRequest) {
            if (confirmed || targetMatches) return currentQrKey == null ? "" : currentQrKey;
            return "";
        }
        return previousSessionKey == null ? "" : previousSessionKey;
    }

    public static boolean canAutoOutput(boolean easyConn, String currentQrKey, String sessionKey) {
        if (!easyConn || currentQrKey == null || currentQrKey.isBlank()) return true;
        return currentQrKey.equals(sessionKey == null ? "" : sessionKey);
    }

    public static boolean shouldSaveBinding(
            boolean easyConn,
            boolean newRequest,
            String currentQrKey,
            String sessionKey
    ) {
        if (!easyConn) return true;
        if (sessionKey == null || sessionKey.isBlank()) return false;
        return newRequest || sessionKey.equals(currentQrKey == null ? "" : currentQrKey);
    }
}
