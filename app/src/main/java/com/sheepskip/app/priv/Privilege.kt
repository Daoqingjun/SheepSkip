package com.sheepskip.app.priv

import android.content.Context
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.sheepskip.app.A11yRestore
import com.sheepskip.app.RootShell
import com.sheepskip.app.SkipService
import com.sheepskip.app.data.RunLog
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import priv.kit.core.Privilege as BinderPrivilege
import priv.kit.core.PrivilegeServerInfo
import priv.kit.core.command.PrivilegeCommand

/**
 * 特权执行层：root 与 Shizuku 两条通道。
 *
 * 设计文档第 6 章「特权模块（adb）」的口径：
 *  - 兼顾 root + Shizuku，按检测结果走对应通道；
 *  - 命令白名单在 [CommandRegistry]，**这里只负责执行，不负责决定能不能执行**；
 *  - 订阅规则与网络内容永远到不了这里 —— 唯一的调用方是「工具」页的按钮。
 *
 * 唯一的例外是 [autoGrantWriteSecure]：它不经过命令白名单，见那个方法的说明。
 *
 * Shizuku 侧走 `IShizukuService.newProcess`（aidl aar 里自带，不引 privileged.api，
 * 那个包不在 Maven Central）。root 侧走 `su -c`。
 */
object Privilege {

    /** 申请 Shizuku 权限用的请求码（自选，只要不与别的冲突）。 */
    private const val REQUEST_CODE = 0x5348

    /**
     * 可用的执行通道。
     *
     * [ADB] 指「应用自己当 adb 客户端，通过无线调试配对换 shell 权限」——
     * 那是给**没有 root** 的用户用的路（对应瞬启的 priv-kit 方案）。
     * 配对和连接复用同一 RSA 身份，只有连接通过身份验证后才能执行。
     */
    enum class Channel { SHIZUKU, ROOT, ADB, NONE }

    data class Result(
        val ok: Boolean,
        val exitCode: Int,
        val output: String,
        val channel: Channel,
        val error: String? = null
    )

    /** 手动与授权成功回调共用当前用户回读。自动任务必须沿用原会话。 */
    internal fun grantWss(context: Context, channel: Channel, timeoutMs: Long,
        autoTicket: Long? = null, expectedOwner: android.os.IBinder? = null): Result {
        val before = SkipService.canWriteSecure(context)
        val user = android.os.Process.myUid() / 100_000
        val ticket = autoTicket ?: PrivilegeService.setupTicket(context)
        val local = when (channel) {
            Channel.ADB -> PrivilegeService.localAdbServer()
            Channel.SHIZUKU -> PrivilegeService.localShizukuServer()
            Channel.ROOT -> liveRootServer()
            Channel.NONE -> null
        }
        val external = if (channel == Channel.SHIZUKU && local == null) Shizuku.getBinder() else null
        val uid = local?.uid ?: if (external != null) shizukuUid() else -1
        val route = when {
            local != null -> "local"
            external != null -> "external"
            else -> "unavailable"
        }
        fun current(): Boolean {
            if (ticket == null || !PrivilegeService.isCurrent(ticket)) return false
            if (autoTicket != null && (expectedOwner == null || expectedOwner !== (local?.lifecycleBinder ?: external))) return false
            if (local != null) return local.lifecycleBinder.isBinderAlive &&
                BinderPrivilege.serverState.value?.lifecycleBinder === local.lifecycleBinder && when (channel) {
                    Channel.ADB -> PrivilegeService.localAdbServer()?.lifecycleBinder === local.lifecycleBinder
                    Channel.SHIZUKU -> PrivilegeService.localShizukuServer()?.lifecycleBinder === local.lifecycleBinder
                    Channel.ROOT -> PrivilegeService.source == "Root" && uid == 0
                    Channel.NONE -> false
                }
            return external != null && external.isBinderAlive && Shizuku.getBinder() === external &&
                (autoTicket != null || PrivilegeService.source == "Shizuku") && shizukuReady() && shizukuUid() == uid
        }
        val permission = "android.permission.GRANT_RUNTIME_PERMISSIONS"
        val canGrant = runCatching {
            if (!current()) null else if (local != null) BinderPrivilege.checkServerPermission(permission) == PackageManager.PERMISSION_GRANTED
            else Shizuku.checkRemotePermission(permission) == PackageManager.PERMISSION_GRANTED
        }.getOrNull()
        val command = "pm grant --user $user com.sheepskip.app android.permission.WRITE_SECURE_SETTINGS"
        val raw = when {
            before -> Result(true, 0, "", channel)
            uid !in listOf(0, 2000) || !current() -> Result(false, -1, "", channel, "特权连接或身份已变化，请重新确认通道")
            channel == Channel.ROOT -> execRootServer(command, timeoutMs, local?.lifecycleBinder, ::current)
            local != null -> execLocalServer(local, command, timeoutMs, channel, ::current)
            else -> execShizuku(command, timeoutMs, external, ::current)
        }
        val after = SkipService.canWriteSecure(context)
        val summary = "channel=$channel route=$route uid=$uid user=$user grantRuntime=$canGrant " +
            "before=$before after=$after exit=${if (before) "skipped" else raw.exitCode}"
        com.sheepskip.app.KeepAliveDiagnostics.record(context, if (autoTicket == null) "wss_manual" else "wss_auto", channel.name, summary)
        RunLog.w("WSS $summary" + if (raw.ok) "" else " ${raw.error.orEmpty()} ${raw.output}")
        return BrandSetup.verifiedWssResult(raw, before, after)
    }

