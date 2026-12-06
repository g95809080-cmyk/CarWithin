package com.example.carwithin;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import android.Manifest;
import android.app.Instrumentation;
import android.content.Context;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

@RunWith(AndroidJUnit4.class)
public class PhoneHotspotControllerTest {
    @Test
    public void createsP2pGroupHotspot() throws Exception {
        PhoneHotspotController.Credentials credentials =
                runHotspotStrategy(PhoneHotspotController.Strategy.P2P_GROUP_ONLY);
        assertEquals(PhoneHotspotController.Mode.P2P_GROUP, credentials.mode());
        assertTrue("expected DIRECT- SSID, got " + credentials.ssid(),
                credentials.ssid().startsWith("DIRECT-"));
        assertEquals(credentials.local().getHostAddress(), credentials.bleIp());
    }

    @Test
    public void createsLocalOnlyHotspot() throws Exception {
        PhoneHotspotController.Credentials credentials =
                runHotspotStrategy(PhoneHotspotController.Strategy.LOCAL_ONLY_HOTSPOT_ONLY);
        assertEquals(PhoneHotspotController.Mode.LOCAL_ONLY_HOTSPOT, credentials.mode());
        assertEquals("", credentials.bleIp());
    }

    @Test
    public void autoPrefersP2pGroupHotspot() throws Exception {
        PhoneHotspotController.Credentials credentials =
                runHotspotStrategy(PhoneHotspotController.Strategy.AUTO);
        assertEquals(PhoneHotspotController.Mode.P2P_GROUP, credentials.mode());
    }

    @Test
    public void afterCloseRunsOnceTheOwnedGroupIsGone() throws Exception {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        Context context = instrumentation.getTargetContext();
        instrumentation.getUiAutomation().grantRuntimePermission(context.getPackageName(),
                Build.VERSION.SDK_INT >= 33 ? Manifest.permission.NEARBY_WIFI_DEVICES
                        : Manifest.permission.ACCESS_FINE_LOCATION);
        WifiP2pManager manager = context.getSystemService(WifiP2pManager.class);
        WifiP2pManager.Channel observer = manager.initialize(context, Looper.getMainLooper(), null);
        assertNotNull(observer);
        CountDownLatch ready = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        AtomicReference<String> failure = new AtomicReference<>();
        PhoneHotspotController controller = new PhoneHotspotController(context,
                new PhoneHotspotController.Listener() {
                    @Override public void log(String message) {}
                    @Override public void ready(PhoneHotspotController.Credentials credentials) { ready.countDown(); }
                    @Override public void failed(String message) { failure.set(message); ready.countDown(); }
                }, PhoneHotspotController.Strategy.P2P_GROUP_ONLY, true);
        try {
            instrumentation.runOnMainSync(controller::startFromForeground);
            assertTrue("hotspot did not finish starting", ready.await(12, TimeUnit.SECONDS));
            assertNull(failure.get());
            assertNotNull(readGroup(manager, observer));
            instrumentation.runOnMainSync(() -> {
                controller.close();
                controller.afterClose(closed::countDown);
            });
            assertTrue("hotspot teardown did not finish", closed.await(8, TimeUnit.SECONDS));
            assertNull("post-exit work ran before the group was removed", readGroup(manager, observer));
        } finally {
            instrumentation.runOnMainSync(() -> {
                controller.close();
                if (Build.VERSION.SDK_INT >= 27) observer.close();
            });
        }
    }

    @Test
    public void closeDuringP2pStartupDoesNotLeakGroupOrFail() throws Exception {
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        String permission = Build.VERSION.SDK_INT >= 33
                ? Manifest.permission.NEARBY_WIFI_DEVICES
                : Manifest.permission.ACCESS_FINE_LOCATION;
        instrumentation.getUiAutomation().grantRuntimePermission(
                instrumentation.getTargetContext().getPackageName(),
                permission
        );
        Context context = instrumentation.getTargetContext();
        WifiP2pManager manager = context.getSystemService(WifiP2pManager.class);
        WifiP2pManager.Channel observer = manager.initialize(context, Looper.getMainLooper(), null);
        assertNotNull(observer);
        CountDownLatch cancelled = new CountDownLatch(1);
        AtomicReference<String> failure = new AtomicReference<>();
        AtomicReference<PhoneHotspotController.Credentials> output = new AtomicReference<>();
        PhoneHotspotController[] holder = new PhoneHotspotController[1];
        holder[0] = new PhoneHotspotController(
                context,
                new PhoneHotspotController.Listener() {
                    @Override public void log(String message) {
                        if (message.startsWith("系统已受理 WLAN 直连建组")) {
                            holder[0].close();
                            cancelled.countDown();
                        }
                    }
                    @Override public void ready(PhoneHotspotController.Credentials credentials) {
                        output.set(credentials);
                    }
                    @Override public void failed(String message) { failure.set(message); }
                },
                PhoneHotspotController.Strategy.P2P_GROUP_ONLY,
                true
        );
        try {
            instrumentation.runOnMainSync(() -> holder[0].startFromForeground());
            assertTrue("build request was never accepted: " + failure.get(),
                    cancelled.await(12, TimeUnit.SECONDS));
            awaitP2pRelease(instrumentation);
            assertNull("a P2P group was left active", readGroup(manager, observer));
            assertNull("unexpected failure after close", failure.get());
            assertNull("cancelled request published credentials", output.get());
        } finally {
            instrumentation.runOnMainSync(() -> {
                holder[0].close();
                if (Build.VERSION.SDK_INT >= 27) observer.close();
            });
        }
    }

