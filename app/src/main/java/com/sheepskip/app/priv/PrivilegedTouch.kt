package com.sheepskip.app.priv

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.sheepskip.app.engine.checkGkdActionGuard
import com.sheepskip.app.data.RunLog
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import priv.kit.core.Privilege as BinderPrivilege
import priv.kit.core.PrivilegeServerInfo
import priv.kit.input.PrivilegeInput

/** Privileged input only. It never registers UiAutomation or reads a window/node. */
internal object PrivilegedTouch {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val startLock = Mutex()
    private var initialized = false
    @Volatile private var enabled = true
    @Volatile private var generation = 0L
    @Volatile private var ready: Transport? = null
    @Volatile private var app: Context? = null
    private fun notifyInputChanged() { app?.let(com.sheepskip.app.A11yRestore::reconcileInputService) }
    private class Transport(val server: PrivilegeServerInfo, val input: PrivilegeInput)
    val available: Boolean get() = enabled && ready?.server?.lifecycleBinder?.isBinderAlive == true

    @Synchronized fun initialize(context: Context) {
        app = context.applicationContext
        if (initialized || Build.VERSION.SDK_INT < 26) return
        initialized = true
        scope.launch {
            AutomationConnection.enableHiddenApiAccess()
            BinderPrivilege.serverState.collect { server ->
                refresh(server)
                PrivilegeService.rootServerChanged(context.applicationContext, server)
            }
        }
    }

    @Synchronized private fun refresh(server: PrivilegeServerInfo?) {
        ready = null
        if (server != null && enabled && app?.let { PrivilegeService.setupTicket(it) } != null) runCatching {
            if (BinderPrivilege.checkServerPermission("android.permission.INJECT_EVENTS") == PackageManager.PERMISSION_GRANTED) {
                val input = PrivilegeInput(PrivilegedSystemServices.require(Context.INPUT_SERVICE))
                if (enabled && runCatching { BinderPrivilege.getServerInfo() }.getOrNull()?.lifecycleBinder === server.lifecycleBinder)
                    ready = Transport(server, input)
            }
        }.onFailure { RunLog.w("PRIV_TOUCH permission unavailable: ${it.javaClass.simpleName}") }
        notifyInputChanged()
    }

    /** Explicit Shizuku start shares the input bootstrap lock, even before accessibility is enabled. */
    internal suspend fun prepareShizukuServer(context: Context, uid: Int, authorized: () -> Boolean): PrivilegeServerInfo? {
        if (Build.VERSION.SDK_INT < 26 || (uid != 0 && uid != 2000)) return null
        return startLock.withLock {
            if (!authorized()) return@withLock null
            AutomationConnection.enableHiddenApiAccess()
            runCatching { BinderPrivilege.connectReadyServer() }
            val existing = BinderPrivilege.serverState.value?.takeIf { it.lifecycleBinder.isBinderAlive }
            val server = existing ?: run {
                if (!authorized()) return@withLock null
                Privilege.exec(context, Privilege.Channel.SHIZUKU, BinderPrivilege.nativeStarterCommand, 15_000L)
                runCatching { BinderPrivilege.connectReadyServer() }
                withTimeoutOrNull(5_000L) {
                    BinderPrivilege.serverState.first { it?.lifecycleBinder?.isBinderAlive == true }
                }
            }
            server?.takeIf { it.uid == uid && it.lifecycleBinder.isBinderAlive && authorized() }
        }
    }

