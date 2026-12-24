package com.sheepskip.app.data

import android.app.PendingIntent
import android.graphics.drawable.Icon
import android.os.Bundle

/** vivo 原子岛本地协议。scene 必须来自本包名获批的工具提示场景，不借用出行/挂号。 */
internal object VivoAtomicNotification {
    const val CANCEL_TAG = "VIVO_SUPERX_TAG"

    fun isVivoSystem(originVersion: String?, displayVersion: String?): Boolean =
        !originVersion.isNullOrBlank() || displayVersion?.contains("OriginOS", ignoreCase = true) == true

    fun hint(scene: String): String? = if (scene.isBlank())
        "尚未配置 vivo 原子通知获批场景，改用普通通知；原子岛需平台准入并在支持的机型上验证" else null

    // https://dev.vivo.com.cn/documentCenter/doc/896 §2.1–2.5、§2.8、§3.3
    fun extras(appName: String, text: String, scene: String, icon: Icon,
        click: PendingIntent, durationSeconds: Int, updating: Boolean): Bundle {
        require(scene.isNotBlank()) { "缺少 vivo 获批场景" }
        val content = text.ifBlank { appName }.take(32)
        return Bundle().apply {
            putInt("notification.superx.operation", if (updating) 1 else 0)
            putBoolean("notification.superx.showNotify", false)
            putBoolean("notification.superx.sound", false)
            putBoolean("notification.superx.dismissWhenKill", true)
            putInt("notification.superx.keepDuration", 0)
            putInt("notification.superx.template", 1)
            putString("notification.superx.scene", scene)
            putParcelable("notification.superx.clickResp", click)
            // 仅状态栏/岛触点，不主动请求大卡、锁屏或桌面卡片。
            putInt("notification.superx.displays", 0x100)
            putBundle("notification.superx.baseInfos", Bundle().apply {
                putParcelable("notification.superx.baseInfos.icon", icon)
                putCharSequence("notification.superx.baseInfos.title", appName)
                putCharSequence("notification.superx.baseInfos.content", content)
            })
            putBundle("notification.superx.infos", Bundle().apply {
                putString("notification.superx.infos.describe", appName)
                putString("notification.superx.infos.coreInfo", content)
                putParcelable("notification.superx.infos.image", icon)
            })
            putBundle("notification.superx.shortInfos", Bundle().apply {
                putParcelable("notification.superx.shortInfos.image", icon)
                putParcelable("notification.superx.shortInfos.imageClickResp", click)
                putString("notification.superx.shortInfos.describeShort", appName)
                putString("notification.superx.shortInfos.coreInfoShort", content)
            })
            putBundle("notification.superx.capsule", Bundle().apply {
                putInt("notification.superx.capsule.state", 1)
                putParcelable("notification.superx.capsule.icon", icon)
                putString("notification.superx.capsule.content", content.take(8))
                putInt("notification.superx.capsule.showTime", durationSeconds)
            })
            putBundle("notification.superx.island", Bundle().apply {
                putInt("island.superx.leftTemplate", 1)
                putBundle("island.superx.leftInfo", Bundle().apply {
                    putParcelable("island.superx.leftInfo.icon", icon)
                })
                putInt("island.superx.rightTemplate", 4)
                putBundle("island.superx.rightInfo", Bundle().apply {
                    putCharSequence("island.superx.rightInfo.content", content.take(8))
                })
                putInt("island.superx.islandClick", 1)
                putParcelable("island.superx.clickResp", click)
                putInt("island.superx.showTime", durationSeconds)
                // 不设置 island.superx.template：不请求岛展开大卡。
            })
        }
    }
}
