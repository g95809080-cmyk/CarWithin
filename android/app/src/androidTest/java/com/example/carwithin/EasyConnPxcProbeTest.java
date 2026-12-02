package com.example.carwithin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@RunWith(AndroidJUnit4.class)
public class EasyConnPxcProbeTest {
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
