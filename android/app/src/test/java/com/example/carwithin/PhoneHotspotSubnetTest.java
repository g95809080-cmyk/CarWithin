package com.example.carwithin;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.net.Inet4Address;
import java.net.InetAddress;

public class PhoneHotspotSubnetTest {
    @Test
    public void acceptsProbeAddressInsideReportedSubnet() throws Exception {
        assertTrue(PhoneHotspotController.inReportedSubnet(
                "192.168.43.254",
                "255.255.255.0",
                ipv4("192.168.43.1")
        ));
    }

    @Test
    public void rejectsProbeAddressOutsideReportedSubnet() throws Exception {
        assertFalse(PhoneHotspotController.inReportedSubnet(
                "192.168.43.254",
                "255.255.255.0",
                ipv4("10.0.0.1")
        ));
    }

    @Test
    public void usesReportedMaskInsteadOfAssumingSlash24() throws Exception {
        assertTrue(PhoneHotspotController.inReportedSubnet(
                "192.168.42.254",
                "255.255.254.0",
                ipv4("192.168.43.1")
        ));
    }

    @Test
    public void rejectsInvalidMaskWildcardAndLoopback() throws Exception {
        assertFalse(PhoneHotspotController.inReportedSubnet(
                "192.168.43.254",
                "255.0.255.0",
                ipv4("192.168.43.1")
        ));
        assertFalse(PhoneHotspotController.inReportedSubnet(
                "192.168.43.254",
                "255.255.255.0",
                ipv4("0.0.0.0")
        ));
        assertFalse(PhoneHotspotController.inReportedSubnet(
                "127.0.0.2",
                "255.0.0.0",
                ipv4("127.0.0.1")
        ));
    }

    @Test
    public void apPrefixIsRequiredEvenWhenReportedMaskIsBroader() throws Exception {
        assertFalse(PhoneHotspotController.inHotspotSubnet(
                "10.100.235.5",
                "255.255.0.0",
                ipv4("10.100.234.36"),
                24
        ));
        assertTrue(PhoneHotspotController.inHotspotSubnet(
                "10.100.234.50",
                "255.255.0.0",
                ipv4("10.100.234.36"),
                24
        ));
    }

    @Test
    public void reportedMaskCanNarrowTheApPrefix() throws Exception {
        assertFalse(PhoneHotspotController.inHotspotSubnet(
                "10.100.234.200",
                "255.255.255.128",
                ipv4("10.100.234.36"),
                24
        ));
        assertTrue(PhoneHotspotController.inHotspotSubnet(
                "10.100.234.50",
                "255.255.255.128",
                ipv4("10.100.234.36"),
                24
        ));
    }

    @Test
    public void missingMaskUsesDiscoveredApPrefix() throws Exception {
        assertTrue(PhoneHotspotController.inHotspotSubnet(
                "10.100.234.50",
                "",
                ipv4("10.100.234.36"),
                24
        ));
    }

    @Test
    public void generatedP2pCredentialsMatchAndroidDirectSpec() {
        for (int i = 0; i < 20; i++) {
            String ssid = PhoneHotspotController.generateP2pSsid();
            String passphrase = PhoneHotspotController.generateP2pPassphrase();
            assertTrue("unexpected SSID: " + ssid, PhoneHotspotController.isValidP2pNetworkName(ssid));
            assertTrue(ssid.startsWith("DIRECT-CW-"));
            assertEquals(8, passphrase.length());
            assertTrue(passphrase.matches("[a-z0-9]{8}"));
        }
        assertFalse(PhoneHotspotController.isValidP2pNetworkName("Easyconn_AP-1234"));
        assertFalse(PhoneHotspotController.isValidP2pNetworkName("DIRECT-1-short"));
    }

    @Test
    public void bleIpIncludedOnlyForP2pGroupCredentials() throws Exception {
        Inet4Address local = ipv4("192.168.49.1");
        PhoneHotspotController.Credentials p2p = new PhoneHotspotController.Credentials(
                "DIRECT-CW-123456",
                "abcd1234",
                "WPA2",
                local,
                "p2p-wlan0-0",
                24,
                PhoneHotspotController.Mode.P2P_GROUP
        );
        PhoneHotspotController.Credentials lohs = new PhoneHotspotController.Credentials(
                "AndroidShare_1234",
                "abcd1234",
                "WPA2",
                ipv4("10.100.234.36"),
                "wlan2",
                24,
                PhoneHotspotController.Mode.LOCAL_ONLY_HOTSPOT
        );
        assertEquals("192.168.49.1", p2p.bleIp());
        assertEquals("", lohs.bleIp());
    }

    private static Inet4Address ipv4(String value) throws Exception {
        return (Inet4Address) InetAddress.getByName(value);
    }
}
