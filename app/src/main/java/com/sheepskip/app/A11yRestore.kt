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

internal object A11yRestorePolicy {
    const val STANDARD_SERVICE = "com.google.android.accessibility.selecttospeak.SelectToSpeakService"
    const val PRIVILEGED_SERVICE = "com.google.android.accessibility.selecttospeak.SelectToSpeakServicePrivileged"
    const val COMPANION_SERVICE = "com.google.android.accessibility.selecttospeak.SelectToSpeakServiceCompanion"
    val mainServices = setOf(STANDARD_SERVICE, PRIVILEGED_SERVICE, "com.sheepskip.app.SkipService")

    /** Internal variants stay hidden unless the secure accessibility list references them. */
    val internalServices = setOf(PRIVILEGED_SERVICE, COMPANION_SERVICE)
    fun internalComponentNeeded(entries: List<String>, packageName: String, serviceName: String): Boolean =
        entries.any { it.trim() == "$packageName/$serviceName" }

    fun preferredService(inputAvailable: Boolean): String = if (inputAvailable) PRIVILEGED_SERVICE else STANDARD_SERVICE

    fun inputReplacement(entries: List<String>, packageName: String, inputAvailable: Boolean): List<String>? {
        val others = withoutOwn(entries, packageName)
        if (others.size == entries.size) return null // Never enable a service that was OFF.
        val target = "$packageName/${preferredService(inputAvailable)}"
        if (entries.size == others.size + 1 && target in entries) return null
        return others + target
    }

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
        !authorizedNow -> RecoveryDecision(false, "authorization_required")
        !hasWritePermission -> RecoveryDecision(false, "write_permission_missing")
        else -> RecoveryDecision(false, "awaiting_system_bind")
    }

    fun shouldRebindDisconnected(authorizedNow: Boolean, connected: Boolean, settledCheck: Boolean): Boolean =
        authorizedNow && !connected && settledCheck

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
    private const val KEY_ENABLED = Settings.Secure.ACCESSIBILITY_ENABLED
    private const val KEY_LIST = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    private const val KEY_EXEMPT = "accessibility_turn_off_skip_package"
    private const val LEGACY_SERVICE = "com.sheepskip.app.SkipService"
    private val worker by lazy { Handler(HandlerThread("a11y-recovery").apply { start() }.looper) }
    private var observerRegistered = false
    @Volatile private var recoveryQueued = false
    @Volatile private var retryQueued = false
    @Volatile private var stopping = false
    @Volatile private var shortcutOffUntil = 0L
    private var lastObservedAuthorized: Boolean? = null
    private val recoveryEpoch = java.util.concurrent.atomic.AtomicLong()
    private val recoveryToken = Any()
    private val recoveryQueueLock = Any()
    private val recoveryBudget = RecoveryBudget()
    private var budgetLoaded = false
    private var lastBudgetLimit: Pair<String, Long>? = null

    /** Invalidate before asynchronous teardown; queued work cannot revive an older intent. */
    fun invalidateRecovery() = synchronized(recoveryQueueLock) {
        recoveryEpoch.incrementAndGet()
        worker.removeCallbacksAndMessages(recoveryToken)
        recoveryQueued = false
        retryQueued = false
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

    fun markShortcutToggle() {
        shortcutOffUntil = SystemClock.elapsedRealtime() + 5_000L
    }
    @Volatile private var bindGeneration = 0L
    private val bootInstallLock = Any()

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun component(context: Context, name: String) = ComponentName(context.packageName, name)
    internal fun preferredServiceName(): String = A11yRestorePolicy.preferredService(
        com.sheepskip.app.priv.PrivilegedTouch.available)

    /**
     * Internal accessibility components are declared disabled so system settings only show the
     * single standard "羊跳跳" entry. Enable one only while the secure enabled list references it
     * (privileged input session / automation companion); otherwise keep it hidden.
     */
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

    /** Channel changes observe authorization; only an explicit user enable may choose a component. */
    fun reconcileInputService(context: Context) {
        val app = context.applicationContext
        postRecovery {
            syncInternalComponents(app)
            KeepAliveDiagnostics.record(app, "a11y_input_observed", result =
                "authorized=${isMainAuthorized(app)},bound=${SkipService.instance != null}")
        }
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
            .putBoolean(KEY_UNKNOWN, false).commit()
        append(context, "explicit_user_enable", "user_action", if (result) "success" else "failed")
    }

    @Synchronized
    fun recordExplicitDisable(context: Context, result: Boolean) {
        invalidateRecovery()
        prefs(context).edit().putBoolean(KEY_OFF, true).putBoolean(KEY_OFF_CONFIRMED, result).remove(KEY_PENDING).commit()
        com.sheepskip.app.priv.ScopedServiceController.onUserStopped(context)
        append(context, "explicit_user_disable", "user_action", if (result) "success" else "failed")
    }

    @Synchronized
    fun recordBind(context: Context, generation: Long = bindGeneration + 1) {
        if (generation < bindGeneration) return
        bindGeneration = generation
        if (isMainAuthorized(context) && !prefs(context).getBoolean(KEY_OFF, false)) {
            prefs(context).edit().putBoolean(KEY_ON, true).putBoolean(KEY_UNKNOWN, false).commit()
        }
        append(context, "bind", "service_connected", "observed")
        KeepAliveRuntime.syncGuard()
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
            // Upgrade path: restore the hidden internal component only if the enabled list
            // already references it, and hide any internal component that is no longer used.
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
            when {
                oldVersion >= 0 && version > oldVersion -> markSystemEvent(app, "my_package_replaced:$version")
                oldBoot >= 0 && boot >= 0 && boot != oldBoot -> markSystemEvent(app, "boot:$boot")
                else -> requestRecovery(app, "app_start", delayedCheck = true)
            }
            p.edit().putLong(KEY_VERSION, version).putInt(KEY_BOOT_COUNT, boot).commit()
            BootJobService.schedule(app)
        }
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
            else -> event.takeIf { it.startsWith("boot:") || it.startsWith("my_package_replaced:") } ?: return
        }
        // 即使此刻正常也保留延时复核：系统可能在 boot detected 之后才清名单。
        val p = prefs(context)
        val shouldSchedule = A11yRestorePolicy.shouldSchedule(token, p.getString(KEY_PENDING, null), p.getString(KEY_ATTEMPTED, null))
        p.edit().putString(KEY_PENDING, token).commit()
        append(context, token.substringBefore(':'), "system_event_$token", if (isMainAuthorized(context)) "already_authorized" else "detected_off")
        if (shouldSchedule && com.sheepskip.app.priv.AutomationRuntime.isSelected(context)) {
            com.sheepskip.app.priv.AutomationRuntime.checkEvent(context, token)
        } else if (shouldSchedule) requestRecovery(context, token, delayedCheck = true)
        BootJobService.scheduleRetry(context)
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
            p.edit().putBoolean(KEY_OFF, false).putBoolean(KEY_ON, true).putBoolean(KEY_UNKNOWN, false).commit()
            com.sheepskip.app.data.Settings(context).silentMode = false
        }
        if (!on && SystemClock.elapsedRealtime() < shortcutOffUntil) {
            invalidateRecovery()
            p.edit().putBoolean(KEY_OFF, true).putBoolean(KEY_OFF_CONFIRMED, true).remove(KEY_PENDING).commit()
            com.sheepskip.app.data.Settings(context).silentMode = true
            BootJobService.cancel(context)
            com.sheepskip.app.priv.PrivilegedKeepAlive.stop()
            KeepAliveRuntime.stopGuardConfirmed()
            KeepAliveService.sync(context, false)
            append(context, "explicit_user_disable", "volume_shortcut", "observed")
            return
        }
        if (!on) p.edit().putBoolean(KEY_UNKNOWN, true).commit()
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
    fun restore(context: Context): Boolean = recover(context, "self_check", false)
    fun tryRecover(context: Context): Boolean = recover(context, "persistent_job", false)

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
        val needsRebind = forceRebind || A11yRestorePolicy.shouldRebindDisconnected(
            authorized, SkipService.instance != null,
            reason.endsWith("_settled") || reason == "persistent_job" || reason == "self_check")
        val decision = A11yRestorePolicy.decide(p.getBoolean(KEY_OFF, false), p.getBoolean(KEY_ON, false),
            p.getBoolean(KEY_UNKNOWN, false), p.contains(KEY_PENDING), authorized, SkipService.canWriteSecure(context), needsRebind)
        // 普通模式交由系统重新绑定，后台检查不改授权名单、总开关或豁免设置。
        if (epoch != recoveryEpoch.get() || stopping || isExplicitOff(context)) return false
        if (decision.reason == "already_authorized" &&
            A11yRestorePolicy.shouldClearPendingAfterSettledCheck(authorized, reason.endsWith("_settled"))) {
            p.edit().remove(KEY_PENDING).commit()
        }
        append(context, "recovery_check", reason, decision.reason)
        return authorized && !needsRebind && isMainAuthorized(context)
    }

    /** 历史安装入口：只允许显式后台调用，不在 Application 或绑定回调里自动探测 root。 */
    fun installBootScript(context: Context): Boolean = synchronized(bootInstallLock) {
        if (Looper.myLooper() == Looper.getMainLooper()) return false
        val assets = runCatching {
            listOf("boot_heal.sh", "sheepskip_guard.sh").map { asset ->
                context.assets.open(asset).use { it.readBytes() }
            }
        }.getOrElse { return false }
        if (android.os.Process.myUid() / 100000 != 0) return false
        if (!RootShell.available()) return false
        // Do not invent a boot directory on temporary-root-only devices.
        if (!RootShell.exec("test -d /data/adb/service.d && { test -d /data/adb/ksu || test -d /data/adb/magisk || command -v magisk >/dev/null 2>&1; }")) {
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
        if (RootShell.exec(matches)) {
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
        val ok = RootShell.exec("mkdir -p $backup && $backups && $writes && $matches")
        append(context, "boot_script_install", "explicit_background_request", if (ok) "success" else "failed")
        if (!ok) return false
        com.sheepskip.app.priv.PrivilegeService.log("开机自愈脚本已安装，原脚本备份：$backup")
        // 未开启过服务或用户已关闭时，不运行恢复入口，更不等待凭据存储。
        if (!shouldRun(context)) return true
        val ran = RootShell.exec("sh $dir/sheepskip_guard.sh once")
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
            AccessibilityShortcut.ensureAutomatic(context)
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

    fun disableByUserAsync(context: Context, onDone: (Boolean) -> Unit) {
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