    /** 已显式启动的 ADB 优先，否则保留原 Shizuku / root 顺序。 */
    fun detect(context: Context): Channel {
        if (PrivilegeService.adbAvailable()) return Channel.ADB
        if (shizukuAvailable()) return Channel.SHIZUKU
        if (rootReady(context)) return Channel.ROOT
        return Channel.NONE
    }

    /** Shizuku 的状态，页面上要分开说 —— 「没运行」和「没授权」是两回事，混成一句会让人以为按钮坏了。 */
    enum class ShizukuState { NOT_INSTALLED, NOT_RUNNING, NOT_AUTHORIZED, AUTHORIZED }

    fun shizukuState(): ShizukuState {
        return try {
            if (!Shizuku.pingBinder()) return ShizukuState.NOT_RUNNING
            val binder = Shizuku.getBinder() ?: return ShizukuState.NOT_RUNNING
            val svc = IShizukuService.Stub.asInterface(binder) ?: return ShizukuState.NOT_RUNNING
            if (svc.checkSelfPermission()) ShizukuState.AUTHORIZED else {
                PrivilegeService.shizukuPermissionDenied()
                ShizukuState.NOT_AUTHORIZED
            }
        } catch (_: Throwable) {
            ShizukuState.NOT_RUNNING
        }
    }

    /** Shizuku 是否在跑，且已给羊跳跳授权。 */
    fun shizukuReady(): Boolean = shizukuState() == ShizukuState.AUTHORIZED

    internal fun shizukuAvailable(): Boolean = !PrivilegeService.stoppedByUser &&
        (PrivilegeService.localShizukuServer() != null || shizukuReady())

    @Volatile private var lastAutoGrantAt = 0L
    private const val AUTO_PREFS = "priv_auto_grant"
    @Volatile private var grantInFlight = false
    private var pendingGrant: Triple<Context, String, Long>? = null
    private var lastGrantChannel = Channel.NONE
    private var lastRootOwner: android.os.IBinder? = null
    private var lastGrantOwner: android.os.IBinder? = null
    private var lastGrantTicket: Long? = null

