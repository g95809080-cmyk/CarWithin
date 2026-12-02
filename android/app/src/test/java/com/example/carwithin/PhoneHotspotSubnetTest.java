package com.example.carwithin;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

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

    private static Inet4Address ipv4(String value) throws Exception {
        return (Inet4Address) InetAddress.getByName(value);
    }
}
