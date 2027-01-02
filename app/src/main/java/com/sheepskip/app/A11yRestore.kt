package com.sheepskip.app

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject

internal data class RecoveryDecision(val shouldAttempt: Boolean, val reason: String)

internal data class ProcessExitEvidence(
    val pid: Int, val timeMs: Long, val reason: Int, val status: Int, val description: String?,
)

internal object A11yRestorePolicy {
    const val STANDARD_SERVICE = "com.google.android.accessibility.selecttospeak.SelectToSpeakService"
    const val PRIVILEGED_SERVICE = "com.google.android.accessibility.selecttospeak.SelectToSpeakServicePrivileged"
    const val COMPANION_SERVICE = "com.google.android.accessibility.selecttospeak.SelectToSpeakServiceCompanion"
    val mainServices = setOf(STANDARD_SERVICE, PRIVILEGED_SERVICE, "com.sheepskip.app.SkipService")

    /** Keep the companion visible; only the privileged variant follows secure-list visibility. */
    val internalServices = setOf(PRIVILEGED_SERVICE, COMPANION_SERVICE)
    fun internalComponentNeeded(entries: List<String>, packageName: String, serviceName: String): Boolean =
        serviceName == COMPANION_SERVICE || entries.any { it.trim() == "$packageName/$serviceName" }

    fun preferredService(inputAvailable: Boolean): String = if (inputAvailable) PRIVILEGED_SERVICE else STANDARD_SERVICE

    fun inputReplacement(entries: List<String>, packageName: String, inputAvailable: Boolean): List<String>? {
        val others = withoutOwn(entries, packageName)
        if (others.size == entries.size) return null // Never enable a service that was OFF.
        val target = "$packageName/${preferredService(inputAvailable)}"
        if (entries.size == others.size + 1 && target in entries) return null
        return others + target
    }

    /** Loss of input may downgrade an authorized variant, never enable or promote a service. */
    fun inputFallback(
        entries: List<String>, packageName: String, inputAvailable: Boolean, authorizedNow: Boolean,
        explicitOff: Boolean, modeBlocked: Boolean, hasWritePermission: Boolean,
    ): List<String>? {
        val privileged = "$packageName/$PRIVILEGED_SERVICE"
        if (inputAvailable || !authorizedNow || explicitOff || modeBlocked || !hasWritePermission ||
            privileged !in entries) return null
        val standard = "$packageName/$STANDARD_SERVICE"
        return entries.map { if (it == privileged) standard else it }.distinct()
    }

    fun inputFallbackBound(serviceName: String, capabilities: Int): Boolean =
        serviceName == STANDARD_SERVICE && capabilities and
            android.accessibilityservice.AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES != 0

    fun eventToken(name: String, value: Long): String = "$name:$value"
    fun initialConfirmedOn(authorizedNow: Boolean, hasLedger: Boolean): Boolean = !hasLedger && authorizedNow
    fun clearExplicitOff(explicitOff: Boolean, authorizedNow: Boolean): Boolean = explicitOff && authorizedNow

    // token 只标识事件，不能把“当时正常”误当成之后永不再试。
    fun shouldSchedule(token: String, pendingToken: String?, attemptedToken: String?): Boolean =
        pendingToken != token

    fun decide(
        explicitOff: Boolean,
        lastKnownOn: Boolean,
        externalUnknown: Boolean,
        systemEvent: Boolean,
        authorizedNow: Boolean,
        hasWritePermission: Boolean,
        needsRebind: Boolean = false,
    ): RecoveryDecision = when {
        explicitOff -> RecoveryDecision(false, "explicit_user_disable")
        authorizedNow && !needsRebind -> RecoveryDecision(false, "already_authorized")
        !lastKnownOn -> RecoveryDecision(false, "not_previously_enabled")
        !systemEvent || externalUnknown -> RecoveryDecision(false,
            if (authorizedNow) "awaiting_system_bind" else "authorization_required")
        !hasWritePermission -> RecoveryDecision(false, "write_permission_missing")
        else -> RecoveryDecision(true, "system_event_recovery")
    }

    /** Three opportunities per restart, including the first; never retry immediately. */
    fun restartRetryDelay(started: Long, attempts: Int, now: Long, lastAttempt: Long = -1L): Long? {
        if (started < 0L || now < started || attempts !in 0..2) return null
        val planned = started + longArrayOf(10_000L, 40_000L, 100_000L)[attempts]
        val due = if (attempts > 0 && lastAttempt >= started)
            maxOf(planned, lastAttempt + if (attempts == 1) 30_000L else 60_000L) else planned
        return maxOf(0L, due - now)
    }

    fun revokeAfterRecovery(recovered: Boolean, repairing: Boolean, explicitOff: Boolean): Boolean =
        recovered && !repairing && !explicitOff

    fun restartWindow(token: String?, started: Long, now: Long): Boolean =
        token != null && (token.startsWith("boot:") || token.startsWith("framework:")) &&
            started >= 0L && now >= started && now - started < 120_000L

    /** The user keeps ON intent across task cleanup, not across an observed/explicit OFF. */
    fun allowProcessRecovery(
        previouslyBound: Boolean, explicitOff: Boolean, unknownOff: Boolean, blocked: Boolean,
        silent: Boolean, modeBlocked: Boolean, sameBoot: Boolean, hasWritePermission: Boolean,
    ): Boolean = previouslyBound && !explicitOff && !unknownOff && !blocked && !silent &&
        !modeBlocked && sameBoot && hasWritePermission

    /** Numeric USER_REQUESTED is not proof of who stopped us; known stop-app/force-stop wins. */
    fun processLossToken(
        previousPid: Int, startedAt: Long, confirmedOnAt: Long, exit: ProcessExitEvidence?, now: Long,
    ): String? {
        if (exit == null || previousPid <= 0 || exit.pid != previousPid || startedAt <= 0L ||
            confirmedOnAt < startedAt || exit.timeMs < confirmedOnAt || now < exit.timeMs ||
            now - exit.timeMs > 86_400_000L) return null
        if (explicitProcessStop(exit)) return null
        // Do not turn crashes/ANRs/updates into a relaunch loop. Unknown reason=10 is logged as
        // ambiguous and accepted only with this package's persisted, actually bound ON intent.
        if (exit.reason != 10 && exit.reason != 3 && !(exit.reason == 2 && exit.status == 9)) return null
        return "process:${exit.pid}:${exit.timeMs}"
    }

    fun explicitProcessStop(exit: ProcessExitEvidence?): Boolean {
        if (exit?.reason != 10) return false
        val description = exit.description.orEmpty().lowercase(java.util.Locale.ROOT)
        return listOf("force stop", "force-stop", "force_stop", "stop app", "stop-app", "stop_app")
            .any { it in description }
    }

    fun processWindow(token: String?, started: Long, now: Long): Boolean =
        token?.startsWith("process:") == true && started >= 0L && now >= started && now - started < 120_000L

    fun recoveryWindow(token: String?, started: Long, now: Long): Boolean =
        restartWindow(token, started, now) || processWindow(token, started, now)

    fun shouldRebindDisconnected(authorizedNow: Boolean, connected: Boolean, settledCheck: Boolean): Boolean =
        authorizedNow && !connected && settledCheck

    /** A still-authorized process loss is recoverable without opening a reboot retry window. */
    fun shouldRecoverAuthorizedProcess(authorizedNow: Boolean, connected: Boolean, settledCheck: Boolean): Boolean =
        shouldRebindDisconnected(authorizedNow, connected, settledCheck)

    fun shouldClearPendingAfterSettledCheck(authorizedNow: Boolean, settledCheck: Boolean): Boolean =
        authorizedNow && settledCheck

    fun withoutOwn(entries: List<String>, packageName: String): List<String> = entries.filterNot {
        val normalized = it.trim()
        mainServices.any { normalized == "$packageName/$it" } || normalized == "$packageName/.SkipService"
    }
}

