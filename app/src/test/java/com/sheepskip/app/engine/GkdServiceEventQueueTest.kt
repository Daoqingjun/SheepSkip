package com.sheepskip.app.engine

import li.gkd.app.matching.input.MatchEventKey
import li.gkd.app.matching.input.MatchEventKind
import org.junit.Assert.*
import org.junit.Test

class GkdServiceEventQueueTest {
    private data class Event(val id: Int, val kind: MatchEventKind = MatchEventKind.WindowState,
        val name: String = "state", var releases: Int = 0, val windowId: Int = 1,
        val displayId: Int = 0)
    private class Fixture(capacity: Int = 64) {
        val tasks = arrayListOf<Runnable>()
        val consumed = arrayListOf<Int>()
        val failures = arrayListOf<Exception>()
        var acceptPost = true
        var callback: (Event, GkdEventAdmission) -> Unit = { event, _ -> consumed.add(event.id) }
        val queue = GkdServiceEventQueue<Event>(capacity,
            { MatchEventKey(it.kind, "app", it.name) }, { it.releases++ },
            { if (acceptPost) tasks.add(it); acceptPost },
            { event, current -> callback(event, current) }, { failures.add(it) },
            contentScope = { GkdServiceEventScope(it.windowId, it.displayId) })
        fun drain() { while (tasks.isNotEmpty()) tasks.removeAt(0).run() }
    }

    @Test fun callbackIdsSurviveMergeAndPreCloneRefusalsHaveAnExplicitReason() {
        val tasks = arrayListOf<Runnable>()
        val traces = arrayListOf<Triple<Long, String, Long?>>()
        val admitted = arrayListOf<Long?>()
        val queue = GkdServiceEventQueue<Event>(2, { MatchEventKey(it.kind, "app", it.name) },
            { it.releases++ }, { tasks.add(it) }, { _, admission -> admitted.add(admission.eventId) },
            { throw it }, contentScope = { GkdServiceEventScope(it.windowId, it.displayId) },
            onTrace = { _, id, reason, selected -> traces.add(Triple(id, reason, selected)) })
        val first = GkdServiceEventQueue.nextEventId()
        val rejected = GkdServiceEventQueue.nextEventId()
        val last = GkdServiceEventQueue.nextEventId()
        assertNull(queue.offer(callbackId = first) { Event(1, MatchEventKind.Content) })
        assertEquals("queue_gate_changed", queue.offer({ false }, rejected) { error("unexpected clone") })
        assertNull(queue.offer(callbackId = last) { Event(3, MatchEventKind.Content) })
        while (tasks.isNotEmpty()) tasks.removeAt(0).run()
        assertEquals(listOf(last), admitted)
        assertEquals(listOf(first, last), traces.filter { it.second == "event_received" }.map { it.first })
        assertTrue(Triple(first, "content_merged", last) in traces)
        queue.close()
        assertEquals("queue_closed", queue.offer(callbackId = GkdServiceEventQueue.nextEventId()) { error("unexpected clone") })
    }

    @Test fun traceLinksMergeOverflowInvalidationAndSurvivingAdmissionIds() {
        val tasks = arrayListOf<Runnable>()
        val traces = arrayListOf<Triple<Long, String, Long?>>()
        val received = hashMapOf<Int, Long>()
        val admitted = arrayListOf<Long?>()
        val queue = GkdServiceEventQueue<Event>(2, { MatchEventKey(it.kind, "app", it.name) },
            { it.releases++ }, { tasks.add(it); true }, { _, admission -> admitted.add(admission.eventId) },
            { throw it }, contentScope = { GkdServiceEventScope(it.windowId, it.displayId) },
            onTrace = { event, id, reason, replacement ->
                traces.add(Triple(id, reason, replacement))
                if (reason == "event_received") received[event.id] = id
            })
        val events = listOf(Event(1, MatchEventKind.Content), Event(2, MatchEventKind.Content),
            Event(3), Event(4, name = "click"))
        events.forEach { e -> queue.offer { e } }
        assertTrue(traces.contains(Triple(received[1]!!, "content_merged", received[2])))
        assertTrue(traces.contains(Triple(received[2]!!, "event_overflow", null)))
        while (tasks.isNotEmpty()) tasks.removeAt(0).run()
        assertEquals(listOf(received[3], received[4]), admitted)
        val old = Event(5)
        queue.offer { old }
        queue.invalidate()
        assertTrue(traces.contains(Triple(received[5]!!, "event_invalidated", null)))
        assertTrue((events + old).all { it.releases == 1 })
    }

