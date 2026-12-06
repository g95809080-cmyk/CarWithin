package com.example.carwithin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertThrows;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.Surface;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.DataInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

@RunWith(AndroidJUnit4.class)
public class EasyConnPxcProbeTest {
    @Test
    public void encodesAheadDuringDelayedPullAndSendsOnlyRequestedFrames() throws Exception {
        Inet4Address loopback = (Inet4Address) InetAddress.getByName("127.0.0.1");
        var route = new P2pController.Route(new Target("VRX150", "02:00:00:00:00:00"),
                "lo", loopback, loopback, null);
        var submissions = new CountDownLatch(2);
        var stopAcknowledged = new AtomicBoolean();
        var decoderSurface = new AtomicReference<Surface>();
        var source = new MirrorSession.FrameSource() {
            @Override public boolean draw(Canvas canvas, Paint paint, int frame) { return false; }
            @Override public boolean supportsDirectVideo() { return true; }
            @Override public long directVideoSize() { return (800L << 32) | 352; }
            @Override public void submitted() { submissions.countDown(); }
            @Override public void setDecoderSurface(Surface surface) {
                decoderSurface.set(surface);
                if (surface != null) postColor(surface, Color.GREEN);
            }
        };
        var session = new MirrorSession(InstrumentationRegistry.getInstrumentation().getTargetContext(),
                route, null, false, StreamProfile.easyConnDefault(), source, new MirrorSession.Listener() {
            @Override public void log(String message) {
                if (message.contains("0x20150 → 0x20151")) stopAcknowledged.set(true);
            }
            @Override public void stats(String message) {}
            @Override public void finished() {}
        });
        var runner = Executors.newSingleThreadExecutor();
        var producer = Executors.newSingleThreadExecutor();
        try (ServerSocket probe = new ServerSocket(10930, 1, loopback)) {
            probe.setSoTimeout(8_000);
            var running = runner.submit(session::run);
            try (Socket socket = probe.accept()) {
                socket.setSoTimeout(3_000);
                assertEquals(0x70000010, TailingProtocol.read(socket.getInputStream(), true).command());
                socket.getOutputStream().write(TailingProtocol.message(0x70000011,
                        "{\"status\":true,\"packageName\":\"net.easyconn.carman.easyride\"}"));
            }
            try (Socket control = new Socket(loopback, 10922);
                 Socket media = new Socket(loopback, 10921);
                 Socket video = new Socket(loopback, 10920)) {
                control.setSoTimeout(3_000);
                control.getOutputStream().write(TailingProtocol.message(0x20000, null));
                assertEquals(0x20001, TailingProtocol.read(control.getInputStream(), true).command());
                control.getOutputStream().write(TailingProtocol.message(0x10010,
                        "{\"HUID\":\"test\",\"channel\":\"21318\",\"supportSyncCorrectTime\":false}"));
                assertEquals(0x10011, readControlWithoutKeepalive(control).command());
                media.setSoTimeout(3_000);
                byte[] capture = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                        .putShort((short) 800).putShort((short) 352).putInt(25).putInt(2).array();
                media.getOutputStream().write(TailingProtocol.auxiliary(16, 1, capture));
                assertEquals(17, TailingProtocol.readAuxiliary(media.getInputStream()).command());
                media.getOutputStream().write(TailingProtocol.auxiliary(112, 2, null));
                assertEquals(113, TailingProtocol.readAuxiliary(media.getInputStream()).command());

                var input = new DataInputStream(video.getInputStream());
                video.setSoTimeout(200);
                assertThrows(SocketTimeoutException.class, input::read);
                assertTrue("A delayed pull leaves room for a second encoder submission",
                        submissions.await(3, TimeUnit.SECONDS));
                Surface surface = decoderSurface.get();
                assertNotNull(surface);
                var decoded = producer.submit(() -> {
                    for (int frame = 0; frame < 12; frame++) {
                        postColor(surface, (frame & 1) == 0 ? Color.RED : Color.BLUE);
                    }
                });
                decoded.get(3, TimeUnit.SECONDS);
                assertThrows(SocketTimeoutException.class, input::read);
                video.setSoTimeout(3_000);
                for (int token = 1; token <= 2; token++) {
                    video.getOutputStream().write(TailingProtocol.auxiliary(114, token, null));
                    int length = Integer.reverseBytes(input.readInt());
                    assertTrue(length > 4 && length <= 2 * 1024 * 1024);
                    byte[] avc = new byte[length];
                    input.readFully(avc);
                    if (token == 1) assertTrue(Avc.hasNal(avc, 5));
                }
                control.getOutputStream().write(TailingProtocol.message(0x10450, null));
                TailingProtocol.Message initialClockReply;
                do {
                    initialClockReply = readControlWithoutKeepalive(control);
                } while (initialClockReply.command() == 0x201d0);
                assertEquals(0x10451, initialClockReply.command());
                var initialClock = new org.json.JSONObject(new String(initialClockReply.payload(), StandardCharsets.UTF_8));
                assertFalse(initialClock.has("dateTime"));
                assertTrue(Math.abs(System.currentTimeMillis() - initialClock.getLong("time")) < 10_000);
                video.setSoTimeout(200);
                assertThrows(SocketTimeoutException.class, input::read);
                assertTrue("Ready PXC session can request a graceful stop", session.requestGracefulStop());
                while (true) {
                    int command = TailingProtocol.read(control.getInputStream(), true).command();
                    if (command == 0x20150) break;
                    assertTrue(command == 0x201d0 || command == 0x70000000);
                }
                video.shutdownOutput();
                media.shutdownOutput();
                control.getOutputStream().write(TailingProtocol.message(0x10450, null));
                TailingProtocol.Message clockReply = readControlWithoutKeepalive(control);
                assertEquals(0x10451, clockReply.command());
                var clock = new org.json.JSONObject(new String(clockReply.payload(), StandardCharsets.UTF_8));
                assertTrue(Math.abs(System.currentTimeMillis() - clock.getLong("time")) < 10_000);
                control.getOutputStream().write(TailingProtocol.message(0x20151, null));
                running.get(3, TimeUnit.SECONDS);
                assertTrue("The instrument acknowledgement is processed before shutdown", stopAcknowledged.get());
            }
        } finally {
            session.stop();
            runner.shutdownNow();
            producer.shutdownNow();
        }
    }

