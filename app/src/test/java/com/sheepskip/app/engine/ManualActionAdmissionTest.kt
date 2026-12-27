package com.sheepskip.app.engine

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ManualActionAdmissionTest {
    @Test fun explicitStartPausesBeforeCallbackAndRetryKeepsTheSameAdmission() {
        val transitions = arrayListOf<Boolean>()
        lateinit var gate: ManualActionAdmission
        gate = ManualActionAdmission { paused ->
            assertEquals(paused, gate.paused)
            transitions.add(paused)
        }
        assertFalse(gate.paused) // Merely displaying a control does not start a session.
        val ticket = gate.beginStart()
        repeat(2) { assertTrue(gate.isStarting(ticket)); assertTrue(gate.paused) }
        assertEquals(listOf(true), transitions)
        gate.endStart(ticket)
        gate.endStart(ticket)
        assertFalse(gate.paused)
        assertEquals(listOf(true, false), transitions)
    }

    @Test fun cancelledStartAndLateCallbackCannotReleaseANewerStart() {
        val transitions = arrayListOf<Boolean>()
        val gate = ManualActionAdmission { transitions.add(it) }
        val old = gate.beginStart()
        gate.endStart(old)
        val fresh = gate.beginStart()
        gate.endStart(old)
        assertFalse(gate.isStarting(old))
        assertTrue(gate.isStarting(fresh))
        assertTrue(gate.paused)
        assertEquals(listOf(true, false, true), transitions)
        gate.endStart(fresh)
        assertFalse(gate.paused)
    }

    @Test fun startingWaitingAndCaptureHandoffNeverBrieflyResumes() {
        val transitions = arrayListOf<Boolean>()
        val gate = ManualActionAdmission { transitions.add(it) }
        val ticket = gate.beginStart()
        var waiting = true
        var recording = false
        fun refresh() = gate.update { waiting || recording }
        refresh()
        gate.endStart(ticket)
        recording = true
        refresh()
        waiting = false
        refresh()
        assertEquals(listOf(true), transitions)
        recording = false
        refresh()
        assertEquals(listOf(true, false), transitions)
    }

    @Test fun snapshotInternalStopAndOtherManualSourcesDoNotLeakOrResumeEarly() {
        val transitions = arrayListOf<Boolean>()
        val gate = ManualActionAdmission { transitions.add(it) }
        var snapshot = true
        var recording = false
        fun refresh() = gate.update { recording || snapshot }
        refresh()
        val starting = gate.beginStart()
        snapshot = false
        refresh() // DirectMark.start calls stop first.
        snapshot = true
        refresh()
        gate.endStart(starting)
        recording = true
        refresh()
        snapshot = false
        refresh()
        assertEquals(listOf(true), transitions)
        gate.close() // Disconnect cleanup is terminal and invalidates asynchronous starts.
        gate.close()
        gate.endStart(starting)
        assertEquals(listOf(true, false), transitions)
        assertFalse(gate.paused)
    }

    @Test fun queuedRefreshAfterCancellationReadsCurrentSourcesUnderMonitor() {
        assertQueuedRefreshUsesCurrentSources(initial = true)
    }

    @Test fun queuedRefreshAfterWaitingHandoffCannotPublishOldIdleState() {
        assertQueuedRefreshUsesCurrentSources(initial = false)
    }

    private fun assertQueuedRefreshUsesCurrentSources(initial: Boolean) {
        val source = java.util.concurrent.atomic.AtomicBoolean(initial)
        val transitions = arrayListOf<Boolean>()
        val gate = ManualActionAdmission { transitions.add(it) }
        gate.update { source.get() }
        val requested = java.util.concurrent.CountDownLatch(1)
        val observed = java.util.concurrent.atomic.AtomicReference<Boolean>()
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
        val staleRefresh = Thread({
            try {
                requested.countDown()
                gate.update {
                    assertTrue(Thread.holdsLock(gate))
                    source.get().also { observed.set(it) }
                }
            } catch (error: Throwable) { failure.set(error) }
        }, "manual-admission-refresh").apply { isDaemon = true }
        synchronized(gate) {
            staleRefresh.start()
            assertTrue(requested.await(2L, java.util.concurrent.TimeUnit.SECONDS))
            // This refresh is already requested but cannot sample state until it owns the gate.
            val ticket = if (!initial) gate.beginStart() else null
            source.set(!initial)
            gate.update { source.get() }
            if (ticket != null) gate.endStart(ticket) // starting -> waiting must stay paused.
        }
        staleRefresh.join(2_000L)
        assertFalse("Queued refresh did not complete", staleRefresh.isAlive)
        failure.get()?.let { throw AssertionError(it) }
        assertEquals(!initial, observed.get())
        assertEquals(!initial, gate.paused)
        assertEquals(if (initial) listOf(true, false) else listOf(true), transitions)
    }

    @Test fun closeIsTerminalForLateUpdatesStartsAndEnds() {
        val transitions = arrayListOf<Boolean>()
        val gate = ManualActionAdmission { transitions.add(it) }
        val ticket = gate.beginStart()
        gate.update { true }
        gate.close()
        gate.update { error("Closed admission must not even read old sources") }
        gate.endStart(ticket)
        gate.close()
        assertFalse(gate.isStarting(ticket))
        try { gate.beginStart(); fail("Closed admission must reject new starts") }
        catch (_: IllegalStateException) { }
        assertFalse(gate.paused)
        assertEquals(listOf(true, false), transitions)
    }

    @Test fun manualSessionDropsOldAutomaticWorkButKeepsManualEventsAndRequiresFreshConfirmation() {
        data class Work(val pkg: String, val automatic: Boolean)
        val scheduled = arrayListOf<Runnable>()
        val actions = arrayListOf<String>()
        val manual = arrayListOf<String>()
        var confirmed = true
        var freshRootRequests = 0
        lateinit var gate: ManualActionAdmission
        val queue = GkdServiceEventQueue<Work>(64,
            { li.gkd.app.matching.input.MatchEventKey(li.gkd.app.matching.input.MatchEventKind.WindowState, it.pkg, "work") },
            {}, { scheduled.add(it); true }, { work, current ->
                if (current()) {
                    if (!work.automatic) manual.add(work.pkg)
                    else if (!gate.paused && confirmed) actions.add(work.pkg)
                }
            }, { throw AssertionError(it) })
        gate = ManualActionAdmission { paused ->
            queue.invalidate()
            if (paused) confirmed = false else freshRootRequests++
        }
        queue.offer { Work("target.app", true) }
        queue.offer { Work("another.app", true) }
        val ticket = gate.beginStart()
        queue.offer { Work("target.app", false) }
        queue.offer { Work("another.app", true) }
        while (scheduled.isNotEmpty()) scheduled.removeAt(0).run()
        assertEquals(listOf("target.app"), manual)
        assertTrue(actions.isEmpty())
        gate.endStart(ticket)
        assertEquals(1, freshRootRequests)
        queue.offer { Work("target.app", true) }
        while (scheduled.isNotEmpty()) scheduled.removeAt(0).run()
        assertTrue(actions.isEmpty()) // Leaving manual mode is not itself page confirmation.
        confirmed = true // Model a fresh host root confirmation, not replay of an old action.
        queue.offer { Work("another.app", true) }
        while (scheduled.isNotEmpty()) scheduled.removeAt(0).run()
        assertEquals(listOf("another.app"), actions)
    }

    @Test fun pausedHostStillHasIndependentLiveWindowAndPageHintForRecording() {
        val hint = SnapshotPageHint()
        hint.observe(12, "target.app", "target.app.MainActivity", 100L, 100L)
        val live = RecordingWindow.select(listOf(RecordingWindow(12, true, true, true)))!!
        // The native host may be paused with captureActivity unavailable. Only the live window
        // plus its separately observed metadata is needed by captureTarget's fallback.
        val activity = hint.forWindow("target.app", live.id, 101L)?.activity
        assertEquals("target.app.MainActivity", activity)
        assertEquals("target.app", RecordingTarget("target.app", live.id, activity != null).requireReady())
    }

    @Test fun productionUsesGlobalAdmissionAndPreservesIndependentManualLane() {
        val engine = File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()
        val service = File("src/main/java/com/sheepskip/app/SkipService.kt").readText()
        val overlay = File("src/main/java/com/sheepskip/app/LearningControlOverlay.kt").readText()
        val automation = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
        val host = File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        val refresh = engine.substringAfter("internal fun refreshManualAdmission()").substringBefore("private fun onManualAdmissionChanged(")
        assertTrue(refresh.contains("manualAdmission.update {"))
        assertTrue(refresh.indexOf("manualAdmission.update {") < refresh.indexOf("!disposed"))
        val dispose = engine.substringAfter("fun dispose()").substringBefore("/**")
        assertTrue(dispose.indexOf("manualAdmission.close()") < dispose.indexOf("waitingForApp = null"))
        assertTrue(dispose.indexOf("manualAdmission.close()") < dispose.indexOf("stopCapture("))
        assertTrue(dispose.indexOf("stopCapture(") < dispose.indexOf("AutomationRuntime.onManualAdmissionChanged()"))
        val native = engine.substringAfter("private val gkdHostDelegate = lazy").substringBefore("completed = completed@")
        assertTrue(native.contains("screenWorkAllowed() && !manualActionsPaused"))
        assertTrue(native.contains("permitted && !manualActionsPaused"))
        assertFalse(native.contains("settings.capturePkg == owner"))
        val manualLane = engine.substringAfter("private fun manualEventsAllowed()").substringBefore("private val mergedScanWake")
        assertFalse(manualLane.substringBefore("fun enqueueNativeEvent").contains("!manualActionsPaused"))
        assertTrue(engine.contains("else if (!paymentSuspended && !manualActionsPaused) gkdHost.event"))
        val target = engine.substringAfter("internal fun captureTarget()").substringBefore("// 常规路径")
        assertTrue(target.contains("window.root ?: service.rootInActiveWindow"))
        assertTrue(target.contains("gkdHost.captureActivity(pkg, id) ?: snapshotActivity(pkg, id)"))
        assertFalse(target.contains("check(gkdHost.captureActivity"))
        assertTrue(automation.contains("RuleEngine.manualActionsPausedInProcess || settings.captureEnabled"))
        assertTrue(automation.contains("!manualActionsPaused() && !ScopedServiceController.blocks(context)"))
        assertTrue(service.substringAfter("internal fun refreshLearningDelivery()").substringAfter("{")
            .trimStart().startsWith("engine?.refreshManualAdmission()"))
        val start = overlay.substringAfter("private fun start(control:").substringBefore("private fun begin(")
        assertTrue(start.indexOf("beginManualRecordingStart()") < start.indexOf("resolveStart(control, null"))
        assertTrue(start.contains("engine.manualRecordingStartCurrent(ticket)"))
        assertTrue(start.contains("if (current()) resolveStart(control, target, engine, ticket)"))
        assertTrue(start.indexOf("engine.waitingForApp =") < start.indexOf("finally { releaseStart(engine, ticket) }"))
        val handoff = overlay.substringAfter("private fun begin(").substringBefore("fun finish()")
        assertTrue(handoff.indexOf("engine.startCapture(pkg)") < handoff.indexOf("engine.waitingForApp = null"))
        val hide = overlay.substringAfter("private fun hide()")
        assertTrue(hide.indexOf("clearStart()") < hide.indexOf("val control = button ?: return"))
        val pause = engine.substringAfter("private fun onManualAdmissionChanged(").substringBefore("private val gkdHostDelegate")
        assertTrue(pause.contains("nativeIngress.invalidate()"))
        assertTrue(pause.contains("gkdHost.pause()"))
        assertTrue(pause.contains("cancelRuleWork()"))
        assertTrue(pause.contains("pendingAction = null"))
        assertTrue(pause.contains("if (!on && !disposed && !manualActionsPaused"))
        assertTrue(pause.contains("gkdHost.resume()"))
        val resume = host.substringAfter("fun resume()").substringBefore("fun pause()")
        assertTrue(resume.contains("requestRoot()"))
        assertTrue(resume.contains("confirmForeground()"))
        val snapshot = service.substringAfter("internal fun startSnapshotLearning(").substringBefore("@Volatile internal var recordingStepBatch")
        assertTrue(snapshot.indexOf("beginManualRecordingStart()") < snapshot.indexOf("directMarker.start("))
        assertTrue(snapshot.indexOf("eng.pauseForSnapshot()") < snapshot.indexOf("eng.endManualRecordingStart(starting)"))
        assertTrue(engine.substringAfter("internal fun pauseForSnapshot()").substringBefore("private fun manualEventsAllowed()")
            .contains("gkdHost.takeSnapshotRoot()"))
    }

    @Test fun contentDemandFilterRunsBeforeCloningButNeverFiltersStateOrClicks() {
        val engine = File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()
            .substringAfter("fun enqueueNativeEvent(").substringBefore("private val mergedScanWake")
        val automation = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
            .substringAfter("@Suppress(\"DEPRECATION\") fun event(").substringBefore("override fun close()")
        assertTrue(engine.indexOf("acceptsContentEvent(") < engine.indexOf("AccessibilityEvent.obtain(event)"))
        assertTrue(engine.contains("TYPE_WINDOW_CONTENT_CHANGED && learning == null &&"))
        assertTrue(engine.contains("!manualActionsPaused && gkdHostDelegate.isInitialized()"))
        assertTrue(automation.indexOf("acceptsContentEvent(") < automation.indexOf("queue.offer("))
        assertTrue(automation.contains("TYPE_WINDOW_CONTENT_CHANGED && !manualActionsPaused()"))
        assertFalse(engine.contains("runLogEnabled"))
        assertFalse(automation.substringAfter("TYPE_WINDOW_CONTENT_CHANGED &&").contains("manualLogging()"))
    }
}
