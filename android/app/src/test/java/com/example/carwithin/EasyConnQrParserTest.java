package com.example.carwithin;

import org.junit.Test;
import static org.junit.Assert.*;

public class EasyConnQrParserTest {

    @Test
    public void parsesQjSai600CarbitQrWithEncodedMacAndNewline() {
        String qr = "http://www.carbit.com.cn/down6/642/643/_ylqx?modelid=9975&action=0&ssid=594200&pwd=88888888&auth=WPA2&mac=50%3A23%3A4A%3A00%3A42%3A59%0A&name=594200";
        EasyConnQrParser.ParsedQr p = EasyConnQrParser.parse(qr);

        assertEquals("594200", p.ssid());
        assertEquals("88888888", p.password());
        assertEquals("50:23:4a:00:42:59", p.mac());
        assertEquals("594200", p.name());
        assertEquals("594200", p.peerName());
        assertEquals("9975", p.modelId());
        assertEquals("", p.sn());
        assertEquals("", p.channel());
        assertEquals("WPA2", p.auth());
        assertEquals(0, p.action());
        assertEquals(EasyConnQrParser.LinkMode.WIFI_DIRECT, p.recommendedMode());
    }

    @Test
    public void parsesCfmotoAccessPointQr() {
        String qr = "http://www.carbit.com.cn/downsdk/657/658/_sdk?modelid=37416&sn=test&action=1&ssid=CFMOTO-1234&pwd=87654321&auth=wpa2-psk&mac=AA%3ABB%3ACC%3ADD%3AEE%3AFF&name=CFMOTO-1234";
        EasyConnQrParser.ParsedQr p = EasyConnQrParser.parse(qr);

        assertEquals("CFMOTO-1234", p.ssid());
        assertEquals("87654321", p.password());
        assertEquals("aa:bb:cc:dd:ee:ff", p.mac());
        assertEquals("37416", p.modelId());
        assertEquals(EasyConnQrParser.LinkMode.WIFI_AP, p.recommendedMode());
    }

    @Test
    public void keepsOfficialPeerNameChannelAndSnSeparateFromSsid() {
        String qr = "http://www.carbit.com.cn/app?_sdk&ssid=DIRECT-la-123456&pwd=12345678" +
                "&name=LA-123456&sn=HU-ABC123&channel=8002&modelid=9975";
        EasyConnQrParser.ParsedQr p = EasyConnQrParser.parse(qr);

        assertEquals("DIRECT-la-123456", p.ssid());
        assertEquals("LA-123456", p.peerName());
        assertEquals("HU-ABC123", p.sn());
        assertEquals("8002", p.channel());
        assertEquals(EasyConnQrParser.LinkMode.WIFI_DIRECT, p.recommendedMode());
    }

    @Test
    public void keepsSsidAsPeerNameWhenDirectQrHasNoName() {
        String qr = "http://www.carbit.com.cn/app?_sdk&ssid=DIRECT-la-123456&pwd=12345678" +
                "&sn=HU-ABC123&modelid=9975&action=8";
        EasyConnQrParser.ParsedQr p = EasyConnQrParser.parse(qr);

        assertEquals("DIRECT-la-123456", p.ssid());
        assertEquals("DIRECT-la-123456", p.peerName());
        assertEquals("HU-ABC123", p.sn());
        assertFalse(p.needsPeerScan());
        assertEquals(EasyConnQrParser.LinkMode.WIFI_DIRECT, p.recommendedMode());
    }

    @Test
    public void parsesAction8AsWifiDirect() {
        String qr = "http://www.carbit.com.cn/app?ssid=qj5inch-0758&pwd=12345678&action=8&modelid=1234";
        EasyConnQrParser.ParsedQr p = EasyConnQrParser.parse(qr);
        assertEquals("qj5inch-0758", p.ssid());
        assertEquals(EasyConnQrParser.LinkMode.WIFI_DIRECT, p.recommendedMode());
        assertFalse(p.needsPeerScan());
    }

    @Test
    public void parsesBleProvisioningQrWithoutWifiName() {
        String qr = "http://www.carbit.com.cn/down6/642/643/_ylqx?modelid=21318&sn=DMUZ" +
                "&action=128&bm=DD%3A0D%3A30%3A05%3A70%3A12";
        EasyConnQrParser.ParsedQr p = EasyConnQrParser.parse(qr);

        assertEquals("", p.ssid());
        assertEquals("", p.password());
        assertEquals("DMUZ", p.peerName());
        assertEquals("", p.mac());
        assertEquals("dd:0d:30:05:70:12", p.bleAddress());
        assertEquals("21318", p.modelId());
        assertEquals("DMUZ", p.sn());
        assertEquals(128, p.action());
        assertTrue(p.needsPeerScan());
        assertEquals(EasyConnQrParser.LinkMode.WIFI_DIRECT, p.recommendedMode());
    }

