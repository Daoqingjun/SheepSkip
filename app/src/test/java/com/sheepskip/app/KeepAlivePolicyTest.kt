package com.sheepskip.app

import com.sheepskip.app.priv.BrandSetup
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class KeepAlivePolicyTest {
    @Test fun fastUnlockIsNotDeduplicatedWithScreenOn() {
        assertTrue(KeepAlivePolicy.allowWake(1100, 1000, "user_present", "screen_on"))
        assertTrue(KeepAlivePolicy.allowWake(1110, 1100, "user_unlocked", "user_present"))
        assertFalse(KeepAlivePolicy.allowWake(1150, 1100, "user_present", "user_present"))
        assertTrue(KeepAlivePolicy.allowWake(2100, 1100, "user_present", "user_present"))
        assertTrue(KeepAlivePolicy.allowWake(100, 1100, "user_present", "user_present"))
    }

    @Test fun oldDisconnectCannotInvalidateReplacement() {
        assertFalse(KeepAlivePolicy.acceptCallback(2, 1))
        assertTrue(KeepAlivePolicy.acceptCallback(2, 2))
        assertFalse(KeepAlivePolicy.acceptCallback(2, 3))
    }
    @Test fun newChannelRetriesImmediatelyButRepeatedEventsAreBounded() {
        assertTrue(KeepAlivePolicy.allowGrantRetry(1001, 1000, false, false))
        assertFalse(KeepAlivePolicy.allowGrantRetry(1001, 1000, true, true))
        assertTrue(KeepAlivePolicy.allowGrantRetry(3000, 1000, true, true))
        assertFalse(KeepAlivePolicy.allowGrantRetry(3000, 1000, true, false))
        assertTrue(KeepAlivePolicy.allowGrantRetry(601000, 1000, true, false))
    }
    @Test fun rebootedElapsedClockDoesNotPermanentlySuppressGrant() {
        assertTrue(KeepAlivePolicy.allowGrantRetry(100, 900000, true, false))
        assertTrue(KeepAlivePolicy.allowGrantRetry(100, 0, true, false))
    }
    @Test fun systemOptimizationEntryUsesColorOsVersionNotAndroidVersion() {
        assertTrue(BrandSetup.shouldShowSystemOptimization(true, "V16.0.0"))
        assertTrue(BrandSetup.shouldShowSystemOptimization(true, "\n\nV17.0.0\n"))
        assertTrue(BrandSetup.shouldShowSystemOptimization(true, "ColorOS 16.0.10"))
        assertFalse(BrandSetup.shouldShowSystemOptimization(true, "V15.0.0"))
        assertFalse(BrandSetup.shouldShowSystemOptimization(true, "unknown\n\n"))
        assertFalse(BrandSetup.shouldShowSystemOptimization(true, "Android 17"))
        assertFalse(BrandSetup.shouldShowSystemOptimization(false, "V17.0.0"))
        assertEquals("settings put secure system_opt_enable 1", BrandSetup.SHOW_SYSTEM_OPTIMIZATION)
    }

    @Test fun permissionPreparationRunsBeforeModeAndScopedRecoveryGates() {
        val source = File("src/main/java/com/sheepskip/app/priv/Privilege.kt").readText().replace("\r\n", "\n")
        val grant = source.substringAfter("fun autoGrantWriteSecure(").substringBefore("fun requestShizukuPermission(")
        val command = grant.indexOf("pm grant")
        val mode = grant.indexOf("if (AutomationRuntime.isSelected(app))")
        assertTrue(command >= 0 && command < mode)
        assertTrue(grant.indexOf("BrandSetup.SHOW_SYSTEM_OPTIMIZATION") < command)
        assertTrue(grant.indexOf("BrandSetup.shouldShowSystemOptimization(true, rom.output)") < command)
        assertTrue(grant.indexOf("r.ok && SkipService.canWriteSecure(app)") > command)
        assertTrue(grant.indexOf("ScopedServiceController.blocks(app)") > mode)
        val automation = grant.substringAfter("if (AutomationRuntime.isSelected(app)) {").substringBefore("\n                }")
        assertTrue(automation.contains("return@Thread"))
        assertFalse(automation.contains("restoreAsync"))
        assertFalse(grant.contains("putBoolean("))
        assertFalse(grant.contains("setprop "))
        assertFalse(grant.contains("while ("))
        val recovery = File("src/main/java/com/sheepskip/app/A11yRestore.kt").readText()
            .substringAfter("fun checkEvent(").substringBefore("private fun append(")
        val prepare = recovery.indexOf("Privilege.autoGrantWriteSecure(context, reason)")
        assertTrue(prepare >= 0 && prepare < recovery.indexOf("ScopedServiceController.blocks(context)"))
        assertTrue(prepare < recovery.indexOf("AutomationRuntime.isSelected(context)"))
    }

    @Test fun adbAndShizukuStartsShareAutomaticGrantInsteadOfDuplicatingCommands() {
        val source = File("src/main/java/com/sheepskip/app/priv/PrivilegeService.kt").readText()
        val shizuku = source.substringAfter("fun startShizuku(context: Context,").substringBefore("private val adbMain")
        assertTrue(shizuku.contains("Privilege.autoGrantWriteSecure(context, \"channel_connected\")"))
        val adb = source.substringAfter("fun startAdb(").substringBefore("fun refreshAdbState(")
        assertEquals(2, Regex("Privilege\\.autoGrantWriteSecure\\(").findAll(adb).count())
        assertFalse(adb.contains("pm grant"))
        assertFalse(adb.contains("PrivilegedTouch.prepare("))
        assertFalse(adb.contains("restoreAsync("))
        val page = File("src/main/java/com/sheepskip/app/ui/pages/PrivilegePage.kt").readText()
        assertTrue(page.contains("PrivilegeService.startShizuku(context)"))
    }

    @Test fun automaticRecoverySharesOneBoundedWindowAcrossFailureTypes() {
        val budget = RecoveryBudget()
        assertTrue(budget.acquire(1_000L).allowed)
        assertFalse(budget.acquire(2_999L).allowed)
        assertTrue(budget.acquire(3_000L).allowed)
        assertFalse(budget.acquire(8_999L).allowed)
        assertTrue(budget.acquire(9_000L).allowed)
        assertFalse(budget.acquire(309_000L).allowed)
        assertTrue(budget.acquire(601_000L).allowed)
    }

    @Test fun restartingProcessDoesNotResetRecoveryBudget() {
        val first = RecoveryBudget()
        assertTrue(first.acquire(1_000L).allowed)
        assertTrue(first.acquire(3_000L).allowed)
        assertTrue(first.acquire(9_000L).allowed)
        val (times, until) = first.snapshot()
        val replacement = RecoveryBudget()
        replacement.restore(times, until, 10_000L)
        assertFalse(replacement.acquire(10_000L).allowed)
        assertFalse(replacement.acquire(309_000L).allowed)
        assertTrue(replacement.acquire(601_000L).allowed)
    }

    @Test fun explicitStartAndResetElapsedClockCanRecoverAgain() {
        val budget = RecoveryBudget()
        assertTrue(budget.acquire(100_000L).allowed)
        assertFalse(budget.acquire(100_001L).allowed)
        budget.clear()
        assertTrue(budget.acquire(100_001L).allowed)
        assertTrue(budget.acquire(1_000L).allowed)
        val replacement = RecoveryBudget()
        replacement.restore(listOf(900_000L), 902_000L, 1_000L)
        assertTrue(replacement.acquire(1_000L).allowed)
    }

    @Test fun fgsPromotionHandlesFailuresWithoutChangingUserIntentOrResettingChannels() {
        val source = File("src/main/java/com/sheepskip/app/KeepAliveService.kt").readText()
        val start = source.substringAfter("override fun onStartCommand(").substringBefore("override fun onDestroy(")
        assertTrue(start.contains("ServiceCompat.startForeground("))
        assertTrue(start.contains("if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0"))
        assertTrue(start.contains("failForeground(this, error, \"promote\")"))
        assertTrue(start.contains("return START_NOT_STICKY"))
        assertTrue(start.contains("return START_STICKY"))
        assertTrue(source.contains("NotificationCompat.PRIORITY_LOW"))
        assertTrue(source.contains("NotificationManager.IMPORTANCE_LOW"))
        assertTrue(source.contains("setSound(null, null)"))
        assertFalse(source.contains("deleteNotificationChannel"))
        assertTrue(source.contains("startFailure?.let"))
        assertFalse(start.contains("recordExplicitDisable"))
    }

    @Test fun stoppedOrChangedIntentInvalidatesQueuedRecoveryAndRollbackPreservesOthers() {
        val source = File("src/main/java/com/sheepskip/app/A11yRestore.kt").readText()
        assertTrue(source.contains("worker.removeCallbacksAndMessages(recoveryToken)"))
        assertTrue(source.contains("epoch == recoveryEpoch.get()"))
        assertTrue(source.contains("if (!acquireAutomaticRecovery(context, reason)) return false"))
        assertTrue(source.contains("if (!stillAllowed())"))
        assertTrue(source.contains("recovery_budget_boot"))
        val rollback = source.substringAfter("private fun restoreStripped(").substringBefore("fun enableByUser(")
        assertTrue(rollback.contains("stopping || isExplicitOff(context)"))
        assertTrue(rollback.contains("val next = (latest + main(context)).distinct()"))
        assertFalse(rollback.contains("KEY_LIST, stripped)"))
        val automation = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
        assertTrue(automation.contains("acquireAutomaticRecovery(context, \"automation_connect\")"))
        val scoped = File("src/main/java/com/sheepskip/app/priv/ScopedServiceController.kt").readText()
        assertTrue(scoped.contains("A11yRestore.invalidateRecovery()"))
        val guard = File("src/main/java/com/sheepskip/app/priv/PrivilegedGuardMain.kt").readText()
        assertFalse(guard.contains("Settings.Secure.putString"))
        assertFalse(guard.contains("Settings.Secure.putInt"))
        val script = File("src/main/assets/sheepskip_guard.sh").readText()
        assertFalse(script.contains("settings put secure"))
        assertTrue(automation.contains("KeepAliveService.causedStartFailure(error)"))
    }

    @Test fun automaticShortcutPreservesOtherAssistiveTools() {
        assertEquals(listOf("talkback/.Service", "sheep/.Service"),
            KeepAlivePolicy.mergeShortcut(listOf("talkback/.Service", "null", ""), "sheep/.Service"))
        assertEquals(listOf("sheep/.Service"),
            KeepAlivePolicy.mergeShortcut(listOf("sheep/.Service", "sheep/.Service"), "sheep/.Service"))
    }
}
