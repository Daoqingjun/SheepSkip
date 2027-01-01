package com.sheepskip.app.priv

import android.content.Context
import android.os.IBinder
import com.sheepskip.app.KeepAliveDiagnostics
import com.sheepskip.app.priv.Privilege.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import priv.kit.core.Privilege as BinderPrivilege
import priv.kit.core.PrivilegeServerInfo
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** A previous successful start selects the route. It never proves a current grant. */
internal fun homePrivilegeChannel(stopped: Boolean, active: String?, saved: String?,
    previousAdb: Boolean, previousRoot: Boolean): Channel = when {
    stopped -> Channel.NONE
    active == "Shizuku" -> Channel.SHIZUKU
    active == "ADB" -> Channel.ADB
    saved != null -> Channel.entries.firstOrNull { it.name == saved } ?: Channel.NONE
    previousAdb -> Channel.ADB
    active == "Root" || previousRoot -> Channel.ROOT
    else -> Channel.NONE
}

internal fun homeInputReady(current: Boolean, owner: Any, connected: Any?, alive: Boolean, inputReady: Boolean) =
    current && owner === connected && alive && inputReady

internal fun stoppablePrivilegeSource(running: Boolean, source: String?, adbStarting: Boolean): String? =
    source?.takeIf { running && !adbStarting && (it == "ADB" || it == "Shizuku") }

/** A tab disconnect must respect the existing stop intent, not merely close the ADB client. */
internal fun stopSelectedPrivilege(running: Boolean, source: String?, stoppingAdb: Boolean,
    stop: () -> Unit, stopAdb: () -> Unit) {
    if (stoppablePrivilegeSource(running, source, stoppingAdb) != null) stop()
    else if (stoppingAdb) stopAdb()
}

internal fun canReuseShell(owner: Any, connected: Any?, uid: Int, pid: Int, connectedPid: Int?,
    alive: Boolean, current: Boolean, authorized: Boolean, commandUid: Int?) =
    owner === connected && uid == 2000 && pid > 0 && pid == connectedPid && alive && current &&
        authorized && commandUid == uid

/** Only a verified, process-local session can survive loss of its external transport. */
internal class ShizukuHandoff<T : Any>(val ticket: Long, val uid: Int, val external: T, val owner: T) {
    fun accepts(current: Boolean, externalAlive: Boolean, liveOwner: T?, liveUid: Int?, alive: Boolean) =
        current && !externalAlive && alive && liveOwner === owner && liveUid == uid && (uid == 0 || uid == 2000)
}

/**
 * 特权服务的状态与启动日志。
 *
 * 页面形态参照 GKD 的 priv 模块（「特权服务」页）：状态卡 + 通道页签 + 启动 + 启动日志。
 *
 * 无线 ADB 负责启动；运行期间由 priv-kit Binder 承接命令、自动化和特权输入。
 */
object PrivilegeService {
    @Volatile private var shizukuSession: ShizukuHandoff<IBinder>? = null
    private val intentLock = Any()
    private val intentGeneration = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var app: Context? = null
    private var stopped by mutableStateOf(false)
    internal val stoppedByUser: Boolean get() = stopped
    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    fun initialize(context: Context) = synchronized(intentLock) {
        if (app == null) {
            app = context.applicationContext
            main.post { observeWifi(context.applicationContext) }
            stopped = context.getSharedPreferences("priv_auto_grant", Context.MODE_PRIVATE)
                .getBoolean("service_stopped", false)
        }
    }

    internal fun setupTicket(context: Context): Long? {
        initialize(context)
        return synchronized(intentLock) { if (stopped) null else intentGeneration.get() }
    }

    internal fun isCurrent(ticket: Long): Boolean = !stopped && intentGeneration.get() == ticket

    /** Short intent lock only; never wait for Binder or a subprocess here. */
    internal fun beginStart(context: Context): Long {
        initialize(context)
        return synchronized(intentLock) {
            val previous = shizukuSession?.takeIf { isCurrent(it.ticket) && running && source == "Shizuku" }
            val ticket = intentGeneration.incrementAndGet()
            // A failed attempt must leave the verified local handoff on the current generation.
            shizukuSession = previous?.let { ShizukuHandoff(ticket, it.uid, it.external, it.owner) }
            stopped = false
            app?.getSharedPreferences("priv_auto_grant", Context.MODE_PRIVATE)?.edit()
                ?.putBoolean("service_stopped", false)?.apply()
            ticket
        }
    }

    internal fun rootServerChanged(context: Context, server: priv.kit.core.PrivilegeServerInfo?) {
        val ticket = setupTicket(context) ?: return
        val active = shizukuSession
        if (active != null && (server?.lifecycleBinder !== active.owner || !active.owner.isBinderAlive)) {
            main.post {
                if (shizukuSession === active && BinderPrivilege.serverState.value?.lifecycleBinder !== active.owner) {
                    shizukuSession = null
                    shizukuDisconnected()
                }
            }
        }
        if (server?.uid == 0 && server.lifecycleBinder.isBinderAlive) {
            Privilege.autoGrantWriteSecure(context, "root_server_connected")
        } else main.post {
            val live = priv.kit.core.Privilege.serverState.value
            if (isCurrent(ticket) && source == "Root" &&
                (live?.uid != 0 || !live.lifecycleBinder.isBinderAlive)) { running = false; source = null }
            if (isCurrent(ticket)) {
                refreshAdbState()
                if (live?.uid == 2000) reconcileLocalShell(context)
            }
        }
    }

    internal fun publishRoot(ticket: Long, server: PrivilegeServerInfo, selected: Boolean = false) {
        main.post {
            if (isCurrent(ticket) && server.uid == 0 && server.lifecycleBinder.isBinderAlive &&
                BinderPrivilege.serverState.value?.lifecycleBinder === server.lifecycleBinder &&
                (selected || source == null || source == "Root") && !adbStarting) {
                adbOwner = null
                shizukuSession = null
                if (selected) app?.let { rememberChannel(it, ticket, Channel.ROOT) }
                val wasRunning = running && source == "Root"
                running = true
                source = "Root"
                if (!wasRunning) log("已复用 Root 特权服务（uid=0）；权限配置分别回读")
            }
        }
    }

    /** 是否已连上特权通道。 */
    var running by mutableStateOf(false)
        private set

