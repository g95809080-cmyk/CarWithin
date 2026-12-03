package com.example.carwithin

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.remember
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.carwithin.ui.theme.CarWithinTheme
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DateRange
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color as UiColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private companion object {
        const val BLE_PERMISSION_REQUEST_KEY = "ble_permission_request_id"
        const val BLE_PERMISSION_RESULT_KEY = "ble_permission_result_id"
        const val BLE_PERMISSION_GRANTED_KEY = "ble_permission_granted"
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
        if (hasWifiPermission() && (!needBle || hasBlePermission())) {
            action?.invoke()
        } else {
            val message = if (!hasWifiPermission()) {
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
            pendingBlePermissionResult = requestId to (hasWifiPermission() && hasBlePermission())
            deliverPendingBlePermissionResult()
        }
    }
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startQrScanner()
        else android.widget.Toast.makeText(this, "请授予相机权限以扫描仪表二维码", android.widget.Toast.LENGTH_SHORT).show()
    }
    private val qrScanner = registerForActivityResult(ScanContract()) { result ->
        val text = result.contents ?: return@registerForActivityResult
        handleQrText(text, autoConnect = true)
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
                android.widget.Toast.makeText(
                    this,
                    "已识别 ${parsed.ssid().ifBlank { parsed.peerName() }.ifBlank { parsed.sn() }}（$modeTip）",
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
                if (autoConnect) {
                    connectEasyConnWithPermission(svc, parsed.recommendedMode())
                }
            }
            .onFailure {
                android.widget.Toast.makeText(this, "解析失败：${it.message}", android.widget.Toast.LENGTH_LONG).show()
                svc.record("二维码解析失败：${it.message}")
            }
    }

    private fun connectEasyConnWithPermission(svc: ProjectionService, mode: EasyConnQrParser.LinkMode) {
        val needBle = mode == EasyConnQrParser.LinkMode.WIFI_DIRECT && svc.requiresBleProvisioning()
        requestInstrumentPermissions(needBle) { svc.connectSavedEasyConn() }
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

    private enum class Page { HOME, SETTINGS, OUTPUT, ABOUT, HISTORY, DIAGNOSTICS, SUPPORT, FULLSCREEN }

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
                    openCarLink(this@MainActivity, service)
                } else {
                    handleCarLifeRetryOnResume(service)
                    handleCarLifeSettingsRequest(service)
                }
            }
        }
        val idle = service != null && !state.carLifeRunning && !state.outputRunning && !state.connecting
        var handledBlePermissionRequestId by rememberSaveable { mutableStateOf(0) }
        LaunchedEffect(state.blePermissionRequestId) {
            val requestId = state.blePermissionRequestId
            if (requestId <= 0 || requestId == handledBlePermissionRequestId) {
                return@LaunchedEffect
            }
            handledBlePermissionRequestId = requestId
            if (hasWifiPermission() && hasBlePermission()) {
                projection?.completeBlePermissionRequest(requestId, true)
            } else {
                val requested = instrumentPermissions(needBle = true)
                if (requested.isEmpty()) {
                    projection?.completeBlePermissionRequest(requestId, true)
                } else {
                    pendingBlePermissionRequestId = requestId
                    bleProvisioningPermissions.launch(requested)
                }
            }
        }
        fun check(manual: Boolean) {
            if (checking) return
            checking = true
            lifecycleScope.launch {
                try {
                    val update = AndroidUpdates.inspect()
                    AndroidUpdates.markChecked(this@MainActivity, true)
                    val current = projection?.state?.value
                    val stillIdle = current != null && !current.carLifeRunning && !current.outputRunning && !current.connecting
                    if (manual || (resumed && stillIdle && automatic && update != null &&
                            update.build > BuildConfig.VERSION_CODE && update.minSdk <= Build.VERSION.SDK_INT)) {
                        val title = when {
                            update == null -> "尚无 Android 发布"
                            update.build <= BuildConfig.VERSION_CODE -> "已是最新版本"
                            update.minSdk > Build.VERSION.SDK_INT -> "发现更新 · 系统版本不兼容"
                            else -> "发现 Android 更新"
                        }
                        result = UpdateResult(title, update?.notes.orEmpty().ifBlank {
                            if (update == null) "公开发布后，可在这里查看版本与下载入口。" else update.release.name
                        }, update)
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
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
                check(false)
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
                    Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)
                        .statusBarsPadding().heightIn(min = 58.dp).padding(horizontal = 16.dp)) {
                        val title = when (page) {
                            Page.HOME -> "CarWithin"
                            Page.SETTINGS -> "设置"
                            Page.OUTPUT -> "仪表投屏"
                            Page.ABOUT -> "关于"
                            Page.HISTORY -> "版本记录"
                            Page.DIAGNOSTICS -> "诊断与实验"
                            Page.SUPPORT -> "关注与支持"
                            Page.FULLSCREEN -> "CarLife"
                        }
                        Text(
                            title,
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
                            Page.OUTPUT -> if (service != null) Output(service, state)
                            Page.SETTINGS -> {
                                Group("连接与画面") {
                                    Setting(Icons.Outlined.Share, Blue, "当前输出", state.model.title) { showOutput(Page.SETTINGS) }
                                    Rule()
                                    var showScale by remember { mutableStateOf(false) }
                                    Box {
                                        Setting(ImageVector.vectorResource(R.drawable.ic_output_screen), Indigo, "画面填充模式",
                                            ProjectionService.scaleTitle(state.scale)) { showScale = true }
                                        DropdownMenu(showScale, { showScale = false }) {
                                            StreamProfile.Scale.values().forEach { mode ->
                                                DropdownMenuItem(text = { Text(ProjectionService.scaleTitle(mode)) }, onClick = {
                                                    service?.selectScale(mode)
                                                    showScale = false
                                                })
                                            }
                                        }
                                    }
                                    if (state.model.isEasyConn) {
                                        Rule()
                                        var showCanvas by remember { mutableStateOf(false) }
                                        Box {
                                            Setting(Icons.Outlined.Settings, Blue, "CarLife 画布尺寸", state.canvasPreset.title,
                                                enabled = !state.carLifeRunning) { showCanvas = true }
                                            DropdownMenu(showCanvas, { showCanvas = false }) {
                                                CarLifeCanvasPreset.entries.forEach { preset ->
                                                    DropdownMenuItem(text = { Text(preset.title) }, onClick = {
                                                        service?.selectCanvasPreset(preset)
                                                        showCanvas = false
                                                    })
                                                }
                                            }
                                        }
                                    }
                                    Rule()
                                    var expanded by remember { mutableStateOf(false) }
                                    Box {
                                        Setting(ImageVector.vectorResource(R.drawable.ic_frame_speed), Indigo, "画面帧率", "${state.fps} FPS",
                                            enabled = idle) { expanded = true }
                                        DropdownMenu(expanded, { expanded = false }) {
                                            listOf(20, 25, 30).forEach { fps ->
                                                DropdownMenuItem(text = { Text("$fps FPS") }, onClick = {
                                                    service?.selectFps(fps)
                                                    expanded = false
                                                })
                                            }
                                        }
                                    }
                                    Text("画面填充模式可在投屏过程中实时切换；CarLife 画布尺寸在重新启动 CarLife 后生效。",
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Group("更新") {
                                    Setting(Icons.Outlined.Refresh, Blue, "自动检查更新", trailing = {
                                        Switch(automatic, onCheckedChange = {
                                            automatic = it
                                            getSharedPreferences("android_updates", MODE_PRIVATE).edit()
                                                .putBoolean("enabled", it).apply()
                                        })
                                    })
                                }
                                Group("支持") {
                                    Setting(Icons.Outlined.FavoriteBorder, Red, "关注与支持", "野性生长实验室") { page = Page.SUPPORT }
                                    Rule()
                                    Setting(Icons.Outlined.Build, Indigo, "诊断与实验") { page = Page.DIAGNOSTICS }
                                    Rule()
                                    Setting(Icons.Outlined.Info, Blue, "关于", BuildConfig.VERSION_NAME) { page = Page.ABOUT }
                                }
                            }
                            Page.ABOUT -> {
                                Group {
                                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                                        ) {
                                            Image(painterResource(R.drawable.carwithin_ios_icon), null,
                                                Modifier.size(60.dp).clip(RoundedCornerShape(16.dp)))
                                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                Text("CarWithin", style = MaterialTheme.typography.titleLarge,
                                                    fontWeight = FontWeight.Bold)
                                                Text("Android ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）· VRX150 适配",
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    style = MaterialTheme.typography.bodyMedium)
                                            }
                                        }
                                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .65f))
                                        Text("在安卓手机上运行本机 CarLife，并把画面投送到兼容仪表。",
                                            style = MaterialTheme.typography.bodyMedium)
                                    }
                                }
                                Group("项目") {
                                    Setting(Icons.Outlined.Share, Indigo, "GitHub 项目", external = true) { open(AndroidUpdates.REPO) }
                                    Rule()
                                    Setting(Icons.Outlined.Info, Indigo, "第三方许可") {
                                        val text = listOf("CarNine-NOTICE.txt", "KCP-LICENSE.txt").joinToString("\n\n") { file ->
                                            assets.open("licenses/$file").bufferedReader().use { it.readText() }
                                        }
                                        result = UpdateResult("第三方许可", text, url = "https://github.com/xiaolu5hao/CarNine-Ninebot/blob/main/LICENSE")
                                    }
                                }
                                Group("更新") {
                                    Setting(Icons.Outlined.Refresh, Blue, "检查更新", if (checking) "正在检查" else null,
                                        enabled = !checking) { check(true) }
                                    Rule()
                                    Setting(Icons.Outlined.DateRange, Indigo, "版本记录") { page = Page.HISTORY }
                                }
                                Text("Copyright © 2026 野性生长实验室", Modifier.padding(horizontal = 8.dp),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Page.HISTORY -> History { release ->
                                result = UpdateResult(release.name, release.notes.ifBlank { release.tag }, url = release.url)
                            }
                            Page.SUPPORT -> {
                                Group("关注") {
                                    Setting(Icons.Outlined.Info, Blue, "微信公众号", "野性生长实验室") {
                                        copyText("野性生长实验室", "公众号名称")
                                    }
                                    Rule()
                                    Setting(Icons.Outlined.FavoriteBorder, Red, "小红书", "952762990", external = true) {
                                        open("http://xhslink.com/m/5LCFi3p9du6")
                                    }
                                    Rule()
                                    Setting(Icons.Outlined.Search, Indigo, "小红书二维码", "点击查看") {
                                        supportQr = SupportQr(
                                            "小红书二维码",
                                            R.drawable.support_xiaohongshu,
                                            "使用小红书扫一扫关注 952762990。",
                                            "http://xhslink.com/m/5LCFi3p9du6",
                                        )
                                    }
                                }
                                Group("赞赏") {
                                    Setting(ImageVector.vectorResource(R.drawable.ic_support_coffee), Orange, "微信赞赏码", "点击查看") {
                                        supportQr = SupportQr(
                                            "微信赞赏码",
                                            R.drawable.support_wechat,
                                            "使用微信扫一扫。赞赏完全自愿，不影响使用与更新。",
                                            null,
                                        )
                                    }
                                    Rule()
                                    Setting(Icons.Outlined.Share, Blue, "支付宝收款码", "点击查看") {
                                        supportQr = SupportQr(
                                            "支付宝收款码",
                                            R.drawable.support_alipay,
                                            "使用支付宝扫一扫，或点下方按钮打开收款页。赞赏完全自愿。",
                                            "https://qr.alipay.com/2m616530twvmfgpjdqdvr3b",
                                        )
                                    }
                                }
                                Text("关注公众号「野性生长实验室」或小红书 952762990，获取后续适配与更新。",
                                    Modifier.padding(horizontal = 8.dp),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Page.DIAGNOSTICS -> {
                                Group("CarLife") {
                                    Setting(Icons.AutoMirrored.Outlined.ArrowForward, Blue, "仅连接 CarLife", enabled = !state.carLifeRunning && service != null) {
                                        service?.let {
                                            if (it.startCarLife()) openCarLink(this@MainActivity, it)
                                        }
                                    }
                                    Rule()
                                    Setting(Icons.Outlined.Share, Indigo, "复制全部连接日志", enabled = state.logs.isNotEmpty()) {
                                        val cm = getSystemService(android.content.ClipboardManager::class.java)
                                        val header = "CarWithin ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · " +
                                            "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}"
                                        cm?.setPrimaryClip(android.content.ClipData.newPlainText(
                                            "CarWithinLogs", state.logs.joinToString("\n", prefix = "$header\n"),
                                        ))
                                        android.widget.Toast.makeText(this@MainActivity, "已复制 ${state.logs.size} 条日志", android.widget.Toast.LENGTH_SHORT).show()
                                    }
                                }
                                Group("连接日志") {
                                    if (state.logs.isEmpty()) Text("暂无日志", Modifier.padding(16.dp))
                                    else state.logs.forEach { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 7.dp),
                                        style = MaterialTheme.typography.bodySmall) }
                                }
                            }
                            Page.FULLSCREEN -> Unit
                        }
                    }
                }
            }
        }
        result?.let { detail ->
            AlertDialog(
                onDismissRequest = { result = null },
                title = { Text(detail.title) },
                text = {
                    Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        detail.update?.let { Text("Android ${it.version}（${it.build}）", fontWeight = FontWeight.Bold) }
                        Text(detail.message)
                    }
                },
                confirmButton = {
                    val update = detail.update
                    when {
                        update != null && update.build > BuildConfig.VERSION_CODE && update.minSdk <= Build.VERSION.SDK_INT ->
                            TextButton(onClick = { result = null; open(update.download) }) { Text("下载 APK") }
                        update != null -> TextButton(onClick = { result = null; open(update.release.url) }) { Text("发布详情") }
                        detail.url != null -> TextButton(onClick = { result = null; open(detail.url) }) { Text("打开链接") }
                        else -> TextButton(onClick = { result = null }) { Text("完成") }
                    }
                },
                dismissButton = if (detail.update != null || detail.url != null) {
                    { TextButton(onClick = { result = null }) { Text("关闭") } }
                } else null,
            )
        }
        supportQr?.let { qr ->
            AlertDialog(
                onDismissRequest = { supportQr = null },
                title = { Text(qr.title) },
                text = {
                    Column(
                        Modifier.heightIn(max = 470.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Image(
                            painterResource(qr.image),
                            contentDescription = qr.title,
                            modifier = Modifier.fillMaxWidth().heightIn(max = 400.dp),
                            contentScale = ContentScale.Fit,
                        )
                        Text(qr.note, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                confirmButton = {
                    val url = qr.url
                    if (url != null) {
                        TextButton(onClick = { supportQr = null; open(url) }) { Text("打开链接") }
                    } else {
                        TextButton(onClick = { supportQr = null }) { Text("完成") }
                    }
                },
                dismissButton = if (qr.url != null) {
                    { TextButton(onClick = { supportQr = null }) { Text("关闭") } }
                } else null,
            )
        }
    }

    private data class SupportQr(
        val title: String,
        val image: Int,
        val note: String,
        val url: String?,
    )

    private data class UpdateResult(
        val title: String,
        val message: String,
        val update: AndroidUpdates.Update? = null,
        val url: String? = null,
    )

    @Composable
    private fun History(show: (AndroidUpdates.Release) -> Unit) {
        var items by remember { mutableStateOf<List<AndroidUpdates.Release>?>(null) }
        var failed by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            try {
                items = AndroidUpdates.history()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            }
        }
        Group {
            when {
                failed -> Text("加载失败，请稍后重试", Modifier.padding(16.dp))
                items == null -> Text("正在读取 Android 发布…", Modifier.padding(16.dp))
                items.orEmpty().isEmpty() -> Text("暂无 Android 发布记录", Modifier.padding(16.dp))
                else -> items.orEmpty().forEachIndexed { index, release ->
                    if (index > 0) Rule()
                    Setting(Icons.Outlined.DateRange, Blue, release.name) { show(release) }
                }
            }
            Rule()
            Setting(Icons.Outlined.Share, Indigo, "在 GitHub 查看", external = true) { open(AndroidUpdates.REPO + "/releases") }
        }
    }

    @Composable
    private fun Home(
        service: ProjectionService, state: ProjectionState, showOutput: () -> Unit, fullScreen: () -> Unit, showLiveSurface: Boolean,
    ) {
        Group {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.weight(1f)) {
                        Text("本机 CarLife", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        Text("小米 CarWith / OPPO Car+ / 百度 CarLife+", color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall)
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
                        Image(painterResource(R.drawable.carwithin_ios_icon), null,
                            Modifier.size(62.dp).clip(RoundedCornerShape(14.dp)))
                    }
                }
                Text(state.source, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (!state.carLifeRunning) {
                    Text("小米手机：点击下方启动会自动拉起 CarWith 的 CarLife 通道；若未连上，请在 CarWith 设置里打开「连接与提示」后返回重试。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Button(
                    onClick = {
                        if (state.carLifeRunning) service.stopCarLife()
                        else {
                            requestInstrumentPermissions(
                                needBle = state.model.isEasyConn && service.requiresBleProvisioning(),
                            ) {
                                if (service.startCarLife(withInstrument = true, canReconnect = true)) {
                                    openCarLink(this@MainActivity, service)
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
                val qrSummary = when {
                    state.qrNeedsPeerScan -> buildString {
                        append("SN ").append(state.qrSn.ifBlank { state.qrPeerName }.ifBlank { "-" })
                        if (state.qrModelId.isNotBlank()) append(" · ID ").append(state.qrModelId)
                        if (state.qrBleAddress.isNotBlank()) append(" · 蓝牙配网") else append(" · 扫描直连")
                    }
                    state.qrSsid.isBlank() -> "点击扫码提取 Wi-Fi 与 ID"
                    else -> buildString {
                        append(state.qrSsid)
                        if (state.qrModelId.isNotBlank()) append(" · ID ").append(state.qrModelId)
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

    @Composable
    private fun Output(service: ProjectionService, state: ProjectionState) {
        var showModels by remember { mutableStateOf(false) }
        var showPasteDialog by remember { mutableStateOf(false) }
        var pasteInput by remember { mutableStateOf("") }
        var adoptInfo by remember { mutableStateOf<P2pController.GroupInfo?>(null) }

        var ssidInput by remember { mutableStateOf(state.qrSsid) }
        var pwdInput by remember { mutableStateOf(state.qrPassword) }
        var macInput by remember { mutableStateOf(state.qrMac) }
        var modelIdInput by remember { mutableStateOf(state.qrModelId) }
        var linkModeInput by remember { mutableStateOf(state.qrLinkMode) }

        LaunchedEffect(state.qrSsid, state.qrPassword, state.qrMac, state.qrModelId, state.qrLinkMode) {
            ssidInput = state.qrSsid
            pwdInput = state.qrPassword
            macInput = state.qrMac
            modelIdInput = state.qrModelId
            linkModeInput = state.qrLinkMode
        }

        if (showPasteDialog) {
            AlertDialog(
                onDismissRequest = { showPasteDialog = false },
                title = { Text("粘贴仪表二维码内容") },
                text = {
                    OutlinedTextField(
                        value = pasteInput,
                        onValueChange = { pasteInput = it },
                        label = { Text("http://www.carbit.com.cn/...") },
                        minLines = 3,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth(),
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        val text = pasteInput
                        showPasteDialog = false
                        handleQrText(text, autoConnect = false)
                    }) { Text("提取并填入") }
                },
                dismissButton = {
                    TextButton(onClick = { showPasteDialog = false }) { Text("取消") }
                },
            )
        }

        if (adoptInfo != null) {
            AlertDialog(
                onDismissRequest = { adoptInfo = null },
                title = { Text("接管当前 WLAN 直连？") },
                text = {
                    Text("当前组主：${adoptInfo?.name()} (${adoptInfo?.address()})\n请确认这是这台仪表，再接管。")
                },
                confirmButton = {
                    TextButton(onClick = {
                        val expected = adoptInfo
                        adoptInfo = null
                        service.adoptActiveP2p(expected)
                    }) { Text("确认接管") }
                },
                dismissButton = {
                    TextButton(onClick = { adoptInfo = null }) { Text("取消") }
                },
            )
        }

        if (state.model.isEasyConn) {
            Group("扫码配对（自动提取密码与 ID）") {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = ::launchQrScan,
                            modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                            shape = RoundedCornerShape(10.dp),
                        ) { Text("扫仪表二维码") }
                        OutlinedButton(
                            onClick = {
                                val cm = getSystemService(android.content.ClipboardManager::class.java)
                                val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString().orEmpty()
                                pasteInput = clip
                                showPasteDialog = true
                            },
                            modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                            shape = RoundedCornerShape(10.dp),
                        ) { Text("粘贴二维码") }
                    }
                    OutlinedTextField(
                        value = ssidInput,
                        onValueChange = { ssidInput = it },
                        label = { Text("Wi-Fi / 直连名称 (SSID)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = pwdInput,
                        onValueChange = { pwdInput = it },
                        label = { Text("Wi-Fi 密码 (pwd)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = modelIdInput,
                            onValueChange = { modelIdInput = it },
                            label = { Text("型号 ID (modelid)") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = macInput,
                            onValueChange = { macInput = it },
                            label = { Text("WLAN 直连 MAC") },
                            singleLine = true,
                            modifier = Modifier.weight(1.3f),
                        )
                    }
                    if (state.qrBleAddress.isNotBlank()) {
                        Text(
                            "蓝牙配网地址：${state.qrBleAddress}（只用于蓝牙握手，不作为 WLAN 直连 MAC）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val isDirect = linkModeInput == EasyConnQrParser.LinkMode.WIFI_DIRECT
                        val bleOnly = state.qrNeedsPeerScan && ssidInput.isBlank()
                        if (isDirect) {
                            Button(
                                onClick = { linkModeInput = EasyConnQrParser.LinkMode.WIFI_DIRECT },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp),
                            ) { Text("WLAN 直连") }
                            OutlinedButton(
                                onClick = { linkModeInput = EasyConnQrParser.LinkMode.WIFI_AP },
                                enabled = !bleOnly,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp),
                            ) { Text("车机热点") }
                        } else {
                            OutlinedButton(
                                onClick = { linkModeInput = EasyConnQrParser.LinkMode.WIFI_DIRECT },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp),
                            ) { Text("WLAN 直连") }
                            Button(
                                onClick = { linkModeInput = EasyConnQrParser.LinkMode.WIFI_AP },
                                enabled = !bleOnly,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp),
                            ) { Text("车机热点") }
                        }
                    }
                    Button(
                        onClick = {
                            service.saveQrConfig(ssidInput, pwdInput, macInput, modelIdInput, linkModeInput)
                            if (state.qrNeedsPeerScan && ssidInput.isBlank() && state.qrBleAddress.isBlank()) {
                                service.record("二维码缺少蓝牙地址，请重新扫码")
                                scan()
                            } else {
                                connectEasyConnWithPermission(service, linkModeInput)
                            }
                        },
                        enabled = !state.connected && !state.connecting &&
                                (ssidInput.isNotBlank() || state.qrNeedsPeerScan),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(
                            when {
                                state.connected -> "仪表已连接"
                                state.connecting -> "正在连接…"
                                state.qrNeedsPeerScan && ssidInput.isBlank() -> "蓝牙连接仪表"
                                else -> "保存并连接仪表"
                            },
                        )
                    }
                    Text(
                        "扫码会自动提取名称、密码、MAC 与 ModelID。支持蓝牙配网的仪表可以直接点连接：CarWithin 会通过二维码里的 bm 地址完成蓝牙握手，按仪表要求创建手机热点或连接 WLAN 直连。首次连接请保持仪表通电并靠近手机。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        Group("输出设置") {
            Box {
                Setting(Icons.Outlined.Share, Indigo, "当前输出", state.model.title,
                    enabled = !state.connected && !state.connecting) { showModels = true }
                DropdownMenu(showModels, { showModels = false }) {
                    InstrumentModel.entries.forEach { model ->
                        DropdownMenuItem(text = { Text(model.title) }, onClick = {
                            service.selectModel(model)
                            showModels = false
                        })
                    }
                }
            }
            Rule()
            Setting(Icons.Outlined.CheckCircle, Blue, state.connection)
            if (!state.connected && !state.connecting) {
                Rule()
                Setting(Icons.Outlined.Search, Blue, "扫描 P2P 仪表", onClick = ::scan)
                if (state.model.isEasyConn) {
                    Rule()
                    Setting(Icons.Outlined.Refresh, Indigo, "接管当前已连 WLAN 直连") {
                        if (hasWifiPermission()) {
                            service.inspectActiveP2p { info ->
                                if (info == null) {
                                    android.widget.Toast.makeText(
                                        this@MainActivity,
                                        "当前没有已连接的车机 WLAN 直连组，请先扫描仪表",
                                        android.widget.Toast.LENGTH_SHORT,
                                    ).show()
                                } else {
                                    adoptInfo = info
                                }
                            }
                        } else scan()
                    }
                    Rule()
                    Setting(Icons.Outlined.Refresh, Orange, "接管当前已连系统 Wi-Fi") {
                        service.adoptCurrentWifi()
                    }
                }
                state.peers.filter { state.model.matches(it.deviceName) }
                    .sortedWith(compareByDescending<android.net.wifi.p2p.WifiP2pDevice> {
                        val n = it.deviceName.orEmpty()
                        (state.qrSsid.isNotBlank() && n.contains(state.qrSsid, ignoreCase = true)) ||
                            n.startsWith("QJ", ignoreCase = true) || n.startsWith("DIRECT-")
                    }.thenBy { it.deviceName.orEmpty() }).forEach { device ->
                        Rule()
                        Setting(ImageVector.vectorResource(R.drawable.ic_output_screen), Indigo, device.deviceName.orEmpty(), device.deviceAddress.orEmpty()) {
                            service.connect(device)
                        }
                    }
            }
            if (state.connected || state.connecting) {
                Rule()
                Setting(Icons.Outlined.Close, Red, "断开仪表", onClick = service::disconnect)
            }
        }
        Group("投屏") {
            Text(state.output, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
            Rule()
            var showScaleHere by remember { mutableStateOf(false) }
            Box {
                Setting(ImageVector.vectorResource(R.drawable.ic_output_screen), Indigo, "画面填充模式",
                    ProjectionService.scaleTitle(state.scale)) { showScaleHere = true }
                DropdownMenu(showScaleHere, { showScaleHere = false }) {
                    StreamProfile.Scale.values().forEach { mode ->
                        DropdownMenuItem(text = { Text(ProjectionService.scaleTitle(mode)) }, onClick = {
                            service.selectScale(mode)
                            showScaleHere = false
                        })
                    }
                }
            }
            Rule()
            if (state.outputRunning) {
                Setting(ImageVector.vectorResource(R.drawable.ic_stop_screen), Red, "停止仪表投屏") { service.pauseOutput() }
            } else {
                Setting(Icons.Outlined.PlayArrow, Blue, "投送 CarLife", enabled = state.connected && state.carLifeRunning) {
                    service.startOutput(false)
                }
                Rule()
                Setting(ImageVector.vectorResource(R.drawable.ic_test_grid), Orange, "动态测试图", enabled = state.connected) { service.startOutput(true) }
            }
        }
        Text("让仪表进入投屏模式，再扫描并选择对应设备。", Modifier.padding(horizontal = 8.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }

    private fun open(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
            .onFailure { android.widget.Toast.makeText(this, "找不到可打开此链接的应用", android.widget.Toast.LENGTH_SHORT).show() }
    }

    private fun copyText(text: String, label: String) {
        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(label, text))
        android.widget.Toast.makeText(this, "已复制$label", android.widget.Toast.LENGTH_SHORT).show()
    }


    private fun hasWifiPermission(): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
        else Manifest.permission.ACCESS_FINE_LOCATION
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasBlePermission(): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestInstrumentPermissions(needBle: Boolean, action: () -> Unit) {
        if (hasWifiPermission() && (!needBle || hasBlePermission())) {
            action()
            return
        }
        pendingPermissionAction = action
        pendingPermissionNeedsBle = needBle
        permissions.launch(instrumentPermissions(needBle))
    }

    private fun instrumentPermissions(needBle: Boolean): Array<String> {
        val requested = mutableListOf<String>()
        if (!hasWifiPermission()) {
            if (Build.VERSION.SDK_INT >= 33) {
                requested += Manifest.permission.NEARBY_WIFI_DEVICES
            } else {
                requested += Manifest.permission.ACCESS_FINE_LOCATION
                requested += Manifest.permission.ACCESS_COARSE_LOCATION
            }
        }
        if (needBle && !hasBlePermission()) {
            requested += Manifest.permission.BLUETOOTH_SCAN
            requested += Manifest.permission.BLUETOOTH_CONNECT
        }
        return requested.toTypedArray()
    }

    private fun scan() {
        requestInstrumentPermissions(needBle = false) { projection?.scan() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(BLE_PERMISSION_REQUEST_KEY, pendingBlePermissionRequestId)
        pendingBlePermissionResult?.let { result ->
            outState.putInt(BLE_PERMISSION_RESULT_KEY, result.first)
            outState.putBoolean(BLE_PERMISSION_GRANTED_KEY, result.second)
        }
        super.onSaveInstanceState(outState)
    }

    private fun deliverPendingBlePermissionResult() {
        val result = pendingBlePermissionResult ?: return
        val service = projection ?: return
        pendingBlePermissionResult = null
        service.completeBlePermissionRequest(result.first, result.second)
    }

    override fun onDestroy() {
        if (bound) unbindService(connection)
        super.onDestroy()
    }

    private fun openCarLink(activity: Activity, service: ProjectionService) {
        carLifeSettingsLaunching = false
        // Xiaomi CarWith 的 ADB CarLife 通道会启动本机 CarLife 的七个监听端口。
        if (launchExplicit(activity, "com.miui.carlink", "com.miui.carlink.castfwk.usb.CarlifeAdbActivity")) {
            service.record("已启动小米 CarWith 的 CarLife 通道，正在等待手机端监听…")
            return
        }
        // 通道入口不可用时至少打开 CarWith 设置，用户可以在那里打开「连接与提示」。
        if (launchExplicit(activity, "com.miui.carlink", "com.carwith.launcher.settings.phone.UCarScreenSettingsActivity")) {
            service.record("已打开 CarWith 设置：请打开「连接与提示」，再点「CarLife连接」→「无线连接」→「开始连接」")
            return
        }
        if (launchExplicit(activity, "com.baidu.carlife.xiaomi", "com.baidu.carlife.CarlifeActivity")) {
            service.record("已打开百度 CarLife+，请点击无线连接并开始连接")
            return
        }
        val carPlus = "com.oplus.ocar"
        if (launchExplicit(activity, carPlus, "$carPlus.CarlifeActivity")) {
            service.record("已打开 Car+，请进入 CarLife 连接界面")
            return
        }
        if (launchExplicit(activity, "com.baidu.carlife", "com.baidu.carlife.CarlifeActivity")) {
            service.record("已打开百度 CarLife+，请点击无线连接并开始连接")
            return
        }
        for (pkg in listOf("com.baidu.carlife.xiaomi", "com.baidu.carlife", "com.oplus.ocar")) {
            val launcher = packageManager.getLaunchIntentForPackage(pkg)
            if (launcher != null && runCatching { activity.startActivity(launcher) }.isSuccess) {
                service.record(
                    if (pkg == "com.oplus.ocar") "已打开 Car+，请进入 CarLife 连接界面"
                    else "已打开百度 CarLife+，请点击无线连接并开始连接",
                )
                return
            }
        }
        val miAction = Intent("miui.intent.action.UCAR_CONNECT_SETTINGS")
        if (runCatching { activity.startActivity(miAction) }.isSuccess) {
            service.record("已打开 CarWith 设置，请打开「连接与提示」后重试")
            return
        }
        val miLauncher = packageManager.getLaunchIntentForPackage("com.miui.carlink")
        if (miLauncher != null && runCatching { activity.startActivity(miLauncher) }.isSuccess) {
            service.record("已打开 CarWith，请打开「连接与提示」后重试")
            return
        }
        val installed = listOf(
            "com.miui.carlink",
            "com.baidu.carlife.xiaomi",
            "com.baidu.carlife",
            "com.oplus.ocar",
        ).filter { pkg ->
            runCatching { packageManager.getPackageInfo(pkg, 0) }.isSuccess ||
                packageManager.getLaunchIntentForPackage(pkg) != null
        }
        if (installed.isEmpty()) {
            service.record(
                "未找到可启动的车联页：未安装 CarWith / 百度 CarLife+。" +
                    "鸿蒙/卓易通请安装独立版百度 CarLife+；小米 CarWith 依赖 MIUI 框架，通常无法运行",
            )
        } else {
            service.record(
                "已安装车联组件 ${installed.joinToString()}，但无法打开 CarLife 通道；" +
                    "请在系统控制中心打开 CarWith，进入「连接与提示」和「CarLife连接」后重试",
            )
        }
    }

    private fun launchExplicit(activity: Activity, packageName: String, className: String): Boolean =
        runCatching {
            activity.startActivity(Intent().setComponent(ComponentName(packageName, className)))
        }.isSuccess

    private fun handleCarLifeSettingsRequest(service: ProjectionService) {
        if (!resumed) return
        if (service.state.value.carLifeFallbackStage != CarLifeFallbackStage.NEED_SETTINGS) return
        if (!service.claimCarLifeSettingsRequest()) return
        val opened = launchExplicit(
            this,
            "com.miui.carlink",
            "com.carwith.launcher.settings.phone.UCarScreenSettingsActivity",
        )
        if (opened) {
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
        if (launchExplicit(this, "com.miui.carlink", "com.miui.carlink.castfwk.usb.CarlifeAdbActivity")) {
            service.record("已重新启动 CarLife 通道，等待手机端监听…")
        } else {
            service.giveUpCarLifeFallback()
            service.record("无法重新启动 CarLife 通道，请手动打开 CarWith 后重试")
        }
    }
}


private val Blue = UiColor(0xFF1575D4)
private val Indigo = UiColor(0xFF5759D4)
private val Orange = UiColor(0xFFAC5314)
private val Red = UiColor(0xFFBE3854)

@Composable
private fun Group(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (title != null) Text(title, Modifier.padding(horizontal = 12.dp),
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxWidth(), content = content)
        }
    }
}

@Composable
private fun Rule() = HorizontalDivider(Modifier.padding(start = 66.dp, end = 16.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .65f))

@Composable
private fun Setting(
    icon: ImageVector, accent: UiColor, label: String, detail: String? = null,
    enabled: Boolean = true, external: Boolean = false, trailing: (@Composable () -> Unit)? = null, onClick: (() -> Unit)? = null,
) {
    val action = if (onClick == null) Modifier else Modifier.clickable(enabled = enabled, onClick = onClick)
    Row(
        Modifier.fillMaxWidth().then(action).heightIn(min = 62.dp)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val tileColor = if (enabled) accent else accent.copy(alpha = .48f)
        Box(Modifier.size(36.dp).background(tileColor, RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, tint = UiColor.White, modifier = Modifier.size(22.dp))
        }
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
        if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (trailing != null) trailing()
        else if (onClick != null && enabled) Icon(
            if (external) ImageVector.vectorResource(R.drawable.ic_external_link)
            else Icons.AutoMirrored.Outlined.KeyboardArrowRight,
            contentDescription = null,
            tint = if (external) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}

private class PreviewView(context: Context, private val service: ProjectionService) :
    SurfaceView(context), SurfaceHolder.Callback {
    private var surface: android.view.Surface? = null
    private var dragging = false
    private var lastX = 0f
    private var lastY = 0f

    init {
        holder.addCallback(this)
        contentDescription = "CarLife 画面与触控区域"
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surface = holder.surface
        service.attachPreview(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        cancelTouch()
        surface?.let(service::detachPreview)
        surface = null
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = send(event, MotionEvent.ACTION_DOWN)
                if (dragging) parent.requestDisallowInterceptTouchEvent(true)
                return dragging
            }
            MotionEvent.ACTION_MOVE -> if (dragging) send(event, MotionEvent.ACTION_MOVE)
            MotionEvent.ACTION_UP -> {
                if (!dragging) return false
                send(event, MotionEvent.ACTION_UP)
                dragging = false
                parent.requestDisallowInterceptTouchEvent(false)
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelTouch()
                return true
            }
        }
        return dragging
    }

    override fun performClick(): Boolean = super.performClick()

    private fun send(event: MotionEvent, action: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        lastX = (event.x / width).coerceIn(0f, 1f)
        lastY = (event.y / height).coerceIn(0f, 1f)
        return service.touch(action, lastX, lastY)
    }

    private fun cancelTouch() {
        if (dragging) {
            service.touch(MotionEvent.ACTION_UP, lastX, lastY)
            parent?.requestDisallowInterceptTouchEvent(false)
            dragging = false
        }
    }
}
