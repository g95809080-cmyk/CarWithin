package com.example.carwithin;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class RouteBindingPolicyTest {

    @Test
    public void changedQrWhileRequestInFlightIsStale() {
        assertTrue(RouteBindingPolicy.staleRoute(true, true, "m=21318&s=A", "m=21318&s=B"));
        assertFalse(RouteBindingPolicy.staleRoute(true, false, "m=21318&s=A", "m=21318&s=B"));
        assertFalse(RouteBindingPolicy.staleRoute(true, true, "m=21318&s=A", "m=21318&s=A"));
    }

    @Test
    public void oldRouteRefreshCannotRebindToNewQr() {
        String qrA = "m=21318&s=A";
        String qrB = "m=21318&s=B";
        String sessionA = RouteBindingPolicy.sessionKey(true, false, false, true, qrB, qrA);

        assertEquals(qrA, sessionA);
        assertFalse(RouteBindingPolicy.canAutoOutput(true, qrB, sessionA));
        assertFalse(RouteBindingPolicy.shouldSaveBinding(true, false, qrB, sessionA));
    }

    @Test
    public void explicitNewRequestCanBindCurrentQr() {
        String qrB = "m=21318&s=B";
        String sessionB = RouteBindingPolicy.sessionKey(true, true, true, false, qrB, "m=21318&s=A");

        assertEquals(qrB, sessionB);
        assertTrue(RouteBindingPolicy.canAutoOutput(true, qrB, sessionB));
        assertTrue(RouteBindingPolicy.shouldSaveBinding(true, true, qrB, sessionB));
    }
}
