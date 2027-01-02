package com.sheepskip.app.priv

import android.accessibilityservice.AccessibilityService
import android.content.*
import android.content.pm.PackageManager
import android.os.*
import android.provider.Settings as AndroidSettings
import android.view.accessibility.AccessibilityEvent
import com.sheepskip.app.*
import com.sheepskip.app.data.*
import com.sheepskip.app.engine.*
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import priv.kit.core.Privilege as BinderPrivilege

/** One event-driven UiAutomation owner. No heartbeat, periodic discovery, or periodic tree reads. */
object AutomationRuntime {
    data class Status(val connected: Boolean = false, val matching: Boolean = false,
        val busy: Boolean = false, val message: String = "未启动")
    val status = MutableStateFlow(Status())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private val lock = Mutex()
    private val generation = AtomicLong()
    private val recoveryPolicy = AutomationRecoveryPolicy()
    @Volatile private var recoveryPending: Runnable? = null
    @Volatile private var recoveryExhausted = false
    @Volatile private var foregroundPreparation: Long? = null
    internal val preparingForeground: Boolean get() = foregroundPreparation == generation.get()

    private fun cancelConnectionRecovery() {
        recoveryPending?.let(main::removeCallbacks)
        recoveryPending = null
        recoveryPolicy.reset()
    }

    private fun scheduleConnectionRecovery(context: Context, ticket: Long, error: Throwable) {
        val allowed = ticket == generation.get() && selected && desired(context) &&
            !A11yRestore.isExplicitOff(context) && !ScopedServiceController.blocks(context)
        val delayMs = recoveryPolicy.nextDelay(error, allowed)
        if (!allowed) return
        if (delayMs == null) {
            recoveryExhausted = true
            status.value = Status(message = "自动化连接超时，有限恢复未成功；请手动启动重试")
            timeoutExhausted = true
            if (ticket == generation.get() && desired(context)) RecoveryNotice.show(context, automation = true)
            KeepAliveDiagnostics.record(context, "automation_recovery", "connect_timeout", "exhausted")
            return
        }
        lateinit var retry: Runnable
        retry = Runnable {
            if (recoveryPending !== retry) return@Runnable
            recoveryPending = null
            if (ticket != generation.get() || !selected || !desired(context) ||
                A11yRestore.isExplicitOff(context) || ScopedServiceController.blocks(context)) return@Runnable
            start(context, explicit = false)
        }
        recoveryPending = retry
        status.value = Status(busy = true, message = "系统自动化连接超时，稍后恢复")
        KeepAliveDiagnostics.record(context, "automation_recovery", "connect_timeout", "delayMs=$delayMs")
        main.postDelayed(retry, delayMs)
    }
    private var app: Context? = null
    @Volatile private var session: Session? = null
    @Volatile var selected = false
        private set
    val active: Boolean get() = session?.effective == true && status.value.connected
    internal fun contextForScreen(): Context? = session?.takeIf { it.effective }?.context

    @Volatile private var timeoutExhausted = false
    private fun recoveryChannelAvailable(): Boolean =
        BinderPrivilege.serverState.value?.lifecycleBinder?.isBinderAlive == true ||
            Privilege.shizukuReady()

    fun initialize(context: Context) {
        if (app != null) return
        app = context.applicationContext
        selected = isSelected(context)
        if (Build.VERSION.SDK_INT < 26) return
        scope.launch {
            AutomationConnection.enableHiddenApiAccess()
            BinderPrivilege.serverState.collect { info ->
                val current = session
                if (current?.effective == true && info?.lifecycleBinder !== current.connection.server.lifecycleBinder) {
                    // Losing a connection is not a user OFF command. Close the old owner first.
                    stop("特权连接已断开；等待通道恢复", keepSelected = true) {
                        KeepAliveRuntime.syncGuard()
                        retainForegroundForAdbRecovery(context)
                        // A replacement Binder may have arrived while the close was still busy.
                        checkEvent(context, "channel_connected")
                    }
                    return@collect
                }
                if (info != null && selected && desired(context) && !active && !status.value.busy && !recoveryExhausted)
                    start(context, explicit = false)
            }
        }
        scope.launch { runCatching {
            AutomationConnection.enableHiddenApiAccess()
            BinderPrivilege.connectReadyServer()
        } }
    }

    fun isSelected(context: Context): Boolean = context.getSharedPreferences("sheepskip_settings", Context.MODE_PRIVATE)
        .getBoolean("automation_mode", false)
    private fun desired(context: Context): Boolean = context.getSharedPreferences("sheepskip_settings", Context.MODE_PRIVATE)
        .getBoolean("automation_desired", false)
    private fun writeIntent(context: Context, mode: Boolean, enabled: Boolean) {
        if (mode != isSelected(context)) A11yRestore.invalidateRecovery()
        context.getSharedPreferences("sheepskip_settings", Context.MODE_PRIVATE).edit()
            .putBoolean("automation_mode", mode).putBoolean("automation_desired", enabled).commit()
        selected = mode
        ScopedServiceController.refresh()
    }

