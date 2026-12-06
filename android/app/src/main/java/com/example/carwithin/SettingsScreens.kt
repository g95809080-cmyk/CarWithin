package com.example.carwithin

import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException

internal data class SupportQr(val title: String, val image: Int, val note: String, val url: String?)
internal data class UpdateResult(val title: String, val message: String, val update: AndroidUpdates.Update? = null, val url: String? = null)

@Composable
internal fun SettingsPage(
    service: ProjectionService?,
    state: ProjectionState,
    idle: Boolean,
    automatic: Boolean,
    onShowOutput: () -> Unit,
    onToggleAutomatic: (Boolean) -> Unit,
    onOpenSupport: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenAbout: () -> Unit,
) {
    Group("连接与画面") {
        Setting(Icons.Outlined.Share, Blue, "当前输出", state.model.title, onClick = onShowOutput)
        Rule()
        ScaleModeSetting(state.scale) { mode -> service?.selectScale(mode) }
        if (state.model.isEasyConn) {
            Rule()
            DropdownSetting(
                Icons.Outlined.Settings, Blue, "CarLife 画布尺寸", state.canvasPreset.title,
                CarLifeCanvasPreset.entries, { it.title }, enabled = !state.carLifeRunning,
                onSelect = { service?.selectCanvasPreset(it) },
            )
        }
        Rule()
        DropdownSetting(
            ImageVector.vectorResource(R.drawable.ic_frame_speed), Indigo, "画面帧率", "${state.fps} FPS",
            listOf(20, 25, 30), { "$it FPS" }, enabled = idle,
            onSelect = { service?.selectFps(it) },
        )
        Text(
            "画面填充模式可在投屏过程中实时切换；CarLife 画布尺寸在重新启动 CarLife 后生效。",
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Group("更新") {
        Setting(Icons.Outlined.Refresh, Blue, "自动检查更新", trailing = {
            Switch(automatic, onCheckedChange = onToggleAutomatic)
        })
    }
    Group("支持") {
        Setting(Icons.Outlined.FavoriteBorder, Red, "关注与支持", "野性生长实验室", onClick = onOpenSupport)
        Rule()
        Setting(Icons.Outlined.Build, Indigo, "诊断与实验", onClick = onOpenDiagnostics)
        Rule()
        Setting(Icons.Outlined.Info, Blue, "关于", BuildConfig.VERSION_NAME, onClick = onOpenAbout)
    }
}

@Composable
internal fun AboutPage(
    checking: Boolean,
    onOpenUrl: (String) -> Unit,
    onShowLicenses: () -> Unit,
    onCheckUpdates: () -> Unit,
    onOpenHistory: () -> Unit,
) {
    Group {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Image(
                    painterResource(R.drawable.carwithin_ios_icon),
                    null,
                    Modifier.size(60.dp).clip(RoundedCornerShape(16.dp)),
                )
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("CarWithin", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text(
                        "Android ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）· VRX150 适配",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .65f))
            Text("在安卓手机上运行本机 CarLife，并把画面投送到兼容仪表。", style = MaterialTheme.typography.bodyMedium)
        }
    }
    Group("项目") {
        Setting(Icons.Outlined.Share, Indigo, "GitHub 项目", external = true) { onOpenUrl(AndroidUpdates.REPO) }
        Rule()
        Setting(Icons.Outlined.Info, Indigo, "第三方许可", onClick = onShowLicenses)
    }
    Group("更新") {
        Setting(Icons.Outlined.Refresh, Blue, "检查更新", if (checking) "正在检查" else null, enabled = !checking, onClick = onCheckUpdates)
        Rule()
        Setting(Icons.Outlined.DateRange, Indigo, "版本记录", onClick = onOpenHistory)
    }
    Text(
        "Copyright © 2026 野性生长实验室",
        Modifier.padding(horizontal = 8.dp),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun HistoryPage(
    onShowRelease: (AndroidUpdates.Release) -> Unit,
    onOpenReleases: () -> Unit,
) {
    var items by remember { mutableStateOf<List<AndroidUpdates.Release>?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        try {
            items = AndroidUpdates.history()
        } catch (cancelled: CancellationException) {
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
                Setting(Icons.Outlined.DateRange, Blue, release.name) { onShowRelease(release) }
            }
        }
        Rule()
        Setting(Icons.Outlined.Share, Indigo, "在 GitHub 查看", external = true, onClick = onOpenReleases)
    }
}

@Composable
internal fun SupportPage(
    onCopyText: (String, String) -> Unit,
    onOpenUrl: (String) -> Unit,
    onShowQr: (SupportQr) -> Unit,
) {
    Group("关注") {
        Setting(Icons.Outlined.Info, Blue, "微信公众号", "野性生长实验室") {
            onCopyText("野性生长实验室", "公众号名称")
        }
        Rule()
        Setting(Icons.Outlined.FavoriteBorder, Red, "小红书", "952762990", external = true) {
            onOpenUrl("http://xhslink.com/m/5LCFi3p9du6")
        }
        Rule()
        Setting(Icons.Outlined.Search, Indigo, "小红书二维码", "点击查看") {
            onShowQr(SupportQr("小红书二维码", R.drawable.support_xiaohongshu, "使用小红书扫一扫关注 952762990。", "http://xhslink.com/m/5LCFi3p9du6"))
        }
    }
    Group("赞赏") {
        Setting(ImageVector.vectorResource(R.drawable.ic_support_coffee), Orange, "微信赞赏码", "点击查看") {
            onShowQr(SupportQr("微信赞赏码", R.drawable.support_wechat, "使用微信扫一扫。赞赏完全自愿，不影响使用与更新。", null))
        }
        Rule()
        Setting(Icons.Outlined.Share, Blue, "支付宝收款码", "点击查看") {
            onShowQr(SupportQr("支付宝收款码", R.drawable.support_alipay, "使用支付宝扫一扫，或点下方按钮打开收款页。赞赏完全自愿。", "https://qr.alipay.com/2m616530twvmfgpjdqdvr3b"))
        }
    }
    Text(
        "关注公众号「野性生长实验室」或小红书 952762990，获取后续适配与更新。",
        Modifier.padding(horizontal = 8.dp),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun DiagnosticsPage(
    service: ProjectionService?,
    state: ProjectionState,
    onStartCarLifeOnly: (ProjectionService) -> Unit,
    onCopyLogs: (List<String>) -> Unit,
) {
    Group("CarLife") {
        Setting(Icons.AutoMirrored.Outlined.ArrowForward, Blue, "仅连接 CarLife", enabled = !state.carLifeRunning && service != null) {
            service?.let(onStartCarLifeOnly)
        }
        Rule()
        Setting(
            Icons.Outlined.Share, Indigo, "复制全部连接日志",
            enabled = state.logs.isNotEmpty() || state.performanceLogs.isNotEmpty(),
        ) {
            val samples = state.performanceLogs
            onCopyLogs(if (samples.isEmpty()) state.logs else state.logs + listOf("", "投屏性能") + samples)
        }
    }
    Group("连接日志") {
        if (state.logs.isEmpty()) {
            Text("暂无日志", Modifier.padding(16.dp))
        } else {
            state.logs.forEach {
                Text(it, Modifier.padding(horizontal = 16.dp, vertical = 7.dp), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    if (state.performanceLogs.isNotEmpty()) {
        Group("投屏性能") {
            state.performanceLogs.forEach {
                Text(it, Modifier.padding(horizontal = 16.dp, vertical = 7.dp), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
internal fun UpdateResultDialog(
    detail: UpdateResult,
    onDismiss: () -> Unit,
    onOpenUrl: (String) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(detail.title) },
        text = {
            Column(
                Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                detail.update?.let { Text("Android ${it.version}（${it.build}）", fontWeight = FontWeight.Bold) }
                Text(detail.message)
            }
        },
        confirmButton = {
            val update = detail.update
            when {
                update != null && update.build > BuildConfig.VERSION_CODE && update.minSdk <= Build.VERSION.SDK_INT ->
                    TextButton(onClick = { onDismiss(); onOpenUrl(update.download) }) { Text("下载 APK") }
                update != null -> TextButton(onClick = { onDismiss(); onOpenUrl(update.release.url) }) { Text("发布详情") }
                detail.url != null -> TextButton(onClick = { onDismiss(); onOpenUrl(detail.url) }) { Text("打开链接") }
                else -> TextButton(onClick = onDismiss) { Text("完成") }
            }
        },
        dismissButton = if (detail.update != null || detail.url != null) {
            { TextButton(onClick = onDismiss) { Text("关闭") } }
        } else null,
    )
}

@Composable
internal fun SupportQrDialog(
    qr: SupportQr,
    onDismiss: () -> Unit,
    onOpenUrl: (String) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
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
                Text(qr.note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            val url = qr.url
            if (url != null) {
                TextButton(onClick = { onDismiss(); onOpenUrl(url) }) { Text("打开链接") }
            } else {
                TextButton(onClick = onDismiss) { Text("完成") }
            }
        },
        dismissButton = if (qr.url != null) {
            { TextButton(onClick = onDismiss) { Text("关闭") } }
        } else null,
    )
}