    private static TailingProtocol.Message readControlWithoutKeepalive(Socket control) throws Exception {
        InputStream input = control.getInputStream();
        TailingProtocol.Message message;
        do {
            message = TailingProtocol.read(input, true);
        } while (message.command() == 0x70000000);
        return message;
    }

    private static void postColor(Surface surface, int color) {
        Canvas canvas = surface.lockCanvas(null);
        try {
            canvas.drawColor(color);
        } finally {
            surface.unlockCanvasAndPost(canvas);
        }
    }

    @Test
    public void parsesEasyConnExtendViewAreaAndBuildsOfficialReply() throws Exception {
        String json = "{"
                + "\"viewAreaConfig\":{"
                + "\"initArea\":1,"
                + "\"viewCount\":2,"
                + "\"viewAreas\":["
                + "{\"index\":0,\"originX\":10,\"originY\":20,\"width\":780,\"height\":320,"
                + "\"safeArea\":{\"index\":0,\"originX\":8,\"originY\":6,\"width\":760,\"height\":300}},"
                + "{\"index\":1,\"originX\":0,\"originY\":0,\"width\":800,\"height\":480}"
                + "]},"
                + "\"supportFunction\":1"
                + "}";
        EasyConnPxcConnection.ExtendConfig cfg = EasyConnPxcConnection.parseExtendConfig(
                json.getBytes(StandardCharsets.UTF_8), 800, 352);
        assertTrue(cfg.hasViewAreaConfig());
        assertEquals(1, cfg.supportFunction());
        assertEquals(new StreamProfile.Viewport(10, 20, 790, 340), cfg.displayRect());
        assertEquals(new StreamProfile.Viewport(18, 26, 778, 326), cfg.safeRect());
        assertNotNull(cfg.contentViewport());
        assertEquals(cfg.safeRect(), cfg.contentViewport());

        var reply = new org.json.JSONObject(new String(EasyConnPxcConnection.buildExtendReply(cfg), StandardCharsets.UTF_8));
        assertEquals(0, reply.getJSONObject("viewAreaConfig").getInt("state"));
        assertEquals(1, reply.getInt("supportFunction"));

        EasyConnPxcConnection.ExtendConfig withoutArea = EasyConnPxcConnection.parseExtendConfig(
                "{\"supportFunction\":0}".getBytes(StandardCharsets.UTF_8), 800, 352);
        assertFalse(withoutArea.hasViewAreaConfig());
        assertNull(withoutArea.contentViewport());
        var replyWithoutArea = new org.json.JSONObject(
                new String(EasyConnPxcConnection.buildExtendReply(withoutArea), StandardCharsets.UTF_8));
        assertFalse(replyWithoutArea.has("viewAreaConfig"));
        assertEquals(0, replyWithoutArea.getInt("supportFunction"));
    }

