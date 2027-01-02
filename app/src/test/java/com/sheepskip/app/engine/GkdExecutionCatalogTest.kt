package com.sheepskip.app.engine

import java.io.File
import kotlinx.coroutines.runBlocking
import li.gkd.app.matching.ForegroundRuleSnapshot
import li.gkd.app.matching.MatchWork
import li.gkd.app.matching.retainUnaffectedExecution
import li.gkd.app.matching.diagnostics.MatchDiagnostics
import li.gkd.app.matching.input.MatchTimingPolicy
import li.gkd.app.matching.query.RuleQueryNodes
import li.gkd.app.matching.query.queryRules
import li.gkd.app.model.ActionResult
import li.gkd.app.rule.ResolvedRule
import li.gkd.app.rule.RuleRuntime
import li.gkd.app.rule.RuleStatus
import li.gkd.app.rule.TopActivity
import org.junit.Assert.*
import org.junit.Test

class GkdExecutionCatalogTest {
    @Test fun snapshotAlternativesAreNewestFirstAndOnlyACompleteMissFallsBack() = runBlocking {
        for (outcome in listOf("hit", "miss", "incomplete", "failed", "delay", "cooldown")) {
            val runtime = RuleRuntime(now = { 10_000L })
            fun item(at: Long) = GkdRuleDocument.load(GkdRuleDocument.fromModels(listOf(Rule(
                "learned:app.test:snapshot:$at", RuleSource.LEARNED, RuleCategory.SPLASH,
                "app.test", "[vid=\"close\"]", activityIds = listOf("app.test.Main"),
                note = "开屏广告·自建", nativeActionCdMs = 0L)))).models.single()
            val first = GkdRuleDocument.saveSnapshot(GkdRuleDocument.empty(), item(10), now = 100)
            val second = GkdRuleDocument.saveSnapshot(first.document, item(20),
                GkdRuleDocument.SnapshotSaveMode.KEEP_BOTH, now = 200)
            val configured = when (outcome) {
                "cooldown" -> GkdRuleDocument.changeCustom(second.document, second.rule,
                    GkdRuleDocument.customEdit(second.rule).copy(actionCd = "2000"))
                "delay" -> GkdRuleDocument.changeCustom(second.document, second.rule,
                    GkdRuleDocument.customEdit(second.rule).copy(delay = "500"))
                else -> second.document
            }
            val document = GkdRuleDocument.load(configured)
            val graph = GkdExecutionCatalog(emptyList<Any>(), emptyList(), runtime, { null }, { _, _ -> true },
                nativeDocuments = listOf(document))
            val snapshot = ForegroundRuleSnapshot(TopActivity("app.test", "app.test.Main"), false, graph.summary("app.test"))
            val matched = arrayListOf<String>()
            val actions = arrayListOf<String>()
            val latest = snapshot.currentRules.single { graph.identities[it]!!.id == second.rule.id }
            if (outcome == "cooldown") latest.trigger()
            val nodes = object : RuleQueryNodes<Int> {
                override fun alternativesKey(rule: ResolvedRule) = graph.snapshotAlternative(rule)
                override fun alternativesRank(rule: ResolvedRule) = graph.identities[rule]!!.creationTime ?: 0L
                override suspend fun root() = 1
                override fun appId(node: Int) = "app.test"
                override suspend fun refresh(node: Int) = node
                override suspend fun match(rule: ResolvedRule, node: Int): Int? {
                    val id = graph.identities[rule]!!.id
                    matched += id
                    if (id == second.rule.id && outcome == "miss") return null
                    if (id == second.rule.id && outcome == "incomplete")
                        throw li.gkd.app.matching.query.MatchQueryIncomplete(li.gkd.app.matching.query.MatchQueryIncompleteReason.ChildLimit)
                    return node
                }
                override suspend fun perform(rule: ResolvedRule, node: Int): ActionResult {
                    actions += graph.identities[rule]!!.id
                    return ActionResult("clickNode", outcome != "failed")
                }
            }
            queryRules(MatchWork(1, MatchTimingPolicy(), MatchDiagnostics()) { true }, snapshot, nodes,
                null, false, { true }, { _, _, _ -> }, {}, { _, _, _ -> })
            assertEquals(outcome, if (outcome == "miss") listOf(second.rule.id, first.rule.id)
                else if (outcome == "cooldown") emptyList<String>() else listOf(second.rule.id), matched)
            assertEquals(outcome, when (outcome) {
                "incomplete", "delay", "cooldown" -> emptyList<String>()
                "miss" -> listOf(first.rule.id)
                else -> listOf(second.rule.id)
            }, actions)
        }
    }

