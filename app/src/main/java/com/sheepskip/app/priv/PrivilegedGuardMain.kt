package com.sheepskip.app.priv

import android.content.Context
import android.database.ContentObserver
import android.net.LocalServerSocket
import android.os.*
import android.provider.Settings
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

// Only forward a stage and exception type. Raw process output can contain private paths.
internal fun guardFailure(stage: String, error: Throwable): String {
    val cause = error.cause ?: error
    val errno = Regex("\\b(EADDRINUSE|EACCES|EPERM|ECONNREFUSED|ENOENT|ETIMEDOUT)\\b")
        .find(cause.message.orEmpty())?.value
    return "$stage:${cause.javaClass.simpleName}" + (errno?.let { ":$it" } ?: "")
}

internal fun guardLaunchDetail(output: String, error: String?): String {
    val marker = Regex("GUARD (?:ready|[a-z_]{1,24}:[A-Za-z0-9_]{1,60}(?::E[A-Z]{1,20})?)")
    return output.lineSequence().firstOrNull { marker.matches(it) }?.removePrefix("GUARD ")
        ?: when (error) {
            "root_server_unavailable", "root_setup_cancelled" -> error
            null -> "no_reply"
            else -> "command_error"
        }
}

/** app_process entry, only entered under an externally authorized shell/root identity. */
object PrivilegedGuardMain {
    private fun fail(detail: String): Nothing {
        println("GUARD $detail")
        System.out.flush()
        kotlin.system.exitProcess(1)
    }

    private inline fun <T> initializing(stage: String, action: () -> T): T = try {
        action()
    } catch (e: Exception) {
        fail(guardFailure(stage, e))
    }

