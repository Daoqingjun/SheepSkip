package com.sheepskip.app.priv

import android.content.Context
import android.content.Intent
import android.provider.Settings

/** 与 Shizuku 相同的无线调试定位参数；厂商不支持时仍可进入开发者选项。 */
object WirelessDebuggingSettings {
    internal enum class NetworkRequest { READY, REQUESTED, OPEN_SETTINGS }
    internal enum class RecoveryAction { CONNECT, REQUEST_ENABLE, WAIT }

    internal fun restoreWhenOff(context: Context): Boolean = context
        .getSharedPreferences("adb_pairing", Context.MODE_PRIVATE).getBoolean("restore_wireless_when_off", false)

    internal fun setRestoreWhenOff(context: Context, enabled: Boolean) {
        context.getSharedPreferences("adb_pairing", Context.MODE_PRIVATE).edit()
            .putBoolean("restore_wireless_when_off", enabled).apply()
    }

    internal fun recoveryAction(enabled: Boolean, optedIn: Boolean, canWrite: Boolean, wifi: Boolean): RecoveryAction = when {
        enabled -> RecoveryAction.CONNECT
        optedIn && canWrite && wifi -> RecoveryAction.REQUEST_ENABLE
        else -> RecoveryAction.WAIT
    }

    internal fun prepareRecovery(context: Context, allowRequest: Boolean): RecoveryAction {
        if (!needsNetworkConfirmation(context)) return RecoveryAction.CONNECT
        if (!allowRequest) return RecoveryAction.WAIT
        val optedIn = restoreWhenOff(context)
        val canWrite = com.sheepskip.app.SkipService.canWriteSecure(context)
        val wifi = optedIn && canWrite && runCatching {
            val manager = context.getSystemService(android.net.ConnectivityManager::class.java)
            manager.allNetworks.any { network ->
                manager.getNetworkCapabilities(network)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
            }
        }.getOrDefault(false)
        return recoveryAction(false, optedIn, canWrite, wifi)
    }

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