    @Test fun coolapkReceiptAndComicAdAreScopedToRealSubscription() {
        val graph = catalog(File("src/main/assets/gkd.json5").readText(), RuleRuntime(now = { 10_000L }))
        val pkg = "com.coolapk.market"
        val current = ForegroundRuleSnapshot(TopActivity(pkg, "$pkg.view.feed.FeedDetailActivityV8"), false, graph.summary(pkg))
        val steps = current.activityRules.filter { it.g.group.key == 0 }.associateBy { it.key }
        for (key in 0..2) {
            val step = steps.getValue(key)
            assertEquals(key, coolapkFeedStep(graph.identities.getValue(step), step))
        }
        val entry = steps.getValue(0)
        val model = graph.identities.getValue(entry)
        fun receipt(ok: Boolean) = AutoplayHandoff.capture(model, entry, ActionResult("clickNode", ok), current, 10, 10000L)
        assertNull(receipt(false))
        val pending = checkNotNull(receipt(true))
        assertFalse(pending.commit(current, pkg, 10, 10100, 3000) { true })
        assertFalse(pending.commit(current, "other", 11, 10100, 3000) { true })
        assertFalse(pending.commit(current, pkg, 11, 13000, 3000) { true })
        assertTrue(pending.commit(current, pkg, 11, 10100, 3000) { true })
        assertEquals(RuleStatus.Ready, steps.getValue(1).status)
        val comic = graph.summary("com.kylin.read").appIdToRules.getValue("com.kylin.read").single { it.g.group.key == 1 }
        assertTrue(ComicAdSwipe.applies(graph.identities.getValue(comic), comic))
        fun valid(page: String? = ComicAdSwipe.PLAYER, visible: Boolean = true, desc: String = "广告", y: Int = 20) =
            ComicAdSwipe.valid(page, visible, desc, 10, y, 40, y + 20, 100, 200)
        assertTrue(valid())
        assertFalse(valid(null))
        assertFalse(valid(visible = false))
        assertFalse(valid(desc = "预告"))
        assertFalse(valid(y = 190))
    }

    @Test fun autoplayLongPressBeforePanelConfirmationReleasesOnlyTheMatchingBranch() = runBlocking {
        val raw = File("src/main/assets/gkd.json5").readText()
        for (alreadyOn in listOf(false, true)) {
            val graph = catalog(raw, RuleRuntime(now = { 10_000L }))
            for ((pkg, group) in mapOf("com.ss.android.ugc.aweme" to 40, "com.ss.android.ugc.aweme.lite" to 19)) {
                val top = TopActivity(pkg, "com.ss.android.ugc.aweme.main.MainActivity")
                val summary = graph.summary(pkg)
                val rules = summary.appIdToRules.getValue(pkg).filter { it.g.group.key == group }
                fun snapshot() = ForegroundRuleSnapshot(top, false, summary.copy(
                    globalRules = emptyList(), appIdToRules = mapOf(pkg to rules)))
                val current = snapshot()
                val entry = current.currentRules.single { it.key == 1 }
                val model = graph.identities.getValue(entry)
                val result = ActionResult("longClickCenter", true)
                fun pending() = checkNotNull(AutoplayHandoff.capture(model, entry, result, current, 3476, 10_000L))
                assertNull(AutoplayHandoff.capture(model, entry, ActionResult("longClickCenter", false), current, 3476, 10_000L))
                assertNull(AutoplayHandoff.capture(model.copy(nativeSourceKey = "aux:other"), entry, result, current, 3476, 10_000L))
                assertFalse(pending().commit(snapshot(), pkg, 3482, 10_026L, 3000L) { true })
                assertFalse(pending().commit(current, "other.app", 3482, 10_026L, 3000L) { true })
                assertFalse(pending().commit(current, pkg, 3476, 10_026L, 3000L) { true })
                assertFalse(pending().commit(current, pkg, 3482, 13_000L, 3000L) { true })
                assertFalse(pending().commit(current, pkg, 3482, 10_026L, 3000L) { false })
                assertEquals(RuleStatus.Ready, entry.status)
                assertTrue(rules.drop(1).all { it.status == RuleStatus.PrerequisitePending })
                // PJD110 run 16653: focus changed 44 ms before the action result. The next
                // query confirms the panel 26 ms later. The invalidated work must still stop.
                val policy = MatchTimingPolicy()
                var now = 9_459L
                val input = GkdExecutionInput(li.gkd.app.matching.input.ForegroundIdentity(pkg, top.activityId), { now }) {}
                input.windowState(3476, pkg, top.activityId, now, policy)
                val page = input.page
                var receipt: AutoplayHandoff? = null
                val press = object : RuleQueryNodes<Int> {
                    override suspend fun root() = 3476
                    override fun appId(node: Int) = pkg
                    override suspend fun refresh(node: Int) = node
                    override suspend fun match(rule: ResolvedRule, node: Int) = node.takeIf { rule === entry }
                    override suspend fun perform(rule: ResolvedRule, node: Int): ActionResult {
                        now = 9_956L
                        input.windowEvidenceChanged()
                        now = 10_000L
                        return result
                    }
                }
                val error = runCatching {
                    queryRules(MatchWork(1, policy, MatchDiagnostics()) { input.page === page }, current,
                        press, null, false, { input.page === page }, { _, _, _ -> }, {}, { rule, node, outcome ->
                            if (input.page === page) rule.trigger()
                            else receipt = AutoplayHandoff.capture(model, rule, outcome, current, node, now)
                        })
                }.exceptionOrNull()
                assertEquals("execution_context_changed", error?.message)
                assertEquals(RuleStatus.PrerequisitePending, rules[1].status)
                now += 26L
                assertFalse(input.acceptRoot(page, 3476, pkg, policy))
                assertTrue(input.acceptRoot(input.page, 3482, pkg, policy))
                val acknowledged = checkNotNull(receipt)
                assertTrue(acknowledged.commit(current, input.capturePackage(3482), 3482, now, policy.followUpWindowMillis) { it === entry })
                assertFalse(acknowledged.commit(current, pkg, 3482, 10_027L, 3000L) { true })
                assertEquals(RuleStatus.ActionLimitReached, entry.status)
                assertTrue(rules.drop(1).all { it.status == RuleStatus.Ready })
                val performed = mutableListOf<Int?>()
                val nodes = object : RuleQueryNodes<Int> {
                    override suspend fun root() = 3482
                    override fun appId(node: Int) = pkg
                    override suspend fun refresh(node: Int) = node
                    override suspend fun match(rule: ResolvedRule, node: Int): Int? {
                        assertEquals(3482, node)
                        return node.takeIf { rule.key == 1 || rule.key == (if (alreadyOn) 3 else 2) }
                    }
                    override suspend fun perform(rule: ResolvedRule, node: Int): ActionResult {
                        performed.add(rule.key)
                        return ActionResult(rule.parameters.action ?: "click", true)
                    }
                }
                repeat(2) { queryRules(MatchWork(2, MatchTimingPolicy(), MatchDiagnostics()) { true }, current,
                    nodes, null, false, { true }, { _, _, _ -> }, {}, { rule, _, _ -> rule.trigger() }) }
                assertEquals(listOf(if (alreadyOn) 3 else 2), performed)
            }
        }
    }

