package com.sheepskip.app.priv

import android.content.Context
import android.content.Intent
import android.provider.Settings

/** 与 Shizuku 相同的无线调试定位参数；厂商不支持时仍可进入开发者选项。 */
object WirelessDebuggingSettings {
    internal enum class NetworkRequest { READY, REQUESTED, OPEN_SETTINGS }
    internal enum class RecoveryAction { CONNECT, WAIT }

    internal fun recoveryAction(enabled: Boolean?) =
        if (enabled == true) RecoveryAction.CONNECT else RecoveryAction.WAIT

    // 无外部 Wi-Fi 时尚未验证端口发现，暂时关闭热点配对和启动入口。
    internal const val HOTSPOT_ENABLED = false

    internal fun offerHotspotEntry(sdk: Int, wifi: Boolean?) = sdk >= 33 && wifi == false

    internal fun wifiConnected(context: Context, lost: android.net.Network? = null): Boolean? {
        val manager = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return null
        return runCatching {
            @Suppress("DEPRECATION")
            val transports = manager.allNetworks.filter { it != lost }.map { network ->
                manager.getNetworkCapabilities(network)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
            }
            when {
                true in transports -> true
                null in transports -> null
                else -> false
            }
        }.getOrNull()
    }

    internal fun useStartupHotspot(sdk: Int, paired: Boolean, wifi: Boolean?, wireless: Boolean?, wss: Boolean) =
        // 无线调试开关不代表当前有 WLAN 或可用端口。仅需改写开关时检查 WSS。
        offerHotspotEntry(sdk, wifi) && paired && (wireless == true || (wireless == false && wss))

    internal fun prepareRecovery(context: Context) = recoveryAction(enabled(context))

    internal fun enabled(context: Context): Boolean? = runCatching {
        Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) == 1
    }.getOrNull()

    /** 只读当前系统开关，不持久化“已提示”或冒充系统的网络信任名单。 */
    internal fun needsNetworkConfirmation(context: Context): Boolean = enabled(context) != true

    /** 仅由本轮成功请求开启无线调试的流程调用。 */
    internal fun restoreOff(context: Context): Boolean = runCatching {
        Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 0) && enabled(context) == false
    }.getOrDefault(false)

    internal fun restoreOffAfterStartup(context: Context, main: android.os.Handler, done: (Boolean) -> Unit) {
        restoreOff(context)
        // 快速取消时，系统可能因迟到的端口回执把开关写回 1；收尾时只补关一次。
        main.postDelayed({ done(enabled(context) == false || restoreOff(context)) }, 600L)
    }

    /** 用户发起配对或已授权恢复时，请 Android 检查当前网络。 */
    internal fun requestNetworkConfirmation(context: Context): NetworkRequest = requestNetworkConfirmation(
        enabled = !needsNetworkConfirmation(context),
        canWrite = context.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") ==
            android.content.pm.PackageManager.PERMISSION_GRANTED,
        writeEnable = { Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 1) }
    )

    internal fun requestNetworkConfirmation(
        enabled: Boolean, canWrite: Boolean, writeEnable: () -> Boolean
    ): NetworkRequest {
        if (enabled) return NetworkRequest.READY
        if (!canWrite) return NetworkRequest.OPEN_SETTINGS
        // put 成功仅代表请求送达。未信任时系统弹框前就会回写 0，不据此判定取消。
        return if (runCatching(writeEnable).getOrDefault(false)) NetworkRequest.REQUESTED
        else NetworkRequest.OPEN_SETTINGS
    }

    fun intent(): Intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
        .putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)

    fun open(context: Context): Boolean {
        return try {
            context.startActivity(intent())
            true
        } catch (_: android.content.ActivityNotFoundException) {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.isSuccess
        } catch (_: SecurityException) {
            false
        }
    }
}
