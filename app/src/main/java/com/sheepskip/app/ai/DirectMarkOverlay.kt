package com.sheepskip.app.ai

import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.compose.ui.graphics.toArgb
import com.sheepskip.app.SkipService
import com.sheepskip.app.ui.theme.LsColors
import com.sheepskip.app.ui.theme.recordingSurface
import com.sheepskip.app.data.RunLog
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

/** Display coordinates stay fixed even if the target leaves its splash screen. */
internal data class DirectMarkFrame(val tree: AiSnapshot, val identity: AiRecordingContext,
    val width: Int, val height: Int, val bitmap: android.graphics.Bitmap? = null, val savedAt: Long = 0L)

/** Service-owned, short-lived overlay. It never dispatches a target action or polls for nodes. */
internal class DirectMarkOverlay(private val service: SkipService) {
    val state = MutableStateFlow(DirectMarkState())
    private val handler = Handler(Looper.getMainLooper())
    private val wm = service.getSystemService(WindowManager::class.java)
    private val managers = mutableMapOf<View, WindowManager>()
    private fun attach(view: View, params: WindowManager.LayoutParams) {
        managers[view] = com.sheepskip.app.ManualOverlay.attach(service, view, params)
    }
    private var bar: View? = null
    private var marker: View? = null
    @Volatile private var epoch = 0L
    private val snapshot get() = frozen?.tree
    private val context get() = frozen?.identity
    private var frozen: DirectMarkFrame? = null
    private var capturing = false
    private var selected: AiSnapshotNode? = null
    private var colors: LsColors? = null
    private var barAtTop = false
    private var ballX = 0
    private var ballY = 240
    private val timeout = Runnable { stop("标记已超时，请重新开始") }

    @Volatile var learningWindow: com.sheepskip.app.engine.SnapshotWindow? = null
        private set
    val learningMode get() = learningWindow != null
    private var recordingBatch = 0L
    internal fun captureRecordingStep() { if (recordingBatch > 0L) capture() }
    private var pointOnly = false
    private var draft: com.sheepskip.app.data.LearnCandidate? = null
    private var anchorMode = false
    private var pointX = 0
    private var pointY = 0

    fun start(appId: String, goal: String, scene: AiRecordingScene, palette: LsColors,
        learning: com.sheepskip.app.engine.SnapshotWindow? = null) {
        require(appId != service.packageName && scene != AiRecordingScene.Unspecified)
        if (appId.isNotBlank()) AiRecording(appId).validate()
        require(goal.length <= 2000)
        stop()
        learningWindow = learning
        recordingBatch = service.recordingStepBatch
        pointOnly = false
        colors = palette
        state.value = DirectMarkState(appId, goal, scene, true,
            if (learning != null) "在当前页面或目标应用中点快照" else "打开目标应用，到需要录制的页面点悬浮球")
        try { showBar(); if (learning == null) handler.postDelayed(timeout, 120000) }
        catch (e: com.sheepskip.app.ManualOverlay.PermissionNeeded) {
            stop(com.sheepskip.app.ManualOverlay.REQUIRED)
            if (learning != null) com.sheepskip.app.ManualOverlay.request(service, com.sheepskip.app.ManualOverlay.Action.SNAPSHOT) {
                putExtra("image", learning.includeImage)
            } else com.sheepskip.app.ManualOverlay.request(service, com.sheepskip.app.ManualOverlay.Action.MARK) {
                putExtra("appId", appId); putExtra("goal", goal); putExtra("scene", scene.name)
            }
        }
        catch (e: Exception) { stop("无法显示标记浮条，请检查无障碍连接和悬浮窗权限") }
        service.refreshLearningDelivery()
    }

