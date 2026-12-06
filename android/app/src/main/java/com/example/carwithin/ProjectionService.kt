package com.example.carwithin

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.net.wifi.p2p.WifiP2pDevice
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.core.content.edit
import com.example.carwithin.vendor.carlife.CarLifeLink
import com.example.carwithin.vendor.media.H264Decoder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors

private val diagnosticTimeFormat = DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.ROOT)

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
    val qr: QrConfig = QrConfig(),
    val blePermissionRequestId: Int = 0,
    val phoneHotspotStartRequestId: Int = 0,
    val awaitingInstrumentChoice: Boolean = false,
    val logs: List<String> = emptyList(),
    val performanceLogs: List<String> = emptyList(),
)

class ProjectionService : Service() {
    private data class BlePermissionRequest(
        val id: Int,
        val qrKey: String,
        val owner: CarLifeRequest?,
    )

    private enum class RouteTransport(val key: String) {
        NONE(""),
        P2P("p2p"),
        AP("ap"),
        HOTSPOT("hotspot"),
    }

    private class CarLifeRequest

    internal inner class LocalBinder : Binder() {
        val service get() = this@ProjectionService
    }

    private val main = Handler(Looper.getMainLooper())
    private val receiver = Executors.newSingleThreadExecutor()
    private val sender = Executors.newSingleThreadExecutor()
    private val hotspotProber = HotspotPxcProber(main)
    private val mutableState = MutableStateFlow(ProjectionState())
    internal val state = mutableState.asStateFlow()
    private val preview = VideoPreview()
    private var previewSurface: Surface? = null
    private lateinit var p2p: P2pController
    private lateinit var wifiAp: WifiApConnector
    private var bleProvisioner: BleNetProvisioner? = null
    private var instrumentClock: BleNetProvisioner? = null
    private var clockAfterExit: BleNetProvisioner? = null
    private var awaitingInstrumentClockExitEpoch: Long? = null
    private val expireInstrumentClockExit = Runnable {
        awaitingInstrumentClockExitEpoch = null
        releaseForegroundIfIdle()
    }
    private var phoneHotspot: PhoneHotspotController? = null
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
    private var instrumentConnectionEpoch = 0L
    private var routeQrKey: String = ""
    private var routeTransport = RouteTransport.NONE
    private var pendingQrKey: String = ""
    private var pendingBindConfirmed: Boolean = false
    private var pendingTransport = RouteTransport.NONE
    private var source: CarLifeSession? = null
    private var output: InstrumentOutput? = null
    private var finishingOutput: InstrumentOutput? = null
    private var finishingOutputEpoch = -1L
    private var finishOutputAction: (() -> Unit)? = null
    private var foreground = false
    private var autoOutput = false
    private val settings by lazy { getSharedPreferences("projection", MODE_PRIVATE) }

