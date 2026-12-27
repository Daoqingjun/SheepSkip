package com.sheepskip.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class A11yRestorePolicyTest {
    @Test fun restartRetriesWaitTenSecondsThenThirtyThenSixtyAndStopAtThree() {
        val start = 1_000L
        assertEquals(10_000L, A11yRestorePolicy.restartRetryDelay(start, 0, start))
        assertEquals(1L, A11yRestorePolicy.restartRetryDelay(start, 0, 10_999L))
        assertEquals(0L, A11yRestorePolicy.restartRetryDelay(start, 0, 11_000L))
        assertEquals(30_000L, A11yRestorePolicy.restartRetryDelay(start, 1, 11_000L))
        assertEquals(60_000L, A11yRestorePolicy.restartRetryDelay(start, 2, 41_000L))
        assertNull(A11yRestorePolicy.restartRetryDelay(start, 3, 101_000L))
        assertNull(A11yRestorePolicy.restartRetryDelay(start, 0, 999L))
        assertNull(A11yRestorePolicy.restartRetryDelay(start, -1, start))
    }

    @Test fun lateSchedulerDoesNotCompressRetryIntervalsOrGainExtraAttempts() {
        assertEquals(30_000L, A11yRestorePolicy.restartRetryDelay(1_000L, 1, 61_000L, 61_000L))
        assertEquals(60_000L, A11yRestorePolicy.restartRetryDelay(1_000L, 2, 91_000L, 91_000L))
        assertNull(A11yRestorePolicy.restartRetryDelay(1_000L, 3, 151_000L, 151_000L))
        assertTrue(A11yRestorePolicy.revokeAfterRecovery(true, false, false))
        assertFalse(A11yRestorePolicy.revokeAfterRecovery(false, false, false))
        assertFalse(A11yRestorePolicy.revokeAfterRecovery(true, true, false))
        assertFalse(A11yRestorePolicy.revokeAfterRecovery(true, false, true))
    }

    @Test fun restartDelayIsEnforcedBeforeWritesAndRevocationAfterRecoveryIsLatched() {
        val source = java.io.File("src/main/java/com/sheepskip/app/A11yRestore.kt").readText()
        val recovery = source.substringAfter("private fun recover(").substringBefore("fun installBootScript(")
        assertTrue(recovery.indexOf("restartRetryDelay(") in 0 until recovery.indexOf("Settings.Secure.put"))
        assertTrue(recovery.contains("KEY_RESTART_ATTEMPTS"))
        assertTrue(recovery.contains("KEY_RESTART_BLOCKED"))
        val bind = source.substringAfter("fun recordBind(").substringBefore("fun recordUnbind(")
        assertFalse(bind.contains("remove(KEY_RESTART_AT)"))
        val changed = source.substringAfter("fun onSettingsChanged(").substringBefore("fun registerSettingsObserver(")
        assertTrue(changed.contains("!repairing"))
        assertTrue(changed.contains("KEY_RESTART_RECOVERED"))
        assertTrue(changed.contains("KEY_RESTART_BLOCKED, true"))
    }

    @Test fun inputPermissionSelectsGkdComponentWithoutReplacingOrdinaryFallback() {
        assertEquals(A11yRestorePolicy.STANDARD_SERVICE, A11yRestorePolicy.preferredService(false))
        assertEquals(A11yRestorePolicy.PRIVILEGED_SERVICE, A11yRestorePolicy.preferredService(true))
        val pkg = "com.sheepskip.app"
        val companion = "$pkg/com.google.android.accessibility.selecttospeak.SelectToSpeakServiceCompanion"
        val entries = listOf("reader/.Service", "$pkg/${A11yRestorePolicy.STANDARD_SERVICE}",
            "$pkg/${A11yRestorePolicy.PRIVILEGED_SERVICE}", "$pkg/.SkipService", companion)
        assertEquals(listOf("reader/.Service", companion), A11yRestorePolicy.withoutOwn(entries, pkg))
    }

    @Test fun companionStaysVisibleWhilePrivilegedVariantRequiresAnEnabledEntry() {
        val pkg = "com.sheepskip.app"
        val standard = "$pkg/${A11yRestorePolicy.STANDARD_SERVICE}"
        val privileged = "$pkg/${A11yRestorePolicy.PRIVILEGED_SERVICE}"
        val companion = "$pkg/${A11yRestorePolicy.COMPANION_SERVICE}"
        val other = "reader/.Service"
        // Component visibility is not accessibility authorization: the companion remains discoverable.
        assertFalse(A11yRestorePolicy.internalComponentNeeded(listOf(standard, other), pkg, A11yRestorePolicy.PRIVILEGED_SERVICE))
        assertTrue(A11yRestorePolicy.internalComponentNeeded(listOf(standard, other), pkg, A11yRestorePolicy.COMPANION_SERVICE))
        assertTrue(A11yRestorePolicy.internalComponentNeeded(emptyList(), pkg, A11yRestorePolicy.COMPANION_SERVICE))
        assertTrue(A11yRestorePolicy.internalComponentNeeded(listOf(other), pkg, A11yRestorePolicy.COMPANION_SERVICE))
        // An existing privileged/automation selection stays functional after upgrade.
        assertTrue(A11yRestorePolicy.internalComponentNeeded(listOf(standard, other, privileged), pkg, A11yRestorePolicy.PRIVILEGED_SERVICE))
        assertTrue(A11yRestorePolicy.internalComponentNeeded(listOf(standard, other, privileged), pkg, A11yRestorePolicy.COMPANION_SERVICE))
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
        val await = restore.substringAfter("internal fun awaitServiceRegistration(").substringBefore("/** Channel loss")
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
        assertTrue(reconcile.contains("fallbackInputService(app)"))
        val fallback = restore.substringAfter("private fun fallbackInputService(").substringBefore("internal fun mainListed(")
        assertTrue(fallback.contains("A11yRestorePolicy.inputFallback("))
        assertTrue(fallback.contains("epoch == recoveryEpoch.get()"))
        for (gate in listOf("isExplicitOff(context)", "AutomationRuntime.isSelected(context)",
            "ScopedServiceController.blocks(context)", "silentMode", "canWriteSecure(context)"))
            assertTrue(gate, fallback.contains(gate))
        assertTrue(fallback.indexOf("awaitServiceRegistration(context, A11yRestorePolicy.STANDARD_SERVICE)") in
            0 until fallback.indexOf("Settings.Secure.putString("))
        assertTrue(fallback.contains("acquireAutomaticRecovery(context, \"input_fallback\")"))
        assertTrue(fallback.indexOf("val next = replacement()") in
            0 until fallback.indexOf("Settings.Secure.putString("))
        assertTrue(fallback.contains("waiting_standard_bind"))
        assertTrue(fallback.contains("bind_not_confirmed"))
        for (forbidden in listOf("Settings.Secure.putInt(", "disableSelf(", "suspendForInputReplacement(",
            "recordExplicitEnable(", "recordExplicitDisable(", "RootShell", "dispatchGesture(", "rootInActiveWindow"))
            assertFalse(forbidden, fallback.contains(forbidden))
        assertEquals(1, Regex("Settings\\.Secure\\.putString\\(").findAll(fallback).count())
        val bind = restore.substringAfter("fun recordBind(").substringBefore("fun recordUnbind(")
        assertTrue(bind.contains("confirmInputFallback(context)"))
        assertFalse(reconcile.contains("postDelayed"))
    }

    @Test fun inputLossOnlyReplacesTheAuthorizedPrivilegedEntry() {
        val pkg = "com.sheepskip.app"
        val standard = "$pkg/${A11yRestorePolicy.STANDARD_SERVICE}"
        val privileged = "$pkg/${A11yRestorePolicy.PRIVILEGED_SERVICE}"
        val companion = "$pkg/${A11yRestorePolicy.COMPANION_SERVICE}"
        val other = "reader/.Service"
        fun fallback(entries: List<String>, available: Boolean = false) = A11yRestorePolicy.inputFallback(
            entries, pkg, available, authorizedNow = true, explicitOff = false, modeBlocked = false, hasWritePermission = true)
        val next = fallback(listOf(other, privileged, companion))!!
        assertEquals(listOf(other, standard, companion), next)
        assertNull(fallback(next)) // Duplicate lifecycle events do not rewrite settings.
        assertNull(fallback(next, available = true)) // Recovery does not auto-promote.
        assertNull(fallback(listOf(other, companion)))
        assertNull(fallback(listOf(other, "$pkg/.SkipService")))
        assertNull(fallback(listOf(other, "foreign/${A11yRestorePolicy.PRIVILEGED_SERVICE}")))
        assertEquals(listOf(standard, other, companion), fallback(listOf(standard, other, privileged, companion)))
    }

    @Test fun inputFallbackRequiresExistingAuthorizationIntentModeAndWritePermission() {
        val pkg = "com.sheepskip.app"
        val entries = listOf("$pkg/${A11yRestorePolicy.PRIVILEGED_SERVICE}")
        // Exhaust all combinations, including an external OFF retaining a stale enabled-list entry.
        for (input in listOf(false, true)) for (authorized in listOf(false, true))
            for (off in listOf(false, true)) for (blocked in listOf(false, true)) for (wss in listOf(false, true)) {
                val next = A11yRestorePolicy.inputFallback(entries, pkg, input, authorized, off, blocked, wss)
                assertEquals("input=$input authorized=$authorized off=$off blocked=$blocked wss=$wss",
                    !input && authorized && !off && !blocked && wss, next != null)
            }
    }

    @Test fun inputFallbackConfirmationNeedsTheActualStandardServiceAndGestureBit() {
        val standard = A11yRestorePolicy.STANDARD_SERVICE
        val gesture = android.accessibilityservice.AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES
        assertTrue(A11yRestorePolicy.inputFallbackBound(standard, gesture))
        assertTrue(A11yRestorePolicy.inputFallbackBound(standard, gesture or 1))
        assertFalse(A11yRestorePolicy.inputFallbackBound(standard, 0))
        assertFalse(A11yRestorePolicy.inputFallbackBound(standard, 1))
        assertFalse(A11yRestorePolicy.inputFallbackBound(A11yRestorePolicy.PRIVILEGED_SERVICE, gesture))
        assertFalse(A11yRestorePolicy.inputFallbackBound(A11yRestorePolicy.COMPANION_SERVICE, gesture))
        val source = java.io.File("src/main/java/com/sheepskip/app/A11yRestore.kt").readText()
        val confirm = source.substringAfter("private fun confirmInputFallback(").substringBefore("private fun fallbackInputService(")
        assertTrue(confirm.contains("service.connectionGeneration <= previous"))
        assertTrue(confirm.contains("service.connectionGeneration != bindGeneration"))
        assertTrue(confirm.contains("service.serviceInfo?.capabilities"))
        assertTrue(confirm.contains("inputFallbackBound(service.javaClass.name, capabilities)"))
        assertTrue(confirm.indexOf("inputFallbackBound(") in 0 until confirm.indexOf("input_fallback_bound"))
    }

    @Test fun inputLossAndFrameworkResetNotifyFallbackWithoutReplayingInput() {
        val touch = java.io.File("src/main/java/com/sheepskip/app/priv/PrivilegedTouch.kt").readText()
        val refresh = touch.substringAfter("private fun refresh(").substringBefore("fun prepare(")
        assertTrue(refresh.contains("notifyInputChanged()"))
        val reset = touch.substringAfter("fun frameworkRecreated()").substringBefore("fun stop()")
        assertTrue(reset.indexOf("ready = null") in 0 until reset.indexOf("notifyInputChanged()"))
        val inject = touch.substringAfter("private suspend fun inject(").substringBefore("suspend fun tap(")
        val dead = inject.substringAfter("if (!enabled || !owner.server.lifecycleBinder.isBinderAlive)").substringBefore("val permitted")
        assertTrue(dead.contains("notifyInputChanged()"))
        assertTrue(dead.contains("return null"))
        val failure = inject.substringAfter("catch (error: Exception)")
        assertTrue(failure.contains("notifyInputChanged()"))
        assertTrue(failure.contains("false"))
        for (forbidden in listOf("dispatchGesture(", "repeat(", "delay(", "while (")) assertFalse(forbidden, inject.contains(forbidden))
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
    fun revokedAccessIsNotRestoredWithoutAConfirmedRestartWindow() {
        for (unknown in listOf(true, false)) for (force in listOf(true, false)) {
            val result = A11yRestorePolicy.decide(false, true, unknown, false, false, true, force)
            assertFalse(result.shouldAttempt)
            assertEquals("authorization_required", result.reason)
        }
    }

    @Test fun confirmedRestartRestoresPriorIntentAndRebindsOnlyWithExistingPermission() {
        for (authorized in listOf(false, true)) {
            val result = A11yRestorePolicy.decide(false, true, false, true, authorized, true, needsRebind = true)
            assertTrue(result.shouldAttempt)
            assertEquals("system_event_recovery", result.reason)
            assertFalse(A11yRestorePolicy.decide(true, true, false, true, authorized, true, true).shouldAttempt)
            assertFalse(A11yRestorePolicy.decide(false, false, false, true, authorized, true, true).shouldAttempt)
            assertFalse(A11yRestorePolicy.decide(false, true, false, true, authorized, false, true).shouldAttempt)
            assertFalse(A11yRestorePolicy.decide(false, true, true, true, authorized, true, true).shouldAttempt)
        }
    }

    @Test fun restartWindowExpiresAndCannotBeReusedForAnUnknownLaterRevocation() {
        assertTrue(A11yRestorePolicy.restartWindow("boot:271", 1_000L, 1_000L))
        assertTrue(A11yRestorePolicy.restartWindow("framework:2000", 1_000L, 120_999L))
        assertFalse(A11yRestorePolicy.restartWindow("boot:271", 1_000L, 121_000L))
        assertFalse(A11yRestorePolicy.restartWindow("boot:271", 1_000L, 999L))
        assertFalse(A11yRestorePolicy.restartWindow("boot:271", -1L, 1_000L))
        assertFalse(A11yRestorePolicy.restartWindow("my_package_replaced:167", 1_000L, 1_000L))
        assertFalse(A11yRestorePolicy.restartWindow(null, 1_000L, 1_000L))
    }

    @Test fun restartRecoveryUsesBudgetAndNewBindingRatherThanClaimingSuccessAfterWriting() {
        val source = java.io.File("src/main/java/com/sheepskip/app/A11yRestore.kt").readText()
        val recovery = source.substringAfter("private fun recover(").substringBefore("fun installBootScript(")
        assertTrue(recovery.contains("A11yRestorePolicy.restartWindow("))
        assertTrue(recovery.contains("acquireAutomaticRecovery(context, reason)"))
        assertTrue(recovery.contains("retireForFrameworkRestart()"))
        assertTrue(recovery.contains("A11yRestorePolicy.withoutOwn(latest, context.packageName)"))
        assertTrue(recovery.contains("authorization_restored_waiting_bind"))
        assertTrue(recovery.contains("removedOwn.isNotEmpty() && stillAllowed()"))
        assertTrue(recovery.contains("(latest + removedOwn).distinct()"))
        assertTrue(recovery.contains("recovery_rollback"))
        assertFalse(recovery.contains("recordExplicitEnable("))
        assertFalse(recovery.contains("RootShell"))
        val bind = source.substringAfter("fun recordBind(").substringBefore("fun recordUnbind(")
        assertTrue(bind.contains("recovery_bound"))
        val guard = java.io.File("src/main/java/com/sheepskip/app/priv/PrivilegedKeepAlive.kt").readText()
        assertTrue(guard.contains("A11yRestore.onFrameworkReady(app)"))
        assertFalse(guard.contains("A11yRestore.shouldRun(app))\n                                        A11yRestore.rebindAsync"))
    }

    @Test
    fun authorizedDisconnectWaitsForSystemBindEvenWithWritePermission() {
        val result = A11yRestorePolicy.decide(false, true, false, false, true, true, needsRebind = true)
        assertFalse(result.shouldAttempt)
        assertEquals("awaiting_system_bind", result.reason)
    }

    @Test
    fun authorizedProcessRecoveryDoesNotOpenOrConsumeRestartWindow() {
        assertTrue(A11yRestorePolicy.shouldRecoverAuthorizedProcess(true, false, true))
        assertFalse(A11yRestorePolicy.shouldRecoverAuthorizedProcess(true, true, true))
        assertFalse(A11yRestorePolicy.shouldRecoverAuthorizedProcess(false, false, true))
        assertFalse(A11yRestorePolicy.shouldRecoverAuthorizedProcess(true, false, false))
        val source = java.io.File("src/main/java/com/sheepskip/app/A11yRestore.kt").readText()
        val recovery = source.substringAfter("private fun recover(").substringBefore("fun installBootScript(")
        assertTrue(recovery.contains("val delay = if (windowed)"))
        assertTrue(recovery.contains("else 0L"))
        assertTrue(recovery.contains("val attemptSaved = if (windowed)"))
    }

    @Test
    fun missingPermissionDoesNotAttemptRecovery() {
        val result = A11yRestorePolicy.decide(false, true, false, true, false, false, needsRebind = true)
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
