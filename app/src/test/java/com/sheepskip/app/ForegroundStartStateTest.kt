package com.sheepskip.app

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ForegroundStartStateTest {
    @Test fun overlappingRequestsShareOneLaunchAndSuccessfulResult() = runBlocking {
        val state = ForegroundStartState()
        val first = state.request()
        val second = state.request(retryFailed = true)
        assertTrue(first.launch)
        assertFalse(second.launch)
        assertSame(first.attempt, second.attempt)
        assertTrue(state.succeed(first.attempt))
        first.attempt.ready.await()
        second.attempt.ready.await()
        assertTrue(state.running)
    }

    @Test fun rejectionIsLatchedAndKeepsItsClassificationAfterExplicitRetry() = runBlocking {
        val state = ForegroundStartState()
        val first = state.request().attempt
        val denied = SecurityException("SPECIAL_USE denied")
        assertTrue(state.fail(first, denied, "promote"))
        val failure = runCatching { first.ready.await() }.exceptionOrNull()!!
        assertTrue(ForegroundStartException.caused(failure))
        assertSame(denied, failure.cause)
        assertFalse(state.request().launch)
        state.stop()
        assertFalse(state.request().launch)
        val retry = state.request(retryFailed = true)
        assertTrue(retry.launch)
        assertFalse(state.succeed(first))
        assertFalse(state.fail(first, denied, "request"))
        assertTrue(ForegroundStartException.caused(failure))
        assertTrue(state.succeed(retry.attempt))
        retry.attempt.ready.await()
        assertTrue(state.running)
    }

    @Test fun timeoutRejectsLateSuccessAndDoesNotCancelOtherWaiters() = runBlocking {
        val state = ForegroundStartState()
        val attempt = state.request().attempt
        val waiter = launch(start = CoroutineStart.UNDISPATCHED) { attempt.ready.await() }
        waiter.cancelAndJoin()
        assertFalse(attempt.ready.isCancelled)
        assertTrue(state.timeout(attempt))
        assertFalse(state.succeed(attempt))
        val error = runCatching { attempt.ready.await() }.exceptionOrNull()!!
        assertEquals("timeout", (error as ForegroundStartException).phase)
        assertFalse(state.request().launch)
    }

    @Test fun stopInvalidatesPendingAndOldCallbacksCannotAffectNewLaunch() = runBlocking {
        val state = ForegroundStartState()
        val first = state.request().attempt
        state.stop()
        assertTrue(ForegroundStartException.caused(runCatching { first.ready.await() }.exceptionOrNull()!!))
        val next = state.request()
        assertTrue(next.launch)
        assertNull(state.find(first.id))
        assertFalse(state.succeed(first))
        assertFalse(state.timeout(first))
        state.stop(first)
        assertTrue(state.hasActiveAttempt)
        assertTrue(state.succeed(next.attempt))
        assertFalse(state.timeout(next.attempt))
        assertTrue(state.running)
    }

    @Test fun processRecreationAcceptsRedeliveryButOldInProcessTokensStayInvalid() {
        val fresh = ForegroundStartState()
        val restored = fresh.forService(91L)!!
        assertTrue(fresh.succeed(restored))
        assertNull(fresh.forService(91L))
        assertTrue(fresh.running)
        fresh.stop()
        assertNull(fresh.forService(restored.id))
        val externalRestart = fresh.forService(0L)!!
        assertNotEquals(restored.id, externalRestart.id)
        assertTrue(fresh.fail(externalRestart, SecurityException("denied"), "promote"))
        assertNull(fresh.forService(0L))
    }

    @Test fun concurrentRequestsHaveExactlyOneLauncher() {
        val state = ForegroundStartState()
        val requests = java.util.Collections.synchronizedList(mutableListOf<ForegroundStartState.Request>())
        val start = java.util.concurrent.CountDownLatch(1)
        val workers = (1..16).map { Thread { start.await(); requests.add(state.request()) }.apply { start() } }
        start.countDown()
        workers.forEach { it.join() }
        assertEquals(1, requests.count { it.launch })
        assertEquals(1, requests.map { it.attempt.id }.distinct().size)
    }

    @Test fun fgsFailureBranchNeverWritesUserOffAndPrecedesConnectionRecovery() {
        val source = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
        val failure = source.substringAfter("} catch (error: Exception) {").substringBefore("fun stop(")
        val foreground = failure.substringAfter("if (KeepAliveService.causedStartFailure(error)) {").substringBefore("} else")
        assertTrue(foreground.contains("recoveryExhausted = true"))
        assertFalse(foreground.contains("writeIntent("))
        assertFalse(foreground.contains("recordExplicitDisable"))
        assertFalse(foreground.contains("runtimeStopAfterFailure("))
        assertTrue(failure.indexOf("KeepAliveService.causedStartFailure(error)") <
            failure.indexOf("AutomationRecoveryPolicy.isConnectionTimeout(error)"))
        assertTrue(source.contains("KeepAliveService.awaitReady(context, retryFailed = explicit)"))
        val scoped = File("src/main/java/com/sheepskip/app/priv/ScopedServiceController.kt").readText()
        assertTrue(scoped.contains("KeepAliveService.awaitReady(context)"))
    }
}
