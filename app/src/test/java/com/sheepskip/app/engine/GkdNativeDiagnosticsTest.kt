package com.sheepskip.app.engine

import com.sheepskip.app.data.SkipRecord
import com.sheepskip.app.data.StructuredRunLog
import java.io.File
import kotlinx.coroutines.runBlocking
import li.gkd.app.matching.ForegroundRuleSnapshot
import li.gkd.app.matching.MatchWork
import li.gkd.app.matching.diagnostics.MatchActionOperation
import li.gkd.app.matching.diagnostics.MatchDiagnostics
import li.gkd.app.matching.diagnostics.MatchEventBatch
import li.gkd.app.matching.diagnostics.MatchServiceConfig
import li.gkd.app.matching.diagnostics.MatchStage
import li.gkd.app.matching.diagnostics.MatchWindowEvent
import li.gkd.app.matching.diagnostics.observeActionOperation
import li.gkd.app.matching.diagnostics.prepareDiagnosticArchive
import li.gkd.app.matching.diagnostics.NodeReadOperation
import li.gkd.app.matching.input.MatchTimingPolicy
import li.gkd.app.matching.query.RuleQueryNodes
import li.gkd.app.model.ActionResult
import li.gkd.app.rule.*
import org.junit.Assert.*
import org.junit.Test

class GkdNativeDiagnosticsTest {
    @Test fun rawCallbackIsBeforeGatesAndDoesNotFetchAnythingFromTheWindow() {
        val service = File("src/main/java/com/sheepskip/app/SkipService.kt").readText()
        val callback = service.substringAfter("override fun onAccessibilityEvent(event:")
            .substringBefore("dispatchAccessibilityEvent(event, receivedUptime, callbackId)")
        assertTrue(callback.contains("LogArchives.callbackDiagnostics?.let"))
        assertTrue(callback.contains("\"callback_received\""))
        for (forbidden in listOf("event.source", "event.text", "rootInActiveWindow", "serviceInfo", "sampleEvent("))
            assertFalse(forbidden, callback.contains(forbidden))
        val dispatch = service.substringAfter("private fun dispatchAccessibilityEvent(")
            .substringBefore("e.enqueueNativeEvent(event, callbackId)")
        for (reason in listOf("stale_instance", "keyboard", "screen_blocked", "own_app", "silent",
            "payment_blocked", "engine_pending", "unsupported_type")) assertTrue(dispatch.contains("filtered(\"$reason\")"))
    }

    @Test fun callbackFilterConfigAndActualTapOutcomesSurviveArchiveExport() = runBlocking {
        val diagnostics = MatchDiagnostics()
        val session = diagnostics.start(MatchTimingPolicy())
        val window = MatchWindowEvent(2048, 33, 1, null, 301, "app", "android.webkit.WebView",
            eventId = 67, callbackUptimeMillis = 342)
        diagnostics.record(0, MatchStage.Root, "callback_received", entrySource = "service_callback", windowEvent = window)
        diagnostics.record(0, MatchStage.Root, "content_no_demand", entrySource = "callback_filter",
            eventBatch = MatchEventBatch(listOf(67L), null))
        val config = MatchServiceConfig(2048, 82, 0, 16, null)
        diagnostics.record(0, MatchStage.Root, "service_config_observed", entrySource = "service_config", serviceConfig = config)
        val parent = requireNotNull(diagnostics.beginOperation("Action", 7, "menu"))
        kotlinx.coroutines.withContext(MatchActionOperation(diagnostics, parent)) {
            assertNull(observeActionOperation<Boolean?>("PrivilegedTouch.tap") { null })
            assertTrue(observeActionOperation("AccessibilityService.dispatchGesture") { true })
            assertFalse(observeActionOperation("GestureCallbackWait") { false })
        }
        diagnostics.endOperation(parent, "false")
        val capture = diagnostics.export(session.id)
        assertEquals(config, capture.boundaryEvents.single { it.serviceConfig != null }.serviceConfig)
        assertEquals(window, capture.keyEvents.single { it.reason == "callback_received" }.windowEvent)
        val outcomes = capture.keyEvents.mapNotNull { it.operation }.filter { it.parentOperationId == parent.id && it.outcome != null }
        assertEquals(listOf("null", "returned", "false"), outcomes.map { it.outcome })
        val json = StringBuilder().also { prepareDiagnosticArchive(capture).writeJson(it) }.toString()
        for (name in listOf("callbackUptimeMillis", "content_no_demand", "android.webkit.WebView", "serviceConfig",
            "PrivilegedTouch.tap", "GestureCallbackWait")) assertTrue(name, json.contains(name))
    }

