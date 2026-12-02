package com.example.carwithin;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.Manifest;
import android.app.Instrumentation;
import android.os.Build;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

@RunWith(AndroidJUnit4.class)
public class PhoneHotspotControllerTest {
    @Test
    public void createsLocalOnlyHotspot() throws Exception {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        String permission = Build.VERSION.SDK_INT >= 33
                ? Manifest.permission.NEARBY_WIFI_DEVICES
                : Manifest.permission.ACCESS_FINE_LOCATION;
        instrumentation.getUiAutomation().grantRuntimePermission(
                instrumentation.getTargetContext().getPackageName(),
                permission
        );

        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<PhoneHotspotController.Credentials> ready = new AtomicReference<>();
        AtomicReference<String> failure = new AtomicReference<>();
        PhoneHotspotController[] holder = new PhoneHotspotController[1];
        holder[0] = new PhoneHotspotController(
                instrumentation.getTargetContext(),
                new PhoneHotspotController.Listener() {
                    @Override
                    public void log(String message) {
                    }

                    @Override
                    public void ready(PhoneHotspotController.Credentials credentials) {
                        ready.set(credentials);
                        finished.countDown();
                    }

                    @Override
                    public void failed(String message) {
                        failure.set(message);
                        finished.countDown();
                    }
                }
        );

        try {
            instrumentation.runOnMainSync(() -> holder[0].start());
            assertTrue("hotspot callback timed out", finished.await(25, TimeUnit.SECONDS));
            assertNotNull(failure.get(), ready.get());
            assertTrue(failure.get() == null || failure.get().isBlank());
            PhoneHotspotController.Credentials credentials = ready.get();
            assertFalse(credentials.ssid().isBlank());
            assertFalse(credentials.password().isBlank());
            assertNotNull(credentials.local());
            assertFalse(credentials.local().isAnyLocalAddress());
            assertFalse(credentials.iface().isBlank());
            assertTrue(credentials.prefixLength() > 0 && credentials.prefixLength() <= 30);
            String carIp = carIpInSubnet(credentials.local(), credentials.prefixLength());
            String mask = prefixToMask(credentials.prefixLength());
            assertTrue(holder[0].canRouteCandidate(carIp, mask));
            assertFalse(holder[0].canRouteCandidate("203.0.113.1", mask));
            assertTrue(holder[0].isConfirmedProbeAddress(carIp, mask, credentials.local()));
            assertFalse(holder[0].isConfirmedProbeAddress("203.0.113.1", mask, credentials.local()));
            assertTrue(holder[0].canRouteCandidate(carIp, ""));
            P2pController.Route noMask = holder[0].confirmedRoute(
                    carIp,
                    "",
                    credentials.local(),
                    "VRX150"
            );
            assertEquals(credentials.local(), noMask.local());
            P2pController.Route probeRoute = holder[0].probeRoute(carIp, "VRX150");
            assertNotNull(probeRoute);
            assertEquals(credentials.local(), probeRoute.local());
            assertTrue(credentials.iface().equals(probeRoute.iface()));

            Inet4Address confirmedLocal = credentials.local();
            P2pController.Route confirmed = holder[0].confirmedRoute(
                    carIp,
                    mask,
                    confirmedLocal,
                    "VRX150"
            );
            assertEquals(confirmedLocal, confirmed.local());
            try {
                holder[0].confirmedRoute(
                        carIp,
                        mask,
                        (Inet4Address) InetAddress.getByName("0.0.0.0"),
                        "VRX150"
                );
                fail("wildcard local address must not be accepted as confirmed");
            } catch (IllegalArgumentException expected) {
            }
            try {
                holder[0].confirmedRoute(
                        carIp,
                        mask,
                        (Inet4Address) InetAddress.getByName("203.0.113.1"),
                        "VRX150"
                );
                fail("local address outside the 0x53 subnet must be rejected");
            } catch (IllegalArgumentException expected) {
            }
            try {
                holder[0].confirmedRoute(
                        carIp,
                        mask,
                        (Inet4Address) InetAddress.getByName(carIp),
                        "VRX150"
                );
                fail("a different address in the same subnet must not replace the AP address");
            } catch (IllegalArgumentException expected) {
            }
        } finally {
            instrumentation.runOnMainSync(() -> holder[0].close());
        }
    }

    private static String carIpInSubnet(Inet4Address local, int prefixLength) {
        int ip = toInt(local);
        int mask = prefixLength == 0 ? 0 : -1 << (32 - prefixLength);
        int network = ip & mask;
        int broadcast = network | ~mask;
        int candidate = ip + 1;
        if (candidate >= broadcast) candidate = ip - 1;
        if (candidate <= network || candidate == ip) candidate = network + 1;
        return toIp(candidate);
    }

    private static String prefixToMask(int prefixLength) {
        int mask = prefixLength == 0 ? 0 : -1 << (32 - prefixLength);
        return toIp(mask);
    }

    private static int toInt(Inet4Address address) {
        byte[] bytes = address.getAddress();
        return ((bytes[0] & 0xFF) << 24)
                | ((bytes[1] & 0xFF) << 16)
                | ((bytes[2] & 0xFF) << 8)
                | (bytes[3] & 0xFF);
    }

    private static String toIp(int value) {
        return ((value >> 24) & 0xFF) + "."
                + ((value >> 16) & 0xFF) + "."
                + ((value >> 8) & 0xFF) + "."
                + (value & 0xFF);
    }
}
