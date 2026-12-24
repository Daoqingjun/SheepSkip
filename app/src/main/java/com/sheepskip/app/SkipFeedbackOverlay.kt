package com.sheepskip.app

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import com.sheepskip.app.data.RunLog
import com.sheepskip.app.data.SkipRecord

/** One short-lived feedback window per actual accessibility connection, in either mode. */
internal class SkipFeedbackOverlay(private val owner: AccessibilityService, private val valid: () -> Boolean) {
    private val main = Handler(Looper.getMainLooper())
    private val density get() = owner.resources.displayMetrics.density
    private var view: android.widget.TextView? = null
    private var retry: Runnable? = null
    private var dismiss: Runnable? = null
    private var revision = 0L

    fun show(text: String, record: SkipRecord? = null) {
        val queuedAt = android.os.SystemClock.elapsedRealtime()
        val ticket = revision
        RunLog.event("feedback.queued", "pkg" to record?.pkg, "ruleId" to record?.ruleId)
        main.post {
            if (ticket != revision || !valid()) return@post
            retry?.let(main::removeCallbacks)
            retry = null
            if (tryShow(text)) {
                RunLog.event("feedback.shown", "pkg" to record?.pkg, "ruleId" to record?.ruleId,
                    "route" to "accessibility_overlay", "retry" to 0,
                    "durationMs" to (android.os.SystemClock.elapsedRealtime() - queuedAt))
                return@post
            }
            retry = Runnable {
                retry = null
                if (ticket != revision || !valid()) return@Runnable
                val shown = tryShow(text)
                RunLog.event("feedback.retry", "pkg" to record?.pkg, "ruleId" to record?.ruleId,
                    "success" to shown, "retry" to 1,
                    "route" to if (shown) "accessibility_overlay" else "system_toast_request",
                    "durationMs" to (android.os.SystemClock.elapsedRealtime() - queuedAt))
                if (!shown) runCatching {
                    android.widget.Toast.makeText(owner.applicationContext, text, android.widget.Toast.LENGTH_SHORT).show()
                }
            }.also { main.postDelayed(it, 150L) }
        }
    }

    fun close() {
        check(Looper.myLooper() == Looper.getMainLooper())
        revision++
        retry?.let(main::removeCallbacks)
        dismiss?.let(main::removeCallbacks)
        retry = null
        dismiss = null
        val old = view ?: return
        view = null
        runCatching { owner.getSystemService(WindowManager::class.java).removeViewImmediate(old) }
    }

    private fun scheduleDismiss() {
        dismiss?.let(main::removeCallbacks)
        dismiss = Runnable { close() }.also { main.postDelayed(it, 2_500L) }
    }

    private fun tryShow(text: String): Boolean = try {
        view?.takeIf { it.isAttachedToWindow }?.let {
            it.text = text
            scheduleDismiss()
            return true
        }
        view = null
        val shadowInset = dp(14)
        val tv = object : android.widget.TextView(owner) {
            private val bubbleBounds = android.graphics.RectF()
            private val bubblePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xD9FFFFFF.toInt()
                setShadowLayer(6 * density, 0f, 0f, 0x80303834.toInt())
            }
            private val borderPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFFFFFFF.toInt()
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = density
            }
            override fun onDraw(canvas: android.graphics.Canvas) {
                val inset = shadowInset.toFloat()
                bubbleBounds.set(inset, inset, width - inset, height - inset)
                val radius = minOf(24 * density, bubbleBounds.height() / 2)
                canvas.drawRoundRect(bubbleBounds, radius, radius, bubblePaint)
                canvas.drawRoundRect(bubbleBounds, radius, radius, borderPaint)
                super.onDraw(canvas)
            }
        }.apply {
            this.text = text
            setTextColor(0xFF174D36.toInt())
            textSize = 14f
            gravity = android.view.Gravity.CENTER
            setLayerType(android.view.View.LAYER_TYPE_SOFTWARE, null)
            setPadding(shadowInset + dp(12), shadowInset + dp(9), shadowInset + dp(12), shadowInset + dp(9))
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL
            y = dp(120) - shadowInset
        }
        owner.getSystemService(WindowManager::class.java).addView(tv, params)
        view = tv
        scheduleDismiss()
        true
    } catch (error: Exception) {
        RunLog.w("TOAST overlay failed: ${error.javaClass.simpleName}")
        false
    }

    private fun dp(value: Int) = (value * density).toInt()
}
