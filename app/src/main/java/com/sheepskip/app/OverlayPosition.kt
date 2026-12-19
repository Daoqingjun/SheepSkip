package com.sheepskip.app

import android.content.Context
import android.view.WindowManager

/** Persist only at drag end; ratios keep controls on screen after rotation or density changes. */
internal object OverlayPosition {
    fun restore(context: Context, key: String, params: WindowManager.LayoutParams) {
        val prefs = context.getSharedPreferences("overlay_positions", Context.MODE_PRIVATE)
        val screen = context.resources.displayMetrics
        if (prefs.contains("${key}_x")) {
            val inset = (96 * screen.density).toInt()
            params.x = (prefs.getFloat("${key}_x", 0f) * screen.widthPixels).toInt()
                .coerceIn(0, (screen.widthPixels - inset).coerceAtLeast(0))
            params.y = (prefs.getFloat("${key}_y", 0f) * screen.heightPixels).toInt()
                .coerceIn(0, (screen.heightPixels - inset).coerceAtLeast(0))
        }
    }

    fun save(context: Context, key: String, params: WindowManager.LayoutParams) {
        val screen = context.resources.displayMetrics
        context.getSharedPreferences("overlay_positions", Context.MODE_PRIVATE).edit()
            .putFloat("${key}_x", params.x.toFloat() / screen.widthPixels)
            .putFloat("${key}_y", params.y.toFloat() / screen.heightPixels).apply()
    }
}
