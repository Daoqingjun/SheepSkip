package com.sheepskip.app

import com.sheepskip.app.priv.AutomationScreenPolicy
import org.junit.Assert.*
import org.junit.Test

class AutomationScreenPolicyTest {
    @Test fun screenOnWhileKeyguardStillLockedMustNotEnableMatching() {
        assertFalse(AutomationScreenPolicy.usable(true, true))
        assertTrue(AutomationScreenPolicy.needsSettledCheck("screen_on", false))
        assertTrue(AutomationScreenPolicy.usable(true, false))
    }
    @Test fun resumeCanRecoverAMissedUnlockWithoutInventingScreenOn() {
        assertTrue(AutomationScreenPolicy.reconciles("activity_resume"))
        assertTrue(AutomationScreenPolicy.reconciles("user_unlocked"))
        assertTrue(AutomationScreenPolicy.reconciles("foreground_service"))
        assertFalse(AutomationScreenPolicy.reconciles("settings_changed"))
    }
    @Test fun onlyWindowTransitionsCanWakeSleepingAutomation() {
        for (type in listOf(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            android.view.accessibility.AccessibilityEvent.TYPE_WINDOWS_CHANGED)) {
            assertTrue(AutomationScreenPolicy.shouldCheckWindow(false, type))
            assertFalse(AutomationScreenPolicy.shouldCheckWindow(true, type))
        }
        assertFalse(AutomationScreenPolicy.shouldCheckWindow(false, android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED))
    }
    @Test fun delayedOffCannotPutAnUnlockedDeviceBackToSleep() {
        assertTrue(AutomationScreenPolicy.reconciles("screen_off"))
        assertTrue(AutomationScreenPolicy.usable(true, false))
        assertFalse(AutomationScreenPolicy.usable(true, true))
        assertFalse(AutomationScreenPolicy.usable(false, false))
        assertFalse(AutomationScreenPolicy.usable(false, true))
        assertFalse(AutomationScreenPolicy.needsSettledCheck("screen_off", false))
    }
    @Test fun settledCheckNeverReschedulesItselfOrPollsWhileAwake() {
        assertFalse(AutomationScreenPolicy.needsSettledCheck("unlock_settled", false))
        assertFalse(AutomationScreenPolicy.needsSettledCheck("unlock_settled", true))
        for (reason in listOf("screen_on", "user_present", "user_unlocked", "activity_resume")) {
            assertFalse(AutomationScreenPolicy.needsSettledCheck(reason, true))
        }
    }
}