    @Test fun bothHostsShareOnePendingCapacityWithSourceReads() {
        val base = java.io.File("src/main/java/com/sheepskip/app")
        val host = base.resolve("engine/GkdExecutionHost.kt").readText()
        assertFalse("do not queue an admitted event a second time", host.contains("MatchEventQueue<"))
        assertFalse(host.contains("event.toA11yEvent("))
        assertTrue(base.resolve("engine/RuleEngine.kt").readText().contains("gkdHost.event(owned.event, activity, current)"))
        assertTrue(base.resolve("priv/AutomationRuntime.kt").readText().contains("isActivity(pkg, it) }, current)"))
    }

    @Test fun slowSourceSharesCapacityWithoutBlockingWindowAndRecordingMetadata() {
        val f = Fixture(3)
        val reads = arrayListOf<Int>()
        val first = kotlinx.coroutines.Job()
        val events = listOf(Event(0), Event(1, MatchEventKind.Content, "a"),
            Event(2, MatchEventKind.Content, "b"), Event(3, name = "state"), Event(4, name = "click"))
        f.callback = { event, admission ->
            f.consumed.add(event.id)
            if (event.name != "click") admission.defer(AutoCloseable { event.releases++ }) {
                reads.add(event.id)
                if (event.id == 0) first else kotlinx.coroutines.Job().apply { complete() }
            }
        }
        events.take(3).forEach { event -> f.queue.offer { event }; f.drain() }
        events.drop(3).forEach { event -> f.queue.offer { event } }
        assertEquals(1, events[1].releases)
        f.queue.takePending().run()
        f.drain()
        assertEquals((0..4).toList(), f.consumed)
        assertEquals(listOf(0), reads)
        first.complete()
        assertEquals(listOf(0, 2, 3), reads)
        assertTrue(events.all { it.releases == 1 })
    }

    @Test fun invalidationDiscardsWaitingSourcesAndDoesNotReplayTheActiveRead() {
        val f = Fixture()
        val first = kotlinx.coroutines.Job()
        val events = (0..4).map { Event(it) }
        val reads = arrayListOf<Int>()
        var valid: () -> Boolean = { true }
        f.callback = { event, admission ->
            admission.defer(AutoCloseable { event.releases++ }) {
                reads.add(event.id)
                if (event.id == 0) { valid = admission; first } else kotlinx.coroutines.Job().apply { cancel() }
            }
        }
        events.take(3).forEach { event -> f.queue.offer { event } }
        f.drain()
        f.queue.invalidate()
        assertFalse(valid())
        assertEquals(listOf(0, 1, 1), events.take(3).map { it.releases })
        f.queue.offer { events[3] }
        f.drain()
        first.cancel()
        assertEquals(listOf(0, 3), reads)
        f.queue.offer { events[4] }
        f.queue.close()
        f.drain()
        assertTrue(events.all { it.releases == 1 })
    }

    @Test fun waitingContentCoalescesOnlyWithinTheSameWindowAndWithoutInterveningControls() {
        val f = Fixture()
        val first = kotlinx.coroutines.Job()
        val reads = arrayListOf<Int>()
        val events = listOf(Event(0), Event(1, MatchEventKind.Content), Event(2, MatchEventKind.Content),
            Event(3, name = "click"), Event(4, MatchEventKind.Content), Event(5, MatchEventKind.Content, windowId = 2))
        f.callback = { event, admission ->
            if (event.name != "click") admission.defer(AutoCloseable { event.releases++ }) {
                reads.add(event.id)
                if (event.id == 0) first else kotlinx.coroutines.Job().apply { complete() }
            }
        }
        events.forEach { event -> f.queue.offer { event }; f.drain() }
        assertEquals(listOf(0), reads)
        assertEquals(1, events[1].releases)
        first.complete()
        assertEquals(listOf(0, 2, 4, 5), reads)
        assertTrue(events.all { it.releases == 1 })
    }

