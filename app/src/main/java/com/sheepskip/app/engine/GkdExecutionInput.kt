package com.sheepskip.app.engine

import li.gkd.app.matching.input.ForegroundDecision
import li.gkd.app.matching.input.ForegroundIdentity
import li.gkd.app.matching.input.ForegroundSource
import li.gkd.app.matching.input.ForegroundWindowTracker
import li.gkd.app.matching.input.MatchInput
import li.gkd.app.matching.input.MatchInputStream
import li.gkd.app.matching.input.MatchTimingPolicy
import li.gkd.app.util.monotonicTimeMillis

/** Metadata proof used only for the conflicting-launcher fast path, never event-source matching. */
internal data class GkdActiveAppWindow(
    val id: Int, val application: Boolean, val active: Boolean, val focused: Boolean,
    val primaryDisplay: Boolean = true,
) {
    companion object {
        fun select(windows: List<GkdActiveAppWindow>): Int? = windows
            .filter { it.primaryDisplay && (it.active || it.focused) }.singleOrNull()
            ?.takeIf { it.id >= 0 && it.application && it.active && it.focused }?.id
    }
}

/** AndroidMatchHost's page/window admission boundary. Callers serialize through the host lock. */
internal class GkdExecutionInput(
    initial: ForegroundIdentity = ForegroundIdentity("com.android.systemui"),
    private val now: () -> Long = ::monotonicTimeMillis,
    diagnostics: li.gkd.app.matching.diagnostics.MatchDiagnostics? = null,
    private val invalidate: () -> Unit,
) {
    val inputs = MatchInputStream(initial, now, capture = { diagnostics?.enabled == true },
        record = { before, input, decision -> diagnostics?.recordInput(before, input, decision) })
    private var windows = ForegroundWindowTracker()
    var page: Any = Any()
        private set
    var latestState: Any = Any()
        private set
    /** External transition identity, never renewed by root/source results or repeated state noise. */
    var confirmationBoundary: Any = Any()
        private set

    fun windowEvidenceChanged() {
        confirmationBoundary = Any()
        invalidatePage()
    }
    private var latestStateTime: Long? = null
    val foreground: ForegroundDecision get() = inputs.foregroundSnapshot()
    private var appReentered = false

    fun takeAppReentry(): Boolean = appReentered.also { appReentered = false }

    fun invalidatePage() {
        page = Any()
        invalidate()
    }

    private fun observe(source: ForegroundSource, identity: ForegroundIdentity,
        windowId: Int, policy: MatchTimingPolicy, sourceTime: Long? = null,
        activeRootLauncherAppId: String? = null): ForegroundDecision {
        val result = inputs.accept(MatchInput.Foreground(source, identity, windowId, activeRootLauncherAppId),
            policy, sourceTime)
        val decision = checkNotNull(result.foreground)
        appReentered = appReentered || decision.appReentered
        // AndroidForegroundState invalidates pending work here; confirmed page transitions
        // are applied by the rule-snapshot owner.
        if (decision.pending != null && result.cancelWork) invalidatePage()
        return decision
    }

    fun windowState(windowId: Int, appId: String, activity: String?, sourceTime: Long,
        policy: MatchTimingPolicy) {
        // A later transition to the recorder replaces pending; discard conflicting evidence now.
        snapshotRoot?.let { old ->
            if ((appId == old.pkg && activity != null && activity != old.activity) ||
                (windowId == old.window && appId != old.pkg)) forgetSnapshotRoot()
        }
        latestState = Any()
        latestStateTime = sourceTime
        val foreground = foreground
        val identity = activity?.let { ForegroundIdentity(appId, it) }
            ?: windows.knownIdentity(windowId, appId)
            ?: foreground.pending?.takeIf { it.appId == appId }
            ?: foreground.confirmed.takeIf { it.appId == appId }
            ?: ForegroundIdentity(appId)
        val previousPending = foreground.pending
        val windowChanged = windows.observeState(windowId, identity)
        if (windowId >= 0) {
            snapshotWindowTimes[windowId] = now()
            if (snapshotWindowTimes.size > 64) snapshotWindowTimes.remove(snapshotWindowTimes.minBy { it.value }.key)
        }
        if (windowChanged) invalidatePage()
        if (activity != null) observe(ForegroundSource.Accessibility, identity, windowId, policy, sourceTime)
        if (windowChanged || previousPending != this.foreground.pending) confirmationBoundary = Any()
    }

    fun isStale(sourceTime: Long): Boolean = latestStateTime?.let { sourceTime < it } == true

    val windowKnown: Boolean get() = windows.identity != null
    val currentWindowApp: String? get() = windows.identity?.appId

    fun isCurrentWindow(windowId: Int, appId: String?): Boolean =
        windows.isCurrentKnownWindow(windowId, appId)

    fun knownWindowApp(windowId: Int): String? = windows.knownAppId(windowId)

    /** Metadata only, for an explicitly captured and focused live window, never match admission. */
    fun snapshotActivity(appId: String, windowId: Int): String? {
        val observed = snapshotWindowTimes[windowId] ?: return null
        return windows.knownIdentity(windowId, appId)?.activityId?.takeIf { now() - observed in 0L..120_000L }
    }
    private val snapshotWindowTimes = mutableMapOf<Int,Long>()

    /** Only actual active-window metadata can confirm a blocked SystemUI with no readable root. */
    fun acceptBlockedSystemUi(expectedPage: Any, windowId: Int, policy: MatchTimingPolicy): Boolean {
        if (page !== expectedPage || windowId < 0 || windows.knownAppId(windowId) != "com.android.systemui") return false
        if (foreground.pending?.appId?.let { it != "com.android.systemui" } == true) return false
        val identity = windows.knownIdentity(windowId, "com.android.systemui") ?: return false
        if (windows.observeState(windowId, identity)) invalidatePage()
        return observe(ForegroundSource.ActiveWindow, identity, windowId, policy).pending == null
    }

    fun acceptSource(expectedPage: Any, expectedState: Any, sourceTime: Long,
        windowId: Int, appId: String, policy: MatchTimingPolicy): Boolean {
        if (page !== expectedPage || latestState !== expectedState || isStale(sourceTime)) return false
        val foreground = foreground
        if (appId != foreground.confirmed.appId && appId != foreground.pending?.appId) return false
        // Sources cannot establish a new window. Only state metadata or an active root can.
        if (!isCurrentWindow(windowId, appId)) return false
        val decision = observe(ForegroundSource.Nodes,
            ForegroundIdentity(appId, windows.identity?.activityId), windowId, policy)
        return decision.pending == null && decision.confirmed.appId == appId
    }

    private var snapshotRoot: SnapshotRoot? = null

    /** One handoff per confirmed root. Pausing the guard must not transfer its pending work. */
    fun takeSnapshotRoot(recorder: String, launcher: String? = null): SnapshotRoot? {
        val old = snapshotRoot ?: return null
        snapshotRoot = null
        val pending = foreground.pending
        if (pending != null && pending.appId != recorder && pending.appId != launcher && pending.appId != "com.android.systemui" &&
            (pending.appId != old.pkg || pending.activityId != old.activity)) return null
        return old.takeIf { windows.knownIdentity(it.window, it.pkg)?.activityId == it.activity }
    }

    fun forgetSnapshotRoot() { snapshotRoot = null }

    fun acceptRoot(expectedPage: Any, windowId: Int, appId: String,
        policy: MatchTimingPolicy, rememberForSnapshot: Boolean = false,
        activeWindowId: Int? = null, launcherAppId: String? = null): Boolean {
        if (page !== expectedPage) return false
        if (windows.observeRoot(windowId, appId, foreground.confirmed)) invalidatePage()
        val identity = windows.identity ?: return false
        // AndroidMatchHost confirms a blocked SystemUI active window through ActiveWindow
        // evidence, not repeated content nodes from the application underneath it.
        val launcherProof = launcherAppId?.takeIf { it.isNotBlank() && windowId >= 0 &&
            activeWindowId == windowId && foreground.pending?.appId == it &&
            foreground.confirmed.appId == appId && appId != it && appId != "com.android.systemui" }
        val source = if (appId == "com.android.systemui" || launcherProof != null)
            ForegroundSource.ActiveWindow else ForegroundSource.Nodes
        val decision = observe(source, identity, windowId, policy, activeRootLauncherAppId = launcherProof)
        val accepted = decision.pending == null && decision.confirmed.appId == appId
        if (rememberForSnapshot) {
            val activity = identity.activityId
            snapshotRoot = if (accepted && windowId >= 0 && identity == decision.confirmed && activity != null)
                SnapshotRoot(appId, windowId, activity, now()) else null
        }
        return accepted
    }

    /** The active application window must also be the one confirmed by the foreground tracker. */
    fun capturePackage(windowId: Int): String? = foreground.takeIf {
        it.pending == null && isCurrentWindow(windowId, it.confirmed.appId)
    }?.confirmed?.appId

    /** Recording uses the confirmed window, never the legacy engine's remembered Activity. */
    fun captureActivity(appId: String, windowId: Int): String? =
        foreground.takeIf { it.pending == null && it.confirmed.appId == appId &&
            isCurrentWindow(windowId, appId) }?.confirmed?.activityId

    fun pause(retainWindows: Boolean = false) {
        confirmationBoundary = Any()
        invalidatePage()
        latestState = Any()
        // Native AndroidMatchHost keeps associations for its service connection. A screen/
        // payment pause drops node/page ownership, not evidence about already observed windows.
        if (!retainWindows) {
            windows = ForegroundWindowTracker()
            snapshotWindowTimes.clear()
            forgetSnapshotRoot()
        }
    }
}
