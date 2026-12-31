package com.sheepskip.app.engine

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GkdContentQueryGateTest {
    @Test fun contentEventRootAndSourceCoalesceIntoOneRequest() {
        val host = File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        assertTrue(host.contains("private val contentQueryGate = GkdContentQueryGate()"))
        assertTrue(host.contains("coalesceContent = contentCycle"))
        assertTrue(host.contains("contentQueryGate.begin()"))
        assertTrue(host.contains("contentQueryGate.sourceRequested()"))
        assertTrue(host.contains("contentQueryGate.finish()"))
        assertTrue(host.contains("if (coalesceContent) contentQueryGate.rootAccepted(byEvent) else true"))
        val gate = File("src/main/java/com/sheepskip/app/engine/GkdContentQueryGate.kt")
        assertTrue(gate.exists())
        val source = host.substringAfter("private suspend fun consumeEvent(")
            .substringBefore("private suspend fun <T> readNode(")
        assertTrue(source.indexOf("contentQueryGate.begin()") < source.indexOf("requestRoot(byEvent = true"))
        assertTrue(source.indexOf("contentQueryGate.sourceRequested()") < source.indexOf("request(byEvent = true, eventId = event.diagnosticEventId)", source.indexOf("contentQueryGate.sourceRequested()")))
        assertTrue(source.indexOf("contentQueryGate.finish()") > source.indexOf("contentQueryGate.sourceRequested()"))
        assertFalse(host.contains("if (byEvent && contentQueryGate.rootAccepted(byEvent))"))
    }

    @Test fun acceptedRootWaitsForContentSourceAndFallsBackOnlyWithoutSourceRequest() {
        val gate = GkdContentQueryGate()
        gate.begin()
        assertFalse("root accepted while source is being read must wait", gate.rootAccepted(true))
        assertTrue("no source request yet: finish delivers the root fallback once", gate.finish())
        assertFalse("delivered fallback must not repeat", gate.finish())
    }

    @Test fun sourceRequestOwnsTheQueryAfterDeferredRootAcceptance() {
        val gate = GkdContentQueryGate()
        gate.begin()
        assertFalse(gate.rootAccepted(true))
        gate.sourceRequested()
        assertFalse("source already requested: accepted root must not add another request", gate.finish())
        assertFalse("late root acceptance after source request must stay silent", gate.rootAccepted(true))
    }

    @Test fun sourceRequestWithoutRootDoesNotAddFallback() {
        val gate = GkdContentQueryGate()
        gate.begin()
        gate.sourceRequested()
        assertFalse("source already owns the request", gate.finish())
        assertFalse("late accepted root from the same cycle must not duplicate", gate.rootAccepted(true))
    }

    @Test fun failedOrMissingSourceUsesLateAcceptedRoot() {
        val gate = GkdContentQueryGate()
        gate.begin()
        assertFalse(gate.finish())
        assertTrue("root accepted after source failure keeps root-only fallback", gate.rootAccepted(true))
    }

    @Test fun nextContentCycleAndNonContentOrNonEventRootsRetainImmediateRequests() {
        val gate = GkdContentQueryGate()
        gate.begin()
        gate.sourceRequested()
        assertFalse(gate.finish())
        assertFalse(gate.rootAccepted(true))
        assertTrue("foreground/state root path is not coalesced by content gate", gate.rootAccepted(false))

        gate.begin()
        assertFalse("deferred in the new cycle despite the previous source request", gate.rootAccepted(true))
        assertFalse("first deferred root in cycle", gate.rootAccepted(true))
        assertTrue("new cycle must deliver its own fallback", gate.finish())
        assertFalse("delivered root stays silent until next cycle", gate.rootAccepted(true))
    }

    @Test fun concurrentRootAndSourceCompletionDeliversExactlyOneRequestPerCycle() {
        repeat(200) {
            val gate = GkdContentQueryGate()
            gate.begin()
            val deliveries = AtomicInteger()
            val ready = CountDownLatch(2)
            val go = CountDownLatch(1)
            val rootThread = Thread {
                ready.countDown()
                check(go.await(5, TimeUnit.SECONDS))
                if (gate.rootAccepted(true)) deliveries.incrementAndGet()
            }
            val sourceThread = Thread {
                ready.countDown()
                check(go.await(5, TimeUnit.SECONDS))
                gate.sourceRequested()
                deliveries.incrementAndGet()
                if (gate.finish()) deliveries.incrementAndGet()
            }
            rootThread.start()
            sourceThread.start()
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            go.countDown()
            rootThread.join(5000)
            sourceThread.join(5000)
            assertEquals("accepted root plus source must issue exactly one request", 1, deliveries.get())
        }
    }
}
