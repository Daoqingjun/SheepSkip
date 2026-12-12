package com.sheepskip.app

import com.sheepskip.app.priv.AutomationScreenPolicy
import org.junit.Assert.*
import org.junit.Test

class AutomationScreenPolicyTest {
    @Test fun screenOnWhileKeyguardStillLockedMustNotEnableMatching() {
        assertFalse(AutomationScreenPolicy.usable("screen_on", true, true))
        assertTrue(AutomationScreenPolicy.needsSettledCheck("screen_on", false))
        assertTrue(AutomationScreenPolicy.usable("user_present", true, false))
    }
    @Test fun resumeCanRecoverAMissedUnlockWithoutInventingScreenOn() {
        assertTrue(AutomationScreenPolicy.reconciles("activity_resume"))
        assertTrue(AutomationScreenPolicy.reconciles("user_unlocked"))
        assertTrue(AutomationScreenPolicy.reconciles("foreground_service"))
        assertFalse(AutomationScreenPolicy.reconciles("settings_changed"))
        assertTrue(AutomationScreenPolicy.usable("activity_resume", true, false))
        assertFalse(AutomationScreenPolicy.usable("user_present", false, false))
    }
    @Test fun screenOffIsAuthoritativeEvenIfPowerSnapshotLags() {
        assertFalse(AutomationScreenPolicy.usable("screen_off", true, false))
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
