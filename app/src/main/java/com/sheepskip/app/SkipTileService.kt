package com.sheepskip.app

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.sheepskip.app.priv.AutomationRuntime

internal enum class TileAction { OPEN_APP, ENABLE, DISABLE, OPEN_SETTINGS }

internal fun tileAction(automation: Boolean, authorized: Boolean, writable: Boolean) = when {
    automation -> TileAction.OPEN_APP
    authorized -> TileAction.DISABLE
    writable -> TileAction.ENABLE
    else -> TileAction.OPEN_SETTINGS
}

class SkipTileService : TileService() {
    private var busy = false

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun { toggle() } else toggle()
    }

    private fun toggle() {
        if (busy || isLocked) return
        val action = tileAction(AutomationRuntime.isSelected(this), A11yRestore.isMainAuthorized(this),
            SkipService.canWriteSecure(this))
        when (action) {
            TileAction.OPEN_APP -> open(Intent(this, MainActivity::class.java))
            TileAction.OPEN_SETTINGS -> openSettings()
            TileAction.DISABLE, TileAction.ENABLE -> {
                busy = true
                val done: (Boolean) -> Unit = { ok ->
                    busy = false
                    refreshTile()
                    if (!ok && !isLocked && !AutomationRuntime.isSelected(this)) openSettings()
                }
                if (action == TileAction.DISABLE) A11yRestore.disableByUserAsync(this, done)
                else A11yRestore.enableFromHome(this, done)
            }
        }
    }

    private fun openSettings() = open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))

    @Suppress("DEPRECATION")
    private fun open(intent: Intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                val pending = PendingIntent.getActivity(this, 1, intent, PendingIntent.FLAG_IMMUTABLE)
                startActivityAndCollapse(pending)
            } else startActivityAndCollapse(intent)
        } catch (error: RuntimeException) {
            android.widget.Toast.makeText(this, "请在系统设置中打开无障碍", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun refreshTile() {
        try {
            val t = qsTile ?: return
            if (Build.VERSION.SDK_INT >= 34) t.setActivityLaunchForClick(null)
            t.label = "羊跳跳"
            t.contentDescription = t.label
            val on = if (AutomationRuntime.isSelected(this)) AutomationRuntime.active else A11yRestore.isMainAuthorized(this)
            t.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            if (Build.VERSION.SDK_INT >= 29) t.subtitle = null
            t.icon = Icon.createWithResource(this, R.drawable.ic_sheep_tile)
            t.updateTile()
        } catch (error: Exception) {
            android.util.Log.w("SheepSkip", "Tile refresh failed: ${error.javaClass.simpleName}")
        }
    }
}
