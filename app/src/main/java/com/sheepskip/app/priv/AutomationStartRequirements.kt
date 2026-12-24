package com.sheepskip.app.priv

/** A permission check can reject early; only a real foreground launch proves readiness. */
internal object AutomationStartRequirements {
    fun permissionError(sdk: Int, wss: Boolean, foreground: Boolean = true,
        specialUse: Boolean = true, appOpDenied: Boolean = false): String? = when {
        sdk < 26 -> "自动化需要 Android 8 或更高版本"
        !wss -> "缺少 WSS（写入安全设置）权限，请先在特权服务中授权"
        sdk >= 28 && !foreground -> "缺少前台服务权限，无法启用自动化"
        sdk >= 34 && !specialUse -> "缺少特殊用途前台服务权限，无法启用自动化"
        sdk >= 34 && appOpDenied -> "系统限制了特殊用途前台服务，无法启用自动化"
        else -> null
    }
}
