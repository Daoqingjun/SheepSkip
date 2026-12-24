package com.sheepskip.app

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class TaskCleanupRecoveryTest {
    private val exit = ProcessExitEvidence(42, 10_000L, 10, 0, "[REMOVE TASK] remove task")
    private fun token(e: ProcessExitEvidence? = exit, now: Long = 20_000L) =
        A11yRestorePolicy.processLossToken(42, 1_000L, 2_000L, e, now)

    @Test fun wholePackageLossUsesPersistedMainOwnerWithoutALiveGuard() {
        assertEquals("process:42:10000", token())
        assertEquals("process:42:10000", token(exit.copy(description = null)))
        assertEquals("process:42:10000", token(exit.copy(description = "OEM unspecified user request")))
        // Low-memory/SIGKILL can also leave the old authorization absent on vendor systems.
        assertNotNull(token(exit.copy(reason = 3)))
        assertNotNull(token(exit.copy(reason = 2, status = 9)))
    }

    @Test fun knownForceStopAndSystemTaskManagerStopAreNotCleanup() {
        for (d in listOf("[FORCE STOP]", "force-stop", "force_stop", "[STOP APP]", "stop-app", "stop_app")) {
            assertTrue(d, A11yRestorePolicy.explicitProcessStop(exit.copy(description = d)))
            assertNull(d, token(exit.copy(description = d)))
        }
        assertFalse(A11yRestorePolicy.explicitProcessStop(null))
        assertFalse(A11yRestorePolicy.explicitProcessStop(exit))
    }

    @Test fun guardPidOldOwnerMissingHistoryAndInvalidTimesCannotInventCleanup() {
        assertNull(token(null))
        assertNull(token(exit.copy(pid = 43)))
        assertNull(token(exit.copy(timeMs = 1_999L)))
        assertNull(token(exit.copy(timeMs = 20_001L)))
        assertNull(token(now = 10_000L + 86_400_001L))
        assertNotNull(token(now = 10_000L + 86_400_000L))
        assertNull(A11yRestorePolicy.processLossToken(-1, 1_000L, 2_000L, exit, 20_000L))
        assertNull(A11yRestorePolicy.processLossToken(42, -1L, 2_000L, exit, 20_000L))
        assertNull(A11yRestorePolicy.processLossToken(42, 3_000L, 2_000L, exit, 20_000L))
    }

    @Test fun crashesAnrsUpdatesAndUnknownExitReasonsNeverOpenCleanupWindow() {
        for (reason in listOf(0, 1, 4, 5, 6, 7, 8, 9, 11, 12, 13, 14, 15, 16))
            assertNull("reason=$reason", token(exit.copy(reason = reason)))
        assertNull(token(exit.copy(reason = 2, status = 6)))
    }

    @Test fun cleanupRequiresActualPriorBindingAndEveryIntentPermissionAndModeGate() {
        for (mask in 0 until 256) {
            fun bit(n: Int) = mask and (1 shl n) != 0
            assertEquals("mask=$mask", mask == 193, A11yRestorePolicy.allowProcessRecovery(
                bit(0), bit(1), bit(2), bit(3), bit(4), bit(5), bit(6), bit(7)))
        }
    }

    @Test fun cleanupHasItsOwnBoundedWindowNotAFakeBoot() {
        val event = token()!!
        assertFalse(A11yRestorePolicy.restartWindow(event, 5_000L, 5_000L))
        assertTrue(A11yRestorePolicy.processWindow(event, 5_000L, 5_000L))
        assertTrue(A11yRestorePolicy.recoveryWindow(event, 5_000L, 124_999L))
        assertFalse(A11yRestorePolicy.recoveryWindow(event, 5_000L, 125_000L))
        assertFalse(A11yRestorePolicy.processWindow(event, 5_000L, 4_999L))
        assertFalse(A11yRestorePolicy.processWindow(event, -1L, 5_000L))
        assertFalse(A11yRestorePolicy.processWindow(null, 5_000L, 5_000L))
        assertFalse(A11yRestorePolicy.processWindow("boot:15", 5_000L, 5_000L))
        assertTrue(A11yRestorePolicy.recoveryWindow("boot:15", 5_000L, 5_000L))
    }

    @Test fun revokedAuthorizationCanRecoverAfterCleanupWithoutRebootButOffAlwaysWins() {
        val cleanup = A11yRestorePolicy.processWindow(token(), 1_000L, 11_000L)
        val result = A11yRestorePolicy.decide(false, true, false, cleanup, false, true)
        assertTrue(result.shouldAttempt)
        assertFalse(A11yRestorePolicy.decide(true, true, false, cleanup, false, true).shouldAttempt)
        assertFalse(A11yRestorePolicy.decide(false, false, false, cleanup, false, true).shouldAttempt)
        assertFalse(A11yRestorePolicy.decide(false, true, true, cleanup, false, true).shouldAttempt)
        assertFalse(A11yRestorePolicy.decide(false, true, false, cleanup, false, false).shouldAttempt)
        assertFalse(A11yRestorePolicy.decide(false, true, false, false, false, true).shouldAttempt)
    }

    @Test fun cleanupRetriesShareTheExistingPersistentBudgetAndStopAfterThree() {
        val budget = RecoveryBudget()
        val windowStart = 1_000L
        for (now in listOf(11_000L, 41_000L, 101_000L)) assertTrue(budget.acquire(now).allowed)
        val (times, until) = budget.snapshot()
        val afterProcessAndGuardLoss = RecoveryBudget().apply { restore(times, until, 102_000L) }
        assertFalse(afterProcessAndGuardLoss.acquire(102_000L).allowed)
        assertNull(A11yRestorePolicy.restartRetryDelay(windowStart, 3, 102_000L))
    }

    @Test fun taskRemovalPersistsBeforeSchedulingAnOsOwnedOneShotFallback() {
        val root = File("src/main/java/com/sheepskip/app")
        val service = root.resolve("KeepAliveService.kt").readText()
        val removed = service.substringAfter("override fun onTaskRemoved(").substringBefore("override fun onDestroy(")
        assertTrue(removed.contains("A11yRestore.recordTaskRemoved(this)"))
        val source = root.resolve("A11yRestore.kt").readText()
        val open = source.substringAfter("private fun openProcessRecovery(").substringBefore("fun markSystemEvent(")
        val create = open.substringAfter("if (!p.edit()")
        assertTrue(create.indexOf(".commit()") in 0 until create.indexOf("BootJobService.scheduleRetry(context)"))
        assertTrue(open.contains("p.getString(KEY_PROCESS_EVENT, null) == token"))
        assertTrue(open.contains("A11yRestorePolicy.recoveryWindow("))
        assertFalse(open.contains("resetRecoveryBudget"))
        val jobs = root.resolve("BootJobService.kt").readText()
        assertTrue(jobs.contains("JobInfo.Builder"))
        assertFalse(jobs.contains(".setPeriodic("))
    }

    @Test fun coldStartUsesExitOfExactPersistedOwnerAndKeepsStopAndModeGuards() {
        val root = File("src/main/java/com/sheepskip/app")
        val source = root.resolve("A11yRestore.kt").readText()
        val start = source.substringAfter("fun recordAppStart(").substringBefore("private fun processRecoveryAllowed(")
        assertTrue(start.contains("KeepAliveDiagnostics.lastMainExit(app, previousPid)"))
        assertTrue(start.contains("oldBoot >= 0 && oldBoot == boot"))
        assertTrue(start.contains("A11yRestorePolicy.explicitProcessStop(previousExit)"))
        assertTrue(start.indexOf("processLossToken(") < start.indexOf(".putInt(KEY_OWNER_PID, android.os.Process.myPid())"))
        val gates = source.substringAfter("private fun processRecoveryAllowed(").substringBefore("fun recordTaskRemoved(")
        for (gate in listOf("KEY_OWNER_BOUND", "KEY_UNKNOWN", "KEY_RESTART_BLOCKED", "silentMode",
            "isExplicitOff(context)", "AutomationRuntime.isSelected(context)",
            "ScopedServiceController.blocks(context)", "canWriteSecure(context)")) assertTrue(gate, gates.contains(gate))
        val diagnostics = root.resolve("KeepAliveDiagnostics.kt").readText()
        assertTrue(diagnostics.contains("it.pid == pid && it.processName == context.packageName"))
        assertTrue(diagnostics.contains("exit.description.orEmpty().take(512)"))
        assertFalse(diagnostics.contains("getSubReason("))
    }

    @Test fun observedOffCancelsCleanupEligibilityAndReplayedBootCannotResetItsWindow() {
        val source = File("src/main/java/com/sheepskip/app/A11yRestore.kt").readText()
        val changed = source.substringAfter("fun onSettingsChanged(").substringBefore("fun registerSettingsObserver(")
        assertTrue(changed.contains("KEY_UNKNOWN, true).putBoolean(KEY_OWNER_BOUND, false)"))
        val events = source.substringAfter("fun markSystemEvent(").substringBefore("fun onFrameworkReady(")
        assertTrue(events.indexOf("system_event_deferred") < events.indexOf("val edit = p.edit()"))
        val recovery = source.substringAfter("private fun recover(").substringBefore("fun installBootScript(")
        assertTrue(recovery.contains("val windowed = restart || cleanup"))
        assertTrue(recovery.contains("windowed || authorizedProcessRecovery"))
        assertTrue(recovery.contains("!(cleanup && prefs(context).getBoolean(KEY_UNKNOWN, false))"))
        assertTrue(recovery.contains("authorization_restored_waiting_bind"))
        assertFalse(recovery.contains("recordExplicitEnable("))
    }
}
