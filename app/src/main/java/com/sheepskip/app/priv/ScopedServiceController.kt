package com.sheepskip.app.priv

import android.content.Context
import android.content.pm.PackageManager
import android.os.*
import com.sheepskip.app.*
import com.sheepskip.app.data.Settings
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import priv.kit.core.Privilege as BinderPrivilege
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicLong

internal object ScopedServicePolicy {
    fun available(wss: Boolean, listener: Boolean): Boolean = wss && listener
    fun detached(listed: Boolean?, bound: Boolean): Boolean? =
        if (listed == null) null else listed == false && !bound
    fun mayFinishResume(current: Boolean, observedBind: Boolean, listed: Boolean?, bound: Boolean,
        explicitOff: Boolean, silent: Boolean): Boolean =
        current && observedBind && listed == true && bound && mayResume(explicitOff, silent, true)
    fun target(foreground: String?, apps: Set<String>): Boolean? =
        if (foreground.isNullOrBlank()) null else foreground in apps
    fun mayResume(explicitOff: Boolean, silent: Boolean, knownOutside: Boolean): Boolean =
        !explicitOff && !silent && knownOutside
    fun keepsControllerAlive(explicitOff: Boolean, silent: Boolean, authorized: Boolean, held: Boolean): Boolean =
        !explicitOff && !silent && (authorized || held)
}

/** Separate task metadata listener survives actual accessibility/UiAutomation shutdown. */
internal object ScopedServiceController {
    data class Status(val wss: Boolean = false, val listener: Boolean = false,
        val held: Boolean = false, val busy: Boolean = false, val message: String = "正在检查运行条件") {
        val available get() = ScopedServicePolicy.available(wss, listener)
    }
    val status = MutableStateFlow(Status())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val revision = AtomicLong()
    private var app: Context? = null
    private var manager: Any? = null
    private var listener: Any? = null
    private var listenerOwner: IBinder? = null
    private var pending: Job? = null
    @Volatile private var detachWaiter: CompletableDeferred<Unit>? = null
    @Volatile private var resumeBound = false
    private val main = Handler(Looper.getMainLooper())
    private fun state(context: Context) = context.getSharedPreferences("scoped_service_state", Context.MODE_PRIVATE)
    fun blocks(context: Context): Boolean = !AutomationRuntime.isSelected(context) && state(context).getBoolean("held", false)
    fun configured(context: Context): Boolean = context.getSharedPreferences("sheepskip_settings", Context.MODE_PRIVATE)
        .getBoolean("scoped_service_enabled", false)
    /** During a scoped pause the main service is intentionally absent, but the controller must stay alive. */
    private fun wanted(context: Context) = (!A11yRestore.isExplicitOff(context) && !Settings(context).silentMode) &&
        (A11yRestore.isMainAuthorized(context) || blocks(context))
    fun needsForeground(context: Context) = !AutomationRuntime.isSelected(context) && (configured(context) || blocks(context)) && wanted(context)

    @Synchronized fun initialize(context: Context) {
        if (app != null) return
        app = context.applicationContext
        if (Build.VERSION.SDK_INT < 26) {
            status.value = Status(wss = SkipService.canWriteSecure(context), message = "局部关闭需要 Android 8 或更高版本")
            return
        }
        scope.launch {
            AutomationConnection.enableHiddenApiAccess()
            BinderPrivilege.serverState.collect { refresh() }
        }
    }

