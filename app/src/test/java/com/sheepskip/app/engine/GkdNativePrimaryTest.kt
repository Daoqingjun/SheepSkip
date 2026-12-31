package com.sheepskip.app.engine

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import li.gkd.app.matching.ForegroundRuleSnapshot
import li.gkd.app.matching.MatchWork
import li.gkd.app.matching.diagnostics.MatchDiagnostics
import li.gkd.app.matching.input.*
import li.gkd.app.matching.query.*
import li.gkd.app.model.ActionResult
import li.gkd.app.rule.*
import org.junit.Assert.*
import org.junit.Test

class GkdNativePrimaryTest {
    private val now = 10_000L
    private fun model(id: String = "brand", action: ActionKind = ActionKind.CLICK) = Rule(id,
        RuleSource.GKD, RuleCategory.SPLASH, "app.test", "[text=\"skip\"]", groupName = "全屏品牌广告", actionKind = action)
    private fun catalog(rawRule: String, supplements: List<Rule> = listOf(model())): GkdExecutionCatalog {
        val raw = """{id:667,name:'test',version:1,apps:[{id:'app.test',groups:[{key:0,name:'开屏广告-test',rules:[$rawRule]}]}]}"""
        val loaded = GkdNativeLoader.load(raw)
        val builtin = supplements.filterNot(GkdSupplementRules::isUserLocal)
        val local = supplements.filter(GkdSupplementRules::isUserLocal)
        return GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten(),
            RuleRuntime(now = { now }), { null }, { _, _ -> true },
            nativeDocuments = listOfNotNull(
                builtin.takeIf { it.isNotEmpty() }?.let { GkdRuleDocument.load(GkdRuleDocument.fromModels(it,
                    GkdRuleDocument.BUILTIN_ID, "brand"), RuleSource.GKD) },
                local.takeIf { it.isNotEmpty() }?.let { GkdRuleDocument.load(GkdRuleDocument.fromModels(it)) }))
    }

    private fun runQuery(raw: String = "{matches:'[text=\"ad\"]'}", hit: Boolean = false,
        result: Boolean = true, incomplete: Boolean = false, missingRoot: Boolean = false,
        source: Int? = null, forced: Boolean = false): List<String> = runBlocking {
        val catalog = catalog(raw)
        val snapshot = ForegroundRuleSnapshot(TopActivity("app.test"), false, catalog.summary("app.test"))
        val calls = arrayListOf<String>()
        val nodes = object : RuleQueryNodes<Int> {
            override suspend fun root(): Int? = if (missingRoot) null else 1
            override fun appId(node: Int) = "app.test"
            override suspend fun refresh(node: Int) = node
            override suspend fun match(rule: ResolvedRule, node: Int): Int? {
                if (!catalog.isSupplement(rule) && incomplete) throw MatchQueryIncomplete(MatchQueryIncompleteReason.ChildUnavailable)
                return if (catalog.isSupplement(rule) || hit) node else null
            }
            override suspend fun perform(rule: ResolvedRule, node: Int): ActionResult {
                calls.add(if (catalog.isSupplement(rule)) "brand" else "gkd")
                return ActionResult("clickNode", result)
            }
        }
        queryGkdWithSupplements(MatchWork(1, MatchTimingPolicy(), MatchDiagnostics()) { true },
            catalog.tier(snapshot, false), catalog.tier(snapshot, true), nodes, source,
            { true }, { _, _, _ -> }, {}, { r, _, _ -> r.trigger() }, forced = forced)
        calls
    }

    private fun mixedSources(mainOutcome: String, auxOrder: Int = -10, splash: Boolean = false,
        mainEnabled: Boolean = true, global: Boolean = false): List<String> = runBlocking {
        val name = if (splash) "开屏广告-test" else "分段广告-test"
        fun load(source: String, order: Int, options: String = ""): GkdNativeLoader.Loaded {
            val group = """{key:17,name:'$name',rules:[{key:0,order:$order,${options}matches:'[text="ad"]'}]}"""
            val scope = if (global) "globalGroups:[$group]" else "apps:[{id:'app.test',groups:[$group]}]"
            return GkdNativeLoader.load("""{id:667,name:'test',version:1,$scope}""", source)
        }
        val main = load("gkd", 0, when (mainOutcome) {
            "wait" -> "actionDelay:500,"
            "pending" -> "matchDelay:20000,"
            else -> ""
        })
        // Same subscription ID and group key, different source slots. Even a negative order cannot preempt main.
        val aux = load("aux:custom", auxOrder)
        val graph = GkdExecutionCatalog(listOf(RuleRepository.SourceSubscription("main", main.subscription),
            RuleRepository.SourceSubscription("aux:custom", aux.subscription)),
            listOf(main, aux).flatMap { it.byApp.values.flatten() + it.global },
            RuleRuntime(now = { now }), { null }, { _, r -> mainEnabled || r.nativeSourceKey != null })
        val page = ForegroundRuleSnapshot(TopActivity("app.test"), false, graph.summary("app.test"))
        fun slot(rule: ResolvedRule) = if (graph.identities.getValue(rule).nativeSourceKey == null) "main" else "aux"
        if (mainOutcome == "cooldown") page.currentRules.single { slot(it) == "main" }.trigger()
        val trace = mutableListOf<String>()
        val nodes = object : RuleQueryNodes<Int> {
            override suspend fun root() = 1
            override fun appId(node: Int) = "app.test"
            override suspend fun refresh(node: Int) = node
            override suspend fun match(rule: ResolvedRule, node: Int): Int? {
                trace.add("${slot(rule)}@$node")
                if (slot(rule) == "aux") return node
                return when (mainOutcome) {
                    "incomplete" -> throw MatchQueryIncomplete(MatchQueryIncompleteReason.ChildUnavailable)
                    "miss" -> null
                    "root" -> node.takeIf { it == 1 }
                    else -> node
                }
            }
            override suspend fun perform(rule: ResolvedRule, node: Int): ActionResult {
                trace.add("click:${slot(rule)}")
                return ActionResult("clickNode", mainOutcome != "failure")
            }
        }
        queryGkdWithSupplements(MatchWork(1, MatchTimingPolicy(), MatchDiagnostics()) { true },
            graph.tier(page, false), graph.tier(page, true), nodes, if (splash) null else 2,
            { true }, { r, _, _ -> trace.add("delay:${slot(r)}") }, {}, { r, _, _ -> r.trigger() },
            modelOf = { graph.identities[it] })
        trace
    }

    @Test fun auxOrderCannotPreemptMainOrActAfterMain() {
        for (order in listOf(-10, 10)) {
            assertEquals(listOf("main@2", "click:main"), mixedSources("hit", order))
            assertEquals(listOf("main@1", "click:main"), mixedSources("hit", order, splash = true))
            assertEquals(listOf("main@1", "click:main"), mixedSources("hit", order, splash = true, global = true))
        }
    }

    @Test fun auxiliaryWaitsForCompleteMainMissAndRespectsDisabledMain() {
        assertEquals(listOf("main@2", "main@1", "click:main"), mixedSources("root"))
        assertEquals(listOf("main@2", "main@1", "aux@2", "click:aux"), mixedSources("miss"))
        assertEquals(listOf("main@1", "aux@1", "click:aux"), mixedSources("miss", splash = true))
        assertEquals(listOf("aux@2", "click:aux"), mixedSources("hit", mainEnabled = false))
        assertEquals(listOf("main@2"), mixedSources("incomplete"))
        assertEquals(listOf("main@2", "click:main"), mixedSources("failure"))
        assertEquals(listOf("main@2", "delay:main"), mixedSources("wait"))
        assertEquals(listOf("delay:main"), mixedSources("pending"))
        assertTrue(mixedSources("cooldown").isEmpty())
    }

    @Test fun nativeForcedFollowUpDoesNotTurnIntoAnUnboundedNormalQuery() {
        assertTrue(runQuery(hit = true, forced = true).isEmpty())
        assertEquals(listOf("gkd"), runQuery("{forcedTime:20000,matches:'[text=\"ad\"]'}", hit = true, forced = true))
    }

    @Test fun nativeSuccessDoesNotRunBrandAfterward() { assertEquals(listOf("gkd"), runQuery(hit = true)) }
    @Test fun nativeFalseActionStillOwnsChain() { assertEquals(listOf("gkd"), runQuery(hit = true, result = false)) }
    @Test fun completedNormalMissCanRunSupplement() { assertEquals(listOf("brand"), runQuery()) }
    @Test fun sourceSubtreeMissMustBeConfirmedAtRootBeforeSupplement() {
        assertEquals(listOf("brand"), runQuery(source = 1))
        assertTrue(runQuery(source = 1, missingRoot = true).isEmpty())
        assertTrue(runQuery(source = 1, incomplete = true).isEmpty())
    }
    @Test fun unavailableRootCannotRunSupplement() { assertTrue(runQuery(missingRoot = true).isEmpty()) }
    @Test fun incompleteReadCannotRunSupplement() { assertTrue(runQuery(incomplete = true).isEmpty()) }
    @Test fun matchDelayCannotBeBypassedByBrand() {
        assertTrue(runQuery("{matchDelay:20000,matches:'[text=\"ad\"]'}").isEmpty())
    }
    @Test fun actionDelayCannotBeBypassedByBrand() {
        assertTrue(runQuery("{actionDelay:800,matches:'[text=\"ad\"]'}", hit = true).isEmpty())
    }

    private fun articleMenuQuery(menuKey: Int? = 20, previousKey: Int? = 0,
        source: Int? = 2, rootAvailable: Boolean = true, rootPackage: String = "com.tencent.mm",
        result: Boolean = true, incompleteMenu: Boolean = false,
        current: Boolean = true, forced: Boolean = false, followUpProps: String = "",
        seedMenu: Boolean = false, refreshed: Int? = 3, menuAt: Int = 3,
        trace: MutableList<String> = arrayListOf()): List<Int> = runBlocking {
        val loaded = GkdNativeLoader.load("""{id:667,name:'test',version:1,apps:[{id:'com.tencent.mm',groups:[
            {key:35,name:'分段广告-公众号文章广告',actionCd:1000,rules:[
                {key:0,action:'clickCenter',matches:'[id="feedbackTagContainer"]',
                    excludeMatches:'[text="不感兴趣"]'},
                {key:20,preKeys:[0],${followUpProps}matches:'[text="关闭此广告"]'},
                {key:25,preKeys:[0],matches:'[text="不感兴趣"]'},
                {key:50,preKeys:[25],matches:'[text="与我无关"]'}]}]}]}""")
        var clock = 10_000L
        val graph = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten(),
            RuleRuntime(now = { clock }), { null }, { _, _ -> true })
        val snapshot = ForegroundRuleSnapshot(TopActivity("com.tencent.mm"), false,
            graph.summary("com.tencent.mm"))
        if (seedMenu) snapshot.currentRules.single { it.key == 20 }.trigger()
        previousKey?.let { key -> snapshot.currentRules.single { it.key == key }.trigger() }
        clock += 1500 // Entry is eligible again while its menu remains visible.
        val actions = arrayListOf<Int>()
        val counts = snapshot.currentRules.associateWith { (it.executionIdentity as RuleExecutionState).actionCount.value }
        val nodes = object : RuleQueryNodes<Int> {
            override suspend fun root(): Int? {
                trace.add("root")
                return if (rootAvailable) 1 else null
            }
            override fun appId(node: Int) = if (node == 1) rootPackage else "com.tencent.mm"
            override suspend fun refresh(node: Int): Int? {
                trace.add("refresh:$node")
                return refreshed
            }
            override suspend fun match(rule: ResolvedRule, node: Int): Int? {
                trace.add("${rule.key}@$node")
                if (incompleteMenu && rule.key == menuKey)
                    throw MatchQueryIncomplete(MatchQueryIncompleteReason.ChildUnavailable)
                return when (rule.key) {
                    0 -> if (menuKey == null) 2 else null
                    menuKey -> if (node == menuAt) node else null
                    else -> null
                }
            }
            override suspend fun perform(rule: ResolvedRule, node: Int): ActionResult {
                actions.add(checkNotNull(rule.key))
                return ActionResult("clickCenter", result)
            }
        }
        queryGkdWithSupplements(MatchWork(1, MatchTimingPolicy(), MatchDiagnostics()) { true },
            graph.tier(snapshot, false), graph.tier(snapshot, true), nodes, source,
            { current }, { _, _, _ -> }, {}, { rule, _, _ -> rule.trigger() }, forced = forced,
            modelOf = { graph.identities[it] })
        for ((rule, count) in counts) {
            assertEquals(count + if (result) actions.count { it == rule.key } else 0,                 (rule.executionIdentity as RuleExecutionState).actionCount.value)
        }
        actions
    }

    private fun wechatWindowFlow(packet: Boolean, seeded: Boolean = true,
        menuPresent: Boolean = true, actionResult: Boolean = true, actionDelay: Long = 0,
        failure: RuntimeException? = null, rootAvailable: Boolean = true, current: Boolean = true,
        forced: Boolean = false): Triple<List<Pair<Int,Int>>,List<Int>,List<RuleDelayKind>> = runBlocking {
        val group=if (packet) 5 else 0
        val groupName=if (packet) "功能类-自动领取红包" else "分段广告-朋友圈广告"
        val entry=if (packet) 1 else 0
        val menu=if (packet) 2 else 25
        val loaded=GkdNativeLoader.load("""{id:667,name:'test',version:1,apps:[{id:'com.tencent.mm',groups:[
            {key:77,name:'功能类-其他查询',rules:[{key:99,matches:'[text="other"]'}]},
            {key:$group,name:'$groupName',actionCd:1000,rules:[
                {key:$entry,matches:'[text="entry"]'},
                {key:$menu,preKeys:[$entry],actionDelay:$actionDelay,matches:'[text="menu"]'},
                {key:50,preKeys:[$menu],matches:'[text="last"]'}]}]}]}""")
        var clock=10_000L
        val graph=GkdExecutionCatalog(listOf(loaded.subscription),loaded.byApp.values.flatten(),
            RuleRuntime(now={clock}),{null},{_,_ -> true})
        val snapshot=ForegroundRuleSnapshot(TopActivity("com.tencent.mm"),false,graph.summary("com.tencent.mm"))
        if (seeded) snapshot.currentRules.single { it.key == entry }.trigger()
        clock+=1500
        val queries=arrayListOf<Pair<Int,Int>>()
        val actions=arrayListOf<Int>()
        val scheduled=arrayListOf<RuleDelayKind>()
        val nodes=object:RuleQueryNodes<Int> {
            override suspend fun root(): Int? = if (rootAvailable) 1 else null
            override fun appId(node:Int)="com.tencent.mm"
            override suspend fun refresh(node:Int)=node
            override suspend fun match(rule:ResolvedRule,node:Int):Int? {
                queries.add(checkNotNull(rule.key) to node)
                if (rule.key == menu) failure?.let { throw it }
                return when (rule.key) {
                    entry -> 2
                    menu -> if (menuPresent && node == 1) 3 else null
                    50 -> 4
                    else -> null
                }
            }
            override suspend fun perform(rule:ResolvedRule,node:Int):ActionResult {
                actions.add(checkNotNull(rule.key))
                return ActionResult("clickCenter",actionResult)
            }
        }
        val before=snapshot.currentRules.map { it.parameters }
        queryGkdWithSupplements(MatchWork(1,MatchTimingPolicy(),MatchDiagnostics()) { true },
            graph.tier(snapshot,false),graph.tier(snapshot,true),nodes,2,
            {current},{_,kind,_ -> scheduled.add(kind)},{},{rule,_,_ -> rule.trigger()},
            forced=forced,modelOf={graph.identities[it]})
        assertEquals(before,snapshot.currentRules.map { it.parameters })
        Triple(queries,actions,scheduled)
    }

    @Test fun momentsKeepNativePriorityWhilePacketWindowHandlingIsIndependent() {
        val moments = wechatWindowFlow(false)
        assertEquals(listOf(99 to 2, 0 to 2, 25 to 2), moments.first)
        assertEquals(listOf(0), moments.second)
        val menu = 2
        run {
            val result=wechatWindowFlow(true)
            assertEquals(listOf(menu to 1),result.first)
            assertEquals(listOf(menu),result.second)
            assertTrue(result.third.isEmpty())
            val failed=wechatWindowFlow(true,actionResult=false)
            assertEquals(listOf(menu to 1),failed.first)
            assertEquals(listOf(menu),failed.second) // A failed submission still owns this cycle.
        }
    }

    @Test fun momentsAndPacketMenusPreservePrerequisitesAndEntryFallback() {
        for (packet in listOf(false,true)) {
            val entry=if (packet) 1 else 0
            val menu=if (packet) 2 else 25
            val unseeded=wechatWindowFlow(packet,seeded=false)
            val entryQueries = listOf(99 to 2, entry to 2)
            // Native GKD checks the next prerequisite after committing the entry action.
            assertEquals(if (packet) entryQueries else entryQueries + (menu to 2), unseeded.first)
            assertEquals(listOf(entry),unseeded.second)
            val rejected = wechatWindowFlow(packet, seeded = false, actionResult = false)
            assertEquals(entryQueries, rejected.first)
            assertEquals(listOf(entry), rejected.second)
            val absent=wechatWindowFlow(packet,menuPresent=false)
            assertEquals(if (packet) listOf(menu to 1,99 to 2,entry to 2) else listOf(99 to 2,entry to 2,menu to 2),absent.first)
            assertEquals(listOf(entry),absent.second)
            assertTrue(wechatWindowFlow(packet,forced=true).first.isEmpty())
        }
    }

    @Test fun packetMenuIncompleteDelayAndInvalidWindowsNeverFallThrough() {
        val packet = true
        run {
            val menu = 2
            val incomplete=wechatWindowFlow(packet,failure=MatchQueryIncomplete(MatchQueryIncompleteReason.ChildUnavailable))
            assertEquals(listOf(menu to 1),incomplete.first)
            assertTrue(incomplete.second.isEmpty())
            val delayed=wechatWindowFlow(packet,actionDelay=500)
            assertEquals(listOf(menu to 1),delayed.first)
            assertTrue(delayed.second.isEmpty())
            assertEquals(listOf(RuleDelayKind.Action),delayed.third)
            assertTrue(wechatWindowFlow(packet,rootAvailable=false).second.isEmpty())
            assertTrue(wechatWindowFlow(packet,current=false).first.isEmpty())
            for (failure in listOf(CancellationException("cancel"),MatchNodeReadUnavailable(MatchNodeReadFailure.Timeout))) {
                assertSame(failure,assertThrows(failure.javaClass) { wechatWindowFlow(packet,failure=failure) })
            }
        }
    }

    @Test fun packetWindowFollowUpsRequireTheKnownMainSubscriptionGroup() {
        val loaded=GkdNativeLoader.load("""{id:667,name:'test',version:1,apps:[{id:'com.tencent.mm',groups:[
            {key:5,name:'功能类-自动领取红包',rules:[{key:1,matches:'[text="微信红包"]'}]}]}]}""")
        val rule=loaded.byApp.getValue("com.tencent.mm").single()
        assertTrue(usesWindowFollowUps(rule))
        for (other in listOf(rule.copy(pkg="other"),rule.copy(nativeSubscriptionId=666L),
            rule.copy(nativeSourceKey="aux:test"),rule.copy(source=RuleSource.LEARNED),
            rule.copy(groupKey=6),rule.copy(groupName="功能类-自动关闭红包"))) {
            assertFalse(usesWindowFollowUps(other))
        }
    }

    @Test fun articleLocalTargetSearchKeepsWholeWindowExclusionsAndNativeDefaults() {
        val graph = catalog("""{matches:'[text="ad"]',excludeMatches:'[text="menu"]',excludeAllMatches:'[text="blocked"]'}""",emptyList())
        val rule = graph.summary("app.test").appIdToRules.getValue("app.test").single()
        val calls = arrayListOf<Pair<Int,String>>()
        fun query(at: Int, selector: li.gkd.selector.Selector): Int? {
            calls.add(at to selector.toString())
            return when {
                selector.toString().contains("ad") -> 2
                selector.toString().contains("menu") && at == 1 -> 3
                else -> null
            }
        }
        assertEquals(2,matchRuleSelectors(rule,2,{ 1 },::query)) // upstream default remains local
        assertTrue(calls.all { it.first == 2 })
        calls.clear()
        assertNull(matchRuleSelectors(rule,2,{ 1 },::query,rootExclusions=true))
        assertEquals(listOf(2,1),calls.map { it.first })
        calls.clear()
        assertNull(matchRuleSelectors(rule,2,{ null },::query,rootExclusions=true))
        assertEquals(listOf(2),calls.map { it.first })
        calls.clear()
        assertThrows(MatchQueryIncomplete::class.java) {
            matchRuleSelectors(rule,2,{ 1 },{ scope,selector ->
                if (scope == 1) throw MatchQueryIncomplete(MatchQueryIncompleteReason.ChildUnavailable)
                query(scope,selector)
            },rootExclusions=true)
        }
        // An independent exclusion list is not silently dropped either.
        val onlyAll = catalog("""{matches:'[text="ad"]',excludeAllMatches:'[text="menu"]'}""",emptyList())
            .summary("app.test").appIdToRules.getValue("app.test").single()
        assertNull(matchRuleSelectors(onlyAll,2,{ 1 },::query,rootExclusions=true))
    }

    @Test fun localArticleExclusionsAreIdenticalWithDetailedDiagnosticsEnabled() {
        fun node(id: Int,parent: Int,text: String?,count: Int,index: Int) = com.sheepskip.app.ai.AiSnapshotNode(id,parent,
            buildJsonObject { put("name","android.view.View"); put("childCount",count); put("index",index)
                put("text",text?.let(::JsonPrimitive) ?: JsonNull); put("visibleToUser",true) })
        val page = com.sheepskip.app.ai.AiSnapshot("app.test",null,listOf(
            node(0,-1,null,2,0),node(1,0,null,1,0),node(2,1,"ad",0,0),node(3,0,"menu",0,1)))
        val graph = catalog("""{matches:'[text="ad"]',excludeMatches:'[text="menu"]'}""",emptyList())
        val rule = graph.summary("app.test").appIdToRules.getValue("app.test").single()
        val adapter = com.sheepskip.app.ai.AiSnapshotAdapter(page)
        val source = page.nodes[1]
        fun query(target: com.sheepskip.app.ai.AiSnapshotNode,selector: li.gkd.selector.Selector) =
            querySingleSelector(target,selector,{ page.nodes[0] },adapter,rule.matchOptions,true)
        assertEquals(2,matchRuleSelectors(rule,source,{ page.nodes[0] },::query)?.id)
        assertNull(matchRuleSelectors(rule,source,{ page.nodes[0] },::query,rootExclusions=true))
        val diagnostic = MatchDiagnostics()
        val session = diagnostic.start(MatchTimingPolicy(),detailed=true,recordQueries=true,recordSystem=true)
        assertNull(li.gkd.app.matching.diagnostics.recordRuleQuery(rule,source,{ page.nodes[0] },adapter,
            diagnostic,session,1,true,rootExclusions=true))
        val exported = diagnostic.export(session.id)
        assertTrue(exported.queryRecordings.single().plan.rootExclusions)
    }

    @Test fun articleLocalMissDoesNotForceAnotherWindowPass() = runBlocking {
        val loaded = GkdNativeLoader.load("""{id:667,name:'test',version:1,apps:[{id:'com.tencent.mm',groups:[
            {key:35,name:'分段广告-公众号文章广告',rules:[{key:0,matches:'[text="广告"]'}]}]}]}""")
        fun graph() = GkdExecutionCatalog(listOf(loaded.subscription),loaded.byApp.values.flatten(),
            RuleRuntime(now={ 10000L }),{ null },{ _,_ -> true })
        suspend fun run(localHit: Boolean): Pair<List<Int>,List<Int>> {
            val catalog = graph()
            val snapshot = ForegroundRuleSnapshot(TopActivity("com.tencent.mm"),false,catalog.summary("com.tencent.mm"))
            val scopes = arrayListOf<Int>()
            val actions = arrayListOf<Int>()
            val nodes = object : RuleQueryNodes<Int> {
                override suspend fun root() = 1
                override fun appId(node: Int) = "com.tencent.mm"
                override suspend fun refresh(node: Int) = node
                override suspend fun match(rule: ResolvedRule,node: Int): Int? {
                    scopes.add(node)
                    return if (localHit || node == 1) 3 else null
                }
                override suspend fun perform(rule: ResolvedRule,node: Int): ActionResult {
                    actions.add(node); return ActionResult("clickCenter",true)
                }
            }
            queryGkdWithSupplements(MatchWork(1,MatchTimingPolicy(),MatchDiagnostics()) { true },
                catalog.tier(snapshot,false),catalog.tier(snapshot,true),nodes,2,
                { true },{ _,_,_ -> },{},{ rule,_,_ -> rule.trigger() },modelOf={ catalog.identities[it] })
            return scopes to actions
        }
        assertEquals(listOf(2) to listOf(3),run(true))
        assertEquals(listOf(2) to emptyList<Int>(),run(false))
    }

    @Test fun articleEntryBurstRequiresFourDistinctRecentQueuedUpdatesInTheSameWindow() {
        val page = Any()
        val burst = ArticleEntryBurst(page, 1671, 10000L)
        for (time in listOf(11750L, 11820L, 11900L, 11980L)) {
            assertFalse(burst.shouldYield(Any(), 1671, true, time, 12000L))
            assertFalse(burst.shouldYield(page, 1672, true, time, 12000L))
            assertFalse(burst.shouldYield(page, 1671, false, time, 12000L))
            assertFalse(burst.shouldYield(page, 1671, true, time, time - 1))
        }
        repeat(200) { assertFalse(burst.shouldYield(page, 1671, true, 11750L, 12000L)) }
        for (time in listOf(11820L, 11900L, 11980L))
            assertFalse(burst.shouldYield(page, 1671, true, time, 11999L))
        assertFalse(burst.shouldYield(page, 1671, true, 11979L, 12000L))
        assertTrue(burst.shouldYield(page, 1671, true, 11980L, 12000L))
        assertFalse(burst.shouldYield(page, 1671, true, 11980L, 12001L))
        for (time in 12500L..15000L step 100L)
            assertFalse(burst.shouldYield(page, 1671, true, time, time))
    }

    @Test fun articleEntryBurstStopsOldReadsWithoutTurningCancellationIntoAMissOrSkippingVeto() {
        val (_, rule) = articleEntryRule()
        val root = ExclusionNode()
        val source = root.add(ExclusionNode())
        repeat(480) { source.add(ExclusionNode("正文")) }
        val target = source.add(ExclusionNode())
        target.add(ExclusionNode("广告"))
        fun run(protected: Boolean, veto: Boolean, lateBurst: Boolean): ExclusionNode? {
            val burst = ArticleEntryBurst(source, 1671, 0)
            var checkingMenu = false
            val adapter = object : ExclusionAdapter() {
                override fun getAttr(target: Any, name: String): Any? =
                    if (name == "bottom") 906 else super.getAttr(target, name)
                override fun getChild(node: ExclusionNode, index: Int): ExclusionNode? {
                    if (!checkingMenu && !protected) {
                        val time = childReads * (if (lateBurst) 3L else 20L)
                        if (burst.shouldYield(source, 1671, true, time, time))
                            throw ArticleMenuHandoff.SourceReady(6299, "article_entry_superseded")
                    }
                    return super.getChild(node, index)
                }
            }
            if (veto) root.add(ExclusionNode("与我无关"))
            fun query(at: ExclusionNode, selector: li.gkd.selector.Selector) =
                querySingleSelector(at, selector, { root }, adapter, rule.matchOptions, true)
            try {
                return matchRuleSelectors(rule, source, { checkingMenu = true; root }, ::query, rootExclusions = true)
            } catch (ready: ArticleMenuHandoff.SourceReady) {
                assertEquals(100, adapter.childReads)
                assertFalse(checkingMenu)
                throw ready
            } finally {
                if (veto) root.children.removeAt(root.children.lastIndex)
            }
        }
        assertThrows(ArticleMenuHandoff.SourceReady::class.java) { run(false, false, false) }
        assertSame(target, run(true, false, false))
        assertNull(run(true, true, false))
        assertNull(run(false, true, true))
    }

    @Test fun expiredMenuYieldsOnlyToNewerQueuedContentAndProtectsObservedCandidates() {
        val page = Any()
        fun turn() = ArticleMenuHandoff(page, 3451, 1000, 3000)
        val tail = turn()
        assertFalse(tail.canYieldLate(page, 3451, 1450, 3725, true, 3999))
        assertTrue(tail.canYieldLate(page, 3451, 1450, 3725, true, 4000)) // root follow-up #48
        assertTrue(tail.canYieldLate(page, 3451, 1088, 5147, true, 5148)) // refreshed #31
        assertFalse(tail.canYieldLate(page, 3451, 1088, 1088, true, 4500))
        assertFalse(tail.canYieldLate(page, 3451, 1088, 4501, true, 4500))
        assertFalse(tail.canYieldLate(page, 3451, 1088, 4001, false, 4500))
        assertFalse(tail.canYieldLate(Any(), 3451, 1088, 4001, true, 4500))
        assertFalse(tail.canYieldLate(page, 3452, 1088, 4001, true, 4500))
        assertFalse(tail.canYieldLate(page, 3451, 4001, 4200, true, 4500))
        for (text in listOf("不感兴趣", "关闭此广告", "感谢你的反馈", "与我无关")) {
            val observed = turn()
            observed.observeText("广告")
            assertTrue(observed.canYieldLate(page, 3451, 1088, 1147, true, 4161))
            observed.observeText(StringBuilder(text))
            assertFalse(observed.canYieldLate(page, 3451, 1088, 1147, true, 4161))
        }
    }

    @Test fun articleHandoffRequiresQueuedContentAfterCommitInSamePageAndWindow() {
        val page = Any()
        val handoff = ArticleMenuHandoff(page, 24096, 1000L, 3000L)
        assertFalse(handoff.accepts(page, 24096, 999L, true))
        assertFalse(handoff.accepts(page, 24096, 1000L, true))
        assertFalse(handoff.accepts(page, 24096, 1013L, false))
        assertFalse(handoff.accepts(Any(), 24096, 1013L, true))
        assertFalse(handoff.accepts(page, 24097, 1013L, true))
        assertFalse(ArticleMenuHandoff(page, -1, 1000L, 3000L).accepts(page, -1, 1013L, true))
        assertTrue(handoff.accepts(page, 24096, 1013L, true))
    }

    @Test fun articleHandoffSurvivesPreClickAndRootRunsUntilFirstNewSource() {
        val page = Any()
        val handoff = ArticleMenuHandoff(page, 453, 1000L, 3000L)
        for ((oldWindow, id) in listOf(453 to 22963L, null to 23030L)) {
            val next = checkNotNull(handoff.forQuery(page, 1010, oldWindow, 998))
            next.beforeRead(page, 453, 999, true, 22958)
            next.beforeRead(page, 453, 1012, false, id)
            val ready = assertThrows(ArticleMenuHandoff.SourceReady::class.java) {
                next.beforeRead(page, 453, 1012, true, id)
            }
            assertEquals(id, ready.eventId)
            assertNull(next.forQuery(page, 1085, 453, 1012))
        }
        assertNull(handoff.forQuery(Any(), 1010, null, 0))
        assertNull(handoff.forQuery(page, 1010, 454, 999))
        assertNull(handoff.forQuery(page, 4000, null, 0))
        assertFalse(handoff.accepts(page, 453, 4000, true))
    }

    @Test fun exclusionUsesOnlyCurrentRootAndNeverRetriesOrReusesStaleChildren() {
        data class Root(val id: Int)
        val old = Root(453)
        val fresh = Root(453)
        var reads = 0
        val resets = mutableListOf<Root>()
        fun resolve(cached: Root?, loaded: Root?) = requireExclusionRoot(old, cached, { reads++; loaded }) { resets.add(it) }
        assertSame(old, resolve(old, null))
        assertTrue(resets.isEmpty())
        assertSame(fresh, resolve(fresh, null))
        assertSame(fresh, resets.single())
        assertEquals(0, reads)
        assertSame(fresh, resolve(null, fresh))
        assertEquals(1, reads)
        val failure = assertThrows(MatchQueryIncomplete::class.java) { resolve(null, null) }
        assertEquals(MatchQueryIncompleteReason.RootUnavailable, failure.reason)
        assertEquals(2, reads)
        assertEquals(2, resets.size)
    }

    @Test fun incompleteEntryYieldsOnlyToQueuedReplacementBeforeScanningBothMenus() = runBlocking {
        var now = 10_000L
        val pkg = "com.tencent.mm"
        val loaded = GkdNativeLoader.load(File("src/main/assets/gkd.json5").readText())
        val graph = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten(),
            RuleRuntime(now = { now }), { null }, { _, _ -> true })
        val group = graph.summary(pkg).appIdToRules.getValue(pkg).filter { it.g.group.key == 35 }
        group.single { it.key == 0 }.trigger()
        now += 60_000
        val snapshot = ForegroundRuleSnapshot(TopActivity(pkg, "$pkg.plugin.webview.ui.tools.MMWebViewUI"), false,
            RuleSummary(appIdToRules = mapOf(pkg to group)))
        suspend fun run(queued: Boolean, incomplete: Boolean): List<Int> {
            val scans = mutableListOf<Int>()
            val nodes = object : RuleQueryNodes<Int> {
                override suspend fun root() = 453
                override fun appId(node: Int) = pkg
                override suspend fun refresh(node: Int) = node
                override suspend fun match(rule: ResolvedRule, node: Int): Int? {
                    scans.add(checkNotNull(rule.key))
                    if (rule.key == 0 && incomplete) throw MatchQueryIncomplete(MatchQueryIncompleteReason.ChildUnavailable)
                    return null
                }
                override suspend fun perform(rule: ResolvedRule, node: Int): ActionResult = error("no target")
            }
            try {
                queryGkdWithSupplements(MatchWork(4907, MatchTimingPolicy(), MatchDiagnostics()) { true }, snapshot,
                    ForegroundRuleSnapshot(blockMatch = false), nodes, null, { true }, { _,_,_ -> }, {}, { _,_,_ -> },
                    observed = { rule, reason, _, _ ->
                        WechatArticleEntry.yieldIncomplete(reason, graph.identities[rule], rule, 22374) { queued }
                    }, modelOf = { graph.identities[it] })
            } catch (ready: ArticleMenuHandoff.SourceReady) {
                assertTrue(queued && incomplete)
                assertEquals(22374L, ready.eventId)
            }
            return scans
        }
        assertEquals(listOf(0,20,25), run(false, true))
        assertEquals(listOf(0,20,25), run(true, false))
        assertEquals(listOf(0), run(true, true))
    }

    @Test fun articleHandoffLeavesOtherStepsAndSubscriptionsAlone() {
        val rule = articleEntryRule().first
        val menu = rule.copy(key = 20)
        assertTrue(ArticleMenuHandoff.isMenu(menu, listOf(0)))
        assertTrue(ArticleMenuHandoff.isMenu(menu.copy(key = 25), listOf(0)))
        assertFalse(ArticleMenuHandoff.isMenu(rule, listOf(0)))
        assertFalse(ArticleMenuHandoff.isMenu(menu.copy(key = 50), listOf(25)))
        assertFalse(ArticleMenuHandoff.isMenu(menu.copy(groupKey = 0), listOf(0)))
        assertFalse(ArticleMenuHandoff.isMenu(menu.copy(nativeSubscriptionId = 666L), listOf(0)))
        assertFalse(ArticleMenuHandoff.isMenu(menu, listOf(0, 25)))
    }

    private fun articleEntryRule(selector: String = WechatArticleEntry.ORIGINAL,
        subscriptionId: Long = 667L, group: Int = 35, key: Int = 0,
        source: String = "gkd", extraExclusion: String = ""): Pair<Rule, ResolvedRule> {
        val loaded = GkdNativeLoader.load("""{id:$subscriptionId,name:'article',version:669,apps:[{id:'com.tencent.mm',groups:[
            {key:$group,name:'分段广告-公众号文章内广告',rules:[{key:$key,matches:${JsonPrimitive(selector)},
                excludeMatches:'[text="不感兴趣" || text="与我无关" || text="感谢你的反馈"][visibleToUser=true]'$extraExclusion}]}]}]}""", source)
        val model = loaded.byApp.getValue("com.tencent.mm").single()
        val graph = GkdExecutionCatalog(listOf(RuleRepository.SourceSubscription(loaded.sourceKey, loaded.subscription)),
            listOf(model), RuleRuntime(now = { now }), { null }, { _, _ -> true })
        return model to graph.summary("com.tencent.mm").appIdToRules.getValue("com.tencent.mm").single()
    }

    private fun articleEntrySnapshot(bottom: Int, childCount: Int = 3,
        visible: Boolean = true, text: String = "广告", veto: String? = null,
        parentName: String = "android.view.View"): com.sheepskip.app.ai.AiSnapshot {
        fun node(id: Int, pid: Int, index: Int, name: String, count: Int, label: String?, shown: Boolean = true) =
            com.sheepskip.app.ai.AiSnapshotNode(id, pid, buildJsonObject {
                put("name", name); put("childCount", count); put("index", index)
                put("text", label?.let(::JsonPrimitive) ?: JsonNull); put("visibleToUser", shown)
                put("bottom", bottom)
            })
        val nodes = arrayListOf(node(0,-1,0,"android.widget.FrameLayout",if (veto == null) 1 else 2,null),
            node(1,0,0,parentName,childCount,null), node(2,1,0,"android.view.View",0,text,visible))
        repeat(childCount - 1) { nodes.add(node(3+it,1,1+it,"android.view.View",0,null)) }
        if (veto != null) nodes.add(node(100,0,1,"android.view.View",0,veto))
        return com.sheepskip.app.ai.AiSnapshot("com.tencent.mm",null,nodes)
    }

    private fun queryArticleEntry(model: Rule, rule: ResolvedRule, bottom: Int,
        mode: String, childCount: Int = 3, visible: Boolean = true, text: String = "广告",
        veto: String? = null, parentName: String = "android.view.View"): Int? {
        val page = articleEntrySnapshot(bottom,childCount,visible,text,veto,parentName)
        val adapter = com.sheepskip.app.ai.AiSnapshotAdapter(page)
        val root = page.nodes[0]
        assertNull(ShortDramaPromptQuery.forRule(model,rule))
        val override = checkNotNull(WechatArticleEntry.forRule(model,rule))
        fun query(at: com.sheepskip.app.ai.AiSnapshotNode, selector: li.gkd.selector.Selector) =
            querySingleSelector(at,selector,{root},adapter,rule.matchOptions,true)
        if (mode == "normal") return matchRuleSelectors(rule,root,{root},::query,selectorOverride=override)?.id
        val diagnostics=MatchDiagnostics()
        val session=diagnostics.start(MatchTimingPolicy(),detailed=true,recordQueries=true,recordSystem=true)
        if (mode == "explained") return li.gkd.app.matching.diagnostics.matchRuleSelectorsExplained(
            rule,root,{root},::query,li.gkd.app.matching.diagnostics.RuleSelectorDiagnostics(
                diagnostics,session.id,1,rule.matchIdentity()),selectorOverride=override)?.id
        return li.gkd.app.matching.diagnostics.recordRuleQuery(rule,root,{root},adapter,diagnostics,
            session,1,true,selectorOverride=override).also {
                val plan=diagnostics.export(session.id).queryRecordings.single().plan
                assertEquals("sheepskip_article_direct_v1",plan.selectorAdaptation)
                assertEquals(rule.matches.map { it.toString() },plan.sourceMatches)
                assertEquals(plan.sourceMatches,plan.matches)
                assertFalse(plan.rootExclusions)
                assertTrue(plan.excludeMatches.isEmpty())
                assertEquals(1,rule.excludeMatches.size)
                assertFalse(plan.exclusionTextCandidates || plan.uniqueTextCandidate || plan.precheckRootTextExclusions)
                assertFalse(plan.fastQuery)
            }?.id
    }

    @Test fun articleDirectEntrySkipsAllWindowReadsComparedWithNativeAndCachedVeto() {
        val loaded = GkdNativeLoader.load(File("src/main/assets/gkd.json5").readText())
        val graph = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten(),
            RuleRuntime(now = { now }), { null }, { _, _ -> true })
        val actions = graph.summary("com.tencent.mm").appIdToRules.getValue("com.tencent.mm")
        val rule = actions.single { it.g.group.key == 35 && it.key == 0 }
        val model = checkNotNull(graph.identities[rule])
        assertEquals(listOf(rule), actions.filter { WechatArticleEntry.directEntry(graph.identities[it], it) })
        assertNull(WechatArticleEntry.forRule(model.copy(nativeSourceKey="aux:seed-1"), rule))
        val root = ExclusionNode()
        val source = root.add(ExclusionNode())
        repeat(177) { source.add(ExclusionNode("正文")) }
        val target = source.add(ExclusionNode())
        target.add(ExclusionNode("广告"))
        repeat(10) {
            val comments = root.add(ExclusionNode())
            repeat(19) { comments.add(ExclusionNode("评论")) }
        }
        fun check(reuse: Boolean, expected: ExclusionNode?, expectedReads: Int) {
            var veto: li.gkd.app.matching.query.WindowVetoReads<ExclusionNode>? = null
            val local = li.gkd.app.matching.query.LocalQueryChildren(source, { a,b -> a == b }, { true }, { reuse })
            val adapter = object : ExclusionAdapter() {
                override fun getAttr(target: Any, name: String): Any? =
                    if (name == "bottom") 906 else super.getAttr(target, name)
                override fun getChild(node: ExclusionNode, index: Int): ExclusionNode? {
                    local.lookup(node, index)?.let { return it }
                    veto?.requestSiblings(node, index, node.children.size)
                    return super.getChild(node, index)?.also { local.record(node, index, it) }
                }
            }
            fun query(at: ExclusionNode, selector: li.gkd.selector.Selector) =
                querySingleSelector(at, selector, { root }, adapter, rule.matchOptions, true)
            val result = matchRuleSelectors(rule, source, {
                local.startExclusion(null, root)
                veto = li.gkd.app.matching.query.WindowVetoReads()
                root
            }, ::query, rootExclusions = true)
            assertSame(expected, result)
            assertEquals(11, checkNotNull(veto).hints) // Window root and ten comment threads.
            assertEquals(expectedReads - 179, checkNotNull(veto).reads)
            assertEquals(if (reuse) 179 else 0, local.hits)
            assertEquals(expectedReads, adapter.childReads)
            assertTrue(local.validResult())
        }
        fun checkDirect() {
            val adapter = object : ExclusionAdapter() {
                override fun getAttr(target: Any, name: String): Any? =
                    if (name == "bottom") 906 else super.getAttr(target, name)
            }
            val result = matchRuleSelectors(rule, source, { error("unexpected window read") },
                { at, selector -> querySingleSelector(at, selector, { root }, adapter, rule.matchOptions, true) },
                rootExclusions = true, selectorOverride = WechatArticleEntry.forRule(model, rule))
            assertSame(target, result)
            assertEquals(179, adapter.childReads)
        }
        check(false, target, 559)
        check(true, target, 380)
        checkDirect()
        for (label in listOf("不感兴趣", "与我无关", "感谢你的反馈")) {
            root.add(ExclusionNode(label))
            check(true, null, 381)
            checkDirect()
            root.children.removeAt(root.children.lastIndex)
        }
    }

    @Test fun articleLocalReadsRejectExpiredChildrenChangedSourcesAndNewEvents() {
        data class N(val id: Int)
        val source = N(1)
        val first = N(2)
        val second = N(3)
        var current = true
        fun cache(same: Boolean = true, fresh: Boolean = true, previous: N? = N(0)) =
            li.gkd.app.matching.query.LocalQueryChildren(source, { _,_ -> same }, { fresh }, { current }).apply {
                record(source, 0, first)
                record(first, 0, second)
                assertNull(lookup(source, 0))
                startExclusion(previous, N(0))
            }
        assertNull(cache(same=false).lookup(source.copy(), 0))
        assertNull(cache(fresh=false).lookup(source, 0))
        assertNull(cache(previous=N(7)).lookup(source, 0))
        assertNull(cache().lookup(first.copy(), 0))
        val local = cache()
        assertSame(first, local.lookup(source.copy(), 0))
        assertNull(local.lookup(source, 0))
        assertSame(second, local.lookup(first, 0))
        current = false
        assertFalse(local.validResult())
        assertNull(cache().lookup(source, 0))
    }

    @Test fun articleEntryUsesStrictNativeBottomLimitInAllModes() {
        val (model,rule)=articleEntryRule()
        val original=rule.parameters
        for (mode in listOf("normal","explained","recorded")) {
            for (bottom in listOf(615,858,1999))
                assertEquals("$mode bottom=$bottom",1,queryArticleEntry(model,rule,bottom,mode))
            for (bottom in listOf(2000,2001,2284,4000))
                assertNull("$mode bottom=$bottom",queryArticleEntry(model,rule,bottom,mode))
        }
        assertEquals(original,rule.parameters)
        assertEquals(listOf(WechatArticleEntry.ORIGINAL),rule.parameters.matches)
    }

    @Test fun articleDirectEntryKeepsPositiveConditionsWithoutMenuVeto() {
        val (model,rule)=articleEntryRule()
        for (mode in listOf("normal","explained","recorded")) {
            assertNull(queryArticleEntry(model,rule,1999,mode,visible=false))
            assertNull(queryArticleEntry(model,rule,1999,mode,text="广告投放说明"))
            assertNull(queryArticleEntry(model,rule,1999,mode,childCount=5))
            assertNull(queryArticleEntry(model,rule,1999,mode,parentName="android.widget.TextView"))
            for (veto in listOf("不感兴趣","与我无关","感谢你的反馈"))
                assertEquals(1,queryArticleEntry(model,rule,1999,mode,veto=veto))
        }
    }

    @Test fun otherArticleGroupsPropagateIncompleteCancellationAndKeepRootExclusions() {
        val (model,rule)=articleEntryRule(group=36)
        val page=articleEntrySnapshot(1999,veto="不感兴趣")
        val root=page.nodes[0]
        val local=page.nodes[1]
        val override=WechatArticleEntry.forRule(model,rule)
        assertNull(override)
        val delegate=com.sheepskip.app.ai.AiSnapshotAdapter(page)
        for (mode in listOf("normal","explained","recorded")) {
            fun match(adapter: li.gkd.selector.NodeAdapter<com.sheepskip.app.ai.AiSnapshotNode>): com.sheepskip.app.ai.AiSnapshotNode? {
                fun query(at: com.sheepskip.app.ai.AiSnapshotNode, selector: li.gkd.selector.Selector) =
                    querySingleSelector(at,selector,{root},adapter,rule.matchOptions,true)
                if (mode == "normal") return matchRuleSelectors(rule,local,{root},::query,
                    rootExclusions=true,selectorOverride=override)
                val diagnostics=MatchDiagnostics()
                val session=diagnostics.start(MatchTimingPolicy(),detailed=true,recordQueries=true,recordSystem=true)
                if (mode == "explained") return li.gkd.app.matching.diagnostics.matchRuleSelectorsExplained(
                    rule,local,{root},::query,li.gkd.app.matching.diagnostics.RuleSelectorDiagnostics(
                        diagnostics,session.id,1,rule.matchIdentity()),rootExclusions=true,selectorOverride=override)
                return li.gkd.app.matching.diagnostics.recordRuleQuery(rule,local,{root},adapter,
                    diagnostics,session,1,true,rootExclusions=true,selectorOverride=override)
            }
            assertNull("sibling veto is still checked at root: $mode",match(delegate))
            for (failure in listOf(MatchQueryIncomplete(MatchQueryIncompleteReason.ChildUnavailable),
                CancellationException("cancel"), MatchNodeReadUnavailable(MatchNodeReadFailure.Timeout))) {
                val adapter=object:li.gkd.selector.NodeAdapter<com.sheepskip.app.ai.AiSnapshotNode>() {
                    override fun getAttr(target:Any,name:String)=delegate.getAttr(target,name)
                    override fun getName(node:com.sheepskip.app.ai.AiSnapshotNode)=delegate.getName(node)
                    override fun getNodeKey(node:com.sheepskip.app.ai.AiSnapshotNode):Any=node.id
                    override fun getChildCount(node:com.sheepskip.app.ai.AiSnapshotNode)=delegate.getChildCount(node)
                    override fun getParent(node:com.sheepskip.app.ai.AiSnapshotNode)=delegate.getParent(node)
                    override fun getChild(node:com.sheepskip.app.ai.AiSnapshotNode,index:Int):com.sheepskip.app.ai.AiSnapshotNode? {
                        if (node === root) throw failure // Positive source completes; root exclusion cannot.
                        return delegate.getChild(node,index)
                    }
                }
                assertThrows(failure.javaClass) { match(adapter) }
            }
        }
        val source=File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        assertTrue(source.contains("val model = catalog.identities[rule]"))
        assertTrue(source.contains("WechatArticleEntry.matches(model, rule)"))
        assertTrue(source.contains("selectorOverride = selectorOverride)"))
        val context=File("src/main/java/li/gkd/app/matching/query/A11yQueryContext.kt").readText()
        assertEquals(3,Regex("selectorOverride = selectorOverride").findAll(context).count())
    }

    @Test fun articleDirectEntryDoesNotOverrideAnUpdatedSubscriptionWithExtraExclusions() {
        val (model, rule) = articleEntryRule(extraExclusion = """,excludeAllMatches:'[text="新提示"]'""")
        assertTrue(WechatArticleEntry.matches(model, rule))
        assertFalse(WechatArticleEntry.directEntry(model, rule))
        assertNull(WechatArticleEntry.forRule(model, rule))
        val host = File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        assertTrue(host.contains("val selectorOverride = WechatArticleEntry.forRule(model, rule)"))
        assertTrue(host.contains("if (adFlow != null && !WechatArticleEntry.directEntry(model, rule))"))
    }

    @Test fun articleEntryHandoffNeverTouchesOtherSourcesDefinitionsOrUserRules() {
        val (model,rule)=articleEntryRule()
        assertTrue(WechatArticleEntry.matches(model,rule))
        for (other in listOf(model.copy(source=RuleSource.USER),model.copy(source=RuleSource.LEARNED),
            model.copy(nativeSourceKey="aux:seed-667"),model.copy(nativeSubscriptionId=1L),
            model.copy(groupKey=36),model.copy(key=20),model.copy(pkg="other.app")))
            assertFalse(WechatArticleEntry.matches(other,rule))
        for ((m,r) in listOf(articleEntryRule(subscriptionId=1),articleEntryRule(group=36),
            articleEntryRule(key=20),articleEntryRule(selector="[text=\"广告\"]"),
            articleEntryRule(selector=WechatArticleEntry.ORIGINAL.replace("[bottom<2000]", ""))))
            assertFalse(WechatArticleEntry.matches(m,r))
        val native=File("src/main/assets/gkd.json5").readText()
        assertTrue(native.contains("bottom<2000")) // Never rewrite original source assets.
    }

    private class ExclusionNode(val text: String? = null, val desc: String? = null,
        val visible: Boolean = true) {
        var parent: ExclusionNode? = null
        val children = arrayListOf<ExclusionNode>()
        fun add(node: ExclusionNode): ExclusionNode { node.parent = this; children.add(node); return node }
    }
    private open class ExclusionAdapter : li.gkd.selector.NodeAdapter<ExclusionNode>() {
        var childReads = 0
        var indexCalls = 0
        var failChild = false
        override fun getName(node: ExclusionNode) = "android.view.View"
        override fun getChildCount(node: ExclusionNode) = node.children.size
        override fun getChild(node: ExclusionNode, index: Int): ExclusionNode? {
            childReads++
            if (failChild) throw MatchQueryIncomplete(MatchQueryIncompleteReason.ChildUnavailable)
            return node.children.getOrNull(index)
        }
        override fun getParent(node: ExclusionNode) = node.parent
        override fun getNodeKey(node: ExclusionNode): Any = node
        override fun getAttr(target: Any, name: String): Any? = (target as? ExclusionNode)?.let { node ->
            when (name) {
                "text" -> node.text
                "desc" -> node.desc
                "visibleToUser" -> node.visible
                "parent" -> node.parent
                "childCount" -> node.children.size
                else -> null
            }
        }
        override fun getFastQueryDescendants(node: ExclusionNode, fastQueryList: List<li.gkd.selector.FastQuery>): Sequence<ExclusionNode> {
            indexCalls++
            return emptySequence()
        }
    }

    @Test fun nextWebViewRechecksPathWithNativeSelectorAndFallsBackOnChanges() {
        val page = Any()
        fun tree(visible: Boolean, text: String = "广告"): Pair<ExclusionNode, ExclusionNode> {
            val source = ExclusionNode()
            repeat(205) { source.add(ExclusionNode()) }
            var parent = source
            repeat(12) { parent = parent.add(ExclusionNode()) }
            return source to parent.add(ExclusionNode(text, visible = visible))
        }
        val (old, hidden) = tree(false)
        val (model, rule) = articleEntryRule()
        for (mode in listOf("normal", "explained", "recorded")) {
            val hints = CandidatePaths(page, 3451, 1200)
            hints.remember(old, hidden, { it.parent }, { it.parent?.children?.indexOf(it) })
            assertTrue(hints.usable(page, 3451, 1201))
            assertFalse(hints.usable(page, 3451, 1200))
            assertFalse(hints.usable(Any(), 3451, 1201))
            assertFalse(hints.usable(page, 3452, 1201))
            fun run(source: ExclusionNode, fast: Boolean, bottom: Int = 656): Pair<ExclusionNode?, Int> {
                val adapter = object : ExclusionAdapter() {
                    override fun getAttr(target: Any, name: String): Any? =
                        if (name == "bottom") bottom else super.getAttr(target, name)
                    override fun getDescendants(node: ExclusionNode): Sequence<ExclusionNode> {
                        val normal = super.getDescendants(node)
                        return if (fast) hints.prioritize(node, normal, ::getChild) else normal
                    }
                }
                fun query(at: ExclusionNode, selector: li.gkd.selector.Selector) =
                    querySingleSelector(at, selector, { source }, adapter, rule.matchOptions, true)
                val override = WechatArticleEntry.forRule(model, rule)
                val diagnostics = MatchDiagnostics()
                val session = diagnostics.start(MatchTimingPolicy(), detailed = true, recordQueries = true, recordSystem = true)
                val hit = when (mode) {
                    "normal" -> matchRuleSelectors(rule, source, { source }, ::query, selectorOverride = override)
                    "explained" -> li.gkd.app.matching.diagnostics.matchRuleSelectorsExplained(rule, source, { source },
                        ::query, li.gkd.app.matching.diagnostics.RuleSelectorDiagnostics(diagnostics, session.id, 1,
                            rule.matchIdentity()), selectorOverride = override)
                    else -> li.gkd.app.matching.diagnostics.recordRuleQuery(rule, source, { source }, adapter,
                        diagnostics, session, 1, true, selectorOverride = override)
                }
                return hit to adapter.childReads
            }
            val (live, ad) = tree(true)
            assertEquals(ad.parent to 218, run(live, false))
            assertEquals(ad.parent to 13, run(live, true))
            assertFalse(hints.fellBack)
            assertNull(run(live, true, 2000).first)
            assertTrue(hints.fellBack)
            assertNull(run(tree(true, "广告投放").first, true).first)
            val (changed, _) = tree(false)
            val other = changed.add(ExclusionNode())
            other.add(ExclusionNode("广告"))
            assertSame(other, run(changed, true).first)
            changed.children.removeAt(205)
            assertSame(other, run(changed, true).first)
        }
    }

    @Test fun candidatePathBoundsAndReadFailuresPreserveNormalTraversal() {
        val paths = CandidatePaths(Any(), 1, 1)
        paths.remember(0, 1, { it }, { 0 })
        paths.remember(0, 1, { 0 }, { MAX_CHILD_SIZE })
        assertEquals(0, paths.size)
        for (i in 1..3) paths.remember(0, i, { 0 }, { it - 1 })
        assertEquals(2, paths.size)
        assertEquals(2, paths.prioritize(0, sequenceOf(9)) { _, index -> index + 1 }.first { it != 1 })
        assertEquals(9, paths.prioritize(0, sequenceOf(9)) { _, _ -> 0 }.first())
        assertEquals(9, paths.prioritize(0, sequenceOf(9)) { _, _ ->
            throw MatchQueryIncomplete(MatchQueryIncompleteReason.ChildUnavailable) }.first())
        assertThrows(CancellationException::class.java) {
            paths.prioritize(0, sequenceOf(9)) { _, _ -> throw CancellationException() }.first()
        }
        assertThrows(MatchQueryIncomplete::class.java) {
            paths.prioritize(0, sequence { throw MatchQueryIncomplete(MatchQueryIncompleteReason.ChildUnavailable) }) { _, _ -> null }.first()
        }
    }

    @Test fun firstHitSkipsUnreadSiblingsButFullTraversalPreservesDepthOrderAndCycles() {
        val root = ExclusionNode()
        val first = root.add(ExclusionNode("first"))
        val nested = first.add(ExclusionNode("nested"))
        nested.children.add(root)
        repeat(200) { root.add(ExclusionNode("body")) }
        val adapter = ExclusionAdapter()
        assertSame(first, adapter.querySelector(root, exclusionSelector("[text=\"first\"]")))
        assertEquals(1, adapter.childReads)
        adapter.childReads = 0
        assertSame(nested, adapter.querySelector(root, exclusionSelector("[text=\"nested\"]")))
        assertEquals(2, adapter.childReads)
        adapter.childReads = 0
        assertEquals(listOf(first, nested) + root.children.drop(1), adapter.getDescendants(root).toList())
        assertEquals(203, adapter.childReads)
    }

    @Test fun articleMenuBundledRulesKeepVetoesAndScopeInAllModes() {
        val loaded = GkdNativeLoader.load(File("src/main/assets/gkd.json5").readText())
        val graph = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten() + loaded.global,
            RuleRuntime(now = { now }), { null }, { _, _ -> true })
        val rules = graph.summary("com.tencent.mm").appIdToRules.getValue("com.tencent.mm")
        val menus = rules.filter { it.g.group.key == 35 && (it.key == 20 || it.key == 25) }
        assertEquals(listOf(20, 25), menus.map { it.key })
        for (rule in menus) {
            assertEquals(listOf(0), rule.parameters.preKeys.toList())
            assertFalse(rule.matchOptions.fastQuery)
            val word = if (rule.key == 20) "关闭此广告" else "不感兴趣"
            val root = ExclusionNode()
            repeat(200) { root.add(ExclusionNode("body")) }
            val menu = root.add(ExclusionNode(word))
            for (mode in listOf("normal", "explained", "recorded")) {
                val adapter = ExclusionAdapter()
                fun match(): ExclusionNode? {
                    val diagnostics = MatchDiagnostics()
                    val session = diagnostics.start(MatchTimingPolicy(), detailed = true, recordQueries = true, recordSystem = true)
                    if (mode == "recorded") return li.gkd.app.matching.diagnostics.recordRuleQuery(
                        rule, root, { root }, adapter, diagnostics, session, 1, true, batchTextExclusions = true).also {
                        val plan = diagnostics.export(session.id).queryRecordings.single().plan
                        assertFalse(plan.uniqueTextCandidate || plan.exclusionTextCandidates || plan.precheckRootTextExclusions)
                        assertFalse(plan.fastQuery)
                    }
                    val observer = li.gkd.app.matching.diagnostics.RuleSelectorDiagnostics<ExclusionNode>(
                        diagnostics, session.id, 1, rule.matchIdentity())
                    fun query(at: ExclusionNode, selector: li.gkd.selector.Selector) = querySingleSelector(
                        at, selector, { root }, adapter, rule.matchOptions, true,
                        observer.takeIf { mode == "explained" })
                    return if (mode == "normal") matchRuleSelectors(rule, root, { root }, ::query,
                        batchTextExclusions = true)
                    else li.gkd.app.matching.diagnostics.matchRuleSelectorsExplained(rule, root, { root },
                        ::query, observer, batchTextExclusions = true)
                }
                assertSame(mode, menu, match())
                assertEquals(0, adapter.indexCalls)
                assertEquals(mode, if (rule.key == 20) 201 else 402, adapter.childReads)
                if (rule.key == 25) for (label in listOf("关闭此广告", "感谢你的反馈")) {
                    val veto = root.add(ExclusionNode(label))
                    assertNull(mode, match())
                    root.children.remove(veto)
                }
            }
        }
    }

    @Test fun articleFeedbackKeepsLastStepThroughLateMenuAndQueuedEntryEvents() = runBlocking {
        val pkg = "com.tencent.mm"
        val loaded = GkdNativeLoader.load(File("src/main/assets/gkd.json5").readText())
        var clock = now
        val graph = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten(),
            RuleRuntime(now = { clock }), { null }, { _, _ -> true })
        val group = graph.summary(pkg).appIdToRules.getValue(pkg).filter { it.g.group.key == 35 }
        val top = TopActivity(pkg, "$pkg.plugin.webview.ui.tools.MMWebViewUI")
        val snapshot = ForegroundRuleSnapshot(top, false, RuleSummary(appIdToRules = mapOf(pkg to group)))
        val actions = mutableListOf<Int>()
        val queries = mutableListOf<Int>()
        var visible = setOf<Int>()
        var rootOnly = false
        val nodes = object : RuleQueryNodes<Int> {
            override suspend fun root(): Int {
                check(rootOnly) { "no additional window traversal" }
                return 1
            }
            override fun appId(node: Int) = pkg
            override suspend fun refresh(node: Int) = node
            override suspend fun match(rule: ResolvedRule, node: Int): Int? {
                queries.add(checkNotNull(rule.key))
                return node.takeIf { rule.key in visible }
            }
            override suspend fun perform(rule: ResolvedRule, node: Int): ActionResult {
                actions.add(checkNotNull(rule.key))
                if (rule.key == 25) clock += 2_200
                return ActionResult("clickCenter", true)
            }
        }
        val page = Any()
        var feedback: ArticleFeedback? = null
        val policy = MatchTimingPolicy()
        suspend fun event(time: Long, labels: Set<Int>, sourceTime: Long = time) {
            clock = time
            visible = labels
            queries.clear()
            val deferred = feedback?.deferredEntry(snapshot, page, 3301, sourceTime, clock, policy.followUpWindowMillis) {
                graph.identities[it]
            }
            val extra = if (rootOnly) snapshot else ForegroundRuleSnapshot(blockMatch = false)
            queryGkdWithSupplements(MatchWork(time, policy, MatchDiagnostics()) { true },
                snapshot, extra, nodes, if (rootOnly) null else 2, { true },
                { _, _, _ -> fail("no new timer") }, {}, { rule, _, _ ->
                    rule.trigger()
                    feedback = ArticleFeedback.committed(graph.identities[rule], rule, page, 3301, clock)
                }, deferredArticleEntry = deferred, modelOf = { graph.identities[it] })
        }
        event(now, setOf(0))
        // Step 25 started while 0 was cooling, but the scan outlasted the entry cooldown.
        event(now + 200, setOf(25))
        assertEquals(listOf(0, 25), actions)
        event(now + 2_468, setOf(0))
        assertEquals(listOf(50), queries)
        rootOnly = true
        event(now + 2_550, setOf(0), sourceTime = 0)
        assertEquals(listOf(50), queries) // No fall-through to a second copy in the supplement tier.
        rootOnly = false
        event(now + 2_683, setOf(0, 50))
        assertEquals(listOf(0, 25, 50), actions)
        event(now + 2_684, setOf(0), sourceTime = now + 2_522)
        assertEquals(listOf(0, 25, 50), actions)
        event(now + 2_835, setOf(0))
        assertEquals(listOf(0, 25, 50, 0), actions)
    }

    @Test fun articleFeedbackRespectsPageWindowDeadlineAndEnabledMainRules() {
        val pkg = "com.tencent.mm"
        val loaded = GkdNativeLoader.load(File("src/main/assets/gkd.json5").readText())
        val graph = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten(),
            RuleRuntime(now = { now }), { null }, { _, _ -> true })
        val group = graph.summary(pkg).appIdToRules.getValue(pkg).filter { it.g.group.key == 35 }
        val top = TopActivity(pkg, "$pkg.plugin.webview.ui.tools.MMWebViewUI")
        fun snapshot(rules: List<AppRule>) = ForegroundRuleSnapshot(top, false,
            RuleSummary(appIdToRules = mapOf(pkg to rules)))
        val all = snapshot(group)
        val page = Any()
        val menu = group.single { it.key == 25 }
        val model = checkNotNull(graph.identities[menu])
        val aux = model.copy(nativeSourceKey = "aux:seed-1")
        assertNull(ArticleFeedback.committed(aux, menu, page, 3303, now))
        assertNull(ArticleFeedback.committed(model, menu, page, -1, now))
        val pending = checkNotNull(ArticleFeedback.committed(model, menu, page, 3303, now))
        fun select(snapshot: ForegroundRuleSnapshot = all, token: Any = page, window: Int? = 3303,
            elapsed: Long = 100, sourceTime: Long = 0, state: ArticleFeedback = pending) =
            state.deferredEntry(snapshot, token, window, sourceTime, now + elapsed, 3000) { graph.identities[it] }
        assertNull(select()) // No successful prerequisite yet.
        menu.trigger()
        val entry = group.single { it.key == 0 }
        assertSame(entry, select(elapsed = 2999))
        assertNull(select(token = Any()))
        assertNull(select(window = 3304))
        assertNull(select(window = null))
        assertNull(select(elapsed = 3000))
        val noLast = snapshot(group.filterNot { it.key == 50 })
        assertNull(select(noLast))
        val close = group.single { it.key == 20 }
        val closed = checkNotNull(ArticleFeedback.committed(graph.identities[close], close, page, 3303, now))
        assertSame(entry, select(sourceTime = now - 1, state = closed))
        assertNull(select(sourceTime = now + 1, state = closed))
        assertNull(select(state = closed))
    }

    @Test fun articleMenuBundledSecondStepMeasuresBothBranchesAndKeepsClosePriority() = runBlocking {
        val pkg = "com.tencent.mm"
        val loaded = GkdNativeLoader.load(File("src/main/assets/gkd.json5").readText())
        suspend fun checkMenu(labels: List<String>, expected: Int?, expectedReads: Int) {
            val root = ExclusionNode()
            repeat(200) { root.add(ExclusionNode("body")) }
            val buttons = labels.map { root.add(ExclusionNode(it)) }
            val graph = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten() + loaded.global,
                RuleRuntime(now = { now }), { null }, { _, _ -> true })
            val group = graph.summary(pkg).appIdToRules.getValue(pkg).filter { it.g.group.key == 35 }
            group.single { it.key == 0 }.trigger()
            val snapshot = ForegroundRuleSnapshot(TopActivity(pkg, "$pkg.plugin.webview.ui.tools.MMWebViewUI"), false,
                RuleSummary(appIdToRules = mapOf(pkg to group.filter { it.key == 20 || it.key == 25 })))
            val adapter = ExclusionAdapter()
            val diagnostics = MatchDiagnostics()
            val session = diagnostics.start(MatchTimingPolicy(), detailed = true, recordQueries = true, recordSystem = true)
            val checked = arrayListOf<Int>()
            val actions = arrayListOf<Int>()
            val nodes = object : RuleQueryNodes<ExclusionNode> {
                override suspend fun root() = root
                override fun appId(node: ExclusionNode) = pkg
                override suspend fun refresh(node: ExclusionNode) = node
                override suspend fun match(rule: ResolvedRule, node: ExclusionNode): ExclusionNode? {
                    assertSame(root, node)
                    checked.add(checkNotNull(rule.key))
                    return li.gkd.app.matching.diagnostics.recordRuleQuery(rule, node, { root }, adapter,
                        diagnostics, session, 1, true, batchTextExclusions = rule.key == 25)
                }
                override suspend fun perform(rule: ResolvedRule, node: ExclusionNode): ActionResult {
                    assertSame(buttons.first { it.text == if (rule.key == 20) "关闭此广告" else "不感兴趣" }, node)
                    actions.add(checkNotNull(rule.key))
                    return ActionResult("clickNode", true)
                }
            }
            queryGkdWithSupplements(MatchWork(1, MatchTimingPolicy(), diagnostics) { true }, snapshot,
                ForegroundRuleSnapshot(blockMatch = false), nodes, root, { true },
                { _, _, _ -> fail("unexpected delay") }, {}, { rule, _, _ -> rule.trigger() },
                modelOf = { graph.identities[it] })
            assertEquals(if (expected == 20) listOf(20) else listOf(20, 25), checked)
            assertEquals(listOfNotNull(expected), actions)
            val headers = diagnostics.export(session.id).queryRecordings.map {
                val evidence = li.gkd.app.matching.diagnostics.MatchQueryEvidence(it)
                evidence.releaseDetails()
                evidence.snapshot()
            }
            val summaries = li.gkd.app.matching.diagnostics.querySummarySections(headers)
                .getValue("querySummaries").jsonArray
            assertEquals(checked.size, summaries.size)
            for (item in summaries) {
                val summary = item.jsonObject
                assertFalse(summary.getValue("detailsRetained").jsonPrimitive.boolean)
                assertFalse("textCandidatePath" in summary || "positiveDurationNanos" in summary)
            }
            assertEquals(0, adapter.indexCalls)
            assertEquals(labels.toString(), expectedReads, adapter.childReads)
        }
        val close = "关闭此广告"
        val dislike = "不感兴趣"
        checkMenu(listOf(close), 20, 201)
        checkMenu(listOf(dislike), 25, 201 * 3)
        checkMenu(listOf(dislike, close), 20, 202)
        checkMenu(listOf(close, dislike), 20, 201)
        checkMenu(listOf(dislike, "感谢你的反馈"), null, 202 + 201 + 202)
    }

    @Test fun rootScopedMenuVetoesShareOneCompleteTraversalInAllModes() {
        val rule = catalog("""{matches:'[text="不感兴趣"][visibleToUser=true]',excludeMatches:['[text="感谢你的反馈"][visibleToUser=true]','[text="关闭此广告"][visibleToUser=true]']}""", emptyList())
            .summary("app.test").appIdToRules.getValue("app.test").single()
        val root = ExclusionNode()
        repeat(200) { root.add(ExclusionNode("body")) }
        val menu = root.add(ExclusionNode("不感兴趣"))
        for (mode in listOf("normal", "explained", "recorded")) {
            fun match(adapter: ExclusionAdapter): ExclusionNode? {
                val diagnostics = MatchDiagnostics()
                val session = diagnostics.start(MatchTimingPolicy(), recordQueries = true, recordSystem = true)
                if (mode == "recorded") return li.gkd.app.matching.diagnostics.recordRuleQuery(
                    rule, menu, { root }, adapter, diagnostics, session, 1, true,
                    rootExclusions = true, batchTextExclusions = true).also {
                        assertTrue(diagnostics.export(session.id).queryRecordings.single().plan.batchTextExclusions)
                    }
                fun query(at: ExclusionNode, selector: li.gkd.selector.Selector) =
                    querySingleSelector(at, selector, { root }, adapter, rule.matchOptions, true)
                return if (mode == "normal") matchRuleSelectors(rule, menu, { root }, ::query,
                    rootExclusions = true, batchTextExclusions = true)
                else li.gkd.app.matching.diagnostics.matchRuleSelectorsExplained(rule, menu, { root }, ::query,
                    li.gkd.app.matching.diagnostics.RuleSelectorDiagnostics(diagnostics, session.id, 1, rule.matchIdentity()),
                    rootExclusions = true, batchTextExclusions = true)
            }
            val adapter = ExclusionAdapter()
            assertSame(mode, menu, match(adapter))
            assertEquals(mode, 0, adapter.indexCalls)
            assertEquals(mode, 201, adapter.childReads)
            for (label in listOf("关闭此广告", "感谢你的反馈")) {
                val veto = root.add(ExclusionNode(label))
                assertNull(mode, match(ExclusionAdapter()))
                root.children.remove(veto)
            }
        }
    }

    @Test fun articleLocalMissDoesNotStartTheBrandTierOrReplayFromRoot() = runBlocking {
        val pkg = "com.tencent.mm"
        val loaded = GkdNativeLoader.load(File("src/main/assets/gkd.json5").readText())
        val graph = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten(),
            RuleRuntime(now = { now }), { null }, { _, _ -> true })
        val group = graph.summary(pkg).appIdToRules.getValue(pkg).filter { it.g.group.key == 35 }
        group.single { it.key == 0 }.trigger()
        val top = TopActivity(pkg, "$pkg.plugin.webview.ui.tools.MMWebViewUI")
        fun snapshot(rules: List<ResolvedRule>) = ForegroundRuleSnapshot(top, false,
            RuleSummary(appIdToRules = mapOf(pkg to group.filter { it in rules })))
        val queries = mutableListOf<Pair<Int?,Int>>()
        val nodes = object : RuleQueryNodes<Int> {
            override suspend fun root(): Int = error("no same-event window fallback")
            override fun appId(node: Int) = pkg
            override suspend fun refresh(node: Int) = node + 1
            override suspend fun match(rule: ResolvedRule, node: Int): Int? {
                queries.add(rule.key to node)
                return null
            }
            override suspend fun perform(rule: ResolvedRule, node: Int): ActionResult = error("no target")
        }
        queryGkdWithSupplements(MatchWork(1, MatchTimingPolicy(), MatchDiagnostics()) { true },
            snapshot(group.filter { it.key == 20 || it.key == 25 }), snapshot(group.filter { it.key == 20 }),
            nodes, 7, { true }, { _,_,_ -> }, {}, { _,_,_ -> }, modelOf = { graph.identities[it] })
        assertEquals(listOf(20 to 7, 25 to 8), queries)
    }

    @Test fun articleHostSkipsSpeculativeIndexesButKeepsNativeOptionsAndVetoes() {
        val host = File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        assertFalse(host.contains("precheckRootTextExclusions = selectorOverride != null"))
        assertFalse(host.contains("useMenuTextCandidate("))
        assertTrue(host.contains("exclusionRoot = if (article) ::exclusionRoot else null"))
        assertTrue(host.contains("requireExclusionRoot(context.rootCache.value,"))
        assertTrue(host.contains("if (rootAllowed(input.rootEvidence)) queryRootNode() else null"))
        assertFalse(host.contains("WechatArticleMatchAdaptation"))
        assertFalse(host.contains("precheckRootTextExclusions = article"))
        val context = File("src/main/java/li/gkd/app/matching/query/A11yQueryContext.kt").readText()
        assertFalse(context.contains("precheckRootTextExclusions"))
        assertFalse(context.contains("uniqueTextCandidate"))
        assertFalse(context.contains("exclusionTextCandidates"))
        assertTrue(context.contains("querySelfOrSelector(target, selector, rule.matchOptions)"))
        val matcher = File("src/main/java/li/gkd/app/matching/query/RuleSelectorMatcher.kt").readText()
        assertFalse(matcher.contains("getFastQueryDescendants"))
        assertFalse(matcher.contains("precheckExclusions"))
    }

    private fun exclusionSelector(raw: String = """[text="不感兴趣" || text="与我无关" || text="感谢你的反馈"][visibleToUser=true]""") =
        checkNotNull(SelectorCache.compile(raw))

    @Test fun articleTextExclusionsShareOneCompleteTraversalWithoutChangingPositiveTarget() {
        val rule = catalog("""{matches:'[text="ad"]',excludeMatches:['[text="感谢你的反馈"][visibleToUser=true]','[text="关闭此广告"][visibleToUser=true]']}""", emptyList())
            .summary("app.test").appIdToRules.getValue("app.test").single()
        val root = ExclusionNode()
        val ad = root.add(ExclusionNode("ad"))
        repeat(200) { root.add(ExclusionNode("body")) }
        val adapter = ExclusionAdapter()
        fun query(at: ExclusionNode, selector: li.gkd.selector.Selector) =
            querySingleSelector(at,selector,{root},adapter,rule.matchOptions,true)
        assertSame(ad,matchRuleSelectors(rule,root,{root},::query))
        assertEquals(1 + 201 * 2,adapter.childReads) // first hit plus two complete exclusion scans
        adapter.childReads=0
        assertSame(ad,matchRuleSelectors(rule,root,{root},::query,batchTextExclusions=true))
        assertEquals(1 + 201,adapter.childReads) // same positive pass; exclusions now share one complete scan
        adapter.childReads=0
        val diagnostics=MatchDiagnostics()
        val session=diagnostics.start(MatchTimingPolicy(),detailed=true,recordQueries=true,recordSystem=true)
        assertSame(ad,li.gkd.app.matching.diagnostics.recordRuleQuery(rule,root,{root},adapter,
            diagnostics,session,1,true,batchTextExclusions=true))
        assertEquals(1 + 201,adapter.childReads)
        val plan=diagnostics.export(session.id).queryRecordings.single().plan
        assertTrue(plan.batchTextExclusions)
        assertEquals(1,plan.excludeMatches.size)
        assertEquals(2,rule.excludeMatches.size) // source subscription remains untouched
        val source=File("src/main/java/li/gkd/app/matching/query/A11yQueryContext.kt").readText()
        assertEquals(3, source.split("batchTextExclusions = batchTextExclusions,").size - 1)
        val host = File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        assertTrue(host.contains("batchTextExclusions = menu && model?.key == 25"))
        assertTrue(host.contains("context.beforeChildRead = null"))
    }

    private fun matchArticleExclusions(rule: ResolvedRule, scope: ExclusionNode, root: ExclusionNode,
        adapter: ExclusionAdapter, mode: String, enabled: Boolean = true): ExclusionNode? {
        fun query(at: ExclusionNode, selector: li.gkd.selector.Selector) =
            querySingleSelector(at,selector,{root},adapter,rule.matchOptions,true)
        if (mode == "normal") return matchRuleSelectors(rule,scope,{root},::query,
            batchTextExclusions=enabled)
        val diagnostics=MatchDiagnostics()
        val session=diagnostics.start(MatchTimingPolicy(),detailed=true,recordQueries=true,recordSystem=true)
        if (mode == "explained") return li.gkd.app.matching.diagnostics.matchRuleSelectorsExplained(
            rule,scope,{root},::query,li.gkd.app.matching.diagnostics.RuleSelectorDiagnostics(
                diagnostics,session.id,1,rule.matchIdentity()),
            batchTextExclusions=enabled)
        return li.gkd.app.matching.diagnostics.recordRuleQuery(rule,scope,{root},adapter,
            diagnostics,session,1,true,batchTextExclusions=enabled).also {
            val plan=diagnostics.export(session.id).queryRecordings.single().plan
            assertFalse(plan.rootExclusions)
            assertFalse(plan.exclusionTextCandidates)
        }
    }

    @Test fun articleBatchedExclusionKeepsCompleteTraversalAndFirstTarget() {
        val rule=catalog("""{matches:'[text="ad"]',excludeMatches:['[text="one"][visibleToUser=true]','[text="two"][visibleToUser=true]']}""",emptyList())
            .summary("app.test").appIdToRules.getValue("app.test").single()
        val root=ExclusionNode()
        val first=root.add(ExclusionNode("ad"))
        root.add(ExclusionNode("ad"))
        root.add(ExclusionNode(desc="one"))
        root.add(ExclusionNode("two body"))
        root.add(ExclusionNode("one", visible=false))
        for (mode in listOf("normal","explained","recorded")) {
            val adapter = ExclusionAdapter()
            assertSame(first, matchArticleExclusions(rule, root, root, adapter, mode))
            assertEquals(1 + 5, adapter.childReads)
            assertEquals(0, adapter.indexCalls)
        }
    }

    @Test fun articleBatchedExclusionsKeepFailuresAndScope() {
        val rule=catalog("""{matches:'[text="ad"]',excludeMatches:['[text="one"]','[text="two"]']}""",emptyList())
            .summary("app.test").appIdToRules.getValue("app.test").single()
        val root=ExclusionNode()
        val source=root.add(ExclusionNode("ad")).apply { add(ExclusionNode("body")) }
        root.add(ExclusionNode("two")) // A menu outside the source scope must not widen this query.
        for (mode in listOf("normal","explained","recorded")) {
            val local=ExclusionAdapter()
            assertSame(source,matchArticleExclusions(rule,source,root,local,mode))
            assertEquals(1,local.childReads)
            assertEquals(0, local.indexCalls)
            for (failure in listOf(CancellationException("cancel"),
                MatchNodeReadUnavailable(MatchNodeReadFailure.Timeout),
                MatchQueryIncomplete(MatchQueryIncompleteReason.ChildLimit),
                MatchQueryIncomplete(MatchQueryIncompleteReason.DescendantLimit))) {
                val adapter = object : ExclusionAdapter() {
                    override fun getChild(node: ExclusionNode, index: Int): ExclusionNode? = throw failure
                }
                assertSame(failure,assertThrows(failure.javaClass) {
                    matchArticleExclusions(rule,source,root,adapter,mode)
                })
            }
            val incomplete=ExclusionAdapter().apply { failChild=true }
            assertThrows(MatchQueryIncomplete::class.java) {
                matchArticleExclusions(rule,source,root,incomplete,mode)
            }
            assertEquals(0,incomplete.indexCalls)
        }
    }

    @Test fun textExclusionUnionPreservesVetoesAndRejectsNonlocalBatching() {
        val selectors=listOf(exclusionSelector("[text=\"first\"][visibleToUser=true]"),
            exclusionSelector("[text=\"second\"][visibleToUser=true]"))
        val combined=textExclusionQueries(selectors,true).single()
        assertSame(selectors,textExclusionQueries(selectors,false))
        for ((text,visible,rejected) in listOf(Triple("first",true,true),Triple("second",true,true),
            Triple("second",false,false),Triple("second body",true,false))) {
            val root=ExclusionNode()
            root.add(ExclusionNode(text,visible=visible))
            val adapter=ExclusionAdapter()
            assertEquals(rejected,querySingleSelector(root,combined,{root},adapter,li.gkd.selector.MatchOptions(),true)!=null)
        }
        for (raw in listOf("[text*=\"first\"]","[parent.text=\"first\"]",
            "[visibleToUser=true]", "[text=\"\"]", "[text=\"first\" || desc=\"second\"]",
            "[text=\"first\"][index=1]","[text=\"first\"] < View")) {
            val unsupported=listOf(selectors[0],exclusionSelector(raw))
            assertSame(unsupported,textExclusionQueries(unsupported,true))
        }
    }

    @Test fun textExclusionUnionNeverTurnsUnavailableOrCancelledTraversalIntoAbsence() {
        val selector=textExclusionQueries(listOf(exclusionSelector("[text=\"one\"]"),
            exclusionSelector("[text=\"two\"]")),true).single()
        val root=ExclusionNode().apply { add(ExclusionNode("body")) }
        val adapter=ExclusionAdapter().apply { failChild=true }
        assertThrows(MatchQueryIncomplete::class.java) {
            querySingleSelector(root,selector,{root},adapter,li.gkd.selector.MatchOptions(),true)
        }
        for (failure in listOf(CancellationException("cancel"),
            MatchNodeReadUnavailable(MatchNodeReadFailure.Timeout),
            MatchQueryIncomplete(MatchQueryIncompleteReason.ChildLimit),
            MatchQueryIncomplete(MatchQueryIncompleteReason.DescendantLimit))) {
            val failing=object:li.gkd.selector.NodeAdapter<ExclusionNode>() {
                override fun getAttr(target:Any,name:String):Any?=null
                override fun getName(node:ExclusionNode)="View"
                override fun getChildCount(node:ExclusionNode)=1
                override fun getChild(node:ExclusionNode,index:Int):ExclusionNode?=throw failure
                override fun getParent(node:ExclusionNode):ExclusionNode?=null
                override fun getNodeKey(node:ExclusionNode):Any=node
            }
            assertSame(failure,assertThrows(failure.javaClass) {
                querySingleSelector(root,selector,{root},failing,li.gkd.selector.MatchOptions(),true)
            })
        }
    }

    @Test fun articleSourceIsUsedFirstThenRefreshedForEachEligibleRule() {
        val trace = mutableListOf<String>()
        assertEquals(listOf(20), articleMenuQuery(trace = trace))
        assertEquals(listOf("0@2", "refresh:2", "20@3"), trace)
        trace.clear()
        assertEquals(listOf(25), articleMenuQuery(menuKey = 25, trace = trace))
        assertEquals(listOf("0@2", "refresh:2", "20@3", "refresh:3", "25@3"), trace.take(5))
        assertEquals(listOf(50), articleMenuQuery(menuKey = 50, previousKey = 25))
    }

    @Test fun articleOnlyFallsBackWhenSourceIsMissingOrCannotRefresh() {
        val trace = mutableListOf<String>()
        assertEquals(listOf(20), articleMenuQuery(source = null, menuAt = 1, trace = trace))
        assertEquals(listOf("root", "0@1", "root", "20@1"), trace)
        trace.clear()
        assertEquals(listOf(20), articleMenuQuery(refreshed = null, menuAt = 1, trace = trace))
        assertEquals(listOf("0@2", "refresh:2", "root", "20@1"), trace)
    }

    @Test fun articleFollowUpMissStillAllowsOneProtectedEntry() {
        assertEquals(listOf(0), articleMenuQuery(menuKey = null))
    }

    @Test fun articleMenuCannotBypassMissingPrerequisite() {
        assertTrue(articleMenuQuery(previousKey = null).isEmpty())
    }

    @Test fun articleMissingOrForeignRootCannotReplaySourceEntry() {
        assertTrue(articleMenuQuery(source = null, menuAt = 1, rootAvailable = false).isEmpty())
        assertTrue(articleMenuQuery(source = null, menuAt = 1, rootPackage = "foreign.app").isEmpty())
    }

    @Test fun articleFalseMenuActionDoesNotFallBackToEntry() {
        assertEquals(listOf(20), articleMenuQuery(result = false))
    }

    @Test fun articleIncompleteMenuCannotBeTreatedAsAbsentAndReopenEntry() {
        assertTrue(articleMenuQuery(incompleteMenu = true).isEmpty())
    }

    @Test fun articleActionDelayDoesNotFallThroughToEntry() {
        assertTrue(articleMenuQuery(followUpProps = "actionDelay:800,").isEmpty())
    }

    @Test fun articleCoolingFollowUpDoesNotFallThroughToEntry() {
        assertTrue(articleMenuQuery(followUpProps = "actionCd:5000,", seedMenu = true).isEmpty())
    }

    @Test fun articleDisabledFollowUpMaximumRemainsDisabled() {
        assertTrue(articleMenuQuery(followUpProps = "actionMaximum:0,").isEmpty())
    }

    @Test fun articleStalePageAndExpiredForcedWindowCannotDispatch() {
        assertTrue(articleMenuQuery(current = false).isEmpty())
        assertTrue(articleMenuQuery(forced = true).isEmpty())
    }

    @Test fun articleSiblingRequiresAnIndependentRootQueryAfterALocalMiss() {
        val trace = mutableListOf<String>()
        assertTrue(articleMenuQuery(menuAt = 1, trace = trace).isEmpty())
        assertFalse("root" in trace)
        assertEquals(listOf(20), articleMenuQuery(source = null, menuAt = 1))
    }

    @Test fun supplementalDefinitionsKeepHistoricalIdsButUseNativeStateAndActions() {
        val rules = listOf(model("tap"), model("back", ActionKind.BACK), model("swipe", ActionKind.SWIPE_LEFT))
        val catalog = catalog("{matches:'[text=\"ad\"]'}", rules)
        val snapshot = ForegroundRuleSnapshot(TopActivity("app.test"), false, catalog.summary("app.test"))
        val native = catalog.tier(snapshot, true).currentRules
        assertEquals(listOf("tap", "back", "swipe"), native.map { catalog.identities.getValue(it).id })
        assertEquals(listOf("click", "back", "swipe"), native.map { it.parameters.action })
        assertEquals(3, native.map { it.executionIdentity }.distinct().size)
        assertTrue(native[2].parameters.swipeArg!!.start.x!!.contains("0.85"))
    }

    @Test fun unsupportedLegacyBlindCoordinatesAreSuspendedNotSilentlyReplayed() {
        val result = GkdSupplementRules.load(listOf(model(), model("coord").copy(coordPoint = .9f to .1f),
            model("budget").copy(groupMax = 2)))
        assertEquals(listOf("coord", "budget"), result.suspendedIds)
        assertEquals(1, result.subscription.apps.single().groups.single().rules.size)
    }

    @Test fun customExplicitZeroCooldownAndMaximumRemainZero() {
        val loaded = GkdSupplementRules.load(listOf(model().copy(nativeActionCdMs = 0, nativeActionMaximum = 0)))
        val raw = loaded.subscription.apps.single().groups.single().rules.single()
        assertEquals(0L, raw.actionCd)
        assertEquals(0, raw.actionMaximum)
    }

    @Test fun allBundledBrandDefinitionsTranslateAndCompileWithoutPerAppPatches() {
        val loaded = GkdRuleDocument.load(GkdRuleDocument.parse(File("src/main/assets/rules_brand.json").readText()), RuleSource.GKD)
        val nativeCount = loaded.subscription.apps.sumOf { a -> a.groups.sumOf { it.rules.size } }
        assertEquals(70, nativeCount)
        assertTrue(loaded.models.none { it.id == "brand_hongguo_drawn_ad_swipe" })
        assertEquals(nativeCount, loaded.models.size)
        loaded.subscription.apps.forEach { a -> a.groups.forEach { assertNull(it.validationError) } }
        assertEquals(nativeCount, loaded.models.map { it.id }.distinct().size)
        assertEquals("com.shengjingbank.mobile.cust", loaded.models.single { it.id == "brand_shengjingbank_home_fullscreen_ad_close" }.pkg)
        val cmcc = loaded.models.single { it.id == "brand_cmcc_splash_video_pos" }
        assertNotNull(cmcc.position)
        assertEquals("width*0.13", cmcc.position!!.right)
    }

    @Test fun shengjingHomeRuleUsesFullResourceIdAndRemainsEligibleForLaterPopups() {
        val loaded = GkdRuleDocument.load(GkdRuleDocument.parse(File("src/main/assets/rules_brand.json").readText()), RuleSource.GKD)
        val rule = loaded.models.single { it.id == "brand_shengjingbank_home_fullscreen_ad_close" }
        assertEquals(listOf("com.csii.iap.ui.HomeActivity"), rule.activityIds)
        assertEquals("[id=\"com.csii:id/im_close_popupwindow\"][visibleToUser=true]", rule.matchSelector)
        var clock = 30_000L
        val catalog = GkdExecutionCatalog(emptyList(), emptyList(), RuleRuntime(now = { clock }),
            { null }, { _, _ -> true }, nativeDocuments = listOf(loaded))
        fun rulesAt(activity: String) = ForegroundRuleSnapshot(TopActivity(rule.pkg, activity), false,
            catalog.summary(rule.pkg)).currentRules.filter { catalog.identities[it]?.id == rule.id }
        assertTrue(rulesAt("com.csii.iap.ui.LoginActivity").isEmpty())
        val popup = rulesAt("com.csii.iap.ui.HomeActivity").single()
        clock += 30_000L
        assertEquals(RuleStatus.Ready, popup.status)
        popup.trigger()
        assertEquals(RuleStatus.Cooldown, popup.status)
        clock += 1500L
        assertEquals(RuleStatus.Ready, popup.status)
        assertEquals(1500L, rule.nativeActionCdMs)
        assertEquals("full_ad", rule.skipType)
        assertTrue(com.sheepskip.app.SkipService.financialRuleAllowed(
            com.sheepskip.app.SkipService.PaymentPage.HOME, rule, rule.pkg))
    }

    @Test fun duplicateSupplementMatchesDispatchOnlyOneActionPerPass() = runBlocking {
        val catalog = catalog("{matches:'[text=\"ad\"]'}", listOf(model("one"), model("two")))
        val snapshot = ForegroundRuleSnapshot(TopActivity("app.test"), false, catalog.summary("app.test"))
        val actions = arrayListOf<String>()
        val nodes = object : RuleQueryNodes<Int> {
            override suspend fun root() = 1
            override fun appId(node: Int) = "app.test"
            override suspend fun refresh(node: Int) = node
            override suspend fun match(rule: ResolvedRule, node: Int) = node.takeIf { catalog.isSupplement(rule) }
            override suspend fun perform(rule: ResolvedRule, node: Int): ActionResult {
                actions.add(catalog.identities.getValue(rule).id)
                return ActionResult("clickNode", true)
            }
        }
        queryGkdWithSupplements(MatchWork(1, MatchTimingPolicy(), MatchDiagnostics()) { true },
            catalog.tier(snapshot, false), catalog.tier(snapshot, true), nodes, null,
            { true }, { _, _, _ -> }, {}, { r, _, _ -> r.trigger() })
        assertEquals(listOf("one"), actions)
    }

    @Test fun nativeInputMethodFilterKeepsSettingsPagesAndHostEvents() {
        val reducer = MatchInputReducer(ForegroundIdentity("host"))
        fun accept(pkg: String, full: Boolean, records: Int = 0) = reducer.acceptEvent(
            MatchEventKey(MatchEventKind.WindowState, pkg, "View"), true, "own", false, "ime", "host",
            10000, 10000, true, records, 0, full, MatchTimingPolicy(), now, now)
        assertEquals(MatchEventDecision.InputMethodEvent, accept("ime", false))
        assertEquals(MatchEventDecision.EventAccepted, accept("ime", true))
        assertEquals(MatchEventDecision.EventAccepted, accept("ime", false, 1))
        assertEquals(MatchEventDecision.EventAccepted, accept("host", false))
    }

    @Test fun bundledAndUserLocalSameGroupAndKeyNeverSharePrerequisites() {
        val brand = listOf(model("brand0").copy(key = 0), model("brand1").copy(key = 1, preKeys = listOf(0)))
        val user = listOf(model("user0").copy(source = RuleSource.USER, key = 0),
            model("user1").copy(source = RuleSource.USER, key = 1, preKeys = listOf(0)))
        val catalog = catalog("{matches:'[text=\"ad\"]'}", brand + user)
        val rules = catalog.summary("app.test").appIdToRules.getValue("app.test").associateBy { catalog.identities.getValue(it).id }
        assertNotEquals(rules.getValue("brand0").subsItem.id, rules.getValue("user0").subsItem.id)
        rules.getValue("brand0").trigger()
        assertEquals(RuleStatus.Ready, rules.getValue("brand1").status)
        assertEquals(RuleStatus.PrerequisitePending, rules.getValue("user1").status)
        rules.getValue("user0").trigger()
        assertEquals(RuleStatus.Ready, rules.getValue("user1").status)
        assertEquals(RuleStatus.PrerequisitePending, rules.getValue("brand1").status)
    }

    @Test fun supplementIdentitySurvivesUnrelatedGroupAndRuleInsertion() {
        fun identity(extra: List<Rule>): String {
            val catalog = catalog("{matches:'[text=\"ad\"]'}", extra + model("stable"))
            return catalog.summary("app.test").appIdToRules.getValue("app.test")
                .single { catalog.identities.getValue(it).id == "stable" }.matchIdentity()
        }
        assertEquals(identity(emptyList()), identity(listOf(model("new-group").copy(groupName = "another"))))
        assertEquals(identity(emptyList()), identity(listOf(model("new-rule"))))
    }

    @Test fun lifecycleRecoveryUsesNativeOneShotAndRecordingUsesWindowOwner() {
        val engine = File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()
        val screen = engine.substring(engine.indexOf("private fun applyScreenState"), engine.indexOf("fun screenAwake"))
        assertTrue(screen.contains("gkdHost.screenOn()"))
        assertTrue(screen.indexOf("gkdHost.screenOn()") < screen.indexOf("val pkg = topAppWindowPkg()"))
        val payment = engine.substring(engine.indexOf("fun setPaymentQuiet"), engine.indexOf("fun onRulesChanged"))
        assertTrue(payment.contains("gkdHost.resume()"))
        assertTrue(engine.contains("gkdHost.captureActivity(pkg, info.windowId)"))
        val host = File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        val resume = host.substring(host.indexOf("    fun resume()"), host.indexOf("    fun pause()"))
        assertTrue(resume.contains("prepareCatalog(pkg)"))
        assertTrue(resume.contains("requestRoot()"))
        assertFalse(resume.contains("delay("))
        assertTrue(host.contains("definitionGeneration !== expectedGeneration"))
    }

    @Test fun nativeSessionDisablesAllLegacyScanAndDispatchEntrypoints() {
        val source = File("src/main/java/com/sheepskip/app/engine/RuleEngine.kt").readText()
        for (entry in listOf("private fun requestScan(", "private fun run(", "fun onWindowStateChanged(",
                "fun onContentChanged(", "fun onWindowsChanged(", "private fun execute(", "private fun doAction(")) {
            val start = source.indexOf(entry)
            assertTrue(entry, start >= 0)
            val end = source.indexOf("\n    }", start)
            assertTrue(entry, source.substring(start, end).contains("if (GkdExecutionHost.READY_FOR_DEVICE) return"))
        }
        assertTrue(source.contains("GkdServiceEventQueue<NativeServiceEvent>(64"))
        val service = File("src/main/java/com/sheepskip/app/SkipService.kt").readText()
        val nativeEntry = service.substring(service.indexOf("if (com.sheepskip.app.engine.GkdExecutionHost.READY_FOR_DEVICE"),
            service.indexOf("        when (event.eventType)", service.indexOf("if (com.sheepskip.app.engine.GkdExecutionHost.READY_FOR_DEVICE")))
        assertTrue(nativeEntry.contains("e.enqueueNativeEvent(event, callbackId)"))
        assertFalse(nativeEntry.contains("e.post"))
    }

    @Test fun paymentGuardIsWiredAtAllActualPlatformDispatchBoundaries() {
        val actions = File("src/main/java/li/gkd/app/matching/action/ActionPerformer.kt").readText()
        for (label in listOf("performAction:CLICK", "performAction:LONG_CLICK")) {
            val end = actions.indexOf(label)
            assertTrue(label, end >= 0 && actions.substring((end - 120).coerceAtLeast(0), end).contains("checkGkdActionGuard()"))
        }
        val gesture = File("src/main/java/li/gkd/app/matching/action/A11yGestures.kt").readText()
        assertTrue(gesture.indexOf("checkGkdActionGuard()") < gesture.indexOf("val finished ="))
        val back = File("src/main/java/li/gkd/app/matching/action/AndroidGlobalActions.kt").readText()
        assertTrue(back.indexOf("checkGkdActionGuard()") < back.indexOf("?.performGlobalAction"))
    }

    @Test fun paymentGuardRechecksEveryPhysicalOperationWithoutImeBlanketGate() = runBlocking {
        var allowed = true
        var dispatched = 0
        withContext(GkdActionGuard { allowed }) {
            checkGkdActionGuard(); dispatched++ // node click
            allowed = false // payment became protected before fallback gesture
            try { checkGkdActionGuard(); dispatched++; fail("Gesture must not dispatch") }
            catch (_: CancellationException) { }
        }
        assertEquals(1, dispatched)
    }
}
