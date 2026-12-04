package com.example.carwithin

import android.content.ClipboardManager
import android.net.wifi.p2p.WifiP2pDevice
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp

@Composable
internal fun OutputPage(
    service: ProjectionService,
    state: ProjectionState,
    onLaunchQrScan: () -> Unit,
    onHandleQrText: (String, Boolean) -> Unit,
    onConnectEasyConn: (ProjectionService, EasyConnQrParser.LinkMode) -> Unit,
    onScan: () -> Unit,
    onInspectActiveP2p: (ProjectionService, (P2pController.GroupInfo) -> Unit) -> Unit,
) {
    val context = LocalContext.current
    var showPasteDialog by remember { mutableStateOf(false) }
    var pasteInput by remember { mutableStateOf("") }
    var adoptInfo by remember { mutableStateOf<P2pController.GroupInfo?>(null) }

    val qr = state.qr
    var ssidInput by remember { mutableStateOf(qr.ssid) }
    var pwdInput by remember { mutableStateOf(qr.password) }
    var macInput by remember { mutableStateOf(qr.mac) }
    var modelIdInput by remember { mutableStateOf(qr.modelId) }
    var linkModeInput by remember { mutableStateOf(qr.linkMode) }

    LaunchedEffect(qr.ssid, qr.password, qr.mac, qr.modelId, qr.linkMode) {
        ssidInput = qr.ssid
        pwdInput = qr.password
        macInput = qr.mac
        modelIdInput = qr.modelId
        linkModeInput = qr.linkMode
    }

    if (showPasteDialog) {
        AlertDialog(
            onDismissRequest = { showPasteDialog = false },
            title = { Text("粘贴仪表二维码内容") },
            text = {
                OutlinedTextField(
                    pasteInput, { pasteInput = it },
                    label = { Text("http://www.carbit.com.cn/...") },
                    minLines = 3, maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val text = pasteInput
                    showPasteDialog = false
                    onHandleQrText(text, false)
                }) { Text("提取并填入") }
            },
            dismissButton = { TextButton(onClick = { showPasteDialog = false }) { Text("取消") } },
        )
    }

    adoptInfo?.let { pending ->
        AlertDialog(
            onDismissRequest = { adoptInfo = null },
            title = { Text("接管当前 WLAN 直连？") },
            text = { Text("当前组主：${pending.name()} (${pending.address()})\n请确认这是这台仪表，再接管。") },
            confirmButton = {
                TextButton(onClick = { adoptInfo = null; service.adoptActiveP2p(pending) }) { Text("确认接管") }
            },
            dismissButton = { TextButton(onClick = { adoptInfo = null }) { Text("取消") } },
        )
    }

    if (state.model.isEasyConn) {
        Group("扫码配对（自动提取密码与 ID）") {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onLaunchQrScan, Modifier.weight(1f).heightIn(min = 44.dp), shape = RoundedCornerShape(10.dp)) {
                        Text("扫仪表二维码")
                    }
                    OutlinedButton(
                        onClick = {
                            val cm = context.getSystemService(ClipboardManager::class.java)
                            pasteInput = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                            showPasteDialog = true
                        },
                        modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                        shape = RoundedCornerShape(10.dp),
                    ) { Text("粘贴二维码") }
                }
                OutlinedTextField(ssidInput, { ssidInput = it }, Modifier.fillMaxWidth(), label = { Text("Wi-Fi / 直连名称 (SSID)") }, singleLine = true)
                OutlinedTextField(pwdInput, { pwdInput = it }, Modifier.fillMaxWidth(), label = { Text("Wi-Fi 密码 (pwd)") }, singleLine = true)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(modelIdInput, { modelIdInput = it }, Modifier.weight(1f), label = { Text("型号 ID (modelid)") }, singleLine = true)
                    OutlinedTextField(macInput, { macInput = it }, Modifier.weight(1.3f), label = { Text("WLAN 直连 MAC") }, singleLine = true)
                }
                if (qr.bleAddress.isNotBlank()) {
                    Text(
                        "蓝牙配网地址：${qr.bleAddress}（只用于蓝牙握手，不作为 WLAN 直连 MAC）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val isDirect = linkModeInput == EasyConnQrParser.LinkMode.WIFI_DIRECT
                    val bleOnly = qr.needsPeerScan && ssidInput.isBlank()
                    SelectableModeButton(isDirect, "WLAN 直连", { linkModeInput = EasyConnQrParser.LinkMode.WIFI_DIRECT }, Modifier.weight(1f))
                    SelectableModeButton(!isDirect, "车机热点", { linkModeInput = EasyConnQrParser.LinkMode.WIFI_AP }, Modifier.weight(1f), enabled = !bleOnly)
                }
                Button(
                    onClick = {
                        service.saveQrConfig(ssidInput, pwdInput, macInput, modelIdInput, linkModeInput)
                        if (qr.needsPeerScan && ssidInput.isBlank() && qr.bleAddress.isBlank()) {
                            service.record("二维码缺少蓝牙地址，请重新扫码")
                            onScan()
                        } else {
                            onConnectEasyConn(service, linkModeInput)
                        }
                    },
                    enabled = !state.connected && !state.connecting &&
                        (ssidInput.isNotBlank() || qr.needsPeerScan),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(
                        when {
                            state.connected -> "仪表已连接"
                            state.connecting -> "正在连接…"
                            qr.needsPeerScan && ssidInput.isBlank() -> "蓝牙连接仪表"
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
        DropdownSetting(
            Icons.Outlined.Share, Indigo, "当前输出", state.model.title,
            InstrumentModel.entries, { it.title },
            enabled = !state.connected && !state.connecting,
            onSelect = service::selectModel,
        )
        Rule()
        Setting(Icons.Outlined.CheckCircle, Blue, state.connection)
        if (!state.connected && !state.connecting) {
            Rule()
            Setting(Icons.Outlined.Search, Blue, "扫描 P2P 仪表", onClick = onScan)
            if (state.model.isEasyConn) {
                Rule()
                Setting(Icons.Outlined.Refresh, Indigo, "接管当前已连 WLAN 直连") {
                    onInspectActiveP2p(service) { adoptInfo = it }
                }
                Rule()
                Setting(Icons.Outlined.Refresh, Orange, "接管当前已连系统 Wi-Fi", onClick = service::adoptCurrentWifi)
            }
            state.peers.filter { state.model.matches(it.deviceName) }
                .sortedWith(
                    compareByDescending<WifiP2pDevice> {
                        val n = it.deviceName.orEmpty()
                        (qr.ssid.isNotBlank() && n.contains(qr.ssid, ignoreCase = true)) ||
                            n.startsWith("QJ", ignoreCase = true) || n.startsWith("DIRECT-")
                    }.thenBy { it.deviceName.orEmpty() },
                ).forEach { device ->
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
        ScaleModeSetting(state.scale, service::selectScale)
        Rule()
        if (state.outputRunning) {
            Setting(ImageVector.vectorResource(R.drawable.ic_stop_screen), Red, "停止仪表投屏") { service.pauseOutput() }
        } else {
            Setting(Icons.Outlined.PlayArrow, Blue, "投送 CarLife", enabled = state.connected && state.carLifeRunning) {
                service.startOutput(false)
            }
            Rule()
            Setting(ImageVector.vectorResource(R.drawable.ic_test_grid), Orange, "动态测试图", enabled = state.connected) {
                service.startOutput(true)
            }
        }
    }
    Text(
        "让仪表进入投屏模式，再扫描并选择对应设备。",
        Modifier.padding(horizontal = 8.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )
}
