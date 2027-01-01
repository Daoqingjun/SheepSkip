package com.sheepskip.app

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.sheepskip.app.data.LogArchives
import com.sheepskip.app.data.LogControlOverlay
import com.sheepskip.app.ui.theme.overlayColors

/** Only for controls explicitly opened by the user. Never used for background feedback. */
internal object ManualOverlay {
    enum class Action { SNAPSHOT, MARK, DIAGNOSTICS, STANDBY }
    const val REQUIRED = "请允许羊跳跳显示在其他应用上层，以显示悬浮按钮"
    class PermissionNeeded : IllegalStateException(REQUIRED)

    fun allowed(context: Context) = Build.VERSION.SDK_INT >= 26 && Settings.canDrawOverlays(context)

    fun attach(owner: Context, view: View, params: WindowManager.LayoutParams): WindowManager {
        if (owner is AccessibilityService) {
            val wm = owner.getSystemService(WindowManager::class.java)
            try {
                wm.addView(view, params)
                return wm
            } catch (error: RuntimeException) {
                if (error !is WindowManager.BadTokenException && error !is SecurityException &&
                    error !is WindowManager.InvalidDisplayException) throw error
                if (view.parent != null) throw error
            }
        }
        if (Build.VERSION.SDK_INT < 26) error("当前系统无法使用备用悬浮窗")
        if (!allowed(owner)) throw PermissionNeeded()
        params.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        params.token = null
        return owner.applicationContext.getSystemService(WindowManager::class.java).also { it.addView(view, params) }
    }

    fun request(context: Context, action: Action, configure: Intent.() -> Unit = {}) {
        val app = context.applicationContext
        Toast.makeText(app, REQUIRED, Toast.LENGTH_LONG).show()
        runCatching {
            app.startActivity(Intent(app, OverlayPermissionActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("action", action.name).apply(configure))
        }.onFailure { Toast.makeText(app, "请在系统设置中允许悬浮窗权限", Toast.LENGTH_LONG).show() }
    }
}

class OverlayPermissionActivity : ComponentActivity() {
    private val openSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        resumeControl()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        if (ManualOverlay.allowed(this)) return resumeControl()
        val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
        runCatching { openSettings.launch(intent) }.onFailure {
            runCatching { openSettings.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)) }
                .onFailure { finishWith("无法打开悬浮窗设置，请在系统设置中手动允许") }
        }
    }

    private fun finishWith(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    private fun resumeControl() {
        if (!ManualOverlay.allowed(this)) return finishWith("未授予悬浮窗权限，已取消本次操作")
        runCatching {
            val colors = overlayColors(this)
            when (intent.getStringExtra("action")) {
                ManualOverlay.Action.SNAPSHOT.name -> {
                    val service = checkNotNull(SkipService.instance) { "无障碍服务尚未连接" }
                    if (!service.directMarkActive) service.startSnapshotLearning(colors, intent.getBooleanExtra("image", false))
                }
                ManualOverlay.Action.MARK.name -> {
                    val service = checkNotNull(SkipService.instance) { "无障碍服务尚未连接" }
                    if (!service.directMarkActive) service.startDirectMark(intent.getStringExtra("appId").orEmpty(),
                        intent.getStringExtra("goal").orEmpty(), com.sheepskip.app.ai.AiRecordingScene.valueOf(
                            checkNotNull(intent.getStringExtra("scene"))), colors)
                }
                ManualOverlay.Action.DIAGNOSTICS.name -> LogArchives.start(colors, applicationContext, requestPermission = false)
                ManualOverlay.Action.STANDBY.name -> {
                    val status = LogArchives.status.value
                    if (!status.active && !status.busy && !LogControlOverlay.visible) {
                        val error = LogControlOverlay.show(colors, applicationContext, standby = true)
                        check(error == null) { error.orEmpty() }
                    }
                }
            }
        }.onFailure { return finishWith(it.message ?: "无法显示悬浮按钮") }
        finish()
    }
}