    @Test fun danmuUsesOneActionPerAppWithoutChangingDedicatedSplash() {
        val pkg = "tv.danmaku.bili"
        val raw = File("src/main/assets/gkd.json5").readText()
        var now = 10_000L
        val runtime = RuleRuntime(now = { now })
        val graph = catalog(raw, runtime)
        val rules = graph.definitions.appIdToRules.getValue(pkg)
        val close = rules.single { graph.identities[it]?.requiresDanmuConsent == true }
        assertEquals(0, close.index)
        assertEquals("app", close.parameters.resetMatchType.value)
        close.trigger()
        assertEquals(RuleStatus.ActionLimitReached, close.status)
        now += 5_000L // A manual re-open outlives the 3s cooldown, even after navigating within Bili.
        close.onActivityTransition(now, previouslyMatched = false)
        assertEquals(RuleStatus.ActionLimitReached, close.status)
        val rebuilt = catalog(raw, runtime)
        rebuilt.definitions.retainUnaffectedExecution(graph.definitions)
        val restored = rebuilt.definitions.appIdToRules.getValue(pkg).single { rebuilt.identities[it]?.requiresDanmuConsent == true }
        assertEquals(RuleStatus.ActionLimitReached, restored.status)
        runtime.onAppChanged(++now)
        restored.onActivityTransition(now, previouslyMatched = false)
        assertNotEquals(RuleStatus.ActionLimitReached, restored.status)
        assertTrue(rules.any { graph.identities[it]?.groupName == "开屏广告" && it.parameters.actionMaximum == 2 })
    }

    @Test fun globalSplashRequiresRealSkipEvidenceOnBiliAndRejectsPlayerControlsEverywhere() {
        fun ok(id: String, label: String, page: String = "", cls: String = "View", bili: Boolean = true) =
            SplashTargetGuard.accepts(bili, page, id, label, "", cls, false, false)
        assertTrue(ok("skip", "跳过 3s"))
        assertTrue(ok("tt_splash_skip_btn", ""))
        assertTrue(ok("", "跳过广告"))
        assertFalse(ok("", ""))
        assertFalse(ok("danmaku_switch", "跳过"))
        assertFalse(ok("skip", "Disable danmu"))
        assertFalse(ok("skip", "跳过", "com.bilibili.ship.theseus.detail.UnitedBizDetailsActivity"))
        assertFalse(ok("skip", "跳过片头", bili = false))
        assertFalse(ok("skip", "01:23", bili = false))
        assertFalse(ok("skip", "跳过", cls = "android.widget.CheckBox", bili = false))
        assertTrue(ok("", "", bili = false))
    }

