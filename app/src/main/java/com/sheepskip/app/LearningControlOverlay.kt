package com.sheepskip.app

import android.content.Intent
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.sheepskip.app.ui.theme.recordingSurface
import com.sheepskip.app.data.AppState
import com.sheepskip.app.engine.RuleEngine
import com.sheepskip.app.engine.RecordingUnavailable
import com.sheepskip.app.engine.RecordingTarget
import com.sheepskip.app.data.RunLog
import com.sheepskip.app.ui.theme.LsColors
import kotlin.math.abs

/** 一个服务连接持有一个控制器。待命只在切窗时核对归属，不采集学习样本。 */
internal class LearningControlOverlay(private val owner: SkipService) {
    companion object {
        var reviewBatch by mutableStateOf<Long?>(null)
    }

    private val main = Handler(Looper.getMainLooper())
    private val wm get() = owner.getSystemService(WindowManager::class.java)
    private var button by mutableStateOf<TextView?>(null)
    val visible get() = button != null
    private var batch = 0L
    private var panel: android.widget.LinearLayout? = null
    private var startingEngine: RuleEngine? = null
    private var startingTicket: Any? = null

    private fun releaseStart(engine: RuleEngine, ticket: Any) {
        engine.endManualRecordingStart(ticket)
        if (startingEngine === engine && startingTicket === ticket) {
            startingEngine = null
            startingTicket = null
        }
    }

    private fun clearStart() {
        val engine = startingEngine ?: return
        val ticket = startingTicket ?: return
        releaseStart(engine, ticket)
    }

    fun selectionEnded(id: Long) {
        if (batch == id) {
            panel?.visibility = android.view.View.VISIBLE
        }
    }

    private val expire = Runnable { cancel("录制准备超时") }

    private fun toast(text: String) = Toast.makeText(owner, text, Toast.LENGTH_SHORT).show()

