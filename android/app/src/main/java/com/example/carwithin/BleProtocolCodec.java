package com.example.carwithin;

import com.google.gson.JsonElement;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/** EasyConn BLE-Net framing used by the bike's official EasyRide app. */
public final class BleProtocolCodec {
    static final int COMMAND_SYNC_TIME = 0x01;
    static final int COMMAND_QUERY_TIME = 0x55;
    public static final int COMMAND_CLIENT_INFO = 0x30;
    public static final int COMMAND_BUILD_NET = 0x50;
    public static final int COMMAND_PHONE_AP_INFO = 0x52;
    public static final int COMMAND_CAR_NET_INFO = 0x53;

    private static final int HEADER = 0x24;
    private static final int FOOTER = 0x0A;

    private BleProtocolCodec() {}

    public record Frame(int command, byte[] payload) {}

    public record CarNetDevice(
            String ssid,
            String pwd,
            String auth,
            String mac,
            String name,
            int mode
    ) {}

    public record BuildNetStatus(int status, CarNetDevice device) {}

    public record CarEndpoint(String name, String ip, String mask) {}

    public record CarNetInfo(int count, List<CarEndpoint> endpoints) {
        public CarEndpoint firstEndpoint() {
            return endpoints == null || endpoints.isEmpty() ? null : endpoints.get(0);
        }
    }

    public static byte[] frame(int command, byte[] payload) {
        if (command < 0 || command > 0xFF) {
            throw new IllegalArgumentException("command out of range");
        }
        byte[] body = payload == null ? new byte[0] : payload;
        int length = body.length + 4;
        if (length > 0xFF) {
            throw new IllegalArgumentException("payload too large");
        }
        byte[] packet = new byte[length + 1];
        packet[0] = (byte) HEADER;
        packet[1] = (byte) command;
        packet[2] = (byte) length;
        System.arraycopy(body, 0, packet, 3, body.length);
        packet[packet.length - 2] = checksum((byte) HEADER, (byte) command, length, body);
        packet[packet.length - 1] = (byte) FOOTER;
        return packet;
    }

    public static byte[] phoneInfoPayload(String phoneId) {
        JsonObject object = new JsonObject();
        object.addProperty("phoneType", 0);
        object.addProperty("phoneID", phoneId == null ? "" : phoneId);
        return object.toString().getBytes(StandardCharsets.UTF_8);
    }

    static byte[] syncTimePayload(long now, TimeZone zone) {
        return ByteBuffer.allocate(Long.BYTES).order(ByteOrder.LITTLE_ENDIAN)
                .putLong(now + zone.getRawOffset()).array();
    }

    static byte[] queryTimePayload(long now, TimeZone zone, Locale locale) {
        SimpleDateFormat formatter = new SimpleDateFormat("dd.MM.yyyy HH:mm:ss:zzz", locale);
        formatter.setTimeZone(zone);
        return formatter.format(new Date(now)).getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] phoneApInfoPayload(
            String ssid,
            String password,
            String auth,
            String mac,
            String ip
    ) {
        JsonObject object = new JsonObject();
        object.addProperty("ssid", ssid == null ? "" : ssid);
        object.addProperty("pwd", password == null ? "" : password);
        object.addProperty("auth", auth == null || auth.isBlank() ? "WPA2" : auth);
        object.addProperty("mac", mac == null ? "" : mac);
        if (ip != null && !ip.isBlank()) {
            object.addProperty("ip", ip);
        }
        return object.toString().getBytes(StandardCharsets.UTF_8);
    }

    public static int handshakeSupportFunction(byte[] payload) {
        JsonObject root = JsonParser.parseString(text(payload)).getAsJsonObject();
        Integer value = integer(root, "supportFunction");
        return value == null ? -1 : value;
    }

    public static BuildNetStatus parseBuildNetStatus(byte[] payload) {
        JsonObject root = JsonParser.parseString(text(payload)).getAsJsonObject();
        Integer parsedStatus = integer(root, "status");
        int status = parsedStatus == null ? Integer.MIN_VALUE : parsedStatus;
        JsonObject raw = object(root, "carNetDeviceInfo");
        CarNetDevice device = null;
        if (raw != null) {
            device = new CarNetDevice(
                    string(raw, "ssid"),
                    string(raw, "pwd"),
                    string(raw, "auth"),
                    string(raw, "mac"),
                    string(raw, "name"),
                    integer(raw, "mode") == null ? 0 : integer(raw, "mode")
            );
        }
        return new BuildNetStatus(status, device);
    }

    public static String carNetInfoJson(byte[] payload) {
        return text(payload);
    }

