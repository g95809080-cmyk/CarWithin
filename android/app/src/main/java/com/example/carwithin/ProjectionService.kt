package com.example.carwithin

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.wifi.p2p.WifiP2pDevice
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import com.example.carwithin.vendor.carlife.CarLifeLink
import com.example.carwithin.vendor.media.H264Decoder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.net.Inet4Address
import java.net.Socket
import java.util.concurrent.Executors

internal enum class CarLifeFallbackStage {
    NONE,
    WAIT_INSTRUMENT,
    WAIT_INITIAL,
    NEED_SETTINGS,
    WAIT_RETURN,
    WAIT_RETRY,
    GAVE_UP,
}

internal data class ProjectionState(
    val source: String = "CarLife 未连接",
    val connection: String = "仪表未连接",
    val output: String = "投屏未开始",
    val peers: List<WifiP2pDevice> = emptyList(),
    val connected: Boolean = false,
    val connecting: Boolean = false,
    val carLifeRunning: Boolean = false,
    val carLifeConnected: Boolean = false,
    val carLifeFallbackStage: CarLifeFallbackStage = CarLifeFallbackStage.NONE,
    val width: Int = InstrumentOutput.WIDTH,
    val height: Int = InstrumentOutput.HEIGHT,
    val outputRunning: Boolean = false,
    val testPattern: Boolean = false,
    val fps: Int = 20,
    val model: InstrumentModel = InstrumentModel.NINEBOT_FIVE,
    val scale: StreamProfile.Scale = StreamProfile.Scale.FIT,
    val canvasPreset: CarLifeCanvasPreset = CarLifeCanvasPreset.ULTRAWIDE_1200,
    val qrSsid: String = "",
    val qrPassword: String = "",
    val qrMac: String = "",
    val qrBleAddress: String = "",
    val qrModelId: String = "",
    val qrPeerName: String = "",
    val qrSn: String = "",
    val qrChannel: String = "",
    val qrIdentityKey: String = "",
    val qrLinkMode: EasyConnQrParser.LinkMode = EasyConnQrParser.LinkMode.WIFI_DIRECT,
    val qrNeedsPeerScan: Boolean = false,
    val blePermissionRequestId: Int = 0,
    val phoneHotspotStartRequestId: Int = 0,
    val awaitingInstrumentChoice: Boolean = false,
    val logs: List<String> = emptyList(),
)

class ProjectionService : Service() {
    private data class BlePermissionRequest(
        val id: Int,
        val qrKey: String,
        val owner: CarLifeRequest?,
    )

    private data class HotspotCandidate(
        val route: P2pController.Route,
        val carIp: String,
        val mask: String,
    )

    private class CarLifeRequest

    internal inner class LocalBinder : Binder() {
        val service get() = this@ProjectionService
    }

    private val main = Handler(Looper.getMainLooper())
    private val receiver = Executors.newSingleThreadExecutor()
    private val sender = Executors.newSingleThreadExecutor()
    private val probeExecutor = Executors.newSingleThreadExecutor()
    private val mutableState = MutableStateFlow(ProjectionState())
    internal val state = mutableState.asStateFlow()
    private val preview = VideoPreview()
    private var previewSurface: Surface? = null
    private lateinit var p2p: P2pController
    private lateinit var wifiAp: WifiApConnector
    private var bleProvisioner: BleNetProvisioner? = null
    private var phoneHotspot: PhoneHotspotController? = null
    private val hotspotProbeSocketLock = Any()
    private var hotspotProbeToken: Int = 0
    private var hotspotProbeSocketToken: Int = 0
    private var hotspotProbeRunning: Boolean = false
    private var hotspotProbeSocket: Socket? = null
    private var hotspotProbeCandidates: LinkedHashMap<String, HotspotCandidate> = LinkedHashMap()
    private var bleProvisioningQrKey: String = ""
    private var bleProvisioningGeneration: Int = 0
    private var phoneHotspotStartSeq: Int = 0
    private var bleProvisioningRequest: CarLifeRequest? = null
    private var bleHandedOffToP2p: Boolean = false
    private var bleFallbackQrKey: String = ""
    private var bleFallbackRequest: CarLifeRequest? = null
    private var bleFallbackArmed: Boolean = false
    private var nextBlePermissionRequestId: Int =
        (System.currentTimeMillis() and 0x7FFFFFFF).toInt()
    private var pendingBlePermissionRequest: BlePermissionRequest? = null
    private var carLifeFallbackStage = CarLifeFallbackStage.NONE
    private var carLifeFallbackToken = 0
    private var carLifeRequest: CarLifeRequest? = null
    private val instrumentChoiceTimeout = Runnable {
        mutableState.update { it.copy(awaitingInstrumentChoice = false) }
    }
    private var route: P2pController.Route? = null
    private var routeQrKey: String = ""
    private var routeTransport: String = ""
    private var pendingQrKey: String = ""
    private var pendingBindConfirmed: Boolean = false
    private var pendingTransport: String = ""
    private var source: CarLifeSession? = null
    private var output: InstrumentOutput? = null
    private var foreground = false
    private var autoOutput = false
    private val settings by lazy { getSharedPreferences("projection", MODE_PRIVATE) }

