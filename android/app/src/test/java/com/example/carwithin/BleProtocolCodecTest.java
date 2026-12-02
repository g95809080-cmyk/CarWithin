package com.example.carwithin;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class BleProtocolCodecTest {
    @Test
    public void buildsFramedBuildNetRequest() {
        byte[] packet = BleProtocolCodec.frame(BleProtocolCodec.COMMAND_BUILD_NET, new byte[0]);

        assertEquals(5, packet.length);
        assertEquals(0x24, packet[0] & 0xFF);
        assertEquals(0x50, packet[1] & 0xFF);
        assertEquals(0x04, packet[2] & 0xFF);
        assertEquals(0x70, packet[3] & 0xFF);
        assertEquals(0x0A, packet[4] & 0xFF);
    }

    @Test
    public void encodesPhoneInfoAsJson() {
        String json = new String(
                BleProtocolCodec.phoneInfoPayload("phone-123"),
                StandardCharsets.UTF_8
        );

        assertTrue(json.contains("\"phoneType\":0"));
        assertTrue(json.contains("\"phoneID\":\"phone-123\""));
    }

    @Test
    public void reassemblesSplitNotificationAndMultipleFrames() {
        byte[] first = BleProtocolCodec.frame(
                BleProtocolCodec.COMMAND_CLIENT_INFO,
                BleProtocolCodec.phoneInfoPayload("A")
        );
        byte[] second = BleProtocolCodec.frame(
                BleProtocolCodec.COMMAND_BUILD_NET,
                "{\"status\":0}".getBytes(StandardCharsets.UTF_8)
        );
        BleProtocolCodec.Parser parser = new BleProtocolCodec.Parser();

        assertTrue(parser.feed(slice(first, 0, 2)).isEmpty());
        List<BleProtocolCodec.Frame> frames = parser.feed(
                concat(slice(first, 2, first.length), second)
        );

        assertEquals(2, frames.size());
        assertEquals(BleProtocolCodec.COMMAND_CLIENT_INFO, frames.get(0).command());
        assertEquals(BleProtocolCodec.COMMAND_BUILD_NET, frames.get(1).command());
        assertEquals("{\"status\":0}",
                new String(frames.get(1).payload(), StandardCharsets.UTF_8));
    }

    @Test
    public void skipsCorruptFrameAndResynchronizes() {
        byte[] valid = BleProtocolCodec.frame(
                BleProtocolCodec.COMMAND_CLIENT_INFO,
                "{\"supportFunction\":2}".getBytes(StandardCharsets.UTF_8)
        );
        byte[] corrupt = valid.clone();
        corrupt[corrupt.length - 2] ^= 0x01;
        BleProtocolCodec.Parser parser = new BleProtocolCodec.Parser();

        List<BleProtocolCodec.Frame> frames = parser.feed(concat(
                new byte[]{0x00, 0x01},
                corrupt,
                valid
        ));

        assertEquals(1, frames.size());
        assertEquals(BleProtocolCodec.COMMAND_CLIENT_INFO, frames.get(0).command());
        assertEquals(2, BleProtocolCodec.handshakeSupportFunction(frames.get(0).payload()));
    }

    @Test
    public void parsesP2pBuildNetResult() throws Exception {
        String json = "{\"status\":1,\"carNetDeviceInfo\":{"
                + "\"ssid\":\"DIRECT-abc\",\"pwd\":\"12345678\",\"auth\":\"WPA2\","
                + "\"mac\":\"02:11:22:33:44:55\",\"name\":\"VRX150\",\"mode\":8}}";

        BleProtocolCodec.BuildNetStatus status = BleProtocolCodec.parseBuildNetStatus(
                json.getBytes(StandardCharsets.UTF_8)
        );

        assertEquals(1, status.status());
        assertEquals("DIRECT-abc", status.device().ssid());
        assertEquals("02:11:22:33:44:55", status.device().mac());
        assertEquals("VRX150", status.device().name());
        assertEquals(8, status.device().mode());
    }

    @Test
    public void missingDeviceDoesNotCreateFakeNetworkInfo() throws Exception {
        BleProtocolCodec.BuildNetStatus status = BleProtocolCodec.parseBuildNetStatus(
                "{\"status\":-1}".getBytes(StandardCharsets.UTF_8)
        );

        assertEquals(-1, status.status());
        assertEquals(null, status.device());
        assertFalse(status.status() == 0);
    }

    private static byte[] slice(byte[] source, int start, int end) {
        byte[] result = new byte[end - start];
        System.arraycopy(source, start, result, 0, result.length);
        return result;
    }

    private static byte[] concat(byte[]... parts) {
        int length = 0;
        for (byte[] part : parts) length += part.length;
        byte[] result = new byte[length];
        int offset = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, result, offset, part.length);
            offset += part.length;
        }
        return result;
    }
}
