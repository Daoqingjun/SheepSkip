package com.sheepskip.app

import com.sheepskip.app.priv.AutomationRecoveryPolicy
import java.util.concurrent.TimeoutException
import org.junit.Assert.*
import org.junit.Test

class AutomationRecoveryPolicyTest {
    private fun timeout() = RuntimeException(TimeoutException("Timeout while connecting UiAutomation@sample"))

    @Test fun exactlyTwoFiniteRetriesThenStops() {
        val policy = AutomationRecoveryPolicy()
        assertEquals(2_000L, policy.nextDelay(timeout(), true))
        assertEquals(6_000L, policy.nextDelay(timeout(), true))
        repeat(10) { assertNull(policy.nextDelay(timeout(), true)) }
    }
    @Test fun permissionOccupancyAndUnrelatedTimeoutNeverRetry() {
        val policy = AutomationRecoveryPolicy()
        for (error in listOf(SecurityException("denied"), IllegalStateException("occupied"),
            TimeoutException("privileged server unavailable"), RuntimeException("UiAutomation disconnected"))) {
            assertFalse(AutomationRecoveryPolicy.isConnectionTimeout(error))
            assertNull(policy.nextDelay(error, true))
        }
        assertEquals(2_000L, policy.nextDelay(timeout(), true))
    }
    @Test fun userStopOrScopedPauseCancelsWithoutConsumingAttempts() {
        val policy = AutomationRecoveryPolicy()
        assertNull(policy.nextDelay(timeout(), false))
        assertEquals(2_000L, policy.nextDelay(timeout(), true))
        assertNull(policy.nextDelay(timeout(), false))
        policy.reset()
        assertEquals(2_000L, policy.nextDelay(timeout(), true))
    }
    @Test fun failedConnectCanRecoverWithoutChangingUserIntent() {
        val policy = AutomationRecoveryPolicy()
        var attempts = 0
        var enabled = true
        fun connect(): Boolean = ++attempts > 1
        if (!connect()) {
            assertNotNull(policy.nextDelay(timeout(), enabled))
            assertTrue(connect())
            policy.reset()
        }
        assertTrue(enabled)
        assertEquals(2, attempts)
        enabled = false
        assertNull(policy.nextDelay(timeout(), enabled))
    }
}