    override fun onCreate() {
        super.onCreate()

        val savedModel = InstrumentModel.entries.find { it.name == settings.getString("model", null) }
        val savedScale = StreamProfile.Scale.values().find { it.name == settings.getString("scale", null) } ?: StreamProfile.Scale.FIT
        val defaultCanvas = if (savedModel == InstrumentModel.DAYANG_VRX150) CarLifeCanvasPreset.COMPAT_800
        else CarLifeCanvasPreset.ULTRAWIDE_1200
        val savedCanvas = CarLifeCanvasPreset.entries.find { it.name == settings.getString("canvas_preset", null) } ?: defaultCanvas
        val savedQrSsid = settings.getString("qr_ssid", "").orEmpty()
        val savedQrPwd = settings.getString("qr_password", "").orEmpty()
        val savedQrMac = settings.getString("qr_mac", "").orEmpty()
        val savedQrBleAddress = settings.getString("qr_ble_address", "").orEmpty()
        val savedQrModelId = settings.getString("qr_model_id", "").orEmpty()
        val savedQrPeerName = settings.getString("qr_peer_name", "").orEmpty()
        val savedQrSn = settings.getString("qr_sn", "").orEmpty()
        val savedQrChannel = settings.getString("qr_channel", "").orEmpty()
        val savedQrIdentityKey = settings.getString("qr_identity_key", "").orEmpty()
        val savedQrNeedsPeerScan = settings.getBoolean("qr_needs_peer_scan", false)
        val savedQrMode = EasyConnQrParser.LinkMode.values().find { it.name == settings.getString("qr_link_mode", null) }
            ?: EasyConnQrParser.LinkMode.WIFI_DIRECT
        preview.scaleMode = savedScale
        mutableState.update {
            val activeModel = savedModel ?: it.model
            val reqW = if (activeModel.isEasyConn) savedCanvas.width else activeModel.requestWidth
            val reqH = if (activeModel.isEasyConn) savedCanvas.height else activeModel.requestHeight
            it.copy(fps = settings.getInt("fps", 20).takeIf { fps -> fps in listOf(20, 25, 30) } ?: 20,
                model = activeModel,
                scale = savedScale,
                canvasPreset = savedCanvas,
                qrSsid = savedQrSsid,
                qrPassword = savedQrPwd,
                qrMac = savedQrMac,
                qrBleAddress = savedQrBleAddress,
                qrModelId = savedQrModelId,
                qrPeerName = savedQrPeerName,
                qrSn = savedQrSn,
                qrChannel = savedQrChannel,
                qrIdentityKey = savedQrIdentityKey,
                qrLinkMode = savedQrMode,
                qrNeedsPeerScan = savedQrNeedsPeerScan,
                width = reqW,
                height = reqH)
        }
        p2p = P2pController(this, object : P2pController.Listener {
            override fun log(message: String) = record(message)
            override fun peers(peers: List<WifiP2pDevice>) = mutableState.update { it.copy(peers = peers) }
            override fun route(next: P2pController.Route?) = onRouteChanged(next, "p2p")
            override fun connectionStatus(message: String, connecting: Boolean) {
                if (bleOrHotspotActive()) return
                mutableState.update { it.copy(connection = message, connecting = connecting) }
            }
            override fun connectionFailed(message: String) {
                if (!bleOrHotspotActive()) onP2pConnectionFailed(message)
            }
        })
        wifiAp = WifiApConnector(this, object : WifiApConnector.Listener {
            override fun log(message: String) = record(message)
            override fun route(next: P2pController.Route?) = onRouteChanged(next, "ap")
            override fun status(message: String, connecting: Boolean) {
                if (bleOrHotspotActive()) return
                mutableState.update { it.copy(connection = message, connecting = connecting) }
            }
        })
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "投屏会话", NotificationManager.IMPORTANCE_LOW))
    }

    private fun beginConnection(confirmed: Boolean, transport: String) {
        pendingQrKey = state.value.qrIdentityKey
        pendingBindConfirmed = confirmed
        pendingTransport = transport
    }

    private fun clearPendingConnection() {
        pendingQrKey = ""
        pendingBindConfirmed = false
        pendingTransport = ""
    }

    private fun armBleFallback(qrKey: String, owner: CarLifeRequest? = null) {
        val current = state.value
        if (qrKey.isBlank() || !current.qrNeedsPeerScan || current.qrBleAddress.isBlank()) {
            clearBleFallback()
            return
        }
        bleFallbackQrKey = qrKey
        bleFallbackRequest = owner
        bleFallbackArmed = true
    }

    private fun clearBleFallback() {
        bleFallbackQrKey = ""
        bleFallbackRequest = null
        bleFallbackArmed = false
    }

    private fun onP2pConnectionFailed(message: String) {
        if (bleHandedOffToP2p) {
            bleHandedOffToP2p = false
            bleProvisioningQrKey = ""
            bleProvisioningRequest = null
        }
        val current = state.value
        if (!bleFallbackArmed || bleFallbackQrKey != current.qrIdentityKey) return
        val owner = bleFallbackRequest
        clearBleFallback()
        if (!current.qrNeedsPeerScan || current.qrBleAddress.isBlank()) return
        if (owner != null && carLifeRequest !== owner) {
            record("CarLife 已停止，已取消蓝牙配网回退")
            return
        }
        if (!hasBlePermission()) {
            requestBlePermissionForProvisioning(owner)
            return
        }
        record("上次保存的 WLAN 直连不可用，改用蓝牙配网：$message")
        startBleProvisioning(owner)
    }

    private fun closeBleProvisioning() {
        bleProvisioningGeneration++
        bleProvisioner?.close()
        bleProvisioner = null
        closePhoneHotspot()
        bleHandedOffToP2p = false
        bleProvisioningQrKey = ""
        bleProvisioningRequest = null
    }

    private fun closePhoneHotspot() {
        cancelHotspotProbe()
        phoneHotspot?.close()
        phoneHotspot = null
        mutableState.update { it.copy(phoneHotspotStartRequestId = 0) }
    }

    internal fun startPendingPhoneHotspot(requestId: Int) {
        if (requestId <= 0 || state.value.phoneHotspotStartRequestId != requestId) return
        val controller = phoneHotspot ?: return
        mutableState.update {
            it.copy(phoneHotspotStartRequestId = 0, connection = "正在创建手机热点…")
        }
        controller.startFromForeground()
    }

    private fun hotspotProbeSessionCurrent(
        generation: Int,
        qrKey: String,
        provisioner: BleNetProvisioner,
        hotspot: PhoneHotspotController,
    ): Boolean =
        generation == bleProvisioningGeneration &&
            state.value.qrIdentityKey == qrKey &&
            bleProvisioner === provisioner &&
            phoneHotspot === hotspot

    private fun beginHotspotProbe(
        candidates: List<HotspotCandidate>,
        generation: Int,
        qrKey: String,
        provisioner: BleNetProvisioner,
        hotspot: PhoneHotspotController,
        name: String,
    ) {
        val merged = LinkedHashMap<String, HotspotCandidate>()
        candidates.forEach { merged[it.route.remote().hostAddress.orEmpty()] = it }
        synchronized(hotspotProbeSocketLock) {
            hotspotProbeCandidates.values.forEach {
                merged.putIfAbsent(it.route.remote().hostAddress.orEmpty(), it)
            }
        }
        val previous = synchronized(hotspotProbeSocketLock) {
            if (hotspotProbeRunning) LinkedHashMap(hotspotProbeCandidates) else null
        }
        val unchanged = previous != null &&
            merged.keys == previous.keys &&
            merged.values.map { it.carIp to it.mask }.toSet() ==
            previous.values.map { it.carIp to it.mask }.toSet()
        synchronized(hotspotProbeSocketLock) {
            hotspotProbeCandidates = merged
        }
        if (unchanged) return

        hotspotProbeToken++
        val token = hotspotProbeToken
        closeHotspotProbeSocket()
        hotspotProbeRunning = true
        probeExecutor.execute {
            val cancellation = object : EasyConnPxcConnection.ProbeCancellation {
                override fun isCancelled(): Boolean =
                    token != hotspotProbeToken ||
                        !hotspotProbeSessionCurrent(generation, qrKey, provisioner, hotspot)

                override fun onSocket(socket: Socket?) {
                    synchronized(hotspotProbeSocketLock) {
                        if (socket == null) {
                            if (hotspotProbeSocketToken == token) {
                                hotspotProbeSocket = null
                                hotspotProbeSocketToken = 0
                            }
                        } else if (isCancelled()) {
                            runCatching { socket.close() }
                        } else {
                            hotspotProbeSocket = socket
                            hotspotProbeSocketToken = token
                        }
                    }
                }
            }
            var accepted: HotspotCandidate? = null
            var acceptedLocal: Inet4Address? = null
            var lastError = ""
            val attempted = HashSet<String>()
            while (true) {
                if (cancellation.isCancelled()) break
                val candidate = nextHotspotCandidate(attempted) ?: break
                attempted.add(candidate.route.remote().hostAddress.orEmpty())
                val local = runCatching {
                    EasyConnPxcConnection.probePxcLocal(candidate.route, 10930, cancellation)
                }.onFailure { lastError = it.message.orEmpty() }
                    .getOrNull()
                if (local != null && hotspot.isConfirmedProbeAddress(
                        candidate.carIp,
                        candidate.mask,
                        local,
                    )
                ) {
                    accepted = candidate
                    acceptedLocal = local
                    break
                }
                if (local != null) {
                    lastError = "候选 ${candidate.carIp} 的 PXC 应答来自非热点接口 $local"
                }
            }
            val selected = accepted
            val selectedLocal = acceptedLocal
            main.post {
                if (token != hotspotProbeToken ||
                    !hotspotProbeSessionCurrent(generation, qrKey, provisioner, hotspot)
                ) {
                    return@post
                }
                hotspotProbeRunning = false
                synchronized(hotspotProbeSocketLock) {
                    hotspotProbeCandidates.clear()
                }
                if (selected == null || selectedLocal == null) {
                    record(
                        if (lastError.isNotBlank()) {
                            "仪表热点 PXC 探测失败：$lastError"
                        } else {
                            "仪表热点地址均未响应 EasyConn 10930"
                        }
                    )
                    return@post
                }
                val confirmed = runCatching {
                    hotspot.confirmedRoute(
                        selected.carIp,
                        selected.mask,
                        selectedLocal,
                        name,
                    )
                }.onFailure {
                    record("无法确认手机热点范围：${it.message}")
                }.getOrNull() ?: return@post
                mutableState.update {
                    it.copy(
                        connection = "仪表已加入手机热点，正在建立投屏…",
                        connecting = true,
                    )
                }
                record(
                    "仪表热点 PXC 探测通过：${confirmed.remote().hostAddress}" +
                        "（本机 ${confirmed.local().hostAddress}，子网 ${selected.carIp}/${selected.mask}）"
                )
                cancelHotspotProbe()
                provisioner.completePhoneHotspot {
                    if (generation != bleProvisioningGeneration ||
                        state.value.qrIdentityKey != qrKey ||
                        phoneHotspot !== hotspot ||
                        bleProvisioner !== provisioner
                    ) return@completePhoneHotspot
                    beginConnection(true, "hotspot")
                    bleProvisioner = null
                    bleProvisioningQrKey = ""
                    bleProvisioningRequest = null
                    onRouteChanged(confirmed, "hotspot")
                }
            }
        }
    }

    private fun nextHotspotCandidate(attempted: Set<String>): HotspotCandidate? =
        synchronized(hotspotProbeSocketLock) {
            hotspotProbeCandidates.values.firstOrNull {
                it.route.remote().hostAddress.orEmpty() !in attempted
            }
        }

    private fun closeHotspotProbeSocket() {
        val socket = synchronized(hotspotProbeSocketLock) {
            val current = hotspotProbeSocket
            hotspotProbeSocket = null
            hotspotProbeSocketToken = 0
            current
        }
        runCatching { socket?.close() }
    }

    private fun cancelHotspotProbe() {
        hotspotProbeToken++
        hotspotProbeRunning = false
        synchronized(hotspotProbeSocketLock) {
            hotspotProbeCandidates.clear()
        }
        closeHotspotProbeSocket()
    }

    private fun bleOrHotspotActive(): Boolean =
        bleProvisioner != null ||
                (bleProvisioningQrKey.isNotBlank() && !bleHandedOffToP2p) ||
                phoneHotspot != null

    private fun hasBlePermission(): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestBlePermissionForProvisioning(owner: CarLifeRequest? = null) {
        if (hasBlePermission()) return
        val qrKey = state.value.qrIdentityKey
        if (qrKey.isBlank()) return
        val existing = pendingBlePermissionRequest
        if (existing != null && existing.qrKey == qrKey && existing.owner === owner) return
        val request = BlePermissionRequest(++nextBlePermissionRequestId, qrKey, owner)
        pendingBlePermissionRequest = request
        val message = "需要附近设备权限，才能通过蓝牙重新配网"
        record(message)
        mutableState.update {
            it.copy(
                blePermissionRequestId = request.id,
                connecting = false,
                connection = message,
                output = message,
            )
        }
    }

    private fun cancelBlePermissionRequest(owner: CarLifeRequest? = null) {
        val request = pendingBlePermissionRequest ?: return
        if (owner != null && request.owner !== owner) return
        pendingBlePermissionRequest = null
        mutableState.update {
            if (it.blePermissionRequestId == request.id) {
                it.copy(blePermissionRequestId = 0)
            } else it
        }
    }

    internal fun completeBlePermissionRequest(requestId: Int, granted: Boolean) {
        val request = pendingBlePermissionRequest ?: return
        if (request.id != requestId) return
        pendingBlePermissionRequest = null
        mutableState.update {
            if (it.blePermissionRequestId == requestId) {
                it.copy(blePermissionRequestId = 0)
            } else it
        }
        if (!granted) {
            record("未授予附近设备权限，已取消蓝牙配网回退")
            return
        }
        val current = state.value
        if (request.qrKey != current.qrIdentityKey ||
            !current.qrNeedsPeerScan ||
            current.qrBleAddress.isBlank()
        ) {
            record("二维码已更换，已忽略旧的蓝牙权限结果")
            return
        }
        if (request.owner != null && carLifeRequest !== request.owner) {
            record("CarLife 已停止，已忽略旧的蓝牙权限结果")
            return
        }
        startBleProvisioning(request.owner)
    }

    private fun cancelInstrumentConnectionForQrChange() {
        val hotspotRoute = routeTransport == "hotspot"
        val bleActive = bleProvisioner != null || bleProvisioningQrKey.isNotBlank() ||
                phoneHotspot != null || hotspotRoute
        val oldPendingTransport = pendingTransport
        clearInstrumentChoiceWait()
        clearBleFallback()
        cancelBlePermissionRequest()
        if (!bleActive && oldPendingTransport.isBlank()) return
        if (bleActive) closeBleProvisioning()
        clearPendingConnection()
        if (hotspotRoute) onRouteChanged(null, "hotspot")
        if (oldPendingTransport == "p2p" || (bleActive && !hotspotRoute)) p2p.disconnect()
        if (oldPendingTransport == "ap") wifiAp.disconnect()
        val message = "二维码已更换，已取消旧仪表的连接操作"
        record(message)
        mutableState.update {
            it.copy(connecting = false, connection = message, output = message)
        }
    }

    private fun onRouteChanged(next: P2pController.Route?, sourceTransport: String = "") {
        val current = state.value
        if (next == null && sourceTransport.isNotBlank()) {
            val provisioning = bleOrHotspotActive()
            val activeHotspotRoute = route != null && routeTransport == "hotspot"
            val otherActiveRoute = route != null && routeTransport.isNotBlank() &&
                    sourceTransport != routeTransport
            if (sourceTransport != "hotspot" && (provisioning || activeHotspotRoute)) {
                record("忽略 $sourceTransport 的旧链路断开，手机热点仍在准备或使用中")
                return
            }
            if (otherActiveRoute) {
                record("忽略 $sourceTransport 的旧链路断开，当前仍是 $routeTransport")
                return
            }
        }
        if (next == null) {
            if (route != null) stopOutput()
            closePhoneHotspot()
            route = null
            routeQrKey = ""
            routeTransport = ""
            clearPendingConnection()
            mutableState.update { it.copy(
                connected = false,
                connecting = false,
                output = if (autoOutput) "等待连接仪表" else it.output,
            ) }
            return
        }

        val stale = RouteBindingPolicy.staleRoute(
            current.model.isEasyConn,
            pendingTransport.isNotBlank(),
            pendingQrKey,
            current.qrIdentityKey,
        )
        if (stale) {
            stopOutput()
            record("连接返回时二维码已更换，忽略旧仪表 " + next.target().name())
            mutableState.update { it.copy(connecting = false, connection = "二维码已更换，已忽略旧仪表连接") }
            route = null
            routeQrKey = ""
            routeTransport = ""
            if (bleProvisioningQrKey.isNotBlank() && bleProvisioningQrKey == pendingQrKey) {
                closeBleProvisioning()
            }
            if (pendingBlePermissionRequest?.qrKey == pendingQrKey) {
                cancelBlePermissionRequest()
            }
            clearBleFallback()
            val transport = pendingTransport
            clearPendingConnection()
            main.post {
                when (transport) {
                    "ap" -> wifiAp.disconnect()
                    "hotspot" -> closePhoneHotspot()
                    else -> p2p.disconnect()
                }
            }
            return
        }

        val previousRoute = route
        val previousSessionKey = routeQrKey
        val wasOutputting = output != null
        val isNewRequest = pendingTransport.isNotBlank()
        val sameSession = !isNewRequest && previousSessionKey.isNotBlank() &&
                previousSessionKey == current.qrIdentityKey
        if (next != previousRoute && (!sameSession || wasOutputting)) stopOutput()
        route = next
        val transport = pendingTransport.ifBlank { routeTransport }.ifBlank {
            if (current.qrLinkMode == EasyConnQrParser.LinkMode.WIFI_AP) "ap" else "p2p"
        }
        val sessionKey = RouteBindingPolicy.sessionKey(
            current.model.isEasyConn,
            isNewRequest,
            pendingBindConfirmed,
            qrMatchesTarget(next.target()),
            current.qrIdentityKey,
            previousSessionKey,
        )
        routeQrKey = sessionKey
        routeTransport = transport
        bleProvisioningQrKey = ""
        bleProvisioningRequest = null
        bleHandedOffToP2p = false
        clearBleFallback()
        cancelBlePermissionRequest()
        val key = current.model.name
        if (transport != "hotspot" && current.model.isEasyConn && RouteBindingPolicy.shouldSaveBinding(
                true, isNewRequest, current.qrIdentityKey, sessionKey,
            )) {
            settings.edit()
                .putString("target_${transport}_name_$key", next.target().name())
                .putString("target_${transport}_mac_$key", next.target().mac())
                .putString("target_${transport}_qr_$key", sessionKey)
                .apply()
        } else if (!current.model.isEasyConn) {
            settings.edit()
                .putString("target_name_$key", next.target().name())
                .putString("target_mac_$key", next.target().mac())
                .apply()
        }
        clearPendingConnection()
        mutableState.update { it.copy(
            connected = true,
            connecting = false,
            connection = "已连接 " + next.target().name(),
        ) }
        val canAutoOutput = RouteBindingPolicy.canAutoOutput(
            current.model.isEasyConn,
            current.qrIdentityKey,
            routeQrKey,
        )
        if (canAutoOutput) clearInstrumentChoiceWait()
        if (canAutoOutput && (autoOutput || wasOutputting)) {
            startOutput(false)
        } else if (!canAutoOutput && (autoOutput || wasOutputting)) {
            val message = "连接已建立，但未与当前二维码绑定，请手动确认后再出画"
            record(message)
            mutableState.update { it.copy(output = message) }
        }
    }

    private fun qrMatchesTarget(target: Target): Boolean {
        val current = state.value
        if (current.qrIdentityKey.isBlank()) return false
        val targetName = target.name().lowercase()
        val hints = listOf(current.qrSn, current.qrPeerName, current.qrSsid)
            .map { it.trim().lowercase() }
            .filter { it.isNotBlank() }
        if (hints.any { targetName.contains(it) }) return true
        val qrMac = current.qrMac
        return qrMac.length == 17 && target.mac().length == 17 &&
                qrMac.substring(3).equals(target.mac().substring(3), ignoreCase = true)
    }

    private fun routeMatchesCurrentQr(): Boolean {
        val current = state.value
        return route != null && RouteBindingPolicy.canAutoOutput(
            current.model.isEasyConn,
            current.qrIdentityKey,
            routeQrKey,
        )
    }

    override fun onBind(intent: Intent): IBinder = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            stopOutput()
            stopCarLife()
        }
        return START_NOT_STICKY
    }

    internal fun scan() {
        closeBleProvisioning()
        clearBleFallback()
        cancelBlePermissionRequest()
        p2p.scan()
    }

    internal fun selectModel(model: InstrumentModel) {
        if (state.value.connecting || route != null) return
        val preset = if (model == InstrumentModel.DAYANG_VRX150) CarLifeCanvasPreset.COMPAT_800 else state.value.canvasPreset
        val nextFps = if (model == InstrumentModel.DAYANG_VRX150) 25 else state.value.fps
        val reqW = if (model.isEasyConn) preset.width else model.requestWidth
        val reqH = if (model.isEasyConn) preset.height else model.requestHeight
        mutableState.update { it.copy(model = model, width = reqW, height = reqH, fps = nextFps) }
        settings.edit().putString("model", model.name).putString("canvas_preset", preset.name).putInt("fps", nextFps).apply()
    }

    internal fun selectScale(scale: StreamProfile.Scale) {
        preview.scaleMode = scale
        mutableState.update { it.copy(scale = scale) }
        settings.edit().putString("scale", scale.name).apply()
        record("画面填充模式已切换为：" + scaleTitle(scale))
    }

    internal fun selectCanvasPreset(preset: CarLifeCanvasPreset) {
        if (source != null) return
        val model = state.value.model
        val reqW = if (model.isEasyConn) preset.width else model.requestWidth
        val reqH = if (model.isEasyConn) preset.height else model.requestHeight
        mutableState.update { it.copy(canvasPreset = preset, width = reqW, height = reqH) }
        settings.edit().putString("canvas_preset", preset.name).apply()
    }

    internal fun connect(device: WifiP2pDevice) {
        if (!state.value.model.matches(device.deviceName)) return
        if (state.value.qrLinkMode != EasyConnQrParser.LinkMode.WIFI_DIRECT) {
            mutableState.update { it.copy(qrLinkMode = EasyConnQrParser.LinkMode.WIFI_DIRECT) }
            settings.edit().putString("qr_link_mode", EasyConnQrParser.LinkMode.WIFI_DIRECT.name).apply()
        }
        wifiAp.disconnect()
        runCatching { Target(device.deviceName.orEmpty(), device.deviceAddress.orEmpty()) }
            .onSuccess {
                if (p2p.connect(it, false, state.value.model.isEasyConn)) beginConnection(true, "p2p")
            }
            .onFailure { record("设备缺少完整名称或地址") }
    }

    internal fun applyQrText(raw: String): Result<EasyConnQrParser.ParsedQr> = runCatching {
        val parsed = EasyConnQrParser.parse(raw)
        saveQrConfig(parsed)
        val modeLabel = if (parsed.recommendedMode() == EasyConnQrParser.LinkMode.WIFI_DIRECT) "WLAN 直连" else "车机热点"
        record(
            "二维码解析成功：SSID=${parsed.ssid()}，P2P名=${parsed.peerName().ifEmpty { "-" }}，" +
                "ModelID=${parsed.modelId().ifEmpty { "-" }}，Channel=${parsed.channel().ifEmpty { "-" }}，" +
                "SN=${parsed.sn().ifEmpty { "-" }}，MAC=${parsed.mac().ifEmpty { "-" }}，" +
                "BLE=${parsed.bleAddress().ifEmpty { "-" }}，推荐=${modeLabel}" +
                (if (parsed.needsPeerScan()) "，无 Wi-Fi 名称：按蓝牙配网码连接仪表" else ""),
        )
        parsed
    }

    internal fun saveQrConfig(parsed: EasyConnQrParser.ParsedQr) {
        val previous = state.value
        val cleanSsid = parsed.ssid().trim()
        val cleanPwd = parsed.password().trim()
        val cleanMac = EasyConnQrParser.normalizeMac(parsed.mac())
        val cleanBleAddress = EasyConnQrParser.normalizeMac(parsed.bleAddress())
        val cleanModel = parsed.modelId().trim()
        val cleanPeer = parsed.peerName().trim()
        val cleanSn = parsed.sn().trim()
        val cleanChannel = parsed.channel().trim()
        val cleanIdentityKey = buildQrIdentityKey(
            cleanSsid, cleanMac, cleanModel, cleanSn, cleanBleAddress, cleanPeer,
        )
        if (previous.qrIdentityKey != cleanIdentityKey) {
            cancelInstrumentConnectionForQrChange()
        }
        mutableState.update {
            it.copy(
                qrSsid = cleanSsid,
                qrPassword = cleanPwd,
                qrMac = cleanMac,
                qrBleAddress = cleanBleAddress,
                qrModelId = cleanModel,
                qrPeerName = cleanPeer,
                qrSn = cleanSn,
                qrChannel = cleanChannel,
                qrIdentityKey = cleanIdentityKey,
                qrLinkMode = parsed.recommendedMode(),
                qrNeedsPeerScan = parsed.needsPeerScan(),
            )
        }
        settings.edit()
            .putString("qr_ssid", cleanSsid)
            .putString("qr_password", cleanPwd)
            .putString("qr_mac", cleanMac)
            .putString("qr_ble_address", cleanBleAddress)
            .putString("qr_model_id", cleanModel)
            .putString("qr_peer_name", cleanPeer)
            .putString("qr_sn", cleanSn)
            .putString("qr_channel", cleanChannel)
            .putString("qr_identity_key", cleanIdentityKey)
            .putString("qr_link_mode", parsed.recommendedMode().name)
            .putBoolean("qr_needs_peer_scan", parsed.needsPeerScan())
            .apply()
        pauseOutputForQrChange()
    }

    private fun buildQrIdentityKey(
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

    private fun pauseOutputForQrChange() {
        if (route == null || routeMatchesCurrentQr()) return
        stopOutput()
        val message = "二维码已更换，当前连接已暂停出画，请重新确认仪表"
        record(message)
        mutableState.update { it.copy(output = message) }
    }

    internal fun saveQrConfig(
        ssid: String,
        password: String,
        mac: String,
        modelId: String,
        mode: EasyConnQrParser.LinkMode,
    ) {
        val cleanSsid = ssid.trim()
        val cleanPwd = password.trim()
        val cleanMac = EasyConnQrParser.normalizeMac(mac)
        val cleanModel = modelId.trim()
        val previous = state.value
        val sameImportedIdentity = cleanSsid == previous.qrSsid &&
                cleanMac == previous.qrMac &&
                cleanModel == previous.qrModelId
        val keepPeerScan = sameImportedIdentity && previous.qrNeedsPeerScan
        val cleanPeer = if (sameImportedIdentity) previous.qrPeerName.ifBlank { cleanSsid } else cleanSsid
        val cleanSn = if (sameImportedIdentity) previous.qrSn else ""
        val cleanBleAddress = if (sameImportedIdentity) previous.qrBleAddress else ""
        val cleanChannel = if (sameImportedIdentity) previous.qrChannel else ""
        val effectiveMode = if (keepPeerScan && cleanSsid.isBlank()) {
            EasyConnQrParser.LinkMode.WIFI_DIRECT
        } else {
            mode
        }
        val cleanIdentityKey = if (sameImportedIdentity && previous.qrIdentityKey.isNotBlank()) {
            previous.qrIdentityKey
        } else {
            buildQrIdentityKey(cleanSsid, cleanMac, cleanModel, "", "", cleanPeer)
        }
        if (previous.qrIdentityKey != cleanIdentityKey) {
            cancelInstrumentConnectionForQrChange()
        }
        mutableState.update {
            it.copy(
                qrSsid = cleanSsid,
                qrPassword = cleanPwd,
                qrMac = cleanMac,
                qrBleAddress = cleanBleAddress,
                qrModelId = cleanModel,
                qrPeerName = cleanPeer,
                qrSn = cleanSn,
                qrChannel = cleanChannel,
                qrIdentityKey = cleanIdentityKey,
                qrLinkMode = effectiveMode,
                qrNeedsPeerScan = keepPeerScan,
            )
        }
        settings.edit()
            .putString("qr_ssid", cleanSsid)
            .putString("qr_password", cleanPwd)
            .putString("qr_mac", cleanMac)
            .putString("qr_ble_address", cleanBleAddress)
            .putString("qr_model_id", cleanModel)
            .putString("qr_peer_name", cleanPeer)
            .putString("qr_sn", cleanSn)
            .putString("qr_channel", cleanChannel)
            .putString("qr_identity_key", cleanIdentityKey)
            .putString("qr_link_mode", effectiveMode.name)
            .putBoolean("qr_needs_peer_scan", keepPeerScan)
            .apply()
        pauseOutputForQrChange()
    }

    internal fun connectSavedEasyConn() {
        val current = state.value
        val ssid = current.qrSsid.trim()
        if (current.qrNeedsPeerScan) {
            val saved = savedEasyConnTarget(current)
            if (saved != null) {
                wifiAp.disconnect()
                if (p2p.connect(saved, true, true)) {
                    armBleFallback(current.qrIdentityKey)
                    beginConnection(true, "p2p")
                    return
                }
            }
            if (current.qrBleAddress.isNotBlank()) {
                startBleProvisioning()
                return
            }
            wifiAp.disconnect()
            record("二维码只有型号/SN，没有蓝牙地址：正在扫描 WLAN 直连设备，请选择仪表")
            mutableState.update { it.copy(connection = "二维码缺少蓝牙地址，请扫描 WLAN 直连仪表") }
            p2p.scan()
            return
        }
        if (ssid.isEmpty()) {
            record("请先扫描仪表二维码或填写 Wi-Fi 名称")
            mutableState.update { it.copy(connection = "请先扫码或输入 Wi-Fi 名称") }
            return
        }
        if (current.qrLinkMode == EasyConnQrParser.LinkMode.WIFI_AP) {
            p2p.disconnect()
            beginConnection(true, "ap")
            wifiAp.connect(ssid, current.qrPassword, current.qrMac)
        } else {
            wifiAp.disconnect()
            val mac = current.qrMac.ifBlank { "02:00:00:00:00:00" }
            val peerName = current.qrPeerName.ifBlank { ssid }
            runCatching { Target(peerName, mac) }
                .onSuccess {
                    if (p2p.connect(it, false, true)) beginConnection(true, "p2p")
                }
                .onFailure { record("二维码中的名称或 MAC 格式无效：" + it.message) }
        }
    }

    internal fun adoptActiveP2p(expected: P2pController.GroupInfo?) {
        if (expected == null) {
            record("请先确认当前 WLAN 直连组主")
            return
        }
        if (state.value.qrLinkMode != EasyConnQrParser.LinkMode.WIFI_DIRECT) {
            mutableState.update { it.copy(qrLinkMode = EasyConnQrParser.LinkMode.WIFI_DIRECT) }
            settings.edit().putString("qr_link_mode", EasyConnQrParser.LinkMode.WIFI_DIRECT.name).apply()
        }
        wifiAp.disconnect()
        if (p2p.adoptActiveGroup(
                state.value.qrPeerName.ifBlank { state.value.qrSsid }.ifBlank { "EasyConn" },
                expected.address(),
            )) {
            beginConnection(true, "p2p")
        }
    }

    internal fun inspectActiveP2p(callback: (P2pController.GroupInfo?) -> Unit) {
        p2p.describeActiveGroup(P2pController.GroupDescriptionListener { callback(it) })
    }

    internal fun requiresBleProvisioning(): Boolean {
        val current = state.value
        if (!current.qrNeedsPeerScan || current.qrBleAddress.isBlank()) return false
        if (current.connected && routeMatchesCurrentQr()) return false
        return savedEasyConnTarget(current) == null
    }

    private fun savedEasyConnTarget(current: ProjectionState): Target? {
        val key = current.model.name
        val savedName = settings.getString("target_p2p_name_" + key, null) ?: return null
        val savedMac = settings.getString("target_p2p_mac_" + key, null) ?: return null
        val savedQrKey = settings.getString("target_p2p_qr_" + key, "").orEmpty()
        if (savedQrKey.isBlank() || savedQrKey != current.qrIdentityKey) return null
        if (!current.model.matches(savedName)) return null
        return runCatching { Target(savedName, savedMac) }.getOrNull()
    }

    private fun startBleProvisioning(owner: CarLifeRequest? = null) {
        val current = state.value
        if (current.connecting) return
        if (!hasBlePermission()) {
            requestBlePermissionForProvisioning(owner)
            return
        }
        cancelBlePermissionRequest()
        val address = current.qrBleAddress.trim()
        if (address.isBlank()) {
            record("二维码缺少蓝牙配网地址，请重新扫码")
            mutableState.update { it.copy(connection = "二维码缺少蓝牙配网地址") }
            return
        }

        closeBleProvisioning()
        clearBleFallback()
        if (route != null) onRouteChanged(null)
        val qrKey = current.qrIdentityKey
        val generation = ++bleProvisioningGeneration
        bleHandedOffToP2p = false
        bleProvisioningQrKey = qrKey
        bleProvisioningRequest = owner
        p2p.disconnect()
        wifiAp.disconnect()
        mutableState.update {
            it.copy(
                connected = false,
                connecting = true,
                connection = "正在通过蓝牙配网，请保持仪表通电…",
                output = "正在通过蓝牙配网，请保持仪表通电",
            )
        }
        record("开始蓝牙配网：$address")

        var provisioner: BleNetProvisioner? = null
        val provisionerListener = object : BleNetProvisioner.Listener {
                override fun onLog(message: String) {
                    if (generation == bleProvisioningGeneration) record(message)
                }

                override fun onReady(device: BleProtocolCodec.CarNetDevice) {
                    if (generation != bleProvisioningGeneration ||
                        state.value.qrIdentityKey != qrKey ||
                        bleProvisioner !== provisioner
                    ) {
                        provisioner?.close()
                        return
                    }
                    closePhoneHotspot()
                    val name = device.name().trim()
                        .ifBlank { device.ssid().trim() }
                        .ifBlank { state.value.qrPeerName.trim() }
                        .ifBlank { "EasyConn" }
                    val target = runCatching { Target(name, device.mac()) }.getOrNull()
                    if (target == null) {
                        bleProvisioner = null
                        bleProvisioningQrKey = ""
                        bleProvisioningRequest = null
                        record("蓝牙配网成功，但仪表返回的 WLAN 直连信息无效")
                        mutableState.update {
                            it.copy(
                                connecting = false,
                                connection = "仪表返回的 WLAN 直连信息无效",
                                output = "仪表返回的 WLAN 直连信息无效",
                            )
                        }
                        return
                    }
                    record("蓝牙配网成功：${target.name()} ${target.mac()}，正在建立 WLAN 直连")
                    mutableState.update {
                        it.copy(connection = "正在连接 ${target.name()}…", connecting = true)
                    }
                    if (!p2p.connect(target, false, true)) {
                        bleProvisioner = null
                        bleProvisioningQrKey = ""
                        bleProvisioningRequest = null
                        clearBleFallback()
                        record("蓝牙配网成功，但 P2P 连接未能启动，请检查 Wi-Fi 与定位权限")
                        mutableState.update {
                            it.copy(
                                connecting = false,
                                connection = "P2P 连接未能启动，请检查 Wi-Fi 与定位权限",
                                output = "P2P 连接未能启动，请检查 Wi-Fi 与定位权限",
                            )
                        }
                        return
                    }
                    beginConnection(true, "p2p")
                    bleHandedOffToP2p = true
                    bleProvisioner = null
                }

                override fun onPhoneHotspotRequired() {
                    if (generation != bleProvisioningGeneration ||
                        state.value.qrIdentityKey != qrKey ||
                        bleProvisioner !== provisioner
                    ) {
                        return
                    }
                    closePhoneHotspot()
                    lateinit var controller: PhoneHotspotController
                    controller = PhoneHotspotController(
                        this@ProjectionService,
                        object : PhoneHotspotController.Listener {
                            override fun log(message: String) {
                                if (generation == bleProvisioningGeneration &&
                                    state.value.qrIdentityKey == qrKey &&
                                    phoneHotspot === controller
                                ) {
                                    record(message)
                                }
                            }

                            override fun ready(credentials: PhoneHotspotController.Credentials) {
                                if (generation != bleProvisioningGeneration ||
                                    state.value.qrIdentityKey != qrKey ||
                                    bleProvisioner !== provisioner ||
                                    phoneHotspot !== controller
                                ) {
                                    controller.close()
                                    return
                                }
                                provisioner?.providePhoneHotspot(
                                    credentials.ssid(),
                                    credentials.password(),
                                    credentials.auth(),
                                    credentials.bleIp(),
                                )
                                mutableState.update {
                                    it.copy(
                                        connection = "手机热点已开启，等待仪表加入…",
                                        connecting = true,
                                    )
                                }
                            }

                            override fun failed(message: String) {
                                if (generation != bleProvisioningGeneration ||
                                    state.value.qrIdentityKey != qrKey ||
                                    phoneHotspot !== controller
                                ) {
                                    controller.close()
                                    return
                                }
                                if (route != null && routeTransport == "hotspot") {
                                    record("手机热点已断开：$message")
                                    onRouteChanged(null, "hotspot")
                                } else {
                                    closeBleProvisioning()
                                    record("手机热点配网失败：$message")
                                }
                                mutableState.update {
                                    it.copy(connecting = false, connection = message, output = message)
                                }
                            }

                            override fun onLocalHotspotRequiresForeground() {
                                if (generation != bleProvisioningGeneration ||
                                    state.value.qrIdentityKey != qrKey ||
                                    bleProvisioner !== provisioner ||
                                    phoneHotspot !== controller
                                ) {
                                    controller.close()
                                    return
                                }
                                val nextId = ++phoneHotspotStartSeq
                                mutableState.update {
                                    it.copy(
                                        connection = "请留在 CarWithin，正在改用系统本地热点…",
                                        connecting = true,
                                        phoneHotspotStartRequestId = nextId,
                                    )
                                }
                            }
                        },
                        true,
                    )
                    phoneHotspot = controller
                    val nextId = ++phoneHotspotStartSeq
                    mutableState.update {
                        it.copy(
                            connection = "请留在 CarWithin，正在准备创建手机热点…",
                            connecting = true,
                            phoneHotspotStartRequestId = nextId,
                        )
                    }
                }

                override fun onCarNetInfo(info: BleProtocolCodec.CarNetInfo) {
                    if (generation != bleProvisioningGeneration ||
                        state.value.qrIdentityKey != qrKey ||
                        bleProvisioner !== provisioner ||
                        phoneHotspot == null
                    ) {
                        provisioner?.close()
                        return
                    }
                    val activeProvisioner = provisioner ?: return
                    val hotspot = phoneHotspot ?: return
                    val name = state.value.qrSn.trim()
                        .ifBlank { state.value.qrPeerName.trim() }
                        .ifBlank { "EasyConn" }
                    val candidates = info.endpoints()
                        .filter { BleProtocolCodec.isIpv4(it.ip()) }
                        .mapNotNull { endpoint ->
                            if (!hotspot.canRouteCandidate(endpoint.ip(), endpoint.mask())) {
                                record(
                                    "忽略仪表热点地址 ${endpoint.ip()}/${endpoint.mask()}：" +
                                        "不在已确认热点子网"
                                )
                                return@mapNotNull null
                            }
                            runCatching {
                                HotspotCandidate(
                                    hotspot.probeRoute(endpoint.ip(), name),
                                    endpoint.ip(),
                                    endpoint.mask(),
                                )
                            }
                                .onFailure {
                                    record("忽略仪表热点地址 ${endpoint.ip()}：${it.message}")
                                }
                                .getOrNull()
                        }
                    if (candidates.isEmpty()) {
                        record("仪表已加入手机热点，但 0x53 地址均不在已确认热点子网")
                        return
                    }
                    record(
                        "收到 0x53 仪表地址：" +
                            candidates.joinToString { "${it.carIp}/${it.mask}" }
                    )
                    mutableState.update {
                        it.copy(
                            connection = "正在确认仪表热点地址…",
                            connecting = true,
                        )
                    }
                    beginHotspotProbe(
                        candidates,
                        generation,
                        qrKey,
                        activeProvisioner,
                        hotspot,
                        name,
                    )
                }

                override fun onError(message: String) {
                    if (generation != bleProvisioningGeneration ||
                        state.value.qrIdentityKey != qrKey ||
                        bleProvisioner !== provisioner
                    ) {
                        provisioner?.close()
                        return
                    }
                    closePhoneHotspot()
                    bleProvisioner = null
                    bleProvisioningQrKey = ""
                    bleProvisioningRequest = null
                    clearBleFallback()
                    record("蓝牙配网失败：$message")
                    mutableState.update {
                        it.copy(
                            connecting = false,
                            connection = message,
                            output = message,
                            awaitingInstrumentChoice = it.qrNeedsPeerScan &&
                                carLifeFallbackStage == CarLifeFallbackStage.WAIT_INSTRUMENT,
                        )
                    }
                    if (state.value.qrNeedsPeerScan) {
                        if (state.value.awaitingInstrumentChoice) {
                            mutableState.update {
                                it.copy(source = "请在「当前输出」选择仪表。30 秒后将启动本机 CarLife")
                            }
                            main.removeCallbacks(instrumentChoiceTimeout)
                            main.postDelayed(instrumentChoiceTimeout, INSTRUMENT_CHOICE_WAIT_MS)
                        }
                        record("已改为扫描 WLAN 直连设备，可在列表中手动选择仪表")
                        p2p.scan()
                    }
                }
            }
        val created = BleNetProvisioner(
            this, address, provisionerListener, current.model == InstrumentModel.DAYANG_VRX150,
        )
        provisioner = created
        bleProvisioner = created
        p2p.afterClientGroupRemoval { cleared ->
            if (generation != bleProvisioningGeneration ||
                state.value.qrIdentityKey != qrKey ||
                bleProvisioner !== created
            ) return@afterClientGroupRemoval
            if (cleared) {
                created.start()
            } else {
                closeBleProvisioning()
                val message = "未能确认旧 WLAN 直连组已断开，请在系统设置检查后重试"
                record(message)
                mutableState.update { it.copy(connecting = false, connection = message, output = message) }
            }
        }
    }

    internal fun adoptCurrentWifi() {
        p2p.disconnect()
        beginConnection(true, "ap")
        wifiAp.adoptCurrentWifi(state.value.qrSsid, state.value.qrMac)
    }

    internal fun disconnect() {
        clearInstrumentChoiceWait()
        closeBleProvisioning()
        clearBleFallback()
        cancelBlePermissionRequest()
        onRouteChanged(null)
        p2p.disconnect()
        wifiAp.disconnect()
    }

    internal fun selectFps(fps: Int) {
        if (source != null || output != null || fps !in listOf(20, 25, 30)) return
        mutableState.update { it.copy(fps = fps) }
        settings.edit().putInt("fps", fps).apply()
    }

    private fun installedCarLifeHosts(): List<String> = listOf(
        "com.miui.carlink",
        "com.baidu.carlife.xiaomi",
        "com.baidu.carlife",
        "com.oplus.ocar",
    ).filter(::isPackageInstalled)

    private fun isPackageInstalled(packageName: String): Boolean =
        runCatching { packageManager.getPackageInfo(packageName, 0) }.isSuccess ||
            packageManager.getLaunchIntentForPackage(packageName) != null

    private fun isHarmonyCompatibilityEnvironment(): Boolean {
        val identity = listOf(Build.BRAND, Build.MANUFACTURER, Build.MODEL, Build.DEVICE)
            .joinToString(" ")
            .lowercase()
        return identity.contains("huawei") ||
            identity.contains("harmony") ||
            identity.contains("hongmeng")
    }

    private fun carLifeHostHint(): String {
        val hosts = installedCarLifeHosts()
        if (hosts.isEmpty()) {
            return if (isHarmonyCompatibilityEnvironment()) {
                "未检测到 CarWith / 百度 CarLife+。鸿蒙 + 卓易通无法运行依赖 MIUI 的小米 CarWith，" +
                    "请在卓易通内安装独立版百度 CarLife+ 后重试"
            } else {
                "未检测到 CarWith / 百度 CarLife+，请先安装车联组件后重试"
            }
        }
        if (isHarmonyCompatibilityEnvironment() &&
            hosts.none { it == "com.baidu.carlife" || it == "com.baidu.carlife.xiaomi" }
        ) {
            return "当前是鸿蒙/卓易通环境，小米 CarWith 依赖 MIUI 框架，通常无法启动；请改用独立版百度 CarLife+"
        }
        return ""
    }

    private fun scheduleCarLifeFallback(session: CarLifeSession, stage: CarLifeFallbackStage) {
        val token = ++carLifeFallbackToken
        main.postDelayed({
            if (token != carLifeFallbackToken || source !== session || carLifeFallbackStage != stage) {
                return@postDelayed
            }
            if (state.value.carLifeConnected) return@postDelayed
            when (stage) {
                CarLifeFallbackStage.WAIT_INITIAL -> {
                    carLifeFallbackStage = CarLifeFallbackStage.NEED_SETTINGS
                    mutableState.update { it.copy(carLifeFallbackStage = CarLifeFallbackStage.NEED_SETTINGS) }
                    record("CarLife 还没有连上，准备打开 CarWith 设置")
                }
                CarLifeFallbackStage.WAIT_RETRY -> {
                    carLifeFallbackStage = CarLifeFallbackStage.GAVE_UP
                    mutableState.update { it.copy(carLifeFallbackStage = CarLifeFallbackStage.GAVE_UP) }
                    record("CarLife 仍未连上。请确认 CarWith 的「连接与提示」已打开，然后停止并重新启动 CarLife")
                }
                else -> Unit
            }
        }, CAR_LIFE_CONNECT_WAIT_MS)
    }

    internal fun claimCarLifeSettingsRequest(): Boolean {
        if (carLifeFallbackStage != CarLifeFallbackStage.NEED_SETTINGS) return false
        if (waitingForBleInstrument()) return false
        carLifeFallbackToken++
        carLifeFallbackStage = CarLifeFallbackStage.WAIT_RETURN
        mutableState.update { it.copy(carLifeFallbackStage = CarLifeFallbackStage.WAIT_RETURN) }
        return true
    }

    internal fun beginCarLifeRetry(): Boolean {
        if (carLifeFallbackStage != CarLifeFallbackStage.WAIT_RETURN) return false
        if (carLifeRequest == null || waitingForBleInstrument()) return false
        source?.let { previous ->
            source = null
            previous.close()
        }
        record("已从 CarWith 设置返回，重新给 CarLife 手机端 60 秒启动时间")
        startCarLifeAttempt(CarLifeFallbackStage.WAIT_RETRY)
        return true
    }

    internal fun giveUpCarLifeFallback() {
        carLifeFallbackToken++
        carLifeFallbackStage = CarLifeFallbackStage.GAVE_UP
        mutableState.update { it.copy(carLifeFallbackStage = CarLifeFallbackStage.GAVE_UP) }
    }

    internal fun startCarLife(withInstrument: Boolean = false, canReconnect: Boolean = false): Boolean {
        if (source != null || carLifeRequest != null) return false
        if (state.value.testPattern) stopOutput()
        keepRunning()
        val hostHint = carLifeHostHint()
        if (hostHint.isNotBlank()) {
            record(hostHint)
        } else {
            record("已检测到本机车联组件：" + installedCarLifeHosts().joinToString())
        }
        carLifeRequest = CarLifeRequest()
        autoOutput = withInstrument
        val current = state.value
        val mayNeedPhoneHotspot = current.model.isEasyConn && current.qrNeedsPeerScan &&
            current.qrBleAddress.isNotBlank() && (!current.connected || !routeMatchesCurrentQr())
        val instrumentPending = waitingForBleInstrument()
        val waitForInstrument = instrumentPending || (withInstrument && mayNeedPhoneHotspot)
        if (waitForInstrument) {
            carLifeFallbackStage = CarLifeFallbackStage.WAIT_INSTRUMENT
            val message = "先连接仪表，请留在 CarWithin，配网结束后会启动本机 CarLife"
            mutableState.update {
                it.copy(carLifeRunning = true, carLifeFallbackStage = carLifeFallbackStage, source = message)
            }
            record(message)
        } else {
            startCarLifeAttempt(CarLifeFallbackStage.WAIT_INITIAL)
        }
        if (withInstrument && !instrumentPending) {
            if (mayNeedPhoneHotspot && route != null) disconnect()
            prepareInstrument(canReconnect)
        }
        return !waitForInstrument
    }

    private fun waitingForBleInstrument(): Boolean {
        val current = state.value
        return current.model.isEasyConn && current.qrNeedsPeerScan &&
            (current.connecting || current.blePermissionRequestId != 0 ||
                current.awaitingInstrumentChoice ||
                (bleProvisioningQrKey.isNotBlank() && bleProvisioningQrKey == current.qrIdentityKey))
    }

    private fun clearInstrumentChoiceWait() {
        main.removeCallbacks(instrumentChoiceTimeout)
        mutableState.update { it.copy(awaitingInstrumentChoice = false) }
    }

    internal fun beginCarLifeAfterInstrument(): Boolean {
        if (carLifeFallbackStage != CarLifeFallbackStage.WAIT_INSTRUMENT ||
            carLifeRequest == null || waitingForBleInstrument()
        ) return false
        startCarLifeAttempt(CarLifeFallbackStage.WAIT_INITIAL)
        return true
    }

    private fun startCarLifeAttempt(stage: CarLifeFallbackStage) {
        val current = state.value
        val reqW = if (current.model.isEasyConn) current.canvasPreset.width else current.model.requestWidth
        val reqH = if (current.model.isEasyConn) current.canvasPreset.height else current.model.requestHeight
        val session = CarLifeSession(reqW, reqH, current.fps)
        source = session
        session.attach(previewSurface)
        val hostHint = carLifeHostHint()
        mutableState.update {
            it.copy(
                carLifeRunning = true,
                carLifeConnected = false,
                carLifeFallbackStage = stage,
                source = if (hostHint.isBlank()) {
                    "等待小米 CarWith / Car+ 的本机 CarLife 连接"
                } else {
                    "等待 CarLife：$hostHint"
                },
            )
        }
        carLifeFallbackStage = stage
        when (stage) {
            CarLifeFallbackStage.WAIT_INITIAL,
            CarLifeFallbackStage.WAIT_RETRY,
            -> scheduleCarLifeFallback(session, stage)

            else -> Unit
        }
        receiver.execute {
            if (source === session) session.link.connect(60_000) else session.close()
        }
        bindCarLifeToInstrumentOutput(session)
        main.postDelayed({
            if (source === session && !session.hasPicture) {
                receiver.execute { session.link.requestKeyframe() }
            }
        }, 65_000)
        main.postDelayed({
            if (source === session && !session.hasPicture) {
                val hint = carLifeHostHint()
                val message = if (hint.isBlank()) {
                    "等待 CarLife 首帧超时，请检查小米 CarWith 设置里的「连接与提示」是否已打开"
                } else {
                    "等待 CarLife 首帧超时。$hint"
                }
                if (waitingForCarLifeSettings()) {
                    suspendCarLifeAttempt(session, "CarLife 等待超时，设置返回后会重新拨号")
                } else {
                    finishSource(session, message)
                }
            }
        }, 90_000)
    }

    private fun bindCarLifeToInstrumentOutput(session: CarLifeSession) {
        if (state.value.testPattern) return
        if (output != null) {
            session.enableInstrument(true)
        } else if (autoOutput && route != null && routeMatchesCurrentQr()) {
            startOutput(false)
        }
    }

    private fun waitingForCarLifeSettings(): Boolean =
        carLifeFallbackStage == CarLifeFallbackStage.NEED_SETTINGS ||
            carLifeFallbackStage == CarLifeFallbackStage.WAIT_RETURN

    private fun suspendCarLifeAttempt(session: CarLifeSession, message: String) {
        if (source !== session) return
        source = null
        session.close()
        mutableState.update {
            it.copy(
                carLifeConnected = false,
                carLifeRunning = true,
                carLifeFallbackStage = carLifeFallbackStage,
                source = message,
            )
        }
        record(message)
    }

    private fun prepareInstrument(canReconnect: Boolean) {
        val current = state.value
        val model = current.model
        if (route != null) {
            if (routeMatchesCurrentQr()) {
                startOutput(false)
            } else {
                val message = "当前 WLAN 直连组不是本次扫码的仪表，请断开后重新扫描选择"
                mutableState.update { it.copy(output = message) }
                record("CarLife 自动输出 · " + message)
            }
            return
        }
        val key = model.name
        val savedTarget = if (model.isEasyConn) {
            savedEasyConnTarget(current)
        } else {
            val savedName = settings.getString("target_name_" + key, null)
            val savedMac = settings.getString("target_mac_" + key, null)
            if (savedName != null && savedMac != null && model.matches(savedName)) {
                runCatching { Target(savedName, savedMac) }.getOrNull()
            } else null
        }

        if (model.isEasyConn && (current.qrSsid.isNotBlank() || current.qrNeedsPeerScan)) {
            if (current.qrNeedsPeerScan) {
                if (savedTarget != null && canReconnect && !current.connecting) {
                    mutableState.update { it.copy(output = "正在重连上次确认的仪表 " + savedTarget.name()) }
                    record("CarLife 自动输出 · 重连上次确认的仪表 " + savedTarget.name())
                    if (p2p.connect(savedTarget, true, true)) {
                        armBleFallback(current.qrIdentityKey, carLifeRequest)
                        beginConnection(true, "p2p")
                    } else if (current.qrBleAddress.isNotBlank()) {
                        startBleProvisioning(carLifeRequest)
                    }
                    return
                }
                if (current.qrBleAddress.isNotBlank()) {
                    mutableState.update { it.copy(output = "蓝牙配网码：正在通过蓝牙连接仪表") }
                    record("CarLife 自动输出 · 二维码不含 Wi-Fi 名称，通过蓝牙配网")
                    if (!current.connecting) startBleProvisioning(carLifeRequest)
                } else {
                    mutableState.update { it.copy(output = "蓝牙配网码：正在扫描 WLAN 直连，请选择仪表") }
                    record("CarLife 自动输出 · 二维码缺少蓝牙地址，扫描 WLAN 直连设备")
                    if (!current.connecting) p2p.scan()
                }
                return
            }
            if (current.qrLinkMode == EasyConnQrParser.LinkMode.WIFI_AP) {
                if (current.qrSsid.isBlank()) {
                    mutableState.update { it.copy(output = "车机热点缺少 Wi-Fi 名称，请重新扫码或手动填写") }
                    return
                }
                mutableState.update { it.copy(output = "正在连接已扫码的车机热点 " + current.qrSsid) }
                record("CarLife 自动输出 · 连接已扫码车机热点 " + current.qrSsid)
                if (!current.connecting) {
                    beginConnection(true, "ap")
                    wifiAp.connect(current.qrSsid, current.qrPassword, current.qrMac)
                }
                return
            }
            if (canReconnect) {
                val mac = current.qrMac.ifBlank { "02:00:00:00:00:00" }
                val peerName = current.qrPeerName.ifBlank { current.qrSsid }
                val target = runCatching { Target(peerName, mac) }.getOrNull()
                if (target != null && !current.connecting) {
                    mutableState.update { it.copy(output = "正在重连已扫码的仪表 " + peerName) }
                    record("CarLife 自动输出 · 重连已扫码仪表 " + peerName)
                    if (p2p.connect(target, true, true)) beginConnection(true, "p2p")
                    return
                }
            }
        }
        val message = when {
            state.value.connecting -> "等待连接仪表"
            savedTarget == null -> "请在当前输出中选择仪表"
            !canReconnect -> "请在当前输出中授权并连接仪表"
            else -> "正在重连上次的仪表"
        }
        mutableState.update { it.copy(output = message) }
        record("CarLife 自动输出 · " + message)
        if (savedTarget != null && canReconnect && !state.value.connecting) {
            if (p2p.connect(savedTarget, true, model.isEasyConn)) {
                if (model.isEasyConn) armBleFallback(current.qrIdentityKey, carLifeRequest)
                beginConnection(true, "p2p")
            } else if (model.isEasyConn && current.qrNeedsPeerScan && current.qrBleAddress.isNotBlank()) {
                startBleProvisioning(carLifeRequest)
            }
        }
    }

    internal fun stopCarLife() {
        val session = source
        if (session != null) {
            finishSource(session, "CarLife 已停止")
            return
        }
        if (carLifeRequest == null && carLifeFallbackStage == CarLifeFallbackStage.NONE) return
        clearCarLifeOwnedProvisioning(carLifeRequest)
        carLifeRequest = null
        autoOutput = false
        carLifeFallbackToken++
        carLifeFallbackStage = CarLifeFallbackStage.NONE
        if (routeTransport == "hotspot") {
            closePhoneHotspot()
            onRouteChanged(null, "hotspot")
        }
        stopOutput()
        mutableState.update {
            it.copy(
                carLifeRunning = false,
                carLifeConnected = false,
                carLifeFallbackStage = CarLifeFallbackStage.NONE,
                source = "CarLife 已停止",
            )
        }
        record("CarLife 已停止")
        releaseForegroundIfIdle()
    }

    private fun clearCarLifeOwnedProvisioning(request: CarLifeRequest?) {
        clearInstrumentChoiceWait()
        if (request == null) return
        val hadBleFallback = bleFallbackRequest === request
        val hadBleProvisioning = bleProvisioningRequest === request
        if (hadBleFallback) clearBleFallback()
        if (hadBleProvisioning) closeBleProvisioning()
        cancelBlePermissionRequest(request)
        if (hadBleFallback || hadBleProvisioning) {
            clearPendingConnection()
            p2p.disconnect()
        }
    }

    private fun finishSource(session: CarLifeSession, message: String) {
        if (source !== session) return
        val request = carLifeRequest
        clearCarLifeOwnedProvisioning(request)
        source = null
        autoOutput = false
        carLifeRequest = null
        if (!state.value.testPattern) {
            stopOutput()
            mutableState.update { it.copy(output = "投屏已停止") }
        }
        session.close()
        if (routeTransport == "hotspot") {
            closePhoneHotspot()
            onRouteChanged(null, "hotspot")
        }
        carLifeFallbackToken++
        carLifeFallbackStage = CarLifeFallbackStage.NONE
        mutableState.update {
            it.copy(
                carLifeRunning = false,
                carLifeConnected = false,
                carLifeFallbackStage = CarLifeFallbackStage.NONE,
                source = message,
            )
        }
        record(message)
        releaseForegroundIfIdle()
    }

    internal fun startOutput(testPattern: Boolean) {
        val target = route ?: return
        if (!testPattern && !routeMatchesCurrentQr()) {
            val message = "当前连接未与本次扫码绑定，请重新选择仪表后再投送"
            record(message)
            mutableState.update { it.copy(output = message) }
            return
        }
        if ((!testPattern && source == null) || output != null) return
        keepRunning()
        lateinit var session: InstrumentOutput
        val settings = state.value
        val model = settings.model
        val profile = if (model == InstrumentModel.NINEBOT_FIVE) {
            StreamProfile(model.profile.width(), model.profile.height(), settings.fps,
                model.profile.bitrate(), 0, StreamProfile.Scale.FIT)
        } else model.profile
        var failed: String? = null
        session = InstrumentOutput(
            this, target, profile, if (testPattern) null else preview,
            onStatus = { status ->
                main.post {
                    if (output === session) mutableState.update { it.copy(output = status) }
                }
            },
            onLog = { message ->
                main.post {
                    if (output === session) {
                        if (message.contains("失败")) failed = message
                        record(message)
                    }
                }
            },
            onFinished = {
                main.post {
                    if (output === session) stopOutput(failed ?: "仪表投屏会话已结束")
                }
            },
        )
        output = session
        if (!testPattern) source?.enableInstrument(true)
        mutableState.update { it.copy(
            outputRunning = true,
            testPattern = testPattern,
            output = if (testPattern) "正在发送动态测试图" else "等待 CarLife 画面",
        ) }
        sender.execute { session.run() }
    }

    internal fun pauseOutput() {
        autoOutput = false
        stopOutput()
    }

    private fun stopOutput(message: String = "投屏已停止") {
        val session = output ?: return
        output = null
        session.stop()
        source?.enableInstrument(false)
        mutableState.update { it.copy(outputRunning = false, testPattern = false, output = message) }
        releaseForegroundIfIdle()
    }

    internal fun attachPreview(surface: Surface) {
        previewSurface = surface
        source?.let { session ->
            session.attach(surface)
            receiver.execute { session.requestFrame() }
        }
    }

    internal fun detachPreview(surface: Surface) {
        if (previewSurface !== surface) return
        previewSurface = null
        source?.attach(null)
    }

    internal fun touch(action: Int, x: Float, y: Float): Boolean {
        val session = source ?: return false
        val width = session.link.canvasWidth
        val height = session.link.canvasHeight
        if (!session.hasPicture || width <= 0 || height <= 0) return false
        return session.link.touch(action, (x * width).toInt(), (y * height).toInt())
    }

    internal fun record(message: String) {
        if (message.isBlank()) return
        android.util.Log.i("CarWithin", message)
        mutableState.update { it.copy(logs = (listOf(message) + it.logs).take(150)) }
    }

    private fun keepRunning() {
        if (foreground) return
        startService(Intent(this, ProjectionService::class.java))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 0, Intent(this, ProjectionService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_slideshow)
            .setContentTitle("CarWithin")
            .setContentText("车联会话运行中")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "停止", stop).build())
            .build()
        startForeground(1, notification)
        foreground = true
    }

    private fun releaseForegroundIfIdle() {
        if (source == null && output == null && carLifeRequest == null && foreground) {
            foreground = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        output?.stop()
        output = null
        val session = source
        source = null
        session?.close()
        closeBleProvisioning()
        clearBleFallback()
        cancelBlePermissionRequest()
        p2p.close()
        wifiAp.close()
        receiver.shutdownNow()
        sender.shutdown()
        probeExecutor.shutdownNow()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private inner class CarLifeSession(reqW: Int, reqH: Int, fps: Int) : CarLifeLink.Callback, H264Decoder.Listener {
        val link = CarLifeLink(this, reqW, reqH, fps)
        private val surfaceDecoder = SurfaceAvcDecoder(main)
        private val audioPlayer = CarLifeAudioPlayer(this@ProjectionService) { record(it) }
        private var instrumentDecoder: H264Decoder? = null
        private var instrumentWaitingForKey = false
        private var sps: ByteArray? = null
        private var pps: ByteArray? = null
        private var received = 0L
        private var lastReceived = 0L
        private var lastRendered = 0L
        private var lastRequested = 0L
        private var width = reqW
        private var height = reqH
        private var lastPts = 0L
        private var lastReport = 0L
        private var closed = false
        @Volatile var hasPicture = false
            private set

        override fun onState(message: String) = dispatch {
            mutableState.update { it.copy(source = message) }
            record(message)
        }

        override fun onConnected() = dispatch {
            carLifeFallbackToken++
            carLifeFallbackStage = CarLifeFallbackStage.NONE
            mutableState.update {
                it.copy(carLifeConnected = true, carLifeFallbackStage = CarLifeFallbackStage.NONE)
            }
            record("CarLife 手机端七个通道已连通")
        }

        @Synchronized
        override fun onVideoInit(width: Int, height: Int, fps: Int) {
            if (width !in 16..3840 || height !in 16..2160) {
                dispatch { finishSource(this, "收到不支持的 CarLife 画布 " + width + "×" + height) }
                return
            }
            this.width = width
            this.height = height
            dispatch { mutableState.update { it.copy(width = width, height = height) } }
            onState("CarLife 已协商 " + width + "×" + height + " · " + fps + " FPS，等待画面")
        }

        @Synchronized
        override fun onVideoFrame(data: ByteArray, timestampSec: Long) {
            if (closed) return
            try {
                val bytes = Avc.annexB(data)
                lastPts = maxOf(lastPts + 1, SystemClock.elapsedRealtimeNanos() / 1000)
                received++
                val key = Avc.hasNal(bytes, 5)
                sps = Avc.parameterSet(bytes, 7) ?: sps
                pps = Avc.parameterSet(bytes, 8) ?: pps
                if (key && sps != null && pps != null && !hasPicture) {
                    hasPicture = true
                    dispatch { record("CarLife 已接收首个完整关键帧") }
                }
                surfaceDecoder.feed(bytes, key, sps, pps, lastPts, width, height)
                feedInstrument(bytes, key)
                report()
            } catch (error: Exception) {
                dispatch { finishSource(this, "CarLife 视频格式异常 · " + error.message) }
            }
        }

        override fun onClosed(reason: String) = dispatch {
            if (reason == "等待手机端监听超时" && waitingForCarLifeSettings()) {
                suspendCarLifeAttempt(this, "CarLife 本次拨号超时，设置返回后会重新拨号")
            } else {
                finishSource(this, reason)
            }
        }

        override fun onAudioInit(tts: Boolean, sampleRate: Int, channelConfig: Int, sampleFormat: Int) {
            if (!closed) audioPlayer.init(tts, sampleRate, channelConfig, sampleFormat)
        }

        override fun onAudioData(tts: Boolean, pcm: ByteArray) {
            if (!closed) audioPlayer.write(tts, pcm)
        }

        override fun onAudioControl(tts: Boolean, messageId: Int) {
            if (!closed) audioPlayer.control(tts, messageId)
        }

        override fun onDecoderReady(width: Int, height: Int) = Unit
        override fun onDecoderError(message: String) = dispatch {
            stopOutput("仪表转码失败 · " + message)
            record(message)
        }

        override fun onBitmap(bitmap: Bitmap) = preview.update(bitmap)
        override fun onFrameRendered(totalFrames: Long, luminance: Int) = Unit

        @Synchronized
        fun attach(surface: Surface?) {
            if (!closed) surfaceDecoder.attach(surface)
        }

        fun requestFrame() {
            if (!link.isClosed) link.requestKeyframe()
        }

        @Synchronized
        fun enableInstrument(enabled: Boolean) {
            instrumentDecoder?.release()
            instrumentDecoder = if (enabled) H264Decoder(this) else null
            instrumentWaitingForKey = enabled
            preview.clear()
            if (enabled) receiver.execute { requestFrame() }
        }

        private fun feedInstrument(bytes: ByteArray, key: Boolean) {
            val decoder = instrumentDecoder ?: return
            var frame = bytes
            if (instrumentWaitingForKey) {
                if (!key) return
                val serial = sps ?: return
                val picture = pps ?: return
                frame = Avc.join(Avc.join(serial, picture), bytes)
                instrumentWaitingForKey = false
            }
            decoder.feed(frame, 0, frame.size, lastPts, width, height)
        }

        private fun report() {
            val now = SystemClock.elapsedRealtime()
            if (lastReport == 0L) {
                lastReport = now
                return
            }
            val duration = now - lastReport
            if (duration < 1000) return
            val rendered = surfaceDecoder.framesRendered
            val actualWidth = surfaceDecoder.width.takeIf { it > 0 } ?: width
            val actualHeight = surfaceDecoder.height.takeIf { it > 0 } ?: height
            val description = String.format(
                java.util.Locale.ROOT,
                "CarLife %d×%d · 接收 %.1f / 预览 %.1f FPS",
                actualWidth, actualHeight,
                (received - lastReceived) * 1000.0 / duration,
                (rendered - lastRendered) * 1000.0 / duration,
            )
            lastReport = now
            lastReceived = received
            lastRendered = rendered
            android.util.Log.i("CarWithinPreview", description + " · 解码输入丢帧 " + surfaceDecoder.dropped)
            dispatch { mutableState.update { it.copy(source = description, width = actualWidth, height = actualHeight) } }
            if (surfaceDecoder.needsKeyFrame && now - lastRequested >= 3000) {
                lastRequested = now
                receiver.execute { requestFrame() }
            }
        }

        private fun dispatch(block: () -> Unit) {
            main.post { if (source === this) block() }
        }

        @Synchronized
        fun close() {
            closed = true
            link.stop()
            audioPlayer.release()
            surfaceDecoder.closeCodec()
            instrumentDecoder?.release()
            instrumentDecoder = null
            preview.clear()
        }
    }

    companion object {
        private const val CHANNEL = "projection"
        private const val STOP = "com.example.carwithin.STOP_PROJECTION"
        private const val CAR_LIFE_CONNECT_WAIT_MS = 8_000L
        private const val INSTRUMENT_CHOICE_WAIT_MS = 30_000L

        internal fun scaleTitle(scale: StreamProfile.Scale) = when (scale) {
            StreamProfile.Scale.STRETCH -> "拉伸铺满（无黑边）"
            StreamProfile.Scale.CROP -> "裁切铺满（不变形）"
            StreamProfile.Scale.FIT -> "完整显示（留黑边）"
        }
    }
}
