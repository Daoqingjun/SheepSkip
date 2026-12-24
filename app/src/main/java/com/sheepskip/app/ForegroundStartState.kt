package com.sheepskip.app

import kotlinx.coroutines.CompletableDeferred

/** Classification belongs to the returned failure, not a mutable last-error reference. */
internal class ForegroundStartException(val phase: String, cause: Throwable) :
    IllegalStateException(when (phase) {
        "timeout" -> "前台服务启动超时，请返回应用后手动重试"
        else -> if (cause is SecurityException) "系统拒绝启动前台服务，请检查应用权限后手动重试"
            else "前台服务启动失败：${cause.message ?: cause.javaClass.simpleName}"
    }, cause) {
    companion object {
        fun caused(error: Throwable): Boolean = generateSequence(error) { it.cause }
            .take(8).any { it is ForegroundStartException }
    }
}

/** One process-local launch. Passive events cannot retry a rejected launch. */
internal class ForegroundStartState {
    enum class Phase { PENDING, READY, FAILED, STOPPED }
    class Attempt internal constructor(val id: Long) {
        val ready = CompletableDeferred<Unit>()
        internal var phase = Phase.PENDING
        internal var failure: ForegroundStartException? = null
    }
    data class Request(val attempt: Attempt, val launch: Boolean)
    private var sequence = 0L
    private var current: Attempt? = null
    val running: Boolean @Synchronized get() = current?.phase == Phase.READY
    val hasActiveAttempt: Boolean @Synchronized get() = current?.let { isActive(it) } == true
    val failure: ForegroundStartException? @Synchronized get() = current?.failure

    @Synchronized fun request(retryFailed: Boolean = false): Request {
        current?.let {
            if (it.phase != Phase.STOPPED && !(retryFailed && it.phase == Phase.FAILED))
                return Request(it, false)
        }
        return Request(Attempt(++sequence).also { current = it }, true)
    }

    @Synchronized fun find(id: Long): Attempt? = current?.takeIf { it.id == id && isActive(it) }
    @Synchronized fun forService(id: Long): Attempt? {
        // After process death Android may redeliver an intent carrying the old process's token.
        if (current == null) return request().attempt
        return if (id == 0L) request().attempt.takeIf { isActive(it) } else find(id)
    }
    @Synchronized fun isActive(attempt: Attempt): Boolean = current === attempt &&
        (attempt.phase == Phase.PENDING || attempt.phase == Phase.READY)

    @Synchronized fun succeed(attempt: Attempt): Boolean {
        if (!isActive(attempt)) return false
        attempt.phase = Phase.READY
        attempt.ready.complete(Unit)
        return true
    }

    @Synchronized fun fail(attempt: Attempt, cause: Throwable, phase: String): Boolean {
        if (!isActive(attempt)) return false
        attempt.failure = ForegroundStartException(phase, cause)
        attempt.phase = Phase.FAILED
        attempt.ready.completeExceptionally(attempt.failure!!)
        return true
    }

    @Synchronized fun timeout(attempt: Attempt): Boolean {
        if (current !== attempt || attempt.phase != Phase.PENDING) return false
        return fail(attempt, java.util.concurrent.TimeoutException("foreground service readiness"), "timeout")
    }

    @Synchronized fun stop(expected: Attempt? = null) {
        val attempt = current ?: return
        if (expected != null && current !== expected) return
        // Keep a rejection latched until an explicit retry; teardown is not a new launch.
        if (attempt.phase == Phase.FAILED) return
        attempt.phase = Phase.STOPPED
        attempt.ready.completeExceptionally(ForegroundStartException("stopped",
            IllegalStateException("前台服务已停止")))
    }
}