    @Test fun refillingDuringAdmissionKeepsStateAheadOfNewContent() {
        val f = Fixture(2)
        val first = kotlinx.coroutines.Job()
        val reads = arrayListOf<Int>()
        val events = listOf(Event(0), Event(1), Event(2, MatchEventKind.Content, "a"),
            Event(3, MatchEventKind.Content, "b"))
        f.callback = { event, admission ->
            if (event.id == 1) events.drop(2).forEach { next -> f.queue.offer { next } }
            admission.defer(AutoCloseable { event.releases++ }) {
                reads.add(event.id)
                if (event.id == 0) first else kotlinx.coroutines.Job().apply { complete() }
            }
        }
        events.take(2).forEach { event -> f.queue.offer { event } }
        f.drain()
        first.complete()
        assertEquals(listOf(0, 1, 3), reads)
        assertTrue(events.all { it.releases == 1 })
    }

    @Test fun mergedIngressBurstStillReplacesAdjacentWaitingContent() {
        val f = Fixture()
        val first = kotlinx.coroutines.Job()
        val reads = arrayListOf<Int>()
        val events = listOf(Event(0)) + (1..1000).map { Event(it, MatchEventKind.Content) }
        f.callback = { event, admission ->
            admission.defer(AutoCloseable { event.releases++ }) {
                reads.add(event.id)
                if (event.id == 0) first else kotlinx.coroutines.Job().apply { complete() }
            }
        }
        events.chunked(10).forEach { batch ->
            batch.forEach { event -> f.queue.offer { event } }
            f.drain()
        }
        first.complete()
        assertEquals(listOf(0, 1000), reads)
        assertTrue(events.all { it.releases == 1 })
    }

    @Test fun userStopRunsAfterAdmittedClickButProtectionCancelsIt() {
        for (cancel in listOf(false, true)) {
            val f = Fixture()
            f.queue.offer { Event(1, name = "recording_click") }
            f.tasks.add(Runnable { f.consumed.add(2) })
            if (cancel) f.queue.invalidate()
            f.drain()
            assertEquals(if (cancel) listOf(2) else listOf(1, 2), f.consumed)
        }
        val engine = java.io.File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()
        val finish = engine.substringAfter("internal fun finishCapture(").substringBefore("fun stopCapture(")
        assertTrue(finish.contains("handler.post") && finish.contains("settings.captureSince == id"))
        assertTrue(engine.contains("if (finishingBatch != 0L) 0L else settings.captureSince"))
        val click = engine.substringAfter("private fun captureClick(").substringBefore("// ---------- 主流程 ----------")
        assertTrue(click.indexOf("if (!onLearn(") in 0 until click.indexOf("settings.captureCount = step"))
    }

    @Test fun noSourceWorkRunsOnServiceAdmission() {
        val f = Fixture()
        f.queue.offer { Event(1) }
        assertTrue(f.consumed.isEmpty())
        assertEquals(1, f.tasks.size)
        f.drain()
        assertEquals(listOf(1), f.consumed)
    }

    @Test fun overflowIsBoundedAndEveryCloneReleasedOnce() {
        val f = Fixture(3)
        val events = (1..8).map { Event(it) }
        events.forEach { event -> f.queue.offer { event } }
        assertEquals(1, f.tasks.size)
        assertEquals(5, events.sumOf { it.releases })
        f.drain()
        assertEquals(listOf(6, 7, 8), f.consumed)
        assertTrue(events.all { it.releases == 1 })
    }

    @Test fun contentMergesButEveryRecordingClickSurvives() {
        val f = Fixture()
        val content = (1..3).map { Event(it, MatchEventKind.Content) }
        val clicks = (4..6).map { Event(it, name = "recording_click") }
        (content + clicks).forEach { event -> f.queue.offer { event } }
        f.drain()
        assertEquals(listOf(3, 4, 5, 6), f.consumed)
        assertTrue((content + clicks).all { it.releases == 1 })
    }