    fun stop(message: String = "录制已停止") {
        val previousBatch = recordingBatch
        recordingBatch = 0L
        epoch++
        handler.removeCallbacks(timeout)
        learningWindow = null
        selected = null; draft = null; anchorMode = false
        remove(marker); marker = null; remove(bar); bar = null
        frozen?.bitmap?.recycle(); frozen = null; capturing = false
        state.value = state.value.copy(active = false, message = message, step = null, candidate = null)
        service.recordingSelectionEnded(previousBatch)
        service.refreshLearningDelivery()
    }

    private fun capture() {
        if (!state.value.active || capturing) return
        val tapPage = service.snapshotPageGeneration
        capturing = true
        val token = ++epoch
        val controls = learningMode
        val notices = com.sheepskip.app.engine.LearningSnapshotStore.notice
        if (controls) notices.value = "尚未收到本次快照的保存确认，请核对下方时间。"
        remove(marker); marker = null; remove(bar); bar = null
        frozen?.bitmap?.recycle(); frozen = null
        selected = null; draft = null; anchorMode = false
        state.value = state.value.copy(message = "正在冻结当前页面", step = null, candidate = null)
        // A layout copy never photographs our button and need not wait for the compositor.
        val watchdog = Runnable {
            if (token == epoch && capturing) {
                RunLog.event("snapshot.timeout")
                stop("快照未收到系统回执，录制已结束")
                hint(state.value.message)
            }
        }
        fun request() {
            if (token != epoch || !state.value.active) return
            if (controls && service.snapshotPageGeneration != tapPage) {
                capturing = false
                notices.value = "页面已变化，未拍摄其他页面，请再点快照"
                hint(notices.value)
                runCatching { showBar() }.onFailure { stop("无法显示快照按钮") }
                return
            }
            handler.postDelayed(watchdog, 5000)
            service.captureMarkedFrame(state.value.appId) { result ->
                handler.removeCallbacks(watchdog)
                if (token != epoch || !state.value.active) {
                    result.getOrNull()?.bitmap?.recycle()
                    return@captureMarkedFrame
                }
                capturing = false
                result.fold(onSuccess = { frame ->
                    if (learningMode && recordingBatch == 0L) {
                        val notice = com.sheepskip.app.engine.LearningSnapshotStore.notice.value
                        stop("快照已保存，正在打开本机副本")
                        if (notice.isNotBlank()) hint(notice)
                        runCatching { service.startActivity(Intent(service, com.sheepskip.app.MainActivity::class.java)
                            .putExtra("open_learning_snapshot", frame.savedAt)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)) }
                            .onFailure { hint("快照已保存，请回羊跳跳点「打开快照」") }
                        return@captureMarkedFrame
                    }
                    frozen = frame
                    // The detached evidence remains usable until explicit stop or service loss.
                    // Do not expire a frozen copy while the user is inspecting or saving it.
                    handler.removeCallbacks(timeout)
                    state.value = state.value.copy(message = if (frame.tree.complete) "已定格，轻点目标按钮" else "已定格，但节点不完整")
                    try { showMarker(frame.tree); showBar() } catch (e: RuntimeException) {
                        RunLog.event("snapshot.display_failure", "reason" to e.javaClass.simpleName)
                        stop("无法显示定格窗口，录制已停止")
                        hint(state.value.message)
                        return@captureMarkedFrame
                    }
                    RunLog.event("snapshot.detached", "windowId" to frame.identity.windowId,
                        "route" to if (frame.bitmap == null) "controls" else "image")
                    if (learningMode) hint(when {
                        !frame.tree.complete -> "快照不完整，请选带标识的控件或重拍"
                        frame.bitmap == null -> "控件已定格，请选跳过或关闭所在的小框"
                        else -> "已定格，请点跳过或关闭；也可切换指点"
                    })
                    else if (frame.tree.complete && frame.tree.nodes.none { it.attr["clickable"]?.toString() == "true" })
                        state.value = state.value.copy(message = "画面已冻结，但目标未提供可点击控件，标记不可启用")
                }, onFailure = {
                    state.value = state.value.copy(message = it.message ?: "无法冻结当前页面，请重试")
                    if (controls) notices.value = "本次未保存 · ${state.value.message}"
                    android.widget.Toast.makeText(service, state.value.message, android.widget.Toast.LENGTH_LONG).show()
                    runCatching { showBar() }.onFailure { stop("无法显示录制按钮") }
                })
            }
        }
        if (learningWindow?.includeImage == false) request()
        else handler.postDelayed({ request() }, if (controls) 50L else 120L)
    }

    private fun hint(text: String) = android.widget.Toast.makeText(service, text, android.widget.Toast.LENGTH_SHORT).show()

    private fun selectLearning(tree: AiSnapshot, x: Int, y: Int) {
        if (capturing || !frameSizeUnchanged()) return
        val image = frozen ?: return
        val picker = com.sheepskip.app.engine.SnapshotLearning
        runCatching {
            if (anchorMode) {
                val old = checkNotNull(draft)
                val anchor = picker.anchor(tree, x, y, image.width, image.height, checkNotNull(selected).id)
                draft = old.copy(region = checkNotNull(old.region).copy(evidence = anchor))
                anchorMode = false
                hint("已添加页面条件：${anchor.take(38)}")
            } else {
                val next = picker.draft(tree, x, y, image.width, image.height, pointOnly, System.currentTimeMillis(),
                    controlsOnly = image.bitmap == null)
                selected = picker.pick(tree, x, y, image.width, image.height, pointOnly)
                pointX = x; pointY = y; draft = next
                hint(when {
                    next.region?.evidence == "" -> "请点「标识」，再选弹窗或页面独有的标题或控件"
                    next.region?.x != null -> "已标记指点位置，不会点击整块区域的中心"
                    next.region != null -> "已选空白控件，点击框内中心"
                    else -> "已选：${directMarkLabel(checkNotNull(selected))}"
                })
            }
        }.onFailure {
            // An invalid replacement must not leave Confirm pointing at the previous target.
            if (!anchorMode) { selected = null; draft = null }
            hint(it.message ?: "请重新选择")
        }
        marker?.invalidate(); showBar()
    }

    private fun finishLearning() {
        if (capturing || !frameSizeUnchanged()) return
        val candidate = draft ?: return
        val identity = context ?: return
        val tree = snapshot ?: return
        val targetId = selected?.id ?: return
        if (candidate.region?.evidence == "") { anchorMode = true; hint("请选择弹窗或页面独有的标识"); showBar(); return }
        val token = ++epoch
        capturing = true
        remove(bar); bar = null
        val id = recordingBatch
        if (id > 0L) {
            service.saveRecordingSelection(candidate, identity, id, tree, targetId) { result ->
                if (token != epoch || !state.value.active) return@saveRecordingSelection
                capturing = false
                result.fold(onSuccess = { added ->
                    stop("已返回连续录制")
                    hint(if (added) "本步已加入，请在原页面继续操作" else "该目标已在本次草稿中，未重复添加")
                }, onFailure = { hint(it.message ?: "保存失败"); showBar() })
            }
            return
        }
        CoroutineScope(Dispatchers.IO).launch {
            val result = runCatching {
                check(token == epoch)
                com.sheepskip.app.engine.SnapshotLearning.verify(tree, targetId, candidate)
                service.saveMarkedLearning(candidate, identity)
            }
            handler.post {
                if (token != epoch || !state.value.active) return@post
                capturing = false
                result.fold(onSuccess = {
                    stop("快照草稿已保存")
                    com.sheepskip.app.LearningControlOverlay.reviewBatch = candidate.batch
                    runCatching { service.startActivity(Intent(service, com.sheepskip.app.MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)) }
                        .onFailure { hint("请回羊跳跳确认快照草稿") }
                }, onFailure = { hint(it.message ?: "保存草稿失败"); showBar() })
            }
        }
    }

    private fun choose(node: AiSnapshotNode) {
        if (capturing || !frameSizeUnchanged()) return
        selected = node
        state.value = state.value.copy(message = "已选：${directMarkLabel(node)}，确认后自动保存草稿")
        marker?.invalidate()
        showBar()
    }

    private fun finish() {
        if (!frameSizeUnchanged()) return
        val tree = snapshot ?: return
        val node = selected ?: return
        val identity = context ?: return
        if (capturing || !service.markedEvidenceAllowed(tree.appId, identity)) {
            stop("服务或保护状态已变化，请重新录制")
            return
        }
        capturing = true
        val current = state.value
        val token = ++epoch
        val step = AiRecordingStep(java.util.UUID.randomUUID().toString(), tree, setOf(node.id), current.goal, identity)
        val candidate = runCatching { directMarkCandidate(tree, node.id, current.scene) }
        state.value = current.copy(message = "正在保存录制草稿")
        // Confirm detached evidence only: never re-read or click the now-changed target page.
        remove(bar); bar = null
        CoroutineScope(Dispatchers.IO).launch {
            val saved = runCatching {
                AiAssistantStore(File(service.noBackupFilesDir, "ai-assistant")).recordings()
                    .saveMarkedStep(step, current.scene, current.goal, candidate.getOrDefault(""))
            }
            handler.post {
                if (token != epoch || !state.value.active) return@post
                capturing = false
                saved.fold(onSuccess = {
                    stop("录制草稿已保存")
                    state.value = current.copy(appId = tree.appId, active = false, step = step,
                        candidate = candidate.getOrNull(), draftId = step.id,
                        message = candidate.exceptionOrNull()?.message ?: "草稿已保存，可在编辑页启用")
                    DirectMarkNavigation.destination.value = tree.appId to step.id
                    runCatching { service.startActivity(Intent(service, com.sheepskip.app.MainActivity::class.java)
                        .putExtra("direct_mark_app", tree.appId).putExtra("direct_mark_draft", step.id)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)) }
                }, onFailure = {
                    state.value = current.copy(message = "草稿保存失败，请重新确认：${it.message.orEmpty().take(80)}")
                    showBar()
                })
            }
        }
    }

    private fun reselect() {
        selected = null; draft = null; anchorMode = false
        if (learningMode) hint(if (pointOnly) "请点要按下的准确位置" else "请选择跳过或关闭控件")
        state.value = state.value.copy(message = "画面已冻结，轻点目标按钮")
        marker?.invalidate()
        showBar()
    }

    private fun showBar() {
        remove(bar)
        val palette = checkNotNull(colors)
        val layout = android.widget.LinearLayout(service).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            if (snapshot != null) setPadding(dp(8), 0, dp(8), 0)
            recordingSurface(palette)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        fun button(label: String, action: () -> Unit) {
            layout.addView(android.widget.TextView(service).apply {
                text = label; contentDescription = label; textSize = if (snapshot == null) 14f else 13f
                gravity = Gravity.CENTER; minHeight = dp(48)
                val pad = dp(if (learningMode) 8 else 12)
                setPadding(pad, 0, pad, 0); setTextColor(palette.textPrimary.toArgb())
                isClickable = true; setOnClickListener { action() }
            })
        }
        if (snapshot == null && recordingBatch > 0L) {
            button("重拍本步", ::capture)
            button("返回录制") { stop() }
            bar = layout
            attach(layout, WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = dp(56) })
            return
        }
        if (snapshot == null) {
            button(if (learningMode) "快照" else "标记", ::capture)
            layout.contentDescription = "录制悬浮球，点击标记，长按停止"
            layout.setOnLongClickListener { stop(); true }
            val ball = layout.getChildAt(0)
            val side = dp(56) + 2 * dp(com.sheepskip.app.ui.theme.recordingGutterDp)
            ball.layoutParams = android.widget.LinearLayout.LayoutParams(dp(56), dp(56))
            (ball as android.widget.TextView).apply {
                setPadding(0, 0, 0, 0)
                setSingleLine()
                if (android.os.Build.VERSION.SDK_INT >= 26)
                    setAutoSizeTextTypeUniformWithConfiguration(10, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            }
            ball.contentDescription = if (learningMode) "快照，长按停止" else "标记，长按停止"
            var downX = 0f; var downY = 0f
            var startX = 0; var startY = 0
            var moved = false; var longPressed = false
            val params = WindowManager.LayoutParams(side, side, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply {
                gravity = Gravity.TOP or Gravity.LEFT
                x = ballX.coerceIn(0, maxOf(0, service.resources.displayMetrics.widthPixels - side))
                y = ballY.coerceIn(0, maxOf(0, service.resources.displayMetrics.heightPixels - dp(112)))
            }
            val positionKey = if (learningMode) "snapshot" else "marking"
            com.sheepskip.app.OverlayPosition.restore(service, positionKey, params)
            val hold = Runnable { longPressed = true; stop() }
            ball.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX; downY = event.rawY; startX = params.x; startY = params.y
                        moved = false; longPressed = false
                        handler.postDelayed(hold, android.view.ViewConfiguration.getLongPressTimeout().toLong())
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (kotlin.math.abs(event.rawX - downX) + kotlin.math.abs(event.rawY - downY) > dp(8)) {
                            moved = true; handler.removeCallbacks(hold)
                        }
                        if (moved && bar === layout) {
                            params.x = (startX + event.rawX - downX).toInt().coerceIn(0, maxOf(0, service.resources.displayMetrics.widthPixels - side))
                            params.y = (startY + event.rawY - downY).toInt().coerceIn(0, maxOf(0, service.resources.displayMetrics.heightPixels - dp(112)))
                            ballX = params.x; ballY = params.y
                            runCatching { managers[layout]?.updateViewLayout(layout, params) }.onFailure { stop("悬浮窗已不可用") }
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        handler.removeCallbacks(hold)
                        if (moved) com.sheepskip.app.OverlayPosition.save(service, positionKey, params)
                        else if (!longPressed) ball.performClick()
                    }
                    MotionEvent.ACTION_CANCEL -> handler.removeCallbacks(hold)
                }
                true
            }
            bar = layout; attach(layout, params)
        } else {
            if (learningMode) {
                if (frozen?.bitmap != null) button(if (pointOnly) "控件" else "指点") { pointOnly = !pointOnly; reselect() }
                if (draft != null) button("重选", ::reselect) else button("重拍", ::capture)
                if (draft?.region != null) button(if (anchorMode) "取消" else "标识") {
                    anchorMode = !anchorMode
                    if (anchorMode) hint("请点弹窗或页面独有的标题或标识，不要选首页常驻文字")
                    showBar()
                }
                if (draft != null && !anchorMode) button(if (recordingBatch > 0L) "加入本步" else "确认", ::finishLearning)
            } else {
                button("重新选择", ::reselect)
                if (selected != null) button("确认", ::finish)
            }
            button("移位") { barAtTop = !barAtTop; showBar() }
            button(if (recordingBatch > 0L) "返回录制" else if (learningMode) "退出" else "停止") { stop() }
            val params = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT).apply { gravity = (if (barAtTop) Gravity.TOP else Gravity.BOTTOM) or Gravity.CENTER_HORIZONTAL; y = dp(56) }
            bar = layout; attach(layout, params)
        }
    }

    private fun showMarker(tree: AiSnapshot) {
        val palette = checkNotNull(colors)
        val frame = checkNotNull(frozen)
        val bitmap = frame.bitmap
        val view = object : View(service) {
            private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
            private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textAlign = Paint.Align.CENTER
                color = palette.textPrimary.toArgb()
            }
            private val tilePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.card.toArgb() }
            private val visible = tree.nodes.filter {
                it.attr[if (learningMode) "visibleToUser" else "clickable"]?.toString() == "true"
            }
            private fun drawControl(canvas: Canvas, node: AiSnapshotNode, box: android.graphics.RectF) {
                val a = node.attr
                if (box.width() < dp(6) || box.height() < dp(6) || a["editable"]?.toString() == "true") return
                if (a.int("childCount") != 0 && a["clickable"]?.toString() != "true") return
                if (box.width() <= frame.width * .42 && box.height() <= frame.height * .18) {
                    canvas.drawRoundRect(box, dp(6).toFloat(), dp(6).toFloat(), tilePaint)
                }
                val label = listOf("text", "desc", "vid").firstNotNullOfOrNull {
                    a[it]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
                }?.take(32)?.replace('\n', ' ') ?: return
                labelPaint.textSize = minOf(dp(13).toFloat(), box.height() * .68f)
                val count = labelPaint.breakText(label, true, box.width() - dp(4), null)
                if (count > 0) canvas.drawText(label, 0, count, box.centerX(),
                    box.centerY() - (labelPaint.ascent() + labelPaint.descent()) / 2, labelPaint)
            }
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.accent.toArgb(); style = Paint.Style.STROKE; strokeWidth = dp(2).toFloat() }
            override fun onDraw(canvas: Canvas) {
                val origin = IntArray(2).also(::getLocationOnScreen)
                canvas.drawColor(palette.background.toArgb())
                if (bitmap != null && !bitmap.isRecycled) canvas.drawBitmap(bitmap, -origin[0].toFloat(), -origin[1].toFloat(), bitmapPaint)
                val box = android.graphics.RectF()
                visible.forEach { node ->
                    val a = node.attr
                    box.set((a.int("left") - origin[0]).toFloat(), (a.int("top") - origin[1]).toFloat(),
                        (a.int("right") - origin[0]).toFloat(), (a.int("bottom") - origin[1]).toFloat())
                    if (bitmap == null) drawControl(canvas, node, box)
                    paint.alpha = when {
                        !learningMode || selected?.id == node.id -> 255
                        bitmap == null && a.int("childCount") == 0 -> 155
                        else -> 65
                    }
                    paint.strokeWidth = dp(if (selected?.id == node.id) 4 else 1).toFloat()
                    canvas.drawRect(box, paint)
                }
                draft?.let { chosen ->
                    val b = chosen.bounds
                    val cx = (if (chosen.region?.x != null) pointX else (b[0]+b[2])/2) - origin[0]
                    val cy = (if (chosen.region?.y != null) pointY else (b[1]+b[3])/2) - origin[1]
                    paint.alpha = 255; paint.strokeWidth = dp(3).toFloat()
                    canvas.drawCircle(cx.toFloat(), cy.toFloat(), dp(8).toFloat(), paint)
                }
            }
            override fun onTouchEvent(event: MotionEvent): Boolean {
                if (event.action == MotionEvent.ACTION_UP) {
                    if (learningMode) selectLearning(tree, event.rawX.toInt(), event.rawY.toInt())
                    else markedTargetAt(tree, event.rawX.toInt(), event.rawY.toInt())?.let(::choose)
                }
                return true // Never pass selection touches into the target app.
            }
        }
        view.contentDescription = "轻点要自动关闭的按钮，画面已冻结，标记不会点击目标"
        marker = view
        attach(view, WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT).apply {
                if (android.os.Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            })
    }

    private fun frameSizeUnchanged(): Boolean {
        val frame = frozen ?: return false
        val metrics = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        if (frame.width == metrics.widthPixels && frame.height == metrics.heightPixels) return true
        stop("屏幕方向或尺寸已变化，请重新录制")
        android.widget.Toast.makeText(service, "屏幕方向或尺寸已变化，请重新录制", android.widget.Toast.LENGTH_LONG).show()
        return false
    }

    private fun dp(value: Int) = (value * service.resources.displayMetrics.density).toInt()
    private fun remove(view: View?) { if (view != null) runCatching { managers.remove(view)?.removeViewImmediate(view) } }
}