    /** Lifecycle/configuration/channel events only; never a timer or an accessibility event. */
    fun refresh() {
        val context = app ?: return
        revision.incrementAndGet()
        scope.launch {
            lock.withLock {
                if (AutomationRuntime.isSelected(context)) {
                    unregister()
                    synchronized(A11yRestore) {
                        resumeBound = false
                        A11yRestore.cancelScopedResume(context)
                        if (state(context).getBoolean("held", false))
                            check(state(context).edit().putBoolean("held", false).commit())
                    }
                    status.value = Status(message = "自动化模式使用同一名单暂停伴生，规则继续运行")
                    return@withLock
                }
                val wss = SkipService.canWriteSecure(context)
                var failure: String? = null
                val server = runCatching { BinderPrivilege.getServerInfo() }
                    .onFailure { failure = "特权连接不可用：${it.javaClass.simpleName}" }.getOrNull()
                if (!wss || server?.lifecycleBinder !== listenerOwner || listenerOwner?.isBinderAlive != true) {
                    unregister()
                    if (wss && server != null) runCatching { register(server.lifecycleBinder) }
                        .onFailure {
                            failure = "独立前台监听不可用：${it.cause?.javaClass?.simpleName ?: it.javaClass.simpleName}"
                        }
                }
                val registered = listener != null && listenerOwner?.isBinderAlive == true
                val foreground = if (registered) runCatching { topPackage() }
                    .onFailure { failure = "前台读取失败：${it.cause?.javaClass?.simpleName ?: it.javaClass.simpleName}" }
                    .getOrNull() else null
                val ready = registered && !foreground.isNullOrBlank()
                val next = Status(wss, ready, blocks(context), message = when {
                    !wss -> "需要 WRITE_SECURE_SETTINGS（WSS）权限"
                    failure != null -> failure.orEmpty()
                    !registered -> "需要可用的 ADB / Shizuku / Root 特权服务以独立监听前台应用"
                    !ready -> "监听已注册，暂未确认前台应用"
                    blocks(context) -> "局部关闭中，等待确认离开所选应用"
                    else -> "WSS 与独立前台监听已就绪"
                })
                if (next != status.value && (configured(context) || failure != null))
                    KeepAliveDiagnostics.record(context, "scoped_listener", result = next.message)
                status.value = next
            }
            main.post { KeepAliveService.restoreConfigured(context) }
            changed()
        }
    }

    /** Called on returning to UI; attaching an existing server never requests root authorization. */
    fun reconnect(context: Context) {
        initialize(context)
        if (Build.VERSION.SDK_INT < 26) return
        scope.launch {
            runCatching { AutomationConnection.enableHiddenApiAccess(); BinderPrivilege.connectReadyServer() }
            refresh()
        }
    }

