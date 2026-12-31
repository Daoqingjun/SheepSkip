package com.sheepskip.app.priv

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import com.sheepskip.app.*
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.util.concurrent.Executors

/** Authenticated abstract Unix socket; no exported preference files, no heartbeat. */
object PrivilegedKeepAlive {
    private val io = Executors.newSingleThreadExecutor { Thread(it, "priv-guard-client").apply { isDaemon = true } }
    @Volatile private var socket: LocalSocket? = null
    @Volatile private var output: PrintWriter? = null
    private val stopAck = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CountDownLatch?>()
    private val intentGeneration = java.util.concurrent.atomic.AtomicLong()
    private var lastBinding = 0L // accessed only on io
    @Volatile var connected = false
        private set

    // A service can bind after the permission setup event, while grants are throttled.
    fun onBound(context: Context, generation: Long) {
        if (connected || !SkipService.canWriteSecure(context) || !A11yRestore.shouldRun(context)) return
        val ticket = PrivilegeService.setupTicket(context) ?: return
        val channel = when {
            PrivilegeService.adbAvailable() -> Privilege.Channel.ADB
            Privilege.shizukuAvailable() -> Privilege.Channel.SHIZUKU
            Privilege.liveRootServer() != null -> Privilege.Channel.ROOT
            else -> return
        }
        sync(context, channel, generation, ticket)
    }

    fun sync(context: Context, channel: Privilege.Channel, binding: Long? = null,
             expectedTicket: Long? = null) {
        val app = context.applicationContext
        val generation = intentGeneration.get()
        val privilegeTicket = expectedTicket ?: PrivilegeService.setupTicket(app) ?: return
        io.execute {
            fun allowed() = generation == intentGeneration.get() && PrivilegeService.isCurrent(privilegeTicket) &&
                (binding == null || binding == SkipService.instance?.connectionGeneration && SkipService.canWriteSecure(app)) &&
                A11yRestore.shouldRun(app) && !AutomationRuntime.isSelected(app) &&
                !ScopedServiceController.blocks(app) && !com.sheepskip.app.data.Settings(app).silentMode
            if (!allowed() || connected) return@execute
            if (binding != null) {
                if (binding <= lastBinding) return@execute
                lastBinding = binding
                KeepAliveDiagnostics.record(app, "priv_guard_bind", channel.name, "generation=$binding")
            }
            val name = "sheepskip.guard.${android.os.Process.myUid()}"
            var failure = ""
            fun connect(): Boolean {
                var stage = "connect"
                val client = LocalSocket()
                try {
                    // Android creates the underlying descriptor lazily in connect().
                    client.connect(LocalSocketAddress(name, LocalSocketAddress.Namespace.ABSTRACT))
                    stage = "timeout"
                    client.soTimeout = 2_000
                    stage = "peer"
                    val peer = client.peerCredentials.uid
                    check(peer == 0 || peer == 2000) { "Unexpected guard UID" }
                    val out = PrintWriter(client.outputStream, true)
                    if (!allowed()) {
                        out.println("STOP")
                        client.close()
                        return false
                    }
                    stage = "write"
                    out.println("RUN")
                    check(!out.checkError())
                    stage = "handshake"
                    val reader = BufferedReader(InputStreamReader(client.inputStream))
                    check(reader.readLine() == "READY")
                    if (!allowed()) {
                        out.println("STOP")
                        client.close()
                        return false
                    }
                    client.soTimeout = 0
                    socket = client
                    output = out
                    connected = true
                    KeepAliveDiagnostics.record(app, "priv_guard_connected", channel.name)
                    // EOF is a real process/channel death; never turn silence into a fault.
                    Thread {
                        runCatching {
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line == "STOPPED") stopAck.get()?.countDown()
                                if (line == "FRAMEWORK_DIED" || line == "FRAMEWORK_READY") {
                                    KeepAliveDiagnostics.record(app, "framework_channel", result = line)
                                    if (line == "FRAMEWORK_READY") A11yRestore.onFrameworkReady(app)
                                }
                            }
                        }
                        if (socket === client) { connected = false; socket = null; output = null }
                        runCatching { client.close() }
                        KeepAliveDiagnostics.record(app, "priv_guard_disconnected")
                    }.apply { this.name = "priv-guard-death"; isDaemon = true }.start()
                    return true
                } catch (error: Exception) {
                    runCatching { client.close() }
                    failure = guardFailure(stage, error)
                    return false
                }
            }
            if (connect()) return@execute
            if (channel == Privilege.Channel.NONE) return@execute
            KeepAliveDiagnostics.record(app, "priv_guard_connect", channel.name, failure)
            if (!failure.startsWith("connect:")) return@execute
            val apk = app.applicationInfo.sourceDir.replace("'", "'\\''")
            val command = "CLASSPATH='$apk' app_process /system/bin com.sheepskip.app.priv.PrivilegedGuardMain ${app.packageName} ${android.os.Process.myUid()}"
            // The bootstrap process forks its child using ProcessBuilder and exits after READY.
            repeat(2) {
                if (!allowed()) return@execute
                val launch = if (channel == Privilege.Channel.ROOT)
                    Privilege.execRootServer(command + " bootstrap", 8_000L, current = ::allowed)
                else Privilege.exec(app, channel, command + " bootstrap", 8_000L)
                val detail = guardLaunchDetail(launch.output, launch.error)
                KeepAliveDiagnostics.record(app, "priv_guard_start", channel.name,
                    "attempt=${it + 1},ok=${launch.ok},exit=${launch.exitCode},stage=$detail")
                // A bootstrap pipe failure does not prove the child failed; verify its handshake.
                if (!allowed()) return@execute
                if (connect()) return@execute
                KeepAliveDiagnostics.record(app, "priv_guard_connect", channel.name, "attempt=${it + 1},$failure")
                if (detail.startsWith("listen:") || !failure.startsWith("connect:")) return@execute
            }
            KeepAliveDiagnostics.record(app, "priv_guard_start", channel.name, "not_ready_after_two_attempts")
        }
    }

    /** Called on recovery worker before disableSelf; wait briefly for remote stop acknowledgement. */
    fun stop() {
        intentGeneration.incrementAndGet()
        val ack = java.util.concurrent.CountDownLatch(1)
        stopAck.set(ack)
        val active = connected
        runCatching { output?.println("STOP") }
        if (active && android.os.Looper.myLooper() != android.os.Looper.getMainLooper())
            ack.await(1_000L, java.util.concurrent.TimeUnit.MILLISECONDS)
        stopAck.compareAndSet(ack, null)
        connected = false
        output = null
        runCatching { socket?.close() }
        socket = null
    }
}
