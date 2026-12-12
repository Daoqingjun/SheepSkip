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
    fun target(foreground: String?, apps: Set<String>): Boolean? =
        if (foreground.isNullOrBlank()) null else foreground in apps
    fun mayResume(explicitOff: Boolean, silent: Boolean, knownOutside: Boolean): Boolean =
        !explicitOff && !silent && knownOutside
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
    private val main = Handler(Looper.getMainLooper())
    private fun state(context: Context) = context.getSharedPreferences("scoped_service_state", Context.MODE_PRIVATE)
    fun blocks(context: Context): Boolean = !AutomationRuntime.isSelected(context) && state(context).getBoolean("held", false)
    fun configured(context: Context): Boolean = context.getSharedPreferences("sheepskip_settings", Context.MODE_PRIVATE)
        .getBoolean("scoped_service_enabled", false)
    private fun wanted(context: Context) = A11yRestore.shouldRun(context) && !Settings(context).silentMode
    fun needsForeground(context: Context) = !AutomationRuntime.isSelected(context) && configured(context) && wanted(context)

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
                        if (state(context).getBoolean("held", false))
                            check(state(context).edit().putBoolean("held", false).commit())
                    }
                    status.value = Status(message = "自动化模式使用同一名单暂停伴生，规则继续运行")
                    return@withLock
                }
                val wss = SkipService.canWriteSecure(context)
                val server = runCatching { BinderPrivilege.getServerInfo() }.getOrNull()
                if (!wss || server?.lifecycleBinder !== listenerOwner || listenerOwner?.isBinderAlive != true) {
                    unregister()
                    if (wss && server != null) runCatching { register(server.lifecycleBinder) }
                        .onFailure { status.value = Status(wss = true, held = blocks(context),
                            message = "独立前台监听不可用：${it.cause?.javaClass?.simpleName ?: it.javaClass.simpleName}") }
                }
                val ready = listener != null && listenerOwner?.isBinderAlive == true
                status.value = Status(wss, ready, blocks(context), message = when {
                    !wss -> "需要 WRITE_SECURE_SETTINGS（WSS）权限"
                    !ready -> "需要可用的 ADB / Shizuku / Root 特权服务以独立监听前台应用"
                    blocks(context) -> "局部关闭中，等待确认离开所选应用"
                    else -> "WSS 与独立前台监听已就绪"
                })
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

    /** Called only after the explicit OFF intent is committed; never revive on a later task event. */
    fun onUserStopped(context: Context) {
        revision.incrementAndGet()
        synchronized(A11yRestore) {
            check(state(context).edit().putBoolean("held", false).commit())
        }
        status.value = status.value.copy(held = false, message = "服务已手动停用")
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
                if (state(context).getBoolean("held", false))
                    check(state(context).edit().putBoolean("held", false).commit())
            }
            status.value = status.value.copy(held = false, message = "自动化模式使用同一名单暂停伴生，规则继续运行")
            return
        }
        val configured = settings.scopedServiceEnabled
        if (!configured) {
            if (blocks(context)) resume(context, ticket)
            main.post { KeepAliveService.restoreConfigured(context) }
            return
        }
        if (!status.value.available || !wanted(context)) return
        val power = context.getSystemService(PowerManager::class.java)
        if (!power.isInteractive) return // Unlock event will confirm foreground, never infer departure.
        val foreground = runCatching { topPackage() }.getOrNull()
        if (ticket != revision.get()) return
        when (ScopedServicePolicy.target(foreground, settings.scopedServiceApps())) {
            true -> suspendCurrent(context, ticket)
            false -> if (blocks(context)) resume(context, ticket)
            null -> Unit
        }
    }

    private suspend fun suspendCurrent(context: Context, ticket: Long) {
        if (AutomationRuntime.isSelected(context) || blocks(context) || ticket != revision.get() || !wanted(context) || !SkipService.canWriteSecure(context)) return
        withContext(Dispatchers.Main) { KeepAliveService.restoreConfigured(context) }
        withTimeout(5_000L) {
            suspendCancellableCoroutine<Unit> { continuation -> KeepAliveService.whenReady(continuation) }
        }
        if (ticket != revision.get()) return
        // Invalidate first, even if an older recovery currently owns the settings lock.
        A11yRestore.invalidateRecovery()
        // Commit temporary intent before any asynchronous teardown or settings observers.
        synchronized(A11yRestore) {
            if (AutomationRuntime.isSelected(context) || ticket != revision.get() || !wanted(context) || !configured(context)) return
            check(state(context).edit().putBoolean("held", true).commit())
        }
        status.value = status.value.copy(held = true, message = "局部关闭中，离开所选应用后恢复")
        PrivilegedKeepAlive.stop()
        withContext(Dispatchers.Main) {
            if (!AutomationRuntime.isSelected(context)) SkipService.instance?.suspendForScopedClose()
        }
        // Remove only our components. A concurrently bound/restarting service cannot remain listed.
        synchronized(A11yRestore) {
            if (AutomationRuntime.isSelected(context)) {
                check(state(context).edit().putBoolean("held", false).commit())
                return
            }
            val cr = context.contentResolver
            val old = android.provider.Settings.Secure.getString(cr, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                .orEmpty().split(':').filter { it.isNotBlank() && it != "null" }
            val own = setOf("com.google.android.accessibility.selecttospeak.SelectToSpeakService",
                "com.sheepskip.app.SkipService", "com.sheepskip.app/com.google.android.accessibility.selecttospeak.SelectToSpeakServiceCompanion")
            val next = old.filterNot {
                val c = android.content.ComponentName.unflattenFromString(it)
                c?.packageName == context.packageName && c.className in own
            }
            if (next != old) check(android.provider.Settings.Secure.putString(cr,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next.joinToString(":")))
        }
        KeepAliveDiagnostics.record(context, "scoped_suspend", result = "accessibility")
        // If the foreground changed during teardown, one fresh metadata read finishes the handoff.
        if (ticket != revision.get()) changed()
    }

    private suspend fun resume(context: Context, ticket: Long) {
        if (ticket != revision.get() || !SkipService.canWriteSecure(context)) return
        val desired = ScopedServicePolicy.mayResume(A11yRestore.isExplicitOff(context), Settings(context).silentMode, true)
        synchronized(A11yRestore) {
            if (ticket != revision.get()) return
            check(state(context).edit().putBoolean("held", false).commit())
        }
        status.value = status.value.copy(held = false, message = if (desired) "已离开所选应用，正在恢复" else "已停止，不自动恢复")
        if (desired) {
            if (AutomationRuntime.isSelected(context)) AutomationRuntime.start(context, explicit = false)
            else A11yRestore.restoreAsync(context)
        }
        KeepAliveDiagnostics.record(context, "scoped_resume", result = "requested=$desired")
    }
}
