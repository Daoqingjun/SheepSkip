package com.sheepskip.app

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import com.sheepskip.app.priv.AutomationRuntime
import com.sheepskip.app.data.LogArchives
import com.sheepskip.app.data.LogControlOverlay
import com.sheepskip.app.ui.theme.overlayColors

internal enum class DiagnosticTileAction { WAIT, STOP, HIDE, SHOW }

internal fun diagnosticTileAction(busy: Boolean, active: Boolean, visible: Boolean): DiagnosticTileAction = when {
    busy -> DiagnosticTileAction.WAIT
    active -> DiagnosticTileAction.STOP
    visible -> DiagnosticTileAction.HIDE
    else -> DiagnosticTileAction.SHOW
}

/** System launches a transparent trampoline to collapse Quick Settings on Android 14+. */
abstract class LearningTileService : TileService() {
    protected abstract val control: String
    protected abstract val title: String
    private fun intent() = Intent(this, LearningTileActivity::class.java)
        .putExtra("control", control)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
    private fun action() = PendingIntent.getActivity(this, control.hashCode(), intent(),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            label = title
            contentDescription = title
            val enabled = when (control) {
                "snapshot" -> SkipService.instance?.directMarkActive == true
                "recording" -> SkipService.instance?.let { it.learning.visible || it.settings.captureEnabled } == true
                "diagnostics" -> LogControlOverlay.visible || LogArchives.status.value.let { it.active || it.busy }
                else -> false
            }
            state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            if (Build.VERSION.SDK_INT >= 34) setActivityLaunchForClick(action())
            updateTile()
        }
    }
    override fun onClick() {
        super.onClick()
        if (Build.VERSION.SDK_INT < 34) {
            @Suppress("DEPRECATION") startActivityAndCollapse(intent())
        }
    }
}
class SnapshotTileService : LearningTileService() {
    override val control = "snapshot"
    override val title = "快照"
}
class RecordingTileService : LearningTileService() {
    override val control = "recording"
    override val title = "连续录制"
}
class DiagnosticsTileService : LearningTileService() {
    override val control = "diagnostics"
    override val title = "诊断日志"
}

class LearningTileActivity : androidx.activity.ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            try {
                (application as SkipApp).settingsReady.await()
                val colors = overlayColors(this@LearningTileActivity)
                when (intent.getStringExtra("control")) {
                    "snapshot" -> {
                        // 关闭优先，不因模式已变化或权限已收回而挡住退出。
                        val running = SkipService.instance
                        if (running?.directMarkActive == true) {
                            running.stopDirectMark()
                            return@launch
                        }
                        val gate = SnapshotLearningGate.message(
                            AutomationRuntime.isSelected(this@LearningTileActivity),
                            A11yRestore.isMainAuthorized(this@LearningTileActivity))
                        if (gate != null) {
                            Toast.makeText(this@LearningTileActivity, gate, Toast.LENGTH_LONG).show()
                            return@launch
                        }
                        val owner = checkNotNull(SkipService.instance) { "请先开启普通无障碍服务" }
                        if (!owner.directMarkActive) owner.startSnapshotLearning(colors)
                    }
                    "recording" -> {
                        // 入口仍隐藏且不允许启动；旧磁贴只用于停止已有控制/录制。
                        val owner = SkipService.instance
                        if (owner != null && (owner.learning.visible || owner.settings.captureEnabled)) {
                            owner.learning.cancel("磁贴关闭")
                            // 悬浮控制已丢失时，也要停止仍在采集的旧会话。
                            if (owner.settings.captureEnabled) owner.engine?.stopCapture("磁贴关闭")
                        }
                        /* 连续录制启动入口暂停，保留实现供后续恢复。
                        owner.learning.show(colors)
                        */
                    }
                    "diagnostics" -> {
                        val status = LogArchives.status.value
                        when (diagnosticTileAction(status.busy, status.active, LogControlOverlay.visible)) {
                            DiagnosticTileAction.WAIT -> Toast.makeText(this@LearningTileActivity,
                                "诊断日志正在处理，请稍候", Toast.LENGTH_SHORT).show()
                            DiagnosticTileAction.STOP -> LogArchives.stop()
                            DiagnosticTileAction.HIDE -> LogControlOverlay.dismissStandby()
                            DiagnosticTileAction.SHOW -> {
                                val error = LogControlOverlay.show(colors, applicationContext, standby = !LogArchives.status.value.active)
                                if (error == ManualOverlay.REQUIRED) {
                                    ManualOverlay.request(this@LearningTileActivity, ManualOverlay.Action.STANDBY)
                                    return@launch
                                }
                                check(error == null) { error.orEmpty() }
                            }
                        }
                    }
                }
            } catch (error: Exception) {
                Toast.makeText(this@LearningTileActivity, error.message ?: "悬浮控制无法显示", Toast.LENGTH_LONG).show()
            } finally { finish() }
        }
    }
}
