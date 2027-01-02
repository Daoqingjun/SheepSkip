package com.sheepskip.app.engine

import android.accessibilityservice.AccessibilityService
import android.content.pm.ApplicationInfo
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.sheepskip.app.data.NativeCacheReason
import com.sheepskip.app.diagnosticConfig
import com.sheepskip.app.data.RunLog
import com.sheepskip.app.data.Settings
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import li.gkd.app.matching.ForegroundRuleSnapshot
import li.gkd.app.matching.MatchCoordinator
import li.gkd.app.matching.MatchExecutionState
import li.gkd.app.matching.MatchInvalidationReason
import li.gkd.app.matching.MatchWork
import li.gkd.app.matching.action.ActionPerformer
import li.gkd.app.matching.diagnostics.MatchEventBatch
import li.gkd.app.matching.diagnostics.MatchNodeRole
import li.gkd.app.matching.diagnostics.MatchStage
import li.gkd.app.matching.input.A11yEvent
import li.gkd.app.matching.input.CONTENT_CHANGED
import li.gkd.app.matching.input.MatchEventKey
import li.gkd.app.matching.input.MatchEventKind
import li.gkd.app.matching.input.STATE_CHANGED
import li.gkd.app.matching.input.appChangeTime
import li.gkd.app.matching.input.foregroundRulesFlow
import li.gkd.app.matching.input.isUseful
import li.gkd.app.matching.query.A11yQueryContext
import li.gkd.app.matching.query.CandidatePaths
import li.gkd.app.matching.query.MatchNodeReadUnavailable
import li.gkd.app.matching.query.MatchNodeReader
import li.gkd.app.matching.query.MatchQueryIncomplete
import li.gkd.app.matching.query.MatchQueryIncompleteReason
import li.gkd.app.matching.query.RuleQueryNodes
import li.gkd.app.matching.query.isExpired
import li.gkd.app.matching.query.setGeneratedTime
import li.gkd.app.matching.retainUnaffectedExecution
import li.gkd.app.model.ActionResult
import li.gkd.app.model.AppInfo
import li.gkd.app.rule.ResolvedRule
import li.gkd.app.rule.RuleMatchEnvironment
import li.gkd.app.rule.RuleRuntime
import li.gkd.app.rule.RuleSummary
import li.gkd.app.rule.TopActivity
import li.gkd.app.util.monotonicTimeMillis

/**
 * Adapted from GKD 301e7e0 AndroidMatchHost: bounded event batching, independent source/root
 * acquisition, page-owned nodes and native serial matching. Product settings/records stay here.
 * Query follow-ups, forced windows and event-cache invalidation follow AndroidMatchHost.
 * Product pauses still invalidate all pending work.
 */
