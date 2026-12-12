package com.sheepskip.app.priv

/** Screen lifecycle triggers only; an ordinary resume must not reset screen-on rule quotas. */
internal object AutomationScreenPolicy {
    fun reconciles(reason: String): Boolean = reason in setOf(
        "screen_on", "screen_off", "user_present", "user_unlocked", "activity_resume", "foreground_service"
    )
    fun usable(reason: String, powerInteractive: Boolean, keyguardLocked: Boolean): Boolean =
        reason != "screen_off" && powerInteractive && !keyguardLocked
    fun needsSettledCheck(reason: String, usable: Boolean): Boolean = !usable && reason in setOf(
        "screen_on", "user_present", "user_unlocked", "activity_resume"
    )
}
