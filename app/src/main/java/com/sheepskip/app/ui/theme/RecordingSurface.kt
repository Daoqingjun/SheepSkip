package com.sheepskip.app.ui.theme

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import android.widget.TextView
import androidx.compose.ui.graphics.toArgb

internal const val recordingGutterDp = 10

/** The window clips elevation outside its bounds, so reserve the shadow inside it. */
internal fun View.recordingSurface(colors: LsColors) {
    val density = resources.displayMetrics.density
    val gutter = (recordingGutterDp * density).toInt()
    val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colors.recordingFill.toArgb()
        setShadowLayer(6f * density, 0f, 2f * density, 0x4820324A)
    }
    val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66FFFFFF
        style = Paint.Style.STROKE
        strokeWidth = density
    }
    // Only the small control needs software shadows on pre-28 displays.
    if (android.os.Build.VERSION.SDK_INT < 28) setLayerType(View.LAYER_TYPE_SOFTWARE, null)
    background = object : Drawable() {
        private val rect = RectF()
        override fun draw(canvas: Canvas) {
            rect.set(bounds)
            rect.inset(gutter.toFloat(), gutter.toFloat())
            val r = rect.height() / 2f
            canvas.drawRoundRect(rect, r, r, fill)
            canvas.drawRoundRect(rect, r, r, rim)
        }
        override fun setAlpha(alpha: Int) {
            fill.alpha = (colors.recordingFill.toArgb() ushr 24) * alpha / 255
            rim.alpha = 102 * alpha / 255
            invalidateSelf()
        }
        override fun setColorFilter(filter: ColorFilter?) { fill.colorFilter = filter; invalidateSelf() }
        @Deprecated("Deprecated in Android") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
    if (this is TextView) {
        textSize = 14f
        setTextColor(colors.textPrimary.toArgb())
        minHeight = (48 * density).toInt() + 2 * gutter
        minWidth = (80 * density).toInt() + 2 * gutter
        setPadding((16 * density).toInt(), (6 * density).toInt(), (16 * density).toInt(), (6 * density).toInt())
    }
    setPadding(paddingLeft + gutter, paddingTop + gutter, paddingRight + gutter, paddingBottom + gutter)
}