    private fun selectAutomationChannel(context: Context, explicit: Boolean): Privilege.Channel {
        if (Privilege.shizukuReady()) return Privilege.Channel.SHIZUKU
        val prefs = context.getSharedPreferences("priv_auto_grant", Context.MODE_PRIVATE)
        if (!explicit) return if (Privilege.liveRootServer() != null) Privilege.Channel.ROOT else Privilege.Channel.NONE
        // Only an explicit start may request root. An external grant need not have a local marker.
        val result = Privilege.exec(context, Privilege.Channel.ROOT, "id", 8_000L)
        val granted = result.ok && Regex("(?:^|\\s)uid=0(?:\\D|$)").containsMatchIn(result.output)
        KeepAliveDiagnostics.record(context, "automation_root_probe", "explicit_start",
            "granted=$granted,exit=${result.exitCode}")
        if (!granted) return Privilege.Channel.NONE
        check(prefs.edit().putBoolean("root_authorized", true).commit()) { "Root 已可用，但授权状态保存失败" }
        return Privilege.Channel.ROOT
    }

    private fun checkStartPermissions(context: Context) {
        fun granted(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        val op = if (Build.VERSION.SDK_INT >= 34) runCatching {
            context.getSystemService(android.app.AppOpsManager::class.java).unsafeCheckOpNoThrow(
                "android:foreground_service_special_use", android.os.Process.myUid(), context.packageName)
        }.getOrNull() else null
        val error = AutomationStartRequirements.permissionError(Build.VERSION.SDK_INT,
            SkipService.canWriteSecure(context),
            foreground = Build.VERSION.SDK_INT < 28 || granted("android.permission.FOREGROUND_SERVICE"),
            specialUse = Build.VERSION.SDK_INT < 34 || granted("android.permission.FOREGROUND_SERVICE_SPECIAL_USE"),
            appOpDenied = op == android.app.AppOpsManager.MODE_IGNORED || op == android.app.AppOpsManager.MODE_ERRORED)
        check(error == null) { error.orEmpty() }
    }

    private fun prepareExplicitRoot(context: Context) {
        val prefs = context.getSharedPreferences("priv_auto_grant", Context.MODE_PRIVATE)
        val previouslyAuthorized = prefs.getBoolean("root_authorized", false) || RootShell.alreadyAuthorized()
        if (!previouslyAuthorized) {
            val detected = Privilege.exec(context, Privilege.Channel.ROOT, "id", 8_000L)
            if (!detected.ok || !Regex("(?:^|\\s)uid=0(?:\\D|$)").containsMatchIn(detected.output)) return
            RootShell.rememberAuthorized()
            check(prefs.edit().putBoolean("root_authorized", true).commit()) { "Root 已连接，但授权状态保存失败" }
        }
        val channel = Privilege.Channel.ROOT
        val result = Privilege.exec(context, channel, "id", 8_000L)
        if (!result.ok || !Regex("(?:^|\\s)uid=0(?:\\D|$)").containsMatchIn(result.output)) return
        if (!SkipService.canWriteSecure(context)) {
            val pkg = "'" + context.packageName.replace("'", "'\\''") + "'"
            val user = android.os.Process.myUid() / 100_000
            Privilege.exec(context, channel,
                "pm grant --user $user $pkg android.permission.WRITE_SECURE_SETTINGS", 8_000L)
            check(SkipService.canWriteSecure(context)) { "Root 已连接，但本包 WSS 授权回读失败" }
        }
        check(prefs.edit().putBoolean("root_setup_wss_v1", true).commit()) { "Root 权限准备状态保存失败" }
        A11yRestore.ensureExempt(context)
    }

    fun startFromHome(context: Context, done: (Boolean) -> Unit) {
        val request = generation.get()
        PrivilegeService.resumeFromHome(context) { ok, connection ->
            if (request != generation.get() || !isSelected(context)) { done(false); return@resumeFromHome }
            if (!ok) {
                status.value = Status(message = "原特权通道未就绪，请在特权服务中检查授权和连接")
                done(false)
            } else start(context, home = connection, done = done)
        }
    }

    internal fun start(contextArg: Context, explicit: Boolean = true, home: PrivilegeService.HomeConnection? = null,
        done: (Boolean) -> Unit = {}) {
        val context = contextArg.applicationContext
        initialize(context)
        if (Build.VERSION.SDK_INT < 26) { status.value = Status(message = "自动化需要 Android 8 或更高版本"); done(false); return }
        val privilegeTicket = home?.ticket ?: if (explicit) PrivilegeService.beginStart(context) else
            PrivilegeService.setupTicket(context) ?: run { done(false); return }
        val ticket = generation.get()
        scope.launch {
            val ok = lock.withLock {
                if (ticket != generation.get() || !PrivilegeService.isCurrent(privilegeTicket)) return@withLock false
                if (active) return@withLock true
                if (explicit) {
                    A11yRestore.invalidateRecovery()
                    A11yRestore.resetRecoveryBudget(context)
                    cancelConnectionRecovery()
                    recoveryExhausted = false
                } else if (recoveryPending != null || recoveryExhausted) return@withLock false
                PureCompanionController.onForegroundChanged(context, null)
                if (!explicit && (!selected || !desired(context) || A11yRestore.isExplicitOff(context))) return@withLock false
                if (ScopedServiceController.blocks(context)) return@withLock false
                if (!explicit && !recoveryChannelAvailable()) {
                    status.value = Status(message = "特权通道暂不可用，等待通道恢复")
                    KeepAliveDiagnostics.record(context, "automation_recovery", "waiting_channel", "deferred")
                    return@withLock false
                }
                if (!explicit && !A11yRestore.acquireAutomaticRecovery(context, "automation_connect")) {
                    status.value = Status(message = "自动恢复已限流；可手动启动重试")
                    return@withLock false
                }
                status.value = Status(busy = true, message = "正在连接特权自动化")
                var candidate: Session? = null
                val switchingMode = !selected
                val previousDesired = desired(context)
                val previousSilent = Settings(context).silentMode
                val restoreAccessibility = SkipService.isEnabled(context) && !A11yRestore.isExplicitOff(context)
                var modeCommitted = false
                var accessibilitySuspended = false
                try {
                    if (explicit && (home == null || home.channel == Privilege.Channel.ROOT && !SkipService.canWriteSecure(context)))
                        prepareExplicitRoot(context)
                    checkStartPermissions(context)
                    AutomationConnection.enableHiddenApiAccess()
                    runCatching { BinderPrivilege.connectReadyServer() }
                    var startedChannel = Privilege.Channel.NONE
                    val server = runCatching { BinderPrivilege.getServerInfo() }.getOrNull() ?: run {
                        check(home == null) { "恢复的特权服务已断开" }
                        val channel = selectAutomationChannel(context, explicit)
                        startedChannel = channel
                        check(channel != Privilege.Channel.NONE) { "没有可用特权通道；请连接 ADB、Shizuku，或允许 Root 授权" }
                        KeepAliveDiagnostics.record(context, "automation_start", "channel_${channel.name.lowercase()}", "starting")
                        check(explicit || PrivilegeService.setupTicket(context) != null) { "特权通道已停止" }
                        val result = if (!explicit && channel == Privilege.Channel.ROOT)
                            Privilege.execRootServer(BinderPrivilege.nativeStarterCommand, 15_000L, current = {
                                ticket == generation.get() && PrivilegeService.isCurrent(privilegeTicket)
                            })
                        else Privilege.exec(context, channel, BinderPrivilege.nativeStarterCommand, 15_000L)
                        try {
                            check(result.ok) { result.error ?: result.output.ifBlank { "特权 Binder 服务启动失败" } }
                            withTimeout(8_000L) {
                                BinderPrivilege.serverState.first { it != null }!!
                            }
                        } catch (error: Exception) {
                            if (explicit || channel != Privilege.Channel.SHIZUKU ||
                                (error is kotlinx.coroutines.CancellationException && error !is kotlinx.coroutines.TimeoutCancellationException)) throw error
                            throw AutomationRecoveryPolicy.ChannelStartFailure(error)
                        }
                    }
                    check(ticket == generation.get() && PrivilegeService.isCurrent(privilegeTicket)) { "启动已取消" }
                    check(home == null || home.owner === server.lifecycleBinder && home.owner.isBinderAlive) { "恢复的特权服务已改变" }
                    check(BinderPrivilege.checkServerPermission("android.permission.RETRIEVE_WINDOW_CONTENT") == PackageManager.PERMISSION_GRANTED) {
                        "特权服务缺少读取界面权限"
                    }
                    check(BinderPrivilege.checkServerPermission("android.permission.INJECT_EVENTS") == PackageManager.PERMISSION_GRANTED) {
                        "特权服务缺少输入权限，请检查系统调试安全设置"
                    }
                    val repo = (context as SkipApp).repo
                    if (!repo.loaded) repo.loadBlocking()
                    val runtimeSettings = Settings(context)
                    repo.userDisabled = { pkg, ruleId -> runtimeSettings.isRuleDisabled(pkg, ruleId) }
                    candidate = Session(context, AutomationConnection(context, server), repo)
                    candidate.connection.connect(candidate::event)
                    check(ticket == generation.get() && PrivilegeService.isCurrent(privilegeTicket)) { "启动已取消" }
                    // Prove foreground readiness without persisting a mode change or stopping accessibility.
                    foregroundPreparation = ticket
                    KeepAliveService.awaitReady(context, retryFailed = explicit)
                    candidate.prepare()
                    checkStartPermissions(context)
                    check(ticket == generation.get() && PrivilegeService.isCurrent(privilegeTicket)) { "启动已取消" }
                    // All prerequisites are ready. Recovery must stand down before ownership handoff.
                    writeIntent(context, true, true)
                    modeCommitted = true
                    Settings(context).silentMode = false
                    val previous = withContext(Dispatchers.Main) {
                        check(ticket == generation.get() && PrivilegeService.isCurrent(privilegeTicket)) { "启动已取消" }
                        accessibilitySuspended = SkipService.instance != null
                        SkipService.instance?.suspendForAutomation()
                    }
                    withTimeout(5_000L) { previous?.awaitNativeStopped() }
                    PrivilegedKeepAlive.stop()
                    check(ticket == generation.get() && PrivilegeService.isCurrent(privilegeTicket)) { "启动已取消" }
                    session = candidate
                    RunLog.setEnabled(runtimeSettings.runLogEnabled)
                    candidate.begin()
                    check(ticket == generation.get() && PrivilegeService.isCurrent(privilegeTicket)) { "启动已取消" }
                    cancelConnectionRecovery()
                    recoveryExhausted = false
                    if (explicit && startedChannel != Privilege.Channel.NONE)
                        PrivilegeService.rememberChannel(context, privilegeTicket, startedChannel)
                    timeoutExhausted = false
                    PrivilegeService.resetLocalRecovery(context)
                    if (explicit) A11yRestore.recordExplicitEnable(context, true)
                    else {
                        // 已通过会话初始化与代次校验。独立的成功重连不应累计成连续失败。
                        A11yRestore.resetRecoveryBudget(context)
                        KeepAliveDiagnostics.record(context, "automation_recovery", "connected", "observed")
                    }
                    status.value = Status(connected = true, matching = candidate.canMatch(), message = "自动化已连接")
                    AppState.serviceRunning.value = true
                    candidate.store.publishRuleHits()
                    candidate.store.publishRecords()
                    KeepAliveRuntime.syncGuard()
                    KeepAliveService.restoreConfigured(context)
                    PureCompanionController.reconcileNow(context)
                    true
                } catch (error: Exception) {
                    candidate?.close()
                    session = null
                    if (switchingMode && modeCommitted && ticket == generation.get()) {
                        writeIntent(context, false, previousDesired)
                        Settings(context).silentMode = previousSilent
                        if (accessibilitySuspended && restoreAccessibility) A11yRestore.restoreAsync(context)
                    }
                    withContext(NonCancellable) { PureCompanionController.reconcileNow(context) }
                    if (ticket == generation.get())
                        status.value = Status(message = error.message ?: error.javaClass.simpleName)
                    RunLog.w("AUTOMATION start: ${error.javaClass.simpleName}: ${error.message}")
                    KeepAliveDiagnostics.record(context, "automation_start_failed", error.javaClass.simpleName,
                        (error.message ?: "unknown").take(240))
                    if (ticket == generation.get() && selected) {
                        if (KeepAliveService.causedStartFailure(error)) {
                            // Preserve ON intent, but latch this rejection until an explicit start.
                            recoveryExhausted = true
                            cancelConnectionRecovery()
                            KeepAliveService.sync(context, false)
                        } else if (!explicit && !recoveryChannelAvailable()) {
                            // The channel can disappear after the preflight; wait for new evidence.
                            cancelConnectionRecovery()
                            status.value = Status(message = "特权通道暂不可用，等待通道恢复")
                            KeepAliveDiagnostics.record(context, "automation_recovery", "waiting_channel", "connect_interrupted")
                            retainForegroundForAdbRecovery(context)
                        } else if (AutomationRecoveryPolicy.isConnectionTimeout(error) || error is AutomationRecoveryPolicy.ChannelStartFailure) {
                            // Keep the user's ON intent; each retry builds a fresh connection/client.
                            scheduleConnectionRecovery(context, ticket, error)
                        } else {
                            // A startup error is never evidence that the user requested OFF.
                            recoveryExhausted = true
                            cancelConnectionRecovery()
                            KeepAliveService.sync(context, false)
                        }
                    }
                    false
                } finally {
                    foregroundPreparation = null
                    if (!selected) KeepAliveService.restoreConfigured(context)
                }
            }
            main.post { done(ok) }
        }
    }

    fun stop(message: String = "已停用", keepSelected: Boolean = true, done: () -> Unit = {}) {
        A11yRestore.invalidateRecovery()
        val ticket = generation.incrementAndGet()
        cancelConnectionRecovery()
        val context = app ?: return done()
        // Invalidate action guards synchronously, before waiting for the serialized close.
        val old = session
        old?.effective = false
        status.value = status.value.copy(connected = false, matching = false, busy = true, message = "正在关闭自动化")
        KeepAliveDiagnostics.record(context, "automation_stop_phase", message, "requested:$ticket")
        scope.launch {
            lock.withLock {
                if (generation.get() != ticket) return@withLock
                KeepAliveDiagnostics.record(context, "automation_stop_phase", message, "lock_acquired")
                val current = session
                session = null
                PureCompanionController.onForegroundChanged(context, null)
                PureCompanionController.reconcileNow(context)
                KeepAliveDiagnostics.record(context, "automation_stop_phase", message, "companion_closed")
                current?.close()
                KeepAliveDiagnostics.record(context, "automation_stop_phase", message, "connection_closed")
                current?.host?.awaitClosed()
                KeepAliveDiagnostics.record(context, "automation_stop_phase", message, "host_drained")
                if (generation.get() != ticket) return@withLock
                if (!keepSelected) writeIntent(context, false, false)
                status.value = Status(message = message)
                AppState.serviceRunning.value = !selected && SkipService.instance != null
            }
            main.post { if (generation.get() == ticket && session == null && !status.value.busy) done() }
        }
    }

    fun disableByUser(context: Context, done: (Boolean) -> Unit = {}) {
        session?.effective = false
        writeIntent(context, true, false)
        Settings(context).silentMode = true
        A11yRestore.recordExplicitDisable(context, true)
        stop(done = { KeepAliveRuntime.syncGuard(); KeepAliveService.sync(context, false); done(true) })
    }

    fun useAccessibility(context: Context, done: (Boolean) -> Unit = {}) {
        stop("已切换到无障碍", keepSelected = false) {
            KeepAliveService.restoreConfigured(context)
            A11yRestore.enableByUserAsync(context, done)
        }
    }

    private fun retainForegroundForAdbRecovery(context: Context) {
        val waitingForAdb = KeepAliveService.running && isSelected(context) && desired(context) &&
            !A11yRestore.isExplicitOff(context) && PrivilegeService.hasAdbRecoveryIntent(context)
        KeepAliveService.sync(context, waitingForAdb)
    }

    fun checkEvent(context: Context, reason: String) {
        if (!isSelected(context) || ScopedServiceController.blocks(context)) return
        initialize(context)
        if (!desired(context) || A11yRestore.isExplicitOff(context)) return
        if (AutomationScreenPolicy.reconciles(reason)) session?.screenChanged(reason)
        val bootReady = reason.startsWith("boot:")
        // markSystemEvent deduplicates this boot token; a late BOOT_COMPLETED is new readiness evidence.
        val newOpportunity = reason == "wireless_enabled" || reason == "shizuku_ready" || reason == "notice_retry"
        if ((bootReady || (newOpportunity && timeoutExhausted)) && !active && !status.value.busy) {
            timeoutExhausted = false
            recoveryPolicy.reset()
            recoveryExhausted = false
        }
        val wake = reason == "screen_on" || reason == "user_present" || reason == "user_unlocked"
        val recoveryEvent = newOpportunity || bootReady || reason.startsWith("framework:") || wake || reason == "wifi_available" ||
            reason == "app_start" || reason == "channel_connected" ||
            reason == "root_server_connected" || reason == "activity_resume" || reason == "foreground_service" ||
            reason == "guard_restart"
        if (!recoveryEvent || status.value.busy || active) return
        if (reason == "notice_retry") A11yRestore.resetRecoveryBudget(context)
        if (!recoveryChannelAvailable()) {
            val ticket = generation.get()
            PrivilegeService.recoverAdb(context, reason) {
                generation.get() == ticket && isSelected(context) && desired(context) &&
                    !A11yRestore.isExplicitOff(context) && !ScopedServiceController.blocks(context)
            }
        }
        if (!active && !recoveryExhausted) start(context, explicit = false)
    }

    fun reloadCurrentRules() {
        if (selected) reloadRules() else SkipService.instance?.reloadRules()
    }

    fun refreshManualDelivery() {
        session?.let { current -> current.refreshManualDelivery() }
    }

    internal fun onManualAdmissionChanged() {
        session?.manualAdmissionChanged()
    }

    fun reloadRules() {
        session?.let { current -> scope.launch {
            current.repo.reloadLocal()
            if (session === current) current.host.rulesChanged()
        } }
    }

    private class Session(contextArg: Context, connectionArg: AutomationConnection, repoArg: RuleRepository) : AutoCloseable {
        val context: Context = contextArg
        val connection: AutomationConnection = connectionArg
        val repo: RuleRepository = repoArg
        val settings = Settings(context)
        val store = Store(context)
        @Volatile var effective = true
        @Volatile private var interactive = false
        @Volatile private var quiet = true
        @Volatile private var maskReady = false
        @Volatile private var screenResetPending = false
        private var paymentOwner: String? = null
        private var paymentWindow = -1
        @Volatile private var selectedIme = ""
        private var receiverRegistered = false
        private val events = HandlerThread("sheep-automation-ingress").apply { start() }
        private val handler = Handler(events.looper)
        private val screenRevision = AtomicLong()
        private val unlockSettledCheck = Runnable {
            if (effective && session === this) screenChanged("unlock_settled")
        }
        private val windowWakePending = java.util.concurrent.atomic.AtomicBoolean()
        private val windowWake = Runnable {
            try {
                if (effective && session === this && !interactive) screenChanged("window_wake")
            } finally {
                windowWakePending.set(false)
            }
        }
        private val companionRevision = AtomicLong()
        private val companionForegroundCheck = Runnable {
            val revision = companionRevision.get()
            if (effective && session === this && interactive) {
                val top = runCatching { connection.topComponent() }.getOrNull()
                synchronized(companionRevision) {
                    if (revision == companionRevision.get() && effective && session === this && interactive)
                        PureCompanionController.onForegroundChanged(context, top?.packageName)
                }
            }
        }
        private val recorder = RuleActionRecorder(context, settings, store) { text, record -> main.post {
            if (effective && !PureCompanionController.showSkipFeedback(text, record)) {
                RunLog.event("feedback.fallback", "route" to "system_toast_request", "reason" to "companion_unavailable")
                android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_SHORT).show()
            }
        } }
        private val activities = hashMapOf<Pair<String, String>, Boolean>()
        private val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_INPUT_METHOD_CHANGED) handler.post { readIme() }
                else screenChanged(when (intent.action) {
                    Intent.ACTION_SCREEN_OFF -> "screen_off"
                    Intent.ACTION_SCREEN_ON -> "screen_on"
                    Intent.ACTION_USER_PRESENT -> "user_present"
                    Intent.ACTION_USER_UNLOCKED -> "user_unlocked"
                    else -> return
                })
            }
        }
        private val actions = AutomationActions(
            tap = { x, y, duration -> input { connection.tap(x, y, duration) } },
            swipe = { x1, y1, x2, y2, duration -> input { connection.swipe(x1, y1, x2, y2, duration) } },
            back = { input { connection.back() } })
        val host = GkdExecutionHost(context, settings, repo,
            allowed = ::canMatch, selectedInputMethod = { selectedIme },
            operationAllowed = ::canObserve,
            actionAllowed = { _, _ ->
                canMatch() // 支付页由 quiet 统一休眠，其他金融页面与普通应用一致。
            }, completed = { rule, top, result, route, recordSession ->
                if (result.result && result.action != "none") {
                    val record = SkipRecord(pkg = top.appId, appName = AppNames.get(context, top.appId),
                        appVersion = AppVersions.of(context, top.appId), time = System.currentTimeMillis(),
                        category = when (rule.category) { RuleCategory.SPLASH -> "splash"; RuleCategory.POPUP -> "popup"; else -> "inapp" },
                        matchDesc = route, ruleId = rule.id, groupName = rule.groupName, source = "rule",
                        skipType = if (rule.isUnifiedGlobalSplash) Settings.GLOBAL_SPLASH_TYPE else rule.skipType,
                        splashSession = if (rule.category == RuleCategory.SPLASH) recordSession else "")
                    handler.post { recorder.hit(record)
                        if (ActionFeedbackPolicy.isRecordable(rule)) recorder.skip(record,
                            ActionFeedbackPolicy.shouldPrompt(rule.category, rule.skipType)) }
                }
            }, readRoot = { if (canMatch()) connection.automation.rootInActiveWindow else null },
            readWindows = { if (canMatch()) connection.automation.windows else emptyList() }, actionContext = actions)
        private val queue = GkdServiceEventQueue<AccessibilityEvent>(64, {
            li.gkd.app.matching.input.MatchEventKey(
                if (it.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) li.gkd.app.matching.input.MatchEventKind.Content
                else li.gkd.app.matching.input.MatchEventKind.WindowState, it.packageName?.toString().orEmpty(), "${it.eventType}:${it.className?.toString().orEmpty()}")
        }, { @Suppress("DEPRECATION") it.recycle() }, post = { handler.post(it) }, consume = { event, current ->
            if (current() && effective && interactive && !settings.silentMode) {
                val pkg = event.packageName?.toString()
                val cls = event.className?.toString()
                if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                    (pkg != selectedIme || SkipService.paymentPage(pkg, cls, context.packageName) == SkipService.PaymentPage.SENSITIVE)) {
                    val page = SkipService.paymentPage(pkg, cls, context.packageName)
                    val protect = SkipService.keepPaymentProtection(page, paymentOwner, paymentWindow, pkg, cls,
                        event.windowId, event.isFullScreen, quiet)
                    if (page == SkipService.PaymentPage.SENSITIVE) { paymentOwner = pkg; paymentWindow = event.windowId }
                    else if (!protect) { paymentOwner = null; paymentWindow = -1 }
                    val changed = quiet != protect
                    quiet = protect
                    if (protect) host.pause()
                    if (changed || protect) {
                        updateMask()
                        if (session === this) status.value = Status(true, canMatch(),
                            message = if (protect) "支付保护中" else "自动化已连接")
                    }
                }
                if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED && canObserve()) host.operation(event)
                else if (canMatch()) host.event(event, cls?.takeIf { pkg != null && isActivity(pkg, it) }, current)
            }
        }, onFailure = { RunLog.w("AUTOMATION ingress: ${it.message}") },
            contentScope = { com.sheepskip.app.engine.GkdServiceEventScope(it.windowId,
                if (Build.VERSION.SDK_INT >= 33) it.displayId else android.view.Display.DEFAULT_DISPLAY) },
            onTrace = { event, id, reason, replacement -> host.traceEvent(event, id, reason, replacement) })

        private fun manualLogging() = settings.runLogEnabled || com.sheepskip.app.data.LogArchives.status.value.active
        private fun canObserve() = effective && session === this && interactive && maskReady &&
            !settings.silentMode && (!quiet || manualLogging())
        fun refreshManualDelivery() { handler.post { if (effective && session === this) updateMask() } }

        private fun manualActionsPaused() = RuleEngine.manualActionsPausedInProcess || settings.captureEnabled
        fun manualAdmissionChanged() {
            val paused = manualActionsPaused()
            queue.invalidate()
            if (paused) host.pause()
            handler.post {
                if (!effective || session !== this) return@post
                updateMask()
                if (!paused && canMatch()) host.resume() // Resume confirms a fresh root, never replays queued actions.
                status.value = status.value.copy(matching = canMatch())
            }
        }

        fun canMatch() = effective && session === this && interactive && maskReady && !quiet && !settings.silentMode &&
            !manualActionsPaused() && !ScopedServiceController.blocks(context)
        private suspend fun input(block: suspend () -> Unit): Boolean {
            checkGkdActionGuard()
            if (!canMatch()) return false
            return try { withContext(NonCancellable) {
                checkGkdActionGuard()
                if (!canMatch()) throw CancellationException("automation_owner_changed")
                block()
            }; true }
            catch (error: Exception) {
                if (error is CancellationException) throw error
                RunLog.w("AUTOMATION input failed: ${error.javaClass.simpleName}")
                false
            }
        }
        private fun readIme() {
            selectedIme = ComponentName.unflattenFromString(AndroidSettings.Secure.getString(context.contentResolver,
                AndroidSettings.Secure.DEFAULT_INPUT_METHOD).orEmpty())?.packageName.orEmpty()
        }
        private fun isActivity(pkg: String, cls: String) = activities.getOrPut(pkg to cls) {
            val declared = runCatching {
                context.packageManager.getActivityInfo(ComponentName(pkg, cls), 0); true
            }.getOrDefault(false)
            // Share the normal-service page filter, including undeclared app-brand containers.
            WindowPageClass.isPage(pkg, cls, declared)
        }
        fun prepare() {
            readIme()
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT); addAction(Intent.ACTION_USER_UNLOCKED)
                addAction(Intent.ACTION_INPUT_METHOD_CHANGED)
            }
            // Only protected system actions: ColorOS SystemUI sends USER_PRESENT from its own UID.
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            else context.registerReceiver(receiver, filter)
            receiverRegistered = true
        }
        fun begin() {
            screenChanged("session_start")
            // A one-shot task metadata read initializes the payment-page gate without polling.
        }
        fun screenChanged(reason: String) {
            val powerOn = context.getSystemService(PowerManager::class.java).isInteractive
            if (reason == "window_wake" && !powerOn) return
            val locked = context.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked
            val on = AutomationScreenPolicy.usable(powerOn, locked)
            // A locked window must not cancel the pending unlock check or replay its event.
            if (reason == "window_wake" && !on) return
            val ticket = screenRevision.incrementAndGet()
            if (reason == "screen_on" && powerOn && !interactive) screenResetPending = true
            // A bounded follow-up handles broadcast/keyguard ordering; it never re-arms itself.
            main.removeCallbacks(unlockSettledCheck)
            handler.removeCallbacks(unlockSettledCheck)
            if (AutomationScreenPolicy.needsSettledCheck(reason, on)) main.postDelayed(unlockSettledCheck, 400L)
            if (!on) {
                interactive = false // Close query/input gates on receipt, before queued work can run.
                // Keep the current subscription and companion scope. Invalidate only stale foreground reads.
                synchronized(companionRevision) { companionRevision.incrementAndGet() }
                handler.removeCallbacks(companionForegroundCheck)
                quiet = true; host.pause(); queue.invalidate()
            }
            handler.post {
                if (!effective || session !== this || ticket != screenRevision.get()) return@post
                val wasInteractive = interactive
                if (on && !wasInteractive) {
                    maskReady = false
                    val revision = companionRevision.get()
                    val top = runCatching { connection.topComponent() }.getOrNull()
                    if (!effective || session !== this || ticket != screenRevision.get()) return@post
                    synchronized(companionRevision) {
                        if (revision == companionRevision.get())
                            PureCompanionController.onForegroundChanged(context, top?.packageName)
                    }
                    // Only an identified payment page sleeps; native host still confirms root/window identity.
                    if (top != null) quiet = SkipService.paymentPage(top.packageName, top.className, context.packageName) == SkipService.PaymentPage.SENSITIVE
                    interactive = true
                }
                if (ticket != screenRevision.get()) return@post
                updateMask()
                if (!effective || session !== this || ticket != screenRevision.get()) return@post
                if (on && screenResetPending) {
                    screenResetPending = false
                    host.screenOn()
                } else if (canMatch() && !wasInteractive) host.resume()
                status.value = Status(true, canMatch(), message = if (on) "自动化已连接" else "息屏待机")
                KeepAliveDiagnostics.record(context, "automation_screen", reason,
                    "power=$powerOn,locked=$locked,usable=$on,matching=${canMatch()},revision=$ticket")
            }
        }
        private fun updateMask() {
            // Sleep gates queries and input, not delivery. A session started locked still needs window events.
            if (!interactive && maskReady) return
            val mask = NativeEventSubscription.mask(
                interactive = effective, paymentQuiet = quiet,
                manualRead = manualLogging(), clicks = settings.captureEnabled || manualLogging())
            maskReady = false
            runCatching { connection.setEventMask(mask); maskReady = true }.onFailure {
                effective = false
                stop("自动化连接已失效：${it.message}")
            }
        }
        @Suppress("DEPRECATION") fun event(event: AccessibilityEvent) {
            if (!effective || session !== this) return
            if (!interactive) {
                if (AutomationScreenPolicy.shouldCheckWindow(interactive, event.eventType) &&
                    windowWakePending.compareAndSet(false, true)) main.post(windowWake)
                return
            }
            if (settings.silentMode) return
            if ((event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                    event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) &&
                event.packageName?.toString() != selectedIme) {
                synchronized(companionRevision) {
                    companionRevision.incrementAndGet()
                    PureCompanionController.pauseIfSelected(context, event.packageName?.toString())
                }
                handler.removeCallbacks(companionForegroundCheck)
                handler.post(companionForegroundCheck)
            }
            // Close the physical-action gate on reception, before a queued query can dispatch.
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                val page = SkipService.paymentPage(event.packageName?.toString(), event.className?.toString(), context.packageName)
                if (page == SkipService.PaymentPage.SENSITIVE) {
                    quiet = true
                    host.pause()
                }
            }
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && !manualActionsPaused() &&
                !host.acceptsContentEvent(event.packageName?.toString(), event.windowId)) return
            queue.offer(accept = { effective && interactive }) { AccessibilityEvent.obtain(event) }
        }
        override fun close() {
            effective = false
            screenRevision.incrementAndGet()
            main.removeCallbacks(unlockSettledCheck)
            main.removeCallbacks(windowWake)
            queue.close()
            host.close()
            if (receiverRegistered) runCatching { context.unregisterReceiver(receiver) }
            connection.close()
            // Drain accepted physical-result records before quitting; do not lose a completed action on mode handoff.
            events.quitSafely()
        }
    }
}