    @Test fun timedOutReadCapturesObservedThreadWithoutChangingReadResultOrRetrying() {
        val diagnostic = MatchDiagnostics()
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val observed = Thread({
            started.countDown()
            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
        }, "host-main-fixture")
        val reader = li.gkd.app.matching.query.MatchNodeReader(diagnostic, observed)
        observed.start()
        try {
            assertTrue(started.await(1, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(7, reader.read { 7 })
            val session = diagnostic.start(MatchTimingPolicy())
            val calls = java.util.concurrent.atomic.AtomicInteger()
            try {
                reader.read(timeoutMillis = 20) {
                    calls.incrementAndGet()
                    release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                }
                fail("Expected a read timeout")
            } catch (error: li.gkd.app.matching.query.MatchNodeReadUnavailable) {
                assertEquals(li.gkd.app.matching.query.MatchNodeReadFailure.Timeout, error.reason)
            }
            val pressure = diagnostic.export(session.id).boundaryEvents.mapNotNull { it.nodePressure }.single()
            val executor = requireNotNull(pressure.executor)
            assertEquals(1, calls.get())
            assertEquals(1, executor.activeCount)
            assertEquals(0, executor.queueSize)
            val main = executor.threads.single { it.name == "host-main-fixture" }
            assertTrue(main.alive)
            assertTrue(main.stackTrace.any { it.contains("CountDownLatch.await") })
        } finally {
            release.countDown()
            reader.close()
            observed.join(1_000)
        }
    }

    @Test fun slowAndFailedSummariesSurviveOrdinaryQueryFloodWithoutGrowingCapacity() {
        val diagnostic = MatchDiagnostics()
        val session = diagnostic.start(MatchTimingPolicy(), recordQueries = true, recordSystem = true)
        fun append(index: Int, outcome: String, nanos: Long) {
            val evidence = li.gkd.app.matching.diagnostics.MatchQueryEvidence(
                li.gkd.app.matching.diagnostics.MatchQueryRecording(
                    index.toLong(), "rule:$index", li.gkd.app.matching.diagnostics.MatchSelectorPlan(emptyList()),
                    li.gkd.app.matching.diagnostics.MatchRecordedValue(
                        li.gkd.app.matching.diagnostics.MatchRecordedValueType.Null),
                    emptyList(), null, null, null, completed = false))
            diagnostic.registerQuery(session.id, evidence)
            evidence.finish(li.gkd.app.matching.diagnostics.MatchRecordedValue(
                li.gkd.app.matching.diagnostics.MatchRecordedValueType.Null), null,
                durationNanos = nanos, outcome = outcome)
            diagnostic.finishQuery(session.id, evidence)
        }
        append(0, "not_matched", 600_000_000L)
        append(1, "failed", 1L)
        append(2, "cancelled", 1L)
        repeat(2200) { append(it + 3, "not_matched", 1L) }
        val capture = diagnostic.export(session.id)
        assertEquals(2000, capture.queryRecordings.size)
        assertEquals(203L, capture.droppedQuerySummaries)
        assertTrue(capture.queryRecordings.map { it.rule }.containsAll(listOf("rule:0", "rule:1", "rule:2")))
        assertEquals("rule:2202", capture.queryRecordings.last().rule)
        val archive = li.gkd.app.matching.diagnostics.prepareDiagnosticArchive(capture)
        val exported = StringBuilder().also { archive.writeSection("querySummaries", true, it) }.toString()
        assertTrue(listOf("rule:0", "rule:1", "rule:2", "rule:2202").all { exported.contains("\"$it\"") })
        repeat(140) { append(it + 3000, "failed", 1L) }
        repeat(2100) { append(it + 4000, "not_matched", 1L) }
        val bounded = diagnostic.export(session.id).queryRecordings
        assertEquals(2000, bounded.size)
        assertEquals(128, bounded.count { it.outcome == "failed" })
        assertTrue(bounded.none { it.rule == "rule:3000" })
        assertTrue(bounded.any { it.rule == "rule:3139" })
        assertEquals("rule:6099", bounded.last().rule)
    }

    @Test fun normalEventsKeepTheActiveQueryAndCoalesceToTheLatestTask() = runBlocking {
        var clock = 0L
        val owner = Any()
        val events = arrayListOf<String>()
        val diagnostic = MatchDiagnostics()
        val coordinator = li.gkd.app.matching.MatchCoordinator(this, kotlinx.coroutines.Dispatchers.Unconfined,
            diagnostics = diagnostic, nowMillis = { clock }) { throw AssertionError(it) }
        coordinator.attach(owner)
        val session = diagnostic.start(MatchTimingPolicy())
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val finished = kotlinx.coroutines.CompletableDeferred<Unit>()
        try {
            coordinator.request(owner) {
                events.add("old")
                release.await()
                ensureCurrent()
                events.add("finished")
            }
            clock = 588
            coordinator.request(owner) { events.add("replaced") }
            coordinator.request(owner) {
                clock += 700
                ensureCurrent()
                events.add("latest")
                finished.complete(Unit)
            }
            release.complete(Unit)
            kotlinx.coroutines.withTimeout(2000) { finished.await() }
            assertEquals(listOf("old", "finished", "latest"), events)
            val capture = diagnostic.export(session.id)
            assertTrue((capture.keyEvents + capture.events).none { it.reason == "slow_query_superseded" })
        } finally {
            release.complete(Unit)
            coordinator.close()
        }
    }

    @Test fun coordinatorRequestsKeepTheirEventIdsEvenWhenQueuedWorkIsReplaced() = runBlocking {
        val diagnostic = MatchDiagnostics()
        val coordinator = li.gkd.app.matching.MatchCoordinator(this, kotlinx.coroutines.Dispatchers.Unconfined,
            diagnostics = diagnostic, nowMillis = { 10_000L }) { throw AssertionError(it) }
        val owner = Any()
        coordinator.attach(owner)
        val session = diagnostic.start(MatchTimingPolicy())
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val executed = arrayListOf<Long>()
        try {
            coordinator.request(owner, li.gkd.app.matching.diagnostics.MatchEventBatch(listOf(11), 11)) {
                executed.add(id)
                release.await()
            }
            coordinator.request(owner, li.gkd.app.matching.diagnostics.MatchEventBatch(listOf(12), 12)) {}
            coordinator.request(owner, li.gkd.app.matching.diagnostics.MatchEventBatch(listOf(13), 13)) {}
            val requests = diagnostic.export(session.id).keyEvents.filter {
                it.reason == "query_requested" || it.reason == "queued_behind_active_work"
            }
            assertEquals(listOf(11L, 12L, 13L), requests.map { it.eventBatch?.selectedEventId })
            assertEquals(3, requests.map { it.taskId }.distinct().size)
            assertNotNull(requests.last().blockingRunId)
            release.complete(Unit)
        } finally {
            release.complete(Unit)
            coordinator.close()
        }
        assertTrue(executed.isNotEmpty())
    }

    @Test fun ingressIdsReachNativeEventsAndRunsWithoutMislabelledTaskIds() {
        val base = File("src/main/java/com/sheepskip/app")
        val queue = base.resolve("engine/GkdServiceEventQueue.kt").readText()
        val host = base.resolve("engine/GkdExecutionHost.kt").readText()
        assertTrue(queue.contains("val eventId: Long?"))
        assertTrue(host.contains("diagnosticEventId = current.eventId"))
        assertTrue(host.contains("eventBatch ="))
        assertTrue(host.contains("query_follow_up"))
        assertFalse(host.contains("\"taskId\" to work.id"))
    }

    @Test fun routeUsesObservedReadsAndKeepsActionsDistinct() {
        val route = GkdQueryRoute()
        assertEquals("节点匹配 · 返回", route.description("back"))
        route.record(NodeReadOperation.Child)
        assertEquals("节点树查询 · 节点点击", route.description("clickNode"))
        route.record(NodeReadOperation.FindId)
        assertEquals("ID索引查询 · 坐标点击", route.description("clickCenter"))
        route.record(NodeReadOperation.FindText)
        assertEquals("ID/文字索引查询 · 节点长按", route.description("longClickNode"))
        assertEquals("node_match", GkdQueryRoute().code)
    }

    @Test fun oldDescriptionsSurviveButDuplicateGroupDoesNotInventAChannel() {
        fun record(desc: String) = SkipRecord("app", "应用", 1, "splash", desc, "rule", groupName = "开屏广告")
        for (description in listOf("文案模糊", "文案精确", "控件ID", "索引命中 跳过"))
            assertEquals(description, record(description).channelLabel())
        assertEquals("历史通道未记录", record("开屏广告").channelLabel())
        assertEquals("历史通道未记录", record("").channelLabel())
    }

    private fun observe(hit: Boolean, result: Boolean = true, missingRoot: Boolean = false,
        raw: String = "{matches:'[text=\"skip\"]'}"): Pair<List<String>, Int> = runBlocking {
        val loaded = GkdNativeLoader.load("""{id:667,name:'test',version:1,apps:[{id:'app.test',groups:[
            {key:0,name:'开屏广告',rules:[$raw]}]}]}""")
        val catalog = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten(),
            RuleRuntime(now = { 10000L }), { null }, { _, _ -> true })
        val snapshot = ForegroundRuleSnapshot(TopActivity("app.test"), false, catalog.summary("app.test"))
        val observations = arrayListOf<String>()
        var completions = 0
        val nodes = object : RuleQueryNodes<Int> {
            override suspend fun root(): Int? = if (missingRoot) null else 1
            override fun appId(node: Int) = "app.test"
            override suspend fun refresh(node: Int) = node
            override suspend fun match(rule: ResolvedRule, node: Int) = node.takeIf { hit }
            override suspend fun perform(rule: ResolvedRule, node: Int) = ActionResult("clickNode", result)
        }
        queryGkdWithSupplements(MatchWork(1, MatchTimingPolicy(), MatchDiagnostics()) { true },
            catalog.tier(snapshot, false), catalog.tier(snapshot, true), nodes, null,
            { true }, { _, _, _ -> }, {}, { _, _, _ -> completions++ },
            observed = { _, reason, _, action -> observations.add("$reason:${action?.result}") })
        observations to completions
    }

    @Test fun nativeSplashCanRetryAfterInitialFailureWithoutConsumingSuccessQuota() = runBlocking {
        for (pkg in listOf("com.nowcasting.activity", "com.alibaba.ailabs.tg", "com.xunlei.downloadprovider")) {
        assertFalse(SplashNodeClickPolicy.applies(pkg, RuleCategory.SPLASH))
        val loaded = GkdNativeLoader.load("""{id:667,name:'test',version:1,apps:[{id:'$pkg',groups:[
            {key:0,name:'开屏广告',actionMaximum:1,actionCd:1000,rules:[{matches:'[text="跳过"]'}]}]}]}""")
        var now = 10000L
        var ready = false
        var attempts = 0
        var commits = 0
        val catalog = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten(),
            RuleRuntime(now = { now }), { null }, { _, _ -> true })
        val snapshot = ForegroundRuleSnapshot(TopActivity(pkg), false, catalog.summary(pkg))
        val rule = snapshot.appRules.single()
        rule.resetState(now)
        val nodes = object : RuleQueryNodes<Int> {
            override suspend fun root() = 1
            override fun appId(node: Int) = pkg
            override suspend fun refresh(node: Int) = node
            override suspend fun match(rule: ResolvedRule, node: Int) = node
            override suspend fun perform(rule: ResolvedRule, node: Int): ActionResult {
                attempts++
                return ActionResult("clickCenter", ready)
            }
        }
        suspend fun query(id: Long) = queryGkdWithSupplements(
            MatchWork(id, MatchTimingPolicy(), MatchDiagnostics()) { true }, catalog.tier(snapshot, false),
            catalog.tier(snapshot, true), nodes, null, { true }, { _, _, _ -> }, {},
            { matched, _, _ -> matched.trigger(); commits++ })
        query(1)
        assertEquals(0, commits)
        assertEquals(RuleStatus.Ready, rule.status)
        now += 1200
        ready = true
        query(2)
        assertEquals(1, commits)
        assertEquals(RuleStatus.ActionLimitReached, rule.status)
        query(3)
        assertEquals(2, attempts)
        assertEquals(1, commits)
        }
    }