    private fun register(owner: IBinder) {
        AutomationConnection.enableHiddenApiAccess()
        check(BinderPrivilege.checkServerPermission("android.permission.MANAGE_ACTIVITY_TASKS") == PackageManager.PERMISSION_GRANTED ||
            BinderPrivilege.checkServerPermission("android.permission.MANAGE_ACTIVITY_STACKS") == PackageManager.PERMISSION_GRANTED)
        val type = Class.forName("android.app.IActivityManager")
        val remote = Class.forName("android.app.IActivityManager\$Stub").getMethod("asInterface", IBinder::class.java)
            .invoke(null, PrivilegedSystemServices.require(Context.ACTIVITY_SERVICE))
        val callbackType = Class.forName("android.app.ITaskStackListener")
        // Callbacks are one-way invalidations. Never deserialize snapshots or read UI nodes.
        val callback = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code == INTERFACE_TRANSACTION) { reply?.writeString(callbackType.name); return true }
                if (getCallingUid() != 1000) return false
                data.enforceInterface(callbackType.name)
                if (code in FIRST_CALL_TRANSACTION..LAST_CALL_TRANSACTION) { changed(); return true }
                return super.onTransact(code, data, reply, flags)
            }
        }
        val target = Proxy.newProxyInstance(callbackType.classLoader, arrayOf(callbackType)) { proxy, method, args ->
            when (method.name) {
                "asBinder" -> callback
                "toString" -> "SheepScopedTaskListener"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> null
            }
        }
        type.getMethod("registerTaskStackListener", callbackType).invoke(remote, target)
        manager = remote
        listener = target
        listenerOwner = owner
    }

    private fun unregister() {
        val old = listener
        val remote = manager
        val alive = listenerOwner?.isBinderAlive == true
        listener = null; manager = null; listenerOwner = null
        if (old != null && remote != null && alive) runCatching {
            Class.forName("android.app.IActivityManager").getMethod("unregisterTaskStackListener",
                Class.forName("android.app.ITaskStackListener")).invoke(remote, old)
        }
    }

    /** Called after AccessibilityService.onUnbind and its instance has been cleared. */
    fun onMainServiceDisconnected(context: Context) {
        // Lifecycle callbacks can be on main; secure-settings reads stay on the worker.
        scope.launch {
            if (!blocks(context) || SkipService.instance != null) return@launch
            resumeBound = false
            val detached = ScopedServicePolicy.detached(A11yRestore.mainListed(context), false)
            KeepAliveDiagnostics.record(context, "scoped_service_detached", result = detached.toString())
            if (detached == true) detachWaiter?.complete(Unit)
        }
    }

    /** Called only after the explicit OFF intent is committed; never revive on a later task event. */
    fun onUserStopped(context: Context) {
        revision.incrementAndGet()
        synchronized(A11yRestore) {
            resumeBound = false
            A11yRestore.cancelScopedResume(context)
            check(state(context).edit().putBoolean("held", false).commit())
        }
        status.value = status.value.copy(held = false, message = "服务已手动停用")
    }

    /** A bind is evidence of a connection, not evidence that the selected app was left. */
    fun onScopedResumeBound(context: Context) {
        resumeBound = true
        KeepAliveDiagnostics.record(context, "scoped_resume_bound", result = "observed_waiting_foreground")
        changed()
    }

    private fun finishResume(context: Context, ticket: Long) {
        synchronized(A11yRestore) {
            if (!blocks(context) || !ScopedServicePolicy.mayFinishResume(ticket == revision.get(), resumeBound,
                    A11yRestore.isMainAuthorized(context), SkipService.instance != null,
                    A11yRestore.isExplicitOff(context), Settings(context).silentMode)) return
            resumeBound = false
            check(state(context).edit().putBoolean("held", false).commit())
            A11yRestore.cancelScopedResume(context)
        }
        status.value = status.value.copy(held = false, message = "已确认离开所选应用，服务已重新连接")
        KeepAliveDiagnostics.record(context, "scoped_resume_confirmed", result = "bound_outside_scope")
        main.post { KeepAliveService.restoreConfigured(context) }
    }

    fun changed() {
        val context = app ?: return
        if (!configured(context) && !blocks(context)) return
        val ticket = revision.incrementAndGet()
        synchronized(this) {
            pending?.cancel()
            pending = scope.launch {
                delay(150) // One finite task-event coalescing window, not a polling loop.
                // Never cancel a teardown/resume after it has committed temporary intent.
                synchronized(this@ScopedServiceController) {
                    if (ticket == revision.get()) pending = null
                }
                lock.withLock {
                    if (ticket != revision.get()) return@withLock
                    try { withContext(NonCancellable) { reconcile(ticket) } }
                    catch (error: Exception) {
                        val context = app ?: return@withLock
                        status.value = status.value.copy(held = blocks(context), message = "局部关闭失败，请检查服务：${error.javaClass.simpleName}")
                        KeepAliveDiagnostics.record(context, "scoped_failed", result = error.javaClass.simpleName)
                    }
                }
            }
        }
    }

    private fun topPackage(): String? {
        val remote = manager ?: return null
        val type = Class.forName("android.app.IActivityManager")
        val method = type.methods.first { it.name == "getTasks" && it.parameterCount == (if (Build.VERSION.SDK_INT >= 28) 1 else 2) }
        @Suppress("UNCHECKED_CAST")
        val tasks = (if (method.parameterCount == 1) method.invoke(remote, 1) else method.invoke(remote, 1, 0))
            as List<android.app.ActivityManager.RunningTaskInfo>
        return tasks.firstOrNull()?.topActivity?.packageName
    }

    private suspend fun reconcile(ticket: Long) {
        val context = app ?: return
        val settings = Settings(context)
        if (AutomationRuntime.isSelected(context)) {
            // Automation remains active: only PureCompanionController consumes the shared scope.
            synchronized(A11yRestore) {
                if (ticket != revision.get()) return
                resumeBound = false
                A11yRestore.cancelScopedResume(context)
                if (state(context).getBoolean("held", false))
                    check(state(context).edit().putBoolean("held", false).commit())
            }
            status.value = status.value.copy(held = false, message = "自动化模式使用同一名单暂停伴生，规则继续运行")
            return
        }
        val configured = settings.scopedServiceEnabled
        if (!configured) {
            if (blocks(context)) {
                if (resumeBound && SkipService.instance != null && A11yRestore.isMainAuthorized(context)) finishResume(context, ticket)
                else resume(context, ticket)
            }
            main.post { KeepAliveService.restoreConfigured(context) }
            return
        }
        if (!status.value.wss || listener == null || listenerOwner?.isBinderAlive != true || !wanted(context)) return
        val power = context.getSystemService(PowerManager::class.java)
        if (!power.isInteractive) return // Unlock event will confirm foreground, never infer departure.
        val foreground = runCatching { topPackage() }.onFailure {
            KeepAliveDiagnostics.record(context, "scoped_foreground_read", result =
                "failed:${it.cause?.javaClass?.simpleName ?: it.javaClass.simpleName}")
        }.getOrNull()
        if (ticket != revision.get()) return
        if (foreground.isNullOrBlank()) {
            status.value = status.value.copy(listener = false, message = "暂未确认前台应用，保持原服务状态")
            return
        }
        if (!status.value.listener) status.value = status.value.copy(listener = true, message = "独立前台监听已恢复")
        when (ScopedServicePolicy.target(foreground, settings.scopedServiceApps())) {
            true -> suspendCurrent(context, ticket)
            false -> if (blocks(context)) {
                if (resumeBound && SkipService.instance != null && A11yRestore.isMainAuthorized(context)) finishResume(context, ticket)
                else resume(context, ticket)
            }
            null -> Unit
        }
    }

    private suspend fun suspendCurrent(context: Context, ticket: Long) {
        if (AutomationRuntime.isSelected(context) || ticket != revision.get() || !wanted(context) || !SkipService.canWriteSecure(context)) return
        if (blocks(context) && ScopedServicePolicy.detached(A11yRestore.mainListed(context), SkipService.instance != null) == true) return
        KeepAliveService.awaitReady(context)
        if (ticket != revision.get()) return
        // Invalidate first, even if an older recovery currently owns the settings lock.
        A11yRestore.invalidateRecovery()
        // Commit temporary intent before any asynchronous teardown or settings observers.
        synchronized(A11yRestore) {
            if (AutomationRuntime.isSelected(context) || ticket != revision.get() || !wanted(context) || !configured(context)) return
            resumeBound = false
            A11yRestore.cancelScopedResume(context)
            check(state(context).edit().putBoolean("held", true).commit())
        }
        status.value = status.value.copy(held = true, message = "局部关闭中，等待系统解绑确认")
        val detached = CompletableDeferred<Unit>()
        detachWaiter = detached
        try {
            PrivilegedKeepAlive.stop()
            withContext(Dispatchers.Main) {
                if (!AutomationRuntime.isSelected(context)) SkipService.instance?.suspendForScopedClose()
            }
            // Remove only our components. Never change another accessibility service.
            synchronized(A11yRestore) {
                if (AutomationRuntime.isSelected(context)) {
                    check(state(context).edit().putBoolean("held", false).commit())
                    return
                }
                val cr = context.contentResolver
                val old = android.provider.Settings.Secure.getString(cr, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                    .orEmpty().split(':').filter { it.isNotBlank() && it != "null" }
                val own = com.sheepskip.app.A11yRestorePolicy.mainServices + setOf(
                    "com.google.android.accessibility.selecttospeak.SelectToSpeakServiceCompanion", "com.sheepskip.app.PureCompanionService")
                val next = old.filterNot {
                    val c = android.content.ComponentName.unflattenFromString(it)
                    c?.packageName == context.packageName && c.className in own
                }
                if (next != old) check(android.provider.Settings.Secure.putString(cr,
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next.joinToString(":")))
            }
            KeepAliveDiagnostics.record(context, "scoped_suspend", result = "accessibility")
            if (SkipService.instance == null) onMainServiceDisconnected(context)
            else withTimeoutOrNull(2_000L) { detached.await() }
            val confirmed = ScopedServicePolicy.detached(A11yRestore.mainListed(context), SkipService.instance != null) == true
            status.value = status.value.copy(held = blocks(context), message = if (confirmed)
                "已确认关闭无障碍服务，离开所选应用后恢复" else "局部关闭请求已提交，系统解绑尚未确认")
            KeepAliveDiagnostics.record(context, "scoped_suspend_result", result = if (confirmed) "detached" else "unconfirmed")
        } finally {
            detachWaiter = null
        }
        // If the foreground changed during teardown, one fresh metadata read finishes the handoff.
        if (ticket != revision.get()) changed()
    }

    private suspend fun resume(context: Context, ticket: Long) {
        if (ticket != revision.get() || !SkipService.canWriteSecure(context)) return
        val desired = ScopedServicePolicy.mayResume(A11yRestore.isExplicitOff(context), Settings(context).silentMode, true)
        if (!desired) {
            synchronized(A11yRestore) {
                if (ticket != revision.get()) return
                check(state(context).edit().putBoolean("held", false).commit())
            }
        }
        status.value = status.value.copy(held = desired, message = if (desired) "已离开所选应用，正在恢复" else "已停止，不自动恢复")
        if (desired) {
            if (AutomationRuntime.isSelected(context)) return
            A11yRestore.restoreAfterScopedPause(context, current = {
                ticket == revision.get() && !AutomationRuntime.isSelected(context) &&
                    !Settings(context).silentMode
            }) { written ->
                if (!written && blocks(context)) {
                    KeepAliveDiagnostics.record(context, "scoped_resume_result", result = "cancelled_or_failed")
                    if (ticket != revision.get()) changed()
                }
            }
        } else KeepAliveService.restoreConfigured(context)
        KeepAliveDiagnostics.record(context, "scoped_resume", result = "requested=$desired")
    }
}
