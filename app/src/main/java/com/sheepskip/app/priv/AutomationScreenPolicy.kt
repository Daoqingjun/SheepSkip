package com.sheepskip.app.priv

/** Screen lifecycle triggers only; an ordinary resume must not reset screen-on rule quotas. */
internal object AutomationScreenPolicy {
    fun reconciles(reason: String): Boolean = reason in setOf(
        "screen_on", "screen_off", "user_present", "user_unlocked", "activity_resume", "foreground_service"
    )
    // Broadcast delivery can lag a complete sleep/wake cycle. Only the live state opens the gate.
    fun usable(powerInteractive: Boolean, keyguardLocked: Boolean): Boolean =
        powerInteractive && !keyguardLocked

    fun shouldCheckWindow(interactive: Boolean, eventType: Int): Boolean = !interactive &&
        (eventType == android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            eventType == android.view.accessibility.AccessibilityEvent.TYPE_WINDOWS_CHANGED)
    fun needsSettledCheck(reason: String, usable: Boolean): Boolean = !usable && reason in setOf(
        "screen_on", "user_present", "user_unlocked", "activity_resume"
    )
}