    private fun authorizedOwner(channel: Channel): android.os.IBinder? = when (channel) {
        Channel.ADB -> PrivilegeService.localAdbServer()?.lifecycleBinder
        Channel.SHIZUKU -> runCatching {
            val binder = Shizuku.getBinder() ?: return null
            binder.takeIf { it.isBinderAlive && shizukuReady() && shizukuUid() in setOf(0, 2000) &&
                Shizuku.getBinder() === it }
        }.getOrNull()
        else -> null
    }
    // Process-local success only: a new Binder, explicit restart or APK process must verify again.
    private var bootScriptsReady: Pair<android.os.IBinder, Long>? = null

    /** Attach only: neither a saved marker nor a past su success can request root here. */
    internal fun liveRootServer(connect: Boolean = false): PrivilegeServerInfo? = runCatching {
        if (android.os.Build.VERSION.SDK_INT < 26) return null
        AutomationConnection.enableHiddenApiAccess()
        if (connect) runCatching { BinderPrivilege.connectReadyServer() }
        BinderPrivilege.getServerInfo()?.takeIf { it.uid == 0 && it.lifecycleBinder.isBinderAlive }
    }.getOrNull()

    /** Background management commands through an already-running uid0 server. Never falls back to su. */
    internal fun execRootServer(command: String, timeoutMs: Long,
        owner: android.os.IBinder? = null, current: () -> Boolean = { true }): Result {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
            return Result(false, -1, "", Channel.ROOT, "background_thread_required")
        return try {
            val server = liveRootServer() ?: error("root_server_unavailable")
            check((owner == null || server.lifecycleBinder === owner) && current()) { "root_setup_cancelled" }
            runBlocking {
                withTimeout(timeoutMs + 1_000L) {
                    check(current() && liveRootServer()?.lifecycleBinder === server.lifecycleBinder)
                    val process = BinderPrivilege.startCommand(PrivilegeCommand(
                        listOf("/system/bin/sh", "-c", "[ \"\$(id -u)\" = 0 ] || exit 1; $command"), emptyMap(), null), timeoutMs)
                    try {
                        val result = process.awaitResult(64 * 1024)
                        val valid = current() && liveRootServer()?.lifecycleBinder === server.lifecycleBinder
                        Result(valid && result.exitCode == 0 && !result.stdoutTruncated && !result.stderrTruncated,
                            result.exitCode, result.stdout.toString(Charsets.UTF_8).trim(), Channel.ROOT,
                            if (!valid) "root_setup_cancelled" else result.stderr.toString(Charsets.UTF_8).trim().ifEmpty { null })
                    } finally { process.close() }
                }
            }
        } catch (error: Exception) {
            Result(false, -1, "", Channel.ROOT, error.message ?: error.javaClass.simpleName)
        }
    }

