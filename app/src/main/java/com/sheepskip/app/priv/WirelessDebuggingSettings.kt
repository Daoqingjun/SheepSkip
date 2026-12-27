package com.sheepskip.app.priv

import android.content.Context
import android.content.Intent
import android.provider.Settings

/** 与 Shizuku 相同的无线调试定位参数；厂商不支持时仍可进入开发者选项。 */
object WirelessDebuggingSettings {
    internal enum class NetworkRequest { READY, REQUESTED, OPEN_SETTINGS }

    /** 只读当前系统开关，不持久化“已提示”或冒充系统的网络信任名单。 */
    internal fun needsNetworkConfirmation(context: Context): Boolean = runCatching {
        Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) != 1
    }.getOrDefault(true)

    /** 仅由用户主动配对触发；有 WSS 时让系统检查当前网络，绝不直接允许网络。 */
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
