package com.sheepskip.app.priv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import com.sheepskip.app.PrivilegeActivity
import java.util.concurrent.atomic.AtomicBoolean

/** 搜索期间的短时前台服务，允许直接从通知提交配对码。 */
class AdbPairService : Service() {
    companion object {
        const val ACTION_START = "com.sheepskip.app.ADB_PAIR_START"
        const val ACTION_STOP = "com.sheepskip.app.ADB_PAIR_STOP"
        const val ACTION_SUBMIT = "com.sheepskip.app.ADB_PAIR_SUBMIT"
        const val EVENT = "com.sheepskip.app.ADB_PAIR_EVENT"
        const val EXTRA_STATUS = "status"
        const val EXTRA_OK = "ok"
        const val EXTRA_TEXT = "text"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_MANUAL_PAIRING = "manual_pairing"
        const val CHANNEL_ID = "sheepskip_adb_pair"
        private const val NOTIF_ID = 0xAD8
        private const val RESULT_NOTIF_ID = 0xAD9
        private const val KEY_REMOTE_INPUT = "sheepskip_pair_code"
        private const val REQ_CODE = 0xA0B1
        private const val REQ_STOP = 0xA0B2
        private const val REQ_OPEN = 0xA0B3
        private const val REQ_MANUAL = 0xA0B4
        private const val SEARCH_TIMEOUT_MS = 5 * 60 * 1000L
        private val pairingInFlight = AtomicBoolean(false)
        @Volatile var running = false
            private set

        private const val EXTRA_RESTORE_WIRELESS = "restore_wireless"

        fun start(ctx: Context, restoreWireless: Boolean = false) {
            if (Build.VERSION.SDK_INT < 30 || !AdbDiscovery.hasLocalNetworkPermission(ctx)) {
                if (restoreWireless) WirelessDebuggingSettings.restoreOff(ctx)
                return
            }
            val i = Intent(ctx, AdbPairService::class.java).setAction(ACTION_START)
                .putExtra(EXTRA_RESTORE_WIRELESS, restoreWireless)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
                else ctx.startService(i)
            } catch (error: RuntimeException) {
                if (restoreWireless && !WirelessDebuggingSettings.restoreOff(ctx))
                    PrivilegeService.log("无线调试关闭未确认，请检查系统开关")
                PrivilegeService.log("无法启动配对服务：${error.javaClass.simpleName}")
            }
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, AdbPairService::class.java).setAction(ACTION_STOP))
        }

        fun submit(ctx: Context, code: String) {
            if (Build.VERSION.SDK_INT < 30 || !AdbDiscovery.hasLocalNetworkPermission(ctx)) return
            val intent = Intent(ctx, AdbPairService::class.java)
                .setAction(ACTION_SUBMIT).putExtra(EXTRA_TEXT, code)
                .putExtra(EXTRA_MANUAL_PAIRING, true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(intent)
            else ctx.startService(intent)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var discovery: AdbDiscovery? = null
    private var target: AdbDiscovery.Found? = null
    private var status = "正在搜索配对服务…"
    private var active = false
    private var pairing = false
    private var session = 0L
    private var worker: Thread? = null
    private var autoStarting = false
    private var restoreWireless = false
    private val timeout = Runnable {
        if (active) {
            status = "配对已超时，请重新开始"
            broadcast("配对超时", false, status, null, 0)
            finish(keepResult = true)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                restoreWireless = restoreWireless || intent.getBooleanExtra(EXTRA_RESTORE_WIRELESS, false)
                if (!active) startSession()
            }
            ACTION_STOP -> finish(keepResult = false)
            ACTION_SUBMIT -> {
                if (!active && intent.getBooleanExtra(EXTRA_MANUAL_PAIRING, false)) startSession()
                if (active) {
                    val code = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                        .ifEmpty { readRemoteInput(intent) }
                    doPair(code)
                } else {
                    // 旧通知在停止后迟到的直接回复不能重启已取消的会话。
                    stopSelf()
                }
            }
            else -> if (!active) stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        release()
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(NotificationChannel(
            CHANNEL_ID, "无线调试配对", NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "配对期间短时搜索本机配对服务"
            setShowBadge(false)
        })
    }

    private fun startSession() {
        active = true
        running = true
        session++
        status = "请打开系统配对码窗口；未自动发现时可输入「配对端口 配对码」"
        getSystemService(NotificationManager::class.java)?.cancel(RESULT_NOTIF_ID)
        startForeground(NOTIF_ID, buildNotification())
        if (!AdbDiscovery.hasLocalNetworkPermission(this)) {
            status = AdbDiscovery.LOCAL_NETWORK_REQUIRED
            broadcast("需要本地网络权限", false, status, null, 0)
            finish(keepResult = true)
            return
        }
        main.postDelayed(timeout, SEARCH_TIMEOUT_MS)
        startSearch()
    }

    private fun startSearch() {
        discovery = AdbDiscovery(this, onError = { error ->
            if (active && !pairing) {
                status = error
                notifyChanged()
                broadcast("服务发现提示", false, error, null, 0)
                if (!AdbDiscovery.hasLocalNetworkPermission(this)) {
                    main.post { if (active) finish(keepResult = true) }
                }
            }
        }) { list ->
            if (active) {
                val previous = target
                target = list.firstOrNull { it.type == AdbDiscovery.TYPE_PAIRING }
                if (target != previous && !pairing) {
                    val p = target
                    status = if (p == null) "未发现配对服务，可输入「配对端口 配对码」手动配对；请保持系统配对码窗口打开"
                    else "已找到本机配对服务：${p.host}:${p.port}"
                    notifyChanged()
                    broadcast(if (p == null) "配对服务已消失" else "找到配对服务",
                        p != null, status, p?.host, p?.port ?: 0)
                }
            }
        }
        discovery?.start()
        broadcast("正在搜索配对服务", true, status, null, 0)
    }

    private fun doPair(input: String) {
        if (pairing) return
        if (!AdbDiscovery.hasLocalNetworkPermission(this)) {
            status = AdbDiscovery.LOCAL_NETWORK_REQUIRED
            broadcast("需要本地网络权限", false, status, null, 0)
            finish(keepResult = true)
            return
        }
        val request = AdbPairInput.parse(input, target?.port)
        if (request == null) {
            status = "请输入六位配对码；未自动发现时输入「配对端口 配对码」，如 37123 012345"
            broadcast("请检查配对输入", false, status, null, 0)
            notifyChanged()
            return
        }
        val code = request.code
        // 手动端口只连接本机回环，不接受其它设备的地址。
        val t = target?.takeUnless { request.manualPort }
            ?: AdbDiscovery.Found(AdbDiscovery.TYPE_PAIRING, "127.0.0.1", request.port)
        if (!pairingInFlight.compareAndSet(false, true)) {
            status = "上一次配对正在结束，请稍后重新提交"
            broadcast("配对进行中", false, status, null, 0)
            notifyChanged()
            return
        }
        pairing = true
        val attempt = session
        status = "正在配对 ${t.host}:${t.port}…"
        notifyChanged()
        broadcast("正在配对", true, status, t.host, t.port)
        worker = Thread({
            val result = try {
                if (!AdbKey.ensure(this)) {
                    AdbPairing.Result.Failed("无法生成或读取本机 ADB 密钥")
                } else if (Thread.currentThread().isInterrupted) {
                    AdbPairing.Result.Failed("配对已停止")
                } else {
                    AdbPairing.pair(t.host, t.port, code)
                }
            } catch (e: Exception) {
                AdbPairing.Result.Failed("配对异常（${e.javaClass.simpleName}）")
            } finally {
                pairingInFlight.set(false)
            }
            main.post {
                if (!active || session != attempt) return@post
                worker = null
                pairing = false
                when (result) {
                    AdbPairing.Result.Success -> {
                        getSharedPreferences("adb_pairing", MODE_PRIVATE)
                            .edit().putBoolean("paired", true).apply()
                        status = "配对成功，正在启动 ADB 特权服务…"
                        broadcast("配对成功", true, status, t.host, t.port)
                        pairing = true
                        autoStarting = true
                        notifyChanged()
                        discovery?.stop()
                        PrivilegeService.startAdb(this) { ok, message ->
                            if (!active || session != attempt) return@startAdb
                            pairing = false
                            autoStarting = false
                            val restored = restorePairingWireless()
                            status = if (ok) "配对成功，$message"
                            else "配对成功，但特权服务启动失败：$message"
                            if (!restored) status += "。无线调试关闭未确认，请检查系统开关"
                            broadcast(if (ok) "ADB 已启动" else "ADB 启动失败", ok, status, null, 0)
                            finish(keepResult = true)
                        }
                    }
                    is AdbPairing.Result.Failed -> {
                        val reason = result.reason.replace(code, "[已隐藏]")
                        status = "配对失败：$reason"
                        broadcast("配对失败", false, reason, t.host, t.port)
                        notifyChanged()
                    }
                }
            }
        }, "AdbPairing").also { it.start() }
    }

    private fun restorePairingWireless(): Boolean {
        if (!restoreWireless) return true
        restoreWireless = false
        return WirelessDebuggingSettings.restoreOff(this).also { restored ->
            PrivilegeService.log(if (restored) "已恢复无线调试为关闭" else "无线调试关闭未确认，请检查系统开关")
        }
    }

    private fun release() {
        active = false
        running = false
        session++
        if (autoStarting) {
            autoStarting = false
            PrivilegeService.stopAdb()
        }
        restorePairingWireless()
        main.removeCallbacks(timeout)
        discovery?.stop()
        discovery = null
        target = null
        pairing = false
        worker?.let {
            it.interrupt()
            AdbPairing.cancel()
        }
        worker = null
    }

    private fun finish(keepResult: Boolean) {
        release()
        if (keepResult) {
            // 直接回复后系统可能保留旧前台通知；用独立结果 ID，避免同 ID 更新被合并。
            stopForeground(STOP_FOREGROUND_REMOVE)
            getSystemService(NotificationManager::class.java)?.apply {
                cancel(NOTIF_ID)
                notify(RESULT_NOTIF_ID, buildNotification())
            }
        } else {
            stopForeground(STOP_FOREGROUND_REMOVE)
            getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
            broadcast("配对已停止", false, "", null, 0)
        }
        stopSelf()
    }

    private fun readRemoteInput(intent: Intent): String =
        RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(KEY_REMOTE_INPUT)?.toString().orEmpty()

    private fun buildNotification(): Notification {
        val stopPi = PendingIntent.getService(
            this, REQ_STOP, Intent(this, AdbPairService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openIntent = if (active) WirelessDebuggingSettings.intent()
            else Intent(this, PrivilegeActivity::class.java)
        val openPi = PendingIntent.getActivity(
            this, REQ_OPEN, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(if (active) "无线调试配对" else "无线调试配对结果")
            .setContentText(status)
            .setStyle(NotificationCompat.BigTextStyle().bigText(status))
            .setContentIntent(openPi)
            .setOngoing(active)
            .setAutoCancel(!active)
            .setOnlyAlertOnce(true)
        if (active) {
            builder.setDeleteIntent(stopPi).addAction(
                android.R.drawable.ic_menu_close_clear_cancel, "停止", stopPi
            )
            if (!pairing) {
                val mutableFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                    PendingIntent.FLAG_MUTABLE else 0
                val submitPi = PendingIntent.getService(
                    this, REQ_CODE,
                    Intent(this, AdbPairService::class.java).setAction(ACTION_SUBMIT),
                    mutableFlag or PendingIntent.FLAG_UPDATE_CURRENT
                )
                builder.addAction(NotificationCompat.Action.Builder(
                    android.R.drawable.ic_menu_edit, "输入配对码", submitPi
                ).addRemoteInput(RemoteInput.Builder(KEY_REMOTE_INPUT)
                    .setLabel(if (target == null) "配对端口 配对码（空格分隔）" else "六位配对码，或 配对端口 配对码")
                    .build())
                    .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
                    .setShowsUserInterface(false)
                    .build())
                val manualPi = PendingIntent.getActivity(
                    this, REQ_MANUAL, Intent(this, PrivilegeActivity::class.java)
                        .putExtra(EXTRA_MANUAL_PAIRING, true),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                builder.addAction(android.R.drawable.ic_menu_edit, "手动配对", manualPi)
            }
        }
        return builder.build()
    }

    private fun notifyChanged() {
        getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, buildNotification())
    }

    private fun broadcast(title: String, ok: Boolean, text: String, host: String?, port: Int) {
        sendBroadcast(Intent(EVENT).setPackage(packageName)
            .putExtra(EXTRA_STATUS, title).putExtra(EXTRA_OK, ok)
            .putExtra(EXTRA_TEXT, text).putExtra(EXTRA_HOST, host ?: "").putExtra(EXTRA_PORT, port))
    }
}

/** 通知回复和页面表单共用的输入边界，不读取或记录配对码。 */
internal object AdbPairInput {
    data class Request(val port: Int, val code: String, val manualPort: Boolean)

    fun parse(input: String, discoveredPort: Int? = null): Request? {
        val parts = input.trim().split(Regex("\\s+"))
        val manual = parts.size == 2
        if (parts.size !in 1..2) return null
        val code = parts.last()
        if (code.length != 6 || code.any { it !in '0'..'9' }) return null
        val port = if (manual) {
            val text = parts.first()
            if (text.length !in 1..5 || text.any { it !in '0'..'9' }) return null
            text.toIntOrNull()
        } else discoveredPort
        if (port == null || port !in 1..65535) return null
        return Request(port, code, manual)
    }
}
