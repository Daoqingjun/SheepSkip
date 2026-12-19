package com.sheepskip.app.data

import android.accessibilityservice.AccessibilityService
import android.content.*
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.*
import android.widget.TextView
import com.sheepskip.app.ui.theme.recordingSurface
import com.sheepskip.app.PureCompanionController
import com.sheepskip.app.SkipService
import com.sheepskip.app.ui.theme.LsColors
import kotlinx.coroutines.*

/** Created with an explicit diagnostic session; tap stops/saves, drag only repositions. */
internal object LogControlOverlay {
    private var service: AccessibilityService? = null
    private var view: View? = null
    private var scope: CoroutineScope? = null
    private var receiver: BroadcastReceiver? = null
    val visible: Boolean get() = view != null

    /** 取消尚未开始的诊断控制，不启动会话，也不删除已有日志。 */
    fun dismissStandby() {
        hide()
        SkipService.instance?.refreshLearningDelivery()
        com.sheepskip.app.priv.AutomationRuntime.refreshManualDelivery()
    }

    fun show(colors: LsColors, standby: Boolean = false): String? {
        check(Looper.myLooper() == Looper.getMainLooper())
        hide()
        if (!standby && !LogArchives.status.value.active) return "诊断会话已结束"
        val owner = SkipService.instance ?: PureCompanionController.overlayService
            ?: return "需要已绑定的主无障碍或伴生服务；不会为悬浮控制自动开启服务"
        if (owner.getSystemService(android.os.PowerManager::class.java)?.isInteractive != true)
            return "屏幕已关闭，诊断已停止"
        val wm = owner.getSystemService(WindowManager::class.java)
        fun dp(value: Int) = (value * owner.resources.displayMetrics.density).toInt()
        val control = TextView(owner).apply {
            text = if (standby) "▶ 诊断" else "■"
            contentDescription = if (standby) "开始诊断日志" else "停止诊断并保存"
            textSize = 20f
            gravity = Gravity.CENTER
            minWidth = dp(48); minHeight = dp(48)
            recordingSurface(colors)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            setOnClickListener {
                if (standby) { hide(); LogArchives.start(colors) } else LogArchives.stop()
            }
        }
        val params = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START; x = dp(12); y = dp(140) }
        com.sheepskip.app.OverlayPosition.restore(owner, "diagnostics", params)
        var x = 0; var y = 0; var rawX = 0f; var rawY = 0f; var moved = false
        val slop = ViewConfiguration.get(owner).scaledTouchSlop
        control.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    x = params.x; y = params.y; rawX = event.rawX; rawY = event.rawY; moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - rawX; val dy = event.rawY - rawY
                    if (kotlin.math.abs(dx) > slop || kotlin.math.abs(dy) > slop) moved = true
                    if (moved) {
                        val screen = owner.resources.displayMetrics
                        params.x = (x + dx).toInt().coerceIn(0, (screen.widthPixels - control.width).coerceAtLeast(0))
                        params.y = (y + dy).toInt().coerceIn(0, (screen.heightPixels - control.height).coerceAtLeast(0))
                        runCatching { wm.updateViewLayout(control, params) }
                    }
                }
                MotionEvent.ACTION_UP -> if (moved) com.sheepskip.app.OverlayPosition.save(owner, "diagnostics", params)
                    else if (control.isEnabled) control.performClick()
                MotionEvent.ACTION_CANCEL -> moved = true
            }
            true
        }
        service = owner; view = control
        SkipService.instance?.refreshLearningDelivery()
        com.sheepskip.app.priv.AutomationRuntime.refreshManualDelivery()
        try {
            wm.addView(control, params)
            val off = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action == Intent.ACTION_SCREEN_OFF) { LogArchives.stop(); hide() }
                }
            }
            if (Build.VERSION.SDK_INT >= 33) owner.registerReceiver(off, IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_EXPORTED)
            else owner.registerReceiver(off, IntentFilter(Intent.ACTION_SCREEN_OFF))
            receiver = off
            if (!standby) scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { live ->
                live.launch { LogArchives.status.collect { status ->
                    if (!status.active && !status.busy) { hide(); return@collect }
                    control.contentDescription = if (status.busy) "正在保存诊断日志" else "停止诊断并保存"
                    control.isEnabled = status.active && !status.busy
                } }
            }
        } catch (error: Exception) { hide(); return "无法显示悬浮控制：${error.javaClass.simpleName}" }
        return null
    }

    fun disconnected(owner: AccessibilityService) {
        if (Looper.myLooper() != Looper.getMainLooper()) { Handler(Looper.getMainLooper()).post { disconnected(owner) }; return }
        if (service === owner) { LogArchives.stop(); hide() }
    }

    fun hide() {
        scope?.cancel(); scope = null
        val owner = service
        if (owner != null) {
            receiver?.let { runCatching { owner.unregisterReceiver(it) } }
            view?.let { runCatching { owner.getSystemService(WindowManager::class.java).removeViewImmediate(it) } }
        }
        receiver = null; view = null; service = null
    }
}
