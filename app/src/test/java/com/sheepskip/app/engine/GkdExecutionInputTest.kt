package com.sheepskip.app.engine

import kotlinx.coroutines.async
import li.gkd.app.matching.input.ForegroundIdentity
import li.gkd.app.matching.input.MatchEventKey
import li.gkd.app.matching.input.MatchEventKind
import li.gkd.app.matching.input.MatchEventQueue
import li.gkd.app.matching.input.MatchTimingPolicy
import org.junit.Assert.*
import org.junit.Test

/** Tests the admission object used by GkdExecutionHost, not a second simulated state machine. */
class GkdExecutionInputTest {
    private val policy = MatchTimingPolicy()

    @Test fun windowObservationKeepsQueryOwnershipWhileClosingActionAdmission() {
        var invalidations = 0
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Article"), { 10000L }) { invalidations++ }
        input.windowState(10, "app", "app.Article", 100, policy)
        val page = input.page
        val state = input.latestState
        val boundary = input.confirmationBoundary
        val before = invalidations
        val observation = input.beginWindowObservation()
        assertTrue(input.windowObservationPending)
        assertSame(page, input.page)
        assertSame(state, input.latestState)
        assertSame(boundary, input.confirmationBoundary)
        assertEquals(before, invalidations)
        assertTrue(input.finishWindowObservation(observation))
        assertFalse(input.windowObservationPending)
        assertSame(page, input.page)
        assertSame(state, input.latestState)
        assertEquals(before, invalidations)
    }

    @Test fun metadataProofRequiresUniqueActiveFocusedAppAndNoIntersectingHigherLayer() {
        val target = GkdObservedWindow(10, true, true, true, 4, GlobalSplashPolicy.Box(300, 200, 900, 1100))
        val background = GkdObservedWindow(20, true, false, false, 1, target.bounds)
        fun safe(vararg windows: GkdObservedWindow) = GkdObservedWindow.preservesForeground(10, 20, windows.toList())
        assertTrue(safe(target, background))
        assertFalse("an unknown missing window is not evidence of removal", safe(target))
        assertTrue("only explicit removal allows absence",
            GkdObservedWindow.preservesForeground(10, 20, listOf(target), removedOnly = true))
        assertTrue(safe(target, background.copy(layer = 5, bounds = GlobalSplashPolicy.Box(0, 0, 200, 100))))
        assertFalse("a missing primary-display changed window must not be inferred from another display",
            safe(target, background.copy(active = true, focused = true, primaryDisplay = false)))
        assertFalse(safe())
        assertFalse(safe(target.copy(application = false)))
        assertFalse(safe(target.copy(active = false)))
        assertFalse(safe(target.copy(focused = false)))
        assertFalse(safe(target, background.copy(active = true)))
        assertFalse(safe(target, background.copy(focused = true)))
        assertFalse(safe(target, background.copy(layer = 5)))
        assertFalse("equal layers do not prove harmless ordering", safe(target, background.copy(layer = 4)))
        assertFalse(safe(target, background.copy(layer = 5, bounds = GlobalSplashPolicy.Box(0, 0, 0, 0))))
        assertFalse(safe(target, target))
        assertFalse(safe(target, background.copy(id = -1)))
        assertFalse(GkdObservedWindow.preservesForeground(10, 10, listOf(target)))
        assertFalse(GkdObservedWindow.preservesForeground(10, -1, listOf(target)))
    }

    @Test fun windowEvidenceUsesActualGeometryNotFixedDimensionsOrPackageNames() {
        for ((width, height) in listOf(320 to 480, 480 to 320, 1200 to 2400, 2800 to 1800)) {
            val box = GlobalSplashPolicy.Box(173, 229, 173 + width, 229 + height)
            val target = GkdObservedWindow(10, true, true, true, 2, box)
            val background = GkdObservedWindow(20, true, false, false, 1, box)
            assertTrue(GkdObservedWindow.preservesForeground(10, 20, listOf(target, background)))
            val overlay = GkdObservedWindow(20, false, false, false, 3, box)
            assertFalse("unfocused overlays still need confirmation",
                GkdObservedWindow.preservesForeground(10, 20, listOf(target, overlay)))
        }
    }