    @Test fun pauseDropsQueuedAndAlreadyTakenEventsWithoutDroppingNewGeneration() {
        val f = Fixture()
        val events = (1..3).map { Event(it) }
        var oldCurrent: (() -> Boolean)? = null
        f.callback = { event, current ->
            f.consumed.add(event.id)
            if (event.id == 1) {
                oldCurrent = current
                f.queue.invalidate()
                assertFalse(current())
                f.queue.offer { events[2] }
            }
        }
        f.queue.offer { events[0] }
        f.queue.offer { events[1] }
        f.drain()
        assertEquals(listOf(1, 3), f.consumed)
        assertFalse(oldCurrent!!())
        assertTrue(events.all { it.releases == 1 })
    }

    @Test fun pauseBeforeDrainAndResumeCannotReplayOldClick() {
        val f = Fixture()
        val old = Event(1, name = "recording_click")
        val fresh = Event(2, name = "recording_click")
        f.queue.offer { old }
        f.queue.invalidate()
        f.queue.offer { fresh }
        f.drain()
        assertEquals(listOf(2), f.consumed)
        assertEquals(1, old.releases)
        assertEquals(1, fresh.releases)
    }

    @Test fun rejectedPostReleasesCloneAndAllowsNextPost() {
        val f = Fixture()
        val dropped = Event(1)
        f.acceptPost = false
        f.queue.offer { dropped }
        assertEquals(1, dropped.releases)
        f.acceptPost = true
        f.queue.offer { Event(2) }
        f.drain()
        assertEquals(listOf(2), f.consumed)
    }

    @Test fun exceptionInOneRecordingDoesNotDiscardNextClick() {
        val f = Fixture()
        val events = (1..2).map { Event(it, name = "recording_click") }
        f.callback = { event, _ ->
            if (event.id == 1) error("unavailable source")
            f.consumed.add(event.id)
        }
        events.forEach { event -> f.queue.offer { event } }
        f.drain()
        assertEquals(listOf(2), f.consumed)
        assertEquals(1, f.failures.size)
        assertTrue(events.all { it.releases == 1 })
    }

    @Test fun blockedAdmissionDoesNotCloneOrSchedule() {
        val f = Fixture()
        var clones = 0
        f.queue.offer(accept = { false }) { clones++; Event(1) }
        assertEquals(0, clones)
        assertTrue(f.tasks.isEmpty())
    }

    @Test fun productionRecordingUsesBackgroundLaneAndChecksPauseAfterSourceRead() {
        val engine = java.io.File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()
        val service = java.io.File("src/main/java/com/sheepskip/app/SkipService.kt").readText()
        val entry = service.substring(service.indexOf("if (com.sheepskip.app.engine.GkdExecutionHost.READY_FOR_DEVICE"),
            service.indexOf("        when (event.eventType)", service.indexOf("if (com.sheepskip.app.engine.GkdExecutionHost.READY_FOR_DEVICE")))
        assertTrue(entry.contains("TYPE_VIEW_CLICKED && (settings.captureEnabled || RunLog.isEnabled() ||"))
        assertTrue(entry.contains("LogArchives.status.value.active) && !keyboard"))
        assertTrue(entry.contains("e.enqueueNativeEvent(event, callbackId)"))
        assertFalse(entry.contains("event.source"))
        assertTrue(engine.contains("settings.captureSince == owned.captureSince"))
        val capture = engine.substring(engine.indexOf("private fun captureClick("), engine.indexOf("// ---------- 主流程 ----------"))
        val read = capture.indexOf("event.source")
        val candidate = capture.indexOf("buildCandidate(")
        val commit = capture.indexOf("onLearn(")
        assertTrue(capture.indexOf("if (!current()", read) in read until candidate)
        assertTrue(capture.indexOf("if (!current()", candidate) in candidate until commit)
        assertTrue(capture.contains("src.recycle()"))
        assertTrue(engine.contains("manualInputRequested() != true) nativeIngress.invalidate()"))
        assertTrue(engine.contains("else if (!paymentSuspended && !manualActionsPaused) gkdHost.event"))
        assertTrue(engine.contains("if (!on) nativeIngress.invalidate()"))
        assertTrue(engine.contains("nativeIngress.close()"))
    }

    @Test fun contentFloodReleasesDuplicatesBeforeTheyOccupyCapacity() {
        val f = Fixture(3)
        val state = Event(0)
        val content = (1..100).map { Event(it, MatchEventKind.Content) }
        f.queue.offer { state }
        content.forEach { event -> f.queue.offer { event } }
        assertEquals(99, content.sumOf { it.releases })
        assertEquals(0, state.releases)
        f.drain()
        assertEquals(listOf(0, 100), f.consumed)
        assertTrue((listOf(state) + content).all { it.releases == 1 })
    }