    /** Lifecycle/channel events reuse live Root only; no su discovery or automatic enable. */
    fun autoGrantWriteSecure(context: Context, reason: String, expectedTicket: Long? = null) {
        val app = context.applicationContext
        val ticket = expectedTicket ?: PrivilegeService.setupTicket(app) ?: return
        if (!PrivilegeService.isCurrent(ticket)) return
        synchronized(this) {
            if (grantInFlight) {
                val pending = pendingGrant
                if (pending == null || pending.third != ticket ||
                    BrandSetup.setupPriority(reason) >= BrandSetup.setupPriority(pending.second)) {
                    pendingGrant = Triple(app, reason, ticket)
                }
                return
            }
            grantInFlight = true
        }
        Thread {
            try {
                val root = liveRootServer(connect = true)
                fun current() = PrivilegeService.isCurrent(ticket)
                if (!current()) return@Thread
                if (bootScriptsReady?.first !== root?.lifecycleBinder || bootScriptsReady?.second != ticket)
                    bootScriptsReady = null
                val channel = when {
                    PrivilegeService.adbAvailable() -> Channel.ADB
                    shizukuAvailable() -> Channel.SHIZUKU
                    root != null -> Channel.ROOT
                    else -> Channel.NONE
                }
                val now = SystemClock.elapsedRealtime()
                val explicitEvent = reason in setOf("channel_connected", "activity_resume",
                    "shizuku_permission_granted", "root_server_connected")
                val freshRoot = root != null && root.lifecycleBinder !== lastRootOwner
                val grantChannel = if (reason == "shizuku_permission_granted") Channel.SHIZUKU else channel
                val owner = if (root == null && BrandSetup.setupPriority(reason) > 0) authorizedOwner(grantChannel) else null
                val freshGrant = owner != null && (owner !== lastGrantOwner || ticket != lastGrantTicket ||
                    reason == "shizuku_permission_granted")
                val retryAllowed = com.sheepskip.app.KeepAlivePolicy.allowGrantRetry(now, lastAutoGrantAt,
                    channel == lastGrantChannel && !freshRoot && !freshGrant, explicitEvent)
                if (channel == Channel.NONE && !SkipService.canWriteSecure(app)) return@Thread
                if (!retryAllowed) return@Thread
                lastAutoGrantAt = now
                lastGrantChannel = channel
                lastRootOwner = root?.lifecycleBinder
                if (com.sheepskip.app.KeepAlivePolicy.allowRootSetup(root != null,
                        if (freshRoot) "root_server_connected" else reason,
                        SkipService.canWriteSecure(app), false) && root != null) {
                    prepareAuthorizedRoot(app, reason, root, ticket, ::current)
                } else if (owner != null && current()) {
                    lastGrantOwner = owner
                    lastGrantTicket = ticket
                    prepareAuthorizedChannel(app, reason, grantChannel, ticket, owner)
                }
                if (!current()) return@Thread
                // Input preparation is not a mode change or accessibility enable.
                if (root != null) PrivilegeService.publishRoot(ticket, root)
                if (!current()) return@Thread
                if (root != null || A11yRestore.shouldRun(app)) PrivilegedTouch.prepare(app, channel, ticket)
                if (!SkipService.canWriteSecure(app)) {
                    if (AutomationRuntime.isSelected(app) && current()) AutomationRuntime.checkEvent(app, reason)
                    return@Thread
                }
                if (!current()) return@Thread
                com.sheepskip.app.AccessibilityShortcut.removeOwnedShortcut(app, ::current)
                if (!current()) return@Thread
                if (AutomationRuntime.isSelected(app)) {
                    AutomationRuntime.checkEvent(app, reason)
                    return@Thread
                }
                ScopedServiceController.reconnect(app)
                if (!current() || ScopedServiceController.blocks(app)) return@Thread
                if (A11yRestore.shouldRun(app) && !com.sheepskip.app.data.Settings(app).silentMode) {
                    PrivilegedKeepAlive.sync(app, channel)
                    if (current()) A11yRestore.restoreAsync(app)
                }
            } catch (error: Exception) {
                com.sheepskip.app.KeepAliveDiagnostics.record(app, "root_setup", reason,
                    "failed:${error.javaClass.simpleName}")
            } finally {
                val pending = synchronized(this) {
                    grantInFlight = false
                    pendingGrant.also { pendingGrant = null }
                }
                pending?.let { (context, event, generation) -> autoGrantWriteSecure(context, event, generation) }
            }
        }.apply { name = "priv-auto-grant" }.start()
    }

