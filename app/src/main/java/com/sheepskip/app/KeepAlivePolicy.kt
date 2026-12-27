package com.sheepskip.app

/** Pure decisions shared by recovery paths; elapsed clocks may reset across reboot. */
internal object KeepAlivePolicy {
    fun acceptCallback(active: Long, callback: Long): Boolean = active == callback
    fun allowWake(now: Long, last: Long, reason: String, previousReason: String?): Boolean =
        reason != previousReason || now < last || now - last >= 1_000L
    fun allowGrantRetry(now: Long, last: Long, sameChannel: Boolean, userEvent: Boolean): Boolean =
        last == 0L || now < last || !sameChannel || now - last >= if (userEvent) 2_000L else 600_000L
    /** A live uid0 Binder is rechecked on bounded lifecycle events, independent of old grant markers. */
    @Suppress("UNUSED_PARAMETER")
    fun allowRootSetup(rootKnown: Boolean, reason: String, hasWss: Boolean, preparedBefore: Boolean): Boolean =
        rootKnown && reason in setOf("app_start", "activity_resume", "channel_connected",
            "root_server_connected", "user_unlocked", "guard_restart")

}

internal data class RecoveryPermit(val allowed: Boolean, val retryAfterMs: Long = 0L, val reason: String = "allowed")

/** One budget for automatic recovery actions, not for reads or explicit user commands. */
internal class RecoveryBudget {
    private val attempts = java.util.ArrayDeque<Long>()
    private var blockedUntil = 0L
    private var lastClock = -1L

    @Synchronized fun acquire(now: Long): RecoveryPermit {
        if (lastClock > now) clear()
        lastClock = now
        while (attempts.isNotEmpty() && now - attempts.first >= WINDOW_MS) attempts.removeFirst()
        if (now < blockedUntil) return RecoveryPermit(false, blockedUntil - now,
            if (attempts.size >= MAX_ATTEMPTS) "circuit_open" else "backoff")
        if (attempts.size >= MAX_ATTEMPTS) {
            blockedUntil = maxOf(blockedUntil, attempts.first + WINDOW_MS, attempts.last + CIRCUIT_MS)
            return RecoveryPermit(false, maxOf(0L, blockedUntil - now), "circuit_open")
        }
        attempts.addLast(now)
        blockedUntil = if (attempts.size == MAX_ATTEMPTS)
            maxOf(now + CIRCUIT_MS, attempts.first + WINDOW_MS)
        else now + BACKOFF_MS[attempts.size - 1]
        return RecoveryPermit(true)
    }

    @Synchronized fun clear() {
        attempts.clear()
        blockedUntil = 0L
        lastClock = -1L
    }

    @Synchronized fun snapshot(): Pair<List<Long>, Long> = attempts.toList() to blockedUntil

    @Synchronized fun restore(times: List<Long>, until: Long, now: Long) {
        clear()
        if (times.any { it < 0L || it > now } || until < 0L) return
        attempts.addAll(times.filter { now - it < WINDOW_MS }.sorted().takeLast(MAX_ATTEMPTS))
        blockedUntil = if (attempts.isEmpty()) 0L else until.coerceAtMost(now + WINDOW_MS)
        lastClock = now
    }

    companion object {
        const val WINDOW_MS = 600_000L
        const val CIRCUIT_MS = 300_000L
        const val MAX_ATTEMPTS = 3
        private val BACKOFF_MS = longArrayOf(2_000L, 6_000L)
    }
}