    @Test fun mixedFloodEvictsContentBeforeWindowOrRecordingEvidence() {
        val f = Fixture(3)
        val events = listOf(Event(1), Event(2, MatchEventKind.Content, "one"),
            Event(3, name = "recording_click"), Event(4, MatchEventKind.Content, "two"),
            Event(5, name = "next_window"))
        events.forEach { event -> f.queue.offer { event } }
        f.drain()
        assertEquals(listOf(1, 3, 5), f.consumed)
        assertTrue(events.all { it.releases == 1 })
    }

    @Test fun contentCannotEvictAnAllControlQueue() {
        val f = Fixture(2)
        val events = listOf(Event(1), Event(2, name = "recording_click"),
            Event(3, MatchEventKind.Content))
        events.forEach { event -> f.queue.offer { event } }
        assertEquals(1, events.last().releases)
        f.drain()
        assertEquals(listOf(1, 2), f.consumed)
        assertTrue(events.all { it.releases == 1 })
    }

    @Test fun normalDrainYieldsToHandlerBeforeConsumingAContinuingFlood() {
        val f = Fixture()
        val events = (1..100).map { Event(it) }
        f.callback = { event, _ ->
            f.consumed.add(event.id)
            if (event.id < 100) f.queue.offer { events[event.id] }
        }
        f.queue.offer { events.first() }
        f.tasks.add(Runnable { f.consumed.add(0) })
        f.drain()
        assertTrue(f.consumed.indexOf(0) in 1 until 100)
        assertEquals((1..100).toList(), f.consumed.filter { it != 0 })
        assertTrue(events.all { it.releases == 1 })
    }

    @Test fun contentMergeNeverCrossesWindowDisplayOrControlBoundaries() {
        val f = Fixture()
        val events = listOf(Event(1, MatchEventKind.Content),
            Event(2, MatchEventKind.Content, windowId = 2),
            Event(3, MatchEventKind.Content), Event(4, name = "B"),
            Event(5, MatchEventKind.Content), Event(6, name = "recording_click"),
            Event(7, MatchEventKind.Content), Event(8, MatchEventKind.Content, displayId = 1),
            Event(9, name = "A"))
        events.forEach { event -> f.queue.offer { event } }
        f.drain()
        assertEquals((1..9).toList(), f.consumed)
        assertTrue(events.all { it.releases == 1 })
        val engine = java.io.File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()
        val automation = java.io.File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
        assertTrue(engine.contains("contentScope = { GkdServiceEventScope(it.event.windowId,"))
        assertTrue(engine.contains("it.event.displayId else android.view.Display.DEFAULT_DISPLAY"))
        assertTrue(automation.contains("GkdServiceEventScope(it.windowId,"))
        assertTrue(automation.contains("it.displayId else android.view.Display.DEFAULT_DISPLAY"))
    }

    @Test fun unknownWindowContentCannotMerge() {
        val f = Fixture()
        val events = (1..2).map { Event(it, MatchEventKind.Content, windowId = -1) }
        events.forEach { event -> f.queue.offer { event } }
        f.drain()
        assertEquals(listOf(1, 2), f.consumed)
        assertTrue(events.all { it.releases == 1 })
    }

    @Test fun fullRecordingPrefixSurvivesYieldBeforeExplicitFinish() {
        for (cancel in listOf(false, true)) {
            val f = Fixture()
            val clicks = (1..64).map { Event(it, name = "recording_click") }
            clicks.forEach { event -> f.queue.offer { event } }
            f.tasks.add(Runnable {
                if (cancel) f.queue.invalidate()
                f.queue.takePending().run()
                f.consumed.add(0)
            })
            f.drain()
            assertEquals(if (cancel) (1..16).toList() + 0 else (1..64).toList() + 0, f.consumed)
            assertTrue(clicks.all { it.releases == 1 })
        }
        val engine = java.io.File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()
        val finish = engine.substringAfter("internal fun finishCapture(").substringBefore("fun stopCapture(")
        assertTrue(finish.indexOf("pending.run()") in 0 until finish.indexOf("stopCapture(\"用户停止\")"))
    }

