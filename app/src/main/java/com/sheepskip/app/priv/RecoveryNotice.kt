package com.sheepskip.app.priv

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.sheepskip.app.MainActivity
import com.sheepskip.app.R

internal class LocalRecoveryBudget {
    var failures = 0
        private set
    val exhausted get() = failures >= 3
    fun reset() { failures = 0 }
    fun failed(): Long? {
        if (exhausted) return null
        return when (++failures) { 1 -> 3_000L; 2 -> 6_000L; else -> null }
    }
}

class RecoveryRetryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        PrivilegeService.retryFromNotice(context.applicationContext, intent.action == RecoveryNotice.START_ADB)
    }
}

internal object RecoveryNotice {
    private const val ID = 20301
    private const val CHANNEL = "privilege_recovery"
    fun clear(context: Context) {
        pending = false
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(ID) }
    }
    const val START_ADB = "com.sheepskip.app.action.MANUAL_ADB_START"
    private var attempt = 0L
    private var pending = false
    fun starting(context: Context, automation: Boolean) {
        val token = ++attempt
        pending = true
        show(context, automation, starting = true)
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            if (token == attempt && pending) {
                if (AutomationRuntime.active || (!automation && PrivilegeService.running)) clear(context)
                else show(context, automation, failure = "尚未确认启动成功，请打开羊跳跳查看服务状态。")
            }
        }, 60_000L)
    }
    fun busy() = pending
    fun show(context: Context, automation: Boolean, starting: Boolean = false, failure: String? = null) {
        if (!starting) pending = false
        if (PrivilegeService.stoppedByUser || AutomationRuntime.active) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "服务恢复提醒", NotificationManager.IMPORTANCE_HIGH))
            if (!manager.areNotificationsEnabled() || (Build.VERSION.SDK_INT >= 26 &&
                manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE)) {
                PrivilegeService.log("自动恢复失败，通知已关闭，请手动启动服务")
                return
            }
            val open = PendingIntent.getActivity(context, ID, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            if (starting) {
                manager.notify(ID, NotificationCompat.Builder(context, CHANNEL)
                    .setSmallIcon(R.drawable.ic_sheep_notification).setContentTitle("羊跳跳正在启动服务")
                    .setContentText("正在连接，请留意系统的网络确认提示。")
                    .setProgress(0, 0, true).setOngoing(true).setTimeoutAfter(65_000L)
                    .setOnlyAlertOnce(true).setSilent(true).setContentIntent(open).build())
                return
            }
            val settings = Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            val guide = !automation && Build.VERSION.SDK_INT >= 30 &&
                PrivilegeService.hasAdbRecoveryIntent(context) && !Privilege.shizukuReady() &&
                WirelessDebuggingSettings.enabled(context) == false && settings.resolveActivity(context.packageManager) != null
            val retry = PendingIntent.getBroadcast(context, ID, Intent(context, RecoveryRetryReceiver::class.java).apply {
                if (guide) action = START_ADB
            }, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT)
            val message = (failure ?: "3 次恢复未成功。") + if (guide)
                " 点启动将尝试临时开启无线调试，完成后尝试关回。" else " 点启动重试，或打开羊跳跳查看详情。"
            manager.notify(ID, NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_sheep_notification)
                .setContentTitle(if (automation) "羊跳跳自动化已停止" else "羊跳跳特权服务已停止")
                .setContentText(message).setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .apply {
                    if (guide) addAction(R.drawable.ic_sheep_notification, "开发者选项",
                        PendingIntent.getActivity(context, ID + 1, settings, PendingIntent.FLAG_IMMUTABLE))
                }
                .setContentIntent(open).setAutoCancel(true).setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .addAction(R.drawable.ic_sheep_notification, if (guide) "临时开无线调试并启动" else "启动", retry).build())
        }.onFailure { PrivilegeService.log("服务恢复通知发送失败：${it.javaClass.simpleName}") }
    }
}