    private fun catalog(raw: String, runtime: RuleRuntime): GkdExecutionCatalog {
        val loaded = GkdNativeLoader.load(raw)
        return GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten() + loaded.global,
            runtime, { null }, { _, _ -> true })
    }

    @Test fun contentDemandKeepsGlobalNewAppsAndNativePrerequisitesButNotDisabledRules() {
        val loaded = GkdNativeLoader.load("""{id:667,name:'test',version:1,
            globalGroups:[{key:9,name:'开屏广告-global',rules:[{matches:'[text="skip"]'}]}],
            apps:[{id:'app.test',groups:[{key:1,name:'分段广告-test',activityIds:['.Article'],rules:[
                {key:0,matches:'[text="ad"]',actionCd:30000},
                {key:1,preKeys:[0],matches:'[text="close"]'}]}]}]}""")
        var global = false
        var first = true
        var next = true
        fun build() = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten() + loaded.global,
            RuleRuntime(now = { 10000L }), { null }, { pkg, rule ->
                pkg != "app.off" && if (rule.isGlobal) global else if (rule.key == 0) first else next
            })
        val graph = build()
        assertTrue(graph.hasMatchDemand("app.test", "app.test.Article"))
        assertFalse(graph.hasMatchDemand("app.test", "app.test.Home"))
        assertTrue("unknown activity must not become a false negative", graph.hasMatchDemand("app.test"))
        assertFalse(graph.hasMatchDemand("new.app"))
        graph.definitions.appIdToRules.getValue("app.test").first().trigger()
        assertTrue("cooldown is not a disabled rule", graph.hasMatchDemand("app.test", "app.test.Article"))
        first = false
        val successor = build()
        assertEquals(RuleStatus.PrerequisitePending, successor.definitions.appIdToRules.getValue("app.test").single().status)
        assertTrue("pending prerequisites still need content events", successor.hasMatchDemand("app.test", "app.test.Article"))
        next = false
        assertFalse(build().hasMatchDemand("app.test"))
        global = true
        val withGlobal = build()
        assertTrue("new packages remain eligible for global rules", withGlobal.hasMatchDemand("new.app"))
        assertFalse(withGlobal.hasMatchDemand("app.off"))
    }

    @Test fun contentAdmissionDistinguishesNoDemandFromUnconfirmedForeground() {
        assertEquals(GkdContentAdmission.IGNORE, GkdContentAdmission.decide(false, true))
        assertEquals(GkdContentAdmission.CONFIRM, GkdContentAdmission.decide(false, false))
        assertEquals(GkdContentAdmission.MATCH, GkdContentAdmission.decide(true, true))
        assertEquals(GkdContentAdmission.MATCH, GkdContentAdmission.decide(true, false))
        assertEquals(GkdContentAdmission.CONFIRM, GkdContentAdmission.decide(null, true))
        assertEquals(GkdContentAdmission.CONFIRM, GkdContentAdmission.decide(null, false))
        var roots = 0
        var sources = 0
        fun dispatch(demand: Boolean?, confirmed: Boolean) {
            when (GkdContentAdmission.decide(demand, confirmed)) {
                GkdContentAdmission.IGNORE -> Unit
                GkdContentAdmission.CONFIRM -> roots++
                GkdContentAdmission.MATCH -> { roots++; sources++ }
            }
        }
        repeat(1000) { dispatch(false, true) }
        assertEquals(0, roots)
        assertEquals(0, sources)
        dispatch(false, false)
        assertEquals("unconfirmed foreground retains safety confirmation", 1, roots)
        assertEquals(0, sources)
        dispatch(true, true)
        assertEquals(2, roots)
        assertEquals(1, sources)
    }

    @Test fun currentSnapshotDemandCorrectsCachedNegativesWithoutTrustingOldSnapshots() {
        assertEquals("current nonempty execution snapshot repairs a cached negative", GkdContentAdmission.MATCH,
            GkdContentAdmission.decide(false, true, snapshotDemand = true))
        assertEquals("the current empty page can ignore content despite app-wide demand", GkdContentAdmission.IGNORE,
            GkdContentAdmission.decide(true, true, snapshotDemand = false))
        assertEquals("old snapshot is represented by no override", GkdContentAdmission.MATCH,
            GkdContentAdmission.decide(true, true, snapshotDemand = null))
        assertEquals("unknown/loading config keeps confirmation", GkdContentAdmission.CONFIRM,
            GkdContentAdmission.decide(null, true, snapshotDemand = null))
        assertEquals("unconfirmed foreground is never ignored for lack of rules", GkdContentAdmission.CONFIRM,
            GkdContentAdmission.decide(false, false, snapshotDemand = null))
    }

    @Test fun contentGateRunsBeforeEventOwnershipAndNodeReads() {
        val host = File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        val ingress = host.substringAfter("fun event(event: AccessibilityEvent").substringBefore("private val operationSlot")
        assertTrue(ingress.indexOf("acceptsContentEvent(") in 0 until ingress.indexOf("val owned = A11yEvent("))
        assertTrue(ingress.indexOf("val owned = A11yEvent(") in 0 until ingress.indexOf("current.defer(owned)"))
        val consume = host.substringAfter("private suspend fun consumeEvent(").substringBefore("private suspend fun <T> readNode(")
        assertTrue(consume.indexOf("contentAdmission(") in 0 until consume.indexOf("requestRoot(byEvent = true"))
        assertTrue(consume.indexOf("!available") in 0 until consume.indexOf("event.takeSource()"))
        assertTrue("the consumer must honor current snapshot corrections", consume.contains(
            "admission == GkdContentAdmission.MATCH else demand == true"))
    }

    @Test fun sourceDispatchUsesThePageConfirmedByUpdate() {
        val source = File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
            .substringAfter("private suspend fun consumeEvent(").substringBefore("private suspend fun <T> readNode(")
        val accepted = source.substringAfter("val value = update()").substringBefore("confirmedWindow(")
        assertTrue(accepted.contains("PageNode(input.page, node, event.diagnosticEventId,"))
        assertTrue(accepted.contains("MatchEventKind.Content") && accepted.contains("event.sourceTimeMillis else 0L"))
        assertTrue(accepted.contains("context.priorityInterrupt.sourceArrived()"))
        val dispatch = source.substringAfter("confirmedWindow(").substringBefore("request(byEvent = true")
        assertFalse(dispatch.contains("input.page !== start.first"))
        assertTrue(dispatch.contains("input.page !== queryPage") && dispatch.contains("epoch !== sourceEpoch"))
    }

    @Test fun emptyContentShortcutMustNotHideAConfigurationChange() {
        val source = File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        val beforePrepare = source.substringAfter("private suspend fun consumeEvent(").substringBefore("prepareCatalog(event.key.appId)")
        assertFalse("the old snapshot cannot bypass catalog refresh", beforePrepare.contains("snapshot.currentRules.isEmpty()"))
        val admission = source.substringAfter("private fun contentAdmission(").substringBefore("fun acceptsContentEvent(")
        assertTrue(admission.contains("repo.loaded && catalog != null && revision == settings.revision.intValue"))
        assertTrue(admission.contains("snapshot.ruleSummary.appIdToRules === catalog?.definitions?.appIdToRules"))
        assertTrue(source.substringAfter("private fun prepareCatalog(").substringBefore("val source = repo.nativeSnapshot()")
            .contains("if (!repo.loaded) return"))
    }

    @Test fun observedAppOffThenOnDropsQuotaButUnchangedRebuildRetainsIt() {
        val loaded = GkdNativeLoader.load("""{id:667,name:'test',version:1,apps:[{id:'app.test',groups:[
            {key:0,name:'开屏广告',actionMaximum:1,rules:[{key:0,matches:'[text="跳过"]'}]}]}]}""")
        val runtime = RuleRuntime(now = { 10_000L })
        var enabled = true
        fun build() = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten(),
            runtime, { null }, { _, _ -> enabled }).definitions
        val first = build()
        val rule = first.appIdToRules.getValue("app.test").single()
        rule.trigger()
        assertEquals(RuleStatus.ActionLimitReached, rule.status)
        val rebuilt = build()
        rebuilt.retainUnaffectedExecution(first)
        assertEquals(RuleStatus.ActionLimitReached, rebuilt.appIdToRules.getValue("app.test").single().status)
        enabled = false
        val off = build()
        off.retainUnaffectedExecution(rebuilt)
        assertTrue(off.appIdToRules.getValue("app.test").isEmpty())
        enabled = true
        val on = build()
        on.retainUnaffectedExecution(off)
        assertEquals(RuleStatus.Ready, on.appIdToRules.getValue("app.test").single().status)
    }

    @Test fun wholeBundledSubscriptionBuildsOriginalRulesWithoutBranchExpansion() {
        val loaded = GkdNativeLoader.load(File("src/main/assets/gkd.json5").readText())
        val runtime = RuleRuntime(now = { 10_000L })
        val catalog = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten() + loaded.global,
            runtime, { null }, { _, _ -> true })
        var count = 0
        for (app in loaded.subscription.apps) {
            val summary = catalog.summary(app.id)
            for (rule in summary.appIdToRules[app.id].orEmpty()) {
                assertSame(rule.rule, app.groups.first { it.key == rule.g.group.key }.rules[rule.index])
                assertEquals(rule.parameters.preKeys, rule.rule.preKeys.orEmpty().toSet())
                count++
            }
        }
        assertTrue("All bundled apps are covered, not only WeChat/Weibo", count > 3000)
    }

    @Test fun threeStepChainFinishesWithinOneNativeQueryWithoutHostRescan() = runBlocking {
        val runtime = RuleRuntime(now = { 10_000L })
        val catalog = catalog("""{id:667,name:'test',version:1,apps:[{id:'app.test',groups:[{key:0,name:'分段广告-test',rules:[
            {key:0,matches:'[text="广告"]'},
            {key:25,preKeys:[0],matches:'[text="关闭该广告"]'},
            {key:50,preKeys:[25],matches:'[text="直接关闭"]'}]}]}]}""", runtime)
        val summary = catalog.summary("app.test")
        val snapshot = ForegroundRuleSnapshot(TopActivity("app.test", "app.test.Home"), false, summary)
        val actions = arrayListOf<Int?>()
        var stage = 0
        val nodes = object : RuleQueryNodes<Int> {
            override suspend fun root() = 1
            override fun appId(node: Int) = "app.test"
            override suspend fun refresh(node: Int) = node
            override suspend fun match(rule: ResolvedRule, node: Int) = node.takeIf {
                rule.key == listOf(0, 25, 50).getOrNull(stage)
            }
            override suspend fun perform(rule: ResolvedRule, node: Int): ActionResult {
                actions.add(rule.key); stage++
                return ActionResult("clickNode", true)
            }
        }
        queryRules(MatchWork(1, MatchTimingPolicy(), MatchDiagnostics()) { true }, snapshot, nodes,
            null, false, { true }, { _, _, _ -> fail("No added delay") }, {}, { r, _, _ -> r.trigger() })
        assertEquals(listOf(0, 25, 50), actions)
        assertEquals(50, runtime.lastTriggerRule?.key)
    }

    @Test fun falseNodeResultNeverUnlocksNextStep() = runBlocking {
        val runtime = RuleRuntime(now = { 10_000L })
        val catalog = catalog("""{id:667,name:'test',version:1,apps:[{id:'app.test',groups:[{key:0,name:'分段广告-test',rules:[
            {key:0,matches:'[text="广告"]'}, {key:1,preKeys:[0],matches:'[text="关闭"]'}]}]}]}""", runtime)
        val summary = catalog.summary("app.test")
        val calls = arrayListOf<Int?>()
        val nodes = object : RuleQueryNodes<Int> {
            override suspend fun root() = 1
            override fun appId(node: Int) = "app.test"
            override suspend fun refresh(node: Int) = node
            override suspend fun match(rule: ResolvedRule, node: Int) = node
            override suspend fun perform(rule: ResolvedRule, node: Int): ActionResult {
                calls.add(rule.key); return ActionResult("clickNode", false)
            }
        }
        queryRules(MatchWork(1, MatchTimingPolicy(), MatchDiagnostics()) { true },
            ForegroundRuleSnapshot(TopActivity("app.test"), false, summary), nodes, null, false,
            { true }, { _, _, _ -> }, {}, { r, _, _ -> r.trigger() })
        assertEquals(listOf(0), calls)
        assertNull(runtime.lastTriggerRule)
        assertEquals(RuleStatus.PrerequisitePending, summary.appIdToRules.getValue("app.test")[1].status)
    }

    @Test fun disabledPredecessorDoesNotMakeSuccessorUnconditional() {
        val runtime = RuleRuntime(now = { 10_000L })
        val loaded = GkdNativeLoader.load("""{id:667,name:'test',version:1,apps:[{id:'app.test',groups:[{key:0,name:'分段广告-test',rules:[
            {key:0,matches:'[text="广告"]'}, {key:1,preKeys:[0],matches:'[text="关闭"]'}]}]}]}""")
        val catalog = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten(), runtime,
            { null }, { _, rule -> rule.key != 0 })
        val rules = catalog.summary("app.test").appIdToRules.getValue("app.test")
        assertEquals(1, rules.size)
        assertEquals(RuleStatus.PrerequisitePending, rules.single().status)
    }

    @Test fun foregroundChangesReuseOriginalGlobalAndAppExecutions() {
        val runtime = RuleRuntime(now = { 10_000L })
        val catalog = catalog("""{id:667,name:'test',version:1,
            globalGroups:[{key:0,name:'开屏广告-global',rules:[{matches:'[text="skip"]'}]}],
            apps:[{id:'app.a',groups:[{key:1,name:'分段广告-a',rules:'[text="a"]'}]},
                  {id:'app.b',groups:[{key:1,name:'分段广告-b',rules:'[text="b"]'}]}]}""", runtime)
        val first = catalog.summary("app.a")
        val second = catalog.summary("app.b")
        val returning = catalog.summary("app.a")
        assertSame(first.globalRules.single(), second.globalRules.single())
        assertSame(first.appIdToRules.getValue("app.a").single(), returning.appIdToRules.getValue("app.a").single())
        assertTrue(first.appIdToRules.containsKey("app.b"))
        assertNotNull(catalog.identities[first.globalRules.single()])
    }

    @Test fun identicalScopeKeysInDifferentAppsNeverSharePrerequisites() {
        val runtime = RuleRuntime(now = { 10_000L })
        val catalog = catalog("""{id:667,name:'test',version:1,apps:[
            {id:'app.a',groups:[{key:1,name:'分段广告-base',rules:[{key:0,matches:'[text="a"]'}]},
                {key:2,name:'分段广告-next',scopeKeys:[1],rules:[{key:1,preKeys:[0],matches:'[text="next"]'}]}]},
            {id:'app.b',groups:[{key:1,name:'分段广告-base',rules:[{key:0,matches:'[text="b"]'}]},
                {key:2,name:'分段广告-next',scopeKeys:[1],rules:[{key:1,preKeys:[0],matches:'[text="next"]'}]}]}]}""", runtime)
        val rulesA = catalog.summary("app.a").appIdToRules.getValue("app.a")
        val rulesB = catalog.summary("app.b").appIdToRules.getValue("app.b")
        rulesA[0].trigger()
        assertEquals(RuleStatus.Ready, rulesA[1].status)
        assertEquals(RuleStatus.PrerequisitePending, rulesB[1].status)
        rulesB[0].trigger()
        assertEquals(RuleStatus.Ready, rulesB[1].status)
        assertEquals(RuleStatus.PrerequisitePending, rulesA[1].status)
    }

    @Test fun globalUserSwitchIsPerAppWithoutReplacingExecution() {
        val runtime = RuleRuntime(now = { 10_000L })
        val loaded = GkdNativeLoader.load("""{id:667,name:'test',version:1,
            globalGroups:[{key:0,name:'开屏广告-global',rules:[{matches:'[text="skip"]'}]}]}""")
        val catalog = GkdExecutionCatalog(listOf(loaded.subscription), loaded.global, runtime,
            { null }, { pkg, _ -> pkg != "app.off" })
        val first = catalog.summary("app.on").globalRules.single()
        assertTrue(catalog.summary("app.off").globalRules.isEmpty())
        assertSame(first, catalog.summary("app.other").globalRules.single())
        assertNotNull(catalog.identities[first])
    }

    @Test fun customLabelsExtendOneNativeRuleAndKeepItsLimitsAndExclusions() {
        val loaded = GkdNativeLoader.load("""{id:667,name:'test',version:1,
            globalGroups:[{key:0,name:'开屏广告-全局',matchTime:10000,actionMaximum:2,
                rules:[{key:0,excludeMatches:'[text="搜索"]',anyMatches:['[text="skip"]']}]}]}""")
        val graph = GkdExecutionCatalog(listOf(loaded.subscription), loaded.global,
            RuleRuntime(now = { 10_000L }), { null }, { pkg, _ -> pkg != "app.off" },
            customSplashLabels = setOf("立即进入", "No thanks", "A|B"))
        val rule = graph.summary("app.on").globalRules.single()
        assertEquals(2, rule.anyMatches.size)
        assertEquals(listOf("[text=\"搜索\"]"), rule.rule.excludeMatches)
        assertEquals(2, rule.parameters.actionMaximum)
        assertEquals(10000L, rule.parameters.matchTime)
        assertSame(rule, graph.summary("app.other").globalRules.single())
        assertTrue(graph.summary("app.off").globalRules.isEmpty())
        assertEquals(listOf("[text=\"skip\"]"), loaded.subscription.globalGroups.single().rules.single().anyMatches)
        assertNotNull(graph.identities[rule])
    }

    @Test fun customLabelsCannotBypassNativePageAppTimeOrActionLimits() {
        val loaded = GkdNativeLoader.load("""{id:667,name:'test',version:1,globalGroups:[
            {key:0,name:'开屏广告-全局',matchTime:10000,actionMaximum:1,resetMatch:'app',
             apps:[{id:'app.test',activityIds:['.Splash'],excludeActivityIds:['.SplashPay']},
                   {id:'app.excluded',enable:false}],
             rules:[{key:0,anyMatches:['[text="跳过"]']}]}]}""")
        var now = 1000L
        val runtime = RuleRuntime(now = { now })
        val graph = GkdExecutionCatalog(listOf(loaded.subscription), loaded.global, runtime,
            { null }, { pkg, _ -> pkg != "app.off" }, customSplashLabels = setOf("关闭"))
        val rule = graph.definitions.globalRules.single()
        assertTrue(rule.matchActivity("app.test", "app.test.Splash"))
        assertFalse(rule.matchActivity("app.test", "app.test.Home"))
        assertFalse(rule.matchActivity("app.test", "app.test.SplashPay"))
        assertFalse(rule.matchActivity("app.excluded"))
        assertTrue(graph.summary("app.off").globalRules.isEmpty())
        rule.resetState(now)
        assertEquals(RuleStatus.Ready, rule.status)
        now += 10001L
        assertEquals(RuleStatus.MatchTimeout, rule.status)
        rule.resetState(now)
        rule.trigger()
        assertEquals(RuleStatus.ActionLimitReached, rule.status)
        rule.onActivityTransition(now + 1000L, previouslyMatched = true)
        assertEquals(RuleStatus.ActionLimitReached, rule.status)
        assertEquals(listOf("[text=\"跳过\"]"), loaded.subscription.globalGroups.single().rules.single().anyMatches)
    }

    @Test fun crossSourceSameNameGroupsBothSurviveInExecutionCatalog() {
        val main = GkdNativeLoader.load("""{id:667,name:'main',version:1,apps:[{id:'app.x',groups:[
            {key:0,name:'开屏广告',rules:[{matches:'[text="main"]'}]}]}]}""", "gkd")
        val aux = GkdNativeLoader.load("""{id:900,name:'aux',version:1,apps:[{id:'app.x',groups:[
            {key:0,name:'开屏广告',rules:[{matches:'[text="aux"]'}]}]}]}""", "aux:seed-x")
        val catalog = GkdExecutionCatalog(
            listOf(RuleRepository.SourceSubscription("main", main.subscription),
                RuleRepository.SourceSubscription("aux:seed-x", aux.subscription)),
            main.byApp.values.flatten() + aux.byApp.values.flatten(),
            RuleRuntime(now = { 10_000L }), { null }, { _, _ -> true })
        val rules = catalog.definitions.appIdToRules.getValue("app.x")
        assertEquals(2, rules.size)
        assertEquals(2, rules.mapNotNull { catalog.identities[it]?.id }.toSet().size)
    }

    private fun momentsSubscription(id: Long = 667L, pkg: String = "com.tencent.mm", group: Int = 0,
        name: String = "分段广告-朋友圈广告", action: String = "back", source: String = "gkd") =
        GkdNativeLoader.load("""{id:$id,name:'test',version:669,apps:[{id:'$pkg',groups:[
            {key:$group,name:'$name',desc:'保留原说明',rules:[
                {key:1,matches:'[text="广告"]'},
                {key:25,preKeys:[1],matches:'[text="关闭"]'},
                {key:100,name:'⑤误触后-按[返回键]',preKeys:[1],action:'$action',matches:'[parent=null]'},
                {key:101,preKeys:[100],matches:'[text="后续"]'}]}]}]}""", source)

    @Test fun momentsAutomaticBackIsPausedWithoutChangingDefinitionsLabelsOrOtherSteps() {
        val loaded = momentsSubscription()
        val original = loaded.subscription.apps.single().groups.single()
        val rawBack = original.rules.single { it.key == 100 }
        val graph = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten(),
            RuleRuntime(now = { 10_000L }), { null }, { _, _ -> true })
        val summary = graph.summary("com.tencent.mm")
        val rules = summary.appIdToRules.getValue("com.tencent.mm")
        assertEquals(listOf(1, 25, 101), rules.map { it.key })
        assertEquals(listOf(0, 1, 3), rules.map { it.index })
        assertEquals(RuleStatus.PrerequisitePending, rules.single { it.key == 101 }.status)
        rules.single { it.key == 1 }.trigger()
        assertEquals(RuleStatus.Ready, rules.single { it.key == 25 }.status)
        assertEquals(RuleStatus.PrerequisitePending, rules.single { it.key == 101 }.status)
        assertSame(original, summary.appIdToGroups.getValue("com.tencent.mm").single())
        assertSame(rawBack, original.rules.single { it.key == 100 })
        assertEquals("back", rawBack.action)
        assertEquals("⑤误触后-按[返回键]", rawBack.name)
        assertEquals("保留原说明", original.desc)
        assertEquals(4, graph.diagnosticModelsFor("com.tencent.mm").size)
    }

    @Test fun momentsBackPauseNeverTouchesOtherSourcesGroupsPackagesOrActions() {
        val variants = listOf(momentsSubscription(id = 1), momentsSubscription(pkg = "other.app"),
            momentsSubscription(group = 35), momentsSubscription(name = "其它规则"),
            momentsSubscription(action = "clickNode"), momentsSubscription(source = "aux:seed-667"))
        for (loaded in variants) {
            val pkg = loaded.subscription.apps.single().id
            val source = loaded.sourceKey
            val graph = GkdExecutionCatalog(listOf(RuleRepository.SourceSubscription(source, loaded.subscription)),
                loaded.byApp.values.flatten(), RuleRuntime(now = { 10_000L }), { null }, { _, _ -> true })
            assertEquals("source=$source pkg=$pkg", listOf(1, 25, 100, 101),
                graph.summary(pkg).appIdToRules.getValue(pkg).map { it.key })
        }
    }

    @Test fun momentsBackPauseDoesNotOverrideUserOwnedDefinitions() {
        val loaded = momentsSubscription()
        val models = loaded.byApp.values.flatten().map { it.copy(source = RuleSource.USER) }
        val graph = GkdExecutionCatalog(listOf(loaded.subscription), models,
            RuleRuntime(now = { 10_000L }), { null }, { _, _ -> true })
        assertEquals(listOf(1, 25, 100, 101),
            graph.summary("com.tencent.mm").appIdToRules.getValue("com.tencent.mm").map { it.key })
    }

    @Test fun pausedMomentsBackCannotMatchOrDispatchAfterItsPrerequisiteSucceeds() = runBlocking {
        val loaded = momentsSubscription()
        val graph = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten(),
            RuleRuntime(now = { 10_000L }), { null }, { _, _ -> true })
        val summary = graph.summary("com.tencent.mm")
        summary.appIdToRules.getValue("com.tencent.mm").single { it.key == 1 }.trigger()
        val matchedKeys = arrayListOf<Int?>()
        val actions = arrayListOf<String?>()
        val nodes = object : RuleQueryNodes<Int> {
            override suspend fun root() = 1
            override fun appId(node: Int) = "com.tencent.mm"
            override suspend fun refresh(node: Int) = node
            override suspend fun match(rule: ResolvedRule, node: Int): Int? {
                matchedKeys += rule.key
                return if (rule.key == 100) node else null
            }
            override suspend fun perform(rule: ResolvedRule, node: Int): ActionResult {
                actions += rule.parameters.action
                return ActionResult("back", true)
            }
        }
        queryRules(MatchWork(1, MatchTimingPolicy(), MatchDiagnostics()) { true },
            ForegroundRuleSnapshot(TopActivity("com.tencent.mm"), false, summary), nodes,
            null, false, { true }, { _, _, _ -> }, {}, { _, _, _ -> })
        assertFalse(matchedKeys.contains(100))
        assertTrue(matchedKeys.contains(25))
        assertTrue(actions.isEmpty())
    }

    @Test fun bundledMomentsBackTextAndRuleRemainButCannotEnterTheExecutionList() {
        val loaded = GkdNativeLoader.load(File("src/main/assets/gkd.json5").readText())
        val group = loaded.subscription.apps.single { it.id == "com.tencent.mm" }.groups.single { it.key == 0 }
        val back = group.rules.single { it.key == 100 }
        assertEquals("⑤误触后-按[返回键]", back.name)
        assertEquals("back", back.action)
        val graph = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten() + loaded.global,
            RuleRuntime(now = { 10_000L }), { null }, { _, _ -> true })
        val rules = graph.summary("com.tencent.mm").appIdToRules.getValue("com.tencent.mm")
        assertFalse(rules.any { it.g.group.key == 0 && it.key == 100 })
        assertTrue(rules.any { it.g.group.key == 0 && it.key == 50 })
        assertTrue(rules.any { it.g.group.key == 35 && it.key == 0 })
    }

    @Test fun anyMatchesStaysOneExecutionWithOriginalPrerequisite() {
        val runtime = RuleRuntime(now = { 10_000L })
        val raw = """{id:667,name:'test',version:1,apps:[{id:'app.test',groups:[{key:0,name:'分段广告-test',rules:[
            {key:0,anyMatches:['[text="a"]','[text="b"]']},
            {key:1,preKeys:[0],matches:'[text="c"]'}]}]}]}"""
        val rules = catalog(raw, runtime).summary("app.test").appIdToRules.getValue("app.test")
        assertEquals(2, rules.size)
        assertEquals(2, rules[0].anyMatches.size)
        rules[0].trigger()
        assertEquals(RuleStatus.Ready, rules[1].status)
    }
}
