package com.sheepskip.app.priv

import android.content.Context
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 特权服务的状态与启动日志。
 *
 * 页面形态参照 GKD 的 priv 模块（「特权服务」页）：状态卡 + 通道页签 + 启动 + 启动日志。
 *
 * 通道负责启动与授权；自动化和特权输入复用 priv-kit Binder 进程。
 * 一次性管理命令仍通过现有 ADB / Shizuku / Root 通道执行。
 */
object PrivilegeService {
    private val intentLock = Any()
    private val intentGeneration = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var app: Context? = null
    private var stopped by mutableStateOf(false)
    internal val stoppedByUser: Boolean get() = stopped
    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    fun initialize(context: Context) = synchronized(intentLock) {
        if (app == null) {
            app = context.applicationContext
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
            val ticket = intentGeneration.incrementAndGet()
            stopped = false
            app?.getSharedPreferences("priv_auto_grant", Context.MODE_PRIVATE)?.edit()
                ?.putBoolean("service_stopped", false)?.apply()
            ticket
        }
    }

    internal fun rootServerChanged(context: Context, server: priv.kit.core.PrivilegeServerInfo?) {
        val ticket = setupTicket(context) ?: return
        if (server?.uid == 0 && server.lifecycleBinder.isBinderAlive) {
            Privilege.autoGrantWriteSecure(context, "root_server_connected")
        } else main.post {
            val live = priv.kit.core.Privilege.serverState.value
            if (isCurrent(ticket) && source == "Root" &&
                (live?.uid != 0 || !live.lifecycleBinder.isBinderAlive)) { running = false; source = null }
        }
    }

