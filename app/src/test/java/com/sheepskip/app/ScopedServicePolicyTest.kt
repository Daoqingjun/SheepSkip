package com.sheepskip.app

import com.sheepskip.app.priv.ScopedServicePolicy
import org.junit.Assert.*
import org.junit.Test

class ScopedServicePolicyTest {
    @Test fun wssAloneAndPrivilegeAloneAreInsufficient() {
        assertFalse(ScopedServicePolicy.available(false, false))
        assertFalse(ScopedServicePolicy.available(true, false))
        assertFalse(ScopedServicePolicy.available(false, true))
        assertTrue(ScopedServicePolicy.available(true, true))
    }
    @Test fun holdingIntentAloneNeverConfirmsSuspension() {
        for (listed in listOf(true, false, null)) for (bound in listOf(true, false)) {
            assertEquals(if (listed == null) null else listed == false && !bound, ScopedServicePolicy.detached(listed, bound))
        }
    }
    @Test fun scopedRestoreTracksTheActualBindRatherThanGenericRecovery() {
        val src = java.io.File("src/main/java/com/sheepskip/app/A11yRestore.kt").readText()
        val restore = src.substringAfter("private fun restoreScoped(").substringBefore("return authorized")
        assertTrue(restore.contains("putString(\"recovery_awaiting_bind\", \"scoped_pause_exit\")"))
        assertFalse(restore.contains("requestRecovery("))
        assertTrue(restore.contains("ScopedServiceController.blocks(context)"))
        assertTrue(restore.contains("if (!allowed()) return false"))
        assertTrue(src.contains("if (scoped) com.sheepskip.app.priv.ScopedServiceController.onScopedResumeBound(context)"))
        val host = java.io.File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        assertTrue(host.contains("blockMatch = matchBlocked(pkg)"))
        val blocked = host.substringAfter("private fun matchBlocked(").substringBefore("private fun contentAdmission(")
        assertTrue("shared admission must retain scoped-service blocking", blocked.contains("settings.blocksScopedMatch(pkg)"))
        assertTrue(host.substringAfter("private suspend fun query(").substringBefore("work.trackRules").contains("blocksScopedMatch"))
        assertTrue(host.substringAfter("GkdActionGuard {").substringBefore("} + actionContext").contains("blocksScopedMatch"))
    }
    @Test fun finishingResumeRequiresCurrentForegroundAndAnObservedLiveBinding() {
        for (current in listOf(false, true)) for (observed in listOf(false, true))
            for (listed in listOf(null, false, true)) for (bound in listOf(false, true))
                for (off in listOf(false, true)) for (silent in listOf(false, true)) {
                    val expected = current && observed && listed == true && bound && !off && !silent
                    assertEquals(expected, ScopedServicePolicy.mayFinishResume(current, observed, listed, bound, off, silent))
                }
    }
    @Test fun lateBindRechecksForegroundAndPendingRestoreCannotUndoASelectedScopeOrUserStop() {
        val source = java.io.File("src/main/java/com/sheepskip/app/priv/ScopedServiceController.kt").readText()
        val bind = source.substringAfter("fun onScopedResumeBound(").substringBefore("private fun finishResume(")
        assertTrue(bind.contains("resumeBound = true"))
        assertTrue(bind.contains("changed()"))
        assertFalse(bind.contains("putBoolean(\"held\", false)"))
        val suspend = source.substringAfter("private suspend fun suspendCurrent(").substringBefore("private suspend fun resume(")
        assertTrue(suspend.contains("A11yRestore.cancelScopedResume(context)"))
        assertTrue(suspend.contains("resumeBound = false"))
        assertFalse(suspend.substringBefore("KeepAliveService.awaitReady(context)").contains("|| blocks(context) ||"))
        assertTrue(suspend.contains("finally {"))
        assertTrue(suspend.contains("detachWaiter = null"))
        assertTrue(suspend.contains("A11yRestore.mainListed(context)"))
        val resume = source.substringAfter("private suspend fun resume(")
        assertTrue(resume.contains("current = {"))
        assertTrue(resume.contains("ticket == revision.get()"))
        assertFalse(source.contains("AutomationRuntime.stop("))
        assertTrue(source.contains("(configured(context) || blocks(context)) && wanted(context)"))
        val stop = source.substringAfter("fun onUserStopped(").substringBefore("fun onScopedResumeBound(")
        assertTrue(stop.contains("resumeBound = false"))
        assertTrue(stop.contains("A11yRestore.cancelScopedResume(context)"))
        val read = source.substringAfter("private suspend fun reconcile(").substringBefore("private suspend fun suspendCurrent(")
        assertTrue(read.contains("scoped_foreground_read"))
        assertTrue(read.contains("finishResume(context, ticket)"))
    }
    @Test fun unknownForegroundNeverMeansDeparture() {
        assertNull(ScopedServicePolicy.target(null, setOf("chosen.app")))
        assertNull(ScopedServicePolicy.target(" ", setOf("chosen.app")))
        assertEquals(true, ScopedServicePolicy.target("chosen.app", setOf("chosen.app")))
        assertEquals(false, ScopedServicePolicy.target("other.app", setOf("chosen.app")))
    }
    @Test fun userStopAndPauseBeatAutomaticRestoration() {
        assertTrue(ScopedServicePolicy.mayResume(false, false, true))
        assertFalse(ScopedServicePolicy.mayResume(true, false, true))
        assertFalse(ScopedServicePolicy.mayResume(false, true, true))
        assertFalse(ScopedServicePolicy.mayResume(false, false, false))
    }
    @Test fun heldPauseKeepsRecoveryControllerAliveWithoutRevivingUserStop() {
        assertTrue(ScopedServicePolicy.keepsControllerAlive(false, false, false, true))
        assertTrue(ScopedServicePolicy.keepsControllerAlive(false, false, true, false))
        assertFalse(ScopedServicePolicy.keepsControllerAlive(true, false, false, true))
        assertFalse(ScopedServicePolicy.keepsControllerAlive(false, true, false, true))
    }
}