    @JvmStatic fun main(args: Array<String>) {
        if (args.size < 2 || args[0] != "com.sheepskip.app") return
        val uid = args[1].toIntOrNull() ?: return
        if (android.os.Process.myUid() !in listOf(0, 2000)) fail("identity:Rejected")
        if (args.getOrNull(2) == "bootstrap") {
            val cp = System.getenv("CLASSPATH") ?: fail("bootstrap:MissingClasspath")
            val child = initializing("spawn") {
                ProcessBuilder("/system/bin/app_process", "/system/bin",
                    PrivilegedGuardMain::class.java.name, args[0], args[1])
                    .apply { environment()["CLASSPATH"] = cp; redirectErrorStream(true) }.start()
            }
            // Ignore runtime warnings before READY. Never relay raw stderr to the app.
            val reader = BufferedReader(InputStreamReader(child.inputStream))
            initializing("bootstrap") {
                while (true) {
                    val line = reader.readLine() ?: fail("bootstrap:ChildEOF")
                    if (line == "READY") {
                        println("GUARD ready")
                        System.out.flush()
                        kotlin.system.exitProcess(0)
                    }
                    if (line.startsWith("GUARD ")) fail(guardLaunchDetail(line, null))
                }
            }
        }
        val user = uid / 100000
        if (user != 0) fail("profile:UnsupportedUser")
        val server = initializing("listen") { LocalServerSocket("sheepskip.guard.$uid") }
        val context = initializing("context") {
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
            val threadClass = Class.forName("android.app.ActivityThread")
            val thread = threadClass.getMethod("systemMain").invoke(null)
            threadClass.getMethod("getSystemContext").invoke(thread) as Context
        }
        val handler = Handler(Looper.myLooper()!!)
        val desired = AtomicBoolean(false)
        val ownerConnected = AtomicBoolean(false)
        val ownerWriter = java.util.concurrent.atomic.AtomicReference<PrintWriter?>()
        val queued = AtomicBoolean(false)
        val restartTimes = java.util.ArrayDeque<Long>()
        fun allowRestart(): Boolean = synchronized(restartTimes) {
            val now = SystemClock.elapsedRealtime()
            while (restartTimes.isNotEmpty() && now - restartTimes.first > 60_000L) restartTimes.removeFirst()
            if (restartTimes.size >= 3) false else { restartTimes.addLast(now); true }
        }
        fun repair() {
            // While the owner lives it arbitrates user intent and all writes.
            if (!desired.get() || ownerConnected.get()) return
            // Never bypass the owner's persistent budget or its newer mode/stop intent.
            if (!allowRestart()) return
            runCatching {
                ProcessBuilder("/system/bin/am", "start-foreground-service", "--user", user.toString(),
                    "-n", "${args[0]}/.KeepAliveService").start().also { process ->
                    if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroy()
                }
            }
        }
        val observer = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                if (desired.get() && queued.compareAndSet(false, true)) handler.postDelayed({
                    queued.set(false)
                    repair()
                }, 1_000L)
            }
        }
        initializing("observer") {
            context.contentResolver.registerContentObserver(Settings.Secure.getUriFor(
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, observer)
            context.contentResolver.registerContentObserver(Settings.Secure.getUriFor(
                Settings.Secure.ACCESSIBILITY_ENABLED), false, observer)
        }
        var frameworkBinder: IBinder? = null
        var frameworkDeath: IBinder.DeathRecipient? = null
        var frameworkGeneration = 0L
        fun watchFramework(attempt: Int = 0) {
            if (attempt > 5) return
            val binder = runCatching { PrivilegedSystemServices.resolve("accessibility") }.getOrNull()
            if (binder == null || !binder.isBinderAlive) {
                handler.postDelayed({ watchFramework(attempt + 1) }, (1L shl attempt) * 1_000L)
                return
            }
            if (binder === frameworkBinder) return
            frameworkDeath?.let { old -> runCatching { frameworkBinder?.unlinkToDeath(old, 0) } }
            frameworkBinder = binder
            val generation = ++frameworkGeneration
            val death = IBinder.DeathRecipient {
                handler.post {
                    if (generation != frameworkGeneration || frameworkBinder !== binder) return@post
                    runCatching { binder.unlinkToDeath(frameworkDeath!!, 0) }
                    frameworkBinder = null
                    frameworkDeath = null
                    ownerWriter.get()?.println("FRAMEWORK_DIED")
                    // Framework can restart without changing BOOT_COUNT or kernel uptime.
                    handler.postDelayed({ watchFramework() }, 1_000L)
                }
            }
            frameworkDeath = death
            if (runCatching { binder.linkToDeath(death, 0) }.isFailure) {
                frameworkBinder = null
                frameworkDeath = null
                handler.postDelayed({ watchFramework(attempt + 1) }, 1_000L)
                return
            }
            if (generation > 1 && desired.get()) {
                ownerWriter.get()?.println("FRAMEWORK_READY")
                runCatching {
                    context.contentResolver.unregisterContentObserver(observer)
                    context.contentResolver.registerContentObserver(Settings.Secure.getUriFor(
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, observer)
                    context.contentResolver.registerContentObserver(Settings.Secure.getUriFor(
                        Settings.Secure.ACCESSIBILITY_ENABLED), false, observer)
                }
                repair()
            }
        }
        watchFramework()
        println("READY")
        System.out.flush()
        Thread {
            while (true) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                if (client.peerCredentials.uid != uid) { client.close(); continue }
                try {
                    ownerConnected.set(true)
                    val reader = BufferedReader(InputStreamReader(client.inputStream))
                    val writer = PrintWriter(client.outputStream, true)
                    ownerWriter.set(writer)
                    while (true) {
                        when (reader.readLine() ?: break) {
                            "RUN" -> { desired.set(true); writer.println("READY") }
                            "STOP" -> { desired.set(false); writer.println("STOPPED") }
                        }
                    }
                } finally {
                    ownerWriter.set(null)
                    client.close()
                    ownerConnected.set(false)
                    if (desired.get() && allowRestart()) {
                        // One attempt per owner death, not an endless restart/heartbeat loop.
                        runCatching {
                            val process = ProcessBuilder("/system/bin/am", "start-foreground-service",
                                "--user", user.toString(), "-n", "${args[0]}/.KeepAliveService").start()
                            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroy()
                        }
                    }
                    // No owner returned: release a stale privileged guard after a finite grace period.
                    handler.postDelayed({ if (!ownerConnected.get()) {
                        desired.set(false)
                        context.contentResolver.unregisterContentObserver(observer)
                        server.close()
                        kotlin.system.exitProcess(0)
                    } }, 60_000L)
                }
            }
        }.apply { name = "priv-owner"; isDaemon = true }.start()
        Looper.loop()
    }
}
