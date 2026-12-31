package com.sheepskip.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import android.content.pm.ServiceInfo
import com.sheepskip.app.data.RunLog
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect

private val notificationCountKeys = setOf("today_count", "week_count", "month_count", "total_count",
    "stat_date", "stat_week", "stat_month", "week_partial")

/** Counts refresh the text, not the installed-app list. Called on the service main lane. */
internal fun refreshNotificationForPreference(key: String?, invalidateApps: () -> Unit, refresh: () -> Unit) {
    if (key !in notificationCountKeys) invalidateApps()
    refresh()
}

internal fun shouldRestoreNotification(current: Boolean, wanted: Boolean, stopped: Boolean,
                                       allowed: Boolean, dismissed: Boolean, present: Boolean): Boolean =
    current && wanted && !stopped && allowed && (dismissed || !present)

/** User-visible background work; FGS is not immortal or necessarily above an a11y binding. */
class KeepAliveService : Service() {
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private var serviceAttempt: ForegroundStartState.Attempt? = null
    private lateinit var settings: com.sheepskip.app.data.Settings
    private var refreshQueued = false
    private var lastStatsText = ""
    private var receiverRegistered = false
    private val statsScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    private var installedPackages: Set<String>? = null
    private var enabledApps: Int? = null
    private var appCountDirty = true
    private var countingApps = false
    private var statsGeneration = 0L
    private lateinit var preferences: android.content.SharedPreferences
    private val preferencesListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        main.post { refreshNotificationForPreference(key, { appCountDirty = true }, ::queueStats) }
    }
    private val updateStats = Runnable {
        refreshQueued = false
        if (!running || instance !== this) return@Runnable
        if (countingApps) { publishStats(); return@Runnable }
        val ticket = ++statsGeneration
        if (appCountDirty && com.sheepskip.app.data.AppState.rulesLoaded.value) {
            countingApps = true
            appCountDirty = false
            val cached = installedPackages
            statsScope.launch {
                val result = runCatching {
                    val packages = cached ?: run {
                        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                        (packageManager.getInstalledApplications(0).map { it.packageName } +
                            packageManager.queryIntentActivities(launcher, 0).map { it.activityInfo.packageName }).toSet()
                    }
                    packages to packages.count { settings.isAppSwitchOn(it) }
                }
                main.post {
                    if (instance === this@KeepAliveService && running && ticket == statsGeneration) {
                        countingApps = false
                        result.onSuccess { (packages, count) ->
                            if (!appCountDirty) { installedPackages = packages; enabledApps = count }
                        }.onFailure { appCountDirty = true; RunLog.w("FGS app count failed: ${it.javaClass.simpleName}") }
                        publishStats()
                        if (result.isSuccess && appCountDirty) queueStats()
                    }
                }
            }
        } else publishStats()
    }
    private val dismissalAction get() = "$packageName.KEEPALIVE_DISMISSED"
    private var dismissalRegistered = false
    private val dismissalReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != dismissalAction) return
            main.removeCallbacks(repostDismissed)
            main.postDelayed(repostDismissed, 350L)
        }
    }
    private val repostDismissed = Runnable { checkNotification(dismissed = true) }

    // A dismissed foreground notification does not imply a stopped service. Never start one here.
    private fun checkNotification(dismissed: Boolean) {
        val attempt = serviceAttempt ?: return
        if (!running || instance !== this || !starts.isActive(attempt)) return
        statsScope.launch {
            val nm = getSystemService(NotificationManager::class.java)
            val allowed = runCatching {
                nm.areNotificationsEnabled() &&
                    (Build.VERSION.SDK_INT < 26 || nm.getNotificationChannel(CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE)
            }.getOrDefault(false)
            val present = !dismissed && allowed && runCatching {
                nm.activeNotifications.any { it.id == NOTIFY_ID && it.tag == null }
            }.getOrDefault(false)
            main.post {
                val current = instance === this@KeepAliveService && running && starts.isActive(attempt)
                if (!current) return@post
                val wanted = preferences.getBoolean("foreground_service", false) ||
                    com.sheepskip.app.priv.AutomationRuntime.isSelected(this@KeepAliveService) ||
                    com.sheepskip.app.priv.ScopedServiceController.needsForeground(this@KeepAliveService)
                if (shouldRestoreNotification(current, wanted, A11yRestore.isExplicitOff(this@KeepAliveService),
                        allowed, dismissed, present)) {
                    lastStatsText = ""
                    publishStats()
                }
            }
        }
    }

    private val dateReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action in setOf(Intent.ACTION_PACKAGE_ADDED, Intent.ACTION_PACKAGE_REMOVED, Intent.ACTION_PACKAGE_CHANGED)) {
                installedPackages = null
                appCountDirty = true
            }
            queueStats()
        }
    }
    private fun statsText(): String = "今日跳过 ${settings.periodCounts(System.currentTimeMillis()).today} 次 · " +
        (enabledApps?.let { "已启用 $it 个应用" } ?: "应用统计中")
    private fun publishStats() {
        val text = statsText()
        if (text != lastStatsText) runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIFY_ID, buildNotification(text))
            lastStatsText = text
        }.onFailure { RunLog.w("FGS stats update failed: ${it.javaClass.simpleName}") }
    }
    private fun queueStats() {
        if (!refreshQueued) { refreshQueued = true; main.postDelayed(updateStats, 1_500L) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        settings = com.sheepskip.app.data.Settings(this)
        preferences = getSharedPreferences("sheepskip_settings", MODE_PRIVATE)
        preferences.registerOnSharedPreferenceChangeListener(preferencesListener)
        statsScope.launch {
            kotlinx.coroutines.flow.combine(
                com.sheepskip.app.data.AppState.rulesLoaded,
                com.sheepskip.app.data.AppState.ruleInventory,
                com.sheepskip.app.data.AppState.learnedRules,
                com.sheepskip.app.data.AppState.userRules
            ) { _, _, _, _ -> Unit }.collect {
                main.post { appCountDirty = true; queueStats() }
            }
        }
        instance = this
        runCatching {
            ContextCompat.registerReceiver(this, dismissalReceiver, android.content.IntentFilter(dismissalAction),
                ContextCompat.RECEIVER_NOT_EXPORTED)
            dismissalRegistered = true
        }.onFailure { RunLog.w("FGS dismissal receiver failed: ${it.javaClass.simpleName}") }
        val filter = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED); addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(dateReceiver, filter, RECEIVER_EXPORTED)
            else registerReceiver(dateReceiver, filter)
            receiverRegistered = true
        }.onFailure { KeepAliveDiagnostics.record(this, "fgs_date_receiver_failed", result = it.javaClass.simpleName) }
        val packages = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED); addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED); addDataScheme("package")
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(dateReceiver, packages, RECEIVER_EXPORTED)
            else registerReceiver(dateReceiver, packages)
            receiverRegistered = true
        }.onFailure { KeepAliveDiagnostics.record(this, "fgs_package_receiver_failed", result = it.javaClass.simpleName) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val requested = intent?.getLongExtra(ATTEMPT_ID, 0L) ?: 0L
        val attempt = starts.forService(requested)
        if (attempt == null || !starts.isActive(attempt)) {
            // An old/cancelled launch must not stop a newer foreground instance.
            if (!starts.hasActiveAttempt) stopSelf(startId)
            return START_NOT_STICKY
        }
        serviceAttempt = attempt
        try {
            createChannel()
            lastStatsText = statsText()
            ServiceCompat.startForeground(this, NOTIFY_ID, buildNotification(lastStatsText),
                if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
        } catch (error: Exception) {
            failForeground(this, attempt, error, "promote")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val preparing = com.sheepskip.app.priv.AutomationRuntime.preparingForeground
        if (A11yRestore.isExplicitOff(this) && !preparing) {
            starts.stop(attempt)
            stopSelf(); return START_NOT_STICKY
        }
        // A privileged recovery entry must still reconcile when persistent notification is off.
        if (!preparing) A11yRestore.checkEvent(this, "foreground_service")
        if (!getSharedPreferences("sheepskip_settings", MODE_PRIVATE)
                .getBoolean("foreground_service", false) && !com.sheepskip.app.priv.AutomationRuntime.isSelected(this) &&
                !com.sheepskip.app.priv.ScopedServiceController.needsForeground(this) && !preparing) {
            starts.stop(attempt)
            stopSelf(); return START_NOT_STICKY
        }
        if (!starts.succeed(attempt)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        queueStats()
        KeepAliveRuntime.syncGuard()
        KeepAliveDiagnostics.record(this, "fgs_started")
        RunLog.i("FGS keepalive foreground")
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // The OS-owned one-shot job can outlive both this process and :guard. An OEM
        // may kill us without this callback; process-start recovery is the second entry.
        A11yRestore.recordTaskRemoved(this)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        main.removeCallbacks(updateStats)
        main.removeCallbacks(repostDismissed)
        if (dismissalRegistered) runCatching { unregisterReceiver(dismissalReceiver) }
        statsGeneration++
        statsScope.cancel()
        preferences.unregisterOnSharedPreferenceChangeListener(preferencesListener)
        if (receiverRegistered) runCatching { unregisterReceiver(dateReceiver) }
        receiverRegistered = false
        if (instance === this) {
            instance = null
            serviceAttempt?.let { starts.stop(it) }
        }
        KeepAliveDiagnostics.record(this, "fgs_destroyed")
        RunLog.i("FGS keepalive destroyed")
        super.onDestroy()
    }

    private fun buildNotification(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sheep_notification)
            .setContentTitle("羊跳跳正在守护")
            .setContentText(text)
            .setContentIntent(PendingIntent.getActivity(
                this, NOTIFY_ID, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE
            ))
            .setDeleteIntent(PendingIntent.getBroadcast(
                this, NOTIFY_ID, Intent(dismissalAction).setPackage(packageName), PendingIntent.FLAG_IMMUTABLE
            ))
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setOngoing(true)
            .setSilent(true)
            // LOW satisfies FGS notification guidance; silent is independent of process priority.
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // Existing channels retain user choices; never delete/recreate them to force importance.
        val existing = nm.getNotificationChannel(CHANNEL_ID)
        if (existing != null) {
            KeepAliveDiagnostics.record(this, "fgs_channel", result = "existing_importance=${existing.importance}")
            return
        }
        val ch = NotificationChannel(
            CHANNEL_ID,
            "后台守护",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "保持羊跳跳在后台运行，避免被系统清理"
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(ch)
    }

    companion object {
        @Volatile private var instance: KeepAliveService? = null
        fun refreshStats() { instance?.let { service -> service.main.post { service.queueStats() } } }
        fun onAccessibilityBound(context: Context) {
            lifecycle.post {
                if (SkipService.instance != null && !com.sheepskip.app.priv.AutomationRuntime.isSelected(context) &&
                    context.getSharedPreferences("sheepskip_settings", Context.MODE_PRIVATE).getBoolean("foreground_service", false) &&
                    !A11yRestore.isExplicitOff(context)) sync(context, true)
            }
        }
        private val starts = ForegroundStartState()
        private val lifecycle = android.os.Handler(android.os.Looper.getMainLooper())
        private const val ATTEMPT_ID = "foreground_start_attempt"
        val running: Boolean get() = starts.running
        internal val failureMessage: String? get() = starts.failure?.let {
            "${it.message}; ${it.cause?.javaClass?.simpleName}: ${it.cause?.message.orEmpty()}"
        }
        internal fun causedStartFailure(error: Throwable): Boolean = ForegroundStartException.caused(error)
        private fun failForeground(context: Context, attempt: ForegroundStartState.Attempt, error: Throwable, phase: String) {
            if (!starts.fail(attempt, error, phase)) return
            KeepAliveDiagnostics.record(context, "fgs_failed", "$phase:${attempt.id}",
                "${error.javaClass.simpleName}:${error.message.orEmpty().take(120)}")
            RunLog.w("FGS $phase failed", error)
            if (error is SecurityException) {
                // Diagnostic reads only. Unknown does not mean denied; never grant/change an app-op here.
                val permission = if (Build.VERSION.SDK_INT >= 34) context.checkSelfPermission(
                    "android.permission.FOREGROUND_SERVICE_SPECIAL_USE").toString() else "not_required"
                val op = if (Build.VERSION.SDK_INT >= 29) runCatching {
                    context.getSystemService(android.app.AppOpsManager::class.java).unsafeCheckOpNoThrow(
                        "android:foreground_service_special_use", android.os.Process.myUid(), context.packageName).toString()
                }.getOrElse { "unknown:${it.javaClass.simpleName}" } else "not_required"
                KeepAliveDiagnostics.record(context, "fgs_permission_state", "attempt:${attempt.id}",
                    "permission=$permission,appOp=$op,target=${context.applicationInfo.targetSdkVersion}")
            }
        }
        internal suspend fun awaitReady(context: Context, retryFailed: Boolean = false) {
            val attempt = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                requestStart(context, retryFailed)
            }
            // Cancelling one waiter does not cancel the shared launch/result.
            attempt.ready.await()
        }
        private fun requestStart(context: Context, retryFailed: Boolean = false): ForegroundStartState.Attempt {
            val request = starts.request(retryFailed)
            val attempt = request.attempt
            if (!request.launch) return attempt
            val intent = Intent(context, KeepAliveService::class.java).putExtra(ATTEMPT_ID, attempt.id)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
                else context.startService(intent)
                lifecycle.postDelayed({
                    if (starts.timeout(attempt)) {
                        KeepAliveDiagnostics.record(context, "fgs_failed", "timeout:${attempt.id}", "readiness_timeout")
                        runCatching { context.stopService(Intent(context, KeepAliveService::class.java)) }
                            .onFailure { RunLog.w("FGS timeout cleanup failed", it) }
                    }
                }, 5_000L) // One deadline per launch, never a retry/polling loop.
            } catch (error: Exception) {
                failForeground(context, attempt, error, "request")
            }
            return attempt
        }
        fun restoreConfigured(context: Context) {
            val configured = context.getSharedPreferences("sheepskip_settings", Context.MODE_PRIVATE)
                .getBoolean("foreground_service", false)
            sync(context, (configured || com.sheepskip.app.priv.AutomationRuntime.isSelected(context) ||
                com.sheepskip.app.priv.ScopedServiceController.needsForeground(context)) &&
                !A11yRestore.isExplicitOff(context))
        }
        private const val CHANNEL_ID = "sheepskip_keepalive"
        private const val NOTIFY_ID = 1001

        /** 按开关启停。只在设置变化或回到前台时调用，避免反复启动。 */
        fun sync(context: Context, enabled: Boolean, retryFailed: Boolean = false) {
            if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
                lifecycle.post { sync(context, enabled, retryFailed) }
                return
            }
            val preparing = com.sheepskip.app.priv.AutomationRuntime.preparingForeground
            val automation = com.sheepskip.app.priv.AutomationRuntime.isSelected(context) &&
                (com.sheepskip.app.priv.AutomationRuntime.active || com.sheepskip.app.priv.AutomationRuntime.status.value.busy)
            if ((enabled || automation || preparing || com.sheepskip.app.priv.ScopedServiceController.needsForeground(context)) &&
                (!A11yRestore.isExplicitOff(context) || preparing)) {
                if (KeepAliveDiagnostics.processName(context).endsWith(":guard")) {
                    // The main-process service owns readiness; a guard-local deadline cannot observe it.
                    runCatching {
                        val intent = Intent(context, KeepAliveService::class.java)
                        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
                        else context.startService(intent)
                    }.onFailure { RunLog.w("FGS guard request failed", it) }
                } else if (running) {
                    instance?.checkNotification(dismissed = false)
                } else requestStart(context, retryFailed)
            } else {
                starts.stop()
                runCatching { context.stopService(Intent(context, KeepAliveService::class.java)) }
                    .onFailure { RunLog.w("FGS stop failed", it) }
            }
        }
    }
}
