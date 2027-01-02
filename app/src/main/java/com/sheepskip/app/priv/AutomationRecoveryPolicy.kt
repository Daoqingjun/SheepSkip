package com.sheepskip.app.priv

import java.util.concurrent.TimeoutException

/** A failed framework connection is not a user OFF command. At most two retries per start. */
internal class AutomationRecoveryPolicy {
    private var retries = 0

    @Synchronized fun reset() { retries = 0 }

    class ChannelStartFailure(cause: Throwable) : Exception(cause.message, cause)

    @Synchronized fun nextDelay(error: Throwable, allowed: Boolean): Long? {
        if (!allowed || (!isConnectionTimeout(error) && error !is ChannelStartFailure)) return null
        val next = when (retries) { 0 -> 2_000L; 1 -> 6_000L; else -> return null }
        retries++
        return next
    }

    companion object {
        fun isConnectionTimeout(error: Throwable): Boolean = generateSequence(error) { it.cause }
            .take(8).any { it is TimeoutException && it.message?.contains("UiAutomation") == true }
    }
}
