package com.example.carwithin;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class P2pGroupOwnershipTest {
    @Test
    public void hotspotCleanupRequiresBothConfiguredCredentials() {
        assertTrue(P2pGroupOwnership.matchesHotspot(
                "DIRECT-CW-123456", "configured", true, "DIRECT-CW-123456", "configured"
        ));
        assertFalse(P2pGroupOwnership.matchesHotspot(
                "DIRECT-CW-123456", "configured", true, "DIRECT-CW-123456", "different"
        ));
        assertFalse(P2pGroupOwnership.matchesHotspot(
                "DIRECT-CW-123456", "configured", true, "DIRECT-CW-654321", "configured"
        ));
        assertFalse(P2pGroupOwnership.matchesHotspot(
                "", "", true, "DIRECT-xy-AndroidDefault", "some-passphrase"
        ));
        assertFalse(P2pGroupOwnership.matchesHotspot(
                "DIRECT-CW-123456", "configured", false, "DIRECT-CW-123456", "configured"
        ));
    }

    @Test
    public void clientCleanupRequiresExactNetworkAndKnownOwner() {
        assertTrue(P2pGroupOwnership.matchesClient(
                "DIRECT-xy-Dash", "11:22:33:44:55:66", false, "DIRECT-xy-Dash", "11:22:33:44:55:66"
        ));
        assertFalse(P2pGroupOwnership.matchesClient(
                "DIRECT-xy-Dash", "11:22:33:44:55:66", false, "DIRECT-xy-Dash", "aa:bb:cc:dd:ee:ff"
        ));
        assertFalse(P2pGroupOwnership.matchesClient(
                "DIRECT-xy-Dash", "11:22:33:44:55:66", false, "DIRECT-ab-Dash", "11:22:33:44:55:66"
        ));
        assertFalse(P2pGroupOwnership.matchesClient(
                "DIRECT-xy-Dash", "02:00:00:00:00:00", false, "DIRECT-xy-Dash", "02:00:00:00:00:00"
        ));
        assertFalse(P2pGroupOwnership.matchesClient(
                "DIRECT-xy-Dash", "11:22:33:44:55:66", true, "DIRECT-xy-Dash", "11:22:33:44:55:66"
        ));
    }

    @Test
    public void newHotspotCannotClaimWhilePreviousHotspotIsBeingReleased() {
        assertTrue(P2pGroupOwnership.claimHotspot());
        try {
            assertTrue(P2pGroupOwnership.hotspotInUse());
            assertFalse(P2pGroupOwnership.claimHotspot());
        } finally {
            P2pGroupOwnership.releaseHotspot();
        }
        assertFalse(P2pGroupOwnership.hotspotInUse());
    }
}