    /** Independent package-scoped grants: WSS success must not hide AppOps failure. */
    private fun prepareAuthorizedRoot(context: Context, reason: String, server: PrivilegeServerInfo,
        ticket: Long, current: () -> Boolean) {
        fun execute(command: String) = execRootServer(command, 8_000L, server.lifecycleBinder, current)
        val identity = execute("id -u")
        if (!identity.ok || identity.output.trim() != "0" || !current()) return
        val pkg = "'" + context.packageName.replace("'", "'\\''") + "'"
        val user = android.os.Process.myUid() / 100_000
        if (!SkipService.canWriteSecure(context)) {
            val grant = execute("pm grant --user $user $pkg android.permission.WRITE_SECURE_SETTINGS")
            val verified = SkipService.canWriteSecure(context)
            A11yRestore.recordAutoGrant(context, verified,
                if (verified) null else grant.error ?: "permission_readback_failed", Channel.ROOT.name)
        }
        if (!current()) return
        val wss = SkipService.canWriteSecure(context)
        if (wss) context.getSharedPreferences(AUTO_PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("root_setup_wss_v1", true).apply()
        fun restrictedAllowed(): Boolean? = if (android.os.Build.VERSION.SDK_INT < 33) null else runCatching {
            context.getSystemService(android.app.AppOpsManager::class.java).unsafeCheckOpNoThrow(
                "android:access_restricted_settings", android.os.Process.myUid(), context.packageName) ==
                android.app.AppOpsManager.MODE_ALLOWED
        }.getOrNull()
        var restricted = restrictedAllowed()
        if (android.os.Build.VERSION.SDK_INT >= 33 && restricted != true && current()) {
            val result = execute("appops set --user $user $pkg ACCESS_RESTRICTED_SETTINGS allow")
            restricted = restrictedAllowed()
            com.sheepskip.app.KeepAliveDiagnostics.record(context, "root_restricted_settings", reason,
                "verified=$restricted,commandOk=${result.ok}")
        }
        if (!current()) return
        val entry = if (wss) BrandSetup.prepareColorOs(context, current) else null
        if (!current()) return
        val exempt = wss && A11yRestore.ensureExempt(context)
        if (!current()) return
        val prepared = bootScriptsReady
        val scripts = if (prepared != null && prepared.first === server.lifecycleBinder && prepared.second == ticket) true else {
            A11yRestore.installBootScript(context,
                executor = { execute(it).ok }, current = current, runOnce = false).also { ready ->
                bootScriptsReady = if (ready && current() &&
                    liveRootServer()?.lifecycleBinder === server.lifecycleBinder) server.lifecycleBinder to ticket else null
            }
        }
        com.sheepskip.app.KeepAliveDiagnostics.record(context, "root_setup", reason,
            "wss=$wss,restricted=$restricted,exempt=$exempt,bootScript=$scripts,inputReady=${PrivilegedTouch.available},entry=$entry")
    }

    private fun prepareAuthorizedChannel(context: Context, reason: String, channel: Channel, ticket: Long,
        owner: android.os.IBinder) {
        fun current() = PrivilegeService.isCurrent(ticket) && owner.isBinderAlive && authorizedOwner(channel) === owner
        val result = BrandSetup.preparePermissions(::current, { SkipService.canWriteSecure(context) }, {
            val grant = grantWss(context, channel, 8_000L, ticket, owner)
            if (current()) {
                A11yRestore.recordAutoGrant(context, grant.ok, grant.error ?: grant.output, channel.name)
                PrivilegeService.log(if (grant.ok) "$channel 已确认 WSS 授权" else
                    "$channel 自动授权 WSS 未通过，请在特权服务中检查授权结果")
            }
        }, BrandSetup.isColorOs(), { BrandSetup.prepareColorOs(context, ::current) },
            { A11yRestore.ensureExempt(context) })
        com.sheepskip.app.KeepAliveDiagnostics.record(context, "channel_setup", reason, "channel=$channel,$result")
    }

    /**
     * 请求 Shizuku 给羊跳跳授权。
     *
     * 必须在 Activity 里调 —— Shizuku 会弹它自己的授权窗。
     *
     * **Shizuku 没运行的时候请求不了**：授权窗在 Shizuku 那个进程里，
     * binder 连不上就什么都不会发生（2026-11-16 用户反馈「授权无响应」就是这个）。
     * 所以先判 pingBinder，并把失败原因带回去显示，不能静默。
     */
    fun requestShizukuPermission(onResult: (Boolean, String) -> Unit) {
        val listener = object : Shizuku.OnRequestPermissionResultListener {
            override fun onRequestPermissionResult(code: Int, grantResult: Int) {
                if (code != REQUEST_CODE) return
                Shizuku.removeRequestPermissionResultListener(this)
                val ok = grantResult == PackageManager.PERMISSION_GRANTED
                onResult(ok, if (ok) "已授权" else "授权被拒绝")
            }
        }
        try {
            if (!Shizuku.pingBinder()) {
                onResult(false, "Shizuku 没在运行 —— 授权窗在它自己的进程里，得先把它启动起来")
                return
            }
            Shizuku.addRequestPermissionResultListener(listener)
            Shizuku.requestPermission(REQUEST_CODE)
        } catch (t: Throwable) {
            Shizuku.removeRequestPermissionResultListener(listener)
            onResult(false, "请求失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    /**
     * 用 root 把 Shizuku 拉起来。
     *
     * Shizuku 有两种装法，启动入口完全不同，这里都要覆盖：
     *  1. **Magisk / KernelSU 模块**：starter 在 `/data/adb/modules/shizuku/`，开机自启；
     *  2. **普通 APK**：没有模块目录，靠 Shizuku 自己写在外部存储的 `start.sh`
     *     （官方手动启动命令就是 `sh /sdcard/Android/data/moe.shizuku.privileged.api/start.sh`）。
     *
     * 早期只找第一种，装了 APK 版就必然报「没找到启动脚本」—— 2026-11-30 用户反馈。
     * 现在逐个试、看退出码，最后给出该走哪条路的指引，而不是一句「没找到」。
     */
    fun startShizukuWithRoot(onResult: (Boolean, String) -> Unit) {
        Thread {
            val candidates = listOf(
                "/data/adb/modules/shizuku/tools/shizuku_starter",
                "sh /data/adb/modules/shizuku/start.sh",
                "sh /storage/emulated/0/Android/data/moe.shizuku.privileged.api/start.sh",
                "sh /sdcard/Android/data/moe.shizuku.privileged.api/start.sh"
            )
            var started = false
            for (c in candidates) {
                try {
                    val p = Runtime.getRuntime().exec(arrayOf("su", "-c", c))
                    p.inputStream.bufferedReader().use { it.readText() }
                    if (p.waitFor() == 0) {
                        started = true
                        break
                    }
                } catch (_: Throwable) {
                }
            }
            if (!started) {
                onResult(false, "Shizuku 可能尚未运行并启动 adb 模式。请先打开 Shizuku 应用完成启动，再回来授权。")
                return@Thread
            }
            // starter 是后台跑的，等 binder 起来
            var up = false
            var tries = 0
            while (tries < 10) {
                tries++
                Thread.sleep(400)
                if (Shizuku.pingBinder()) {
                    up = true
                    break
                }
            }
            onResult(up, if (up) "Shizuku 已启动" else "启动脚本跑完了，但 Shizuku 还没连上")
        }.start()
    }

    /**
     * 用无线调试启动 Shizuku 的命令（**没有 root 的用户走这条**）。
     *
     * Shizuku 官方给的启动方式：在电脑上执行
     * `adb shell sh /storage/emulated/0/Android/data/moe.shizuku.privileged.api/start.sh`
     * 前提是手机开了「开发者选项 → 无线调试」并已配对。
     *
     * 没装 Shizuku 就返回 null —— 页面上不显示这条。
     */
    fun shizukuStartCommand(context: Context): String? {
        val installed = try {
            context.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
            true
        } catch (_: Throwable) {
            false
        }
        if (!installed) return null
        return "adb shell sh /storage/emulated/0/Android/data/moe.shizuku.privileged.api/start.sh"
    }

    /** Shizuku 的身份：0 = root，2000 = shell（adb）。 */
    fun shizukuUid(): Int = try {
        val binder = Shizuku.getBinder()
        if (binder == null || !binder.isBinderAlive) -1 else {
            // The SDK keeps the identity delivered by attachApplication. Some forks misroute raw getUid.
            val uid = Shizuku.getUid()
            if (Shizuku.getBinder() === binder && binder.isBinderAlive) uid else -1
        }
    } catch (_: Throwable) {
        -1
    }

    private fun rootReady(context: Context): Boolean = RootShell.available()

    /**
     * 执行一条命令。
     *
     * @param command 单条 shell 命令（内部按 `sh -c` 处理）
     * @param timeoutMs 超时上限，超了就掐掉
     */
    fun exec(
        context: Context?,
        channel: Channel,
        command: String,
        timeoutMs: Long
    ): Result = when (channel) {
        Channel.SHIZUKU -> when {
            PrivilegeService.stoppedByUser -> Result(false, -1, "", channel, "Shizuku 已断开")
            else -> PrivilegeService.localShizukuServer()?.let { execLocalServer(it, command, timeoutMs, channel) }
                ?: execShizuku(command, timeoutMs)
        }
        Channel.ROOT -> execRoot(command, timeoutMs)
        Channel.ADB -> PrivilegeService.localAdbServer()?.let { execLocalServer(it, command, timeoutMs, channel) }
            ?: Result(false, -1, "", Channel.ADB, "本地 ADB 特权服务未连接")
        Channel.NONE -> Result(false, -1, "", Channel.NONE, "没有可用的特权通道")
    }

    private fun execLocalServer(server: PrivilegeServerInfo, command: String, timeoutMs: Long, channel: Channel,
        allowed: () -> Boolean = { true }): Result {
        fun failure(message: String) = Result(false, -1, "", channel, message)
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
            return failure("本地命令必须在后台线程调用")
        if (command.isBlank() || '\u0000' in command) return failure("本地命令为空或包含 NUL")
        val timeout = timeoutMs.coerceIn(1, 30_000L)
        fun current() = allowed() && when (channel) {
            Channel.ADB -> PrivilegeService.localAdbServer()
            Channel.SHIZUKU -> PrivilegeService.localShizukuServer()
            else -> null
        }?.lifecycleBinder === server.lifecycleBinder
        return try {
            runBlocking {
                withTimeout(timeout + 1_000L) {
                    check(current()) { "本地特权服务已断开" }
                    val request = PrivilegeCommand(listOf("/system/bin/sh", "-c",
                        "[ \"\$(id -u)\" = ${server.uid} ] || exit 1; $command"), emptyMap(), null)
                    val process = BinderPrivilege.startCommand(request, timeout)
                    try {
                        val result = process.awaitResult(1024 * 1024)
                        when {
                            !current() -> failure("本地特权服务已断开")
                            result.stdoutTruncated || result.stderrTruncated -> failure("本地命令输出超过上限")
                            else -> Result(result.exitCode == 0, result.exitCode,
                                result.stdout.toString(Charsets.UTF_8), channel,
                                if (result.exitCode == 0) null else result.stderr.toString(Charsets.UTF_8)
                                    .trim().ifEmpty { "本地命令退出码 ${result.exitCode}" })
                        }
                    } finally { process.close() }
                }
            }
        } catch (error: Exception) {
            failure(error.message ?: error.javaClass.simpleName)
        }
    }

    // ---------------- Shizuku ----------------

    private fun execShizuku(command: String, timeoutMs: Long, expected: android.os.IBinder? = null,
        current: () -> Boolean = { true }): Result {
        var proc: moe.shizuku.server.IRemoteProcess? = null
        return try {
            val binder = Shizuku.getBinder()
                ?: return Result(false, -1, "", Channel.SHIZUKU, "Shizuku 未连接")
            val svc = IShizukuService.Stub.asInterface(binder)
                ?: return Result(false, -1, "", Channel.SHIZUKU, "Shizuku 服务不可用")
            if (!svc.checkSelfPermission()) {
                PrivilegeService.shizukuPermissionDenied()
                return Result(false, -1, "", Channel.SHIZUKU, "Shizuku 尚未授权羊跳跳")
            }
            if ((expected != null && binder !== expected) || !current())
                return Result(false, -1, "", Channel.SHIZUKU, "Shizuku 连接已变化，未执行命令")
            proc = svc.newProcess(arrayOf("sh", "-c", command), null, null)
            val out = StringBuilder()
            val err = StringBuilder()
            val t = Thread { readAll(proc.getInputStream(), out) }
            val te = Thread { readAll(proc.getErrorStream(), err) }
            t.isDaemon = true
            te.isDaemon = true
            t.start()
            te.start()
            /*
             * 单位的字符串必须是 TimeUnit 的**枚举名**（MILLISECONDS / SECONDS …），
             * 写 "ms" 会抛「No enum constant java.util.concurrent.TimeUnit.ms」——
             * 2026-11-16 真机实测踩到，Shizuku 通道因此完全用不了。
             */
            val timedOut = try {
                !proc.waitForTimeout(timeoutMs, "MILLISECONDS")
            } catch (_: Throwable) {
                false
            }
            if (timedOut) {
                runCatching { proc.destroy() }
                t.join(300)
                te.join(300)
                Result(false, -1, out.toString(), Channel.SHIZUKU, "命令超时（${timeoutMs}ms），已掐断")
            } else {
                t.join(1500)
                te.join(1500)
                val code = proc.exitValue()
                val text = buildString {
                    append(out)
                    if (err.isNotEmpty()) {
                        if (isNotEmpty()) append('\n')
                        append(err)
                    }
                }
                Result(code == 0, code, text.trim(), Channel.SHIZUKU)
            }
        } catch (t: Throwable) {
            Result(false, -1, "", Channel.SHIZUKU, t.message ?: t.javaClass.simpleName)
        }
    }

    private fun readAll(pfd: ParcelFileDescriptor?, sb: StringBuilder) {
        if (pfd == null) return
        try {
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { ins: InputStream ->
                val buf = ByteArray(4096)
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    sb.append(String(buf, 0, n))
                    if (sb.length > 64 * 1024) break
                }
            }
        } catch (_: Throwable) {
        }
    }

    // ---------------- root ----------------

    internal fun readRootOutput(input: InputStream?, output: StringBuilder): java.io.IOException? = try {
        input?.use { output.append(String(it.readBytes(), Charsets.UTF_8)) }
        null
    } catch (error: java.io.IOException) {
        // Process.destroy() may close a pipe while this worker is blocked in read().
        error
    }

    private fun execRoot(command: String, timeoutMs: Long): Result {
        var p: Process? = null
        return try {
            p = Runtime.getRuntime().exec(arrayOf("su", "-c", command))
            val out = StringBuilder()
            val err = StringBuilder()
            val outputFailure = java.util.concurrent.atomic.AtomicReference<java.io.IOException?>()
            val t = Thread { readRootOutput(p?.inputStream, out)?.let { outputFailure.compareAndSet(null, it) } }
            val te = Thread { readRootOutput(p?.errorStream, err)?.let { outputFailure.compareAndSet(null, it) } }
            t.isDaemon = true
            te.isDaemon = true
            t.start()
            te.start()
            val finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                p.destroy()
                t.join(300)
                te.join(300)
                Result(false, -1, out.toString(), Channel.ROOT, "命令超时（${timeoutMs}ms），已掐断")
            } else {
                t.join(1500)
                te.join(1500)
                val code = p.exitValue()
                val text = buildString {
                    append(out)
                    if (err.isNotEmpty()) {
                        if (isNotEmpty()) append('\n')
                        append(err)
                    }
                }
                val readError = outputFailure.get()
                Result(code == 0 && readError == null, code, text.trim(), Channel.ROOT,
                    readError?.let { "命令输出读取失败：${it.message ?: it.javaClass.simpleName}" })
            }
        } catch (t: Throwable) {
            Result(false, -1, "", Channel.ROOT, t.message ?: t.javaClass.simpleName)
        }
    }
}