/** Event-driven recovery; automatic mutations share a persistent budget and intent epoch. */
object A11yRestore {
    private const val PREFS = "a11y_recovery_ledger"
    private const val EVENTS = "events"
    private const val KEY_OFF = "explicit_off"
    private const val KEY_OFF_CONFIRMED = "explicit_off_confirmed"
    private const val KEY_ON = "last_known_on"
    private const val KEY_UNKNOWN = "external_unknown"
    private const val KEY_VERSION = "last_version"
    private const val KEY_BOOT_COUNT = "last_boot_count"
    private const val KEY_PENDING = "pending_system_event_token"
    private const val KEY_ATTEMPTED = "attempted_system_event_token"
    private const val KEY_RESTART_AT = "restart_event_elapsed"
    private const val KEY_RESTART_ATTEMPTS = "restart_recovery_attempts"
    private const val KEY_RESTART_LAST = "restart_recovery_last_elapsed"
    private const val KEY_RESTART_RECOVERED = "restart_recovery_bound"
    private const val KEY_RESTART_BLOCKED = "restart_recovery_blocked"
    private const val KEY_OWNER_PID = "last_main_pid"
    private const val KEY_OWNER_STARTED = "last_main_started_at"
    private const val KEY_OWNER_BOUND = "last_main_was_bound"
    private const val KEY_OWNER_ON_AT = "last_main_bound_at"
    private const val KEY_PROCESS_EVENT = "last_process_recovery_event"
    private val processStartedAt = System.currentTimeMillis()
    private var scheduledRestart: String? = null
    private const val KEY_ENABLED = Settings.Secure.ACCESSIBILITY_ENABLED
    private const val KEY_LIST = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    private const val KEY_EXEMPT = "accessibility_turn_off_skip_package"
    private const val LEGACY_SERVICE = "com.sheepskip.app.SkipService"
    private val worker by lazy { Handler(HandlerThread("a11y-recovery").apply { start() }.looper) }
    private var observerRegistered = false
    @Volatile private var recoveryQueued = false
    @Volatile private var retryQueued = false
    @Volatile private var stopping = false
    @Volatile private var repairing = false
    private var lastObservedAuthorized: Boolean? = null
    private val recoveryEpoch = java.util.concurrent.atomic.AtomicLong()
    private val recoveryToken = Any()
    private val recoveryQueueLock = Any()
    private val recoveryBudget = RecoveryBudget()
    private var budgetLoaded = false
    private var lastBudgetLimit: Pair<String, Long>? = null
    @Volatile private var inputFallbackGeneration: Long? = null

    /** Invalidate before asynchronous teardown; queued work cannot revive an older intent. */
    fun invalidateRecovery() = synchronized(recoveryQueueLock) {
        recoveryEpoch.incrementAndGet()
        inputFallbackGeneration = null
        worker.removeCallbacksAndMessages(recoveryToken)
        recoveryQueued = false
        retryQueued = false
        scheduledRestart = null
    }

    @Synchronized
    fun resetRecoveryBudget(context: Context) {
        recoveryBudget.clear()
        budgetLoaded = true
        lastBudgetLimit = null
        prefs(context).edit().remove("recovery_attempts").remove("recovery_blocked_until").apply()
    }

