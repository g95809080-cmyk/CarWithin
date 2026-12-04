package com.example.carwithin

import android.content.SharedPreferences
import androidx.core.content.edit

internal data class QrConfig(
    val ssid: String = "",
    val password: String = "",
    val mac: String = "",
    val bleAddress: String = "",
    val modelId: String = "",
    val peerName: String = "",
    val sn: String = "",
    val channel: String = "",
    val identityKey: String = "",
    val linkMode: EasyConnQrParser.LinkMode = EasyConnQrParser.LinkMode.WIFI_DIRECT,
    val needsPeerScan: Boolean = false,
) {
    val resolvedPeerName: String get() = peerName.ifBlank { ssid }

    fun matchesTarget(target: Target): Boolean {
        if (identityKey.isBlank()) return false
        val targetName = target.name().lowercase()
        val hints = listOf(sn, peerName, ssid)
            .map { it.trim().lowercase() }
            .filter { it.isNotBlank() }
        if (hints.any { targetName.contains(it) }) return true
        return mac.length == 17 &&
            target.mac().length == 17 &&
            mac.substring(3).equals(target.mac().substring(3), ignoreCase = true)
    }
}

/** Persists and matches EasyConn QR pairing metadata in SharedPreferences. */
internal object QrConfigStore {
    fun load(prefs: SharedPreferences): QrConfig {
        val modeName = prefs.getString("qr_link_mode", null)
        val mode = EasyConnQrParser.LinkMode.values().find { it.name == modeName }
            ?: EasyConnQrParser.LinkMode.WIFI_DIRECT
        return QrConfig(
            ssid = prefs.getString("qr_ssid", "").orEmpty(),
            password = prefs.getString("qr_password", "").orEmpty(),
            mac = prefs.getString("qr_mac", "").orEmpty(),
            bleAddress = prefs.getString("qr_ble_address", "").orEmpty(),
            modelId = prefs.getString("qr_model_id", "").orEmpty(),
            peerName = prefs.getString("qr_peer_name", "").orEmpty(),
            sn = prefs.getString("qr_sn", "").orEmpty(),
            channel = prefs.getString("qr_channel", "").orEmpty(),
            identityKey = prefs.getString("qr_identity_key", "").orEmpty(),
            linkMode = mode,
            needsPeerScan = prefs.getBoolean("qr_needs_peer_scan", false),
        )
    }

    fun save(prefs: SharedPreferences, config: QrConfig) {
        prefs.edit {
            putString("qr_ssid", config.ssid)
            putString("qr_password", config.password)
            putString("qr_mac", config.mac)
            putString("qr_ble_address", config.bleAddress)
            putString("qr_model_id", config.modelId)
            putString("qr_peer_name", config.peerName)
            putString("qr_sn", config.sn)
            putString("qr_channel", config.channel)
            putString("qr_identity_key", config.identityKey)
            putString("qr_link_mode", config.linkMode.name)
            putBoolean("qr_needs_peer_scan", config.needsPeerScan)
        }
    }

    fun fromParsed(parsed: EasyConnQrParser.ParsedQr): QrConfig {
        val ssid = parsed.ssid().trim()
        val password = parsed.password().trim()
        val mac = EasyConnQrParser.normalizeMac(parsed.mac())
        val bleAddress = EasyConnQrParser.normalizeMac(parsed.bleAddress())
        val modelId = parsed.modelId().trim()
        val peerName = parsed.peerName().trim()
        val sn = parsed.sn().trim()
        val channel = parsed.channel().trim()
        return QrConfig(
            ssid = ssid,
            password = password,
            mac = mac,
            bleAddress = bleAddress,
            modelId = modelId,
            peerName = peerName,
            sn = sn,
            channel = channel,
            identityKey = buildIdentityKey(ssid, mac, modelId, sn, bleAddress, peerName),
            linkMode = parsed.recommendedMode(),
            needsPeerScan = parsed.needsPeerScan(),
        )
    }

    fun fromManualEdit(
        previous: QrConfig,
        ssid: String,
        password: String,
        mac: String,
        modelId: String,
        mode: EasyConnQrParser.LinkMode,
    ): QrConfig {
        val cleanSsid = ssid.trim()
        val cleanPwd = password.trim()
        val cleanMac = EasyConnQrParser.normalizeMac(mac)
        val cleanModel = modelId.trim()
        val sameIdentity = cleanSsid == previous.ssid &&
            cleanMac == previous.mac &&
            cleanModel == previous.modelId
        val keepPeerScan = sameIdentity && previous.needsPeerScan
        val cleanPeer = if (sameIdentity) previous.peerName.ifBlank { cleanSsid } else cleanSsid
        val cleanSn = if (sameIdentity) previous.sn else ""
        val cleanBle = if (sameIdentity) previous.bleAddress else ""
        val cleanChannel = if (sameIdentity) previous.channel else ""
        val effectiveMode = if (keepPeerScan && cleanSsid.isBlank()) {
            EasyConnQrParser.LinkMode.WIFI_DIRECT
        } else mode
        val identityKey = if (sameIdentity && previous.identityKey.isNotBlank()) {
            previous.identityKey
        } else {
            buildIdentityKey(cleanSsid, cleanMac, cleanModel, "", "", cleanPeer)
        }
        return QrConfig(
            ssid = cleanSsid,
            password = cleanPwd,
            mac = cleanMac,
            bleAddress = cleanBle,
            modelId = cleanModel,
            peerName = cleanPeer,
            sn = cleanSn,
            channel = cleanChannel,
            identityKey = identityKey,
            linkMode = effectiveMode,
            needsPeerScan = keepPeerScan,
        )
    }

    private fun buildIdentityKey(
        ssid: String,
        mac: String,
        modelId: String,
        sn: String,
        bleAddress: String,
        peerName: String,
    ): String {
        val parts = mutableListOf<String>()
        if (modelId.isNotBlank()) parts += "m=$modelId"
        if (sn.isNotBlank()) parts += "s=$sn"
        if (bleAddress.isNotBlank()) parts += "b=$bleAddress"
        if (ssid.isNotBlank()) parts += "w=$ssid"
        if (mac.isNotBlank()) parts += "a=$mac"
        if (parts.isEmpty() && peerName.isNotBlank()) parts += "n=$peerName"
        return parts.joinToString("&")
    }
}