    fun show(colors: LsColors) {
        if (visible) return
        if (!owner.learningAllowed()) return toast("请先开启普通无障碍守护，并退出其他录制")
        fun dp(value: Int) = (owner.resources.displayMetrics.density * value).toInt()
        val params = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START; x = dp(12); y = dp(220)
            title = "羊跳跳学习"
        }
        OverlayPosition.restore(owner, "recording", params)
        val control = TextView(owner).apply {
            text = "▶ 录制"; contentDescription = "开始录制"; gravity = Gravity.CENTER
            recordingSurface(colors)
            setOnClickListener {
                when {
                    batch != 0L || owner.engine?.waitingForApp != null -> finish()
                    else -> start(this)
                }
            }
        }
        var x = 0; var y = 0; var startX = 0f; var startY = 0f; var moved = false
        val slop = ViewConfiguration.get(owner).scaledTouchSlop
        control.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    x = params.x; y = params.y; startX = event.rawX; startY = event.rawY; moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - startX; val dy = event.rawY - startY
                    if (abs(dx) > slop || abs(dy) > slop) moved = true
                    if (moved) {
                        val screen = owner.resources.displayMetrics
                        params.x = (x + dx).toInt().coerceIn(0, (screen.widthPixels - (panel?.width ?: control.width)).coerceAtLeast(0))
                        params.y = (y + dy).toInt().coerceIn(0, (screen.heightPixels - (panel?.height ?: control.height)).coerceAtLeast(0))
                        runCatching { wm.updateViewLayout(panel ?: control, params) }.onFailure { cancel("窗口不可用") }
                    }
                }
                MotionEvent.ACTION_UP -> if (moved) OverlayPosition.save(owner, "recording", params)
                    else if (control.isEnabled) control.performClick()
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> moved = true
            }
            true
        }
        val row = android.widget.LinearLayout(owner).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            addView(control)
        }
        // 连续录制只跟随真实点击采集节点，不再进入截图/全屏选控件流程。
        try { wm.addView(row, params) } catch (_: Exception) { return toast("无法显示学习按钮，请检查无障碍服务") }
        panel = row
        button = control
        owner.refreshLearningDelivery()
        main.postDelayed(expire, RuleEngine.CAPTURE_TIMEOUT_MS)
        toast("可以在桌面点「录制」，再打开目标应用")
    }

    // 主线程只合并切窗通知。静止时没有循环任务；原生确认先到则取消复核。
    private var probe: Runnable? = null
    private var transition = 0L

    private fun clearProbe() {
        transition++
        probe?.let { main.removeCallbacks(it) }
        probe = null
    }

    fun windowChanged() {
        val control = button ?: return
        val engine = owner.engine ?: return
        val waiting = engine.waitingForApp ?: return
        // 首个切窗信号固定检查时间；读取期间的切窗由服务的 eventGeneration 拒绝旧结果。
        if (probe != null) return
        val ticket = transition
        fun current() = ticket == transition && button === control && batch == 0L &&
            owner.engine === engine && engine.waitingForApp === waiting && owner.learningAllowed()
        fun schedule(retry: Boolean) {
            val task = Runnable {
                if (!current()) return@Runnable
                owner.resolveLearningTarget { result ->
                    if (!current()) return@resolveLearningTarget
                    probe = null
                    val target = result.mapCatching { it?.requireReady() }
                    val pkg = target.getOrNull()
                    val error = target.exceptionOrNull()
                    val reason = (error as? RecordingUnavailable)?.reason
                    when {
                        pkg != null -> waiting(pkg)
                        reason == "excluded_app" -> RunLog.event("recording.standby", "reason" to reason)
                        !retry -> schedule(true)
                        error == null -> RunLog.event("recording.standby", "reason" to "still_home")
                        else -> {
                            RunLog.event("recording.standby", "reason" to (reason ?: "window_changed"))
                            engine.waitingForApp = null
                            clearProbe()
                            control.text = "▶ 未录制 · 重试"
                            control.contentDescription = "未能确认目标应用，点击重试"
                            toast((error as? RecordingUnavailable)?.message ?: "未录制：无法确认前台窗口")
                        }
                    }
                }
            }
            probe = task
            main.postDelayed(task, if (retry) 450L else 150L)
        }
        schedule(false)
    }

    private fun start(control: TextView) {
        if (button !== control || !control.isEnabled) return
        val engine = owner.engine ?: return
        val ticket = engine.beginManualRecordingStart()
        startingEngine = engine
        startingTicket = ticket
        control.isEnabled = false
        resolveStart(control, null, engine, ticket)
    }

    private fun resolveStart(control: TextView, previous: RecordingTarget?, engine: RuleEngine, ticket: Any) {
        fun current() = button === control && owner.engine === engine && engine.manualRecordingStartCurrent(ticket)
        owner.resolveLearningTarget { result ->
            if (button !== control) return@resolveLearningTarget releaseStart(engine, ticket)
            if (!current()) { releaseStart(engine, ticket); return@resolveLearningTarget }
            val target = result.getOrNull()
            if (previous == null && target != null && !target.pageReady) {
                // 只给同包同窗的页面信息一次到达机会，不能跟随切换后的另一个应用。
                val task = Runnable {
                    probe = null
                    if (current()) resolveStart(control, target, engine, ticket)
                    else releaseStart(engine, ticket)
                }
                probe = task
                main.postDelayed(task, 450L)
                return@resolveLearningTarget
            }
            control.isEnabled = true
            try {
                runCatching {
                    result.getOrThrow()
                    if (previous != null && target == null)
                        throw RecordingUnavailable("window_changed", "未录制：目标窗口已切换")
                    val pkg = target?.requireReady(previous)
                    check(owner.engine === engine) { "服务未就绪" }
                    if (pkg == null) {
                        control.text = "■ 停止"; control.contentDescription = "停止录制"
                        main.removeCallbacks(expire)
                        main.postDelayed(expire, RuleEngine.CAPTURE_TIMEOUT_MS)
                        engine.waitingForApp = { target ->
                            if (button === control && owner.engine === engine && owner.learningAllowed()) {
                                runCatching { begin(control, engine, target, fromHome = true) }
                                    .onFailure { cancel("启动失败"); toast(it.message ?: "无法录制") }
                            }
                        }
                        RunLog.event("recording.standby", "reason" to "armed")
                        toast("请打开目标应用，仅记录控件单击")
                    } else begin(control, engine, pkg, fromHome = false)
                }.onFailure {
                    RunLog.event("recording.start_failed", "reason" to ((it as? RecordingUnavailable)?.reason ?: "window_changed"))
                    control.text = "▶ 未录制 · 重试"
                    control.contentDescription = "未开始录制，点击重试"
                    toast(it.message ?: "无法录制，请重试")
                }
            } finally { releaseStart(engine, ticket) }
        }
    }

    private fun begin(control: TextView, engine: RuleEngine, pkg: String, fromHome: Boolean) {
        if (fromHome) engine.startCapture(pkg, com.sheepskip.app.engine.SkipType.SPLASH.key)
        else engine.startCapture(pkg)
        engine.waitingForApp = null
        clearProbe()
        batch = owner.settings.captureSince
        main.removeCallbacks(expire)
        control.text = "■ 录制中 · 停止"; control.contentDescription = "停止录制并编辑规则"
        owner.refreshLearningDelivery()
    }

    fun finish() {
        val id = batch
        val control = button ?: return
        if (!control.isEnabled) return
        if (id == 0L) {
            if (owner.engine?.waitingForApp == null) return
            hide()
            RunLog.event("recording.standby", "reason" to "stopped_before_target")
            toast("已停止：未确认目标应用，没有录制步骤")
            return
        }
        val engine = owner.engine ?: return hide()
        control.isEnabled = false
        control.text = "正在保存"
        if (!engine.finishCapture(id)) cancel("录制已结束")
    }

    private fun review(id: Long) {
        reviewBatch = id
        runCatching {
            owner.startActivity(Intent(owner, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }.onFailure { toast("已停止，请回羊跳跳规则页确认") }
        if (AppState.pendingLearns.value.none { it.batch == id }) toast("本次没有录到可识别的点击")
    }

    fun cancel(reason: String) {
        if (batch != 0L && owner.settings.captureSince == batch) owner.engine?.stopCapture(reason)
        hide()
    }

    // 超时或录满后只收起悬浮钮，不从其他应用抢回前台。
    fun ended(id: Long, reason: String) {
        main.post {
            if (id != 0L && batch == id) {
                if (reason == "用户停止" && AppState.pendingLearns.value.none { it.batch == id } && owner.learningAllowed()) {
                    batch = 0L
                    button?.apply {
                        isEnabled = true
                        text = "▶ 重新录制"
                        contentDescription = "本次无样本，点击重新录制"
                    }
                    main.removeCallbacks(expire)
                    main.postDelayed(expire, RuleEngine.CAPTURE_TIMEOUT_MS)
                    owner.refreshLearningDelivery()
                    toast("本次未收到可录制点击，可重新录制；如需手动选点，请从快照入口开启")
                    return@post
                }
                hide()
                if (reason == "用户停止" && owner.learningAllowed()) review(id)
                else if (reason == "超时" || reason == "已录满") toast("录制已结束，请到规则页确认")
            }
        }
    }

    private fun hide() {
        clearProbe()
        main.removeCallbacks(expire)
        owner.engine?.waitingForApp = null
        clearStart()
        val control = button ?: return
        val window = panel ?: control
        batch = 0L; button = null; panel = null
        owner.refreshLearningDelivery()
        runCatching { wm.removeViewImmediate(window) }
    }
}
