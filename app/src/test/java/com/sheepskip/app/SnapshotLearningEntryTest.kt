package com.sheepskip.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SnapshotLearningEntryTest {
    @Test fun diagnosticsTileStopsActiveSessionHidesStandbyAndNeverRestartsWhileBusy() {
        for (active in listOf(false, true)) for (visible in listOf(false, true))
            assertEquals(DiagnosticTileAction.WAIT, diagnosticTileAction(true, active, visible))
        assertEquals(DiagnosticTileAction.STOP, diagnosticTileAction(false, true, true))
        assertEquals(DiagnosticTileAction.STOP, diagnosticTileAction(false, true, false))
        assertEquals(DiagnosticTileAction.HIDE, diagnosticTileAction(false, false, true))
        assertEquals(DiagnosticTileAction.SHOW, diagnosticTileAction(false, false, false))
        val root = File("src/main/java/com/sheepskip/app")
        val tile = root.resolve("LearningTileService.kt").readText()
        assertTrue(tile.contains("DiagnosticTileAction.STOP -> LogArchives.stop()"))
        assertTrue(tile.contains("DiagnosticTileAction.HIDE -> LogControlOverlay.dismissStandby()"))
        assertTrue(tile.contains("state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE"))
        assertTrue(tile.contains("running.stopDirectMark()"))
        val recording = tile.substringAfter("\"recording\" -> {\n                        //").substringBefore("\"diagnostics\" -> {")
            .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        assertTrue(recording.contains("cancel(\"磁贴关闭\")"))
        assertFalse(recording.contains(".show(colors)"))
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.substringAfter(".RecordingTileService").substringBefore(">").contains("android:enabled=\"false\""))
        val overlay = root.resolve("data/LogControlOverlay.kt").readText()
        val close = overlay.substringAfter("fun dismissStandby()").substringBefore("fun show(")
        assertTrue(close.contains("hide()") && close.contains("refreshLearningDelivery()") && close.contains("refreshManualDelivery()"))
        assertFalse(close.contains("LogArchives.start") || close.contains("delete"))
    }

    @Test fun snapshotLearningRequiresAccessibilityModeAndEnabledService() {
        assertEquals("本功能需要无障碍服务，请先切换至无障碍模式，再开启。",
            SnapshotLearningGate.message(automationMode = true, accessibilityAuthorized = true))
        assertEquals("本功能需要无障碍服务，请先切换至无障碍模式，再开启。",
            SnapshotLearningGate.message(automationMode = true, accessibilityAuthorized = false))
        assertEquals("检测到无障碍已关闭，请先开启羊跳跳的无障碍服务。",
            SnapshotLearningGate.message(automationMode = false, accessibilityAuthorized = false))
        assertNull(SnapshotLearningGate.message(automationMode = false, accessibilityAuthorized = true))
        val root = File("src/main/java/com/sheepskip/app")
        val page = root.resolve("ui/pages/RulesPage.kt").readText()
        val start = page.substringAfter("SettingRow(title = \"快照学习\"").substringBefore("learningAttempt++")
        val gate = start.indexOf("SnapshotLearningGate.message(")
        assertTrue(gate >= 0)
        assertTrue(gate < start.indexOf("startSnapshotLearning(c, includeImage = true)"))
        assertTrue(start.contains("AutomationRuntime.isSelected(context)") && start.contains("A11yRestore.isMainAuthorized(context)"))
        assertTrue(start.contains("Toast.makeText(context, gate"))
        assertTrue(start.contains("else snapshotGateMessage = gate"))
        val dialog = page.substringAfter("snapshotGateMessage?.let { message ->").substringBefore("deletingBatch?.let")
        assertTrue(dialog.contains("LsAlertDialog(") && dialog.contains("title = { Text(\"无障碍服务未开启\") }"))
        assertTrue(dialog.contains("text = { Text(message) }"))
        assertTrue(dialog.contains("openAccessibilitySettings(context)"))
        val service = root.resolve("SkipService.kt").readText().substringAfter("internal fun startSnapshotLearning(")
            .substringBefore("internal fun captureMarkedPage(")
        assertTrue(service.indexOf("SnapshotLearningGate.AUTOMATION_MESSAGE") < service.indexOf("learningStandbyAllowed()"))
        assertTrue(service.indexOf("SnapshotLearningGate.ACCESSIBILITY_OFF_MESSAGE") < service.indexOf("learningStandbyAllowed()"))
        val tile = root.resolve("LearningTileService.kt").readText()
            .substringAfter("when (intent.getStringExtra(\"control\"))")
            .substringAfter("\"snapshot\" ->").substringBefore("\"diagnostics\" ->")
        assertTrue(tile.indexOf("running.stopDirectMark()") < tile.indexOf("SnapshotLearningGate.message("))
        assertTrue(tile.indexOf("SnapshotLearningGate.message(") < tile.indexOf("val owner = checkNotNull(SkipService.instance)"))
        assertTrue(tile.contains("Toast.makeText(this@LearningTileActivity, gate"))
    }

    @Test fun snapshotAndRecordingEditorsKeepSubpageEnterAndBackTransitions() {
        val root = File("src/main/java/com/sheepskip/app")
        val page = root.resolve("ui/pages/RulesPage.kt").readText()
                .substringAfter("@Composable\ninternal fun RulesPage(").substringBefore("@Composable\ninternal fun RecordingDraftPage(")
        val wrapper = page.substringAfter("val recordingRoute:").substringBefore("if (learningPage) {\n        var showTutorial")
        assertTrue(wrapper.contains("AnimatedContent(") && wrapper.contains("targetState = recordingRoute"))
        assertTrue(wrapper.contains("transitionSpec = { subpageTransition(targetState != null) }"))
        assertTrue(wrapper.contains("is RecordingEditorRoute.Draft -> RecordingDraftPage("))
        assertTrue(wrapper.contains("onBack = { draftCandidate = null }"))
        assertTrue(wrapper.contains("is RecordingEditorRoute.Chain -> RecordingChainPage("))
        assertTrue(wrapper.contains("onBack = { chainCandidates = null }"))
        val snapshot = root.resolve("ui/pages/SavedLearningControls.kt").readText()
            .substringAfter("internal fun SnapshotLearningPage(").substringBefore("private fun RecordingHistoryPage(")
        assertTrue(snapshot.contains("AnimatedContent(") && snapshot.contains("targetState = view"))
        assertTrue(snapshot.contains("transitionSpec = { subpageTransition(targetState !is SnapshotView.Loading) }"))
        assertTrue(snapshot.contains("is SnapshotView.Recorded -> RecordingHistoryPage("))
        assertTrue(snapshot.contains("is SnapshotView.Picture"))
        assertTrue(snapshot.contains("SnapshotEditor(layer, isCurrent"))
    }

    @Test fun rulesLibraryEntryIsCommentedOutWithoutRemovingTheImplementation() {
        val source = File("src/main/java/com/sheepskip/app/ui/pages/RulesPage.kt").readText()
        val visible = source.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "").replace(Regex("//.*"), "")
        assertFalse(visible.contains("AddActionButton(\"规则覆盖应用\")"))
        assertTrue(source.contains("private fun RuleLibraryDialog("))
        assertTrue(source.contains("private fun AddActionButton("))
    }
}