    @Test fun inFlightRootCannotReplaceWindowOrReleaseObservationGate() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Article"), { 10000L }) {}
        input.windowState(10, "app", "app.Article", 100, policy)
        val oldPage = input.page
        val observation = input.beginWindowObservation()
        assertFalse("a pre-signal root must not establish a new same-app window",
            input.acceptRoot(oldPage, 11, "app", policy))
        assertSame(oldPage, input.page)
        assertTrue(input.windowObservationPending)
        assertTrue(input.isCurrentWindow(10, "app"))
        assertFalse(input.isCurrentWindow(11, "app"))
        assertFalse("even a same-window root is not proof that the observation finished",
            input.acceptRoot(oldPage, 10, "app", policy))
        assertTrue(input.windowObservationPending)
        assertTrue(input.finishWindowObservation(observation))
        assertTrue(input.acceptRoot(oldPage, 10, "app", policy))
    }

    @Test fun blockedSystemRootCannotReplaceWindowDuringObservation() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Article"), { 10000L }) {}
        input.windowState(10, "app", "app.Article", 100, policy)
        input.windowState(20, "com.android.systemui", null, 200, policy)
        input.windowState(10, "app", "app.Article", 300, policy)
        val page = input.page
        val observation = input.beginWindowObservation()
        assertFalse(input.acceptBlockedSystemUi(page, 20, policy))
        assertSame(page, input.page)
        assertTrue(input.isCurrentWindow(10, "app"))
        assertTrue(input.windowObservationPending)
        assertTrue(input.finishWindowObservation(observation))
    }

    @Test fun preObservationRootStaysStaleAfterHarmlessProofWithoutCancellingTheQueryPage() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Article"), { 10000L }) {}
        input.windowState(10, "app", "app.Article", 100, policy)
        input.windowState(20, "com.android.systemui", null, 200, policy)
        input.windowState(10, "app", "app.Article", 300, policy)
        val page = input.page
        val preSignalEvidence = input.rootEvidence
        val observation = input.beginWindowObservation()
        assertFalse(input.isRootEvidenceCurrent(page, preSignalEvidence))
        assertTrue(input.finishWindowObservation(observation))
        assertSame("harmless proof preserves the running query", page, input.page)
        assertFalse(input.isRootEvidenceCurrent(page, preSignalEvidence))
        assertFalse(input.acceptRoot(page, 11, "app", policy, expectedEvidence = preSignalEvidence))
        assertFalse(input.acceptBlockedSystemUi(page, 20, policy, expectedEvidence = preSignalEvidence))
        assertTrue(input.isCurrentWindow(10, "app"))
        assertTrue(input.isRootEvidenceCurrent(page, input.rootEvidence))
        assertTrue(input.acceptRoot(page, 10, "app", policy, expectedEvidence = input.rootEvidence))
    }

    @Test fun rejectedObservationReplaysFirstWindowStateBeforeTheNextSignalWithoutGuessingActivity() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Article"), { 10000L }) {}
        input.windowState(10, "app", "app.Article", 100, policy)
        val oldPage = input.page
        val first = GkdWindowSignal(20, "launcher", null, 200, state = true)
        val observation = input.beginWindowObservation(first)
        assertTrue(input.rejectWindowObservation(policy))
        assertFalse(input.windowObservationPending)
        assertNotSame(oldPage, input.page)
        assertTrue(input.isCurrentWindow(20, "launcher"))
        assertEquals("launcher", input.knownWindowApp(20))
        assertNull("do not invent a launcher Activity", input.snapshotActivity("launcher", 20))
        assertTrue(input.isStale(199))
        assertFalse(input.finishWindowObservation(observation))
        input.windowState(10, "app", "app.Article", 300, policy)
        assertTrue(input.acceptRoot(input.page, 10, "app", policy))
        assertFalse("null Activity retains the existing native reentry boundary", input.takeAppReentry())
    }

    @Test fun missingChangedWindowIsOnlyAllowedForExplicitRemoval() {
        val target = GkdObservedWindow(10, true, true, true, 4, GlobalSplashPolicy.Box(0, 0, 900, 1200))
        for (signal in listOf(
            GkdWindowSignal(20, "other", null, 200, state = true),
            GkdWindowSignal(20, null, null, 200, state = false),
            GkdWindowSignal(20, null, null, 200, state = false, removedOnly = true))) {
            assertEquals(signal.toString(), signal.removedOnly,
                GkdObservedWindow.preservesForeground(10, signal.windowId, listOf(target), signal.removedOnly))
        }
    }

    @Test fun lateWindowProofCannotReleaseANewerObservationOrPausedPage() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10000L }) {}
        input.windowState(10, "app", "app.Home", 100, policy)
        val oldPage = input.page
        val old = input.beginWindowObservation()
        input.windowEvidenceChanged()
        assertNotSame(oldPage, input.page)
        val fresh = input.beginWindowObservation()
        assertFalse(input.finishWindowObservation(old))
        assertTrue(input.windowObservationPending)
        assertTrue(input.isWindowObservationCurrent(fresh))
        input.pause(retainWindows = true)
        assertFalse(input.finishWindowObservation(fresh))
        assertFalse(input.windowObservationPending)
    }

    @Test fun realActivityTransitionDuringWindowObservationStillInvalidatesOldActionsAndPreservesReentry() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Article"), { 10000L }) {}
        input.windowState(10, "app", "app.Article", 100, policy)
        val page = input.page
        val observation = input.beginWindowObservation()
        input.windowState(20, "launcher", "launcher.Home", 200, policy)
        input.windowState(10, "app", "app.Article", 300, policy)
        assertNotSame(page, input.page)
        assertFalse(input.finishWindowObservation(observation))
        assertFalse(input.acceptSource(page, observation.state, 100, 10, "app", policy))
        assertTrue(input.acceptSource(input.page, input.latestState, 300, 10, "app", policy))
        assertTrue(input.takeAppReentry())
        assertFalse(input.takeAppReentry())
    }

    @Test fun unresolvedWindowEvidenceCannotDispatchUntilTheOriginalPageIsReconfirmed() = kotlinx.coroutines.runBlocking {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Article"), { 10000L }) {}
        input.windowState(10, "app", "app.Article", 100, policy)
        val page = input.page
        val ticket = input.beginWindowObservation()
        val finished = kotlinx.coroutines.CompletableDeferred<Unit>()
        var actions = 0
        val pending = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            finished.await()
            if (input.page === page && !input.windowObservationPending) actions++
        }
        assertEquals(0, actions)
        input.finishWindowObservation(ticket)
        finished.complete(Unit)
        pending.await()
        assertEquals(1, actions)
        val second = input.beginWindowObservation()
        input.windowEvidenceChanged()
        assertFalse(input.finishWindowObservation(second))
        assertNotSame(page, input.page)
    }

    @Test fun productionWindowObservationIsBoundedMetadataOnlyAndAllActionGuardsCheckIt() {
        val host = java.io.File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        val observation = host.substringAfter("private fun observeWindowSignal(").substringBefore("/** Called on the engine reception")
        assertTrue(observation.contains("windowObservationJob?.isCompleted == false"))
        assertTrue(observation.contains("signal.state && signal.activity != null"))
        assertTrue(observation.contains("reader.read(coordinator.policy.value.rootWaitMillis, name = \"WindowEvidence\""))
        assertTrue(observation.contains("before == after"))
        assertTrue(observation.contains("input.beginWindowObservation(signal)"))
        assertTrue(observation.contains("input.rejectWindowObservation(coordinator.policy.value)"))
        val notAllowed = observation.substringAfter("if (closed || !allowed()) {").substringBefore("if (harmless)")
        assertTrue(notAllowed.contains("rejectWindowObservation"))
        assertFalse(notAllowed.contains("requestRoot("))
        assertFalse(notAllowed.contains("confirmForeground("))
        val events = host.substringAfter("fun event(event:").substringBefore("private val operationSlot")
        assertTrue(events.contains("event.windowChanges == AccessibilityEvent.WINDOWS_CHANGE_REMOVED"))
        val rootRead = host.substringAfter("private fun requestRoot(").substringBefore("private fun queryRootNode(")
        assertTrue(rootRead.contains("rootRequestEvidence === rootEvidence"))
        assertTrue(rootRead.contains("expectedEvidence = rootEvidence"))
        val query = host.substringAfter("private suspend fun query(").substringBefore("override suspend fun perform(")
        assertTrue(query.contains("input.isRootEvidenceCurrent(start.page, rootEvidence)"))
        assertFalse(observation.contains("while ("))
        val metadata = host.substringAfter("private fun readWindowMetadata()").substringBefore("private fun observeWindowSignal(")
        assertFalse(metadata.contains(".root"))
        assertFalse(metadata.contains("getChild"))
        assertTrue(metadata.contains("windows.forEach { it.recycle() }"))
        val perform = host.substringAfter("override suspend fun perform(").substringBefore("// Article follow-up")
        assertTrue(perform.indexOf("observation?.join()") < perform.indexOf("val current = synchronized(lock)"))
        assertTrue(perform.contains("!input.windowObservationPending"))
        val guard = host.substringAfter("return withContext(GkdActionGuard {").substringBefore("} + actionContext")
        assertTrue(guard.contains("!input.windowObservationPending"))
    }

    @Test fun recordingAcceptsOnlySingleClickEventsInOrder() {
        // Touch start / scroll / end, click, window, long press, selection, click,
        // windows / content, click, combined mask and empty event.
        val events = listOf(1048576, 4096, 2097152, 1, 32, 2, 4, 1, 4194304, 2048, 1, 3, 0)
        assertEquals(listOf(3, 7, 10), events.indices.filter { isRecordingClick(events[it]) })
    }

    @Test fun lateRecordingPageMustBelongToTheOriginalAppAndWindow() {
        val initial = RecordingTarget("com.tencent.mm", 42, pageReady = false)
        val ready = initial.copy(pageReady = true)
        assertEquals("com.tencent.mm", ready.requireReady(initial))
        assertEquals("com.tencent.mm", ready.requireReady())
        fun rejection(next: RecordingTarget) =
            (runCatching { next.requireReady(initial) }.exceptionOrNull() as RecordingUnavailable).reason
        assertEquals("missing_activity", rejection(initial))
        assertEquals("window_changed", rejection(ready.copy(windowId = 41)))
        assertEquals("window_changed", rejection(ready.copy(pkg = "other.app")))
    }

    @Test fun standbyAcceptsAnUnambiguousAppButNeverAWindowBehindSystemUi() {
        val active = RecordingWindow(29589, application = true, focused = false, active = true)
        val overlay = RecordingWindow(29595, application = false, focused = false, active = false)
        val behind = RecordingWindow(29250, application = true, focused = false, active = false)
        assertEquals(active, RecordingWindow.select(listOf(overlay, active, behind)))
        val focused = active.copy(focused = true, active = false)
        assertEquals(focused, RecordingWindow.select(listOf(overlay, focused)))
        assertEquals(active.copy(focused = true), RecordingWindow.select(listOf(active.copy(focused = true))))
        assertNull(RecordingWindow.select(emptyList()))
        assertNull(RecordingWindow.select(listOf(overlay, behind)))
        assertNull(RecordingWindow.select(listOf(overlay.copy(focused = true), active)))
        assertNull(RecordingWindow.select(listOf(overlay.copy(active = true), behind)))
        assertNull(RecordingWindow.select(listOf(active, behind.copy(focused = true))))
        assertNull(RecordingWindow.select(listOf(active.copy(id = -1))))
    }

    @Test fun lateSnapshotUsesExactWindowMetadataAfterNotificationWithoutResumingMatching() {
        var time=10000L
        val input=GkdExecutionInput(ForegroundIdentity("app","app.Video"),{time}) {}
        input.windowState(10,"app","app.Video",100,policy)
        input.windowState(20,"app",null,110,policy)
        assertEquals("app.Video", input.snapshotActivity("app",20))
        input.windowState(30,"com.android.systemui",null,120,policy)
        input.pause(retainWindows=true)
        assertEquals("app.Video", input.snapshotActivity("app",20))
        assertNull(input.snapshotActivity("other.app",20))
        assertNull(input.snapshotActivity("app",99))
        input.windowState(20,"app","app.Other",130,policy)
        assertEquals("app.Other",input.snapshotActivity("app",20))
        time+=120001L
        assertNull(input.snapshotActivity("app",20))
        input.pause()
        assertNull(input.snapshotActivity("app",20))
    }

    @Test fun ownOverlayEventsAreFilteredButVisibleActivityInvalidatesTheExternalPage() {
        val own = "com.sheepskip.app"
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10_000L }) {}
        input.windowState(10, "app", "app.Home", 100, policy)
        val oldPage = input.page
        val oldState = input.latestState
        val visibility = com.sheepskip.app.data.StartedActivityVisibility()
        fun ownEvent(kind: MatchEventKind, source: Long): Boolean = input.inputs.acceptAccessibility(
            MatchEventKey(kind, own, if (kind == MatchEventKind.Content) "TextView" else "$own.MainActivity"),
            true, own, visibility.isVisible, "ime", "app", 10_000, 10_000,
            true, 0, 0, true, policy, source)
        assertFalse(ownEvent(MatchEventKind.WindowState, 200)) // feedback/overlay, app is not started
        assertSame(oldPage, input.page)
        assertTrue(input.acceptSource(oldPage, oldState, 201, 10, "app", policy))
        val activity = Any()
        visibility.started(activity)
        assertTrue(ownEvent(MatchEventKind.WindowState, 300))
        input.windowState(20, own, "$own.MainActivity", 300, policy)
        assertNotSame(oldPage, input.page)
        assertFalse(input.acceptSource(oldPage, oldState, 301, 10, "app", policy))
        assertEquals(own, input.foreground.pending?.appId)
        assertFalse(ownEvent(MatchEventKind.Content, 310))
        visibility.stopped(activity)
        assertFalse(ownEvent(MatchEventKind.WindowState, 400))
        input.windowState(10, "app", "app.Home", 500, policy)
        assertTrue(input.acceptRoot(input.page, 10, "app", policy))
        assertEquals("app", input.foreground.confirmed.appId)
    }

    @Test fun activityVisibilitySurvivesPauseAndOverlappingActivityReplacement() {
        val visibility = com.sheepskip.app.data.StartedActivityVisibility()
        val old = Any()
        val replacement = Any()
        assertFalse(visibility.isVisible)
        visibility.started(old)
        visibility.started(old)
        visibility.started(replacement)
        visibility.stopped(old)
        visibility.stopped(old)
        assertTrue(visibility.isVisible)
        visibility.stopped(replacement)
        assertFalse(visibility.isVisible)
        val activity = java.io.File("src/main/java/com/sheepskip/app/MainActivity.kt").readText()
        val start = activity.substringAfter("override fun onStart()").substringBefore("override fun onStop()")
        val stop = activity.substringAfter("override fun onStop()").substringBefore("override fun onPause()")
        assertTrue(start.contains("mainActivityVisibility.started(this)"))
        assertTrue(stop.contains("mainActivityVisibility.stopped(this)"))
        val host = java.io.File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        val events = host.substringAfter("fun event(event:").substringBefore("private val operationSlot")
        assertFalse(events.contains("if (pkg == service.packageName)"))
        assertTrue(events.contains("service.packageName, ownActivityVisible(), selectedInputMethod()"))
    }

    @Test fun nativeDiagnosticSessionRecordsTheActualAdmissionStream() {
        val diagnostics = li.gkd.app.matching.diagnostics.MatchDiagnostics()
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10_000L }, diagnostics) {}
        val session = diagnostics.start(policy, recordSystem = true)
        input.windowState(10, "app", "app.Home", 100, policy)
        val capture = diagnostics.export(session.id)
        assertTrue(capture.events.any { it.input != null })
        assertNotNull(capture.session.inputCheckpoint)
        diagnostics.stop(session.id)
    }

    @Test fun newWindowInSameActivityInvalidatesOldPageAndSource() {
        var invalidations = 0
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10_000L }) { invalidations++ }
        input.windowState(10, "app", "app.Home", 100, policy)
        val page = input.page
        val state = input.latestState
        assertTrue(input.acceptSource(page, state, 100, 10, "app", policy))
        input.windowState(11, "app", null, 200, policy)
        assertNotSame(page, input.page)
        assertFalse(input.acceptSource(page, state, 100, 10, "app", policy))
        assertTrue(input.acceptSource(input.page, input.latestState, 200, 11, "app", policy))
        assertEquals("app.Home", input.foreground.confirmed.activityId)
        assertTrue(invalidations >= 2)
    }

    @Test fun sameWindowNewActivityDoesNotAcceptOlderSourceWithSamePackage() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10_000L }) {}
        input.windowState(10, "app", "app.Home", 100, policy)
        val page = input.page
        val state = input.latestState
        input.windowState(10, "app", "app.Search", 200, policy)
        assertFalse(input.acceptSource(page, state, 100, 10, "app", policy))
        assertTrue(input.isStale(199))
        assertFalse(input.isStale(200))
        assertTrue(input.acceptSource(input.page, input.latestState, 200, 10, "app", policy))
        assertEquals("app.Search", input.foreground.confirmed.activityId)
    }

    @Test fun unassociatedSourceCannotSelectNewWindowButRootCan() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10_000L }) {}
        input.windowState(10, "app", "app.Home", 100, policy)
        val page = input.page
        assertFalse(input.acceptSource(page, input.latestState, 101, 11, "app", policy))
        assertTrue(input.isCurrentWindow(10, "app"))
        assertTrue(input.acceptRoot(page, 11, "app", policy))
        assertNotSame(page, input.page)
        assertTrue(input.isCurrentWindow(11, "app"))
        assertFalse(input.isCurrentWindow(10, "app"))
    }

    @Test fun pendingOtherAppRejectsLatePreviousWindowNodes() {
        val input = GkdExecutionInput(ForegroundIdentity("app.a", "app.a.Home"), { 10_000L }) {}
        input.windowState(10, "app.a", "app.a.Home", 100, policy)
        input.windowState(20, "app.b", "app.b.Home", 200, policy)
        assertEquals("app.b", input.foreground.pending?.appId)
        assertFalse(input.acceptSource(input.page, input.latestState, 201, 10, "app.a", policy))
        assertTrue(input.acceptRoot(input.page, 20, "app.b", policy))
        assertNull(input.foreground.pending)
        assertEquals("app.b", input.foreground.confirmed.appId)
    }

    @Test fun rapidAppReturnRequiresNewNodesAndReportsReentry() {
        val input = GkdExecutionInput(ForegroundIdentity("app.a", "app.a.Home"), { 10_000L }) {}
        input.windowState(10, "app.a", "app.a.Home", 100, policy)
        val oldPage = input.page
        input.windowState(20, "app.b", "app.b.Home", 200, policy)
        input.windowState(10, "app.a", "app.a.Home", 300, policy)
        assertNotSame(oldPage, input.page)
        assertNotNull(input.foreground.pending)
        assertTrue(input.acceptSource(input.page, input.latestState, 300, 10, "app.a", policy))
        assertTrue(input.takeAppReentry())
        assertFalse(input.takeAppReentry())
        assertNull(input.foreground.pending)
        assertEquals("app.a", input.foreground.confirmed.appId)
    }

    @Test fun pauseRejectsInflightRootAndReleasesWindowIdentity() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10_000L }) {}
        input.windowState(10, "app", "app.Home", 100, policy)
        val page = input.page
        input.pause()
        assertFalse(input.isCurrentWindow(10, "app"))
        assertFalse(input.acceptRoot(page, 10, "app", policy))
        assertFalse(input.acceptSource(page, input.latestState, 100, 10, "app", policy))
    }

    @Test fun sourceTimestampOrderingAndContentMergingUseNativeInputReducer() {
        var time = 10_000L
        val input = GkdExecutionInput(ForegroundIdentity("app"), { time }) {}
        fun accept(kind: MatchEventKind, source: Long) = input.inputs.acceptAccessibility(
            MatchEventKey(kind, "app", "View"), true, "own", false, "ime", "app", 10_000, 10_000,
            true, 0, 0, true, policy, source)
        assertTrue(accept(MatchEventKind.Content, 1000))
        time += 10
        assertFalse(accept(MatchEventKind.Content, 1010))
        // A delayed state event can still supersede Activity identity after newer content.
        assertTrue(accept(MatchEventKind.WindowState, 900))
        assertFalse(accept(MatchEventKind.WindowState, 899))
        time += 200
        assertFalse(accept(MatchEventKind.Content, 999))
        time += 200
        assertTrue(accept(MatchEventKind.Content, 1200))
    }

    @Test fun recordingCannotSelectAnUnconfirmedOrStaleWindow() {
        val input = GkdExecutionInput(ForegroundIdentity("launcher", "launcher.Home"), { 10_000L }) {}
        input.windowState(1, "launcher", "launcher.Home", 100, policy)
        assertEquals("launcher", input.capturePackage(1))
        assertNull(input.capturePackage(2))
        input.windowState(2, "example", "example.Splash", 200, policy)
        assertNull(input.capturePackage(1))
        assertNull(input.capturePackage(2))
        assertTrue(input.acceptRoot(input.page, 2, "example", policy))
        assertEquals("example", input.capturePackage(2))
        assertNull(input.capturePackage(1))
        input.pause()
        assertNull(input.capturePackage(2))
    }

    @Test fun recordingActivityRequiresConfirmedPackageAndExactWindow() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10_000L }) {}
        input.windowState(10, "app", "app.Home", 100, policy)
        assertEquals("app.Home", input.captureActivity("app", 10))
        assertNull(input.captureActivity("app", 11))
        assertNull(input.captureActivity("another", 10))
        input.windowState(20, "another", "another.Home", 200, policy)
        assertNull(input.captureActivity("app", 10))
        input.pause()
        assertNull(input.captureActivity("another", 20))
    }

    @Test fun pausedSameAppRootResumesWithoutInventingReentry() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10_000L }) {}
        input.windowState(10, "app", "app.Home", 100, policy)
        val old = input.page
        input.pause()
        assertTrue(input.acceptRoot(input.page, 10, "app", policy))
        assertNotSame(old, input.page)
        assertEquals("app.Home", input.captureActivity("app", 10))
        assertFalse(input.takeAppReentry())
    }

    @Test fun blockedSystemUiRootPreventsUnderlyingAppSourceAndRestoresKnownWindow() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10_000L }) {}
        input.windowState(10, "app", "app.Home", 100, policy)
        input.windowState(20, "com.android.systemui", null, 200, policy)
        assertTrue(input.acceptRoot(input.page, 20, "com.android.systemui", policy))
        assertEquals("com.android.systemui", input.foreground.confirmed.appId)
        assertNull(input.captureActivity("app", 10))
        assertFalse(input.acceptSource(input.page, input.latestState, 201, 10, "app", policy))
        // No app Activity event is required to close the shade: the existing window has identity.
        assertTrue(input.acceptRoot(input.page, 10, "app", policy))
        assertEquals("app.Home", input.captureActivity("app", 10))
    }

    @Test fun screenPauseRetainsWindowEvidenceButRejectsPrePauseNodes() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10_000L }) {}
        input.windowState(10, "app", "app.Home", 100, policy)
        val oldPage = input.page
        val oldState = input.latestState
        input.pause(retainWindows = true)
        assertFalse(input.acceptSource(oldPage, oldState, 100, 10, "app", policy))
        assertFalse(input.acceptRoot(oldPage, 10, "app", policy))
        assertTrue(input.acceptRoot(input.page, 10, "app", policy))
        assertEquals("app.Home", input.captureActivity("app", 10))
        assertFalse(input.takeAppReentry())
    }

    @Test fun unreadableSystemUiCanOnlyBeConfirmedByKnownActiveWindowMetadata() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10000 }) {}
        input.windowState(10, "app", "app.Home", 100, policy)
        input.windowState(20, "com.android.systemui", null, 200, policy)
        val page = input.page
        assertFalse(input.acceptBlockedSystemUi(page, 21, policy))
        assertFalse(input.acceptBlockedSystemUi(page, 10, policy))
        assertTrue(input.acceptBlockedSystemUi(page, 20, policy))
        assertEquals("com.android.systemui", input.foreground.confirmed.appId)
        assertFalse(input.acceptSource(input.page, input.latestState, 201, 10, "app", policy))
        assertTrue(input.acceptRoot(input.page, 10, "app", policy))
        assertEquals("app.Home", input.captureActivity("app", 10))
    }

    @Test fun staleSystemUiActiveWindowCannotOverrideNewAppTransition() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10000 }) {}
        input.windowState(20, "com.android.systemui", null, 100, policy)
        val page = input.page
        input.windowState(30, "next", "next.Home", 200, policy)
        assertFalse(input.acceptBlockedSystemUi(page, 20, policy))
        assertFalse(input.acceptBlockedSystemUi(input.page, 20, policy))
        assertEquals("next", input.foreground.pending?.appId)
    }

    @Test fun nodeReadsNeverRenewTheExternalConfirmationBudget() {
        var time = 10000L
        val input = GkdExecutionInput(now = { time }) {}
        val boundary = input.confirmationBoundary
        assertFalse(input.acceptRoot(input.page, 10, "app", policy))
        assertSame(boundary, input.confirmationBoundary)
        time += policy.foregroundRetryMillis
        assertTrue(input.acceptRoot(input.page, 10, "app", policy))
        assertSame(boundary, input.confirmationBoundary)
        input.pause(retainWindows = true)
        assertNotSame(boundary, input.confirmationBoundary)
    }

    @Test fun activeAppDialogDiscardsLateLauncherWithoutWaitingThreeSeconds() {
        var time = 10_000L
        val app = "com.tencent.wework"
        val activity = "$app.msg.controller.ExternalGroupMessageListActivity"
        val launcher = "com.android.launcher"
        val input = GkdExecutionInput(ForegroundIdentity(app, activity), { time }) {}
        input.windowState(9442, app, activity, 100, policy)
        assertTrue(input.acceptRoot(input.page, 9442, app, policy))
        time += 100
        input.windowState(3, launcher, "$launcher.Launcher", 200, policy)
        assertEquals(launcher, input.foreground.pending?.appId)
        time += 100
        // As in the log, the new popup root arrives before its window-state callback.
        assertFalse(input.acceptRoot(input.page, 9467, app, policy))
        input.windowState(9467, app, null, 300, policy)
        val boundary = input.confirmationBoundary
        assertTrue(input.acceptRoot(input.page, 9467, app, policy,
            activeWindowId = 9467, launcherAppId = launcher))
        assertNull(input.foreground.pending)
        assertEquals(ForegroundIdentity(app, activity), input.foreground.confirmed)
        assertTrue(input.isCurrentWindow(9467, app))
        assertFalse(input.takeAppReentry())
        assertSame(boundary, input.confirmationBoundary)
        assertTrue(time - 10_100L < policy.foregroundWaitMillis)
    }

    private fun lateLauncherInput(): GkdExecutionInput =
        GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10_000L }) {}.apply {
            windowState(10, "app", "app.Home", 100, policy)
            windowState(3, "launcher", "launcher.Home", 200, policy)
            windowState(11, "app", null, 300, policy)
        }

    @Test fun unprovenRootOrSourceCannotClearTheLauncherConflict() {
        for (id in listOf<Int?>(null, -1, 10, 12)) {
            val input = lateLauncherInput()
            assertFalse(input.acceptRoot(input.page, 11, "app", policy,
                activeWindowId = id, launcherAppId = "launcher"))
            assertEquals("launcher", input.foreground.pending?.appId)
            assertFalse(input.acceptSource(input.page, input.latestState, 301, 11, "app", policy))
        }
    }

    @Test fun unknownOrDifferentLauncherCannotAuthorizeTheFastPath() {
        for (launcher in listOf(null, "", "different.launcher")) {
            val input = lateLauncherInput()
            assertFalse(input.acceptRoot(input.page, 11, "app", policy,
                activeWindowId = 11, launcherAppId = launcher))
            assertNotNull(input.foreground.pending)
        }
    }

    @Test fun actualLauncherRootWinsAndBackgroundAppCannotUseOldProof() {
        val input = lateLauncherInput()
        val appPage = input.page
        assertTrue(input.acceptRoot(input.page, 3, "launcher", policy,
            activeWindowId = 3, launcherAppId = "launcher"))
        assertEquals("launcher", input.foreground.confirmed.appId)
        assertNull(input.capturePackage(11))
        assertFalse(input.acceptRoot(appPage, 11, "app", policy,
            activeWindowId = 11, launcherAppId = "launcher"))
        assertFalse(input.acceptSource(input.page, input.latestState, 301, 11, "app", policy))
        assertEquals("launcher", input.foreground.confirmed.appId)
    }

    @Test fun proofCannotOverrideAnotherPendingAppOrTaskStackTransition() {
        val other = lateLauncherInput()
        other.windowState(20, "other", "other.Home", 400, policy)
        assertFalse(other.acceptRoot(other.page, 11, "app", policy,
            activeWindowId = 11, launcherAppId = "launcher"))
        assertEquals("other", other.foreground.pending?.appId)
        val task = lateLauncherInput()
        task.inputs.accept(li.gkd.app.matching.input.MatchInput.Foreground(
            li.gkd.app.matching.input.ForegroundSource.TaskStack, ForegroundIdentity("launcher", "launcher.Other")), policy)
        assertFalse(task.acceptRoot(task.page, 11, "app", policy,
            activeWindowId = 11, launcherAppId = "launcher"))
        assertEquals("launcher", task.foreground.pending?.appId)
    }

    @Test fun knownOldActivityCannotReuseSamePackageActiveWindowProof() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10_000L }) {}
        input.windowState(10, "app", "app.Home", 100, policy)
        input.windowState(11, "app", "app.Other", 200, policy)
        assertTrue(input.acceptRoot(input.page, 11, "app", policy))
        input.windowState(3, "launcher", "launcher.Home", 300, policy)
        assertFalse(input.acceptRoot(input.page, 10, "app", policy,
            activeWindowId = 10, launcherAppId = "launcher"))
        assertEquals("app.Other", input.foreground.confirmed.activityId)
        assertEquals("launcher", input.foreground.pending?.appId)
    }

    @Test fun systemSurfaceAndInflightPageChangesStillBlockActiveAppProof() {
        val covered = lateLauncherInput()
        covered.inputs.accept(li.gkd.app.matching.input.MatchInput.SystemSurface(true), policy)
        assertFalse(covered.acceptRoot(covered.page, 11, "app", policy,
            activeWindowId = 11, launcherAppId = "launcher"))
        val input = lateLauncherInput()
        val page = input.page
        input.windowEvidenceChanged()
        assertFalse(input.acceptRoot(page, 11, "app", policy,
            activeWindowId = 11, launcherAppId = "launcher"))
        val beforePause = input.page
        input.pause()
        assertFalse(input.acceptRoot(beforePause, 11, "app", policy,
            activeWindowId = 11, launcherAppId = "launcher"))
    }

    @Test fun absentWindowProofRetainsTheOriginalThreeSecondFallback() {
        var time = 10_000L
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { time }) {}
        input.windowState(10, "app", "app.Home", 100, policy)
        input.windowState(3, "launcher", "launcher.Home", 200, policy)
        assertFalse(input.acceptRoot(input.page, 11, "app", policy))
        time += 2_999
        assertFalse(input.acceptRoot(input.page, 11, "app", policy))
        time += policy.foregroundRetryMillis + 1
        assertTrue(input.acceptRoot(input.page, 11, "app", policy))
        assertEquals(3_000L, policy.foregroundWaitMillis)
    }

    @Test fun onlyOneFocusedActiveApplicationOnPrimaryDisplayCanSupplyProof() {
        for (mask in 0 until 16) {
            fun bit(n: Int) = mask and (1 shl n) != 0
            val window = GkdActiveAppWindow(11, bit(0), bit(1), bit(2), bit(3))
            assertEquals("mask=$mask", if (mask == 15) 11 else null, GkdActiveAppWindow.select(listOf(window)))
        }
        val app = GkdActiveAppWindow(11, true, true, true)
        val passive = GkdActiveAppWindow(10, true, false, false)
        assertEquals(11, GkdActiveAppWindow.select(listOf(app, passive)))
        assertNull(GkdActiveAppWindow.select(emptyList()))
        assertNull(GkdActiveAppWindow.select(listOf(app.copy(id = -1))))
        assertNull(GkdActiveAppWindow.select(listOf(app, app)))
        assertNull(GkdActiveAppWindow.select(listOf(app.copy(focused = false), passive.copy(focused = true))))
        assertNull(GkdActiveAppWindow.select(listOf(app, passive.copy(application = false, active = true))))
        assertNull(GkdActiveAppWindow.select(listOf(app, passive.copy(application = false, focused = true))))
        assertEquals(11, GkdActiveAppWindow.select(listOf(app, passive.copy(active = true, primaryDisplay = false))))
    }

    @Test fun freshProofCompletesOneConfirmationReadWithoutIdlePolling() = kotlinx.coroutines.runBlocking {
        var time = 10_000L
        var reads = 0
        val input = lateLauncherInput()
        val confirmation = GkdForegroundConfirmation(this, { true }, { input.foreground.pending != null }, {
            reads++
            input.acceptRoot(input.page, 11, "app", policy, activeWindowId = 11, launcherAppId = "launcher")
        }, { time }, { time += it })
        confirmation.start(input.confirmationBoundary, policy)!!.join()
        assertNull(input.foreground.pending)
        assertEquals(1, reads)
        assertEquals(10_000L, time)
        repeat(100) { confirmation.start(input.confirmationBoundary, policy)!!.join() }
        assertEquals(1, reads)
    }

    @Test fun productionHostReadsAndRechecksWindowMetadataOnlyForLauncherConflict() {
        val host = java.io.File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        val read = host.substringAfter("private fun readActiveRoot()").substringBefore("private fun requestRoot(")
        assertTrue(read.indexOf("if (launcherConflict)") in 0 until read.indexOf("val windows = readWindows()"))
        assertTrue(read.contains("node.windowId != id || activeAppWindowId(readWindows()) != id"))
        val request = host.substringAfter("private fun requestRoot(").substringBefore("private fun queryRootNode(")
        assertTrue(request.contains("val state = input.latestState"))
        assertTrue(request.contains("root.activeWindowId != null && input.latestState !== state"))
        assertTrue(request.contains("activeWindowId = root.activeWindowId, launcherAppId = launcher"))
        val input = java.io.File("src/main/java/com/sheepskip/app/engine/GkdExecutionInput.kt").readText()
        val source = input.substringAfter("fun acceptSource(").substringBefore("private var snapshotRoot")
        assertFalse(source.contains("activeRootLauncherAppId"))
    }

    @Test fun conflictingTaskEvidenceStillVetoesTheActiveRootShortcut() {
        val input = lateLauncherInput()
        input.inputs.accept(li.gkd.app.matching.input.MatchInput.Foreground(
            li.gkd.app.matching.input.ForegroundSource.TaskStack, ForegroundIdentity("other", "other.Home")), policy)
        input.windowState(3, "launcher", "launcher.Home", 400, policy)
        assertFalse(input.acceptRoot(input.page, 11, "app", policy,
            activeWindowId = 11, launcherAppId = "launcher"))
        assertEquals("launcher", input.foreground.pending?.appId)
        assertEquals("other", input.foreground.task?.appId)
    }

    @Test fun ordinarySameAppPopupStillNeedsNoLauncherProofOrExtraWait() {
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10_000L }) {}
        input.windowState(10, "app", "app.Home", 100, policy)
        input.windowState(11, "app", null, 200, policy)
        assertTrue(input.acceptRoot(input.page, 11, "app", policy))
        assertNull(input.foreground.pending)
        assertEquals("app.Home", input.captureActivity("app", 11))
    }

    @Test fun shortcutEvidenceIsIncludedInTheActualDiagnosticInputStream() {
        val diagnostics = li.gkd.app.matching.diagnostics.MatchDiagnostics()
        val input = GkdExecutionInput(ForegroundIdentity("app", "app.Home"), { 10_000L }, diagnostics) {}
        val session = diagnostics.start(policy, recordSystem = true)
        input.windowState(10, "app", "app.Home", 100, policy)
        input.windowState(3, "launcher", "launcher.Home", 200, policy)
        input.windowState(11, "app", null, 300, policy)
        assertTrue(input.acceptRoot(input.page, 11, "app", policy,
            activeWindowId = 11, launcherAppId = "launcher"))
        val capture = diagnostics.export(session.id)
        assertTrue(capture.events.any {
            val foreground = it.input?.input as? li.gkd.app.matching.input.MatchInput.Foreground
            foreground?.source == li.gkd.app.matching.input.ForegroundSource.ActiveWindow &&
                foreground.activeRootLauncherAppId == "launcher"
        })
        diagnostics.stop(session.id)
    }

    private data class Event(val id: Int, val key: MatchEventKey)

    @Test fun boundedNativeQueueDropsAndClosesOldReferencesAndBatchesOnlyAdjacentKeys() {
        val discarded = arrayListOf<Int>()
        val queue = MatchEventQueue<Event>(3, { it.key }, { discarded.add(it.id) })
        val content = MatchEventKey(MatchEventKind.Content, "app", "View")
        val state = MatchEventKey(MatchEventKind.WindowState, "app", "Home")
        queue.offer(Event(1, content))
        val replacedHead = queue.firstOrNull()!!
        queue.offer(Event(2, content))
        queue.offer(Event(3, state))
        queue.offer(Event(4, content))
        assertEquals(listOf(1), discarded)
        assertTrue(queue.takeBatch(replacedHead).isEmpty())
        val batch = queue.takeBatch(queue.firstOrNull()!!)
        assertEquals(listOf(2), batch.map { it.id })
        assertEquals(listOf(3), queue.takeBatch(queue.firstOrNull()!!).map { it.id })
        queue.clear()
        assertEquals(listOf(1, 4), discarded)
        assertFalse(queue.isNotEmpty())
    }
}