    @Test fun failedPhysicalActionIsObservableWithoutCompletingOrConsumingQuota() {
        val (observations, completed) = observe(hit = true, result = false)
        assertEquals(listOf("action_finished:false"), observations)
        assertEquals(0, completed)
    }

    @Test fun selectorMissAndUnavailableRootAreSeparatelyObservable() {
        assertEquals(listOf("not_matched:null"), observe(hit = false).first)
        assertEquals(listOf("node_unavailable:null"), observe(hit = false, missingRoot = true).first)
    }

    @Test fun explicitZeroQuotaIsObservableAndDoesNotDispatch() {
        val (observations, completed) = observe(hit = true, raw = "{actionMaximum:0,matches:'[text=\"skip\"]'}")
        assertTrue(observations.any { it.startsWith("ActionLimitReached:") })
        assertEquals(0, completed)
    }

    @Test fun successfulObservationDoesNotDuplicateCompletion() {
        assertEquals(listOf("action_finished:true") to 1, observe(hit = true))
    }

    @Test fun diagnosticSamplingRemainsBoundedAndRejectsContentFields() {
        val log = StructuredRunLog(timeMs = { 1000 }, monotonicMs = { 1000 })
        repeat(10000) { log.sampleEvent("same-rule", 2000, "native.rule", arrayOf(
            "reason" to "not_matched", "text" to "private message", "desc" to "private image")) }
        val snapshot = log.snapshot()
        assertEquals(1, snapshot.diagnostics.records.size)
        assertEquals(9999L, snapshot.sampledOut)
        assertFalse(snapshot.diagnostics.jsonl().contains("private"))
        assertTrue(snapshot.diagnostics.jsonl().contains("not_matched"))
    }

    @Test fun nativeHostExportsFailuresAndReadReasonsWithoutEnablingDetailedNodeCapture() {
        val host = File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        assertTrue(host.contains("if (!result.result) RunLog.event(\"action.result\""))
        assertTrue(host.contains("observedRule(rule, reason, matched, result"))
        assertTrue(host.contains("error.reason.wireValue"))
        assertFalse(host.contains("startDiagnostics("))
        assertTrue(host.contains("currentCatalog.diagnosticModelsFor(pkg)"))
        val engine = File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()
        assertTrue(engine.contains("matchDesc = route"))
        val service = File("src/main/java/com/sheepskip/app/SkipService.kt").readText()
        assertTrue(service.contains("\"native.ingress\""))
    }
}