    public static CarNetInfo parseCarNetInfo(byte[] payload) {
        JsonObject root = JsonParser.parseString(text(payload)).getAsJsonObject();
        int count = integer(root, "cnt") == null ? 0 : integer(root, "cnt");
        JsonElement rawData = root.get("data");
        JsonArray array = rawData != null && rawData.isJsonArray()
                ? rawData.getAsJsonArray() : new JsonArray();
        List<CarEndpoint> endpoints = new ArrayList<>();
        for (JsonElement element : array) {
            if (element == null || !element.isJsonObject()) {
                continue;
            }
            JsonObject item = element.getAsJsonObject();
            endpoints.add(new CarEndpoint(
                    string(item, "name"),
                    string(item, "ip"),
                    string(item, "mask")
            ));
        }
        return new CarNetInfo(count, endpoints);
    }

    public static boolean isIpv4(String value) {
        String ip = value == null ? "" : value.trim();
        if (!ip.matches("\\d{1,3}(?:\\.\\d{1,3}){3}")
                || ip.equals("0.0.0.0") || ip.startsWith("127.")) {
            return false;
        }
        for (String part : ip.split("\\.")) {
            if (Integer.parseInt(part) > 255) return false;
        }
        return true;
    }

    private static String text(byte[] payload) {
        return new String(payload == null ? new byte[0] : payload, StandardCharsets.UTF_8);
    }

    private static JsonObject object(JsonObject parent, String key) {
        JsonElement value = parent.get(key);
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : null;
    }

    private static String string(JsonObject parent, String key) {
        JsonElement value = parent.get(key);
        return value == null || value.isJsonNull() ? "" : value.getAsString();
    }

    private static Integer integer(JsonObject parent, String key) {
        JsonElement value = parent.get(key);
        return value == null || value.isJsonNull() ? null : value.getAsInt();
    }

    private static byte checksum(byte head, byte command, int length, byte[] payload) {
        int value = (head & 0xFF) ^ (command & 0xFF) ^ (length & 0xFF);
        for (byte b : payload) {
            value ^= b & 0xFF;
        }
        return (byte) value;
    }

    /** Incremental notification reassembler. BLE notifications may split one frame across writes. */
    public static final class Parser {
        private static final int MAX_PACKET = 0x100;
        private byte[] buffer = new byte[512];
        private int size;

        public List<Frame> feed(byte[] data) {
            append(data == null ? new byte[0] : data);
            List<Frame> frames = new ArrayList<>();
            while (size >= 3) {
                int head = indexOfHeader();
                if (head < 0) {
                    size = 0;
                    break;
                }
                discard(head);
                if (size < 3) {
                    break;
                }
                int length = buffer[2] & 0xFF;
                if (length < 4) {
                    discard(1);
                    continue;
                }
                int total = length + 1;
                if (total > MAX_PACKET) {
                    discard(1);
                    continue;
                }
                if (size < total) {
                    break;
                }
                if ((buffer[total - 1] & 0xFF) != FOOTER || !validChecksum(length, total)) {
                    discard(1);
                    continue;
                }
                int payloadLength = length - 4;
                byte[] payload = new byte[payloadLength];
                System.arraycopy(buffer, 3, payload, 0, payloadLength);
                frames.add(new Frame(buffer[1] & 0xFF, payload));
                discard(total);
            }
            return frames;
        }

        private void append(byte[] data) {
            if (data.length == 0) {
                return;
            }
            if (size + data.length > buffer.length) {
                int nextLength = buffer.length;
                while (nextLength < size + data.length) {
                    nextLength *= 2;
                }
                byte[] next = new byte[nextLength];
                System.arraycopy(buffer, 0, next, 0, size);
                buffer = next;
            }
            System.arraycopy(data, 0, buffer, size, data.length);
            size += data.length;
        }

        private int indexOfHeader() {
            for (int i = 0; i < size; i++) {
                if ((buffer[i] & 0xFF) == HEADER) {
                    return i;
                }
            }
            return -1;
        }

        private boolean validChecksum(int length, int total) {
            int payloadLength = length - 4;
            int value = (buffer[0] & 0xFF) ^ (buffer[1] & 0xFF) ^ length;
            for (int i = 0; i < payloadLength; i++) {
                value ^= buffer[3 + i] & 0xFF;
            }
            return (byte) value == buffer[total - 2];
        }

        private void discard(int count) {
            if (count <= 0) {
                return;
            }
            int remaining = Math.max(0, size - count);
            if (remaining > 0) {
                System.arraycopy(buffer, count, buffer, 0, remaining);
            }
            size = remaining;
        }
    }
}
