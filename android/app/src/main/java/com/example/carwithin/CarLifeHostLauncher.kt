package com.example.carwithin

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

internal object CarLifeHostLauncher {
    private const val PKG_MIUI_CARLINK = "com.miui.carlink"
    private const val PKG_BAIDU_XIAOMI = "com.baidu.carlife.xiaomi"
    private const val PKG_BAIDU = "com.baidu.carlife"
    private const val PKG_OPPO_OCAR = "com.oplus.ocar"

    private const val ACTIVITY_CARWITH_ADB = "com.miui.carlink.castfwk.usb.CarlifeAdbActivity"
    private const val ACTIVITY_CARWITH_SETTINGS =
        "com.carwith.launcher.settings.phone.UCarScreenSettingsActivity"

    private val HOST_PACKAGES = listOf(
        PKG_MIUI_CARLINK,
        PKG_BAIDU_XIAOMI,
        PKG_BAIDU,
        PKG_OPPO_OCAR,
    )

    private val DIRECT_LAUNCH_CANDIDATES = listOf(
        Triple(PKG_MIUI_CARLINK, ACTIVITY_CARWITH_ADB, "已启动小米 CarWith 的 CarLife 通道，正在等待手机端监听…"),
        Triple(
            PKG_MIUI_CARLINK,
            ACTIVITY_CARWITH_SETTINGS,
            "已打开 CarWith 设置：请打开「连接与提示」，再点「CarLife连接」→「无线连接」→「开始连接」",
        ),
        Triple(PKG_BAIDU_XIAOMI, "com.baidu.carlife.CarlifeActivity", "已打开百度 CarLife+，请点击无线连接并开始连接"),
        Triple(PKG_OPPO_OCAR, "$PKG_OPPO_OCAR.CarlifeActivity", "已打开 Car+，请进入 CarLife 连接界面"),
        Triple(PKG_BAIDU, "com.baidu.carlife.CarlifeActivity", "已打开百度 CarLife+，请点击无线连接并开始连接"),
    )

    fun installedHosts(context: Context): List<String> {
        val pm = context.packageManager
        return HOST_PACKAGES.filter { isPackageInstalled(pm, it) }
    }

    fun hostHint(context: Context): String {
        val hosts = installedHosts(context)
        val harmony = isHarmonyCompatibilityEnvironment()
        if (hosts.isEmpty()) {
            return if (harmony) {
                "未检测到 CarWith / 百度 CarLife+。鸿蒙 + 卓易通无法运行依赖 MIUI 的小米 CarWith，" +
                    "请在卓易通内安装独立版百度 CarLife+ 后重试"
            } else {
                "未检测到 CarWith / 百度 CarLife+，请先安装车联组件后重试"
            }
        }
        if (harmony && hosts.none { it == PKG_BAIDU || it == PKG_BAIDU_XIAOMI }) {
            return "当前是鸿蒙/卓易通环境，小米 CarWith 依赖 MIUI 框架，通常无法启动；请改用独立版百度 CarLife+"
        }
        return ""
    }

    fun launchCarWithAdbChannel(activity: Activity): Boolean =
        launchExplicit(activity, PKG_MIUI_CARLINK, ACTIVITY_CARWITH_ADB)

    fun openCarWithSettings(activity: Activity): Boolean =
        launchExplicit(activity, PKG_MIUI_CARLINK, ACTIVITY_CARWITH_SETTINGS)

    fun openCarLink(activity: Activity, record: (String) -> Unit) {
        for ((pkg, cls, message) in DIRECT_LAUNCH_CANDIDATES) {
            if (launchExplicit(activity, pkg, cls)) {
                record(message)
                return
            }
        }
        for (pkg in listOf(PKG_BAIDU_XIAOMI, PKG_BAIDU, PKG_OPPO_OCAR)) {
            if (launchPackage(activity, pkg)) {
                record(
                    if (pkg == PKG_OPPO_OCAR) "已打开 Car+，请进入 CarLife 连接界面"
                    else "已打开百度 CarLife+，请点击无线连接并开始连接",
                )
                return
            }
        }
        val miAction = Intent("miui.intent.action.UCAR_CONNECT_SETTINGS")
        if (runCatching { activity.startActivity(miAction) }.isSuccess) {
            record("已打开 CarWith 设置，请打开「连接与提示」后重试")
            return
        }
        if (launchPackage(activity, PKG_MIUI_CARLINK)) {
            record("已打开 CarWith，请打开「连接与提示」后重试")
            return
        }
        val installed = installedHosts(activity)
        if (installed.isEmpty()) {
            record(
                "未找到可启动的车联页：未安装 CarWith / 百度 CarLife+。" +
                    "鸿蒙/卓易通请安装独立版百度 CarLife+；小米 CarWith 依赖 MIUI 框架，通常无法运行",
            )
        } else {
            record(
                "已安装车联组件 ${installed.joinToString()}，但无法打开 CarLife 通道；" +
                    "请在系统控制中心打开 CarWith，进入「连接与提示」和「CarLife连接」后重试",
            )
        }
    }

    private fun launchExplicit(activity: Activity, packageName: String, className: String): Boolean =
        runCatching {
            activity.startActivity(Intent().setComponent(ComponentName(packageName, className)))
        }.isSuccess

    private fun launchPackage(activity: Activity, packageName: String): Boolean =
        activity.packageManager.getLaunchIntentForPackage(packageName)
            ?.let { runCatching { activity.startActivity(it) }.isSuccess } == true

    private fun isPackageInstalled(pm: PackageManager, packageName: String): Boolean =
        runCatching { pm.getPackageInfo(packageName, 0) }.isSuccess ||
            pm.getLaunchIntentForPackage(packageName) != null

    private fun isHarmonyCompatibilityEnvironment(): Boolean {
        val identity = listOf(Build.BRAND, Build.MANUFACTURER, Build.MODEL, Build.DEVICE)
            .joinToString(" ")
            .lowercase()
        return identity.contains("huawei") ||
            identity.contains("harmony") ||
            identity.contains("hongmeng")
    }
}