    @Test fun explicitFinishFlushIsBoundedEvenIfProducerContinues() {
        val f = Fixture()
        val first = Event(1)
        val late = Event(2)
        f.callback = { event, _ ->
            f.consumed.add(event.id)
            if (event === first) f.queue.offer { late }
        }
        f.queue.offer { first }
        f.queue.takePending().run()
        assertEquals(listOf(1), f.consumed)
        f.drain()
        assertEquals(listOf(1, 2), f.consumed)
        assertEquals(1, first.releases)
        assertEquals(1, late.releases)
    }

    @Test fun rejectedContinuationReleasesRemainderAndAllowsNewPost() {
        val f = Fixture()
        val events = (1..40).map { Event(it) }
        events.forEach { event -> f.queue.offer { event } }
        f.acceptPost = false
        f.drain()
        assertEquals((1..16).toList(), f.consumed)
        assertTrue(events.all { it.releases == 1 })
        f.acceptPost = true
        val fresh = Event(41)
        f.queue.offer { fresh }
        f.drain()
        assertEquals((1..16).toList() + 41, f.consumed)
        assertEquals(1, fresh.releases)
    }

    @Test fun invalidatedTakenFinishBatchCannotConsumeOldEvents() {
        val f = Fixture()
        val events = (1..3).map { Event(it) }
        events.take(2).forEach { event -> f.queue.offer { event } }
        f.callback = { event, current ->
            f.consumed.add(event.id)
            if (event.id == 1) {
                f.queue.invalidate()
                assertFalse(current())
                f.queue.offer { events[2] }
            }
        }
        f.queue.takePending().run()
        f.drain()
        assertEquals(listOf(1, 3), f.consumed)
        assertTrue(events.all { it.releases == 1 })
    }

    @Test fun finishTakesPendingPrefixUnderTheSameSessionLock() {
        val engine = java.io.File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()
        val finish = engine.substringAfter("internal fun finishCapture(").substringBefore("fun stopCapture(")
        val take = finish.substringAfter("val pending = synchronized(this) {").substringBefore("\n            }")
        assertTrue(take.contains("finishingBatch != id") && take.contains("nativeIngress.takePending()"))
        assertTrue(finish.contains("\n            pending.run()"))
    }

    @Test fun detachedOldFinishBatchCannotTakeOrConsumeANewSession() {
        val f = Fixture()
        val sessionLock = Any()
        var session = 1
        val old = Event(1, name = "recording_click")
        val fresh = Event(2, name = "recording_click")
        f.queue.offer { old }
        fun take(id: Int): Runnable? = synchronized(sessionLock) {
            if (session != id) null else f.queue.takePending()
        }
        val pending = take(1)!!
        assertTrue(f.consumed.isEmpty())
        synchronized(sessionLock) {
            f.queue.invalidate()
            session = 2
            f.queue.offer { fresh }
        }
        assertNull(take(1))
        pending.run()
        assertTrue(f.consumed.isEmpty())
        assertEquals(1, old.releases)
        assertEquals(0, fresh.releases)
        f.drain()
        assertEquals(listOf(2), f.consumed)
        assertEquals(1, fresh.releases)
    }

    @Test fun explicitKeyTransitionsRemainInArrivalOrder() {
        val f = Fixture()
        val events = listOf(Event(1, MatchEventKind.Content, "A"),
            Event(2, MatchEventKind.Content, "B"), Event(3, MatchEventKind.Content, "A"),
            Event(4, name = "A"), Event(5, name = "B"), Event(6, name = "A"))
        events.forEach { event -> f.queue.offer { event } }
        f.drain()
        assertEquals((1..6).toList(), f.consumed)
        assertTrue(events.all { it.releases == 1 })
    }

    @Test fun closedServiceNeverClonesOrConsumesFurtherEvents() {
        val f = Fixture()
        val old = Event(1)
        f.queue.offer { old }
        f.queue.close()
        var clones = 0
        f.queue.offer { clones++; Event(2) }
        f.drain()
        assertEquals(0, clones)
        assertEquals(1, old.releases)
        assertTrue(f.consumed.isEmpty())
    }
}
