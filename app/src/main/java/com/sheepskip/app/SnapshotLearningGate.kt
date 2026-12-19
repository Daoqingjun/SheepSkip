package com.sheepskip.app

/** 快照采集只走无障碍模式；纯规则判断，界面与入口共用同一份文案。 */
object SnapshotLearningGate {
    const val AUTOMATION_MESSAGE = "本功能需要无障碍服务，请先切换至无障碍模式，再开启。"
    const val ACCESSIBILITY_OFF_MESSAGE = "检测到无障碍已关闭，请先开启羊跳跳的无障碍服务。"

    fun message(automationMode: Boolean, accessibilityAuthorized: Boolean): String? = when {
        automationMode -> AUTOMATION_MESSAGE
        !accessibilityAuthorized -> ACCESSIBILITY_OFF_MESSAGE
        else -> null
    }
}