    override fun onCreate() {
        super.onCreate()

        val savedModel = InstrumentModel.entries.find { it.name == settings.getString("model", null) }
        val savedScale = loadScale(savedModel)
        val defaultCanvas = if (savedModel == InstrumentModel.DAYANG_VRX150) CarLifeCanvasPreset.COMPAT_800
        else CarLifeCanvasPreset.ULTRAWIDE_1200
        val savedCanvas = CarLifeCanvasPreset.entries.find { it.name == settings.getString("canvas_preset", null) } ?: defaultCanvas
        val savedQr = QrConfigStore.load(settings)
        preview.scaleMode = savedScale
        mutableState.update {
            val activeModel = savedModel ?: it.model
            it.copy(
                fps = settings.getInt("fps", 20).takeIf { fps -> fps in VALID_FPS } ?: 20,
                model = activeModel,
                scale = savedScale,
                canvasPreset = savedCanvas,
                width = activeModel.requestWidth(savedCanvas),
                height = activeModel.requestHeight(savedCanvas),
                qr = savedQr,
            )
        }
        p2p = P2pController(this, object : P2pController.Listener {
            override fun log(message: String) = record(message)
            override fun peers(peers: List<WifiP2pDevice>) = mutableState.update { it.copy(peers = peers) }
            override fun route(next: P2pController.Route?) = onRouteChanged(next, RouteTransport.P2P)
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
            override fun route(next: P2pController.Route?) = onRouteChanged(next, RouteTransport.AP)
            override fun status(message: String, connecting: Boolean) {
                if (bleOrHotspotActive()) return
                mutableState.update { it.copy(connection = message, connecting = connecting) }
            }
        })
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "投屏会话", NotificationManager.IMPORTANCE_LOW))
    }

    private fun beginConnection(confirmed: Boolean, transport: RouteTransport) {
        clearInstrumentClockExitWait()
        if (clockAfterExit != null) cancelExitClock()
        instrumentConnectionEpoch++
        pendingQrKey = state.value.qr.identityKey
        pendingBindConfirmed = confirmed
        pendingTransport = transport
    }

    private fun clearPendingConnection() {
        pendingQrKey = ""
        pendingBindConfirmed = false
        pendingTransport = RouteTransport.NONE
    }

    private fun armBleFallback(qrKey: String, owner: CarLifeRequest? = null) {
        val qr = state.value.qr
        if (qrKey.isBlank() || !qr.needsPeerScan || qr.bleAddress.isBlank()) {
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
        val qr = state.value.qr
        if (!bleFallbackArmed || bleFallbackQrKey != qr.identityKey) return
        val owner = bleFallbackRequest
        clearBleFallback()
        if (!qr.needsPeerScan || qr.bleAddress.isBlank()) return
        if (owner != null && carLifeRequest !== owner) {
            record("CarLife 已停止，已取消蓝牙配网回退")
            return
        }
        if (!AppPermissions.hasBle(this)) {
            requestBlePermissionForProvisioning(owner)
            return
        }
        record("上次保存的 WLAN 直连不可用，改用蓝牙配网：$message")
        startBleProvisioning(owner)
    }

    private fun closeBleProvisioning(preserveExitClock: Boolean = false) {
        clearInstrumentClockExitWait()
        instrumentClock?.close()
        instrumentClock = null
        if (!preserveExitClock) cancelExitClock()
        bleProvisioningGeneration++
        bleProvisioner?.close()
        closePhoneHotspot()
        bleHandedOffToP2p = false
        clearBleSessionState()
    }

    private fun closeInstrumentClock() {
        clearInstrumentClockExitWait()
        instrumentClock?.close()
        instrumentClock = null
        cancelExitClock()
    }

    private fun cancelExitClock() {
        val clock = clockAfterExit ?: return
        clockAfterExit = null
        clock.close()
        main.post { releaseForegroundIfIdle() }
    }

    private fun retainInstrumentClock(provisioner: BleNetProvisioner) {
        if (provisioner.hasClockLink()) instrumentClock = provisioner
    }

    private fun takeClockForExit(): BleNetProvisioner? {
        val clock = instrumentClock?.takeIf { it.hasClockLink() } ?: return null
        instrumentClock = null
        cancelExitClock()
        clockAfterExit = clock
        keepRunning()
        return clock
    }

    private fun refreshClockAfterExit(clock: BleNetProvisioner) {
        if (clockAfterExit !== clock) return
        clock.finishClockAfterDisconnect {
            if (clockAfterExit === clock) {
                clockAfterExit = null
                releaseForegroundIfIdle()
            }
        }
    }

    private fun expectInstrumentClockExit() {
        if (instrumentClock?.hasClockLink() != true) return
        awaitingInstrumentClockExitEpoch = instrumentConnectionEpoch
        main.removeCallbacks(expireInstrumentClockExit)
        main.postDelayed(expireInstrumentClockExit, 5_000L)
    }

    private fun clearInstrumentClockExitWait() {
        if (awaitingInstrumentClockExitEpoch == null) return
        awaitingInstrumentClockExitEpoch = null
        main.removeCallbacks(expireInstrumentClockExit)
        main.post { releaseForegroundIfIdle() }
    }

    private fun clearBleSessionState() {
        bleProvisioner = null
        bleProvisioningQrKey = ""
        bleProvisioningRequest = null
    }

    private fun closePhoneHotspot() {
        hotspotProber.cancel()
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

    private fun isBleSessionCurrent(
        generation: Int,
        qrKey: String,
        provisioner: BleNetProvisioner,
    ): Boolean =
        generation == bleProvisioningGeneration &&
            state.value.qr.identityKey == qrKey &&
            bleProvisioner === provisioner

    private fun isHotspotCurrent(
        generation: Int,
        qrKey: String,
        controller: PhoneHotspotController,
    ): Boolean =
        generation == bleProvisioningGeneration &&
            state.value.qr.identityKey == qrKey &&
            phoneHotspot === controller

    private fun isHotspotProvisioningCurrent(
        generation: Int,
        qrKey: String,
        provisioner: BleNetProvisioner,
        controller: PhoneHotspotController,
    ): Boolean =
        isBleSessionCurrent(generation, qrKey, provisioner) &&
            phoneHotspot === controller

    private fun failConnectionState(message: String) {
        mutableState.update { it.copy(connecting = false, connection = message, output = message) }
    }

    private fun bleOrHotspotActive(): Boolean =
        bleProvisioner != null ||
                (bleProvisioningQrKey.isNotBlank() && !bleHandedOffToP2p) ||
                phoneHotspot != null

    private fun requestBlePermissionForProvisioning(owner: CarLifeRequest? = null) {
        if (AppPermissions.hasBle(this)) return
        val qrKey = state.value.qr.identityKey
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
        val qr = state.value.qr
        if (request.qrKey != qr.identityKey || !qr.needsPeerScan || qr.bleAddress.isBlank()) {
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
        closeInstrumentClock()
        val hotspotRoute = routeTransport == RouteTransport.HOTSPOT
        val bleActive = bleProvisioner != null || bleProvisioningQrKey.isNotBlank() ||
                phoneHotspot != null || hotspotRoute
        val oldPendingTransport = pendingTransport
        clearInstrumentChoiceWait()
        clearBleFallback()
        cancelBlePermissionRequest()
        if (!bleActive && oldPendingTransport == RouteTransport.NONE) return
        if (bleActive) closeBleProvisioning()
        clearPendingConnection()
        if (hotspotRoute) onRouteChanged(null, RouteTransport.HOTSPOT)
        if (oldPendingTransport == RouteTransport.P2P || (bleActive && !hotspotRoute)) p2p.disconnect()
        if (oldPendingTransport == RouteTransport.AP) wifiAp.disconnect()
        val message = "二维码已更换，已取消旧仪表的连接操作"
        record(message)
        failConnectionState(message)
    }

    private fun onRouteChanged(next: P2pController.Route?, sourceTransport: RouteTransport = RouteTransport.NONE) {
        val current = state.value
        if (next == null && sourceTransport != RouteTransport.NONE) {
            val provisioning = bleOrHotspotActive()
            val activeHotspotRoute = route != null && routeTransport == RouteTransport.HOTSPOT
            val otherActiveRoute = route != null && routeTransport != RouteTransport.NONE &&
                    sourceTransport != routeTransport
            if (sourceTransport != RouteTransport.HOTSPOT && (provisioning || activeHotspotRoute)) {
                record("忽略 ${sourceTransport.key} 的旧链路断开，手机热点仍在准备或使用中")
                return
            }
            if (otherActiveRoute) {
                record("忽略 ${sourceTransport.key} 的旧链路断开，当前仍是 ${routeTransport.key}")
                return
            }
        }
        if (next == null) {
            if (route != null) stopOutput()
            val exitClock = if (awaitingInstrumentClockExitEpoch == instrumentConnectionEpoch) {
                clearInstrumentClockExitWait()
                takeClockForExit()
            } else {
                instrumentClock?.close()
                instrumentClock = null
                null
            }
            instrumentConnectionEpoch++
            closePhoneHotspot()
            route = null
            routeQrKey = ""
            routeTransport = RouteTransport.NONE
            clearPendingConnection()
            mutableState.update { it.copy(
                connected = false,
                connecting = false,
                output = if (autoOutput) "等待连接仪表" else it.output,
            ) }
            if (exitClock != null) refreshClockAfterExit(exitClock)
            return
        }

        val stale = RouteBindingPolicy.staleRoute(
            current.model.isEasyConn,
            pendingTransport != RouteTransport.NONE,
            pendingQrKey,
            current.qr.identityKey,
        )
        if (stale) {
            stopOutput()
            instrumentConnectionEpoch++
            record("连接返回时二维码已更换，忽略旧仪表 " + next.target().name())
            mutableState.update { it.copy(connecting = false, connection = "二维码已更换，已忽略旧仪表连接") }
            route = null
            routeQrKey = ""
            routeTransport = RouteTransport.NONE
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
                    RouteTransport.AP -> wifiAp.disconnect()
                    RouteTransport.HOTSPOT -> closePhoneHotspot()
                    else -> p2p.disconnect()
                }
            }
            return
        }

        val previousRoute = route
        val previousSessionKey = routeQrKey
        val wasOutputting = output != null
        val isNewRequest = pendingTransport != RouteTransport.NONE
        val sameSession = !isNewRequest && previousSessionKey.isNotBlank() &&
                previousSessionKey == current.qr.identityKey
        if (next != previousRoute && (!sameSession || wasOutputting)) stopOutput()
        val transport = when {
            pendingTransport != RouteTransport.NONE -> pendingTransport
            routeTransport != RouteTransport.NONE -> routeTransport
            current.qr.linkMode == EasyConnQrParser.LinkMode.WIFI_AP -> RouteTransport.AP
            else -> RouteTransport.P2P
        }
        if (previousRoute?.target() != next.target() || routeTransport != transport) {
            clearInstrumentClockExitWait()
            instrumentConnectionEpoch++
        }
        route = next
        val sessionKey = RouteBindingPolicy.sessionKey(
            current.model.isEasyConn,
            isNewRequest,
            pendingBindConfirmed,
            current.qr.matchesTarget(next.target()),
            current.qr.identityKey,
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
        if (transport != RouteTransport.HOTSPOT && current.model.isEasyConn && RouteBindingPolicy.shouldSaveBinding(
                true, isNewRequest, current.qr.identityKey, sessionKey,
            )) {
            settings.edit {
                putString("target_${transport.key}_name_$key", next.target().name())
                putString("target_${transport.key}_mac_$key", next.target().mac())
                putString("target_${transport.key}_qr_$key", sessionKey)
            }
        } else if (!current.model.isEasyConn) {
            settings.edit {
                putString("target_name_$key", next.target().name())
                putString("target_mac_$key", next.target().mac())
            }
        }
        clearPendingConnection()
        mutableState.update { it.copy(
            connected = true,
            connecting = false,
            connection = "已连接 " + next.target().name(),
        ) }
        val canAutoOutput = RouteBindingPolicy.canAutoOutput(
            current.model.isEasyConn,
            current.qr.identityKey,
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

    private fun routeMatchesCurrentQr(): Boolean {
        val current = state.value
        return route != null && RouteBindingPolicy.canAutoOutput(
            current.model.isEasyConn,
            current.qr.identityKey,
            routeQrKey,
        )
    }

    override fun onBind(intent: Intent): IBinder = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            if (state.value.testPattern) pauseOutput()
            stopCarLife()
            if (output != null) pauseOutput()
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
        val scale = loadScale(model)
        preview.scaleMode = scale
        mutableState.update {
            it.copy(
                model = model,
                width = model.requestWidth(preset),
                height = model.requestHeight(preset),
                fps = nextFps,
                scale = scale,
            )
        }
        settings.edit {
            putString("model", model.name)
            putString("canvas_preset", preset.name)
            putInt("fps", nextFps)
        }
    }

    internal fun selectScale(scale: StreamProfile.Scale) {
        preview.scaleMode = scale
        mutableState.update { it.copy(scale = scale) }
        settings.edit { putString(scalePreference(state.value.model), scale.name) }
        record("画面填充模式已切换为：" + scaleTitle(scale))
    }

    private fun scalePreference(model: InstrumentModel?) =
        if (model == InstrumentModel.DAYANG_VRX150) "scale_vrx150" else "scale"

    private fun loadScale(model: InstrumentModel?): StreamProfile.Scale {
        val name = settings.getString(scalePreference(model), null)
        return StreamProfile.Scale.entries.find { it.name == name } ?: StreamProfile.Scale.FIT
    }

    internal fun selectCanvasPreset(preset: CarLifeCanvasPreset) {
        if (source != null) return
        val model = state.value.model
        mutableState.update {
            it.copy(
                canvasPreset = preset,
                width = model.requestWidth(preset),
                height = model.requestHeight(preset),
            )
        }
        settings.edit { putString("canvas_preset", preset.name) }
    }

    private fun ensureWifiDirectMode() {
        if (state.value.qr.linkMode == EasyConnQrParser.LinkMode.WIFI_DIRECT) return
        mutableState.update { it.copy(qr = it.qr.copy(linkMode = EasyConnQrParser.LinkMode.WIFI_DIRECT)) }
        settings.edit { putString("qr_link_mode", EasyConnQrParser.LinkMode.WIFI_DIRECT.name) }
    }

    internal fun connect(device: WifiP2pDevice) {
        if (!state.value.model.matches(device.deviceName)) return
        ensureWifiDirectMode()
        wifiAp.disconnect()
        runCatching { Target(device.deviceName.orEmpty(), device.deviceAddress.orEmpty()) }
            .onSuccess {
                if (p2p.connect(it, false, state.value.model.isEasyConn)) {
                    beginConnection(true, RouteTransport.P2P)
                }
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
        applyQrConfig(QrConfigStore.fromParsed(parsed))
    }

    internal fun saveQrConfig(
        ssid: String,
        password: String,
        mac: String,
        modelId: String,
        mode: EasyConnQrParser.LinkMode,
    ) {
        applyQrConfig(QrConfigStore.fromManualEdit(state.value.qr, ssid, password, mac, modelId, mode))
    }

    private fun applyQrConfig(config: QrConfig) {
        if (state.value.qr.identityKey != config.identityKey) {
            cancelInstrumentConnectionForQrChange()
        }
        mutableState.update { it.copy(qr = config) }
        QrConfigStore.save(settings, config)
        pauseOutputForQrChange()
    }

    private fun pauseOutputForQrChange() {
        if (route == null || routeMatchesCurrentQr()) return
        stopOutput()
        val message = "二维码已更换，当前连接已暂停出画，请重新确认仪表"
        record(message)
        mutableState.update { it.copy(output = message) }
    }

    internal fun connectSavedEasyConn() {
        val current = state.value
        val qr = current.qr
        val ssid = qr.ssid.trim()
        if (qr.needsPeerScan) {
            val saved = savedEasyConnTarget(current)
            if (saved != null) {
                wifiAp.disconnect()
                if (p2p.connect(saved, true, true)) {
                    armBleFallback(qr.identityKey)
                    beginConnection(true, RouteTransport.P2P)
                    return
                }
            }
            if (qr.bleAddress.isNotBlank()) {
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
        if (qr.linkMode == EasyConnQrParser.LinkMode.WIFI_AP) {
            p2p.disconnect()
            beginConnection(true, RouteTransport.AP)
            wifiAp.connect(ssid, qr.password, qr.mac)
        } else {
            wifiAp.disconnect()
            val mac = qr.mac.ifBlank { "02:00:00:00:00:00" }
            val peerName = qr.peerName.ifBlank { ssid }
            runCatching { Target(peerName, mac) }
                .onSuccess {
                    if (p2p.connect(it, false, true)) beginConnection(true, RouteTransport.P2P)
                }
                .onFailure { record("二维码中的名称或 MAC 格式无效：" + it.message) }
        }
    }

    internal fun adoptActiveP2p(expected: P2pController.GroupInfo?) {
        if (expected == null) {
            record("请先确认当前 WLAN 直连组主")
            return
        }
        ensureWifiDirectMode()
        wifiAp.disconnect()
        if (p2p.adoptActiveGroup(
                state.value.qr.resolvedPeerName.ifBlank { "EasyConn" },
                expected.address(),
            )) {
            beginConnection(true, RouteTransport.P2P)
        }
    }

    internal fun inspectActiveP2p(callback: (P2pController.GroupInfo?) -> Unit) {
        p2p.describeActiveGroup(P2pController.GroupDescriptionListener { callback(it) })
    }

    internal fun requiresBleProvisioning(): Boolean {
        val current = state.value
        if (!current.qr.needsPeerScan || current.qr.bleAddress.isBlank()) return false
        if (current.connected && routeMatchesCurrentQr()) return false
        return savedEasyConnTarget(current) == null
    }

    private fun savedEasyConnTarget(current: ProjectionState): Target? {
        val key = current.model.name
        val savedName = settings.getString("target_p2p_name_" + key, null) ?: return null
        val savedMac = settings.getString("target_p2p_mac_" + key, null) ?: return null
        val savedQrKey = settings.getString("target_p2p_qr_" + key, "").orEmpty()
        if (savedQrKey.isBlank() || savedQrKey != current.qr.identityKey) return null
        if (!current.model.matches(savedName)) return null
        return runCatching { Target(savedName, savedMac) }.getOrNull()
    }

    private fun startBleProvisioning(owner: CarLifeRequest? = null) {
        val current = state.value
        if (current.connecting) return
        if (!AppPermissions.hasBle(this)) {
            requestBlePermissionForProvisioning(owner)
            return
        }
        cancelBlePermissionRequest()
        val address = current.qr.bleAddress.trim()
        if (address.isBlank()) {
            record("二维码缺少蓝牙配网地址，请重新扫码")
            mutableState.update { it.copy(connection = "二维码缺少蓝牙配网地址") }
            return
        }

        closeBleProvisioning()
        clearBleFallback()
        if (route != null) onRouteChanged(null)
        val qrKey = current.qr.identityKey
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

        lateinit var provisioner: BleNetProvisioner
        val provisionerListener = object : BleNetProvisioner.Listener {
            override fun onLog(message: String) {
                if (generation == bleProvisioningGeneration) record(message)
            }

            override fun onReady(device: BleProtocolCodec.CarNetDevice) =
                handleBleDeviceReady(generation, qrKey, provisioner, device)

            override fun onPhoneHotspotRequired() =
                handlePhoneHotspotRequired(generation, qrKey, provisioner)

            override fun onCarNetInfo(info: BleProtocolCodec.CarNetInfo) =
                handleCarNetInfo(generation, qrKey, provisioner, info)

            override fun onError(message: String) =
                handleBleError(generation, qrKey, provisioner, message)
        }
        val created = BleNetProvisioner(
            this, address, provisionerListener, current.model == InstrumentModel.DAYANG_VRX150,
        )
        provisioner = created
        bleProvisioner = created
        p2p.afterClientGroupRemoval { cleared ->
            if (!isBleSessionCurrent(generation, qrKey, created)) return@afterClientGroupRemoval
            if (cleared) {
                created.start()
            } else {
                closeBleProvisioning()
                val message = "未能确认旧 WLAN 直连组已断开，请在系统设置检查后重试"
                record(message)
                failConnectionState(message)
            }
        }
    }

    private fun handleBleDeviceReady(
        generation: Int,
        qrKey: String,
        provisioner: BleNetProvisioner,
        device: BleProtocolCodec.CarNetDevice,
    ) {
        if (!isBleSessionCurrent(generation, qrKey, provisioner)) {
            provisioner.close()
            return
        }
        closePhoneHotspot()
        val name = device.name().trim()
            .ifBlank { device.ssid().trim() }
            .ifBlank { state.value.qr.peerName.trim() }
            .ifBlank { "EasyConn" }
        val target = runCatching { Target(name, device.mac()) }.getOrNull()
        if (target == null) {
            provisioner.close()
            clearBleSessionState()
            record("蓝牙配网成功，但仪表返回的 WLAN 直连信息无效")
            failConnectionState("仪表返回的 WLAN 直连信息无效")
            return
        }
        record("蓝牙配网成功：${target.name()} ${target.mac()}，正在建立 WLAN 直连")
        mutableState.update { it.copy(connection = "正在连接 ${target.name()}…", connecting = true) }
        if (!p2p.connect(target, false, true)) {
            provisioner.close()
            clearBleSessionState()
            clearBleFallback()
            record("蓝牙配网成功，但 P2P 连接未能启动，请检查 Wi-Fi 与定位权限")
            failConnectionState("P2P 连接未能启动，请检查 Wi-Fi 与定位权限")
            return
        }
        beginConnection(true, RouteTransport.P2P)
        bleHandedOffToP2p = true
        retainInstrumentClock(provisioner)
        bleProvisioner = null
    }

    private fun handlePhoneHotspotRequired(
        generation: Int,
        qrKey: String,
        provisioner: BleNetProvisioner,
    ) {
        if (!isBleSessionCurrent(generation, qrKey, provisioner)) return
        closePhoneHotspot()
        lateinit var controller: PhoneHotspotController
        controller = PhoneHotspotController(
            this,
            object : PhoneHotspotController.Listener {
                override fun log(message: String) {
                    if (isHotspotCurrent(generation, qrKey, controller)) record(message)
                }

                override fun ready(credentials: PhoneHotspotController.Credentials) {
                    if (!isHotspotProvisioningCurrent(generation, qrKey, provisioner, controller)) {
                        controller.close()
                        return
                    }
                    provisioner.providePhoneHotspot(
                        credentials.ssid(),
                        credentials.password(),
                        credentials.auth(),
                        credentials.bleIp(),
                    )
                    mutableState.update {
                        it.copy(connection = "手机热点已开启，等待仪表加入…", connecting = true)
                    }
                }

                override fun failed(message: String) {
                    if (!isHotspotCurrent(generation, qrKey, controller)) {
                        controller.close()
                        return
                    }
                    if (route != null && routeTransport == RouteTransport.HOTSPOT) {
                        record("手机热点已断开：$message")
                        onRouteChanged(null, RouteTransport.HOTSPOT)
                    } else {
                        closeBleProvisioning()
                        record("手机热点配网失败：$message")
                    }
                    failConnectionState(message)
                }

                override fun onLocalHotspotRequiresForeground() {
                    if (!isHotspotProvisioningCurrent(generation, qrKey, provisioner, controller)) {
                        controller.close()
                        return
                    }
                    requestPhoneHotspotFromForeground("请留在 CarWithin，正在改用系统本地热点…")
                }
            },
            true,
        )
        phoneHotspot = controller
        requestPhoneHotspotFromForeground("请留在 CarWithin，正在准备创建手机热点…")
    }

    private fun requestPhoneHotspotFromForeground(message: String) {
        val nextId = ++phoneHotspotStartSeq
        mutableState.update {
            it.copy(connection = message, connecting = true, phoneHotspotStartRequestId = nextId)
        }
    }

    private fun handleCarNetInfo(
        generation: Int,
        qrKey: String,
        provisioner: BleNetProvisioner,
        info: BleProtocolCodec.CarNetInfo,
    ) {
        val hotspot = phoneHotspot
        if (!isBleSessionCurrent(generation, qrKey, provisioner) || hotspot == null) {
            provisioner.close()
            return
        }
        val name = state.value.qr.sn.trim()
            .ifBlank { state.value.qr.peerName.trim() }
            .ifBlank { "EasyConn" }
        val candidates = info.endpoints()
            .filter { BleProtocolCodec.isIpv4(it.ip()) }
            .mapNotNull { endpoint ->
                if (!hotspot.canRouteCandidate(endpoint.ip(), endpoint.mask())) {
                    record("忽略仪表热点地址 ${endpoint.ip()}/${endpoint.mask()}：不在已确认热点子网")
                    return@mapNotNull null
                }
                runCatching {
                    HotspotCandidate(
                        hotspot.probeRoute(endpoint.ip(), name),
                        endpoint.ip(),
                        endpoint.mask(),
                    )
                }
                    .onFailure { record("忽略仪表热点地址 ${endpoint.ip()}：${it.message}") }
                    .getOrNull()
            }
        if (candidates.isEmpty()) {
            record("仪表已加入手机热点，但 0x53 地址均不在已确认热点子网")
            return
        }
        record("收到 0x53 仪表地址：" + candidates.joinToString { "${it.carIp}/${it.mask}" })
        mutableState.update { it.copy(connection = "正在确认仪表热点地址…", connecting = true) }
        hotspotProber.submit(
            incoming = candidates,
            hotspot = hotspot,
            isSessionCurrent = { isHotspotProvisioningCurrent(generation, qrKey, provisioner, hotspot) },
            onSuccess = { selected, selectedLocal ->
                val confirmed = runCatching {
                    hotspot.confirmedRoute(selected.carIp, selected.mask, selectedLocal, name)
                }.onFailure {
                    record("无法确认手机热点范围：${it.message}")
                }.getOrNull() ?: return@submit
                mutableState.update {
                    it.copy(connection = "仪表已加入手机热点，正在建立投屏…", connecting = true)
                }
                record(
                    "仪表热点 PXC 探测通过：${confirmed.remote().hostAddress}" +
                        "（本机 ${confirmed.local().hostAddress}，子网 ${selected.carIp}/${selected.mask}）",
                )
                hotspotProber.cancel()
                provisioner.completePhoneHotspot {
                    if (!isHotspotProvisioningCurrent(generation, qrKey, provisioner, hotspot)) {
                        return@completePhoneHotspot
                    }
                    beginConnection(true, RouteTransport.HOTSPOT)
                    retainInstrumentClock(provisioner)
                    clearBleSessionState()
                    onRouteChanged(confirmed, RouteTransport.HOTSPOT)
                }
            },
            onFailure = { lastError ->
                record(
                    if (lastError.isNotBlank()) "仪表热点 PXC 探测失败：$lastError"
                    else "仪表热点地址均未响应 EasyConn 10930",
                )
            },
        )
    }

    private fun handleBleError(
        generation: Int,
        qrKey: String,
        provisioner: BleNetProvisioner,
        message: String,
    ) {
        if (!isBleSessionCurrent(generation, qrKey, provisioner)) {
            provisioner.close()
            return
        }
        closePhoneHotspot()
        clearBleSessionState()
        clearBleFallback()
        record("蓝牙配网失败：$message")
        mutableState.update {
            it.copy(
                connecting = false,
                connection = message,
                output = message,
                awaitingInstrumentChoice = it.qr.needsPeerScan &&
                    carLifeFallbackStage == CarLifeFallbackStage.WAIT_INSTRUMENT,
            )
        }
        if (state.value.qr.needsPeerScan) {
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

    internal fun adoptCurrentWifi() {
        p2p.disconnect()
        beginConnection(true, RouteTransport.AP)
        wifiAp.adoptCurrentWifi(state.value.qr.ssid, state.value.qr.mac)
    }

    internal fun disconnect() {
        val disconnectedEpoch = instrumentConnectionEpoch
        val disconnectedQr = state.value.qr.identityKey
        val disconnectCurrent = {
            if (instrumentConnectionEpoch == disconnectedEpoch && state.value.qr.identityKey == disconnectedQr
            ) disconnectNow()
        }
        if (finishingOutput != null && finishingOutputEpoch == disconnectedEpoch && state.value.connected &&
            !state.value.connecting
        ) {
            finishOutputAction = disconnectCurrent
            return
        }
        if (state.value.model == InstrumentModel.DAYANG_VRX150 &&
            stopOutput(graceful = true, afterStop = disconnectCurrent)
        ) return
        disconnectNow()
    }

    private fun disconnectNow() {
        val hotspot = phoneHotspot
        val clock = takeClockForExit()
        clearInstrumentChoiceWait()
        closeBleProvisioning(preserveExitClock = clock != null || clockAfterExit != null)
        clearBleFallback()
        cancelBlePermissionRequest()
        onRouteChanged(null)
        p2p.disconnect()
        wifiAp.disconnect()
        if (clock != null) {
            if (hotspot != null) hotspot.afterClose { refreshClockAfterExit(clock) }
            else p2p.afterClientGroupRemoval { refreshClockAfterExit(clock) }
        }
    }

    internal fun selectFps(fps: Int) {
        if (source != null || output != null || fps !in VALID_FPS) return
        mutableState.update { it.copy(fps = fps) }
        settings.edit { putInt("fps", fps) }
    }

    private fun setCarLifeFallbackStage(stage: CarLifeFallbackStage) {
        carLifeFallbackStage = stage
        mutableState.update { it.copy(carLifeFallbackStage = stage) }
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
                    setCarLifeFallbackStage(CarLifeFallbackStage.NEED_SETTINGS)
                    record("CarLife 还没有连上，准备打开 CarWith 设置")
                }
                CarLifeFallbackStage.WAIT_RETRY -> {
                    setCarLifeFallbackStage(CarLifeFallbackStage.GAVE_UP)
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
        setCarLifeFallbackStage(CarLifeFallbackStage.WAIT_RETURN)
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
        setCarLifeFallbackStage(CarLifeFallbackStage.GAVE_UP)
    }

    internal fun startCarLife(withInstrument: Boolean = false, canReconnect: Boolean = false): Boolean {
        if (source != null || carLifeRequest != null || finishingOutput != null) return false
        clearInstrumentClockExitWait()
        cancelExitClock()
        if (state.value.testPattern) stopOutput()
        keepRunning()
        val hostHint = CarLifeHostLauncher.hostHint(this)
        if (hostHint.isNotBlank()) {
            record(hostHint)
        } else {
            record("已检测到本机车联组件：" + CarLifeHostLauncher.installedHosts(this).joinToString())
        }
        carLifeRequest = CarLifeRequest()
        autoOutput = withInstrument
        val current = state.value
        val mayNeedPhoneHotspot = current.model.isEasyConn && current.qr.needsPeerScan &&
            current.qr.bleAddress.isNotBlank() && (!current.connected || !routeMatchesCurrentQr())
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
            if (mayNeedPhoneHotspot && route != null) disconnectNow()
            prepareInstrument(canReconnect)
        }
        return !waitForInstrument
    }

    private fun waitingForBleInstrument(): Boolean {
        val current = state.value
        return current.model.isEasyConn && current.qr.needsPeerScan &&
            (current.connecting || current.blePermissionRequestId != 0 ||
                current.awaitingInstrumentChoice ||
                (bleProvisioningQrKey.isNotBlank() && bleProvisioningQrKey == current.qr.identityKey))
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
        val reqW = current.model.requestWidth(current.canvasPreset)
        val reqH = current.model.requestHeight(current.canvasPreset)
        val session = CarLifeSession(reqW, reqH, current.fps)
        source = session
        session.attach(previewSurface)
        val hostHint = CarLifeHostLauncher.hostHint(this)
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
                val hint = CarLifeHostLauncher.hostHint(this)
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
            session.enableInstrument(output)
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

        val qr = current.qr
        if (model.isEasyConn && (qr.ssid.isNotBlank() || qr.needsPeerScan)) {
            if (qr.needsPeerScan) {
                if (savedTarget != null && canReconnect && !current.connecting) {
                    mutableState.update { it.copy(output = "正在重连上次确认的仪表 " + savedTarget.name()) }
                    record("CarLife 自动输出 · 重连上次确认的仪表 " + savedTarget.name())
                    if (p2p.connect(savedTarget, true, true)) {
                        armBleFallback(qr.identityKey, carLifeRequest)
                        beginConnection(true, RouteTransport.P2P)
                    } else if (qr.bleAddress.isNotBlank()) {
                        startBleProvisioning(carLifeRequest)
                    }
                    return
                }
                if (qr.bleAddress.isNotBlank()) {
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
            if (qr.linkMode == EasyConnQrParser.LinkMode.WIFI_AP) {
                if (qr.ssid.isBlank()) {
                    mutableState.update { it.copy(output = "车机热点缺少 Wi-Fi 名称，请重新扫码或手动填写") }
                    return
                }
                mutableState.update { it.copy(output = "正在连接已扫码的车机热点 " + qr.ssid) }
                record("CarLife 自动输出 · 连接已扫码车机热点 " + qr.ssid)
                if (!current.connecting) {
                    beginConnection(true, RouteTransport.AP)
                    wifiAp.connect(qr.ssid, qr.password, qr.mac)
                }
                return
            }
            if (canReconnect) {
                val mac = qr.mac.ifBlank { "02:00:00:00:00:00" }
                val peerName = qr.resolvedPeerName
                val target = runCatching { Target(peerName, mac) }.getOrNull()
                if (target != null && !current.connecting) {
                    mutableState.update { it.copy(output = "正在重连已扫码的仪表 " + peerName) }
                    record("CarLife 自动输出 · 重连已扫码仪表 " + peerName)
                    if (p2p.connect(target, true, true)) beginConnection(true, RouteTransport.P2P)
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
                if (model.isEasyConn) clearBleFallback()
                beginConnection(true, RouteTransport.P2P)
            }
        }
    }

    internal fun stopCarLife() {
        val session = source
        if (session != null) {
            finishSource(session, "CarLife 已停止", graceful = true)
            return
        }
        if (carLifeRequest == null && carLifeFallbackStage == CarLifeFallbackStage.NONE) return
        clearCarLifeOwnedProvisioning(carLifeRequest)
        carLifeRequest = null
        autoOutput = false
        releaseHotspotRouteIfActive()
        stopOutput()
        completeCarLifeStop("CarLife 已停止")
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

    private fun finishSource(session: CarLifeSession, message: String, graceful: Boolean = false) {
        if (source !== session) return
        val request = carLifeRequest
        val hotspot = phoneHotspot
        val epoch = instrumentConnectionEpoch
        clearCarLifeOwnedProvisioning(request)
        source = null
        autoOutput = false
        carLifeRequest = null
        var finishing = false
        if (!state.value.testPattern) {
            val releaseHotspot = {
                if (phoneHotspot === hotspot && instrumentConnectionEpoch == epoch) releaseHotspotRouteIfActive()
            }
            if (finishingOutput != null && finishingOutputEpoch == epoch) {
                if (finishOutputAction == null) finishOutputAction = releaseHotspot
                finishing = true
            } else {
                finishing = stopOutput(
                    graceful = graceful && state.value.model == InstrumentModel.DAYANG_VRX150,
                    afterStop = releaseHotspot,
                )
            }
        }
        session.close()
        if (!finishing) releaseHotspotRouteIfActive()
        completeCarLifeStop(message)
    }

    private fun releaseHotspotRouteIfActive() {
        if (routeTransport == RouteTransport.HOTSPOT) {
            val hotspot = phoneHotspot
            val clock = takeClockForExit()
            closePhoneHotspot()
            onRouteChanged(null, RouteTransport.HOTSPOT)
            if (clock != null) {
                if (hotspot == null) refreshClockAfterExit(clock)
                else hotspot.afterClose { refreshClockAfterExit(clock) }
            }
        }
    }

    private fun completeCarLifeStop(message: String) {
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

    internal fun startOutput(testPattern: Boolean) = startOutput(testPattern, allowDirectVideo = true)

    private fun startOutput(testPattern: Boolean, allowDirectVideo: Boolean) {
        val target = route ?: return
        if (!testPattern && !routeMatchesCurrentQr()) {
            val message = "当前连接未与本次扫码绑定，请重新选择仪表后再投送"
            record(message)
            mutableState.update { it.copy(output = message) }
            return
        }
        if ((!testPattern && source == null) || output != null || finishingOutput != null) return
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
            directVideo = allowDirectVideo && model == InstrumentModel.DAYANG_VRX150,
            onDirectSurface = { surface ->
                if (surface != null) main.post {
                    if (output === session) source?.let { current -> receiver.execute { current.requestFrame() } }
                }
            },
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
                    } else if (finishingOutput === session) {
                        record(message)
                    }
                }
            },
            onPerformanceLog = { message ->
                main.post {
                    if (output === session) recordPerformance(message)
                }
            },
            onFinished = {
                main.post {
                    if (output === session) stopOutput(failed ?: "仪表投屏会话已结束")
                    if (finishingOutput === session) finishOutputNow()
                }
            },
            onDirectVideoFailed = { message ->
                main.post { retryOutputWithBitmap(session, message) }
            },
        )
        output = session
        if (!testPattern) source?.enableInstrument(session)
        mutableState.update { it.copy(
            outputRunning = true,
            testPattern = testPattern,
            output = if (testPattern) "正在发送动态测试图" else "等待 CarLife 画面",
        ) }
        sender.execute { session.run() }
    }

    private fun retryOutputWithBitmap(session: InstrumentOutput, message: String) {
        if (output !== session || !session.directVideo) return
        record("$message，改用 Bitmap 转码")
        stopOutput(message)
        startOutput(false, allowDirectVideo = false)
    }

    internal fun pauseOutput() {
        autoOutput = false
        val clock = instrumentClock
        if (!stopOutput(
                graceful = state.value.model == InstrumentModel.DAYANG_VRX150,
                afterStop = { if (instrumentClock === clock) clock?.refreshInstrumentClock() },
            )
        ) clock?.refreshInstrumentClock()
    }

    private fun stopOutput(
        message: String = "投屏已停止",
        graceful: Boolean = false,
        afterStop: (() -> Unit)? = null,
    ): Boolean {
        val session = output ?: return false
        val finishing = graceful && session.requestGracefulStop()
        if (finishing) expectInstrumentClockExit()
        output = null
        if (finishing) {
            finishingOutput = session
            finishingOutputEpoch = instrumentConnectionEpoch
            finishOutputAction = afterStop
            main.postDelayed({
                if (finishingOutput === session) finishOutputNow()
            }, 1500)
        } else {
            session.stop()
        }
        source?.enableInstrument(null)
        mutableState.update { it.copy(outputRunning = false, testPattern = false, output = message) }
        releaseForegroundIfIdle()
        return finishing
    }

    private fun finishOutputNow() {
        val session = finishingOutput ?: return
        val action = finishOutputAction
        finishingOutput = null
        finishingOutputEpoch = -1L
        finishOutputAction = null
        session.stop()
        action?.invoke()
        if (autoOutput && source != null && state.value.connected && !state.value.connecting &&
            routeMatchesCurrentQr()
        ) {
            startOutput(false)
        }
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
        Log.i("CarWithin", message)
        val entry = "${LocalTime.now().format(diagnosticTimeFormat)} $message"
        mutableState.update { it.copy(logs = (listOf(entry) + it.logs).take(150)) }
    }

    private fun recordPerformance(message: String) {
        Log.i("CarWithin", message)
        val entry = "${LocalTime.now().format(diagnosticTimeFormat)} $message"
        mutableState.update { it.copy(performanceLogs = (listOf(entry) + it.performanceLogs).take(40)) }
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
        if (source == null && output == null && finishingOutput == null && carLifeRequest == null &&
            clockAfterExit == null && awaitingInstrumentClockExitEpoch == null && foreground
        ) {
            foreground = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        finishingOutput?.stop()
        finishingOutput = null
        finishOutputAction = null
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
        hotspotProber.shutdown()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private inner class CarLifeSession(reqW: Int, reqH: Int, fps: Int) : CarLifeLink.Callback, H264Decoder.Listener {
        val link = CarLifeLink(this, reqW, reqH, fps)
        private val surfaceDecoder = SurfaceAvcDecoder(main)
        private val audioPlayer = CarLifeAudioPlayer(this@ProjectionService) { record(it) }
        private var instrumentDecoder: H264Decoder? = null
        private var instrumentOutput: InstrumentOutput? = null
        private var instrumentRetryPending = false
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
        private var lastInputStats = 0L
        private var lastInputFrames = 0L
        private var lastInputNs = 0L
        private var longestInputGapNs = 0L
        private var longestInputWorkNs = 0L
        private var longestPreviewDecodeNs = 0L
        private var longestInstrumentDecodeNs = 0L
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
                val inputNs = SystemClock.elapsedRealtimeNanos()
                if (lastInputNs != 0L) longestInputGapNs = maxOf(longestInputGapNs, inputNs - lastInputNs)
                lastInputNs = inputNs
                val bytes = Avc.annexB(data)
                lastPts = maxOf(lastPts + 1, inputNs / 1000)
                received++
                val key = Avc.hasNal(bytes, 5)
                sps = Avc.parameterSet(bytes, 7) ?: sps
                pps = Avc.parameterSet(bytes, 8) ?: pps
                if (key && sps != null && pps != null && !hasPicture) {
                    hasPicture = true
                    dispatch { record("CarLife 已接收首个完整关键帧") }
                }
                val previewStartedNs = SystemClock.elapsedRealtimeNanos()
                surfaceDecoder.feed(bytes, key, sps, pps, lastPts, width, height)
                val instrumentStartedNs = SystemClock.elapsedRealtimeNanos()
                feedInstrument(bytes, key)
                val finishedNs = SystemClock.elapsedRealtimeNanos()
                longestPreviewDecodeNs = maxOf(longestPreviewDecodeNs, instrumentStartedNs - previewStartedNs)
                longestInstrumentDecodeNs = maxOf(longestInstrumentDecodeNs, finishedNs - instrumentStartedNs)
                longestInputWorkNs = maxOf(longestInputWorkNs, finishedNs - inputNs)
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
        fun enableInstrument(output: InstrumentOutput?) {
            instrumentDecoder?.release()
            instrumentOutput = output
            instrumentRetryPending = false
            val enabled = output != null
            instrumentDecoder = if (enabled) H264Decoder(this) else null
            instrumentWaitingForKey = enabled
            preview.clear()
            if (enabled) receiver.execute { requestFrame() }
        }

        private fun feedInstrument(bytes: ByteArray, key: Boolean) {
            val output = instrumentOutput ?: return
            val decoder = instrumentDecoder ?: return
            if (instrumentRetryPending) return
            try {
                if (output.directVideo && preview.feedDirect(bytes, key, sps, pps, lastPts, width, height)) return
            } catch (error: Exception) {
                instrumentRetryPending = true
                val message = "仪表 Surface 解码失败 · ${error.message ?: error.javaClass.simpleName}"
                dispatch { retryOutputWithBitmap(output, message) }
                return
            }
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
            if (lastInputStats == 0L) {
                lastInputStats = now
                lastInputFrames = received
            }
            val inputDuration = now - lastInputStats
            if (inputDuration >= 5000) {
                preview.directDecoderDrops()?.let { drops ->
                    val inputSummary = String.format(
                        Locale.ROOT,
                        "CarLife → 仪表 · 接收 %.1f FPS · 接收最长间隔 %.1f ms · 单帧处理最长 %.1f ms · 预览解码最长 %.1f ms · 仪表解码最长 %.1f ms · 仪表解码缓冲不足 %d 次",
                        (received - lastInputFrames) * 1000.0 / inputDuration,
                        longestInputGapNs / 1e6,
                        longestInputWorkNs / 1e6,
                        longestPreviewDecodeNs / 1e6,
                        longestInstrumentDecodeNs / 1e6,
                        drops,
                    )
                    dispatch { recordPerformance(inputSummary) }
                }
                lastInputStats = now
                lastInputFrames = received
                longestInputGapNs = 0L
                longestInputWorkNs = 0L
                longestPreviewDecodeNs = 0L
                longestInstrumentDecodeNs = 0L
            }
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
                Locale.ROOT,
                "CarLife %d×%d · 接收 %.1f / 预览 %.1f FPS",
                actualWidth, actualHeight,
                (received - lastReceived) * 1000.0 / duration,
                (rendered - lastRendered) * 1000.0 / duration,
            )
            lastReport = now
            lastReceived = received
            lastRendered = rendered
            Log.i("CarWithinPreview", description + " · 解码输入丢帧 " + surfaceDecoder.dropped)
            dispatch { mutableState.update { it.copy(source = description, width = actualWidth, height = actualHeight) } }
            if ((surfaceDecoder.needsKeyFrame || (instrumentDecoder != null && preview.needsDirectKeyFrame())) &&
                now - lastRequested >= 3000) {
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
        private val VALID_FPS = setOf(20, 25, 30)

        internal fun scaleTitle(scale: StreamProfile.Scale) = when (scale) {
            StreamProfile.Scale.STRETCH -> "拉伸铺满（无黑边）"
            StreamProfile.Scale.CROP -> "裁切铺满（不变形）"
            StreamProfile.Scale.FIT -> "完整显示（留黑边）"
        }
    }
}