    @Test
    public void parsesCombinedActionMask() {
        String qr = "http://www.carbit.com.cn/app?modelid=21318&sn=DMUZ&action=8%7C128" +
                "&bm=DD-0D-30-05-70-12";
        EasyConnQrParser.ParsedQr p = EasyConnQrParser.parse(qr);

        assertEquals(136, p.action());
        assertEquals("", p.ssid());
        assertEquals("DMUZ", p.peerName());
        assertEquals("", p.mac());
        assertEquals("dd:0d:30:05:70:12", p.bleAddress());
        assertTrue(p.needsPeerScan());
        assertEquals(EasyConnQrParser.LinkMode.WIFI_DIRECT, p.recommendedMode());
    }

    @Test
    public void parsesBleProvisioningQrWithNameButNoWifiSsid() {
        String qr = "http://www.carbit.com.cn/app?modelid=21318&sn=DMUZ&name=DMUZ" +
                "&action=128&bm=DD%3A0D%3A30%3A05%3A70%3A12";
        EasyConnQrParser.ParsedQr p = EasyConnQrParser.parse(qr);

        assertEquals("", p.ssid());
        assertEquals("DMUZ", p.peerName());
        assertEquals("", p.mac());
        assertEquals("dd:0d:30:05:70:12", p.bleAddress());
        assertTrue(p.needsPeerScan());
    }

    @Test
    public void parsesHtmlEscapedBleProvisioningQr() {
        String qr = "http://www.carbit.com.cn/app?modelid=21318&amp;sn=DMUZ&amp;action=128" +
                "&amp;bm=DD%3A0D%3A30%3A05%3A70%3A12";
        EasyConnQrParser.ParsedQr p = EasyConnQrParser.parse(qr);

        assertEquals("21318", p.modelId());
        assertEquals("DMUZ", p.sn());
        assertTrue(p.needsPeerScan());
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsModelOnlyQrWithoutBleAction() {
        EasyConnQrParser.parse("http://www.carbit.com.cn/app?modelid=21318&sn=DMUZ");
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsBleActionWithoutSerialOrBluetoothMac() {
        EasyConnQrParser.parse("http://www.carbit.com.cn/app?modelid=21318&action=128");
    }

    @Test
    public void parsesStandardWifiQrCode() {
        String qr = "WIFI:T:WPA;S:DIRECT-go-CFMOTO-9999;P:11223344;;";
        EasyConnQrParser.ParsedQr p = EasyConnQrParser.parse(qr);
        assertEquals("DIRECT-go-CFMOTO-9999", p.ssid());
        assertEquals("11223344", p.password());
        assertEquals(EasyConnQrParser.LinkMode.WIFI_DIRECT, p.recommendedMode());
    }

    @Test
    public void keepsEscapedSemicolonInStandardWifiPassword() {
        String qr = "WIFI:T:WPA;S:DIRECT-go-CFMOTO-9999;P:a&amp\\;b;;";
        EasyConnQrParser.ParsedQr p = EasyConnQrParser.parse(qr);
        assertEquals("DIRECT-go-CFMOTO-9999", p.ssid());
        assertEquals("a&amp;b", p.password());
    }

    @Test
    public void doesNotSwallowFieldSeparatorAfterLiteralAmp() {
        String qr = "WIFI:T:WPA;S:DIRECT-&amp;P:secret;;";
        EasyConnQrParser.ParsedQr p = EasyConnQrParser.parse(qr);
        assertEquals("DIRECT-&amp", p.ssid());
        assertEquals("secret", p.password());
    }

    @Test
    public void parsesMotoFunQrCode() {
        String qr = "https://example.com/motofun?Wifi=MOTO-888#pass9999";
        EasyConnQrParser.ParsedQr p = EasyConnQrParser.parse(qr);
        assertEquals("MOTO-888", p.ssid());
        assertEquals("pass9999", p.password());
        assertEquals(EasyConnQrParser.LinkMode.WIFI_AP, p.recommendedMode());
    }

    @Test
    public void normalizesBareHexMac() {
        assertEquals("50:23:4a:00:42:59", EasyConnQrParser.normalizeMac("50234A004259"));
        assertEquals("50:23:4a:00:42:59", EasyConnQrParser.normalizeMac("50-23-4A-00-42-59\n"));
        assertEquals("", EasyConnQrParser.normalizeMac("invalid"));
    }
}
