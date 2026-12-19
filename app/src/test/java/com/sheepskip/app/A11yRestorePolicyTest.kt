package com.sheepskip.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class A11yRestorePolicyTest {
    @Test fun inputPermissionSelectsGkdComponentWithoutReplacingOrdinaryFallback() {
        assertEquals(A11yRestorePolicy.STANDARD_SERVICE, A11yRestorePolicy.preferredService(false))
        assertEquals(A11yRestorePolicy.PRIVILEGED_SERVICE, A11yRestorePolicy.preferredService(true))
        val pkg = "com.sheepskip.app"
        val companion = "$pkg/com.google.android.accessibility.selecttospeak.SelectToSpeakServiceCompanion"
        val entries = listOf("reader/.Service", "$pkg/${A11yRestorePolicy.STANDARD_SERVICE}",
            "$pkg/${A11yRestorePolicy.PRIVILEGED_SERVICE}", "$pkg/.SkipService", companion)
        assertEquals(listOf("reader/.Service", companion), A11yRestorePolicy.withoutOwn(entries, pkg))
    }

    @Test fun onlyListedInternalVariantsAreUnhidden() {
        val pkg = "com.sheepskip.app"
        val standard = "$pkg/${A11yRestorePolicy.STANDARD_SERVICE}"
        val privileged = "$pkg/${A11yRestorePolicy.PRIVILEGED_SERVICE}"
        val companion = "$pkg/${A11yRestorePolicy.COMPANION_SERVICE}"
        val other = "reader/.Service"
        // Normal devices: only the standard entry is listed, so both internal variants stay hidden.
        assertFalse(A11yRestorePolicy.internalComponentNeeded(listOf(standard, other), pkg, A11yRestorePolicy.PRIVILEGED_SERVICE))
        assertFalse(A11yRestorePolicy.internalComponentNeeded(listOf(standard, other), pkg, A11yRestorePolicy.COMPANION_SERVICE))
        // An existing privileged/automation selection stays functional after upgrade.
        assertTrue(A11yRestorePolicy.internalComponentNeeded(listOf(standard, other, privileged), pkg, A11yRestorePolicy.PRIVILEGED_SERVICE))
        assertFalse(A11yRestorePolicy.internalComponentNeeded(listOf(standard, other, privileged), pkg, A11yRestorePolicy.COMPANION_SERVICE))
        assertTrue(A11yRestorePolicy.internalComponentNeeded(listOf(standard, other, companion), pkg, A11yRestorePolicy.COMPANION_SERVICE))
        assertFalse(A11yRestorePolicy.internalComponentNeeded(listOf(standard, other, companion), pkg, A11yRestorePolicy.PRIVILEGED_SERVICE))
        // Only this package's exact component names count.
        assertFalse(A11yRestorePolicy.internalComponentNeeded(listOf("$pkg/.SkipService", other), pkg, A11yRestorePolicy.PRIVILEGED_SERVICE))
        assertFalse(A11yRestorePolicy.internalComponentNeeded(listOf("other/$privileged"), pkg, A11yRestorePolicy.PRIVILEGED_SERVICE))
    }

    @Test fun hiddenComponentsMustBeDiscoveredBeforeWritingTheEnabledList() {
        val root = java.io.File("src/main/java/com/sheepskip/app")
        val restore = root.resolve("A11yRestore.kt").readText()
        val enable = restore.substringAfter("fun enableByUser(context:").substringBefore("fun enableByUserAsync(")
        assertTrue(enable.indexOf("preparePreferredService(context)") in 0 until enable.indexOf("awaitServiceRegistration(context, selected)"))
        assertTrue(enable.indexOf("awaitServiceRegistration(context, selected)") in 0 until enable.indexOf("Settings.Secure.putString("))
        val await = restore.substringAfter("internal fun awaitServiceRegistration(").substringBefore("/** Channel changes")
        assertTrue(await.contains("getInstalledAccessibilityServiceList()"))
        assertTrue(await.contains("Looper.getMainLooper()") && await.contains("3_000L"))
        val companion = root.resolve("PureCompanionService.kt").readText()
        assertTrue(companion.indexOf("awaitServiceRegistration(context, A11yRestorePolicy.COMPANION_SERVICE)") in
            0 until companion.indexOf("Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES"))
    }

    @Test fun inputReplacementIsSymmetricIdempotentAndDoesNotStartAnOffService() {
        val pkg = "com.sheepskip.app"
        val standard = "$pkg/${A11yRestorePolicy.STANDARD_SERVICE}"
        val privileged = "$pkg/${A11yRestorePolicy.PRIVILEGED_SERVICE}"
        val companion = "$pkg/com.google.android.accessibility.selecttospeak.SelectToSpeakServiceCompanion"
        val other = "reader/.Service"
        assertEquals(listOf(other, companion, privileged),
            A11yRestorePolicy.inputReplacement(listOf(standard, other, companion), pkg, true))
        assertEquals(listOf(other, standard), A11yRestorePolicy.inputReplacement(listOf(privileged, other), pkg, false))
        assertNull(A11yRestorePolicy.inputReplacement(listOf(privileged, other), pkg, true))
        assertNull(A11yRestorePolicy.inputReplacement(listOf(other, companion), pkg, true))
        assertEquals(listOf(other, privileged), A11yRestorePolicy.inputReplacement(listOf(standard, privileged, other), pkg, true))
        assertEquals(listOf(other, standard), A11yRestorePolicy.inputReplacement(listOf("$pkg/.SkipService", other), pkg, false))
    }

    @Test fun privilegedVariantOnlyOmitsGestureCapabilityAndSwitchesOnLifecycleNotRuleHits() {
        val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
        val standard = factory.parse(java.io.File("src/main/res/xml/accessibility_service_config.xml")).documentElement
        val privileged = factory.parse(java.io.File("src/main/res/xml/accessibility_service_privileged.xml")).documentElement
        assertEquals("true", standard.getAttribute("android:canPerformGestures"))
        assertFalse(privileged.hasAttribute("android:canPerformGestures"))
        for (i in 0 until standard.attributes.length) {
            val a = standard.attributes.item(i)
            if (a.nodeName != "android:canPerformGestures") assertEquals(a.nodeName, a.nodeValue, privileged.getAttribute(a.nodeName))
        }
        val restore = java.io.File("src/main/java/com/sheepskip/app/A11yRestore.kt").readText()
        val reconcile = restore.substringAfter("fun reconcileInputService(").substringBefore("fun isMainAuthorized(")
        assertTrue(reconcile.contains("isMainAuthorized(app)"))
        assertFalse(reconcile.contains("Settings.Secure.put"))
        assertFalse(reconcile.contains("inputReplacement("))
        assertFalse(reconcile.contains("suspendForInputReplacement("))
        assertFalse(reconcile.contains("postDelayed"))
        assertFalse(reconcile.contains("rootInActiveWindow"))
    }

    @Test
    fun explicitOffAlwaysBlocksRecovery() {
        for (authorized in listOf(false, true)) {
            val result = A11yRestorePolicy.decide(true, true, false, true, authorized, true)
            assertFalse(result.shouldAttempt)
            assertEquals("explicit_user_disable", result.reason)
        }
    }

    @Test
    fun revokedAccessIsNotRestoredByObserverBootOrForcedRebind() {
        for (event in listOf(true, false)) for (unknown in listOf(true, false)) for (force in listOf(true, false)) {
            val result = A11yRestorePolicy.decide(false, true, unknown, event, false, true, force)
            assertFalse(result.shouldAttempt)
            assertEquals("authorization_required", result.reason)
        }
    }

    @Test
    fun authorizedDisconnectWaitsForSystemBindEvenWithWritePermission() {
        val result = A11yRestorePolicy.decide(false, true, false, false, true, true, needsRebind = true)
        assertFalse(result.shouldAttempt)
        assertEquals("awaiting_system_bind", result.reason)
    }

    @Test
    fun missingPermissionDoesNotAttemptRecovery() {
        val result = A11yRestorePolicy.decide(false, true, false, true, true, false, needsRebind = true)
        assertFalse(result.shouldAttempt)
        assertEquals("write_permission_missing", result.reason)
    }

    @Test
    fun firstInstallWithoutAuthorizationNeverOptsIn() {
        val result = A11yRestorePolicy.decide(false, false, true, true, false, true)
        assertFalse(result.shouldAttempt)
        assertEquals("not_previously_enabled", result.reason)
    }

    @Test
    fun alreadyAuthorizedDoesNotWriteEvenAfterSystemEvent() {
        val result = A11yRestorePolicy.decide(false, true, false, true, true, true)
        assertFalse(result.shouldAttempt)
        assertEquals("already_authorized", result.reason)
    }

    @Test
    fun pendingBootCheckDoesNotOverrideLaterRevocation() {
        assertFalse(A11yRestorePolicy.decide(false, true, false, true, true, true).shouldAttempt)
        assertTrue(A11yRestorePolicy.shouldSchedule("boot:22", null, "boot:22"))
        assertFalse(A11yRestorePolicy.decide(false, true, true, true, false, true).shouldAttempt)
    }

    @Test
    fun duplicatePendingTokenCoalescesButPastAttemptIsNotAVeto() {
        assertFalse(A11yRestorePolicy.shouldSchedule("boot:22", "boot:22", null))
        assertTrue(A11yRestorePolicy.shouldSchedule("boot:22", null, "boot:22"))
        assertTrue(A11yRestorePolicy.shouldSchedule("boot:23", null, "boot:22"))
    }

    @Test
    fun bootCountAndVersionProduceDistinctStableTokens() {
        assertEquals("boot:22", A11yRestorePolicy.eventToken("boot", 22L))
        assertEquals("my_package_replaced:2026112801", A11yRestorePolicy.eventToken("my_package_replaced", 2026112801L))
        assertTrue(A11yRestorePolicy.eventToken("boot", 22L) != A11yRestorePolicy.eventToken("boot", 23L))
    }

    @Test
    fun firstInstallOnlyConfirmsAlreadyEnabledState() {
        assertTrue(A11yRestorePolicy.initialConfirmedOn(true, false))
        assertFalse(A11yRestorePolicy.initialConfirmedOn(false, false))
        assertFalse(A11yRestorePolicy.initialConfirmedOn(true, true))
    }

    @Test
    fun rebindRemovesOnlyOwnMainAndLegacyAndPreservesOthers() {
        val entries = listOf("other.pkg/.Reader", "com.sheepskip.app/.SkipService",
            "com.sheepskip.app/com.google.android.accessibility.selecttospeak.SelectToSpeakService", "reader.pkg/.Service")
        assertEquals(listOf("other.pkg/.Reader", "reader.pkg/.Service"),
            A11yRestorePolicy.withoutOwn(entries, "com.sheepskip.app"))
    }

    @Test
    fun authorizedButDisconnectedRebindsOnlyAfterSettledCheck() {
        assertTrue(A11yRestorePolicy.shouldRebindDisconnected(true, false, true))
        assertFalse(A11yRestorePolicy.shouldRebindDisconnected(true, false, false))
        assertFalse(A11yRestorePolicy.shouldRebindDisconnected(true, true, true))
        assertFalse(A11yRestorePolicy.shouldRebindDisconnected(false, false, true))
    }

    @Test
    fun pendingEventClosesOnlyAfterSettledHealthyCheck() {
        assertFalse(A11yRestorePolicy.shouldClearPendingAfterSettledCheck(true, false))
        assertFalse(A11yRestorePolicy.shouldClearPendingAfterSettledCheck(false, true))
        assertTrue(A11yRestorePolicy.shouldClearPendingAfterSettledCheck(true, true))
    }
}