    @Synchronized
    fun acquireAutomaticRecovery(context: Context, reason: String): Boolean {
        val p = prefs(context)
        val now = SystemClock.elapsedRealtime()
        val boot = runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1) }.getOrDefault(-1)
        if (!budgetLoaded) {
            if (boot >= 0 && p.getInt("recovery_budget_boot", -2) == boot) {
                val times = p.getString("recovery_attempts", "").orEmpty().split(',').mapNotNull { it.toLongOrNull() }
                recoveryBudget.restore(times, p.getLong("recovery_blocked_until", 0L), now)
            }
            budgetLoaded = true
        }
        val permit = recoveryBudget.acquire(now)
        val (times, until) = recoveryBudget.snapshot()
        if (!permit.allowed) {
            val limit = permit.reason to until
            if (lastBudgetLimit != limit) {
                lastBudgetLimit = limit
                append(context, "recovery_limited", reason, "${permit.reason}:${permit.retryAfterMs}ms")
            }
            return false
        }
        lastBudgetLimit = null
        val saved = p.edit().putString("recovery_attempts", times.joinToString(","))
            .putLong("recovery_blocked_until", until).putInt("recovery_budget_boot", boot).commit()
        if (!saved) append(context, "recovery_limited", reason, "budget_persist_failed")
        return saved
    }

    @Synchronized
    internal fun recoverySnapshot(): String {
        val (times, until) = recoveryBudget.snapshot()
        return "epoch=${recoveryEpoch.get()},attempts=${times.size}/${RecoveryBudget.MAX_ATTEMPTS}," +
            "waitMs=${maxOf(0L, until - SystemClock.elapsedRealtime())},loaded=$budgetLoaded"
    }

    private fun postRecovery(delayMs: Long = 0L, block: () -> Unit) = synchronized(recoveryQueueLock) {
        val epoch = recoveryEpoch.get()
        worker.postAtTime({
            synchronized(this@A11yRestore) {
                if (epoch == recoveryEpoch.get()) block()
            }
        }, recoveryToken, SystemClock.uptimeMillis() + delayMs)
        Unit
    }

    @Volatile private var bindGeneration = 0L
    private val bootInstallLock = Any()

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun component(context: Context, name: String) = ComponentName(context.packageName, name)
    internal fun preferredServiceName(): String = A11yRestorePolicy.preferredService(
        com.sheepskip.app.priv.PrivilegedTouch.available)

    /** Component visibility only; secure-list authorization and service lifecycle are separate. */
    @Synchronized
    internal fun setInternalComponentState(context: Context, serviceName: String, enabled: Boolean): Boolean = runCatching {
        val pm = context.packageManager
        val target = component(context, serviceName)
        val wanted = if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        if (pm.getComponentEnabledSetting(target) != wanted) {
            pm.setComponentEnabledSetting(target, wanted, PackageManager.DONT_KILL_APP)
        }
        true
    }.getOrDefault(false)

    @Synchronized
    internal fun syncInternalComponents(context: Context) {
        val entries = currentList(context) ?: return
        for (name in A11yRestorePolicy.internalServices) {
            setInternalComponentState(context, name,
                A11yRestorePolicy.internalComponentNeeded(entries, context.packageName, name))
        }
    }

    /** Select the variant allowed by the current input channel and unhide it before use. */
    internal fun preparePreferredService(context: Context): String? {
        val name = preferredServiceName()
        if (name == A11yRestorePolicy.PRIVILEGED_SERVICE &&
            !setInternalComponentState(context, name, true)) return null
        return name
    }

    private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
    private fun currentList(context: Context): List<String>? = runCatching {
        Settings.Secure.getString(context.contentResolver, KEY_LIST).orEmpty().split(':')
            .map { it.trim() }.filter { it.isNotEmpty() && it != "null" }.distinct()
    }.getOrNull()
    private fun enabledFlag(context: Context): Boolean? = runCatching {
        Settings.Secure.getInt(context.contentResolver, KEY_ENABLED, 0) == 1
    }.getOrNull()
    private fun containsMain(context: Context, entries: List<String>) = entries.any {
        val c = ComponentName.unflattenFromString(it)
        c?.packageName == context.packageName && c.className in setOf(
            A11yRestorePolicy.STANDARD_SERVICE, A11yRestorePolicy.PRIVILEGED_SERVICE)
    }

    /** Package-manager enable returns before accessibility has rediscovered the component. */
    internal fun awaitServiceRegistration(context: Context, serviceName: String): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return false
        val manager = context.getSystemService(android.view.accessibility.AccessibilityManager::class.java)
        val target = component(context, serviceName)
        val deadline = SystemClock.elapsedRealtime() + 3_000L
        do {
            val known = manager?.getInstalledAccessibilityServiceList()?.any {
                ComponentName.unflattenFromString(it.id) == target
            } == true
            if (known) return true
            SystemClock.sleep(50L)
        } while (SystemClock.elapsedRealtime() < deadline)
        append(context, "component_registration", serviceName, "timeout")
        return false
    }

    /** Channel loss may restore gestures only while the existing main service stays authorized. */
    fun reconcileInputService(context: Context) {
        val app = context.applicationContext
        postRecovery {
            syncInternalComponents(app)
            KeepAliveDiagnostics.record(app, "a11y_input_observed", result =
                "authorized=${isMainAuthorized(app)},bound=${SkipService.instance != null}")
            fallbackInputService(app)
        }
    }

    private fun confirmInputFallback(context: Context): Boolean {
        val previous = inputFallbackGeneration ?: return false
        val service = SkipService.instance ?: return false
        val capabilities = service.serviceInfo?.capabilities ?: 0
        if (service.connectionGeneration <= previous || service.connectionGeneration != bindGeneration ||
            !isMainAuthorized(context) || isExplicitOff(context) ||
            !A11yRestorePolicy.inputFallbackBound(service.javaClass.name, capabilities)) return false
        inputFallbackGeneration = null
        append(context, "input_fallback_bound", "privileged_input_unavailable",
            "standard_bound,capabilities=$capabilities,generation=$bindGeneration")
        return true
    }

    private fun fallbackInputService(context: Context) {
        val epoch = recoveryEpoch.get()
        fun allowed() = epoch == recoveryEpoch.get() && !stopping && !repairing &&
            !isExplicitOff(context) && !com.sheepskip.app.data.Settings(context).silentMode &&
            !com.sheepskip.app.priv.AutomationRuntime.isSelected(context) &&
            !com.sheepskip.app.priv.ScopedServiceController.blocks(context)
        fun replacement(): List<String>? {
            val entries = currentList(context) ?: return null
            return A11yRestorePolicy.inputFallback(entries, context.packageName,
                com.sheepskip.app.priv.PrivilegedTouch.available, enabledFlag(context) == true,
                isExplicitOff(context), !allowed(), SkipService.canWriteSecure(context))
        }
        if (replacement() == null) return
        if (!awaitServiceRegistration(context, A11yRestorePolicy.STANDARD_SERVICE)) return
        if (!acquireAutomaticRecovery(context, "input_fallback")) return
        // Re-read after registration/budget IO: a user stop or channel recovery wins.
        val next = replacement() ?: return
        try {
            // One replacement write, not disableSelf/remove-then-add: no artificial OFF edge,
            // no rollback that could revive a service the user has since disabled. The new
            // onServiceConnected retires the old execution owner before starting another.
            val wrote = allowed() && Settings.Secure.putString(context.contentResolver, KEY_LIST, next.joinToString(":"))
            val actual = currentList(context)
            val standard = component(context, A11yRestorePolicy.STANDARD_SERVICE).flattenToString()
            val privileged = component(context, A11yRestorePolicy.PRIVILEGED_SERVICE).flattenToString()
            if (wrote && actual != null && standard in actual && privileged !in actual && isMainAuthorized(context)) {
                val previous = bindGeneration
                inputFallbackGeneration = previous
                append(context, "input_fallback", "privileged_input_unavailable", "waiting_standard_bind")
                postRecovery(5_000L) {
                    if (inputFallbackGeneration == previous && !confirmInputFallback(context)) {
                        inputFallbackGeneration = null
                        append(context, "input_fallback", "privileged_input_unavailable", "bind_not_confirmed")
                    }
                }
            } else append(context, "input_fallback", "privileged_input_unavailable", "write_not_confirmed")
        } catch (error: Exception) {
            append(context, "input_fallback", "privileged_input_unavailable", "failed:${error.javaClass.simpleName}")
        }
    }
    internal fun mainListed(context: Context): Boolean? = currentList(context)?.any {
        val component = ComponentName.unflattenFromString(it)
        component?.packageName == context.packageName && component.className in A11yRestorePolicy.mainServices
    }

    fun isMainAuthorized(context: Context): Boolean = enabledFlag(context) == true &&
        currentList(context)?.let { containsMain(context, it) } == true

    fun isExplicitOff(context: Context): Boolean = prefs(context).getBoolean(KEY_OFF, false)
    fun shouldRun(context: Context): Boolean = !isExplicitOff(context) && isMainAuthorized(context)

    fun checkEvent(context: Context, reason: String) {
        // Permission preparation is independent of the matching mode and temporary suspension.
        com.sheepskip.app.priv.Privilege.autoGrantWriteSecure(context, reason)
        if (com.sheepskip.app.priv.ScopedServiceController.blocks(context)) return
        reconcileInputService(context)
        com.sheepskip.app.priv.PrivilegeService.onAdbOpportunity(context, reason)
        if (com.sheepskip.app.priv.AutomationRuntime.isSelected(context)) {
            com.sheepskip.app.priv.AutomationRuntime.checkEvent(context, reason)
            return
        }
        val app = context.applicationContext
        postRecovery {
            KeepAliveDiagnostics.record(app, "state_check", reason,
                "authorized=${isMainAuthorized(app)},bound=${SkipService.instance != null},off=${isExplicitOff(app)}")
            SkipService.instance?.checkConnection(reason)
            requestRecovery(app, reason, delayedCheck = true)
            KeepAliveRuntime.syncGuard()
        }
    }

    private fun append(context: Context, event: String, reason: String, result: String) = synchronized(this) {
        val p = prefs(context)
        val records = runCatching { JSONArray(p.getString(EVENTS, "[]")) }.getOrElse { JSONArray() }
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionCode.toLong() }.getOrDefault(0L)
        records.put(JSONObject().put("event", event).put("reason", reason).put("result", result)
            .put("timeMs", System.currentTimeMillis()).put("elapsedMs", SystemClock.elapsedRealtime())
            .put("pid", android.os.Process.myPid()).put("generation", bindGeneration).put("version", version))
        KeepAliveDiagnostics.record(context, event, reason, result)
        while (records.length() > 128) records.remove(0)
        p.edit().putString(EVENTS, records.toString()).commit()
    }

    @Synchronized
    fun exportLedger(context: Context): String {
        val records = runCatching { JSONArray(prefs(context).getString(EVENTS, "[]")) }.getOrElse { JSONArray() }
        return (0 until records.length()).joinToString("\n") { records.getJSONObject(it).toString() }
    }

    @Synchronized
    fun recordExplicitEnable(context: Context, result: Boolean) {
        if (result) prefs(context).edit().putBoolean(KEY_OFF, false).putBoolean(KEY_ON, true)
            .putBoolean(KEY_UNKNOWN, false).remove(KEY_RESTART_BLOCKED).remove(KEY_RESTART_RECOVERED)
            .remove("recovery_awaiting_bind").remove(KEY_RESTART_ATTEMPTS).remove(KEY_RESTART_LAST)
            .remove(KEY_PENDING).remove(KEY_RESTART_AT).commit()
        append(context, "explicit_user_enable", "user_action", if (result) "success" else "failed")
    }

    @Synchronized
    fun recordExplicitDisable(context: Context, result: Boolean) {
        invalidateRecovery()
        prefs(context).edit().putBoolean(KEY_OFF, true).putBoolean(KEY_OFF_CONFIRMED, result).remove(KEY_PENDING).commit()
        com.sheepskip.app.priv.ScopedServiceController.onUserStopped(context)
        com.sheepskip.app.priv.PrivilegeService.resetLocalRecovery(context)
        append(context, "explicit_user_disable", "user_action", if (result) "success" else "failed")
    }

    @Synchronized
    fun recordBind(context: Context, generation: Long = bindGeneration + 1) {
        if (generation < bindGeneration) return
        bindGeneration = generation
        if (isMainAuthorized(context) && !prefs(context).getBoolean(KEY_OFF, false)) {
            prefs(context).edit().putBoolean(KEY_ON, true).putBoolean(KEY_UNKNOWN, false)
                .putInt(KEY_OWNER_PID, android.os.Process.myPid()).putLong(KEY_OWNER_STARTED, processStartedAt)
                .putBoolean(KEY_OWNER_BOUND, true).putLong(KEY_OWNER_ON_AT, System.currentTimeMillis()).commit()
        }
        append(context, "bind", "service_connected", "observed")
        confirmInputFallback(context)
        val p = prefs(context)
        if (isMainAuthorized(context) && !isExplicitOff(context) && p.contains("recovery_awaiting_bind")) {
            val scoped = p.getString("recovery_awaiting_bind", "").orEmpty() == "scoped_pause_exit"
            val edit = p.edit().remove("recovery_awaiting_bind")
            if (!scoped) edit.putBoolean(KEY_RESTART_RECOVERED, true)
            edit.commit()
            if (scoped) com.sheepskip.app.priv.ScopedServiceController.onScopedResumeBound(context)
            append(context, "recovery_bound", "new_service_connected", "success")
        }
        KeepAliveRuntime.syncGuard()
        KeepAliveService.onAccessibilityBound(context)
        com.sheepskip.app.priv.PrivilegedKeepAlive.onBound(context, generation)
    }
    fun recordUnbind(context: Context, generation: Long = bindGeneration) {
        if (!KeepAlivePolicy.acceptCallback(bindGeneration, generation)) { append(context, "unbind", "stale_generation", "ignored"); return }
        append(context, "unbind", "service_disconnected", "observed")
        checkAfterDisconnect(context, "service_disconnected")
    }
    fun recordDestroy(context: Context, generation: Long = bindGeneration) {
        if (!KeepAlivePolicy.acceptCallback(bindGeneration, generation)) { append(context, "destroy", "stale_generation", "ignored"); return }
        append(context, "destroy", "service_destroyed", "observed")
        checkAfterDisconnect(context, "service_destroyed")
    }

    /** 自动补授 WSS 的结果入台账 —— 成功与否都要能查，否则判断不了自愈到底有没有条件。 */
    fun recordAutoGrant(context: Context, ok: Boolean, error: String?, channel: String) {
        append(
            context, "auto_grant_wss", "channel_${channel.lowercase()}",
            if (ok) "success" else "failed:" + (error ?: "unknown").take(60)
        )
    }

    private fun checkAfterDisconnect(context: Context, reason: String) {
        val app = context.applicationContext
        val generation = bindGeneration
        postRecovery(8_000L) {
            // 新实例已经绑定则旧实例的退出回调作废，不与正常升级/重绑争抢。
            if (generation == bindGeneration) {
                recover(app, reason, isMainAuthorized(app) && SkipService.instance == null)
                BootJobService.schedule(app)
            }
        }
    }

    fun recordAppStart(context: Context) {
        if (com.sheepskip.app.priv.AutomationRuntime.isSelected(context)) {
            com.sheepskip.app.priv.AutomationRuntime.checkEvent(context, "app_start")
            return
        }
        val app = context.applicationContext
        postRecovery {
            val p = prefs(app)
            val version = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionCode.toLong() }.getOrDefault(0L)
            val boot = runCatching { Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1) }.getOrDefault(-1)
            val oldVersion = p.getLong(KEY_VERSION, -1)
            val oldBoot = p.getInt(KEY_BOOT_COUNT, -1)
            val entries = currentList(app)
            // Upgrade path: keep the companion entry visible, including old disabled overrides;
            // the privileged variant alone follows the secure enabled list.
            syncInternalComponents(app)
            // A confirmed OFF persisted before this process died. An enabled system state now
            // means the user enabled it externally while the app was not observing changes.
            if (p.getBoolean(KEY_OFF, false) && p.getBoolean(KEY_OFF_CONFIRMED, false) && isMainAuthorized(app)) {
                p.edit().putBoolean(KEY_OFF, false).putBoolean(KEY_OFF_CONFIRMED, false)
                    .putBoolean(KEY_ON, true).commit()
                com.sheepskip.app.data.Settings(app).silentMode = false
                append(app, "explicit_user_enable", "external_enable_after_process_exit", "observed")
            }
            val previouslyEnabled = isMainAuthorized(app) || entries?.any {
                ComponentName.unflattenFromString(it) == component(app, LEGACY_SERVICE)
            } == true
            if (previouslyEnabled && !p.getBoolean(KEY_OFF, false)) p.edit().putBoolean(KEY_ON, true).commit()
            append(app, "app_start", "application_created", "observed")
            // A Job/sticky-service/boot receiver can recreate the main process even after BOTH
            // app processes were removed. Never depend on the old :guard still being alive.
            val previousPid = p.getInt(KEY_OWNER_PID, -1)
            val previousExit = if (previousPid != android.os.Process.myPid())
                KeepAliveDiagnostics.lastMainExit(app, previousPid) else null
            if (A11yRestorePolicy.explicitProcessStop(previousExit)) {
                p.edit().putBoolean(KEY_UNKNOWN, true).putBoolean(KEY_OWNER_BOUND, false)
                    .putBoolean(KEY_RESTART_BLOCKED, true).remove(KEY_PENDING).commit()
                append(app, "process_recovery_stopped", "explicit_system_stop", "waiting_user_enable")
            }
            val cleanupToken = if (previousPid != android.os.Process.myPid() &&
                processRecoveryAllowed(app, oldBoot >= 0 && oldBoot == boot)) {
                A11yRestorePolicy.processLossToken(previousPid, p.getLong(KEY_OWNER_STARTED, -1L),
                    p.getLong(KEY_OWNER_ON_AT, -1L), previousExit, System.currentTimeMillis()).also { token ->
                    if (previousExit != null) append(app, "process_exit_observed", "main_process_recreated",
                        "reason=${previousExit.reason},candidate=${token != null},description=${previousExit.description.orEmpty().take(80)}")
                }
            } else null
            if (previousPid != android.os.Process.myPid()) p.edit()
                .putInt(KEY_OWNER_PID, android.os.Process.myPid()).putLong(KEY_OWNER_STARTED, processStartedAt)
                .putBoolean(KEY_OWNER_BOUND, false).commit()
            if (cleanupToken != null) openProcessRecovery(app, cleanupToken)
            when {
                oldVersion >= 0 && version > oldVersion -> markSystemEvent(app, "my_package_replaced:$version")
                oldBoot >= 0 && boot >= 0 && boot != oldBoot -> markSystemEvent(app, "boot:$boot")
                else -> requestRecovery(app, "app_start", delayedCheck = true)
            }
            p.edit().putLong(KEY_VERSION, version).putInt(KEY_BOOT_COUNT, boot).commit()
            BootJobService.schedule(app)
        }
    }

    private fun processRecoveryAllowed(context: Context, sameBoot: Boolean): Boolean {
        val p = prefs(context)
        return A11yRestorePolicy.allowProcessRecovery(p.getBoolean(KEY_OWNER_BOUND, false),
            isExplicitOff(context), p.getBoolean(KEY_UNKNOWN, false), p.getBoolean(KEY_RESTART_BLOCKED, false),
            com.sheepskip.app.data.Settings(context).silentMode,
            stopping || com.sheepskip.app.priv.AutomationRuntime.isSelected(context) ||
                com.sheepskip.app.priv.ScopedServiceController.blocks(context),
            sameBoot, SkipService.canWriteSecure(context))
    }

    /** Called before a task-removal callback returns so JobScheduler, not :guard, owns the fallback. */
    @Synchronized
    fun recordTaskRemoved(context: Context) {
        if (!processRecoveryAllowed(context, true) ||
            prefs(context).getInt(KEY_OWNER_PID, -1) != android.os.Process.myPid()) return
        openProcessRecovery(context, "process:${android.os.Process.myPid()}:${System.currentTimeMillis()}")
    }

    private fun openProcessRecovery(context: Context, token: String) {
        val p = prefs(context)
        val now = SystemClock.elapsedRealtime()
        // Repeated callbacks/process creation must not replenish retries or the revocation latch.
        if (p.getString(KEY_PROCESS_EVENT, null) == token) return
        if (A11yRestorePolicy.recoveryWindow(p.getString(KEY_PENDING, null),
                p.getLong(KEY_RESTART_AT, -1L), now)) {
            // A previous one-shot job may already have run while we were still alive.
            // Re-arm the OS entry for this new removal, without resetting its write budget.
            BootJobService.scheduleRetry(context)
            return
        }
        if (!p.edit().putString(KEY_PROCESS_EVENT, token).putString(KEY_PENDING, token)
                .putLong(KEY_RESTART_AT, now).putInt(KEY_RESTART_ATTEMPTS, 0).remove(KEY_RESTART_LAST)
                .putBoolean(KEY_RESTART_RECOVERED, false).commit()) return
        append(context, "process_recovery_pending", "task_or_process_removed", token)
        BootJobService.scheduleRetry(context)
        requestRecovery(context, "process_removed", delayedCheck = true)
    }

    @Synchronized
    fun markSystemEvent(context: Context, event: String) {
        val token = when (event) {
            "boot" -> A11yRestorePolicy.eventToken("boot", runCatching {
                Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1).toLong()
            }.getOrDefault(-1L))
            "my_package_replaced" -> A11yRestorePolicy.eventToken(event, runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0).versionCode.toLong()
            }.getOrDefault(0L))
            else -> event.takeIf { it.startsWith("boot:") || it.startsWith("framework:") || it.startsWith("my_package_replaced:") } ?: return
        }
        // 即使此刻正常也保留延时复核：系统可能在 boot detected 之后才清名单。
        val p = prefs(context)
        val shouldSchedule = token != p.getString("last_restart_event", null) ||
            A11yRestorePolicy.shouldSchedule(token, p.getString(KEY_PENDING, null), p.getString(KEY_ATTEMPTED, null))
        // A duplicate/previously completed event cannot open another authorization recovery window.
        val fresh = token != p.getString("last_restart_event", null)
        if (A11yRestorePolicy.processWindow(p.getString(KEY_PENDING, null),
                p.getLong(KEY_RESTART_AT, -1L), SystemClock.elapsedRealtime()) &&
            !token.startsWith("framework:")) {
            // Some ROMs replay BOOT_COMPLETED on cold launch. It must not overwrite the
            // cleanup token or give its finite retry budget another fresh start.
            append(context, "system_event_deferred", token, "process_recovery_pending")
            return
        }
        val edit = p.edit().putString(KEY_PENDING, token)
        if (fresh && (token.startsWith("boot:") || token.startsWith("framework:"))) {
            edit.putString("last_restart_event", token).putLong(KEY_RESTART_AT, SystemClock.elapsedRealtime())
                .putInt(KEY_RESTART_ATTEMPTS, 0).remove(KEY_RESTART_LAST)
                .putBoolean(KEY_RESTART_RECOVERED, false).putBoolean(KEY_UNKNOWN, false)
        }
        edit.commit()
        append(context, token.substringBefore(':'), "system_event_$token", if (isMainAuthorized(context)) "already_authorized" else "detected_off")
        if (shouldSchedule && com.sheepskip.app.priv.AutomationRuntime.isSelected(context)) {
            com.sheepskip.app.priv.AutomationRuntime.checkEvent(context, token)
        } else if (shouldSchedule) {
            if (token.startsWith("boot:") || token.startsWith("framework:")) {
                com.sheepskip.app.priv.PrivilegeService.onAdbOpportunity(context, token)
            }
            requestRecovery(context, token, delayedCheck = true)
        }
        BootJobService.scheduleRetry(context)
    }

    fun onFrameworkReady(context: Context) {
        // The old process-local input target may be dead even while its privileged server lives.
        com.sheepskip.app.priv.PrivilegedTouch.frameworkRecreated()
        markSystemEvent(context, "framework:${SystemClock.elapsedRealtime()}")
    }

    fun onSettingsChanged(context: Context) {
        com.sheepskip.app.data.AppState.accessibilityChanged()
        PureCompanionController.reconcile(context)
        reconcileInputService(context)
        if (com.sheepskip.app.priv.ScopedServiceController.blocks(context)) return
        if (com.sheepskip.app.priv.AutomationRuntime.isSelected(context)) return
        if (stopping) return
        val on = isMainAuthorized(context)
        val p = prefs(context)
        val wasOff = lastObservedAuthorized == false
        lastObservedAuthorized = on
        if (on && (!isExplicitOff(context) || wasOff)) {
            // Only an observed off-to-on edge clears an intentional stop, not a stale ON callback.
            val edit = p.edit().putBoolean(KEY_OFF, false).putBoolean(KEY_ON, true).putBoolean(KEY_UNKNOWN, false)
            if (wasOff && !repairing && !p.contains("recovery_awaiting_bind")) {
                edit.remove(KEY_RESTART_BLOCKED).remove(KEY_RESTART_RECOVERED)
            }
            edit.commit()
            com.sheepskip.app.data.Settings(context).silentMode = false
        }
        if (!on && !repairing) {
            val edit = p.edit().putBoolean(KEY_UNKNOWN, true).putBoolean(KEY_OWNER_BOUND, false)
            if (A11yRestorePolicy.revokeAfterRecovery(p.getBoolean(KEY_RESTART_RECOVERED, false),
                    repairing, isExplicitOff(context))) {
                edit.putBoolean(KEY_RESTART_BLOCKED, true)
                append(context, "recovery_stopped", "revoked_after_recovery", "waiting_user_enable")
            }
            edit.commit()
        }
        append(context, "settings_observed", if (on) "enabled_and_listed" else "external_unknown", if (on) "on" else "off_or_unknown")
        if (!on) requestRecovery(context, "settings_changed")
    }

    @Synchronized
    fun registerSettingsObserver(context: Context) {
        if (observerRegistered) return
        val app = context.applicationContext
        val observer = object : ContentObserver(worker) {
            override fun onChange(selfChange: Boolean, uri: Uri?) = onSettingsChanged(app)
        }
        app.contentResolver.registerContentObserver(Settings.Secure.getUriFor(KEY_ENABLED), false, observer)
        app.contentResolver.registerContentObserver(Settings.Secure.getUriFor(KEY_LIST), false, observer)
        lastObservedAuthorized = isMainAuthorized(app)
        observerRegistered = true
    }

    private fun requestRecovery(context: Context, reason: String, delayedCheck: Boolean = false) = synchronized(recoveryQueueLock) {
        val app = context.applicationContext
        if (!recoveryQueued) {
            recoveryQueued = true
            postRecovery {
                synchronized(recoveryQueueLock) { recoveryQueued = false }
                recover(app, reason, false)
            }
        }
        if (delayedCheck && !retryQueued) {
            retryQueued = true
            postRecovery(8_000L) {
                synchronized(recoveryQueueLock) { retryQueued = false }
                recover(app, "${reason}_settled", false)
            }
        }
        Unit
    }

    fun restoreAsync(context: Context, onDone: ((Boolean) -> Unit)? = null) {
        val app = context.applicationContext
        val epoch = recoveryEpoch.get()
        worker.post {
            val ok = synchronized(this) { epoch == recoveryEpoch.get() && restore(app) }
            if (onDone != null) Handler(Looper.getMainLooper()).post { onDone(ok) }
        }
    }
    fun rebindAsync(context: Context, reason: String = "service_unresponsive") {
        val app = context.applicationContext
        postRecovery { recover(app, reason, true) }
    }

    /** Restore after our own scoped suspension; explicit user stop still wins. */
    fun restoreAfterScopedPause(context: Context, current: () -> Boolean = { true }, onDone: (Boolean) -> Unit = {}) {
        val app = context.applicationContext
        postRecovery {
            val ok = runCatching { restoreScoped(app, current) }.getOrElse {
                append(app, "scoped_resume_result", "scoped_pause_exit", "failed:${it.javaClass.simpleName}")
                false
            }
            Handler(Looper.getMainLooper()).post { onDone(ok) }
        }
    }

    @Synchronized
    internal fun cancelScopedResume(context: Context) {
        val p = prefs(context)
        if (p.getString("recovery_awaiting_bind", null) == "scoped_pause_exit")
            p.edit().remove("recovery_awaiting_bind").commit()
    }

    @Synchronized
    private fun restoreScoped(context: Context, current: () -> Boolean): Boolean {
        fun allowed() = !stopping && !isExplicitOff(context) && current() &&
            !com.sheepskip.app.priv.AutomationRuntime.isSelected(context) &&
            !com.sheepskip.app.data.Settings(context).silentMode &&
            com.sheepskip.app.priv.ScopedServiceController.blocks(context)
        if (!allowed() || !SkipService.canWriteSecure(context)) return false
        val p = prefs(context)
        val list = currentList(context) ?: return false
        val selected = list.firstNotNullOfOrNull { entry ->
            ComponentName.unflattenFromString(entry)?.takeIf {
                it.packageName == context.packageName && it.className in A11yRestorePolicy.mainServices
            }?.className
        } ?: preferredServiceName()
        if (selected in A11yRestorePolicy.internalServices && !setInternalComponentState(context, selected, true)) return false
        if (!awaitServiceRegistration(context, selected)) return false
        val latest = currentList(context) ?: return false
        val next = A11yRestorePolicy.withoutOwn(latest, context.packageName) + component(context, selected).flattenToString()
        if (!allowed()) return false
        val wrote = Settings.Secure.putString(context.contentResolver, KEY_LIST, next.distinct().joinToString(":")) &&
            Settings.Secure.putInt(context.contentResolver, KEY_ENABLED, 1)
        val authorized = wrote && isMainAuthorized(context)
        // recordBind shares this monitor; authorization alone never releases the scoped hold.
        if (authorized) p.edit().putString("recovery_awaiting_bind", "scoped_pause_exit").commit()
        append(context, "scoped_resume_result", "scoped_pause_exit", if (authorized) "authorization_restored_waiting_bind" else "write_failed")
        return authorized
    }

    fun restore(context: Context): Boolean = recover(context, "self_check", false)
    fun tryRecover(context: Context): Boolean = recover(context, "persistent_job", false)

    internal fun mayScheduleRecovery(context: Context): Boolean = !isExplicitOff(context) &&
        (shouldRun(context) || prefs(context).getBoolean(KEY_ON, false) &&
            !prefs(context).getBoolean(KEY_RESTART_BLOCKED, false) &&
            A11yRestorePolicy.recoveryWindow(prefs(context).getString(KEY_PENDING, null),
                prefs(context).getLong(KEY_RESTART_AT, -1L), SystemClock.elapsedRealtime()))

    private fun scheduleRestartCheck(context: Context, delay: Long) {
        val token = prefs(context).getString(KEY_PENDING, null) ?: return
        val key = "$token:${prefs(context).getInt(KEY_RESTART_ATTEMPTS, 0)}"
        if (scheduledRestart == key) return
        scheduledRestart = key
        postRecovery(delay) {
            if (scheduledRestart != key) return@postRecovery
            scheduledRestart = null
            if (prefs(context).getString(KEY_PENDING, null) == token)
                recover(context, "restart_retry", false)
        }
    }

    @Synchronized
    private fun recover(context: Context, reason: String, forceRebind: Boolean): Boolean {
        val epoch = recoveryEpoch.get()
        if (stopping || com.sheepskip.app.priv.ScopedServiceController.blocks(context)) return false
        if (com.sheepskip.app.priv.AutomationRuntime.isSelected(context)) {
            com.sheepskip.app.priv.AutomationRuntime.checkEvent(context, reason)
            return false
        }
        val p = prefs(context)
        val list = currentList(context) ?: return false
        val enabled = enabledFlag(context) ?: return false
        val authorized = enabled && containsMain(context, list)
        if (authorized && !p.getBoolean(KEY_OFF, false)) p.edit().putBoolean(KEY_ON, true).commit()
        val restart = A11yRestorePolicy.restartWindow(p.getString(KEY_PENDING, null),
            p.getLong(KEY_RESTART_AT, -1L), SystemClock.elapsedRealtime())
        val cleanup = A11yRestorePolicy.processWindow(p.getString(KEY_PENDING, null),
            p.getLong(KEY_RESTART_AT, -1L), SystemClock.elapsedRealtime())
        val windowed = restart || cleanup
        val needsRebind = forceRebind || (restart && p.getString(KEY_PENDING, "").orEmpty().startsWith("framework:") &&
            p.getInt(KEY_RESTART_ATTEMPTS, 0) == 0 && !p.contains("recovery_awaiting_bind")) ||
            A11yRestorePolicy.shouldRebindDisconnected(
                authorized, SkipService.instance != null,
                reason.endsWith("_settled") || reason == "persistent_job" || reason == "self_check" ||
                    reason == "restart_retry")
        val settledRebindCheck = reason.endsWith("_settled") || reason == "persistent_job" ||
            reason == "self_check" || reason == "restart_retry"
        // If the exact accessibility component remains authorized, a missing binding can be
        // caused by task removal/process death and can be repaired without a reboot token.
        // A user disabling it in Settings removes that authorization and stays blocked.
        val authorizedProcessRecovery = A11yRestorePolicy.shouldRecoverAuthorizedProcess(
            authorized, SkipService.instance != null, settledRebindCheck || forceRebind) &&
            !p.getBoolean(KEY_OFF, false)
        val externalUnknown = p.getBoolean(KEY_RESTART_BLOCKED, false) ||
            (!restart && p.getBoolean(KEY_UNKNOWN, false) && !authorized)
        val decision = A11yRestorePolicy.decide(p.getBoolean(KEY_OFF, false), p.getBoolean(KEY_ON, false),
            externalUnknown, windowed || authorizedProcessRecovery, authorized,
            SkipService.canWriteSecure(context), needsRebind)
        fun stillAllowed() = epoch == recoveryEpoch.get() && !stopping && !isExplicitOff(context) &&
            !com.sheepskip.app.data.Settings(context).silentMode &&
            !(cleanup && prefs(context).getBoolean(KEY_UNKNOWN, false)) &&
            !com.sheepskip.app.priv.AutomationRuntime.isSelected(context) &&
            !com.sheepskip.app.priv.ScopedServiceController.blocks(context)
        if (epoch != recoveryEpoch.get() || stopping || isExplicitOff(context)) return false
        if (!decision.shouldAttempt) {
            // A short successful bind does not reset the restart budget or revocation latch.
            if (windowed && authorized && !p.getBoolean(KEY_RESTART_BLOCKED, false)) {
                val delay = A11yRestorePolicy.restartRetryDelay(p.getLong(KEY_RESTART_AT, -1L),
                    p.getInt(KEY_RESTART_ATTEMPTS, 0), SystemClock.elapsedRealtime(),
                    p.getLong(KEY_RESTART_LAST, -1L))
                if (delay != null && delay > 0L) scheduleRestartCheck(context, delay)
            }
            append(context, "recovery_check", reason, decision.reason)
            return authorized && !needsRebind && SkipService.instance != null
        }
        if (p.getBoolean(KEY_RESTART_BLOCKED, false)) return false
        // Rebinding an already-authorized process is a separate, finite path. It must not
        // require a boot/framework token or consume the reboot retry counters.
        val delay = if (windowed) A11yRestorePolicy.restartRetryDelay(
            p.getLong(KEY_RESTART_AT, -1L), p.getInt(KEY_RESTART_ATTEMPTS, 0),
            SystemClock.elapsedRealtime(), p.getLong(KEY_RESTART_LAST, -1L)) else 0L
        if (delay == null) {
            append(context, "recovery_stopped", reason, "restart_attempts_exhausted")
            return false
        }
        if (delay > 0L) {
            scheduleRestartCheck(context, delay)
            return false
        }
        if (repairing || !acquireAutomaticRecovery(context, reason)) return false
        val attemptSaved = if (windowed) p.edit()
            .putInt(KEY_RESTART_ATTEMPTS, p.getInt(KEY_RESTART_ATTEMPTS, 0) + 1)
            .putLong(KEY_RESTART_LAST, SystemClock.elapsedRealtime()).commit() else true
        if (!attemptSaved) return false
        repairing = true
        var removedOwn: List<String> = emptyList()
        try {
            // Retire only our old execution owner on its main lane; never mutate another service.
            val old = SkipService.instance
            if (old != null) {
                val retired = java.util.concurrent.CountDownLatch(1)
                Handler(Looper.getMainLooper()).post {
                    try { if (stillAllowed() && SkipService.instance === old) old.retireForFrameworkRestart() }
                    finally { retired.countDown() }
                }
                if (!retired.await(2, java.util.concurrent.TimeUnit.SECONDS)) return false
            }
            val selected = list.firstNotNullOfOrNull { entry ->
                ComponentName.unflattenFromString(entry)?.takeIf {
                    it.packageName == context.packageName && it.className in A11yRestorePolicy.mainServices
                }?.className
            } ?: A11yRestorePolicy.STANDARD_SERVICE
            if (selected in A11yRestorePolicy.internalServices &&
                !setInternalComponentState(context, selected, true)) return false
            if (!awaitServiceRegistration(context, selected) || !stillAllowed()) return false
            val cr = context.contentResolver
            if (needsRebind && containsMain(context, currentList(context) ?: return false)) {
                val before = currentList(context) ?: return false
                val others = A11yRestorePolicy.withoutOwn(before, context.packageName)
                if (!Settings.Secure.putString(cr, KEY_LIST, others.joinToString(":"))) return false
                removedOwn = before.filterNot { it in others }
                // One finite handoff delay on the background lane, not a polling/heartbeat loop.
                SystemClock.sleep(800L)
            }
            if (!stillAllowed()) return false
            val latest = currentList(context) ?: return false
            val next = A11yRestorePolicy.withoutOwn(latest, context.packageName) +
                component(context, selected).flattenToString()
            val wrote = stillAllowed() && Settings.Secure.putString(cr, KEY_LIST, next.joinToString(":")) &&
                stillAllowed() && (enabledFlag(context) == true || Settings.Secure.putInt(cr, KEY_ENABLED, 1))
            val restored = wrote && isMainAuthorized(context)
            p.edit().putString(KEY_ATTEMPTED, p.getString(KEY_PENDING, reason)).commit()
            if (restored) {
                removedOwn = emptyList()
                p.edit().putBoolean(KEY_UNKNOWN, false).putString("recovery_awaiting_bind", reason).commit()
                append(context, "recovery_result", reason, "authorization_restored_waiting_bind")
                // Binding confirmation is recorded by recordBind, never inferred from a settings write.
                requestRecovery(context, reason, delayedCheck = true)
            } else append(context, "recovery_result", reason, "write_failed")
            return false
        } catch (error: Exception) {
            append(context, "recovery_result", reason, "failed_${error.javaClass.simpleName}")
            return false
        } finally {
            // A failed handoff must not lose the pre-existing own entry. Merge current others,
            // and never roll back over a newer user stop or mode change.
            if (removedOwn.isNotEmpty() && stillAllowed()) runCatching {
                val latest = currentList(context) ?: return@runCatching
                val restored = (latest + removedOwn).distinct()
                if (latest != restored) Settings.Secure.putString(context.contentResolver, KEY_LIST, restored.joinToString(":"))
                append(context, "recovery_rollback", reason,
                    if (currentList(context)?.containsAll(removedOwn) == true) "own_entry_restored" else "failed")
            }
            repairing = false
            val now = SystemClock.elapsedRealtime()
            val nextDelay = A11yRestorePolicy.restartRetryDelay(p.getLong(KEY_RESTART_AT, -1L),
                p.getInt(KEY_RESTART_ATTEMPTS, 0), now, p.getLong(KEY_RESTART_LAST, -1L))
            if (stillAllowed() && !p.getBoolean(KEY_RESTART_BLOCKED, false) && nextDelay != null &&
                A11yRestorePolicy.recoveryWindow(p.getString(KEY_PENDING, null), p.getLong(KEY_RESTART_AT, -1L), now))
                scheduleRestartCheck(context, nextDelay)
        }
    }

    /** Explicit requests may use su; automatic callers must supply a live Binder executor. */
    fun installBootScript(context: Context, executor: ((String) -> Boolean)? = null,
        current: () -> Boolean = { true }, runOnce: Boolean = true): Boolean = synchronized(bootInstallLock) {
        if (Looper.myLooper() == Looper.getMainLooper() || !current()) return false
        fun execute(command: String): Boolean {
            if (!current()) return false
            return if (executor != null) executor(command) else RootShell.exec(command)
        }
        val assets = runCatching {
            listOf("boot_heal.sh", "sheepskip_guard.sh").map { asset ->
                context.assets.open(asset).use { it.readBytes() }
            }
        }.getOrElse { return false }
        if (android.os.Process.myUid() / 100000 != 0) return false
        if (executor == null && !RootShell.available()) return false
        // Do not invent a boot directory on temporary-root-only devices.
        if (!execute("test -d /data/adb/service.d && { test -d /data/adb/ksu || test -d /data/adb/magisk || command -v magisk >/dev/null 2>&1; }")) {
            append(context, "boot_script_install", "boot_manager_missing", "unsupported")
            return false
        }
        val dir = "/data/adb/service.d"
        val names = listOf("sheepskip_boot.sh", "sheepskip_guard.sh", "boot_heal.sh")
        val backup = "$dir/.sheepskip_pre21_${System.currentTimeMillis()}"
        val retired = "#!/system/bin/sh\n# 兼容旧入口：实际恢复只由 sheepskip_boot.sh 执行。\nexit 0\n".toByteArray(Charsets.UTF_8)
        val scripts = names.zip(assets + listOf(retired))
        val matches = scripts.joinToString(" && ") { (name, bytes) ->
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            "test -x $dir/$name && [ \"\$(sha256sum $dir/$name | cut -d ' ' -f 1)\" = '$digest' ]"
        }
        if (execute(matches)) {
            com.sheepskip.app.priv.PrivilegeService.log("开机自愈脚本已存在且有效，跳过安装与执行")
            return true
        }
        val writes = scripts.joinToString(" && ") { (name, bytes) ->
            val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            "printf '%s' '$b64' | base64 -d > $dir/.$name.tmp && chmod 755 $dir/.$name.tmp && mv $dir/.$name.tmp $dir/$name"
        }
        val backups = names.joinToString(" && ") { name ->
            "if [ -f $dir/$name ]; then cp -p $dir/$name $backup/$name; fi"
        }
        val ok = execute("mkdir -p $backup && $backups && $writes && $matches")
        append(context, "boot_script_install", if (executor == null) "explicit_background_request" else "authorized_root_server",
            if (ok) "success" else "failed")
        if (!ok) return false
        com.sheepskip.app.priv.PrivilegeService.log("开机自愈脚本已安装，原脚本备份：$backup")
        // 未开启过服务或用户已关闭时，不运行恢复入口，更不等待凭据存储。
        if (!runOnce || !current() || !shouldRun(context) ||
            com.sheepskip.app.data.Settings(context).silentMode ||
            com.sheepskip.app.priv.AutomationRuntime.isSelected(context) ||
            com.sheepskip.app.priv.ScopedServiceController.blocks(context)) return true
        val ran = execute("sh $dir/sheepskip_guard.sh once")
        append(context, "boot_script_run", "root_start", if (ran) "success" else "failed")
        ran
    }

    /**
     * 把本包写进 ColorOS 系的「无障碍自动关闭豁免名单」。
     *
     * 两个踩过的坑写在这里：
     *  1. 空值也必须能写。ColorOS **不会**在用户手动开无障碍时自动加名单 ——
     *     那台测试机名单里的一条是 1.0 时期用 adb 写进去的。所以新机器上的首次写入
     *     只能由这里完成，早期 `?: return false` 会让它永远写不进去。
     *  2. 写完必须回读。`putString` 返回 true 不代表系统认，不读一遍就是「以为写进去了」。
     *     结果写进台账，让「到底写没写进去」变成可查的事实。
     */
    fun ensureExempt(context: Context): Boolean = runCatching {
        if (!SkipService.canWriteSecure(context)) return false
        val cr = context.contentResolver
        val existing = Settings.Secure.getString(cr, KEY_EXEMPT)
        // 键不存在且不是 OPPO 系：不创建，避免在别家 ROM 上留一个没人读的键。
        if (existing == null && !isColorOsFamily()) {
            append(context, "exempt", "key_missing", "skipped_non_coloros")
            return false
        }
        val packages = existing.orEmpty().split(':').map { it.trim() }
            .filter { it.isNotEmpty() && it != "null" }
        if (context.packageName in packages) return true
        val next = (packages + context.packageName).joinToString(":")
        val wrote = Settings.Secure.putString(cr, KEY_EXEMPT, next)
        val readBack = Settings.Secure.getString(cr, KEY_EXEMPT).orEmpty()
            .split(':').map { it.trim() }
        val ok = wrote && context.packageName in readBack
        append(context, "exempt", if (existing == null) "created" else "appended",
            if (ok) "success" else "failed")
        ok
    }.getOrDefault(false)

    private fun isColorOsFamily(): Boolean {
        val maker = runCatching { Build.MANUFACTURER }.getOrDefault("").lowercase()
        val brand = runCatching { Build.BRAND }.getOrDefault("").lowercase()
        return listOf(maker, brand).any {
            it.contains("oppo") || it.contains("oneplus") || it.contains("realme")
        }
    }

    @Synchronized
    fun enableByUser(context: Context): Boolean = runCatching {
        invalidateRecovery()
        resetRecoveryBudget(context)
        prefs(context).edit().putBoolean(KEY_OFF, false).putBoolean(KEY_ON, true).commit()
        if (isMainAuthorized(context)) {
            syncInternalComponents(context)
            recordExplicitEnable(context, true)
            return true
        }
        if (!SkipService.canWriteSecure(context)) {
            com.sheepskip.app.priv.Privilege.autoGrantWriteSecure(context, "channel_connected")
            return false
        }
        val existing = currentList(context) ?: return false
        val selected = preparePreferredService(context) ?: run {
            recordExplicitEnable(context, false)
            return false
        }
        if (!awaitServiceRegistration(context, selected)) {
            syncInternalComponents(context)
            recordExplicitEnable(context, false)
            return false
        }
        val ours = A11yRestorePolicy.mainServices.mapTo(hashSetOf()) { component(context, it) }
        val next = existing.filterNot { ComponentName.unflattenFromString(it) in ours } + component(context, selected).flattenToString()
        val written = (if (SkipService.canWriteSecure(context)) Settings.Secure.putString(context.contentResolver, KEY_LIST, next.joinToString(":"))
            else RootShell.exec("settings put secure $KEY_LIST ${quote(next.joinToString(":"))}")) &&
            (enabledFlag(context) == true || if (SkipService.canWriteSecure(context)) Settings.Secure.putInt(context.contentResolver, KEY_ENABLED, 1)
            else RootShell.exec("settings put secure $KEY_ENABLED 1"))
        val ok = written && isMainAuthorized(context)
        syncInternalComponents(context)
        recordExplicitEnable(context, ok)
        if (ok) {
            com.sheepskip.app.data.Settings(context).silentMode = false
            ensureExempt(context)
            AccessibilityShortcut.removeOwnedShortcut(context)
            BootJobService.schedule(context)
            KeepAliveRuntime.syncGuard()
            KeepAliveService.restoreConfigured(context)
        }
        ok
    }.getOrDefault(false)

    fun enableByUserAsync(context: Context, onDone: (Boolean) -> Unit) {
        if (com.sheepskip.app.priv.AutomationRuntime.isSelected(context)) {
            com.sheepskip.app.priv.AutomationRuntime.start(context, done = onDone)
            return
        }
        val app = context.applicationContext
        worker.post { val ok = enableByUser(app); Handler(Looper.getMainLooper()).post { onDone(ok) } }
    }

    private val homeRequest = java.util.concurrent.atomic.AtomicLong()

    fun enableFromHome(context: Context, onDone: (Boolean) -> Unit) {
        val app = context.applicationContext
        val request = homeRequest.incrementAndGet()
        com.sheepskip.app.priv.PrivilegeService.resumeFromHome(app) { _, connection ->
            // Ordinary accessibility remains usable when the previous provider is offline.
            if (request != homeRequest.get() || stopping || com.sheepskip.app.priv.AutomationRuntime.isSelected(app)) {
                onDone(isMainAuthorized(app))
                return@resumeFromHome
            }
            com.sheepskip.app.data.Settings(app).silentMode = false
            SkipService.instance?.engine?.onSilentModeChanged()
            enableByUserAsync(app) { enabled ->
                if (enabled && request == homeRequest.get() && connection != null)
                    com.sheepskip.app.priv.Privilege.autoGrantWriteSecure(app, "channel_connected", connection.ticket)
                onDone(enabled)
            }
        }
    }

    fun disableByUserAsync(context: Context, onDone: (Boolean) -> Unit) {
        homeRequest.incrementAndGet()
        stopping = true
        invalidateRecovery()
        if (com.sheepskip.app.priv.AutomationRuntime.isSelected(context)) {
            com.sheepskip.app.priv.AutomationRuntime.disableByUser(context) { ok -> stopping = false; onDone(ok) }
            return
        }
        val app = context.applicationContext
        // Commit intent on the serial recovery lane before telling the system to disable us.
        worker.post {
            stopping = true
            prefs(app).edit().putBoolean(KEY_OFF, true).putBoolean(KEY_OFF_CONFIRMED, false).remove(KEY_PENDING).commit()
            com.sheepskip.app.data.Settings(app).silentMode = true
            BootJobService.cancel(app)
            com.sheepskip.app.priv.PrivilegedKeepAlive.stop()
            KeepAliveRuntime.stopGuardConfirmed()
            KeepAliveService.sync(app, false)
            val service = SkipService.instance
            Handler(Looper.getMainLooper()).post {
                if (service != null && SkipService.instance === service) {
                    service.engine?.onSilentModeChanged()
                    service.disableSelf()
                }
                worker.postDelayed({
                    val off = !isMainAuthorized(app)
                    val ok = if (off) true else disableByUser(app)
                    lastObservedAuthorized = isMainAuthorized(app)
                    stopping = false
                    recordExplicitDisable(app, ok)
                    Handler(Looper.getMainLooper()).post { onDone(ok) }
                }, 700L)
            }
        }
    }

    @Synchronized
    fun disableByUser(context: Context): Boolean = runCatching {
        invalidateRecovery()
        prefs(context).edit().putBoolean(KEY_OFF, true).remove(KEY_PENDING).commit()
        val existing = currentList(context) ?: return false
        val ours = A11yRestorePolicy.mainServices.mapTo(hashSetOf()) { component(context, it) }
        val next = existing.filterNot { ComponentName.unflattenFromString(it) in ours }
        val ok = (next == existing || if (SkipService.canWriteSecure(context)) Settings.Secure.putString(context.contentResolver, KEY_LIST, next.joinToString(":"))
            else false) &&
            currentList(context)?.none { ComponentName.unflattenFromString(it) in ours } == true
        syncInternalComponents(context)
        recordExplicitDisable(context, ok)
        ok
    }.getOrDefault(false)
}