    /** 通道来源：Root / Shizuku / ADB。 */
    var source by mutableStateOf<String?>(null)
        private set

    /** 启动日志（页面上的那块深色代码框）。 */
    private val _logs = mutableStateListOf<String>()
    val logs: List<String> get() = _logs

    fun log(line: String) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            main.post { log(line) }
            return
        }
        _logs.add(0, line)
        while (_logs.size > 60) _logs.removeAt(_logs.size - 1)
    }

    fun clearLogs() {
        _logs.clear()
    }

    /** 状态卡上那句「已启动 / 未启动」。 */
    fun stateText(): String = if (running) "已启动" else "未启动"

    /** 状态卡上那句「来源：xxx」。 */
    fun sourceText(): String = when {
        running && source != null -> "来源：$source"
        else -> "就绪"
    }

    /**
     * 启动 Root 通道：确认 su 可用、真的拿到 uid=0 才算连上。
     *
     * su 第一次调用可能弹授权框（Magisk / KernelSU），那一瞬间会阻塞，所以放到后台线程。
     */
    fun startRoot(context: Context, onDone: (Boolean) -> Unit) {
        val app = context.applicationContext
        initialize(app)
        // A confirmed live Root connection is already authorized. Repeated starts must
        // not reset state or clear a newer stop; only an explicit resume opens a new intent.
        val existing = Privilege.liveRootServer()
        val existingTicket = setupTicket(app)
        if (existing != null && existingTicket != null) {
            publishRoot(existingTicket, existing, selected = true)
            Privilege.autoGrantWriteSecure(app, "channel_connected", existingTicket)
            main.post { onDone(isCurrent(existingTicket) && source == "Root" && existing.lifecycleBinder.isBinderAlive &&
                BinderPrivilege.serverState.value?.lifecycleBinder === existing.lifecycleBinder) }
            return
        }
        val ticket = beginStart(app)
        startRootWithTicket(app, ticket, onDone)
    }

    private fun startRootWithTicket(app: Context, ticket: Long, onDone: (Boolean) -> Unit) {
        if (!isCurrent(ticket)) { onDone(false); return }
        log("启动来源：Root")
        Thread {
            val server = runCatching {
                AutomationConnection.enableHiddenApiAccess()
                Privilege.liveRootServer(connect = true) ?: run {
                    check(isCurrent(ticket)) { "启动已取消" }
                    check(BinderPrivilege.serverState.value?.lifecycleBinder?.isBinderAlive != true) {
                        "现有本地服务仍在运行，已保留原通道。切换 Root 前请先停止原服务"
                    }
                    val result = Privilege.exec(app, Privilege.Channel.ROOT,
                        priv.kit.core.Privilege.nativeStarterCommand, 15_000L)
                    check(isCurrent(ticket)) { "启动已取消" }
                    // A failed output pipe can coexist with a live bootstrap; verify Binder.
                    runCatching { priv.kit.core.Privilege.connectReadyServer() }
                    kotlinx.coroutines.runBlocking {
                        kotlinx.coroutines.withTimeout(8_000L) {
                            priv.kit.core.Privilege.serverState.first {
                                it?.uid == 0 && it.lifecycleBinder.isBinderAlive
                            }!!
                        }
                    }.also { if (!result.ok) log("Root 启动命令返回异常，已核验存活 uid0 服务") }
                }
            }.onFailure { log("Root 启动未完成：${it.message ?: it.javaClass.simpleName}") }.getOrNull()
            if (server != null && isCurrent(ticket)) {
                app.getSharedPreferences("priv_auto_grant", Context.MODE_PRIVATE).edit()
                    .putBoolean("root_authorized", true).apply()
                publishRoot(ticket, server, selected = true)
                Privilege.autoGrantWriteSecure(app, "channel_connected", ticket)
            }
            main.post { onDone(server != null && isCurrent(ticket) && source == "Root" &&
                server.lifecycleBinder.isBinderAlive && BinderPrivilege.serverState.value?.lifecycleBinder === server.lifecycleBinder) }
        }.apply { name = "privilege-root-start" }.start()
    }

    /**
     * 启动 Shizuku 通道（外部 tab）。
     *
     * 「已授权」看的是 Shizuku 侧给不给羊跳跳权限；权限过了才谈得上执行命令。
     */
    fun startShizuku(context: Context, onDone: (Boolean) -> Unit) {
        startShizukuWithTicket(context, beginStart(context), onDone)
    }

    private fun startShizukuWithTicket(context: Context, ticket: Long, onDone: (Boolean) -> Unit) {
        if (!isCurrent(ticket)) { onDone(false); return }
        log("启动来源：Shizuku")
        if (!Privilege.shizukuReady()) {
            log("Shizuku 不可用：没装、没运行，或还没给羊跳跳授权")
            onDone(false)
            return
        }
        val external = rikka.shizuku.Shizuku.getBinder()
        val uid = Privilege.shizukuUid()
        fun authorized() = isCurrent(ticket) && external != null && external.isBinderAlive &&
            rikka.shizuku.Shizuku.getBinder() === external && Privilege.shizukuReady() && Privilege.shizukuUid() == uid
        if (uid < 0) {
            log("Shizuku 已授权，但服务身份未就绪（uid=$uid），未启动；请待服务就绪后重试")
            onDone(false)
            return
        }
        val who = when (uid) {
            0 -> "root 身份"
            2000 -> "adb 身份"
            else -> "uid=$uid"
        }
        log("Shizuku 已授权（$who）")
        val r = Privilege.exec(
            null, Privilege.Channel.SHIZUKU, "id", 10_000L
        )
        log("id → ${r.output.ifEmpty { r.error ?: "(无输出)" }}")
        if (!r.ok || external == null || !authorized() || !Regex("(?:^|\\s)uid=$uid(?:\\D|$)").containsMatchIn(r.output)) {
            log(when {
                !isCurrent(ticket) -> "Shizuku 启动已取消"
                !r.ok -> "Shizuku 命令验证失败（exit=${r.exitCode}）"
                external == null || !authorized() -> "Shizuku 连接、授权或服务身份已变化，未启动"
                else -> "Shizuku 服务身份与命令身份不一致（预期 uid=$uid），未启动"
            })
            onDone(false)
            return
        }
        val local = runCatching {
            runBlocking { PrivilegedTouch.prepareShizukuServer(context.applicationContext, uid, ::authorized) }
        }.onFailure { log("本地服务未就绪：${it.javaClass.simpleName}") }.getOrNull()
        if (!authorized()) { onDone(false); return }
        main.post {
            if (!isCurrent(ticket) || !external.isBinderAlive || rikka.shizuku.Shizuku.getBinder() !== external) {
                onDone(false)
                return@post
            }
            val ready = local?.takeIf { it.uid == uid && it.lifecycleBinder.isBinderAlive &&
                BinderPrivilege.serverState.value?.lifecycleBinder === it.lifecycleBinder }
            if (ready == null && running && source != "Shizuku") {
                log("Shizuku 本地服务未就绪，已保留原通道")
                onDone(false)
                return@post
            }
            rememberChannel(context, ticket, Channel.SHIZUKU)
            adbOwner = null
            shizukuSession = ready?.let { ShizukuHandoff(ticket, uid, external, it.lifecycleBinder) }
            running = true
            source = "Shizuku"
            Privilege.autoGrantWriteSecure(context, "channel_connected", ticket)
            log(if (ready != null) "已连接，本地特权服务已就绪" else "已连接 Shizuku，本地服务未就绪，暂不支持断链接管")
            onDone(true)
        }
    }

    internal fun localShizukuServer(): PrivilegeServerInfo? {
        val session = shizukuSession ?: return null
        if (source != "Shizuku" || !running || rikka.shizuku.Shizuku.getBinder()?.isBinderAlive == true) return null
        return BinderPrivilege.serverState.value?.takeIf {
            session.accepts(isCurrent(session.ticket), session.external.isBinderAlive,
                it.lifecycleBinder, it.uid, it.lifecycleBinder.isBinderAlive)
        }
    }

    internal fun shizukuDisconnected() {
        val ticket = intentGeneration.get()
        main.post {
            if (!isCurrent(ticket) || source != "Shizuku" || rikka.shizuku.Shizuku.getBinder()?.isBinderAlive == true) return@post
            val local = localShizukuServer()
            if (local == null) {
                shizukuSession = null
                running = false
                source = null
                log("Shizuku 连接已断开，本地服务不可用")
            } else {
                log("Shizuku 连接已断开，已由本地特权服务接管")
                app?.let { Privilege.autoGrantWriteSecure(it, "channel_connected", ticket) }
            }
        }
    }

    /** A replacement external Binder must not inherit the previous grant or change shell/root identity. */
    internal fun shizukuReceived() {
        val previous = shizukuSession ?: run {
            main.post { app?.let { reconcileLocalShell(it) } }
            return
        }
        val incoming = rikka.shizuku.Shizuku.getBinder() ?: return
        if (previous.external === incoming) return
        shizukuSession = null
        Thread({
            if (!isCurrent(previous.ticket) || !Privilege.shizukuReady() || Privilege.shizukuUid() != previous.uid) return@Thread
            main.post {
                if (isCurrent(previous.ticket) && running && source == "Shizuku" &&
                    incoming.isBinderAlive && rikka.shizuku.Shizuku.getBinder() === incoming &&
                    previous.owner.isBinderAlive && BinderPrivilege.serverState.value?.lifecycleBinder === previous.owner) {
                    shizukuSession = ShizukuHandoff(previous.ticket, previous.uid, incoming, previous.owner)
                }
            }
        }, "shizuku-recheck").start()
    }

    internal fun shizukuPermissionDenied() {
        if (source != "Shizuku") return
        val ticket = intentGeneration.get()
        shizukuSession = null
        main.post { if (isCurrent(ticket) && source == "Shizuku") stop("Shizuku") }
    }

    private fun adbPrefs(context: Context) = context.getSharedPreferences("adb_pairing", Context.MODE_PRIVATE)

    internal fun hasAdbRecoveryIntent(context: Context): Boolean =
        setupTicket(context) != null && adbPrefs(context).getBoolean("last_start_adb", false)

    internal fun rememberChannel(context: Context, ticket: Long, channel: Channel) = synchronized(intentLock) {
        if (isCurrent(ticket) && channel != Channel.NONE) adbPrefs(context).edit()
            .putString("last_channel", channel.name).putBoolean("last_start_adb", channel == Channel.ADB).apply()
    }

    internal data class HomeConnection(val ticket: Long, val channel: Channel, val owner: IBinder)
    private var homeStarting = false

    /** Called only by the user's ON gesture. Never clear a separate service stop or switch providers. */
    internal fun resumeFromHome(context: Context, done: (Boolean, HomeConnection?) -> Unit) {
        val app = context.applicationContext
        val ticket = setupTicket(app)
        val prefs = adbPrefs(app)
        val channel = homePrivilegeChannel(ticket == null, source.takeIf { running },
            prefs.getString("last_channel", null), prefs.getBoolean("last_start_adb", false),
            app.getSharedPreferences("priv_auto_grant", Context.MODE_PRIVATE).getBoolean("root_authorized", false))
        if (ticket == null || homeStarting || adbStarting || adbStopping) { done(false, null); return }
        if (channel == Channel.NONE) { done(true, null); return }
        homeStarting = true
        fun finish(ok: Boolean) {
            main.post {
                val server = if (!ok || !isCurrent(ticket)) null else when (channel) {
                    Channel.ROOT -> Privilege.liveRootServer()
                    Channel.ADB -> localAdbServer()
                    Channel.SHIZUKU -> BinderPrivilege.serverState.value?.takeIf {
                        val session = shizukuSession
                        session != null && session.ticket == ticket && session.owner === it.lifecycleBinder && session.uid == it.uid
                    }
                    Channel.NONE -> null
                }
                val owner = server?.lifecycleBinder?.takeIf { it.isBinderAlive }
                if (owner == null) {
                    homeStarting = false
                    KeepAliveDiagnostics.record(app, "home_privilege", channel.name, "unavailable")
                    done(false, null)
                } else PrivilegedTouch.recheckFromHome(app, ticket, owner) { ready ->
                    homeStarting = false
                    val live = homeInputReady(isCurrent(ticket), owner, BinderPrivilege.serverState.value?.lifecycleBinder,
                        owner.isBinderAlive, ready && PrivilegedTouch.available)
                    if (live) rememberChannel(app, ticket, channel)
                    KeepAliveDiagnostics.record(app, "home_privilege", channel.name, if (live) "input_ready" else "input_unavailable")
                    done(live, if (live) HomeConnection(ticket, channel, owner) else null)
                }
            }
        }
        when (channel) {
            Channel.ROOT -> if (Privilege.liveRootServer() != null) startRoot(app, ::finish)
                else startRootWithTicket(app, ticket, ::finish)
            Channel.SHIZUKU -> if (localShizukuServer() != null) finish(true) else Thread({
                runCatching { startShizukuWithTicket(app, ticket, ::finish) }.onFailure { finish(false) }
            }, "home-shizuku").start()
            Channel.ADB -> Thread({
                runCatching { BinderPrivilege.connectReadyServer() }
                val paired = runCatching { AdbKey.hasStoredIdentity(app) }.getOrDefault(false)
                val existing = BinderPrivilege.serverState.value?.takeIf { server ->
                    !adbAvailable() && verifyShell(server) { isCurrent(ticket) && savedAdbOwner(app, server) }
                }
                main.post {
                    if (!isCurrent(ticket)) { finish(false); return@post }
                    if (existing != null && existing.lifecycleBinder.isBinderAlive && savedAdbOwner(app, existing) &&
                        BinderPrivilege.serverState.value?.lifecycleBinder === existing.lifecycleBinder) publishAdb(existing)
                    if (!adbAvailable() && (!paired || !hasAdbRecoveryIntent(app))) { finish(false); return@post }
                    startAdb(app, port = null, recovery = { isCurrent(ticket) }, allowTemporaryEnable = false) { ok, _ -> finish(ok) }
                }
            }, "home-adb").start()
            Channel.NONE -> finish(false)
        }
    }

    internal fun recoverAdb(context: Context, reason: String, stillNeeded: () -> Boolean) {
        adbMain.post {
            if (adbStarting || AdbPairService.running || !stillNeeded() ||
                !hasAdbRecoveryIntent(context) || stoppedByUser || !AdbKey.hasStoredIdentity(context)) return@post
            if (android.os.Build.VERSION.SDK_INT < 30 ||
                context.getSystemService(android.os.PowerManager::class.java)?.isInteractive != true ||
                context.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked != false ||
                !AdbDiscovery.hasLocalNetworkPermission(context)) return@post
            val now = android.os.SystemClock.elapsedRealtime()
            if (now < adbRecoveryAllowedAt) return@post
            val action = WirelessDebuggingSettings.prepareRecovery(context)
            com.sheepskip.app.KeepAliveDiagnostics.record(context, "adb_recovery", reason, action.name.lowercase())
            if (action == WirelessDebuggingSettings.RecoveryAction.WAIT) return@post
            startAdb(context, port = null, recovery = stillNeeded,
                allowTemporaryEnable = false) { ok, _ ->
                adbRecoveryAllowedAt = if (ok) 0L else android.os.SystemClock.elapsedRealtime() + 3_000L
                com.sheepskip.app.KeepAliveDiagnostics.record(context, "adb_recovery", reason,
                    if (ok) "local_server_connected" else "local_server_failed")
                if (ok) AutomationRuntime.checkEvent(context, "channel_connected")
            }
        }
    }

    private val adbMain = android.os.Handler(android.os.Looper.getMainLooper())
    private var adbRecoveryAllowedAt = 0L
    internal fun onAdbOpportunity(context: Context, reason: String) {
        if (reason !in setOf("user_present", "user_unlocked", "activity_resume", "wifi_available", "screen_on")) return
        val app = context.applicationContext
        if (!hasAdbRecoveryIntent(app) || stoppedByUser) return
        if (AutomationRuntime.isSelected(app)) {
            if (reason == "wifi_available") AutomationRuntime.checkEvent(app, reason)
            return
        }
        recoverAdb(app, reason) {
            hasAdbRecoveryIntent(app) && !AutomationRuntime.isSelected(app) &&
                !com.sheepskip.app.A11yRestore.isExplicitOff(app) &&
                !ScopedServiceController.blocks(app) && source != "Root" && source != "Shizuku"
        }
    }

    private fun observeWifi(context: Context) {
        val request = android.net.NetworkRequest.Builder()
            .addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI).build()
        runCatching {
            context.getSystemService(android.net.ConnectivityManager::class.java)
                ?.registerNetworkCallback(request, object : android.net.ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: android.net.Network) {
                        adbMain.post { onAdbOpportunity(context, "wifi_available") }
                    }
                })
        }.onFailure { log("无法监听 Wi-Fi 恢复，将在解锁时检查连接") }
    }
    private var adbDiscovery: AdbDiscovery? = null
    @Volatile private var adbGeneration = 0L
    private var adbDone: ((Boolean, String) -> Unit)? = null
    private var adbTimeout: Runnable? = null
    private var adbDiscoveryRetry: Runnable? = null
    private var adbRestoreWireless = false
    private var adbWorker: Thread? = null
    private var adbStopping = false
    private var adbRestoring = false
    @Volatile private var adbOwner: IBinder? = null
    var adbStarting by mutableStateOf(false)
        private set

    internal fun localAdbServer(): PrivilegeServerInfo? {
        val owner = adbOwner ?: return null
        if (!owner.isBinderAlive || stoppedByUser) return null
        return BinderPrivilege.serverState.value?.takeIf { it.lifecycleBinder === owner && it.uid == 2000 }
    }

    internal fun adbAvailable(): Boolean = localAdbServer() != null

    private fun bootCount(context: Context): Int? = runCatching {
        android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT)
    }.getOrNull()

    private fun savedAdbOwner(context: Context, server: PrivilegeServerInfo): Boolean {
        val prefs = adbPrefs(context)
        return hasAdbRecoveryIntent(context) && prefs.getInt("local_server_pid", -1) == server.pid &&
            bootCount(context)?.let { it == prefs.getInt("local_server_boot", -1) } == true
    }

    /** The app's priv-kit handshake, the authorized route and the live command must all agree. */
    private fun verifyShell(server: PrivilegeServerInfo, allowed: () -> Boolean): Boolean = runCatching {
        val owner = server.lifecycleBinder
        if (!allowed() || server.uid != 2000 || !owner.isBinderAlive ||
            BinderPrivilege.getServerInfo().lifecycleBinder !== owner) return false
        val uid = runBlocking {
            withTimeoutOrNull(2_500L) {
                val process = BinderPrivilege.startCommand(priv.kit.core.command.PrivilegeCommand(
                    listOf("/system/bin/id", "-u"), emptyMap(), null), 1_500L)
                try {
                    val r = process.awaitResult(128)
                    if (r.exitCode == 0 && !r.stdoutTruncated) r.stdout.toString(Charsets.UTF_8).trim().toIntOrNull() else null
                } finally { process.close() }
            }
        }
        val live = BinderPrivilege.serverState.value
        canReuseShell(owner, live?.lifecycleBinder, server.uid, server.pid, live?.pid, owner.isBinderAlive,
            live?.uid == server.uid, allowed(), uid)
    }.getOrDefault(false)

    private var checkingShell: IBinder? = null

    /** Reconcile an existing app Binder only. Never start a provider or infer a grant from last_channel. */
    internal fun reconcileLocalShell(context: Context) {
        val app = context.applicationContext
        if (stoppedByUser) return
        val ticket = setupTicket(app) ?: return
        val server = BinderPrivilege.serverState.value ?: return
        val owner = server.lifecycleBinder
        if (running || adbStarting || adbStopping || server.uid != 2000 || !owner.isBinderAlive || checkingShell === owner) return
        val route = adbPrefs(app).getString("last_channel", null)
        val adb = savedAdbOwner(app, server)
        if (!adb && route != Channel.SHIZUKU.name) return
        checkingShell = owner
        Thread({
            val external = if (adb) null else rikka.shizuku.Shizuku.getBinder()
            val verified = verifyShell(server) {
                isCurrent(ticket) && (if (adb) savedAdbOwner(app, server) else external != null && external.isBinderAlive &&
                    external === rikka.shizuku.Shizuku.getBinder() && Privilege.shizukuReady() && Privilege.shizukuUid() == server.uid)
            }
            main.post {
                if (checkingShell === owner) checkingShell = null
                if (!verified || !isCurrent(ticket) || running || adbStarting || adbStopping || !owner.isBinderAlive ||
                    BinderPrivilege.serverState.value?.lifecycleBinder !== owner || adbPrefs(app).getString("last_channel", null) != route) return@post
                if (adb && savedAdbOwner(app, server)) publishAdb(server)
                else if (external != null && external.isBinderAlive && external === rikka.shizuku.Shizuku.getBinder()) {
                    shizukuSession = ShizukuHandoff(ticket, server.uid, external, owner)
                    running = true
                    source = "Shizuku"
                } else return@post
                log("已核验并恢复本地服务，来源=$source，PID=${server.pid}")
                Privilege.autoGrantWriteSecure(app, "channel_connected", ticket)
            }
        }, "priv-reconcile").start()
    }

    private fun publishAdb(server: PrivilegeServerInfo) {
        shizukuSession = null
        val owner = server.lifecycleBinder
        adbOwner = owner
        running = true
        source = "ADB"
        runCatching { owner.linkToDeath({ adbMain.post { refreshAdbState() } }, 0) }
            .onFailure { adbMain.post { refreshAdbState() } }
    }

    private fun restoreWirelessAfterAdb(context: Context, done: (Boolean) -> Unit) {
        if (!adbRestoreWireless) { done(true); return }
        adbRestoreWireless = false
        adbRestoring = true
        WirelessDebuggingSettings.restoreOffAfterStartup(context, adbMain) { restored ->
            adbRestoring = false
            log(if (restored) "已恢复无线调试为关闭" else "无线调试关闭未确认，请检查系统开关")
            done(restored)
        }
    }

    private var startupHotspot: android.net.wifi.WifiManager.LocalOnlyHotspotReservation? = null

    internal fun needsStartupHotspot(context: Context, report: Boolean = false): Boolean {
        if (!WirelessDebuggingSettings.HOTSPOT_ENABLED) return false
        fun skip(reason: String): Boolean {
            if (report) log("跳过临时热点：$reason")
            return false
        }
        if (android.os.Build.VERSION.SDK_INT < 33) return skip("需要 Android 13 或以上")
        if (adbAvailable() || adbStarting ||
            BinderPrivilege.serverState.value?.let { it.uid == 0 && it.lifecycleBinder.isBinderAlive } == true)
            return skip("已有服务或正在启动")
        val wifi = WirelessDebuggingSettings.wifiConnected(context)
        val paired = adbPrefs(context).getBoolean("paired", false) && AdbKey.hasStoredIdentity(context)
        val wireless = WirelessDebuggingSettings.enabled(context)
        val wss = com.sheepskip.app.SkipService.canWriteSecure(context)
        if (WirelessDebuggingSettings.useStartupHotspot(android.os.Build.VERSION.SDK_INT, paired, wifi, wireless, wss)) return true
        return skip("WLAN=$wifi，无线调试=$wireless，配对身份=$paired，WSS=$wss")
    }

    private fun stopAdbDiscovery() {
        val hotspot = startupHotspot
        startupHotspot = null
        runCatching { hotspot?.close() }.onFailure { log("本地热点释放未确认") }
        adbDiscoveryRetry?.let(adbMain::removeCallbacks)
        adbDiscoveryRetry = null
        adbDiscovery?.stop()
        adbDiscovery = null
        adbTimeout?.let(adbMain::removeCallbacks)
        adbTimeout = null
    }

    /** 仅启动时发现连接端口；不复用配对端口、不通过 root 或外部服务兜底。 */
    fun startAdb(context: Context, port: Int? = null, onDone: (Boolean, String) -> Unit = { _, _ -> }) =
        startAdb(context, port, recovery = null, allowTemporaryEnable = true, onDone = onDone)

    private fun startAdb(
        context: Context,
        port: Int?,
        recovery: (() -> Boolean)?,
        allowTemporaryEnable: Boolean,
        onDone: (Boolean, String) -> Unit
    ) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            adbMain.post { startAdb(context, port, recovery, allowTemporaryEnable, onDone) }
            return
        }
        if (adbStarting && !adbStopping && context is AdbPairService && adbDone != null) {
            val previous = adbDone
            adbDone = { ok, message ->
                try { previous?.invoke(ok, message) } finally { onDone(ok, message) }
            }
            log("已配对，等待当前 ADB 启动结果")
            return
        }
        if (AdbPairService.hotspotRunning && context !is AdbPairService) {
            onDone(false, "临时热点正在等待网络确认或配对，请完成当前步骤")
            return
        }
        if (adbStarting || adbStopping || adbRestoring || adbWorker != null) {
            onDone(false, "ADB 正在启动或停止，请稍候")
            return
        }
        val app = context.applicationContext
        val ticket = if (recovery == null) beginStart(app) else setupTicket(app) ?: return
        // A live local server does not mean the wireless port survived a network change.
        // On lifecycle recovery, re-establish only the transport, never spawn a second server.
        val keepServer = if (adbAvailable() && recovery != null) localAdbServer() else null
        if (adbAvailable() && keepServer == null) {
            if (recovery == null) rememberChannel(app, ticket, Channel.ADB)
            running = true
            source = "ADB"
            Privilege.autoGrantWriteSecure(app, "channel_connected", ticket)
            onDone(true, "ADB 特权服务已启动")
            return
        }
        if (BinderPrivilege.serverState.value?.let { it.uid == 0 && it.lifecycleBinder.isBinderAlive } == true) {
            val message = "现有 Root 服务仍连接，未启动第二个 ADB 服务"
            log(message)
            onDone(false, message)
            return
        }
        if (android.os.Build.VERSION.SDK_INT < 30) {
            onDone(false, "无线 ADB 需要 Android 11 或更高版本")
            return
        }
        if (!AdbDiscovery.hasLocalNetworkPermission(app)) {
            log(AdbDiscovery.LOCAL_NETWORK_REQUIRED)
            onDone(false, AdbDiscovery.LOCAL_NETWORK_REQUIRED)
            return
        }
        val localOnly = recovery == null && allowTemporaryEnable && port == null &&
            context !is AdbPairService && needsStartupHotspot(app, report = true)
        fun prepareWireless(wirelessWasEnabled: Boolean?): Boolean {
            if (wirelessWasEnabled != false) return true
            val request = if (allowTemporaryEnable && adbPrefs(app).getBoolean("paired", false) &&
                AdbKey.hasStoredIdentity(app)) WirelessDebuggingSettings.requestNetworkConfirmation(app)
                else WirelessDebuggingSettings.NetworkRequest.OPEN_SETTINGS
            if (request == WirelessDebuggingSettings.NetworkRequest.OPEN_SETTINGS) return false
            adbRestoreWireless = request == WirelessDebuggingSettings.NetworkRequest.REQUESTED
            return true
        }
        adbStarting = true
        val generation = ++adbGeneration
        adbDone = onDone
        fun current() = generation == adbGeneration && isCurrent(ticket) && (recovery?.invoke() != false)
        fun complete(server: PrivilegeServerInfo?, message: String) {
            if (generation != adbGeneration) return
            adbGeneration++
            stopAdbDiscovery()
            adbStarting = false
            AdbConnectionClient.close()
            val ready = server?.takeIf { isCurrent(ticket) && recovery?.invoke() != false &&
                it.uid == 2000 && it.lifecycleBinder.isBinderAlive &&
                BinderPrivilege.serverState.value?.lifecycleBinder === it.lifecycleBinder }
            if (ready != null) {
                if (keepServer != null && ready.lifecycleBinder !== keepServer.lifecycleBinder) {
                    log("ADB 本地服务已切换，保留新连接，未替换原有服务")
                } else {
                    adbPrefs(app).edit().putInt("local_server_pid", ready.pid)
                        .putInt("local_server_boot", bootCount(app) ?: -1).apply()
                    publishAdb(ready)
                }
                rememberChannel(app, ticket, Channel.ADB)
                Privilege.autoGrantWriteSecure(app, "channel_connected", ticket)
            } else if (isCurrent(ticket)) {
                refreshAdbState()
                reconcileLocalShell(app)
            }
            val ok = ready != null
            val result = if (server != null && !ok) "ADB 本地服务已断开" else message
            log(result)
            val callback = adbDone
            adbDone = null
            restoreWirelessAfterAdb(app) { restored ->
                val live = ok && adbAvailable() && isCurrent(ticket)
                val status = if (ok && !live) "ADB 启动已取消或本地服务已断开" else result
                callback?.invoke(live, if (restored) status else "$status。无线调试关闭未确认，请检查系统开关")
            }
        }
        var connecting = false
        val pairingEndpoint = (context as? AdbPairService)?.discoveredConnection
        fun hotspotActive() = startupHotspot != null || (context is AdbPairService && AdbPairService.hotspotRunning)
        var fallbackEndpoint: AdbDiscovery.Found? = null
        var discoveredEndpoints = emptyList<AdbDiscovery.Found>()
        val attemptedPorts = mutableSetOf<Int>()
        adbTimeout = Runnable {
            val reason = when {
                connecting -> "连接或服务启动超时"
                hotspotActive() && WirelessDebuggingSettings.enabled(app) != true ->
                    "热点已创建，未确认系统开启无线调试，配对记录已保留"
                hotspotActive() && attemptedPorts.isEmpty() ->
                    "热点已创建，无线调试已开启，但未获取本机连接端口。可连接 Wi-Fi 后重试，配对记录已保留"
                attemptedPorts.isEmpty() -> "未发现当前无线调试连接端口"
                else -> "已发现的连接端口均未连通"
            }
            com.sheepskip.app.KeepAliveDiagnostics.record(app, "adb_start", "timeout", reason)
            complete(null, "ADB $reason")
        }.also { adbMain.postDelayed(it, 25_000L) }
        fun connectEndpoint(endpoint: AdbDiscovery.Found, cached: Boolean = false) {
            if (!connecting && generation == adbGeneration && adbStarting) {
                if (!current()) { complete(null, "ADB 启动已取消"); return }
                if (!cached && !attemptedPorts.add(endpoint.port)) return
                connecting = true
                log("ADB 连接 ${endpoint.host}:${endpoint.port}")
                adbWorker = Thread {
                    fun connect() = AdbConnectionClient.connect(app, endpoint.host, endpoint.port,
                        reuseOnly = recovery != null || adbPrefs(app).getBoolean("paired", false), allowed = ::current)
                    val first = connect()
                    // mDNS 也可能返回刚发布的新端口；首次 shell 中断时只补一次认证，不重放启动命令。
                    val result = if (!first.ok && current() && port == null && !cached &&
                        first.error == AdbConnectionClient.SHELL_INCOMPLETE) {
                        Thread.sleep(250L)
                        connect()
                    } else first
                    val server = if (result.ok && current()) runCatching {
                        check(Regex("(?:^|\\s)uid=2000(?:\\D|$)").containsMatchIn(result.output)) {
                            "无线 ADB 身份与本地 Shell 不一致，已保留原通道"
                        }
                        startLocalAdbServer(::current, allowReuse = recovery == null, keepOwner = keepServer?.lifecycleBinder)
                    } else null
                    adbMain.post {
                        adbWorker = null
                        if (!current() || !adbStarting) {
                            server?.getOrNull()?.takeIf { it.created && it.info.lifecycleBinder !== adbOwner &&
                                it.info.lifecycleBinder !== shizukuSession?.owner }?.let { stopLocalAdbServer(it.info.lifecycleBinder) }
                            complete(null, "ADB 启动已取消")
                            return@post
                        }
                        if (!result.ok && port == null) {
                            if (cached && adbPrefs(app).getInt("connect_port", 0) == endpoint.port) {
                                adbPrefs(app).edit().remove("connect_port").apply()
                                com.sheepskip.app.KeepAliveDiagnostics.record(app, "adb_start", "cached_port", "failed")
                            }
                            log("ADB 端口连接失败：${result.error ?: result.output}；继续查找可用端口")
                            connecting = false
                            discoveredEndpoints.firstOrNull { it.port !in attemptedPorts }?.let { connectEndpoint(it) }
                            return@post
                        }
                        val local = server?.getOrNull()
                        val ready = local?.info
                        if (local?.created == false) log("ADB 认证成功，已核验并复用本地服务 PID=${local.info.pid}")
                        if (ready != null) adbPrefs(app).edit().putInt("connect_port", endpoint.port).apply()
                        val failure = server?.exceptionOrNull()?.message ?: result.error ?: result.output
                        complete(ready, if (ready != null) "ADB 本地特权服务已启动" else "ADB 启动失败：$failure")
                    }
                }.apply { name = "adb-start" }
                adbWorker?.start()
            }
        }
        fun lookupLocalPort() {
            if (!current() || !hotspotActive() || connecting || recovery != null ||
                WirelessDebuggingSettings.enabled(app) != true || !AdbDiscovery.hasLocalNetworkPermission(app)) return
            Thread({
                val details = mutableListOf<String>()
                val found = runCatching { LocalAdbEndpoint.lookup { details += it } }
                    .onFailure { details += it.javaClass.simpleName }.getOrNull()
                adbMain.post {
                    if (!current() || !hotspotActive() || WirelessDebuggingSettings.enabled(app) != true ||
                        !AdbDiscovery.hasLocalNetworkPermission(app)) return@post
                    if (found == null) {
                        if (!connecting) log("系统未提供可读 TLS 端口，${details.joinToString()}")
                        return@post
                    }
                    log("${found.second} 返回本机连接端口，等待 ADB 身份验证")
                    val endpoint = AdbDiscovery.Found(AdbDiscovery.TYPE_CONNECT, "127.0.0.1", found.first)
                    fallbackEndpoint = endpoint
                    discoveredEndpoints = (discoveredEndpoints + endpoint).distinctBy { it.port }
                    connectEndpoint(endpoint)
                }
            }, "adb-hotspot-local").start()
        }
        fun retryDiscovery() {
            if (current() && !connecting && discoveredEndpoints.none { it.port !in attemptedPorts }) {
                adbDiscovery?.stop()
                adbDiscovery?.start()
                lookupLocalPort()
            }
        }
        fun discover() {
            if (!current()) return complete(null, "ADB 启动已取消")
            val wirelessWasEnabled = WirelessDebuggingSettings.enabled(app)
            if (!prepareWireless(wirelessWasEnabled)) return complete(null, "请在系统设置开启无线调试；首次使用需完成配对")
            log(if (adbRestoreWireless) "已请求临时开启无线调试，正在等待新的连接端口"
                else "启动来源：ADB；正在查找本机连接端口")
            if (port != null) {
                if (port !in 1..65535) complete(null, "ADB 连接端口无效")
                else connectEndpoint(AdbDiscovery.Found(AdbDiscovery.TYPE_CONNECT, "127.0.0.1", port))
                return
            }
            val savedPort = adbPrefs(app).getInt("connect_port", 0)
            if (hotspotActive()) log("热点连接阶段：无线调试=${WirelessDebuggingSettings.enabled(app)}，等待本机服务发布")
            adbDiscovery = AdbDiscovery(app, onError = { log(it) }, onStage = { if (hotspotActive()) log(it) },
                hotspot = hotspotActive()) { found ->
                if (!current()) return@AdbDiscovery
                discoveredEndpoints = (found.filter { it.type == AdbDiscovery.TYPE_CONNECT } +
                    listOfNotNull(pairingEndpoint, fallbackEndpoint)).distinctBy { it.port }
                discoveredEndpoints.firstOrNull { it.port !in attemptedPorts }?.let { connectEndpoint(it) }
            }
            adbDiscovery?.start()
            lookupLocalPort()
            // 开关可能刚由应用或用户开启，旧记录仍在缓存；仅本轮无候选时有界重订。
            adbDiscoveryRetry = Runnable(::retryDiscovery).also {
                adbMain.postDelayed(it, 3_000L)
                adbMain.postDelayed(it, 8_000L)
            }
            // 当前开关已开启时，可短暂尝试上次认证成功的本机端口；恢复失败仍等待动态端口。
            if (wirelessWasEnabled == true && savedPort in 1..65535) adbMain.postDelayed({
                if (!connecting && savedPort !in attemptedPorts && generation == adbGeneration && adbStarting)
                    connectEndpoint(AdbDiscovery.Found(AdbDiscovery.TYPE_CONNECT, "127.0.0.1", savedPort), cached = true)
            }, 1_500L)
        }
        if (!localOnly || android.os.Build.VERSION.SDK_INT < 33) return discover()
        if (app.checkSelfPermission(android.Manifest.permission.NEARBY_WIFI_DEVICES) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) {
            log("未允许附近设备权限，跳过本地热点，直接尝试启动")
            return discover()
        }
        log("未连接 Wi-Fi，正在申请仅限本机启动使用的临时热点")
        val wifi = app.getSystemService(android.net.wifi.WifiManager::class.java) ?: return discover()
        val callback = object : android.net.wifi.WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(reservation: android.net.wifi.WifiManager.LocalOnlyHotspotReservation) {
                if (!current()) {
                    runCatching { reservation.close() }
                    return complete(null, "ADB 启动已取消")
                }
                startupHotspot = reservation
                log("本地热点已就绪，尝试使用已有配对")
                discover()
            }
            override fun onFailed(reason: Int) {
                if (current()) {
                    log("系统未提供本地热点（$reason），直接尝试启动")
                    discover()
                }
            }
            override fun onStopped() {
                if (generation == adbGeneration) complete(null, "本地热点已停止，配对记录已保留")
            }
        }
        try {
            wifi.startLocalOnlyHotspot(callback, adbMain)
        } catch (error: RuntimeException) {
            log("无法创建本地热点（${error.javaClass.simpleName}），直接尝试启动")
            discover()
        }
    }

    private data class LocalStart(val info: PrivilegeServerInfo, val created: Boolean)

    private fun startLocalAdbServer(current: () -> Boolean, allowReuse: Boolean,
        keepOwner: IBinder? = null): LocalStart {
        AutomationConnection.enableHiddenApiAccess()
        check(current()) { "ADB 启动已取消" }
        runCatching { BinderPrivilege.connectReadyServer() }
        val existing = BinderPrivilege.serverState.value?.takeIf { it.lifecycleBinder.isBinderAlive }
        if (existing != null) {
            if (keepOwner != null && existing.lifecycleBinder !== keepOwner)
                error("原本地服务已变化，已保留新连接，未替换服务")
            // Manual start has just completed local ADB authentication. Recovery never adopts another server.
            check(verifyShell(existing) { current() && ((allowReuse && keepOwner == null) ||
                app?.let { savedAdbOwner(it, existing) } == true) }) {
                "本地服务身份或命令核验未通过，已保留原通道"
            }
            return LocalStart(existing, created = false)
        }
        check(keepOwner == null) { "原本地服务已停止，未启动第二个服务，请手动重新启动" }
        check(current()) { "ADB 启动已取消" }
        val result = AdbConnectionClient.exec(BinderPrivilege.nativeStarterCommand, 8_000L)
        runCatching { BinderPrivilege.connectReadyServer() }
        val server = runBlocking {
            withTimeoutOrNull(5_000L) {
                BinderPrivilege.serverState.first { it?.uid == 2000 && it.lifecycleBinder.isBinderAlive }
            }
        }
        return LocalStart(checkNotNull(server) { result.error ?: "未收到本地 shell 特权服务回执" }, created = true)
    }

    private fun stopLocalAdbServer(owner: IBinder) {
        adbStopping = true
        Thread({
            val closed = runCatching {
                if (BinderPrivilege.serverState.value?.lifecycleBinder === owner && owner.isBinderAlive)
                    BinderPrivilege.shutdownServer()
            }
            adbMain.post {
                adbStopping = false
                if (closed.isFailure) log("本地 ADB 服务停止未确认")
            }
        }, "adb-local-stop").start()
    }

    fun refreshAdbState() {
        if (source == "ADB" && !adbAvailable()) {
            adbOwner = null
            running = false
            source = null
            log("ADB 本地特权服务已断开，请重新启动")
        }
    }

    internal fun cancelPendingAdb() {
        if (!adbStarting) return
        adbGeneration++
        adbStarting = false
        adbDone = null
        stopAdbDiscovery()
        AdbConnectionClient.close()
        app?.let { restoreWirelessAfterAdb(it) {} }
        log("已取消本次 ADB 启动，保留原通道")
    }

    fun stopAdb() {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            adbMain.post { stopAdb() }
            return
        }
        app?.let {
            val prefs = adbPrefs(it)
            val edit = prefs.edit().putBoolean("last_start_adb", false)
                .remove("local_server_pid").remove("local_server_boot")
            if (prefs.getBoolean("last_start_adb", false) || prefs.getString("last_channel", null) == Channel.ADB.name)
                edit.putString("last_channel", Channel.NONE.name)
            edit.apply()
        }
        adbGeneration++
        adbStarting = false
        stopAdbDiscovery()
        // An explicit tab disconnect is a stop intent, not merely a transient network loss.
        synchronized(intentLock) {
            stopped = true
            shizukuSession = null
            intentGeneration.incrementAndGet()
        }
        val callback = adbDone
        adbDone = null
        AdbConnectionClient.close()
        val owner = adbOwner
        adbOwner = null
        if (owner != null) stopLocalAdbServer(owner)
        if (source == "ADB") { running = false; source = null }
        PrivilegedTouch.stop()
        app?.let {
            it.getSharedPreferences("priv_auto_grant", Context.MODE_PRIVATE).edit()
                .putBoolean("service_stopped", true).apply()
            it.getSharedPreferences("adb_pairing", Context.MODE_PRIVATE).edit()
                .putBoolean("last_start_adb", false).remove("local_server_pid").remove("local_server_boot").apply()
        }
        if (com.sheepskip.app.priv.AutomationRuntime.selected)
            com.sheepskip.app.priv.AutomationRuntime.stop("特权通道已停止")
        app?.let { context ->
            restoreWirelessAfterAdb(context) { restored ->
                callback?.invoke(false, if (restored) "ADB 启动已取消" else "ADB 启动已取消，无线调试关闭未确认")
            }
        }
    }

    val stoppableSource: String? get() = stoppablePrivilegeSource(running, source, adbStarting)

    /** 确认弹窗打开后通道可能已切换，写入停用状态前再核对一次。 */
    fun stop(expectedSource: String) {
        synchronized(intentLock) {
            if (stoppableSource != expectedSource) return
            stopped = true
            shizukuSession = null
            intentGeneration.incrementAndGet()
            app?.getSharedPreferences("priv_auto_grant", Context.MODE_PRIVATE)?.edit()
                ?.putBoolean("service_stopped", true)?.apply()
        }
        PrivilegedKeepAlive.stop()
        PrivilegedTouch.stop()
        if (com.sheepskip.app.priv.AutomationRuntime.selected)
            com.sheepskip.app.priv.AutomationRuntime.stop("特权通道已停止")
        if (source == "ADB" || adbStarting) stopAdb()
        log(if (source == "ADB") "已断开" else "已停止特权服务")
        running = false
        source = null
    }
}
