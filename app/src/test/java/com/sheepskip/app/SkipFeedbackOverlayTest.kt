package com.sheepskip.app

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class SkipFeedbackOverlayTest {
    private val root = File("src/main/java/com/sheepskip/app")

    @Test fun bothModesUseTheSameRendererAndCompanionDoesNotEnableServicesForFeedback() {
        val ordinary = root.resolve("SkipService.kt").readText()
        val automation = root.resolve("priv/AutomationRuntime.kt").readText()
        val companion = root.resolve("PureCompanionService.kt").readText()
        assertTrue(ordinary.contains("SkipFeedbackOverlay(this)"))
        assertTrue(ordinary.contains("skipFeedback.show(text, record)"))
        assertTrue(automation.contains("PureCompanionController.showSkipFeedback(text, record)"))
        val show = companion.substringAfter("fun showSkipFeedback(").substringBefore("private fun shouldRun(")
        assertTrue(show.contains("val service = instance ?: return false"))
        assertTrue(show.contains("!requested || !shouldRun(service)"))
        assertTrue(show.contains("SkipFeedbackOverlay(service)"))
        assertFalse(show.contains("reconcile("))
        assertFalse(show.contains("Settings.Secure.put"))
        assertFalse(show.contains("enableByUser"))
    }

    @Test fun disconnectAndScopeChangesRemoveWindowsAndInvalidateLateRetries() {
        val shared = root.resolve("SkipFeedbackOverlay.kt").readText()
        assertTrue(shared.contains("ticket != revision || !valid()"))
        assertTrue(shared.contains("revision++"))
        assertTrue(shared.contains("retry?.let(main::removeCallbacks)"))
        assertTrue(shared.contains("dismiss?.let(main::removeCallbacks)"))
        assertTrue(shared.contains("removeViewImmediate(old)"))
        assertTrue(shared.contains("TYPE_ACCESSIBILITY_OVERLAY"))
        assertTrue(shared.contains("150L"))
        assertTrue(shared.contains("2_500L"))
        val companion = root.resolve("PureCompanionService.kt").readText()
        assertTrue(companion.substringAfter("private fun releaseOverlay(").contains("skipFeedback?.close()"))
        val ordinary = root.resolve("SkipService.kt").readText()
        assertTrue(ordinary.substringAfter("override fun onUnbind(").substringBefore("override fun onDestroy(")
            .contains("skipFeedback.close()"))
    }
}