    @Test
    public void hotspotAndManualConnectionPreserveAnExistingGroup() throws Exception {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            assumeTrue("requires Android 10 or newer", false);
            return;
        }
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        Context context = instrumentation.getTargetContext();
        instrumentation.getUiAutomation().grantRuntimePermission(context.getPackageName(),
                Build.VERSION.SDK_INT >= 33 ? Manifest.permission.NEARBY_WIFI_DEVICES
                        : Manifest.permission.ACCESS_FINE_LOCATION);
        WifiP2pManager manager = context.getSystemService(WifiP2pManager.class);
        WifiP2pManager.Channel observer = manager.initialize(context, Looper.getMainLooper(), null);
        assertNotNull(observer);
        String ssid = PhoneHotspotController.generateP2pSsid();
        String password = PhoneHotspotController.generateP2pPassphrase();
        CountDownLatch hotspotFailed = new CountDownLatch(1);
        CountDownLatch clientFailed = new CountDownLatch(1);
        AtomicReference<String> hotspotMessage = new AtomicReference<>();
        AtomicReference<String> clientMessage = new AtomicReference<>();
        PhoneHotspotController hotspot = new PhoneHotspotController(context,
                new PhoneHotspotController.Listener() {
                    @Override public void log(String message) {}
                    @Override public void ready(PhoneHotspotController.Credentials credentials) {}
                    @Override public void failed(String message) {
                        hotspotMessage.set(message);
                        hotspotFailed.countDown();
                    }
                });
        P2pController[] client = new P2pController[1];
        try {
            createObservedGroup(manager, observer, ssid, password);
            assertTrue(P2pGroupOwnership.saveHotspot(context, ssid, password + "x"));
            instrumentation.runOnMainSync(hotspot::start);
            assertTrue(hotspotFailed.await(5, TimeUnit.SECONDS));
            assertTrue(hotspotMessage.get().contains("已有 WLAN 直连组"));
            instrumentation.runOnMainSync(() -> {
                client[0] = new P2pController(context, new P2pController.Listener() {
                    @Override public void log(String message) {}
                    @Override public void peers(List<WifiP2pDevice> peers) {}
                    @Override public void route(P2pController.Route route) {}
                    @Override public void connectionStatus(String message, boolean connecting) {}
                    @Override public void connectionFailed(String message) {
                        clientMessage.set(message);
                        clientFailed.countDown();
                    }
                });
                client[0].connect(new Target("VRX-test", "22:11:22:33:44:55"), false);
            });
            assertTrue(clientFailed.await(5, TimeUnit.SECONDS));
            assertTrue(clientMessage.get().contains("已有其他 WLAN 直连组"));
            WifiP2pGroup preserved = readGroup(manager, observer);
            assertNotNull("existing P2P group was removed", preserved);
            assertEquals(ssid, preserved.getNetworkName());
        } finally {
            instrumentation.runOnMainSync(() -> {
                hotspot.close();
                if (client[0] != null) client[0].close();
            });
            WifiP2pGroup group = readGroup(manager, observer);
            if (group != null && P2pGroupOwnership.matchesHotspot(
                    ssid, password, group.isGroupOwner(), group.getNetworkName(), group.getPassphrase()
            )) {
                manager.removeGroup(observer, null);
                long deadline = SystemClock.elapsedRealtime() + 5_000;
                do {
                    SystemClock.sleep(100);
                    group = readGroup(manager, observer);
                } while (group != null && ssid.equals(group.getNetworkName())
                        && SystemClock.elapsedRealtime() < deadline);
            }
            P2pGroupOwnership.forgetHotspot(context, ssid, password + "x");
            observer.close();
        }
    }

    @Test
    public void replacesAResidualHotspotWithSavedCredentials() throws Exception {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            assumeTrue("requires Android 10 or newer", false);
            return;
        }
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        Context context = instrumentation.getTargetContext();
        instrumentation.getUiAutomation().grantRuntimePermission(context.getPackageName(),
                Build.VERSION.SDK_INT >= 33 ? Manifest.permission.NEARBY_WIFI_DEVICES
                        : Manifest.permission.ACCESS_FINE_LOCATION);
        WifiP2pManager manager = context.getSystemService(WifiP2pManager.class);
        WifiP2pManager.Channel observer = manager.initialize(context, Looper.getMainLooper(), null);
        assertNotNull(observer);
        String ssid = PhoneHotspotController.generateP2pSsid();
        String password = PhoneHotspotController.generateP2pPassphrase();
        String laterAttemptPassword = password + "x";
        try {
            createObservedGroup(manager, observer, ssid, password);
            assertTrue(P2pGroupOwnership.saveHotspot(context, ssid, password));
            assertTrue(P2pGroupOwnership.saveHotspot(context, ssid, laterAttemptPassword));

            PhoneHotspotController.Credentials newHotspot =
                    runHotspotStrategy(PhoneHotspotController.Strategy.P2P_GROUP_ONLY);
            assertFalse("expected a new group", ssid.equals(newHotspot.ssid()));
            assertNull("new group should also be cleaned", readGroup(manager, observer));
            assertFalse(P2pGroupOwnership.matchesSavedHotspot(context, true, ssid, password));
            assertTrue(P2pGroupOwnership.matchesSavedHotspot(
                    context, true, ssid, laterAttemptPassword
            ));
        } finally {
            WifiP2pGroup remaining = readGroup(manager, observer);
            if (remaining != null && P2pGroupOwnership.matchesHotspot(
                    ssid, password, remaining.isGroupOwner(), remaining.getNetworkName(), remaining.getPassphrase()
            )) {
                manager.removeGroup(observer, null);
            }
            P2pGroupOwnership.forgetHotspot(context, ssid, password);
            P2pGroupOwnership.forgetHotspot(context, ssid, laterAttemptPassword);
            observer.close();
        }
    }

    @androidx.annotation.RequiresApi(29)
    private static void createObservedGroup(
            WifiP2pManager manager, WifiP2pManager.Channel observer, String ssid, String password
    ) throws InterruptedException {
        assertNull("test requires a phone without an existing P2P group", readGroup(manager, observer));
        WifiP2pConfig config = new WifiP2pConfig.Builder().setNetworkName(ssid)
                .setPassphrase(password).build();
        manager.createGroup(observer, config, null);
        long deadline = SystemClock.elapsedRealtime() + 5_000;
        WifiP2pGroup group;
        do {
            group = readGroup(manager, observer);
            if (group != null) break;
            SystemClock.sleep(100);
        } while (SystemClock.elapsedRealtime() < deadline);
        assertNotNull("test group did not form", group);
        assertEquals(ssid, group.getNetworkName());
    }

    private static WifiP2pGroup readGroup(WifiP2pManager manager, WifiP2pManager.Channel channel)
            throws InterruptedException {
        CountDownLatch read = new CountDownLatch(1);
        AtomicReference<WifiP2pGroup> group = new AtomicReference<>();
        manager.requestGroupInfo(channel, value -> {
            group.set(value);
            read.countDown();
        });
        assertTrue("system group query timed out", read.await(5, TimeUnit.SECONDS));
        return group.get();
    }

    private static PhoneHotspotController.Credentials runHotspotStrategy(
            PhoneHotspotController.Strategy strategy
    ) throws Exception {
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
        StringBuilder logs = new StringBuilder();
        PhoneHotspotController[] holder = new PhoneHotspotController[1];
        holder[0] = new PhoneHotspotController(
                instrumentation.getTargetContext(),
                new PhoneHotspotController.Listener() {
                    @Override
                    public void log(String message) {
                        logs.append(message).append(" | ");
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
                },
                strategy
        );

        try {
            instrumentation.runOnMainSync(() -> holder[0].start());
            assertTrue("hotspot callback timed out; logs=" + logs, finished.await(25, TimeUnit.SECONDS));
            assertNotNull(failure.get() + " | logs=" + logs, ready.get());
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
            return credentials;
        } finally {
            instrumentation.runOnMainSync(() -> holder[0].close());
            awaitP2pRelease(instrumentation);
        }
    }

    private static void awaitP2pRelease(Instrumentation instrumentation) {
        long deadline = SystemClock.elapsedRealtime() + 7_000;
        boolean[] busy = {true};
        do {
            instrumentation.runOnMainSync(() -> busy[0] = P2pGroupOwnership.hotspotInUse());
            if (!busy[0]) return;
            SystemClock.sleep(100);
        } while (SystemClock.elapsedRealtime() < deadline);
        fail("WLAN 直连热点清理超时");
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