internal class GkdExecutionHost(
    private val service: android.content.Context,
    private val settings: Settings,
    private val repo: RuleRepository,
    private val allowed: () -> Boolean,
    private val selectedInputMethod: () -> String,
    private val actionAllowed: (Rule, AccessibilityNodeInfo) -> Boolean,
    private val completed: (Rule, TopActivity, ActionResult, String, String) -> Unit,
    private val readRoot: () -> AccessibilityNodeInfo? = { (service as AccessibilityService).rootInActiveWindow },
    private val readWindows: () -> List<android.view.accessibility.AccessibilityWindowInfo> = { (service as AccessibilityService).windows },
    private val actionContext: kotlin.coroutines.CoroutineContext = kotlin.coroutines.EmptyCoroutineContext,
    private val confirmedWindow: (String, Int) -> Unit = { _, _ -> },
    private val ownActivityVisible: () -> Boolean = { com.sheepskip.app.data.AppState.mainActivityVisibility.isVisible },
    private val operationAllowed: () -> Boolean = allowed,
) : AutoCloseable {
    companion object {
        // Enabled for the authorized native-chain device candidate. Legacy execution stays inactive;
        // limited platform validation does not imply complete upstream behavioral equivalence.
        const val READY_FOR_DEVICE = true
    }

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val eventDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val coordinator = MatchCoordinator(scope, Dispatchers.Default,
        onDiagnosticCapture = { com.sheepskip.app.data.LogArchives.captured(service, it) },
        foregroundSnapshot = ::diagnosticForeground,
        onFailure = {
        RunLog.w("GKD execution failed: ${it.javaClass.simpleName}: ${it.message}")
    })
    private val reader = MatchNodeReader(coordinator.diagnostics, android.os.Looper.getMainLooper().thread)
    private val input = GkdExecutionInput(invalidate = {
        coordinator.invalidate(MatchInvalidationReason.ForegroundConflict)
    }, diagnostics = coordinator.diagnostics)
    private val runtime = RuleRuntime(cancelPending = coordinator::cancelRuleDelays,
        environment = { RuleMatchEnvironment(launcher, systems) })
    private val appInfos = hashMapOf<String, AppInfo?>()
    @Volatile private var systems = emptySet<String>()
    private val launcher = service.packageManager.resolveActivity(
        android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_HOME), 0
    )?.activityInfo?.packageName.orEmpty()
    private var catalog: GkdExecutionCatalog? = null
    private var summary = RuleSummary()
    private var snapshot = ForegroundRuleSnapshot(blockMatch = true)
    private var revision = -1
    private var definitionGeneration = Any()
    // Published only after background catalog/configuration checks; ingress never queries PM.
    private val contentDemand = linkedMapOf<String, Boolean>()
    private var suspended = true
    private val foregroundState = GkdForegroundRuleState()
    private var appRecordSession = java.util.UUID.randomUUID().toString()
    private var activityRecordSession = appRecordSession
    @Volatile private var closed = false
    private data class PageNode(val page: Any, val node: AccessibilityNodeInfo, val eventId: Long? = null,
        val windowId: Int = node.windowId, val sourceTime: Long = 0L) {
        @Volatile var queued = false
        // Carry the one protected turn through coalescing until the query takes this source.
        var protectArticleEntry = false
    }
    private var rootNode: PageNode? = null
    private var blockedWindowPage: Any? = null
    @Volatile private var pendingSource: PageNode? = null
    @Volatile private var articleHandoff: ArticleMenuHandoff? = null
    @Volatile private var articleMenuTail: ArticleMenuHandoff? = null
    private var articlePaths: CandidatePaths? = null
    @Volatile private var autoplayHandoff: AutoplayHandoff? = null
    @Volatile private var articleFeedback: ArticleFeedback? = null
    private var queryRoot: PageNode? = null
    private var rootRequest: Job? = null
    private var rootRequestPage: Any? = null
    private var rootRequestEvidence: Any? = null
    private var rootRequestEventId: Long? = null
    private val contentQueryGate = GkdContentQueryGate()
    private var windowObservationJob: Job? = null
    private var queryRoute: GkdQueryRoute? = null
    private var evidenceTop = TopActivity("")
    private var evidenceAllowed = false
    private val context = A11yQueryContext(getRoot = { queryRootNode() }, nodeReader = reader,
        diagnostics = coordinator.diagnostics, onReadOperation = { queryRoute?.record(it) },
        onAttributeRead = { node, name, value, _ ->
            if (RunLog.isEnabled() && evidenceAllowed && !closed && !node.isPassword && !node.isEditable &&
                node.packageName?.toString() == evidenceTop.appId) {
                com.sheepskip.app.data.RunEvidence.record(evidenceTop.appId, node.windowId, node.hashCode(),
                    "attribute", name, value)
            }
        })
    private var sourceEpoch = Any()
    private val foregroundConfirmation = GkdForegroundConfirmation(scope,
        effective = { !closed && allowed() },
        needsConfirmation = { synchronized(lock) {
            suspended || input.foreground.pending != null || !input.windowKnown ||
                (rootNode?.page !== input.page && blockedWindowPage !== input.page)
        } },
        readRoot = { requestRoot()?.join() })

    private fun diagnosticForeground(): li.gkd.app.matching.diagnostics.ForegroundDebugState {
        val power = service.getSystemService(android.os.PowerManager::class.java)
        val keyguard = service.getSystemService(android.app.KeyguardManager::class.java)
        val config = (service as? AccessibilityService)?.serviceInfo?.diagnosticConfig()
        return li.gkd.app.matching.diagnostics.ForegroundDebugState(
            interactive = power?.isInteractive == true,
            locked = keyguard?.isKeyguardLocked != false,
            serviceMode = if (service is AccessibilityService) 1 else 2,
            foreground = synchronized(lock) { input.foreground },
            serviceEffective = !closed && allowed(),
            subscribedEventTypes = config?.eventTypes,
            serviceConfig = config,
        )
    }

    private fun confirmForeground() {
        synchronized(lock) {
            if (closed || !allowed() || catalog == null || revision != settings.revision.intValue) return
            foregroundConfirmation.start(input.confirmationBoundary, coordinator.policy.value)
        }
    }

    init {
        coordinator.attach(this)
        com.sheepskip.app.data.LogArchives.attach(coordinator)
    }

    private fun diagnostic(stage: String, reason: String, pkg: String? = null,
        ruleId: String? = null, vararg fields: Pair<String, Any?>) {
        if (!RunLog.isEnabled()) return
        val boundary = fields.filter { it.first == "eventType" || it.first == "windowId" || it.first == "activity" }
            .joinToString(":") { it.second.toString() }
        RunLog.sampleEvent("gkd:$stage:$pkg:$ruleId:$reason:$boundary".take(256), 2_000L, stage,
            "pkg" to pkg, "ruleId" to ruleId, "reason" to reason, "native" to true, *fields)
    }

    private fun observedRule(rule: ResolvedRule, reason: String, matched: Boolean, result: ActionResult?,
        catalog: GkdExecutionCatalog, top: TopActivity, queryId: Long) {
        val model = catalog.identities[rule] ?: return
        if (result != null) {
            if (result.position != null) RunLog.event("action.position", "pkg" to top.appId, "ruleId" to model.id,
                "action" to result.action, "success" to result.result, "activity" to top.activityId,
                "x" to result.position.first, "y" to result.position.second, "engineRunId" to queryId)
            // Successful actions are logged by completed; failed actions never reach that callback.
            if (!result.result) RunLog.event("action.result", "pkg" to top.appId, "ruleId" to model.id,
                "action" to result.action, "success" to false, "method" to "gkd_native",
                "activity" to top.activityId, "reason" to result.outcomeReason, "engineRunId" to queryId)
        } else diagnostic("native.rule", reason, top.appId, model.id,
            "matched" to matched, "activity" to top.activityId, "engineRunId" to queryId)
    }

    @Synchronized
    private fun info(pkg: String): AppInfo? = appInfos.getOrPut(pkg) {
        runCatching {
            val pi = service.packageManager.getPackageInfo(pkg, 0)
            val app = pi.applicationInfo
            val system = app != null && app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            if (system) systems = systems + pkg
            @Suppress("DEPRECATION")
            AppInfo(pkg, pkg, if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt() else pi.versionCode,
                pi.versionName, system, pi.lastUpdateTime, false, 0)
        }.getOrNull()
    }

    private fun enabled(pkg: String, model: Rule) = settings.isRuleEnabled(pkg, model, repo)

    /** Package-manager Binder reads and graph construction never hold the foreground lock. */
    private fun prepareCatalog(pkg: String) {
        if (!repo.loaded) return
        info(pkg)
        val nextRevision = settings.revision.intValue
        val expectedGeneration = synchronized(lock) {
            if (catalog != null && revision == nextRevision) return
            definitionGeneration
        }
        val source = repo.nativeSnapshot()
        val next = GkdExecutionCatalog(source.sources, source.models, runtime, ::info, ::enabled,
            nativeDocuments = listOfNotNull(source.local, source.brand),
            globalSplashEnabledApps = settings.explicitGlobalSplashApps(),
            customSplashLabels = settings.customSplashLabels(),
            launchableSystemApps = repo.launchableSystemApps)
        val definitions = next.definitions
        synchronized(lock) {
            if (closed || definitionGeneration !== expectedGeneration || nextRevision != settings.revision.intValue) return
            definitions.retainUnaffectedExecution(catalog?.definitions ?: summary)
            catalog = next
            revision = nextRevision
            contentDemand.clear()
        }
    }

    /** Package checks may consult the repository/PM and therefore run only on the consumer lane. */
    private fun refreshContentDemand(pkg: String): Boolean? {
        val (expected, expectedRevision) = synchronized(lock) {
            if (!repo.loaded || revision != settings.revision.intValue) return null
            contentDemand[pkg]?.let { return it }
            (catalog ?: return null) to revision
        }
        val demand = !matchBlocked(pkg) && expected.hasMatchDemand(pkg)
        return synchronized(lock) {
            if (closed || catalog !== expected || revision != expectedRevision || revision != settings.revision.intValue) null
            else {
                if (contentDemand.size >= 128 && pkg !in contentDemand) contentDemand.remove(contentDemand.keys.first())
                contentDemand[pkg] = demand
                demand
            }
        }
    }

    private fun matchBlocked(pkg: String) = pkg.isBlank() || pkg == service.packageName ||
        pkg == launcher || pkg == "com.android.systemui" || settings.blocksScopedMatch(pkg) ||
        !settings.isAppEnabled(pkg) || settings.isWhitelisted(pkg)

    /** No platform reads or rule rebuilding; unknown/stale configuration remains confirmation-only. */
    private fun contentAdmission(pkg: String, windowId: Int): GkdContentAdmission = synchronized(lock) {
        if (closed) return@synchronized GkdContentAdmission.IGNORE
        val fresh = repo.loaded && catalog != null && revision == settings.revision.intValue
        val confirmed = !suspended && input.foreground.pending == null &&
            input.foreground.confirmed.appId == pkg && input.isCurrentWindow(windowId, pkg) &&
            (rootNode?.page === input.page || blockedWindowPage === input.page)
        val demand = if (fresh) contentDemand[pkg] else null
        val snapshotDemand = if (fresh && confirmed &&
            snapshot.ruleSummary.appIdToRules === catalog?.definitions?.appIdToRules &&
            snapshot.topActivity.appId == pkg && snapshot.topActivity.activityId == input.foreground.confirmed.activityId)
            snapshot.currentRules.isNotEmpty() else null
        GkdContentAdmission.decide(demand, confirmed, snapshotDemand)
    }

    /** Safe to call before event copying on either input channel. Never drops transition evidence. */
    fun acceptsContentEvent(pkg: String?, windowId: Int): Boolean =
        pkg.isNullOrBlank() || contentAdmission(pkg, windowId) != GkdContentAdmission.IGNORE

    /** The reset/retain ordering follows AndroidForegroundState.applyTopActivity. */
    private fun update(): ForegroundRuleSnapshot {
        val decision = input.foreground
        val pkg = decision.confirmed.appId
        val activity = decision.confirmed.activityId
        val old = snapshot
        val reentered = input.takeAppReentry()
        val changed = old.topActivity.appId != pkg || old.topActivity.activityId != activity || reentered
        val currentCatalog = catalog ?: return old
        val definitionsChanged = old.ruleSummary.appIdToRules !== currentCatalog.definitions.appIdToRules
        if (changed || definitionsChanged || suspended || foregroundState.screenResetPending) {
            val next = currentCatalog.summary(pkg)
            val value = ForegroundRuleSnapshot(TopActivity(pkg, activity),
                blockMatch = matchBlocked(pkg), ruleSummary = next)
            val time = runtime.now()
            if (changed || foregroundState.screenResetPending) input.invalidatePage()
            if (foregroundState.apply(runtime, currentCatalog.definitions, old, value,
                    reentered, changed, definitionsChanged, time)) {
                appChangeTime = time
                appRecordSession = java.util.UUID.randomUUID().toString()
                activityRecordSession = appRecordSession
            } else if (changed) {
                activityRecordSession = java.util.UUID.randomUUID().toString()
            }
            autoplayHandoff = null
            summary = next
            snapshot = value
            foregroundRulesFlow.value = value
            suspended = false
            coordinator.updateRules(value)
            diagnostic("native.foreground", if (value.currentRules.isEmpty()) value.emptyReason else "confirmed", pkg,
                fields = arrayOf("activity" to activity, "count" to value.currentRules.size,
                    "foregroundPkg" to decision.confirmed.appId, "status" to decision.reason.wireValue))
            if (RunLog.isEnabled()) {
                // Metadata only: disabled models never enter native definitions; report those exclusions here.
                currentCatalog.diagnosticModelsFor(pkg).forEach { model ->
                    if (!enabled(pkg, model)) diagnostic("native.rule", "switch_or_disabled", pkg, model.switchId,
                        "activity" to activity, "allowed" to false, "subscriptionId" to model.nativeSubscriptionId)
                }
                val active = value.currentRules.toSet()
                next.appIdToRules[pkg].orEmpty().filter { it !in active }.forEach { rule ->
                    currentCatalog.identities[rule]?.let { model ->
                        diagnostic("native.rule", "activity_or_scope_excluded", pkg, model.id, "activity" to activity)
                    }
                }
            }
        }
        return snapshot
    }

    /** Inspect only detached window metadata, on the bounded platform reader. */
    private fun readWindowMetadata(): List<GkdObservedWindow> {
        val windows = readWindows()
        return try {
            windows.map { window ->
                val bounds = android.graphics.Rect().also(window::getBoundsInScreen)
                GkdObservedWindow(window.id, window.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION,
                    window.isActive, window.isFocused, window.layer,
                    GlobalSplashPolicy.Box(bounds.left, bounds.top, bounds.right, bounds.bottom),
                    Build.VERSION.SDK_INT < 30 || window.displayId == Display.DEFAULT_DISPLAY)
            }.sortedBy { it.id }
        } finally {
            @Suppress("DEPRECATION")
            windows.forEach { it.recycle() }
        }
    }

    /** One metadata read in flight; another transition falls back instead of queuing more probes. */
    private fun observeWindowSignal(signal: GkdWindowSignal): Boolean {
        val job = synchronized(lock) {
            if (input.windowObservationPending) {
                input.rejectWindowObservation(coordinator.policy.value)
                windowObservationJob?.cancel()
                return false
            }
            if (closed || suspended || !allowed() || windowObservationJob?.isCompleted == false ||
                input.foreground.pending != null || catalog == null || revision != settings.revision.intValue ||
                signal.state && signal.activity != null || signal.windowId < 0) return false
            val root = rootNode?.takeIf { it.page === input.page }?.node ?: return false
            val owner = input.foreground.confirmed.appId
            val currentId = root.windowId
            if (!input.isCurrentWindow(currentId, owner) || signal.windowId == currentId ||
                owner == service.packageName || owner == launcher || owner == "com.android.systemui") return false
            val observation = input.beginWindowObservation(signal)
            scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                fun finish(harmless: Boolean, reason: String) {
                    val fallback = synchronized(lock) {
                        if (!input.isWindowObservationCurrent(observation)) return
                        if (closed || !allowed()) {
                            input.rejectWindowObservation(coordinator.policy.value)
                            return
                        }
                        if (harmless) {
                            input.finishWindowObservation(observation)
                            diagnostic("native.window", "background_window_ignored", signal.pkg,
                                fields = arrayOf("windowId" to signal.windowId, "foregroundPkg" to owner))
                            false
                        } else {
                            input.rejectWindowObservation(coordinator.policy.value)
                            diagnostic("native.window", reason, signal.pkg, fields = arrayOf("windowId" to signal.windowId))
                            true
                        }
                    }
                    if (fallback) {
                        prepareCatalog(signal.pkg ?: owner)
                        if (signal.state) requestRoot(byEvent = true)
                        confirmForeground()
                    }
                }
                try {
                    val harmless = reader.query {
                        reader.read(coordinator.policy.value.rootWaitMillis, name = "WindowEvidence", page = observation.page) {
                            val before = readWindowMetadata()
                            if (!GkdObservedWindow.preservesForeground(currentId, signal.windowId, before, signal.removedOnly)) false
                            else {
                                val after = readWindowMetadata()
                                before == after && GkdObservedWindow.preservesForeground(currentId, signal.windowId, after, signal.removedOnly)
                            }
                        }
                    }
                    finish(harmless, "window_confirmation_required")
                } catch (error: MatchNodeReadUnavailable) {
                    finish(false, error.reason.wireValue)
                } catch (error: CancellationException) {
                    finish(false, "window_observation_cancelled")
                    throw error
                } catch (_: Exception) {
                    finish(false, "window_evidence_unavailable")
                }
            }.also { windowObservationJob = it }
        }
        job.start()
        return true
    }

    // Called at ingress as well as admission; only copies local event metadata, never nodes.
    fun traceEvent(event: AccessibilityEvent, id: Long, reason: String, selectedId: Long? = id) {
        val diagnostics = coordinator.diagnostics
        if (!diagnostics.enabled) return
        diagnostics.record(0, li.gkd.app.matching.diagnostics.MatchStage.Root, reason,
            entrySource = "service_ingress", windowEvent = li.gkd.app.matching.diagnostics.MatchWindowEvent(
                event.eventType, event.windowId, event.contentChangeTypes,
                if (Build.VERSION.SDK_INT >= 28) event.windowChanges else null,
                event.eventTime, event.packageName?.toString(), event.className?.toString(), eventId = id),
            eventBatch = li.gkd.app.matching.diagnostics.MatchEventBatch(listOf(id), selectedId))
    }

    /** Called on the engine reception queue; no source/root Binder reads happen here. */
    fun event(event: AccessibilityEvent, activity: String?, current: GkdEventAdmission) {
        current.eventId?.let { traceEvent(event, it, "event_admitted") }
        fun filtered(reason: String) {
            current.eventId?.let { traceEvent(event, it, reason, null) }
        }
        if (closed) return filtered("host_closed")
        if (!current()) return filtered("event_invalidated")
        if (Build.VERSION.SDK_INT >= 33 && event.displayId != Display.DEFAULT_DISPLAY) return filtered("other_display")
        val epoch = synchronized(lock) { sourceEpoch }
        val pkg = event.packageName?.toString()
        // Own events use the upstream visibility-aware admission below. A feedback overlay
        // does not mean our Activity is foreground and must not pause another app's chain.
        // Launcher/SystemUI still supply foreground evidence, as in AndroidMatchHost.
        // A blocked surface is not an executor fallback and must not erase the return window.
        if (!allowed()) { diagnostic("native.event", "service_blocked", pkg); pause(); return filtered("service_blocked") }
        if (event.eventType == CONTENT_CHANGED && !acceptsContentEvent(pkg, event.windowId)) {
            diagnostic("native.event", "content_no_demand", pkg)
            return filtered("content_no_demand")
        }
        diagnostic("native.event", "received", pkg, fields = arrayOf(
            "eventType" to event.eventType, "windowId" to event.windowId,
            "eventClass" to event.className?.toString(), "activity" to activity, "eventId" to current.eventId))
        // WINDOWS_CHANGED supplies window evidence, not a selector source event.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            val foregroundChanges = AccessibilityEvent.WINDOWS_CHANGE_ACTIVE or AccessibilityEvent.WINDOWS_CHANGE_FOCUSED or
                AccessibilityEvent.WINDOWS_CHANGE_ADDED or AccessibilityEvent.WINDOWS_CHANGE_REMOVED
            if (event.windowChanges and foregroundChanges == 0) return filtered("window_change_ignored")
            val removedOnly = event.windowChanges == AccessibilityEvent.WINDOWS_CHANGE_REMOVED
            if (observeWindowSignal(GkdWindowSignal(event.windowId, pkg, null, event.eventTime,
                    state = false, removedOnly = removedOnly))) return filtered("window_signal_consumed")
            diagnostic("native.window", "window_evidence_changed", pkg,
                fields = arrayOf("windowId" to event.windowId, "status" to event.windowChanges.toString()))
            synchronized(lock) { input.windowEvidenceChanged() }
            confirmForeground()
            return filtered("window_evidence_only")
        }
        if (!event.isUseful()) return filtered("event_not_useful")
        val key = MatchEventKey(if (event.eventType == CONTENT_CHANGED) MatchEventKind.Content
            else MatchEventKind.WindowState, event.packageName.toString(), event.className.toString())
        synchronized(lock) {
            val now = monotonicTimeMillis()
            val accepted = input.inputs.acceptAccessibility(key, allowed(), service.packageName, ownActivityVisible(), selectedInputMethod(),
                    input.foreground.confirmed.appId, now - runtime.appChangeTime,
                    now - runtime.lastTriggerTime,
                    Build.VERSION.SDK_INT < 33 || event.displayId == Display.DEFAULT_DISPLAY,
                    event.recordCount, event.action, event.isFullScreen, coordinator.policy.value, event.eventTime)
            if (!accepted) {
                diagnostic("native.event", "input_filtered", pkg, fields = arrayOf(
                    "eventType" to event.eventType, "windowId" to event.windowId))
                return filtered("input_filtered")
            }
            if (event.eventType == STATE_CHANGED) {
                if (observeWindowSignal(GkdWindowSignal(event.windowId, pkg, activity, event.eventTime, state = true))) return filtered("window_signal_consumed")
                input.windowState(event.windowId, key.appId, activity, event.eventTime, coordinator.policy.value)
            }
        }
        if (event.eventType == STATE_CHANGED) confirmForeground()
        val owned = A11yEvent(key, event.eventTime, monotonicTimeMillis(), event,
            diagnosticEventId = current.eventId)
        current.defer(owned) {
            scope.launch(eventDispatcher) {
                try { consumeEvent(owned, current, epoch) }
                catch (error: CancellationException) { throw error }
                catch (error: Exception) { RunLog.w("GKD event failed: ${error.javaClass.simpleName}") }
            }
        }
    }

    private val operationSlot = java.util.concurrent.atomic.AtomicBoolean(false)

    /** At most one extra source read, with the same bounded reader and no matching work scheduled. */
    fun operation(event: AccessibilityEvent) {
        fun logging() = RunLog.isEnabled() || com.sheepskip.app.data.LogArchives.status.value.active
        if (closed || !logging() || !operationAllowed() || !operationSlot.compareAndSet(false, true)) return
        val pkg = event.packageName?.toString().orEmpty()
        val page = synchronized(lock) { snapshot.topActivity }
        if (pkg.isBlank() || pkg == service.packageName || pkg == selectedInputMethod() || settings.isWhitelisted(pkg)) {
            operationSlot.set(false)
            return
        }
        @Suppress("DEPRECATION") val copy = AccessibilityEvent.obtain(event)
        val claimed = java.util.concurrent.atomic.AtomicBoolean(false)
        val windowId = event.windowId
        val job = scope.launch {
            try {
                reader.query {
                    reader.read(timeoutMillis = 100, name = "UserOperation") {
                        if (claimed.compareAndSet(false, true)) try {
                            if (!closed && operationAllowed() && logging() &&
                                android.os.SystemClock.uptimeMillis() - copy.eventTime < 2_000)
                                com.sheepskip.app.data.recordUserOperation(copy) { !closed && operationAllowed() &&
                                    synchronized(lock) { snapshot.topActivity == page } }
                        } finally {
                            @Suppress("DEPRECATION") copy.recycle()
                            operationSlot.set(false)
                        }
                    }
                }
            } catch (_: MatchNodeReadUnavailable) {
                com.sheepskip.app.data.RunEvidence.record(pkg, windowId, 0, "operation", "target", "read_unavailable")
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                com.sheepskip.app.data.RunEvidence.record(pkg, windowId, 0, "operation", "target", "read_failed")
            }
        }
        job.invokeOnCompletion {
            if (claimed.compareAndSet(false, true)) {
                @Suppress("DEPRECATION") copy.recycle()
                operationSlot.set(false)
            }
        }
    }

    private suspend fun consumeEvent(event: A11yEvent, current: GkdEventAdmission, epoch: Any) {
        fun trace(reason: String) {
            if (!coordinator.diagnostics.enabled) return
            event.diagnosticEventId?.let { id -> coordinator.diagnostics.record(0,
                li.gkd.app.matching.diagnostics.MatchStage.Root, reason,
                entrySource = "event_read", eventBatch = li.gkd.app.matching.diagnostics.MatchEventBatch(listOf(id), id)) }
        }
        fun sourceRejected(reason: String, vararg fields: Pair<String, Any?>) {
            trace(reason)
            diagnostic("native.source", reason, event.key.appId, fields = fields)
        }
        trace("source_read_started")
        var contentCycle = false
        try {
            val start = synchronized(lock) {
                if (closed || epoch !== sourceEpoch || !current() || !allowed()) return trace("source_gate_closed")
                if (input.isStale(event.sourceTimeMillis)) return sourceRejected("stale_event")
                input.page to input.latestState
            }
            prepareCatalog(event.key.appId)
            val demand = refreshContentDemand(event.key.appId)
            val admission = contentAdmission(event.key.appId, event.windowId)
            if (event.key.kind == MatchEventKind.Content && admission == GkdContentAdmission.IGNORE) {
                return sourceRejected("content_no_demand")
            }
            // State events and unresolved content retain foreground proof, even without ad rules.
            synchronized(lock) {
                if (closed || epoch !== sourceEpoch || !current() || !allowed() || input.page !== start.first)
                    return trace("source_context_changed")
                contentCycle = event.key.kind == MatchEventKind.Content
                if (contentCycle) contentQueryGate.begin()
                requestRoot(byEvent = true, coalesceContent = contentCycle, eventId = event.diagnosticEventId)
            }
            confirmForeground()
            val available = if (event.key.kind == MatchEventKind.Content)
                admission == GkdContentAdmission.MATCH else demand == true
            if (!available || !allowed()) {
                return sourceRejected(if (!allowed()) "service_blocked"
                    else if (demand == null) "rules_unconfirmed" else "no_enabled_rules")
            }
            val node = readNode(start.first) { event.takeSource() } ?: return sourceRejected("source_unavailable")
            val queryPage = synchronized(lock) {
                if (closed || epoch !== sourceEpoch || !current() || !allowed() || node.packageName?.toString() != event.key.appId ||
                    !input.acceptSource(start.first, start.second, event.sourceTimeMillis,
                        node.windowId, event.key.appId, coordinator.policy.value)) {
                    return sourceRejected("source_context_rejected", "windowId" to event.windowId,
                        "freshWindowId" to node.windowId, "foregroundPkg" to input.foreground.confirmed.appId)
                }
                val value = update()
                if (value.skipConsumeEvent) {
                    value.currentRules.forEach { rule -> catalog?.identities?.get(rule)?.let { model ->
                        diagnostic("native.rule", rule.status.name, event.key.appId, model.id)
                    } }
                    null
                } else {
                    // update() may itself advance the page on first confirmation.
                    if (coordinator.diagnostics.enabled) pendingSource?.eventId?.let { previous ->
                        coordinator.diagnostics.record(0, MatchStage.Root, "pending_source_replaced",
                            entrySource = "event_read", eventBatch = MatchEventBatch(listOf(previous), event.diagnosticEventId))
                    }
                    pendingSource = PageNode(input.page, node, event.diagnosticEventId,
                        sourceTime = if (event.key.appId == "com.tencent.mm" && event.key.kind == li.gkd.app.matching.input.MatchEventKind.Content)
                            event.sourceTimeMillis else 0L).also { next ->
                        val previous = pendingSource
                        next.protectArticleEntry = previous?.protectArticleEntry == true &&
                            previous.page === next.page && previous.windowId == next.windowId
                    }
                    context.priorityInterrupt.sourceArrived()
                    input.page
                }
            }
            confirmedWindow(event.key.appId, node.windowId)
            if (queryPage == null) return trace("source_rules_inactive")
            synchronized(lock) {
                if (epoch !== sourceEpoch || !current() || input.page !== queryPage) return trace("source_page_changed")
                if (contentCycle) contentQueryGate.sourceRequested()
                request(byEvent = true, eventId = event.diagnosticEventId)
            }
        } catch (error: MatchNodeReadUnavailable) {
            sourceRejected(error.reason.wireValue)
            // A failed read is not a normal miss and cannot hand ownership to legacy matching.
        } catch (error: CancellationException) {
            trace("source_cancelled")
            throw error
        } catch (_: IllegalStateException) {
            sourceRejected("event_unavailable")
        } finally {
            trace("source_read_finished")
            if (contentCycle && contentQueryGate.finish()) synchronized(lock) {
                if (epoch === sourceEpoch && current()) request(byEvent = true, eventId = event.diagnosticEventId)
            }
        }
    }

    private suspend fun <T> readNode(page: Any, read: () -> T?): T? = reader.query {
        reader.read(coordinator.policy.value.rootWaitMillis, page = page, block = read)
    }

    private sealed interface ActiveRoot {
        data class Node(val node: AccessibilityNodeInfo, val activeWindowId: Int? = null) : ActiveRoot
        data class BlockedSystemUi(val windowId: Int) : ActiveRoot
    }

    private fun activeAppWindowId(windows: List<android.view.accessibility.AccessibilityWindowInfo>): Int? =
        GkdActiveAppWindow.select(windows.map {
            GkdActiveAppWindow(it.id, it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION,
                it.isActive, it.isFocused, Build.VERSION.SDK_INT < 30 || it.displayId == Display.DEFAULT_DISPLAY)
        })

    /** Same non-privileged active-window proof as AndroidMatchHost around blocked SystemUI. */
    private fun readActiveRoot(): ActiveRoot? {
        val launcherConflict = synchronized(lock) {
            launcher.isNotBlank() && input.foreground.pending?.appId == launcher &&
                input.foreground.confirmed.appId !in setOf(launcher, service.packageName, "com.android.systemui")
        }
        if (launcherConflict) {
            // Only on this conflict: pair the root with unambiguous active/focus metadata
            // before AND after the read. No source node or cached root carries this proof.
            val proof = runCatching {
                val windows = readWindows()
                val id = activeAppWindowId(windows) ?: return@runCatching null
                val node = windows.single { it.id == id }.root ?: return@runCatching null
                if (node.windowId != id || activeAppWindowId(readWindows()) != id) return@runCatching null
                ActiveRoot.Node(node.setGeneratedTime(), id)
            }.getOrNull()
            if (proof != null) return proof
            // Missing/ambiguous window metadata keeps the original conservative confirmation path.
        }
        val checkSystemUi = synchronized(lock) {
            input.foreground.pending?.appId == "com.android.systemui" ||
                input.foreground.confirmed.appId == "com.android.systemui" ||
                input.currentWindowApp == "com.android.systemui"
        }
        if (checkSystemUi) {
            val active = readWindows().firstOrNull { it.isActive }
            if (active != null) {
                val owner = synchronized(lock) { input.knownWindowApp(active.id) }
                if (owner == "com.android.systemui") return ActiveRoot.BlockedSystemUi(active.id)
                if (owner != null) return active.root?.setGeneratedTime()?.let { ActiveRoot.Node(it) }
            }
        }
        return readRoot()?.setGeneratedTime()?.let { ActiveRoot.Node(it) }
    }

    /** Root and source reads are independent, as in upstream; neither stalls event reception. */
    private fun requestRoot(byEvent: Boolean = false, coalesceContent: Boolean = false, eventId: Long? = null): Job? {
        fun trace(reason: String, selectedId: Long? = eventId) {
            if (coordinator.diagnostics.enabled) coordinator.diagnostics.record(0,
                li.gkd.app.matching.diagnostics.MatchStage.Root, reason,
                entrySource = "event_read", eventBatch = li.gkd.app.matching.diagnostics.MatchEventBatch(listOfNotNull(eventId), selectedId))
        }
        RunLog.nativeCache(NativeCacheReason.ROOT_CALL, "byEvent" to byEvent)
        val job = synchronized(lock) {
            if (closed || !allowed() || input.windowObservationPending) {
                RunLog.nativeCache(NativeCacheReason.ROOT_GUARD_REJECTED, "byEvent" to byEvent)
                return null
            }
            val page = input.page
            val rootEvidence = input.rootEvidence
            if (rootRequest?.isCompleted == false && rootRequestPage === page &&
                rootRequestEvidence === rootEvidence) {
                RunLog.nativeCache(NativeCacheReason.ROOT_COALESCED, "byEvent" to byEvent,
                    "pageToken" to System.identityHashCode(page))
                trace("root_request_coalesced", rootRequestEventId)
                return rootRequest
            }
            rootRequest?.cancel()
            rootRequestPage = page
            rootRequestEvidence = rootEvidence
            rootRequestEventId = eventId
            val state = input.latestState
            scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                try {
                    RunLog.countWork(com.sheepskip.app.data.DiagnosticWork.ROOT_SUBMITTED)
                    RunLog.nativeCache(NativeCacheReason.ROOT_STARTED, "byEvent" to byEvent,
                        "pageToken" to System.identityHashCode(page))
                    if (byEvent) RunLog.nativeCache(NativeCacheReason.ROOT_EVENT_STARTED)
                    trace("root_read_started")
                    val result = readNode(page) { readActiveRoot() } ?: run {
                        diagnostic("native.root", "root_unavailable")
                        RunLog.nativeCache(NativeCacheReason.ROOT_UNAVAILABLE)
                        return@launch
                    }
                    if (result is ActiveRoot.BlockedSystemUi) {
                        synchronized(lock) {
                            if (!closed && allowed() && catalog != null && revision == settings.revision.intValue &&
                                input.acceptBlockedSystemUi(page, result.windowId, coordinator.policy.value, rootEvidence)) {
                                update()
                                rootNode = null
                                blockedWindowPage = input.page
                                RunLog.nativeCache(NativeCacheReason.ROOT_BLOCKED_ACCEPTED)
                            } else RunLog.nativeCache(NativeCacheReason.ROOT_BLOCKED_REJECTED)
                        }
                        return@launch
                    }
                    val root = result as ActiveRoot.Node
                    val node = root.node
                    val pkg = node.packageName?.toString() ?: run {
                        RunLog.nativeCache(NativeCacheReason.ROOT_PACKAGE_MISSING)
                        return@launch
                    }
                    info(pkg)
                    refreshContentDemand(pkg)
                    val accepted = synchronized(lock) {
                        if (closed || !allowed() || catalog == null || revision != settings.revision.intValue ||
                            root.activeWindowId != null && input.latestState !== state ||
                            !input.acceptRoot(page, node.windowId, pkg, coordinator.policy.value,
                                rememberForSnapshot = pkg != launcher && pkg != service.packageName && pkg != "com.android.systemui",
                                activeWindowId = root.activeWindowId, launcherAppId = launcher, expectedEvidence = rootEvidence)) false
                        else {
                            update()
                            rootNode = PageNode(input.page, node, eventId)
                            true
                        }
                    }
                    RunLog.nativeCache(if (accepted) NativeCacheReason.ROOT_ACCEPTED else NativeCacheReason.ROOT_REJECTED,
                        "pkg" to pkg, "byEvent" to byEvent, "pageToken" to System.identityHashCode(page))
                    diagnostic("native.root", if (accepted) "accepted" else "root_context_rejected", pkg,
                        fields = arrayOf("windowId" to node.windowId))
                    if (accepted) {
                        confirmedWindow(pkg, node.windowId)
                        val requestNow = if (coalesceContent) contentQueryGate.rootAccepted(byEvent) else true
                        if (requestNow) request(byEvent = byEvent, eventId = eventId)
                    }
                } catch (error: MatchNodeReadUnavailable) {
                    RunLog.nativeCache(NativeCacheReason.ROOT_READ_UNAVAILABLE, "status" to error.reason.wireValue)
                    diagnostic("native.root", error.reason.wireValue)
                    // Only the external transition's finite confirmation budget may retry.
                    // A failed Binder read never rearms that budget or invokes matching.
                } catch (error: CancellationException) {
                    RunLog.nativeCache(NativeCacheReason.ROOT_CANCELLED)
                    throw error
                } catch (error: Exception) {
                    RunLog.nativeCache(NativeCacheReason.ROOT_FAILED)
                    RunLog.w("GKD root failed: ${error.javaClass.simpleName}")
                } finally {
                    trace("root_read_finished")
                }
            }.also { rootRequest = it }
        }
        job.start()
        return job
    }

    private fun queryRootNode(): AccessibilityNodeInfo? = synchronized(lock) {
        val root = rootNode
        // Preserve the original short-circuit order and each node attribute read exactly once.
        val reason = when {
            root == null -> NativeCacheReason.ROOT_CACHE_MISSING
            root.page !== input.page -> NativeCacheReason.ROOT_CACHE_PAGE
            context.queryPage != null && root.page !== context.queryPage -> NativeCacheReason.ROOT_CACHE_QUERY_PAGE
            root.node.isExpired(1000) -> NativeCacheReason.ROOT_CACHE_EXPIRED
            !input.isCurrentWindow(root.node.windowId, root.node.packageName?.toString()) -> NativeCacheReason.ROOT_CACHE_WINDOW
            else -> NativeCacheReason.ROOT_CACHE_HIT
        }
        queryRoot = root.takeIf { reason == NativeCacheReason.ROOT_CACHE_HIT }
        RunLog.nativeCache(reason, "pageToken" to System.identityHashCode(input.page),
            "engineRunId" to context.queryRunId)
        if (reason != NativeCacheReason.ROOT_CACHE_HIT && coordinator.diagnostics.enabled) {
            coordinator.diagnostics.record(context.queryRunId,
                li.gkd.app.matching.diagnostics.MatchStage.Root, reason.key,
                eventBatch = li.gkd.app.matching.diagnostics.MatchEventBatch(listOfNotNull(root?.eventId), root?.eventId),
                rejectedWindow = li.gkd.app.matching.diagnostics.MatchRejectedWindow(
                    input.foreground.confirmed.appId, root?.windowId ?: -1, root?.eventId))
        }
        queryRoot?.node
    }

    private fun request(byEvent: Boolean = false, eventId: Long? = null) {
        synchronized(lock) {
            val reason = when {
                closed -> "host_closed"
                suspended -> "suspended"
                !allowed() -> "service_blocked"
                input.foreground.pending != null -> "foreground_pending"
                snapshot.currentRules.isEmpty() -> snapshot.emptyReason
                revision != settings.revision.intValue -> "configuration_changed"
                else -> null
            }
            if (reason != null) {
                if (eventId != null && coordinator.diagnostics.enabled) coordinator.diagnostics.record(
                    0, MatchStage.Query, reason, entrySource = "query_filter", eventBatch = MatchEventBatch(listOf(eventId), null))
                diagnostic("native.query", reason, input.foreground.confirmed.appId,
                    fields = arrayOf("activity" to input.foreground.confirmed.activityId,
                        "foregroundPkg" to input.foreground.pending?.appId))
                return
            }
            val batch = if (coordinator.diagnostics.enabled)
                li.gkd.app.matching.diagnostics.MatchEventBatch(listOfNotNull(eventId), eventId) else null
            coordinator.request(this, eventBatch = batch) { runQuery(this, byEvent = byEvent, eventId = eventId) }
            if (byEvent) pendingSource?.queued = true
        }
    }

    private suspend fun runQuery(work: MatchWork, byEvent: Boolean = false, forced: Boolean = false,
        eventId: Long? = null, trigger: String = if (byEvent) "query_event" else "query_root") {
        try { query(work, byEvent, forced, eventId, trigger) }
        finally { checkFutureStartJob() }
    }

    // GKD AndroidMatchHost.checkFutureStartJob: preserve native follow-up and forced semantics.
    private fun checkFutureStartJob() {
        synchronized(lock) {
            if (closed || suspended || !allowed() || revision != settings.revision.intValue) return
            val time = monotonicTimeMillis()
            val recent = time - runtime.lastTriggerTime < coordinator.policy.value.followUpWindowMillis ||
                time - runtime.appChangeTime < coordinator.policy.value.followUpWindowMillis
            if (recent || snapshot.hasFeatureAction) coordinator.scheduleFollowUp(this) {
                runQuery(this, forced = !recent, trigger = "query_follow_up")
            }
        }
    }

    private data class QueryStart(val snapshot: ForegroundRuleSnapshot, val page: Any,
        val catalog: GkdExecutionCatalog?, val appSession: String, val activitySession: String)

    private suspend fun query(work: MatchWork, byEvent: Boolean = false, forced: Boolean = false,
        eventId: Long? = null, trigger: String) {
        work.ensureCurrent()
        val start = synchronized(lock) {
            if (!allowed() || closed || suspended || settings.blocksScopedMatch(snapshot.topActivity.appId) ||
                input.foreground.pending != null || revision != settings.revision.intValue) {
                if (coordinator.diagnostics.enabled) coordinator.diagnostics.record(work.id, MatchStage.Query,
                    "query_gate_changed", entrySource = "query_filter", eventBatch = MatchEventBatch(listOfNotNull(eventId), null))
                return
            }
            QueryStart(snapshot, input.page, catalog, appRecordSession, activityRecordSession)
        }
        val value = start.snapshot
        evidenceTop = value.topActivity
        evidenceAllowed = com.sheepskip.app.SkipService.paymentPage(evidenceTop.appId,
            evidenceTop.activityId, service.packageName).let {
            it != com.sheepskip.app.SkipService.PaymentPage.SENSITIVE &&
                it != com.sheepskip.app.SkipService.PaymentPage.UNKNOWN_FINANCIAL
        }
        work.trackRules(value)
        RunLog.countWork(com.sheepskip.app.data.DiagnosticWork.SCAN_STARTED)
        diagnostic("native.query", "started", value.topActivity.appId, fields = arrayOf(
            "engineRunId" to work.id, "activity" to value.topActivity.activityId, "count" to value.currentRules.size))
        val runStart = android.os.SystemClock.uptimeMillis()
        val sourceEntry = synchronized(lock) {
            context.priorityInterrupt.beginQuery()
            pendingSource.also { pendingSource = null }?.takeIf {
                if (it.page !== start.page && coordinator.diagnostics.enabled) coordinator.diagnostics.record(
                    work.id, MatchStage.Query, "pending_source_page_changed", entrySource = "query_filter",
                    eventBatch = MatchEventBatch(listOfNotNull(it.eventId), null))
                it.page === start.page
            }.also { source ->
                articleHandoff = articleHandoff?.forQuery(start.page, android.os.SystemClock.uptimeMillis(),
                    source?.windowId, source?.sourceTime ?: 0L)
            }
        }
        val source = sourceEntry?.node
        val previousPaths = synchronized(lock) { articlePaths.also { articlePaths = null } }
        context.queryRunId = work.id
        val diagnostics = coordinator.diagnostics
        if (diagnostics.enabled) diagnostics.record(work.id, li.gkd.app.matching.diagnostics.MatchStage.Query,
            trigger,
            eventBatch = li.gkd.app.matching.diagnostics.MatchEventBatch(
                listOfNotNull(eventId, sourceEntry?.eventId).distinct(), sourceEntry?.eventId ?: eventId))
        RunLog.nativeCache(NativeCacheReason.QUERY_STARTED, "engineRunId" to work.id, "byEvent" to byEvent,
            "hasSource" to (source != null), "pageToken" to System.identityHashCode(start.page), "eventId" to eventId)
        if (byEvent) RunLog.nativeCache(NativeCacheReason.QUERY_EVENT_STARTED)
        val cacheObserver: ((li.gkd.app.matching.query.NodeCacheClearObservation) -> Unit)? =
            if (!RunLog.isEnabled()) null else { observation ->
                val reason = when (observation.kind) {
                    li.gkd.app.matching.query.NodeCacheClearKind.OLD_APP -> NativeCacheReason.CLEAR_OLD_APP
                    li.gkd.app.matching.query.NodeCacheClearKind.LOCAL_SOURCE -> NativeCacheReason.CLEAR_LOCAL_SOURCE
                    li.gkd.app.matching.query.NodeCacheClearKind.ROOT_SOURCE -> NativeCacheReason.CLEAR_ROOT_SOURCE
                    li.gkd.app.matching.query.NodeCacheClearKind.NO_SOURCE -> NativeCacheReason.CLEAR_EVENT_WITHOUT_SOURCE
                }
                RunLog.nativeCache(reason, "engineRunId" to work.id, "byEvent" to byEvent,
                    "hasSource" to (source != null), "pageToken" to System.identityHashCode(start.page),
                    "childBefore" to observation.before.child, "parentBefore" to observation.before.parent,
                    "indexBefore" to observation.before.index, "childAfter" to observation.after.child,
                    "parentAfter" to observation.after.parent, "indexAfter" to observation.after.index,
                    "rebuilt" to observation.rebuilt)
            }
        if (!context.clearOldAppNodeCache(onCleared = cacheObserver)) {
            if (byEvent || source != null) context.clearNodeCache(source, onCleared = cacheObserver)
            else RunLog.nativeCache(NativeCacheReason.CLEAR_NONE, "engineRunId" to work.id)
        }
        // Check the same page and window evidence on both sides of the bounded platform read.
        fun rootAllowed(rootEvidence: Any) = input.isRootEvidenceCurrent(start.page, rootEvidence) &&
            input.foreground.pending == null && !closed && !suspended && allowed() && revision == settings.revision.intValue
        fun readInlineRoot(): AccessibilityNodeInfo? {
            val rootEvidence = synchronized(lock) { input.rootEvidence.takeIf(::rootAllowed) } ?: run {
                RunLog.nativeCache(NativeCacheReason.INLINE_BLOCKED, "engineRunId" to work.id)
                return null
            }
            RunLog.nativeCache(NativeCacheReason.INLINE_STARTED, "engineRunId" to work.id)
            val node = try {
                reader.read(coordinator.policy.value.rootWaitMillis, page = start.page) { readRoot()?.setGeneratedTime() }
            } catch (error: MatchNodeReadUnavailable) {
                RunLog.nativeCache(NativeCacheReason.INLINE_READ_UNAVAILABLE,
                    "engineRunId" to work.id, "status" to error.reason.wireValue)
                return null
            } ?: run {
                RunLog.nativeCache(NativeCacheReason.INLINE_UNAVAILABLE, "engineRunId" to work.id)
                return null
            }
            return synchronized(lock) {
                val pkg = node.packageName?.toString()
                if (!rootAllowed(rootEvidence) || pkg != value.topActivity.appId ||
                    !input.isCurrentWindow(node.windowId, pkg) || node.isExpired(1000)) {
                    RunLog.nativeCache(NativeCacheReason.INLINE_REJECTED, "engineRunId" to work.id)
                    return null
                }
                // An event can publish a newer root while the platform read is in flight.
                queryRootNode() ?: node.also {
                    rootNode = PageNode(start.page, it)
                    queryRoot = rootNode
                    RunLog.nativeCache(NativeCacheReason.INLINE_ACCEPTED, "engineRunId" to work.id)
                }
            }
        }
        fun exclusionRoot(): AccessibilityNodeInfo {
            // The entry has matched. Even a cached root must finish its full menu check.
            if (context.localReads != null) context.beforeChildRead = null
            val root = requireExclusionRoot(context.rootCache.value,
                synchronized(lock) { if (rootAllowed(input.rootEvidence)) queryRootNode() else null }, ::readInlineRoot) {
                context.localReads?.startExclusion(context.rootCache.value, it)
                context.clearNodeCache(onCleared = cacheObserver)
                context.rootCache.value = it
            }
            // Only the exact entry's full-window text veto needs all remaining siblings.
            val rule = context.currentRule
            if (android.os.Build.VERSION.SDK_INT >= 33 && rule != null &&
                WechatArticleEntry.hasOriginalMenuVeto(start.catalog?.identities?.get(rule), rule)) {
                context.windowVetoReads = li.gkd.app.matching.query.WindowVetoReads()
            }
            return root
        }
        fun shortDramaLandscapeHome() = ShortDramaSwipeProtection.landscapeHome(value.topActivity.activityId,
            service.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)
        context.rootCache.value = queryRootNode() ?: if (source == null) reader.query { readInlineRoot() } else null
        // Only a new, confirmed root can carry the acknowledgement into the current run.
        val awaitingPanel = if (autoplayHandoff == null) null else synchronized(lock) {
            autoplayHandoff?.let { receipt ->
                val now = android.os.SystemClock.uptimeMillis()
                val root = context.rootCache.value
                if (!receipt.valid(snapshot, now, work.policy.followUpWindowMillis)) {
                    autoplayHandoff = null
                } else if (snapshot === value && root != null && rootAllowed(input.rootEvidence) &&
                    input.capturePackage(root.windowId) == value.topActivity.appId &&
                    receipt.commit(value, root.packageName?.toString(), root.windowId, now, work.policy.followUpWindowMillis) {
                        coordinator.canCommit(work.id, it)
                    }) {
                    autoplayHandoff = null
                    diagnostic("native.rule", if (value.topActivity.appId == "com.coolapk.market")
                        "coolapk_entry_committed" else "autoplay_press_committed", value.topActivity.appId,
                        start.catalog?.identities?.get(receipt.rule)?.id, "engineRunId" to work.id, "windowId" to root.windowId)
                }
            }
            autoplayHandoff?.rule
        }
        context.queryJob = currentCoroutineContext()[Job]
        context.queryPage = start.page
        var refreshedSource: AccessibilityNodeInfo? = null
        val nodes = object : RuleQueryNodes<AccessibilityNodeInfo> {
            override fun alternativesKey(rule: ResolvedRule) = start.catalog?.snapshotAlternative(rule)
            override fun alternativesRank(rule: ResolvedRule) = start.catalog?.identities?.get(rule)
                ?.let(GkdRuleDocument::snapshotRank) ?: 0L
            override suspend fun root() = queryRootNode().also { if (it == null) requestRoot() }
            override fun appId(node: AccessibilityNodeInfo) = node.packageName?.toString()
            override suspend fun refresh(node: AccessibilityNodeInfo) = context.refresh(node).also { refreshedSource = it }
            override suspend fun match(rule: ResolvedRule, node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
                if (rule === awaitingPanel) return null // Do not long-press again while the old window is visible.
                queryRoute = GkdQueryRoute()
                RunLog.countWork(com.sheepskip.app.data.DiagnosticWork.LIVE_QUERY_SUBMITTED)
                return try {
                    val model = start.catalog?.identities?.get(rule)
                    val periodicDramaSwipe = ShortDramaSwipeProtection.applies(model, rule)
                    if (periodicDramaSwipe && shortDramaLandscapeHome()) {
                        diagnostic("native.rule", "short_drama_landscape_home", value.topActivity.appId,
                            model?.id, "engineRunId" to work.id)
                        return null
                    }
                    val article = model?.let { InAppAdActionSafety.flow(it) == InAppAdActionSafety.Flow.ARTICLE } == true
                    val selectorOverride = WechatArticleEntry.forRule(model, rule)
                        ?: model?.let { ShortDramaPromptQuery.forRule(it, rule) }
                    if (diagnostics.enabled) {
                        val fromRoot = node !== source && node !== refreshedSource
                        val origin = when {
                            fromRoot -> "query_node_root"
                            node === refreshedSource -> "query_node_refresh"
                            else -> "query_node_event"
                        }
                        val id = if (fromRoot) queryRoot?.eventId else sourceEntry?.eventId
                        diagnostics.record(work.id, MatchStage.Root, origin, rule.matchIdentity(),
                            nodeRole = if (fromRoot) MatchNodeRole.Root else MatchNodeRole.Source,
                            eventBatch = id?.let { MatchEventBatch(listOf(it), it) })
                    }
                    val menu = article && ArticleMenuHandoff.isMenu(model, rule.parameters.preKeys)
                    val handoff = articleHandoff
                    reader.query {
                        if (periodicDramaSwipe && ShortDramaSwipeProtection.knownSelector(rule)) {
                            val evidence = synchronized(lock) { input.rootEvidence }
                            val root = exclusionRoot()
                            val window = root.windowId
                            val markerSeen = ShortDramaSwipeProtection.markers.any { selector ->
                                context.querySelfOrSelector(root, selector, rule.matchOptions)?.let { it.windowId == window } == true
                            }
                            val card = if (markerSeen) null else ShortDramaSwipeProtection.detect(root, context.queryNodes)
                            val target = card?.let {
                                context.queryRule(rule, it.node, coordinator.diagnostics, exclusionRoot = { root },
                                    selectorOverride = ShortDramaSwipeProtection.cardSelector)
                            }
                            synchronized(lock) {
                                if (!rootAllowed(evidence) || window != node.windowId ||
                                    !input.isCurrentWindow(window, value.topActivity.appId) ||
                                    (target != null && target.windowId != window))
                                    throw MatchQueryIncomplete(MatchQueryIncompleteReason.RootUnavailable)
                            }
                            val reason = when {
                                markerSeen -> "short_drama_content_seen"
                                card == null -> "short_drama_no_ad_card"
                                target == null -> "short_drama_excluded"
                                else -> card.reason
                            }
                            diagnostic("native.rule", reason, value.topActivity.appId, model?.id, "engineRunId" to work.id)
                            return@query target
                        }
                        val tail = if (menu && !forced && !rule.isPriority() &&
                            ArticleFeedback.step(model, rule) != null) articleMenuTail else null
                        if (tail != null) context.onQueryText = { _, text -> tail.observeText(text) }
                        if (menu && (handoff != null || tail != null)) context.beforeChildRead = {
                            pendingSource?.let { next ->
                                handoff?.beforeRead(next.page, next.windowId, next.sourceTime, next.queued, next.eventId)
                                if (tail != null && next.page === start.page && next.windowId == node.windowId &&
                                    tail.canYieldLate(next.page, next.windowId, runStart, next.sourceTime,
                                        next.queued, android.os.SystemClock.uptimeMillis())) {
                                    synchronized(lock) {
                                        if (articleMenuTail === tail && pendingSource === next && rootAllowed(input.rootEvidence) &&
                                            input.isCurrentWindow(next.windowId, value.topActivity.appId)) {
                                            articleMenuTail = null
                                            throw ArticleMenuHandoff.SourceReady(next.eventId, "article_menu_superseded")
                                        }
                                    }
                                }
                            }
                        }
                        val localEntry = article && (node === source || node === refreshedSource) &&
                            node.windowId >= 0 && WechatArticleEntry.hasOriginalMenuVeto(model, rule)
                        val local = if (localEntry && selectorOverride == null) {
                            val evidence = synchronized(lock) { input.rootEvidence }
                            context.localReadsFor(node) {
                                synchronized(lock) {
                                    pendingSource == null && rootAllowed(evidence) &&
                                        input.isCurrentWindow(node.windowId, value.topActivity.appId)
                                }
                            }
                        } else null
                        context.localReads = local
                        try {
                            if (localEntry && byEvent && !forced && handoff == null && sourceEntry != null &&
                                sourceEntry.sourceTime > 0 && !sourceEntry.protectArticleEntry && !rule.isPriority()) {
                                val burst = ArticleEntryBurst(start.page, node.windowId, android.os.SystemClock.uptimeMillis())
                                context.beforeChildRead = {
                                    val next = pendingSource
                                    if (next != null && burst.shouldYield(next.page, next.windowId, next.queued,
                                            next.sourceTime, android.os.SystemClock.uptimeMillis())) {
                                        synchronized(lock) {
                                            if (pendingSource === next && rootAllowed(input.rootEvidence) &&
                                                input.isCurrentWindow(next.windowId, value.topActivity.appId)) {
                                                next.protectArticleEntry = true
                                                throw ArticleMenuHandoff.SourceReady(next.eventId, "article_entry_superseded")
                                            }
                                        }
                                    }
                                }
                            }
                            // Only a completed miss can seed the next WebView event. No node survives this query.
                            val paths = if (localEntry && selectorOverride != null && byEvent && !forced &&
                                sourceEntry != null && sourceEntry.sourceTime > 0 && node.className == "android.webkit.WebView") {
                                context.preferredPaths = previousPaths?.takeIf {
                                    it.usable(start.page, node.windowId, sourceEntry.sourceTime)
                                }
                                CandidatePaths(start.page, node.windowId, sourceEntry.sourceTime).also { hints ->
                                    context.onQueryText = { candidate, text ->
                                        if (text.length in 2..3 && text.startsWith("广告"))
                                            context.rememberPath(hints, node, candidate)
                                    }
                                }
                            } else null
                            // The menu row can be a sibling of the event source. Never search the previous window.
                            val searchNode = if (model?.pkg == "com.coolapk.market" &&
                                (coolapkFeedStep(model, rule) ?: 0) > 0 && (node === source || node === refreshedSource)) {
                                exclusionRoot().also {
                                    if (it.windowId != node.windowId || it.packageName?.toString() != model.pkg)
                                        throw MatchQueryIncomplete(MatchQueryIncompleteReason.RootUnavailable)
                                }
                            } else node
                            val target = context.queryRule(rule, searchNode, coordinator.diagnostics,
                                exclusionRoot = if (article) ::exclusionRoot else null,
                                batchTextExclusions = menu && model?.key == 25,
                                selectorOverride = selectorOverride)
                            if (paths != null && target == null && paths.size > 0) synchronized(lock) {
                                if (!closed && input.page === start.page && input.isCurrentWindow(node.windowId, value.topActivity.appId))
                                    articlePaths = paths
                            }
                            context.preferredPaths?.let { hints ->
                                diagnostic("native.cache", "article_entry_path", value.topActivity.appId, model?.id,
                                    "engineRunId" to work.id, "tried" to hints.tried, "fallback" to hints.fellBack,
                                    "matched" to (target != null && hints.tried > 0 && !hints.fellBack))
                            }
                            val veto = context.windowVetoReads
                            if (veto != null && diagnostics.enabled && RunLog.isEnabled()) {
                                RunLog.event("native.cache", "reason" to "article_veto_reads", "native" to true,
                                    "engineRunId" to work.id, "pkg" to value.topActivity.appId, "ruleId" to model?.id,
                                    "reads" to veto.reads, "siblingHints" to veto.hints,
                                    "childWaitUs" to veto.childWaitNanos / 1000, "menuFound" to (target == null))
                            }
                            if (local != null && local.hits > 0) {
                                val valid = local.validResult()
                                diagnostic("native.cache", "article_local_reuse", value.topActivity.appId, model?.id,
                                    "engineRunId" to work.id, "hits" to local.hits, "current" to valid)
                                if (!valid && target != null) throw MatchQueryIncomplete(MatchQueryIncompleteReason.RootUnavailable)
                            }
                            target
                        } finally {
                            context.windowVetoReads = null
                            context.onQueryText = null
                            context.preferredPaths = null
                            context.localReads = null
                            context.beforeChildRead = null
                        }
                    }
                } catch (error: MatchNodeReadUnavailable) {
                    start.catalog?.identities?.get(rule)?.let { model ->
                        diagnostic("native.rule", error.reason.wireValue, value.topActivity.appId, model.id,
                            "engineRunId" to work.id)
                    }
                    throw error
                }
            }
            override suspend fun perform(rule: ResolvedRule, node: AccessibilityNodeInfo): ActionResult {
                val observation = synchronized(lock) { windowObservationJob.takeIf { input.windowObservationPending } }
                observation?.join()
                work.ensureCurrent()
                val model = start.catalog?.identities?.get(rule) ?: return ActionResult("none", false)
                val current = synchronized(lock) {
                    input.page === start.page && !input.windowObservationPending && input.foreground.pending == null &&
                        input.isCurrentWindow(node.windowId, node.packageName?.toString()) &&
                        revision == settings.revision.intValue && enabled(value.topActivity.appId, model)
                }
                if (!current || !allowed()) throw CancellationException("action_window_changed")
                val top = value.topActivity
                val bili = SplashTargetGuard.isBili(top.appId)
                val fallback = model.isGlobal || rule is li.gkd.app.rule.GlobalRule ||
                    (model.nativeSubscriptionId == GkdRuleDocument.BUILTIN_ID && model.groupName == "全屏品牌广告")
                fun safeTarget(): Boolean {
                    if (!SnapshotTapPolicy.permitsTarget(model,node.isVisibleToUser,node.isEnabled,node.isEditable)) return false
                    if (model.category != RuleCategory.SPLASH || (!fallback && !bili)) return true
                    val id = node.viewIdResourceName
                    val dedicated = bili && !fallback && id?.substringAfterLast('/') in listOf("count_down", "skip")
                    if (bili && (!node.isVisibleToUser || !node.isEnabled || node.isScrollable)) return false
                    return SplashTargetGuard.accepts(bili, top.activityId,
                        if (dedicated) "splash_skip" else id, node.text?.toString(), node.contentDescription?.toString(),
                        node.className?.toString(), node.isCheckable, node.isEditable)
                }
                if (!safeTarget() || !actionAllowed(model, node)) {
                    diagnostic("native.action", "action_guard_blocked", value.topActivity.appId, model.id,
                        "engineRunId" to work.id, "windowId" to node.windowId)
                    return ActionResult("none", false)
                }
                val screen = li.gkd.app.util.ScreenUtils.snapshot(includeComparisons = RunLog.isEnabled())
                if (ComicAdSwipe.applies(model, rule)) {
                    val before = android.graphics.Rect().also(node::getBoundsInScreen)
                    val sameAd = reader.query {
                        reader.read(coordinator.policy.value.rootWaitMillis, block = {
                            val copy = AccessibilityNodeInfo.obtain(node)
                            try {
                                copy.refresh() && copy.windowId == node.windowId && copy.packageName?.toString() == model.pkg &&
                                    android.graphics.Rect().also(copy::getBoundsInScreen) == before &&
                                    ComicAdSwipe.valid(top.activityId, copy.isVisibleToUser, copy.contentDescription?.toString(),
                                        before.left, before.top, before.right, before.bottom, screen.size.width, screen.size.height)
                            } finally { copy.recycle() }
                        })
                    }
                    if (!sameAd) {
                        diagnostic("native.action", "comic_ad_changed", top.appId, model.id, "engineRunId" to work.id)
                        return ActionResult("none", false)
                    }
                }
                if (ShortDramaSwipeProtection.applies(model, rule) &&
                    ShortDramaSwipeProtection.landscapeHome(top.activityId, screen.size.width > screen.size.height)) {
                    diagnostic("native.action", "short_drama_landscape_home", top.appId, model.id,
                        "engineRunId" to work.id)
                    return ActionResult("none", false)
                }
                if (RunLog.isEnabled()) {
                    val bounds = android.graphics.Rect().also(node::getBoundsInScreen)
                    fun logScreen(source: String, size: li.gkd.app.model.ScreenSize?, reason: String) {
                        RunLog.event("action.screen", "pkg" to top.appId, "ruleId" to model.id,
                            "engineRunId" to work.id, "windowId" to node.windowId,
                            "displayId" to screen.displayId, "rotation" to screen.rotation,
                            "source" to source, "reason" to reason, "width" to size?.width, "height" to size?.height,
                            "left" to bounds.left, "top" to bounds.top, "right" to bounds.right, "bottom" to bounds.bottom)
                    }
                    logScreen(screen.source, screen.size, "selected")
                    logScreen("legacy_display", screen.legacySize, "comparison")
                    if (android.os.Build.VERSION.SDK_INT >= 30)
                        logScreen("maximum_window_metrics", screen.maximumSize, "comparison")
                }
                if (model.position != null && model.source == RuleSource.LEARNED && ":snapshot:" in model.id) {
                    val bounds = android.graphics.Rect().also(node::getBoundsInScreen)
                    val size = screen.size
                    if (SnapshotTapPolicy.rejects(model,node.className?.toString(),
                            GlobalSplashPolicy.Box(bounds.left,bounds.top,bounds.right,bounds.bottom),size.width,size.height)) {
                        diagnostic("native.action", "snapshot_image_surface", value.topActivity.appId, model.id,
                            "engineRunId" to work.id, "windowId" to node.windowId)
                        return ActionResult("none", false)
                    }
                }
                val action = rule.parameters.action ?: rule.parameters.position?.let { "clickCenter" }
                    ?: rule.parameters.swipeArg?.let { "swipe" }
                var actionNode = node
                return withContext(GkdActionGuard {
                    synchronized(lock) {
                        !closed && !suspended && allowed() && !settings.blocksScopedMatch(value.topActivity.appId) && input.page === start.page &&
                            !input.windowObservationPending && input.foreground.pending == null && revision == settings.revision.intValue &&
                            input.isCurrentWindow(node.windowId, node.packageName?.toString()) &&
                            input.isCurrentWindow(actionNode.windowId, actionNode.packageName?.toString()) &&
                            enabled(value.topActivity.appId, model)
                    } && safeTarget() && actionAllowed(model, node) && (actionNode == node || actionAllowed(model, actionNode))
                } + actionContext + (model.learnedTap?.let(::TapContext) ?: kotlin.coroutines.EmptyCoroutineContext) + screen) {
                    // Use the matched node directly for the same entry that skipped the menu scan.
                    val adFlow = InAppAdActionSafety.flow(model, rule.parameters.preKeys)
                    if (adFlow != null && !WechatArticleEntry.directEntry(model, rule)) {
                        // Only inspect an already matched target; no follow-up polling or post-action reads.
                        val size = screen.size
                        val checked = reader.query {
                            InAppAdTargetReader.inspect(adFlow, node,
                                InAppAdActionSafety.Box(0, 0, size.width, size.height), context.rootCache.value,
                                reader, coordinator.policy.value.rootWaitMillis)
                        }
                        val decision = checked.decision
                        actionNode = checked.target
                        if (!decision.allowed) {
                            diagnostic("native.action", checkNotNull(decision.reason),
                                value.topActivity.appId, model.id, "visibleArea" to decision.visibleArea,
                                "fullArea" to decision.fullArea, "engineRunId" to work.id,
                                "status" to decision.detail, "depth" to decision.depth,
                                "left" to decision.part?.box?.left, "top" to decision.part?.box?.top,
                                "right" to decision.part?.box?.right, "bottom" to decision.part?.box?.bottom,
                                "width" to decision.part?.parentWidth, "height" to decision.part?.parentHeight,
                                "visible" to decision.part?.visible, "enabled" to decision.part?.enabled)
                            ActionResult("none", false)
                        } else ActionPerformer.getAction(action).perform(actionNode, rule.parameters)
                    } else if (!SplashNodeClickPolicy.applies(value.topActivity.appId, model.category))
                        ActionPerformer.getAction(action).perform(node, rule.parameters)
                    else if (!SplashNodeClickPolicy.useNode(action, rule.parameters.position != null,
                            rule.parameters.swipeArg != null, model.learnedRegion))
                        ActionPerformer.getAction(action).perform(node, rule.parameters)
                    else {
                        fun target(node: AccessibilityNodeInfo = actionNode): SplashNodeClickPolicy.Target {
                            val bounds = android.graphics.Rect().also(node::getBoundsInScreen)
                            return SplashNodeClickPolicy.Target(node.packageName?.toString(), node.windowId,
                                node.viewIdResourceName, GlobalSplashPolicy.Box(bounds.left, bounds.top, bounds.right, bounds.bottom),
                                node.text?.toString(), node.contentDescription?.toString(), node.childCount,
                                node.isVisibleToUser, node.isEnabled, node.isClickable, node.isEditable, node.isScrollable,
                                node.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK),
                                node.className?.toString(), node.isFocusable, node.isLongClickable)
                        }
                        // In this app the skip text can lie under the status bar. Do not inject a tap there.
                        SplashNodeClickPolicy.perform("clickNode", rule.parameters.position != null,
                            rule.parameters.swipeArg != null,
                            refreshAndValidate = {
                                readNode(start.page) {
                                    fun children(parent: AccessibilityNodeInfo): List<SplashNodeClickPolicy.Target>? {
                                        if (parent.childCount !in 1..3) return null
                                        return (0 until parent.childCount).map { index ->
                                            val child = parent.getChild(index) ?: return null
                                            try { target(child) } finally {
                                                @Suppress("DEPRECATION")
                                                child.recycle()
                                            }
                                        }
                                    }
                                    val before = target()
                                    val selectedChildren = if (before.clickable && before.supportsClick) children(node) else null
                                    val refreshed = node.refresh()
                                    val fresh = if (refreshed) target() else before
                                    val size = screen.size
                                    var valid = refreshed && SplashNodeClickPolicy.accepts(before, fresh,
                                        value.topActivity.appId, before.windowId, size.width, size.height)
                                    if (!valid && refreshed && fresh.clickable && selectedChildren != null) {
                                        val childrenFresh = children(node)
                                        valid = childrenFresh != null && SplashNodeClickPolicy.acceptsSelectedCapsule(
                                            before, fresh, selectedChildren, childrenFresh, value.topActivity.appId,
                                            before.windowId, size.width, size.height)
                                    }
                                    if (!valid && refreshed && !fresh.clickable &&
                                        value.topActivity.appId == SplashNodeClickPolicy.DJCITY) {
                                        val parent = node.parent
                                        if (parent != null) {
                                            val parentBefore = target(parent)
                                            val childrenBefore = children(parent)
                                            if (childrenBefore != null && parent.refresh() && node.refresh() && node.parent == parent &&
                                                parent.childCount in 1..3 && (0 until parent.childCount).any { parent.getChild(it) == node }) {
                                                val parentFresh = target(parent)
                                                val childrenFresh = children(parent)
                                                valid = childrenFresh != null && SplashNodeClickPolicy.acceptsCapsule(
                                                    before, target(node), parentBefore, parentFresh, childrenBefore, childrenFresh,
                                                    value.topActivity.appId, before.windowId, size.width, size.height)
                                                if (valid) actionNode = parent
                                            }
                                        }
                                    }
                                    diagnostic("native.action", if (valid && (actionNode != node || fresh.childCount > 0)) "skip_capsule_verified"
                                        else if (valid) "skip_leaf_verified" else "unsafe_skip_target",
                                        value.topActivity.appId, model.id, "engineRunId" to work.id,
                                        "windowId" to fresh.windowId, "clickable" to fresh.clickable,
                                        "count" to fresh.childCount, "left" to fresh.bounds.left,
                                        "top" to fresh.bounds.top, "right" to fresh.bounds.right, "bottom" to fresh.bounds.bottom)
                                    valid
                                } == true
                            }, current = {
                                synchronized(lock) {
                                    !closed && !suspended && allowed() && !settings.blocksScopedMatch(value.topActivity.appId) && input.page === start.page &&
                                        !input.windowObservationPending && input.foreground.pending == null && revision == settings.revision.intValue &&
                                        input.isCurrentWindow(node.windowId, node.packageName?.toString()) &&
                                        enabled(value.topActivity.appId, model)
                                } && actionAllowed(model, node)
                            }, click = { ActionPerformer.ClickNode.perform(actionNode, rule.parameters).result })
                    }
                }
            }
        }
        try {
            val catalog = checkNotNull(start.catalog)
            val primary = catalog.tier(value, false)
            queryGkdWithSupplements(work, primary, catalog.tier(value, true), nodes, source,
                deferredArticleEntry = articleFeedback?.deferredEntry(primary, start.page,
                    sourceEntry?.windowId ?: context.rootCache.value?.windowId, sourceEntry?.sourceTime ?: 0L,
                    android.os.SystemClock.uptimeMillis(), work.policy.followUpWindowMillis) { catalog.identities[it] },
                isCurrent = { synchronized(lock) {
                    !suspended && revision == settings.revision.intValue && MatchExecutionState(
                        page = input.page, serviceEffective = !closed, interactive = allowed(),
                        foregroundPending = input.foreground.pending != null,
                        windowKnown = input.windowKnown, matchingEnabled = allowed()
                    ).permits(start.page)
                } },
                schedule = { rule, kind, delay ->
                    catalog.identities[rule]?.let { model -> diagnostic("native.rule", "delay_${kind.name}",
                        value.topActivity.appId, model.id, "delayMs" to delay, "engineRunId" to work.id) }
                    coordinator.scheduleRule(this, rule, kind, delay) { runQuery(this, trigger = "query_rule_delay") }
                },
                correctApp = { requestRoot() },
                forced = forced,
                onQueryRules = { context.priorityInterrupt.rules = it },
                modelOf = { catalog.identities[it] },
                observed = { rule, reason, matched, result ->
                    observedRule(rule, reason, matched, result, catalog, value.topActivity, work.id)
                    // Do not spend two more menu scans on an incomplete tree with a replacement queued.
                    pendingSource?.let { next ->
                        WechatArticleEntry.yieldIncomplete(reason, catalog.identities[rule], rule, next.eventId) {
                            next.queued && next.sourceTime > 0 && next.page === start.page && synchronized(lock) {
                                pendingSource === next && input.isCurrentWindow(next.windowId, value.topActivity.appId)
                            }
                        }
                    }
                },
                completed = { rule, target, result ->
                    val model = catalog.identities[rule]
                    val entry = WechatArticleEntry.matches(model, rule)
                    val committedAt = if (WechatArticleEntry.isArticle(model)) android.os.SystemClock.uptimeMillis() else 0L
                    synchronized(lock) {
                        articleHandoff = null
                        articleMenuTail = null
                        articlePaths = null
                        articleFeedback = null
                        autoplayHandoff = null // A newer success always supersedes a pending prerequisite.
                        if (input.page === start.page && input.foreground.pending == null &&
                            coordinator.canCommit(work.id, rule)) {
                            rule.trigger()
                            if (!entry && committedAt > 0) articleFeedback = ArticleFeedback.committed(
                                model, rule, start.page, target.windowId, committedAt)
                            if (entry) articleHandoff = ArticleMenuHandoff(start.page, target.windowId, committedAt,
                                coordinator.policy.value.followUpWindowMillis)
                            if (WechatArticleEntry.directEntry(model, rule)) articleMenuTail = articleHandoff
                        } else if (input.page !== start.page && snapshot === value && !closed && !suspended &&
                            allowed() && input.foreground.pending == null && !foregroundState.screenResetPending &&
                            input.foreground.confirmed.appId == value.topActivity.appId && revision == settings.revision.intValue) {
                            autoplayHandoff = AutoplayHandoff.capture(model, rule, result, value, target.windowId,
                                android.os.SystemClock.uptimeMillis())
                        }
                    }
                    // Always associate a physical result with the captured execution owner,
                    // never with whichever app happens to be foreground when the callback arrives.
                    start.catalog?.identities?.get(rule)?.let {
                        val session = if (rule.parameters.resetMatchType == li.gkd.app.rule.ResetMatchType.App)
                            start.appSession else start.activitySession
                        completed(it, value.topActivity, result,
                            (queryRoute ?: GkdQueryRoute()).description(result.action), session)
                    }
                })
        } catch (ready: ArticleMenuHandoff.SourceReady) {
            articleHandoff = null
            work.ensureCurrent()
            if (coordinator.diagnostics.enabled) coordinator.diagnostics.record(work.id, MatchStage.Query,
                ready.reason, eventBatch = MatchEventBatch(listOfNotNull(ready.eventId), ready.eventId))
        } catch (error: MatchNodeReadUnavailable) {
            diagnostic("native.query", error.reason.wireValue, value.topActivity.appId,
                fields = arrayOf("engineRunId" to work.id, "activity" to value.topActivity.activityId))
            throw error
        } catch (error: CancellationException) {
            diagnostic("native.query", "query_cancelled", value.topActivity.appId,
                fields = arrayOf("engineRunId" to work.id))
            throw error
        } finally {
            queryRoute = null
            context.priorityInterrupt.rules = null
            context.queryJob = null
            context.queryRunId = 0
            context.queryPage = null
            queryRoot = null
        }
    }

    fun rulesChanged() {
        synchronized(lock) {
            definitionGeneration = Any()
            autoplayHandoff = null
            revision = -1
            contentDemand.clear()
            input.windowEvidenceChanged()
        }
        resume()
    }

    fun capturePackage(windowId: Int): String? = synchronized(lock) {
        if (closed || suspended) null else input.capturePackage(windowId)
    }

    fun captureActivity(appId: String, windowId: Int): String? = synchronized(lock) {
        if (closed || suspended) null else input.captureActivity(appId, windowId)
    }

    fun snapshotActivity(appId: String, windowId: Int): String? = synchronized(lock) {
        if (closed) null else input.snapshotActivity(appId, windowId)
    }

    /** A recording hint only; never resumes matching or exports a live node. */
    fun takeSnapshotRoot() = synchronized(lock) {
        if (closed || !suspended) null else input.takeSnapshotRoot(service.packageName, launcher)
    }

    fun forgetSnapshotRoot() = synchronized(lock) { input.forgetSnapshotRoot() }

    /** A real screen-on is distinct from payment/configuration resume, even while matching is blocked. */
    fun screenOn() {
        synchronized(lock) {
            if (closed) return
            diagnostic("native.lifecycle", "screen_on_reset")
            foregroundState.screenOn()
            input.windowEvidenceChanged()
            rootNode = null
            blockedWindowPage = null
            pendingSource = null
            articleHandoff = null
            articleMenuTail = null
            articlePaths = null
            articleFeedback = null
            autoplayHandoff = null
            rootRequest?.cancel()
        }
        resume()
    }

    /** A real lifecycle/configuration boundary reads once, then confirms only if unresolved. */
    fun resume() {
        if (closed || !allowed()) return
        diagnostic("native.lifecycle", "resumed")
        scope.launch(eventDispatcher) {
            val pkg = synchronized(lock) { input.foreground.confirmed.appId }
            prepareCatalog(pkg)
            requestRoot()
            confirmForeground()
        }
    }

    fun pause() {
        diagnostic("native.lifecycle", "paused")
        synchronized(lock) {
            suspended = true
            sourceEpoch = Any()
            windowObservationJob?.cancel()
            foregroundConfirmation.cancel()
            input.pause(retainWindows = true)
            rootNode = null
            blockedWindowPage = null
            pendingSource = null
            articleHandoff = null
            articleMenuTail = null
            articlePaths = null
            articleFeedback = null
            autoplayHandoff = null
            rootRequest?.cancel()
            coordinator.invalidate(MatchInvalidationReason.ScreenOff)
        }
    }

    suspend fun awaitClosed() { scope.coroutineContext[Job]?.join() }

    override fun close() {
        closed = true
        pause()
        coordinator.close()
        com.sheepskip.app.data.LogArchives.detach(coordinator)
        scope.cancel()
        reader.close()
        scope.coroutineContext[Job]?.invokeOnCompletion { eventDispatcher.close() }
    }
}