    internal fun publishRoot(ticket: Long, server: priv.kit.core.PrivilegeServerInfo) {
        main.post {
            if (isCurrent(ticket) && server.lifecycleBinder.isBinderAlive &&
                (source == null || source == "Root") && !adbStarting) {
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
            publishRoot(existingTicket, existing)
            Privilege.autoGrantWriteSecure(app, "channel_connected", existingTicket)
            main.post { onDone(isCurrent(existingTicket) && existing.lifecycleBinder.isBinderAlive) }
            return
        }
        val ticket = beginStart(app)
        running = false
        source = null
        log("启动来源：Root")
        Thread {
            val server = runCatching {
                AutomationConnection.enableHiddenApiAccess()
                Privilege.liveRootServer(connect = true) ?: run {
                    check(isCurrent(ticket)) { "启动已取消" }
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
                publishRoot(ticket, server)
                Privilege.autoGrantWriteSecure(app, "channel_connected", ticket)
            }
            main.post { onDone(server != null && isCurrent(ticket)) }
        }.apply { name = "privilege-root-start" }.start()
    }

    /**
     * 启动 Shizuku 通道（外部 tab）。
     *
     * 「已授权」看的是 Shizuku 侧给不给羊跳跳权限；权限过了才谈得上执行命令。
     */
    fun startShizuku(context: Context, onDone: (Boolean) -> Unit) {
        val ticket = beginStart(context)
        log("启动来源：Shizuku")
        if (!Privilege.shizukuReady()) {
            log("Shizuku 不可用：没装、没运行，或还没给羊跳跳授权")
            onDone(false)
            return
        }
        val uid = Privilege.shizukuUid()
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
        if (!isCurrent(ticket)) { onDone(false); return }
        if (r.ok) {
            running = true
            source = "Shizuku"
            Privilege.autoGrantWriteSecure(context, "channel_connected")
            log("已连接")
        } else {
            running = false
            source = null
        }
        onDone(r.ok)
    }

    private val adbMain = android.os.Handler(android.os.Looper.getMainLooper())
    private var adbDiscovery: AdbDiscovery? = null
    @Volatile private var adbGeneration = 0L
    private var adbDone: ((Boolean, String) -> Unit)? = null
    private var adbTimeout: Runnable? = null
    var adbStarting by mutableStateOf(false)
        private set

    /** 仅启动时发现连接端口；不复用配对端口、不通过 root 或外部服务兜底。 */
    fun startAdb(context: Context, port: Int? = null, onDone: (Boolean, String) -> Unit = { _, _ -> }) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            adbMain.post { startAdb(context, port, onDone) }
            return
        }
        if (adbStarting) {
            onDone(false, "ADB 正在启动，请稍候")
            return
        }
        val app = context.applicationContext
        val ticket = beginStart(app)
        if (source == "ADB" && AdbConnectionClient.isConnected()) {
            Privilege.autoGrantWriteSecure(app, "channel_connected")
            onDone(true, "ADB 特权服务已启动")
            return
        }
        if (!AdbDiscovery.hasLocalNetworkPermission(app)) {
            log(AdbDiscovery.LOCAL_NETWORK_REQUIRED)
            onDone(false, AdbDiscovery.LOCAL_NETWORK_REQUIRED)
            return
        }
        adbStarting = true
        val generation = ++adbGeneration
        adbDone = onDone
        log("启动来源：ADB；正在查找本机连接端口")
        fun complete(ok: Boolean, message: String) {
            if (generation != adbGeneration) return
            adbDiscovery?.stop()
            adbDiscovery = null
            adbTimeout?.let { adbMain.removeCallbacks(it) }
            adbTimeout = null
            adbStarting = false
            if (ok) {
                running = true
                source = "ADB"
                // Grant commands run before ordinary input preparation on the shared ADB connection.
                Privilege.autoGrantWriteSecure(app, "channel_connected", ticket)
            } else {
                adbGeneration++
                AdbConnectionClient.close()
                if (source == "ADB") { running = false; source = null }
            }
            log(message)
            val callback = adbDone
            adbDone = null
            callback?.invoke(ok, message)
        }
        adbTimeout = Runnable { complete(false, "ADB 启动超时，请确认无线调试已开启；已配对时可直接重试启动") }
            .also { adbMain.postDelayed(it, 25_000L) }
        var connecting = false
        fun connectEndpoint(endpoint: AdbDiscovery.Found) {
            if (!connecting && generation == adbGeneration && adbStarting) {
                connecting = true
                adbDiscovery?.stop()
                log("ADB 连接 ${endpoint.host}:${endpoint.port}")
                Thread {
                    val result = try {
                        AdbConnectionClient.connect(context.applicationContext, endpoint.host, endpoint.port)
                    } catch (e: Exception) {
                        Privilege.Result(false, -1, "", Privilege.Channel.ADB, e.message ?: "连接异常")
                    }
                    adbMain.post {
                        if (generation != adbGeneration || !adbStarting) return@post
                        if (result.ok) app.getSharedPreferences("adb_pairing", Context.MODE_PRIVATE)
                            .edit().putInt("connect_port", endpoint.port).apply()
                        complete(result.ok, if (result.ok) "ADB 已启动：${result.output}" else "ADB 启动失败：${result.error ?: result.output}")
                    }
                }.apply { name = "adb-start" }.start()
            }
        }
        val savedPort = app.getSharedPreferences("adb_pairing", Context.MODE_PRIVATE).getInt("connect_port", 0)
        if (port != null) {
            if (port !in 1..65535) complete(false, "ADB 连接端口无效")
            else connectEndpoint(AdbDiscovery.Found(AdbDiscovery.TYPE_CONNECT, "127.0.0.1", port))
        } else {
            adbDiscovery = AdbDiscovery(app, onError = { log(it) }) { found ->
                found.firstOrNull { it.type == AdbDiscovery.TYPE_CONNECT }?.let { connectEndpoint(it) }
            }
            adbDiscovery?.start()
            // 只在本次显式启动期间回退一次；无扫描、无心跳，失败后让用户核对动态端口。
            if (savedPort in 1..65535) adbMain.postDelayed({
                if (!connecting && generation == adbGeneration && adbStarting)
                    connectEndpoint(AdbDiscovery.Found(AdbDiscovery.TYPE_CONNECT, "127.0.0.1", savedPort))
            }, 1_500L)
        }
    }

    fun refreshAdbState() {
        if (source == "ADB" && !AdbConnectionClient.isConnected()) {
            running = false
            source = null
            log("ADB 连接已断开，请重新启动")
        }
    }

    fun stopAdb() {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            adbMain.post { stopAdb() }
            return
        }
        adbGeneration++
        adbStarting = false
        adbDiscovery?.stop()
        adbDiscovery = null
        adbTimeout?.let { adbMain.removeCallbacks(it) }
        adbTimeout = null
        val callback = adbDone
        adbDone = null
        AdbConnectionClient.close()
        if (source == "ADB") { running = false; source = null }
        PrivilegedTouch.stop()
        callback?.invoke(false, "ADB 启动已取消")
    }

    /** ADB 停止时也释放连接；Root/外部保留原状态语义。 */
    fun stop() {
        synchronized(intentLock) {
            stopped = true
            intentGeneration.incrementAndGet()
            app?.getSharedPreferences("priv_auto_grant", Context.MODE_PRIVATE)?.edit()
                ?.putBoolean("service_stopped", true)?.apply()
        }
        PrivilegedKeepAlive.stop()
        PrivilegedTouch.stop()
        if (com.sheepskip.app.priv.AutomationRuntime.selected)
            com.sheepskip.app.priv.AutomationRuntime.stop("特权通道已停止")
        if (source == "ADB" || adbStarting) stopAdb()
        log("已断开")
        running = false
        source = null
    }
}
