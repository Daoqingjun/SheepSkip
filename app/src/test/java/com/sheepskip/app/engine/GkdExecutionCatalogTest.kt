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

    @Test fun emptyContentShortcutMustNotHideAConfigurationChange() {
        val source = File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        val shortcut = source.substringAfter("private suspend fun consumeEvent(").substringBefore("prepareCatalog(event.key.appId)")
        assertTrue(shortcut.contains("snapshot.currentRules.isEmpty() && revision == settings.revision.intValue"))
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
