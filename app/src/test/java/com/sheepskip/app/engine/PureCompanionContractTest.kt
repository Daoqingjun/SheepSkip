package com.sheepskip.app.engine

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test

class PureCompanionContractTest {
    private val source get() = File("src/main/java/com/sheepskip/app/PureCompanionService.kt").readText()

    @Test fun selectedAppsSuspendCompanionAndUnknownForegroundCannotRestoreIt() {
        val paused = setOf("com.example.bank")
        assertFalse(com.sheepskip.app.CompanionScopePolicy.allows("com.example.bank", paused))
        assertTrue(com.sheepskip.app.CompanionScopePolicy.allows("com.example.other", paused))
        assertFalse(com.sheepskip.app.CompanionScopePolicy.allows(null, paused))
        assertFalse(com.sheepskip.app.CompanionScopePolicy.allows("", paused))
        assertTrue(com.sheepskip.app.CompanionScopePolicy.allows("com.example.bank", emptySet()))
    }

    @Test fun foregroundIsTaskConfirmedAndScopeSettingsDoNotTouchRuleConfiguration() {
        val runtime = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
        assertTrue(runtime.contains("handler.removeCallbacks(companionForegroundCheck)"))
        assertTrue(runtime.contains("revision == companionRevision.get()"))
        assertTrue(runtime.contains("PureCompanionController.pauseIfSelected"))
        assertTrue(source.contains("CompanionScopePolicy.allows(foregroundPkg, pausedApps)"))
        assertFalse(source.contains("setAppEnabled("))
        assertFalse(source.contains("setWhitelisted("))
        val activity = File("src/main/java/com/sheepskip/app/MainActivity.kt").readText()
        assertTrue(activity.contains("!showCompanionScope"))
        assertTrue(activity.contains("extraPage == 3"))
    }

    @Test fun companionHasNoReadGestureScreenshotOrEventCapabilities() {
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/xml/pure_companion_config.xml")).documentElement
        for (attribute in listOf("canRetrieveWindowContent", "canPerformGestures", "canTakeScreenshot",
            "canRequestFilterKeyEvents", "accessibilityEventTypes", "accessibilityFlags")) {
            assertFalse(attribute, root.hasAttribute("android:$attribute"))
        }
        for (operation in listOf("rootInActiveWindow", "event.source", "dispatchGesture", "RuleEngine(", "GkdExecutionHost("))
            assertFalse(operation, source.contains(operation))
        assertTrue(source.contains("override fun onAccessibilityEvent(event: AccessibilityEvent?) {}"))
    }