    /** Lifecycle/channel event only. No input, permission popup, polling or root discovery. */
    fun prepare(context: Context, channel: Privilege.Channel, expectedTicket: Long? = null) {
        if (Build.VERSION.SDK_INT < 26 || channel == Privilege.Channel.NONE) return
        initialize(context)
        val privilegeTicket = expectedTicket ?: PrivilegeService.setupTicket(context) ?: return
        val ticket = synchronized(this) {
            if (!PrivilegeService.isCurrent(privilegeTicket)) return
            enabled = true
            generation
        }
        scope.launch {
            startLock.withLock {
                if (!enabled || ticket != generation || !PrivilegeService.isCurrent(privilegeTicket) || available) return@withLock
                runCatching {
                    AutomationConnection.enableHiddenApiAccess()
                    BinderPrivilege.connectReadyServer()
                    if (runCatching { BinderPrivilege.getServerInfo() }.getOrNull() == null) {
                        // Only the explicit Root start requests su; background input never does.
                        if (channel == Privilege.Channel.ROOT) return@withLock
                        repeat(2) {
                            if (!enabled || ticket != generation || !PrivilegeService.isCurrent(privilegeTicket) || PrivilegeService.stoppedByUser) return@withLock
                            val result = Privilege.exec(context, channel, BinderPrivilege.nativeStarterCommand, 15_000L)
                            RunLog.event("privileged_input.start", "attempt" to it + 1,
                                "commandOk" to result.ok, "exitCode" to result.exitCode)
                            // The server may be alive despite a failed bootstrap/closed output pipe.
                            BinderPrivilege.connectReadyServer()
                            val server = withTimeoutOrNull(8_000L) {
                                BinderPrivilege.serverState.first { it?.lifecycleBinder?.isBinderAlive == true }
                            }
                            if (!enabled || ticket != generation || !PrivilegeService.isCurrent(privilegeTicket) || PrivilegeService.stoppedByUser) return@withLock
                            refresh(server)
                            if (available) return@withLock
                        }
                        error("privileged_input_not_ready_after_two_attempts")
                    }
                    if (enabled && ticket == generation) refresh(BinderPrivilege.getServerInfo())
                }.onFailure { RunLog.w("PRIV_TOUCH start failed: ${it.javaClass.simpleName}") }
            }
        }
    }

    /** Rebuild the input client even if the same server survived the home switch. */
    internal fun recheckFromHome(context: Context, ticket: Long, owner: android.os.IBinder, done: (Boolean) -> Unit) {
        initialize(context)
        scope.launch {
            val ok = runCatching {
                startLock.withLock {
                    synchronized(this@PrivilegedTouch) {
                        val server = BinderPrivilege.serverState.value
                        if (!PrivilegeService.isCurrent(ticket) || server == null || server.lifecycleBinder !== owner ||
                            !owner.isBinderAlive) return@synchronized false
                        enabled = true
                        refresh(server)
                        available && ready?.server?.lifecycleBinder === owner
                    }
                }
            }.getOrDefault(false)
            withContext(Dispatchers.Main) { done(ok) }
        }
    }

    /** A surviving server does not imply its old framework input target is alive. */
    @Synchronized fun frameworkRecreated() {
        generation++
        ready = null
        notifyInputChanged()
        if (enabled && initialized) scope.launch {
            startLock.withLock {
                if (enabled) refresh(runCatching { BinderPrivilege.getServerInfo() }.getOrNull())
            }
        }
    }

    @Synchronized fun stop() {
        enabled = false
        generation++
        ready = null
        notifyInputChanged()
    }

    // null: nothing attempted, ordinary accessibility may handle it. false: never replay input.
    private suspend fun inject(action: String, vararg fields: Pair<String, Any?>, block: suspend (PrivilegeInput) -> Unit): Boolean? {
        val owner = ready ?: return null
        if (!enabled || !owner.server.lifecycleBinder.isBinderAlive) {
            synchronized(this) { if (ready === owner) ready = null }
            notifyInputChanged()
            return null // Nothing submitted; the service handoff handles future matches.
        }
        val permitted = runCatching {
            BinderPrivilege.checkServerPermission("android.permission.INJECT_EVENTS") == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!permitted) { if (ready === owner) ready = null; notifyInputChanged(); return null }
        checkGkdActionGuard()
        return try {
            withContext(NonCancellable) {
                checkGkdActionGuard()
                if (!enabled || ready !== owner) throw CancellationException("privileged_input_owner_changed")
                block(owner.input)
            }
            RunLog.event("input.privileged", "action" to action, "success" to true, *fields)
            true
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            if (ready === owner) ready = null
            notifyInputChanged()
            RunLog.event("input.privileged", "action" to action, "success" to false, *fields)
            RunLog.w("PRIV_TOUCH input failed: ${error.javaClass.simpleName}")
            false
        }
    }

    suspend fun tap(x: Float, y: Float, duration: Long): Boolean? =
        inject("tap", "x" to x, "y" to y, "durationMs" to duration, "displayId" to android.view.Display.DEFAULT_DISPLAY) {
            it.tap(x, y, durationMillis = duration)
        }
    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, duration: Long): Boolean? =
        inject("swipe") { it.swipe(x1, y1, x2, y2, duration) }
    suspend fun back(): Boolean? = inject("back") { it.keyEvent(android.view.KeyEvent.KEYCODE_BACK) }
}
