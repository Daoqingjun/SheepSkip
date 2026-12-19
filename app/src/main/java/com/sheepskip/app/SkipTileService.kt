package com.sheepskip.app

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** 快捷磁贴仅显示服务状态，点击打开应用，不切换服务。 */
class SkipTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    private fun openIntent() = Intent(this, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    private fun openAction() = PendingIntent.getActivity(this, 0, openIntent(), PendingIntent.FLAG_IMMUTABLE)

    override fun onClick() {
        super.onClick()
        // 兼容仍回调 onClick 的系统；不修改任何授权或守护状态。
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(openAction())
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(openIntent())
        }
    }

    private fun refreshTile() {
        try {
            val t = qsTile ?: return
            // Android 14+ 由系统直接启动 Activity，不依赖服务回调。与系统无障碍开关区分。
            if (Build.VERSION.SDK_INT >= 34) t.setActivityLaunchForClick(openAction())
            t.label = "打开羊跳跳"
            t.contentDescription = t.label
            val on = if (com.sheepskip.app.priv.AutomationRuntime.isSelected(this))
                com.sheepskip.app.priv.AutomationRuntime.active else A11yRestore.isMainAuthorized(this)
            t.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            if (Build.VERSION.SDK_INT >= 29) t.subtitle = null
            t.icon = Icon.createWithResource(this, R.drawable.ic_sheep_tile)
            t.updateTile()
        } catch (error: Exception) {
            android.util.Log.w("SheepSkip", "Tile refresh failed: ${error.javaClass.simpleName}")
        }
    }
}