    @Test fun companionUsesGoogleStyleComponentNameAndIsNotExported() {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val services = document.getElementsByTagName("service")
        val own = (0 until services.length).map { services.item(it) as org.w3c.dom.Element }
        val name = "com.google.android.accessibility.selecttospeak.SelectToSpeakServiceCompanion"
        val companion = own.single { it.getAttribute("android:name") == name }
        assertEquals("false", companion.getAttribute("android:exported"))
        assertEquals("true", companion.getAttribute("android:enabled"))
        assertEquals("android.permission.BIND_ACCESSIBILITY_SERVICE", companion.getAttribute("android:permission"))
        // Same component path GKD registers; implementations stay in our own package.
        assertTrue(File("src/main/java/com/google/android/accessibility/selecttospeak/SelectToSpeakServiceCompanion.kt")
            .readText().contains("class SelectToSpeakServiceCompanion : PureCompanionService()"))
        assertEquals("com.google.android.accessibility.selecttospeak.SelectToSpeakServiceCompanion",
            com.sheepskip.app.A11yRestorePolicy.COMPANION_SERVICE)
        assertTrue(source.contains("A11yRestorePolicy.COMPANION_SERVICE"))
        assertTrue(File("src/main/res/values/strings.xml").readText()
            .contains("羊跳跳纯伴生服务（请勿手工开启）"))
        val privileged = own.single { it.getAttribute("android:name").endsWith("ServicePrivileged") }
        assertEquals("android.permission.BIND_ACCESSIBILITY_SERVICE", privileged.getAttribute("android:permission"))
        assertEquals("false", privileged.getAttribute("android:exported"))
        assertEquals("false", privileged.getAttribute("android:enabled"))
        // Both standard and companion entries stay visible; only automation runs the companion.
        val standard = own.single { it.getAttribute("android:name").endsWith("SelectToSpeakService") }
        assertFalse(standard.getAttribute("android:enabled") == "false")
        assertFalse(own.any { it.getAttribute("android:name") == ".PureCompanionService" })
        assertTrue(source.contains("A11yRestore.setInternalComponentState(context, A11yRestorePolicy.COMPANION_SERVICE, true)"))
        assertFalse(source.contains("A11yRestore.setInternalComponentState(context, A11yRestorePolicy.COMPANION_SERVICE, false)"))
        val reconcile = source.substringAfter("suspend fun reconcileNow(").substringBefore("fun onConnected(")
        assertTrue(reconcile.indexOf("setInternalComponentState(context, A11yRestorePolicy.COMPANION_SERVICE, true)") in
            0 until reconcile.indexOf("if (!SkipService.canWriteSecure(context))"))
        assertTrue(reconcile.contains("val next = if (enabled) others + component.flattenToString() else others"))
        assertTrue(source.contains("instance?.disableSelf()"))
        val restore = File("src/main/java/com/sheepskip/app/A11yRestore.kt").readText()
        assertTrue(restore.contains("syncInternalComponents"))
        assertTrue(restore.contains("preparePreferredService"))
    }

    @Test fun onlyActiveAutomationRequestsCompanionAndManualStartIsRejected() {
        assertTrue(source.contains("AutomationRuntime.active"))
        assertTrue(source.contains("!A11yRestore.isExplicitOff(context)"))
        assertTrue(source.contains("if (!requested || !shouldRun(service))"))
        assertTrue(source.contains("TYPE_ACCESSIBILITY_OVERLAY"))
        assertTrue(source.contains("FLAG_NOT_TOUCHABLE"))
        assertTrue(source.contains("alpha = 0f"))
        assertFalse(source.contains("while ("))
        assertFalse(Regex("putInt\\([^\\n]*ACCESSIBILITY_ENABLED, 0").containsMatchIn(source))
        assertTrue(source.contains("c == component || c == legacy"))
        val runtime = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
        assertTrue(Regex("PureCompanionController.reconcileNow").findAll(runtime).count() >= 3)
    }

    @Test fun privilegedInputIsIndependentFromAutomationAndDoesNotReadNodes() {
        val touch = File("src/main/java/com/sheepskip/app/priv/PrivilegedTouch.kt").readText()
        assertTrue(touch.contains("android.permission.INJECT_EVENTS"))
        assertTrue(touch.contains("checkGkdActionGuard()"))
        for (operation in listOf("rootInActiveWindow", "automation.windows", "registerUiTestAutomationService",
            "dispatchGesture", "Thread.sleep", "Timer(", "WakeLock")) assertFalse(operation, touch.contains(operation))
        assertTrue(touch.contains("if (!permitted)"))
        assertTrue(touch.contains("false\n"))
        val performer = File("src/main/java/li/gkd/app/matching/action/ActionPerformer.kt").readText()
        assertTrue(performer.contains("PrivilegedTouch.tap"))
        assertTrue(performer.contains("PrivilegedTouch.swipe"))
        // Keep ordinary fallback available; this change does not pretend to remove its static capability.
        assertTrue(File("src/main/res/xml/accessibility_service_config.xml").readText()
            .contains("android:canPerformGestures=\"true\""))
        val bridge = File("src/main/java/com/sheepskip/app/priv/AutomationConnection.kt").readText()
        assertTrue(bridge.contains("raw.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES.inv()"))
    }
}
