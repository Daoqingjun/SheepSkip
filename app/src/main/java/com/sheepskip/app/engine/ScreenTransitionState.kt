package com.sheepskip.app.engine

/** Event delivery only: no rule selection, page resets or node reads. Shared by both native hosts. */
internal object NativeEventSubscription {
    private const val WINDOWS = android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
        android.view.accessibility.AccessibilityEvent.TYPE_WINDOWS_CHANGED

    fun mask(interactive: Boolean, paymentQuiet: Boolean, manualRead: Boolean, clicks: Boolean): Int = when {
        !interactive -> 0
        paymentQuiet && !manualRead -> WINDOWS
        else -> WINDOWS or android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
            if (clicks) android.view.accessibility.AccessibilityEvent.TYPE_VIEW_CLICKED else 0
    }
}

/**
 * Screen-only cancellation identity; unrelated to rule windows, quotas or cooldowns.
 * The desired state is visible immediately, but cleanup/wake work is coalesced onto
 * the engine queue. Even off -> on while a read is running invalidates that read.
 */
internal class ScreenTransitionState(
    private val enqueue: (Runnable) -> Unit,
    private val apply: (Boolean, Long) -> Unit,
) {
    @Volatile var interactive: Boolean = false
        private set
    @Volatile var revision: Long = 0L
        private set
    private var queued = false
    private val drain = Runnable {
        val state = synchronized(this) {
            queued = false
            interactive to revision
        }
        apply(state.first, state.second)
    }

    @Synchronized fun submit(on: Boolean) {
        if (interactive == on) return
        interactive = on
        revision++
        if (!queued) {
            queued = true
            enqueue(drain)
        }
    }

    fun isCurrent(expected: Long): Boolean = interactive && revision == expected
}
