package com.sheepskip.app.data

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class LogIntegrationContractTest {
    private fun source(path: String) = File("src/main/java/$path.kt").readText()

    @Test fun crashEvidenceIsBoundedAndOmitsMessagesEvenForNestedCauses() {
        val cause = SecurityException("private-example-value")
        cause.stackTrace = arrayOf(StackTraceElement("test.Rule", "open", "RulesPage.kt", 17))
        val error = IllegalStateException("private-context", cause)
        val trace = LastCrash.describe(error, true, "opening_规则", 456L)
        assertTrue(trace.contains("timeMs=456") && trace.contains("mainThread=true destination=opening_规则"))
        assertTrue(trace.contains("Caused by: java.lang.SecurityException"))
        assertTrue(trace.contains("RulesPage.kt:17"))
        assertFalse(trace.contains("private-"))
        val large = (1..10).fold(error) { previous, _ -> IllegalStateException(previous).apply {
            stackTrace = Array(80) { StackTraceElement("A".repeat(500), "open", "Test.kt", it) }
        } }
        assertTrue(LastCrash.describe(large, false, "startup", 1).length <= 32768)
    }

    @Test fun crashWriterEvenOnFailureDelegatesOriginalExceptionExactlyOnce() {
        for (fail in listOf(false, true)) {
            val error = IllegalStateException()
            val caller = Thread.currentThread()
            val events = mutableListOf<String>()
            val handler = LastCrash.handler(Thread.UncaughtExceptionHandler { thread, original ->
                assertSame(caller, thread)
                assertSame(error, original)
                events += "previous"
            }) { _, _ ->
                events += "save"
                if (fail) throw java.io.IOException()
            }
            handler.uncaughtException(caller, error)
            assertEquals(listOf("save", "previous"), events)
        }
    }

    @Test fun rulesPageUsesCachedNamesAndArchivesIncludeLastCrash() {
        val rules = source("com/sheepskip/app/ui/pages/RulesPage")
        // The separate, user-initiated backup importer still needs a list of known packages.
        val entry = rules.substringBefore("if (importText != null)")
        assertFalse(entry.contains("getInstalledApplications("))
        assertEquals(1, rules.split("getInstalledApplications(").size - 1)
        assertTrue(rules.substringAfter("LaunchedEffect(importText)").substringBefore("catch (e: Exception)")
            .contains("getInstalledApplications("))
        assertFalse(rules.contains("getLaunchIntentForPackage("))
        assertTrue(rules.contains("AppsListHolder.base"))
        assertTrue(source("com/sheepskip/app/data/RunLog").contains("LastCrash.read(context)"))
        val app = source("com/sheepskip/app/SkipApp")
        assertTrue(app.indexOf("LastCrash.install(this)") > app.indexOf("endsWith(\":guard\")"))
    }

    @Test fun explicitDiagnosticsReusesNativeCaptureAndDoesNotCreateAnotherEngine() {
        val archive = source("com/sheepskip/app/data/LogArchives")
        val host = source("com/sheepskip/app/engine/GkdExecutionHost")
        assertTrue(archive.contains("target.startDiagnostics(true, null, recordQueries = true, recordSystem = true)"))
        assertTrue(archive.contains("prepareDiagnosticArchive(value).writeJson"))
        assertTrue(archive.contains("RunLog.writeEntries(app, data.first, output)"))
        assertTrue(host.contains("onDiagnosticCapture ="))
        assertFalse(archive.contains("MatchCoordinator("))
        assertFalse(archive.contains("rootInActiveWindow"))
        assertFalse(archive.contains("delay("))
    }

    @Test fun loggingSwitchAndSaveLiveInsideRunGroupAndSettingsShareOneCard() {
        val about = source("com/sheepskip/app/ui/pages/AboutPage")
        val logs = about.substringAfter("SectionHeader(\"日志\")").substringBefore("// ---- 声明 ----")
        assertEquals(1, Regex(Regex.escape("LSCard {")).findAll(logs).count())
        assertTrue(logs.indexOf("title = \"诊断日志\"") < logs.indexOf("LSHorizontalDivider()"))
        assertTrue(logs.indexOf("LSHorizontalDivider()") < logs.indexOf("title = \"更新日志\""))
        assertTrue(logs.contains("subtitle = \"遇到使用问题或规则不生效可日志反馈\""))
        assertFalse(logs.contains("LSSwitch"))
        assertFalse(about.contains("settings.runLogEnabled ="))
        val page = source("com/sheepskip/app/ui/pages/DiagnosticsPage")
        val run = page.substringAfter("SectionHeader(\"运行日志\"").substringBefore("SectionHeader(\"本地历史\"")
        assertTrue(run.contains("settings.runLogEnabled = it"))
        assertTrue(run.contains("title = \"保存日志\""))
        assertTrue(run.contains("LogArchives.saveRun(context)"))
    }

    @Test fun diagnosticStartShowsOverlayAndTapStopsWithoutSeparateStartOrSaveControls() {
        val archive = source("com/sheepskip/app/data/LogArchives")
        val start = archive.substringAfter("fun start(").substringBefore("fun stop()")
        assertTrue(start.indexOf("target.startDiagnostics(") < start.indexOf("LogControlOverlay.show(colors, app)"))
        assertTrue(start.contains("target.stopDiagnostics(value.id)"))
        val overlay = source("com/sheepskip/app/data/LogControlOverlay")
        assertTrue(overlay.contains("else LogArchives.stop()"))
        assertTrue(overlay.contains("LogArchives.start(colors, owner.applicationContext)"))
        assertTrue(overlay.contains("standby"))
        assertTrue(overlay.contains("else if (control.isEnabled) control.performClick()"))
        assertTrue(overlay.contains("scaledTouchSlop"))
        assertTrue(overlay.contains("LogArchives.start(colors, owner.applicationContext)"))
        assertFalse(overlay.contains("LogArchives.saveRun("))
    }

    @Test fun manualControlsPreferAccessibilityAndRetryOnlyAfterGrant() {
        val helper = source("com/sheepskip/app/ManualOverlay")
        val attach = helper.substringAfter("fun attach(").substringBefore("fun request(")
        assertTrue(attach.contains("owner is AccessibilityService"))
        assertTrue(attach.indexOf("wm.addView(view, params)") in 0 until attach.indexOf("throw PermissionNeeded()"))
        assertTrue(attach.indexOf("TYPE_APPLICATION_OVERLAY") > attach.indexOf("throw PermissionNeeded()"))
        val resume = helper.substringAfter("private fun resumeControl()")
        assertTrue(resume.contains("if (!ManualOverlay.allowed(this)) return"))
        assertTrue(resume.contains("requestPermission = false"))
        assertTrue(resume.contains("standby = true"))
        assertTrue(source("com/sheepskip/app/ai/DirectMarkOverlay").contains("ManualOverlay.attach(service"))
        assertTrue(source("com/sheepskip/app/data/LogControlOverlay").contains("ManualOverlay.attach(owner"))
        assertFalse(source("com/sheepskip/app/SkipFeedbackOverlay").contains("ManualOverlay"))
    }

    @Test fun singleToggleAndAllIndexedApps() {
        val page = source("com/sheepskip/app/ui/pages/DiagnosticsPage")
        val card = page.substringAfter("SectionHeader(\"详细诊断\")").substringBefore("SectionHeader(\"运行日志\"")
        assertEquals(1, card.split("IconButton(").size - 1)
        assertTrue(card.contains("点击开始录制") && card.contains("if (status.active) Icons.Filled.Stop else Icons.Filled.PlayArrow"))
        assertTrue(page.contains("Icons.Outlined.Info") && page.contains("LogArchives.runSave.collectAsState()"))
        assertTrue(page.contains("ArchiveIcons(archive.apps") && page.contains("ArchiveIcons(archive.extraApps"))
        assertFalse(page.contains("archive.apps.firstOrNull()"))
    }

    @Test fun rollingLogHasNoTimerAndOperationReadStaysBounded() {
        val buffer = source("com/sheepskip/app/data/RollingLogBuffer")
        val host = source("com/sheepskip/app/engine/GkdExecutionHost")
        assertTrue(buffer.contains("300_000L"))
        assertFalse(buffer.contains("postDelayed"))
        assertFalse(buffer.contains("launch"))
        val operation = host.substringAfter("fun operation(event:").substringBefore("private suspend fun consumeEvent(")
        assertTrue(operation.contains("operationSlot.compareAndSet(false, true)"))
        assertTrue(operation.contains("reader.read(timeoutMillis = 100"))
        assertFalse(operation.contains("readRoot("))
        val collect = source("com/sheepskip/app/data/UserOperationCapture")
        assertTrue(collect.contains("node.isPassword || node.isEditable"))
        assertFalse(collect.contains("event.text".let { "$it." }))
        assertFalse(collect.contains("getChild("))
    }

    @Test fun diagnosticPageUsesSharedNavigationAndDetachedFiles() {
        val main = source("com/sheepskip/app/MainActivity")
        val page = source("com/sheepskip/app/ui/pages/DiagnosticsPage")
        val files = File("src/main/res/xml/file_paths.xml").readText()
        assertTrue(main.contains("!showDiagnostics"))
        assertTrue(page.contains("SubpageHeader(\"诊断日志\""))
        assertTrue(page.contains("运行日志默认留存最近5分钟的规则执行事件；诊断日志可记录更详尽的匹配过程事件，方便定位问题。"))
        assertTrue(page.contains("TinyBadge"))
        assertTrue(page.contains("AppIcon"))
        assertTrue(page.contains("LogArchives.start(c, context)"))
        assertTrue(source("com/sheepskip/app/data/LogArchives").contains("LogControlOverlay.show(colors, app)"))
        assertFalse(page.contains("显示悬浮控制"))
        assertTrue(files.contains("path=\"log-archives/\""))
        val overlay = source("com/sheepskip/app/data/LogControlOverlay")
        assertTrue(overlay.contains("TYPE_ACCESSIBILITY_OVERLAY"))
        assertTrue(overlay.contains("ACTION_SCREEN_OFF"))
        assertFalse(overlay.contains("startService("))
    }
}