    @Test
    public void serializesOptionalClockFieldWithTheChannelFormat() throws Exception {
        TimeZone zone = TimeZone.getTimeZone("GMT+08:00");
        Locale previousLocale = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("th-TH"));
            var legacy = new org.json.JSONObject(EasyConnPxcConnection.timeReply(false, "", 1234, zone));
            assertEquals(1234L, legacy.getLong("time"));
            assertEquals(28_801_234L, legacy.getLong("currentTime"));
            assertEquals(zone.getID(), legacy.getString("currentTimeZone"));
            assertFalse(legacy.has("dateTime"));
            var standard = new org.json.JSONObject(EasyConnPxcConnection.timeReply(true, "21318", 1234, zone));
            var alternate = new org.json.JSONObject(EasyConnPxcConnection.timeReply(true, "21312", 1234, zone));
            assertEquals("01.01.1970 08:00:01:234", standard.getString("dateTime"));
            assertEquals(standard.getString("dateTime").replace('.', ':'), alternate.getString("dateTime"));
        } finally {
            Locale.setDefault(previousLocale);
        }
    }

    @Test
    public void acceptsReachableEasyConnEndpoint() throws Exception {
        Inet4Address loopback = (Inet4Address) InetAddress.getByName("127.0.0.1");
        P2pController.Route route = new P2pController.Route(
                new Target("VRX150", "02:00:00:00:00:00"),
                "lo",
                loopback,
                loopback,
                null
        );
        var executor = Executors.newSingleThreadExecutor();
        try (ServerSocket server = new ServerSocket(0, 1, loopback)) {
            executor.execute(() -> {
                try (Socket socket = server.accept()) {
                    InputStream input = socket.getInputStream();
                    TailingProtocol.Message request = TailingProtocol.read(input, true);
                    if (request.command() != 0x70000010) return;
                    String packageName = new org.json.JSONObject(
                            new String(request.payload(), StandardCharsets.UTF_8)
                    ).optString("packageName");
                    OutputStream output = socket.getOutputStream();
                    output.write(TailingProtocol.message(
                            0x70000011,
                            "{\"status\":true,\"packageName\":\"" + packageName + "\"}"
                    ));
                    output.flush();
                } catch (Exception ignored) {
                }
            });

            assertEquals(loopback, EasyConnPxcConnection.probePxcLocal(route, server.getLocalPort()));
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(2, TimeUnit.SECONDS);
        }
    }

    @Test
    public void rejectsClosedEasyConnEndpoint() throws Exception {
        Inet4Address loopback = (Inet4Address) InetAddress.getByName("127.0.0.1");
        P2pController.Route route = new P2pController.Route(
                new Target("VRX150", "02:00:00:00:00:00"),
                "lo",
                loopback,
                loopback,
                null
        );
        int closedPort;
        try (ServerSocket server = new ServerSocket(0, 1, loopback)) {
            closedPort = server.getLocalPort();
        }
        assertNull(EasyConnPxcConnection.probePxcLocal(route, closedPort));
    }
}
