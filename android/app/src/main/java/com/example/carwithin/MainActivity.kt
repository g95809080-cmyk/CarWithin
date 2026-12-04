package com.example.carwithin

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color as UiColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import com.example.carwithin.ui.theme.CarWithinTheme
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private companion object {
        const val BLE_PERMISSION_REQUEST_KEY = "ble_permission_request_id"
        const val BLE_PERMISSION_RESULT_KEY = "ble_permission_result_id"
        const val BLE_PERMISSION_GRANTED_KEY = "ble_permission_granted"
    }

    private enum class Page(val title: String) {
        HOME("CarWithin"),
        SETTINGS("设置"),
        OUTPUT("仪表投屏"),
        ABOUT("关于"),
        HISTORY("版本记录"),
        DIAGNOSTICS("诊断与实验"),
        SUPPORT("关注与支持"),
        FULLSCREEN("CarLife"),
    }

    private var projection by mutableStateOf<ProjectionService?>(null)
    private var bound = false
    private var resumed by mutableStateOf(false)
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            projection = (binder as ProjectionService.LocalBinder).service
            deliverPendingBlePermissionResult()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            projection = null
        }
    }
    private var pendingPermissionAction: (() -> Unit)? = null
    private var pendingPermissionNeedsBle = false
    private var carLifeSettingsLaunching = false
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val action = pendingPermissionAction
        val needBle = pendingPermissionNeedsBle
        pendingPermissionAction = null
        pendingPermissionNeedsBle = false
        if (AppPermissions.hasWifi(this) && (!needBle || AppPermissions.hasBle(this))) {
            action?.invoke()
        } else {
            val message = if (!AppPermissions.hasWifi(this)) {
                "请授予附近 Wi-Fi 设备或精确位置权限，然后重新连接"
            } else {
                "请授予附近设备（蓝牙）权限，然后重新连接"
            }
            projection?.record(message)
        }
    }
    private var pendingBlePermissionRequestId = 0
    private var pendingBlePermissionResult: Pair<Int, Boolean>? = null
    private val bleProvisioningPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val requestId = pendingBlePermissionRequestId
        pendingBlePermissionRequestId = 0
        if (requestId > 0) {
            pendingBlePermissionResult = requestId to (AppPermissions.hasWifi(this) && AppPermissions.hasBle(this))
            deliverPendingBlePermissionResult()
        }
    }
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startQrScanner()
        else showToast("请授予相机权限以扫描仪表二维码")
    }
    private val qrScanner = registerForActivityResult(ScanContract()) { result ->
        val text = result.contents ?: return@registerForActivityResult
        handleQrText(text, autoConnect = true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingBlePermissionRequestId = savedInstanceState?.getInt(BLE_PERMISSION_REQUEST_KEY, 0) ?: 0
        val resultId = savedInstanceState?.getInt(BLE_PERMISSION_RESULT_KEY, 0) ?: 0
        if (resultId > 0) {
            pendingBlePermissionResult = resultId to
                (savedInstanceState?.getBoolean(BLE_PERMISSION_GRANTED_KEY, false) ?: false)
        }
        enableEdgeToEdge()
        bound = bindService(Intent(this, ProjectionService::class.java), connection, Context.BIND_AUTO_CREATE)
        setContent { CarWithinTheme { Interface() } }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
    }

    override fun onPause() {
        carLifeSettingsLaunching = false
        resumed = false
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(BLE_PERMISSION_REQUEST_KEY, pendingBlePermissionRequestId)
        pendingBlePermissionResult?.let { result ->
            outState.putInt(BLE_PERMISSION_RESULT_KEY, result.first)
            outState.putBoolean(BLE_PERMISSION_GRANTED_KEY, result.second)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        if (bound) unbindService(connection)
        super.onDestroy()
    }

    @Composable
    private fun Interface() {
        var page by rememberSaveable { mutableStateOf(Page.HOME) }
        var outputParent by rememberSaveable { mutableStateOf(Page.HOME) }
        fun showOutput(parent: Page) {
            outputParent = parent
            page = Page.OUTPUT
        }
        fun depth(destination: Page) = when (destination) {
            Page.HOME -> 0
            Page.OUTPUT -> if (outputParent == Page.SETTINGS) 2 else 1
            Page.SETTINGS, Page.FULLSCREEN -> 1
            Page.ABOUT, Page.DIAGNOSTICS, Page.SUPPORT -> 2
            Page.HISTORY -> 3
        }
        var automatic by remember {
            mutableStateOf(getSharedPreferences("android_updates", MODE_PRIVATE).getBoolean("enabled", true))
        }
        var checking by remember { mutableStateOf(false) }
        var result by remember { mutableStateOf<UpdateResult?>(null) }
        var supportQr by remember { mutableStateOf<SupportQr?>(null) }
        val service = projection
        val state = service?.state?.collectAsState()?.value ?: ProjectionState()

        LaunchedEffect(
            state.carLifeFallbackStage, state.phoneHotspotStartRequestId,
            state.connecting, state.blePermissionRequestId, state.awaitingInstrumentChoice, resumed, service,
        ) {
            if (resumed && service != null) {
                service.startPendingPhoneHotspot(state.phoneHotspotStartRequestId)
                if (service.beginCarLifeAfterInstrument()) {
                    openCarLink(service)
                } else {
                    handleCarLifeRetryOnResume(service)
                    handleCarLifeSettingsRequest(service)
                }
            }
        }

        val idle = service != null && !state.carLifeRunning && !state.outputRunning && !state.connecting
        var handledBlePermissionRequestId by rememberSaveable { mutableIntStateOf(0) }
        LaunchedEffect(state.blePermissionRequestId) {
            val requestId = state.blePermissionRequestId
            if (requestId <= 0 || requestId == handledBlePermissionRequestId) return@LaunchedEffect
            handledBlePermissionRequestId = requestId
            val requested = instrumentPermissions(needBle = true)
            if (requested.isEmpty()) {
                projection?.completeBlePermissionRequest(requestId, true)
            } else {
                pendingBlePermissionRequestId = requestId
                bleProvisioningPermissions.launch(requested)
            }
        }

        fun checkUpdates(manual: Boolean) {
            if (checking) return
            checking = true
            lifecycleScope.launch {
                try {
                    val update = AndroidUpdates.inspect()
                    AndroidUpdates.markChecked(this@MainActivity, true)
                    val current = projection?.state?.value
                    val stillIdle = current != null && !current.carLifeRunning && !current.outputRunning && !current.connecting
                    if (manual || (resumed && stillIdle && automatic && update != null &&
                            update.build > BuildConfig.VERSION_CODE && update.minSdk <= Build.VERSION.SDK_INT)
                    ) {
                        val title = when {
                            update == null -> "尚无 Android 发布"
                            update.build <= BuildConfig.VERSION_CODE -> "已是最新版本"
                            update.minSdk > Build.VERSION.SDK_INT -> "发现更新 · 系统版本不兼容"
                            else -> "发现 Android 更新"
                        }
                        result = UpdateResult(
                            title,
                            update?.notes.orEmpty().ifBlank {
                                if (update == null) "公开发布后，可在这里查看版本与下载入口。" else update.release.name
                            },
                            update,
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    AndroidUpdates.markChecked(this@MainActivity, false)
                    if (manual) result = UpdateResult("检查更新失败", failure.message ?: "请稍后重试")
                } finally {
                    checking = false
                }
            }
        }

        LaunchedEffect(resumed, idle, automatic, checking, page) {
            if (resumed && idle && automatic && !checking && page == Page.HOME && AndroidUpdates.isDue(this@MainActivity)) {
                delay(2_000)
                checkUpdates(false)
            }
        }

        fun back() {
            page = when (page) {
                Page.ABOUT, Page.DIAGNOSTICS, Page.SUPPORT -> Page.SETTINGS
                Page.HISTORY -> Page.ABOUT
                Page.OUTPUT -> outputParent
                else -> Page.HOME
            }
        }
        BackHandler(page != Page.HOME) { back() }

        if (page == Page.FULLSCREEN && service != null) {
            Box(Modifier.fillMaxSize().background(UiColor(0xFF030819))) {
                AndroidView(
                    modifier = Modifier.align(Alignment.Center).fillMaxWidth()
                        .aspectRatio(state.width.toFloat() / state.height),
                    factory = { PreviewView(it, service) },
                )
                TextButton(onClick = { back() }, modifier = Modifier.align(Alignment.TopStart).statusBarsPadding()) {
                    Text("‹ 完成", color = UiColor.White)
                }
            }
        } else {
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                topBar = {
                    Box(
                        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)
                            .statusBarsPadding().heightIn(min = 58.dp).padding(horizontal = 16.dp),
                    ) {
                        Text(
                            page.title,
                            modifier = Modifier.align(if (page == Page.HOME) Alignment.CenterStart else Alignment.Center),
                            style = if (page == Page.HOME) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        if (page != Page.HOME && page != Page.ABOUT) {
                            IconButton(onClick = { back() }, modifier = Modifier.align(Alignment.CenterStart)) {
                                Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回", tint = MaterialTheme.colorScheme.primary)
                            }
                        }
                        if (page == Page.ABOUT) {
                            TextButton(onClick = { back() }, modifier = Modifier.align(Alignment.CenterEnd)) { Text("完成") }
                        } else if (page == Page.HOME) {
                            IconButton(onClick = { page = Page.SETTINGS }, modifier = Modifier.align(Alignment.CenterEnd)) {
                                Icon(Icons.Outlined.Settings, "设置", tint = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                },
            ) { padding ->
                AnimatedContent(
                    targetState = page,
                    modifier = Modifier.fillMaxSize().padding(padding).clipToBounds(),
                    transitionSpec = {
                        val direction = if (depth(targetState) >= depth(initialState)) 1 else -1
                        (slideInHorizontally(tween(250, easing = FastOutSlowInEasing)) { direction * it / 5 } +
                            fadeIn(tween(200))) togetherWith
                            (slideOutHorizontally(tween(220, easing = FastOutSlowInEasing)) { -direction * it / 7 } +
                                fadeOut(tween(140)))
                    },
                    label = "CarWithin page transition",
                ) { visiblePage ->
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(22.dp),
                    ) {
                        when (visiblePage) {
                            Page.HOME -> {
                                if (service == null) Text("正在启动投屏服务…")
                                else Home(service, state, { showOutput(Page.HOME) }, { page = Page.FULLSCREEN }, visiblePage == page)
                            }
                            Page.OUTPUT -> if (service != null) {
                                OutputPage(
                                    service, state,
                                    onLaunchQrScan = ::launchQrScan,
                                    onHandleQrText = ::handleQrText,
                                    onConnectEasyConn = ::connectEasyConnWithPermission,
                                    onScan = ::scan,
                                    onInspectActiveP2p = ::inspectActiveP2p,
                                )
                            }
                            Page.SETTINGS -> SettingsPage(
                                service, state, idle, automatic,
                                onShowOutput = { showOutput(Page.SETTINGS) },
                                onToggleAutomatic = {
                                    automatic = it
                                    getSharedPreferences("android_updates", MODE_PRIVATE).edit { putBoolean("enabled", it) }
                                },
                                onOpenSupport = { page = Page.SUPPORT },
                                onOpenDiagnostics = { page = Page.DIAGNOSTICS },
                                onOpenAbout = { page = Page.ABOUT },
                            )
                            Page.ABOUT -> AboutPage(
                                checking,
                                onOpenUrl = ::openUrl,
                                onShowLicenses = {
                                    result = UpdateResult(
                                        "第三方许可",
                                        loadThirdPartyNotices(),
                                        url = "https://github.com/xiaolu5hao/CarNine-Ninebot/blob/main/LICENSE",
                                    )
                                },
                                onCheckUpdates = { checkUpdates(true) },
                                onOpenHistory = { page = Page.HISTORY },
                            )
                            Page.HISTORY -> HistoryPage(
                                onShowRelease = { result = UpdateResult(it.name, it.notes.ifBlank { it.tag }, url = it.url) },
                                onOpenReleases = { openUrl(AndroidUpdates.REPO + "/releases") },
                            )
                            Page.SUPPORT -> SupportPage(
                                onCopyText = { text, label -> copyText(text, label) },
                                onOpenUrl = ::openUrl,
                                onShowQr = { supportQr = it },
                            )
                            Page.DIAGNOSTICS -> DiagnosticsPage(
                                service, state,
                                onStartCarLifeOnly = { if (it.startCarLife()) openCarLink(it) },
                                onCopyLogs = ::copyLogs,
                            )
                            Page.FULLSCREEN -> Unit
                        }
                    }
                }
            }
        }

        result?.let { detail ->
            UpdateResultDialog(detail, onDismiss = { result = null }, onOpenUrl = ::openUrl)
        }
        supportQr?.let { qr ->
            SupportQrDialog(qr, onDismiss = { supportQr = null }, onOpenUrl = ::openUrl)
        }
    }

    @Composable
    private fun Home(
        service: ProjectionService,
        state: ProjectionState,
        showOutput: () -> Unit,
        fullScreen: () -> Unit,
        showLiveSurface: Boolean,
    ) {
        Group {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.weight(1f)) {
                        Text("本机 CarLife", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        Text(
                            "小米 CarWith / OPPO Car+ / 百度 CarLife+",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (state.carLifeRunning) TextButton(onClick = fullScreen) { Text("全屏") }
                }
                Box(
                    Modifier.fillMaxWidth().aspectRatio(state.width.toFloat() / state.height)
                        .clip(RoundedCornerShape(14.dp)).background(UiColor(0xFF080F24)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (state.carLifeRunning && showLiveSurface) {
                        AndroidView(modifier = Modifier.fillMaxSize(), factory = { PreviewView(it, service) })
                    } else {
                        Image(
                            painterResource(R.drawable.carwithin_ios_icon),
                            null,
                            Modifier.size(62.dp).clip(RoundedCornerShape(14.dp)),
                        )
                    }
                }
                Text(state.source, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (!state.carLifeRunning) {
                    Text(
                        "小米手机：点击下方启动会自动拉起 CarWith 的 CarLife 通道；若未连上，请在 CarWith 设置里打开「连接与提示」后返回重试。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Button(
                    onClick = {
                        if (state.carLifeRunning) {
                            service.stopCarLife()
                        } else {
                            requestInstrumentPermissions(
                                needBle = state.model.isEasyConn && service.requiresBleProvisioning(),
                            ) {
                                if (service.startCarLife(withInstrument = true, canReconnect = true)) {
                                    openCarLink(service)
                                }
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shape = RoundedCornerShape(12.dp),
                ) { Text(if (state.carLifeRunning) "停止 CarLife" else "启动本机 CarLife") }
            }
        }
        Group("输出") {
            Setting(Icons.Outlined.Share, Indigo, "当前输出", state.model.title) { showOutput() }
            if (state.model.isEasyConn) {
                Rule()
                val qr = state.qr
                val qrSummary = when {
                    qr.needsPeerScan -> buildString {
                        append("SN ").append(qr.sn.ifBlank { qr.peerName }.ifBlank { "-" })
                        if (qr.modelId.isNotBlank()) append(" · ID ").append(qr.modelId)
                        if (qr.bleAddress.isNotBlank()) append(" · 蓝牙配网") else append(" · 扫描直连")
                    }
                    qr.ssid.isBlank() -> "点击扫码提取 Wi-Fi 与 ID"
                    else -> buildString {
                        append(qr.ssid)
                        if (qr.modelId.isNotBlank()) append(" · ID ").append(qr.modelId)
                    }
                }
                Setting(Icons.Outlined.Search, Blue, "扫码配对仪表", qrSummary) {
                    launchQrScan()
                    showOutput()
                }
            }
            if (state.carLifeRunning || state.connected || state.outputRunning) {
                Rule()
                val status = when {
                    state.outputRunning -> "仪表投屏中"
                    state.carLifeRunning -> state.output
                    else -> "仪表已连接"
                }
                Setting(ImageVector.vectorResource(R.drawable.ic_output_screen), Blue, status) { showOutput() }
            }
        }
    }

    private fun launchQrScan() {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startQrScanner()
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startQrScanner() {
        val options = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt("请对准摩托车仪表上的亿连投屏二维码")
            setBeepEnabled(false)
            setOrientationLocked(true)
        }
        qrScanner.launch(options)
    }

    private fun handleQrText(raw: String, autoConnect: Boolean) {
        val svc = projection ?: return
        svc.applyQrText(raw)
            .onSuccess { parsed ->
                val modeTip = when {
                    parsed.needsPeerScan() -> "蓝牙配网码，将通过蓝牙连接仪表"
                    parsed.recommendedMode() == EasyConnQrParser.LinkMode.WIFI_DIRECT -> "WLAN 直连"
                    else -> "车机热点"
                }
                showToast("已识别 ${parsed.ssid().ifBlank { parsed.peerName() }.ifBlank { parsed.sn() }}（$modeTip）")
                if (autoConnect) {
                    connectEasyConnWithPermission(svc, parsed.recommendedMode())
                }
            }
            .onFailure {
                showToast("解析失败：${it.message}", Toast.LENGTH_LONG)
                svc.record("二维码解析失败：${it.message}")
            }
    }

    private fun connectEasyConnWithPermission(svc: ProjectionService, mode: EasyConnQrParser.LinkMode) {
        val needBle = mode == EasyConnQrParser.LinkMode.WIFI_DIRECT && svc.requiresBleProvisioning()
        requestInstrumentPermissions(needBle) { svc.connectSavedEasyConn() }
    }

    private fun inspectActiveP2p(service: ProjectionService, onGroup: (P2pController.GroupInfo) -> Unit) {
        if (AppPermissions.hasWifi(this)) {
            service.inspectActiveP2p { info ->
                if (info == null) showToast("当前没有已连接的车机 WLAN 直连组，请先扫描仪表")
                else onGroup(info)
            }
        } else {
            scan()
        }
    }

    private fun openUrl(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, url.toUri())) }
            .onFailure { showToast("找不到可打开此链接的应用") }
    }

    private fun showToast(message: String, duration: Int = Toast.LENGTH_SHORT) {
        Toast.makeText(this, message, duration).show()
    }

    private fun copyText(text: String, label: String, toastMessage: String = "已复制$label") {
        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(label, text))
        showToast(toastMessage)
    }

    private fun copyLogs(logs: List<String>) {
        val header = "CarWithin ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · " +
            "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}"
        copyText(logs.joinToString("\n", prefix = "$header\n"), "CarWithinLogs", "已复制 ${logs.size} 条日志")
    }

    private fun loadThirdPartyNotices(): String =
        listOf("CarNine-NOTICE.txt", "KCP-LICENSE.txt").joinToString("\n\n") { file ->
            assets.open("licenses/$file").bufferedReader().use { it.readText() }
        }

    private fun requestInstrumentPermissions(needBle: Boolean, action: () -> Unit) {
        if (AppPermissions.hasWifi(this) && (!needBle || AppPermissions.hasBle(this))) {
            action()
            return
        }
        pendingPermissionAction = action
        pendingPermissionNeedsBle = needBle
        permissions.launch(instrumentPermissions(needBle))
    }

    private fun instrumentPermissions(needBle: Boolean): Array<String> {
        val requested = mutableListOf<String>()
        if (!AppPermissions.hasWifi(this)) {
            if (Build.VERSION.SDK_INT >= 33) {
                requested += Manifest.permission.NEARBY_WIFI_DEVICES
            } else {
                requested += Manifest.permission.ACCESS_FINE_LOCATION
                requested += Manifest.permission.ACCESS_COARSE_LOCATION
            }
        }
        if (Build.VERSION.SDK_INT >= 31 && needBle && !AppPermissions.hasBle(this)) {
            requested += Manifest.permission.BLUETOOTH_SCAN
            requested += Manifest.permission.BLUETOOTH_CONNECT
        }
        return requested.toTypedArray()
    }

    private fun scan() {
        requestInstrumentPermissions(needBle = false) { projection?.scan() }
    }

    private fun deliverPendingBlePermissionResult() {
        val result = pendingBlePermissionResult ?: return
        val service = projection ?: return
        pendingBlePermissionResult = null
        service.completeBlePermissionRequest(result.first, result.second)
    }

    private fun openCarLink(service: ProjectionService) {
        carLifeSettingsLaunching = false
        CarLifeHostLauncher.openCarLink(this, service::record)
    }

    private fun handleCarLifeSettingsRequest(service: ProjectionService) {
        if (!resumed) return
        if (service.state.value.carLifeFallbackStage != CarLifeFallbackStage.NEED_SETTINGS) return
        if (!service.claimCarLifeSettingsRequest()) return
        if (CarLifeHostLauncher.openCarWithSettings(this)) {
            carLifeSettingsLaunching = true
            service.record("CarLife 还没有连上。请在 CarWith 设置里打开「连接与提示」，返回后会自动重试")
        } else {
            service.giveUpCarLifeFallback()
            service.record("CarLife 还没有连上。请手动打开 CarWith，打开「连接与提示」后重试")
        }
    }

    private fun handleCarLifeRetryOnResume(service: ProjectionService) {
        if (!resumed || carLifeSettingsLaunching) return
        if (service.state.value.carLifeFallbackStage != CarLifeFallbackStage.WAIT_RETURN) return
        if (!service.beginCarLifeRetry()) return
        if (CarLifeHostLauncher.launchCarWithAdbChannel(this)) {
            service.record("已重新启动 CarLife 通道，等待手机端监听…")
        } else {
            service.giveUpCarLifeFallback()
            service.record("无法重新启动 CarLife 通道，请手动打开 CarWith 后重试")
        }
    }
}
