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
        result: Boolean = true, optIn: Boolean = true, incompleteMenu: Boolean = false,
        current: Boolean = true, forced: Boolean = false, followUpProps: String = "",
        seedMenu: Boolean = false): List<Int> = runBlocking {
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
        val queryScopes = arrayListOf<Int>()
        val counts = snapshot.currentRules.associateWith { (it.executionIdentity as RuleExecutionState).actionCount.value }
        val nodes = object : RuleQueryNodes<Int> {
            override suspend fun root(): Int? = if (rootAvailable) 1 else null
            override fun appId(node: Int) = if (node == 1) rootPackage else "com.tencent.mm"
            override suspend fun refresh(node: Int) = node
            override suspend fun match(rule: ResolvedRule, node: Int): Int? {
                queryScopes.add(node)
                if (incompleteMenu && rule.key == menuKey)
                    throw MatchQueryIncomplete(MatchQueryIncompleteReason.ChildUnavailable)
                return when (rule.key) {
                    0 -> if (node == 1 && menuKey == 25) null else 2
                    menuKey -> if (node == 1) 3 else null // Menu is a sibling of the event subtree.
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
            isWindowFlowRule = { rule -> optIn && graph.identities[rule]?.let {
                InAppAdActionSafety.flow(it) == InAppAdActionSafety.Flow.ARTICLE
            } == true })
        if (optIn && menuKey != null && previousKey != null && actions.firstOrNull() != 0)
            assertTrue(queryScopes.all { it == 1 })
        for ((rule, count) in counts) {
            assertEquals(count + if (result) actions.count { it == rule.key } else 0,                 (rule.executionIdentity as RuleExecutionState).actionCount.value)
        }
        actions
    }

    private fun wechatWindowFlow(packet: Boolean, seeded: Boolean = true,
        menuPresent: Boolean = true, actionResult: Boolean = true, actionDelay: Long = 0,
        failure: RuntimeException? = null, rootAvailable: Boolean = true, current: Boolean = true,
        forced: Boolean = false, optIn: Boolean = true): Triple<List<Pair<Int,Int>>,List<Int>,List<RuleDelayKind>> = runBlocking {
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
            forced=forced,isWindowFlowRule={rule -> optIn && graph.identities[rule]?.let(::usesWindowFollowUps) == true})
        assertEquals(before,snapshot.currentRules.map { it.parameters })
        Triple(queries,actions,scheduled)
    }

    @Test fun momentsAndPacketMenusRunBeforeUnrelatedQueriesAndStopAfterOneAction() {
        for (packet in listOf(false,true)) {
            val menu=if (packet) 2 else 25
            val entry=if (packet) 1 else 0
            val baseline=wechatWindowFlow(packet,optIn=false)
            assertEquals(listOf(99 to 2,entry to 2,menu to 2),baseline.first)
            assertEquals(listOf(entry),baseline.second)
            val result=wechatWindowFlow(packet)
            assertEquals(listOf(menu to 1),result.first)
            assertEquals(listOf(menu),result.second)
            assertTrue(result.third.isEmpty())
            val failed=wechatWindowFlow(packet,actionResult=false)
            assertEquals(listOf(menu to 1),failed.first)
            assertEquals(listOf(menu),failed.second) // A failed submission still owns this cycle.
        }
        val host=File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        assertTrue(host.contains("isWindowFlowRule = { rule -> catalog.identities[rule]?.let(::usesWindowFollowUps) == true }"))
    }

    @Test fun momentsAndPacketMenusPreservePrerequisitesAndEntryFallback() {
        for (packet in listOf(false,true)) {
            val entry=if (packet) 1 else 0
            val menu=if (packet) 2 else 25
            val unseeded=wechatWindowFlow(packet,seeded=false)
            assertEquals(listOf(99 to 2,entry to 2),unseeded.first)
            assertEquals(listOf(entry),unseeded.second)
            val absent=wechatWindowFlow(packet,menuPresent=false)
            assertEquals(listOf(menu to 1,99 to 2,entry to 2),absent.first)
            assertEquals(listOf(entry),absent.second)
            assertTrue(wechatWindowFlow(packet,forced=true).first.isEmpty())
        }
    }

    @Test fun momentsAndPacketMenuIncompleteDelayAndInvalidWindowsNeverFallThrough() {
        for (packet in listOf(false,true)) {
            val menu=if (packet) 2 else 25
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

    @Test fun articlePositiveSearchCanUseEventSubtreeWithoutDroppingRootFallback() = runBlocking {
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
                { true },{ _,_,_ -> },{},{ rule,_,_ -> rule.trigger() },isWindowFlowRule={ true })
            return scopes to actions
        }
        assertEquals(listOf(2) to listOf(3),run(true))
        assertEquals(listOf(2,1) to listOf(3),run(false))
    }

    private fun articleEntryRule(selector: String = WechatArticleMatchAdaptation.ORIGINAL,
        subscriptionId: Long = 667L, group: Int = 35, key: Int = 0,
        source: String = "gkd"): Pair<Rule, ResolvedRule> {
        val loaded = GkdNativeLoader.load("""{id:$subscriptionId,name:'article',version:669,apps:[{id:'com.tencent.mm',groups:[
            {key:$group,name:'分段广告-公众号文章内广告',rules:[{key:$key,matches:${JsonPrimitive(selector)},
                excludeMatches:'[text="不感兴趣" || text="与我无关" || text="感谢你的反馈"][visibleToUser=true]'}]}]}]}""", source)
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
        val override = WechatArticleMatchAdaptation.forRule(model,rule)
        fun query(at: com.sheepskip.app.ai.AiSnapshotNode, selector: li.gkd.selector.Selector) =
            querySingleSelector(at,selector,{root},adapter,rule.matchOptions,true)
        if (mode == "normal") return matchRuleSelectors(rule,root,{root},::query,
            rootExclusions=true,selectorOverride=override)?.id
        val diagnostics=MatchDiagnostics()
        val session=diagnostics.start(MatchTimingPolicy(),detailed=true,recordQueries=true,recordSystem=true)
        if (mode == "explained") return li.gkd.app.matching.diagnostics.matchRuleSelectorsExplained(
            rule,root,{root},::query,li.gkd.app.matching.diagnostics.RuleSelectorDiagnostics(
                diagnostics,session.id,1,rule.matchIdentity()),rootExclusions=true,selectorOverride=override)?.id
        return li.gkd.app.matching.diagnostics.recordRuleQuery(rule,root,{root},adapter,diagnostics,
            session,1,true,rootExclusions=true,selectorOverride=override).also {
                val plan=diagnostics.export(session.id).queryRecordings.single().plan
                assertEquals(WechatArticleMatchAdaptation.REASON,plan.selectorAdaptation)
                assertEquals(rule.matches.map { it.toString() },plan.sourceMatches)
                assertEquals(listOf(checkNotNull(SelectorCache.compile(WechatArticleMatchAdaptation.STRUCTURAL)).toString()),plan.matches)
                assertFalse(plan.fastQuery)
            }?.id
    }

    @Test fun articleEntryStructuralAdaptationMatchesAtAndBeyondFormerPixelBoundaryInAllModes() {
        val (model,rule)=articleEntryRule()
        val original=rule.parameters
        for (mode in listOf("normal","explained","recorded"))
            for (bottom in listOf(615,1999,2000,2010,4000))
                assertEquals("$mode bottom=$bottom",1,queryArticleEntry(model,rule,bottom,mode))
        assertEquals(original,rule.parameters)
        assertEquals(listOf(WechatArticleMatchAdaptation.ORIGINAL),rule.parameters.matches)
    }

    @Test fun articleEntryStructuralAdaptationRetainsTextVisibilityParentAndRootVetoes() {
        val (model,rule)=articleEntryRule()
        for (mode in listOf("normal","explained","recorded")) {
            assertNull(queryArticleEntry(model,rule,2010,mode,visible=false))
            assertNull(queryArticleEntry(model,rule,2010,mode,text="广告投放说明"))
            assertNull(queryArticleEntry(model,rule,2010,mode,childCount=5))
            assertNull(queryArticleEntry(model,rule,2010,mode,parentName="android.widget.TextView"))
            for (veto in listOf("不感兴趣","与我无关","感谢你的反馈"))
                assertNull(queryArticleEntry(model,rule,2010,mode,veto=veto))
        }
    }

    @Test fun articleEntryStructuralAdaptationPropagatesIncompleteCancellationAndKeepsRootExclusions() {
        val (model,rule)=articleEntryRule()
        val page=articleEntrySnapshot(2010,veto="不感兴趣")
        val root=page.nodes[0]
        val local=page.nodes[1]
        val override=checkNotNull(WechatArticleMatchAdaptation.forRule(model,rule))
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
        assertTrue(source.contains("val selectorOverride = model?.let { WechatArticleMatchAdaptation.forRule(it, rule) }"))
        assertTrue(source.contains("selectorOverride = selectorOverride)"))
        val context=File("src/main/java/li/gkd/app/matching/query/A11yQueryContext.kt").readText()
        assertEquals(3,Regex("selectorOverride = selectorOverride").findAll(context).count())
    }

    @Test fun articleEntryStructuralAdaptationNeverTouchesOtherSourcesDefinitionsOrUserRules() {
        val (model,rule)=articleEntryRule()
        assertNotNull(WechatArticleMatchAdaptation.forRule(model,rule))
        for (other in listOf(model.copy(source=RuleSource.USER),model.copy(source=RuleSource.LEARNED),
            model.copy(nativeSourceKey="aux:seed-667"),model.copy(nativeSubscriptionId=1L),
            model.copy(groupKey=36),model.copy(key=20),model.copy(pkg="other.app")))
            assertNull(WechatArticleMatchAdaptation.forRule(other,rule))
        for ((m,r) in listOf(articleEntryRule(subscriptionId=1),articleEntryRule(group=36),
            articleEntryRule(key=20),articleEntryRule(selector="[text=\"广告\"]"),
            articleEntryRule(selector=WechatArticleMatchAdaptation.STRUCTURAL)))
            assertNull(WechatArticleMatchAdaptation.forRule(m,r))
        val native=File("src/main/assets/gkd.json5").readText()
        assertTrue(native.contains("bottom<2000")) // Never rewrite original source assets.
    }

    private class ExclusionNode(val text: String? = null, val desc: String? = null,
        val visible: Boolean = true) {
        var parent: ExclusionNode? = null
        val children = arrayListOf<ExclusionNode>()
        fun add(node: ExclusionNode): ExclusionNode { node.parent = this; children.add(node); return node }
    }
    private class ExclusionAdapter : li.gkd.selector.NodeAdapter<ExclusionNode>() {
        var childReads = 0
        var indexCalls = 0
        val indexTerms = arrayListOf<String>()
        val indexScopes = arrayListOf<ExclusionNode>()
        var indexed = emptyList<ExclusionNode>()
        var indexFailure: RuntimeException? = null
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
        override fun getFastQueryDescendants(node: ExclusionNode, queries: List<li.gkd.selector.FastQuery>) = sequence {
            indexCalls++
            indexScopes.add(node)
            val emitted = hashSetOf<ExclusionNode>()
            for (query in queries) {
                indexTerms.add(query.value)
                indexFailure?.let { throw it }
                for (candidate in indexed) {
                    if ((candidate.text.orEmpty().contains(query.value,true) ||
                            candidate.desc.orEmpty().contains(query.value,true)) && emitted.add(candidate)) yield(candidate)
                }
            }
        }
    }
    @Test fun articleRootVetoRejectsBeforePositiveTraversalInRecordedQueries() {
        val rule = catalog("""{matches:'[text="ad"]',excludeMatches:'[text="不感兴趣"][visibleToUser=true]'}""", emptyList())
            .summary("app.test").appIdToRules.getValue("app.test").single()
        val root = ExclusionNode()
        repeat(200) { root.add(ExclusionNode("body")) }
        val menu = root.add(ExclusionNode("不感兴趣"))
        val adapter = ExclusionAdapter().apply { indexed = listOf(menu) }
        val diagnostics = MatchDiagnostics()
        val session = diagnostics.start(MatchTimingPolicy(), detailed = true, recordQueries = true, recordSystem = true)
        assertNull(li.gkd.app.matching.diagnostics.recordRuleQuery(rule, root, { root }, adapter,
            diagnostics, session, 1, true, rootExclusions = true, precheckRootTextExclusions = true))
        assertEquals("a verified root veto must not enumerate the positive scope", 0, adapter.childReads)
        assertEquals(listOf("不感兴趣"), adapter.indexTerms)
        assertTrue(diagnostics.export(session.id).queryRecordings.single().plan.precheckRootTextExclusions)
    }

    private fun matchRootVeto(rule: ResolvedRule, source: ExclusionNode, root: ExclusionNode,
        adapter: ExclusionAdapter, mode: String, enabled: Boolean = true, rootExclusions: Boolean = true): ExclusionNode? {
        fun query(at: ExclusionNode, selector: li.gkd.selector.Selector) =
            querySingleSelector(at, selector, { root }, adapter, rule.matchOptions, true)
        fun excluded(at: ExclusionNode, selector: li.gkd.selector.Selector) =
            querySingleSelector(at, selector, { root }, adapter, rule.matchOptions, true, existenceOnly = true)
        val candidates: ((ExclusionNode, li.gkd.selector.Selector) -> ExclusionNode?)? =
            if (!enabled) null else { at, selector -> queryTextExclusionCandidate(at, selector, adapter, rule.matchOptions) }
        if (mode == "normal") return matchRuleSelectors(rule, source, { root }, ::query,
            rootExclusions = rootExclusions, exclusionQuery = ::excluded, exclusionCandidateQuery = candidates)
        val diagnostics = MatchDiagnostics()
        val session = diagnostics.start(MatchTimingPolicy(), detailed = true, recordQueries = true, recordSystem = true)
        if (mode == "explained") return li.gkd.app.matching.diagnostics.matchRuleSelectorsExplained(
            rule, source, { root }, ::query, li.gkd.app.matching.diagnostics.RuleSelectorDiagnostics(
                diagnostics, session.id, 1, rule.matchIdentity()), rootExclusions = rootExclusions,
            exclusionQuery = ::excluded, exclusionCandidateQuery = candidates)
        return li.gkd.app.matching.diagnostics.recordRuleQuery(rule, source, { root }, adapter,
            diagnostics, session, 1, true, rootExclusions = rootExclusions, precheckRootTextExclusions = enabled).also {
                val plan = diagnostics.export(session.id).queryRecordings.single().plan
                assertEquals(enabled && rootExclusions && !rule.matchOptions.fastQuery, plan.precheckRootTextExclusions)
            }
    }

    @Test fun rootVetoPrecheckSkipsPositiveReadsInEveryModeAndBothExclusionGroups() {
        for (group in listOf("excludeMatches", "excludeAllMatches")) {
            val rule = catalog("""{matches:'[text="ad"]',$group:'[text="不感兴趣" || text="与我无关"][visibleToUser=true]'}""", emptyList())
                .summary("app.test").appIdToRules.getValue("app.test").single()
            val root = ExclusionNode()
            val source = root.add(ExclusionNode())
            repeat(200) { source.add(ExclusionNode("body")) }
            val menu = root.add(ExclusionNode("不感兴趣"))
            for (mode in listOf("normal", "explained", "recorded")) {
                val original = ExclusionAdapter().apply { indexed = listOf(menu) }
                assertNull(matchRootVeto(rule, source, root, original, mode, enabled = false))
                assertEquals(200, original.childReads)
                val optimized = ExclusionAdapter().apply { indexed = listOf(menu, menu) }
                assertNull(matchRootVeto(rule, source, root, optimized, mode))
                assertEquals(0, optimized.childReads)
                assertEquals(listOf("不感兴趣"), optimized.indexTerms) // Stops before the second term.
                assertSame(root, optimized.indexScopes.single())
            }
        }
    }

    @Test fun rootVetoCandidateMissKeepsNativeFirstTargetAndCompleteRootExclusions() {
        val rule = catalog("""{matches:'[text="ad"]',excludeMatches:'View[text="不感兴趣"][visibleToUser=true]'}""", emptyList())
            .summary("app.test").appIdToRules.getValue("app.test").single()
        val root = ExclusionNode()
        val first = root.add(ExclusionNode("ad"))
        val second = root.add(ExclusionNode("ad"))
        val falseCandidates = listOf(root.add(ExclusionNode(desc = "不感兴趣")),
            root.add(ExclusionNode("不感兴趣的正文")), root.add(ExclusionNode("不感兴趣", visible = false)))
        for (mode in listOf("normal", "explained", "recorded")) {
            for (indexed in listOf(emptyList(), falseCandidates, listOf(second) + falseCandidates)) {
                val original = ExclusionAdapter().apply { this.indexed = indexed }
                assertSame(first, matchRootVeto(rule, root, root, original, mode, enabled = false))
                val optimized = ExclusionAdapter().apply { this.indexed = indexed }
                assertSame(first, matchRootVeto(rule, root, root, optimized, mode))
                assertEquals(original.childReads, optimized.childReads)
                assertEquals(10, optimized.childReads) // Complete positive and negative traversals.
                assertEquals(listOf("不感兴趣", "不感兴趣"), optimized.indexTerms)
            }
            val unindexedMenu = root.add(ExclusionNode("不感兴趣"))
            val missing = ExclusionAdapter() // Empty platform candidates cannot prove the veto absent.
            assertNull(matchRootVeto(rule, root, root, missing, mode))
            assertTrue(missing.childReads > 0)
            root.children.remove(unindexedMenu)
        }
    }

    @Test fun rootVetoPrecheckNeverSuppressesIncompleteOrCancelledReads() {
        val rule = catalog("""{matches:'[text="ad"]',excludeMatches:'[text="不感兴趣"]'}""", emptyList())
            .summary("app.test").appIdToRules.getValue("app.test").single()
        val root = ExclusionNode().apply { add(ExclusionNode("ad")) }
        for (mode in listOf("normal", "explained", "recorded")) {
            for (error in listOf(CancellationException("cancel"),
                MatchNodeReadUnavailable(MatchNodeReadFailure.Timeout),
                MatchQueryIncomplete(MatchQueryIncompleteReason.ChildUnavailable),
                MatchQueryIncomplete(MatchQueryIncompleteReason.DescendantLimit))) {
                val adapter = ExclusionAdapter().apply { indexFailure = error }
                assertSame(error, assertThrows(error.javaClass) { matchRootVeto(rule, root, root, adapter, mode) })
                assertEquals(0, adapter.childReads)
            }
            val incomplete = ExclusionAdapter().apply { failChild = true }
            assertThrows(MatchQueryIncomplete::class.java) { matchRootVeto(rule, root, root, incomplete, mode) }
            assertEquals(listOf("不感兴趣"), incomplete.indexTerms)
        }
    }

    @Test fun rootVetoPrecheckIsOptInRootScopedAndRejectsUnsupportedSelectors() {
        for (mode in listOf("normal", "explained", "recorded")) {
            val root = ExclusionNode()
            val source = root.add(ExclusionNode("ad"))
            val menu = root.add(ExclusionNode("不感兴趣"))
            val rule = catalog("""{matches:'[text="ad"]',excludeMatches:'[text="不感兴趣"]'}""", emptyList())
                .summary("app.test").appIdToRules.getValue("app.test").single()
            val local = ExclusionAdapter()
            assertSame(source, matchRootVeto(rule, source, root, local, mode, rootExclusions = false))
            assertTrue(local.indexScopes.isEmpty()) // Native local path does not opt into candidate queries.
            val disabled = ExclusionAdapter().apply { indexed = listOf(menu) }
            assertNull(matchRootVeto(rule, root, root, disabled, mode, enabled = false))
            assertTrue(disabled.childReads > 0)
            for (selector in listOf("""[desc="不感兴趣"]""", """[text*="不感兴趣"]""",
                """[text="不感兴趣"] < View""", """!([text="不感兴趣"])""")) {
                val unsupported = catalog("""{matches:'[text="ad"]',excludeMatches:${JsonPrimitive(selector)}}""", emptyList())
                    .summary("app.test").appIdToRules.getValue("app.test").single()
                val adapter = ExclusionAdapter().apply { indexed = listOf(menu) }
                matchRootVeto(unsupported, root, root, adapter, mode)
                assertTrue(adapter.indexTerms.isEmpty())
                assertTrue(adapter.childReads > 0)
            }
        }
    }

    @Test fun rootVetoPrecheckDoesNotRetainEvidenceAcrossQueries() {
        val rule = catalog("""{matches:'[text="ad"]',excludeMatches:'[text="不感兴趣"]'}""", emptyList())
            .summary("app.test").appIdToRules.getValue("app.test").single()
        for (mode in listOf("normal", "explained", "recorded")) {
            val root = ExclusionNode()
            val ad = root.add(ExclusionNode("ad"))
            val menu = root.add(ExclusionNode("不感兴趣"))
            val adapter = ExclusionAdapter().apply { indexed = listOf(menu) }
            assertNull(matchRootVeto(rule, root, root, adapter, mode))
            root.children.remove(menu)
            adapter.indexed = emptyList()
            assertSame(ad, matchRootVeto(rule, root, root, adapter, mode))
            root.add(menu) // A previous candidate miss must not hide the newly visible veto.
            assertNull(matchRootVeto(rule, root, root, adapter, mode))
        }
    }

    @Test fun rootVetoPrecheckKeepsFastQueriesOnTheirOriginalPath() {
        val rule = catalog("""{fastQuery:true,matches:'[text="ad"]',excludeMatches:'[text="不感兴趣"]'}""", emptyList())
            .summary("app.test").appIdToRules.getValue("app.test").single()
        val root = ExclusionNode()
        val ad = root.add(ExclusionNode("ad"))
        val menu = root.add(ExclusionNode("不感兴趣"))
        for (mode in listOf("normal", "explained", "recorded")) {
            val original = ExclusionAdapter().apply { indexed = listOf(ad, menu) }
            assertNull(matchRootVeto(rule, root, root, original, mode, enabled = false))
            val optimized = ExclusionAdapter().apply { indexed = listOf(ad, menu) }
            assertNull(matchRootVeto(rule, root, root, optimized, mode))
            assertEquals(original.indexTerms, optimized.indexTerms)
            assertEquals("ad", optimized.indexTerms.first())
            assertEquals(original.childReads, optimized.childReads)
        }
    }

    @Test fun rootVetoCandidateMissIsRecordedAsNoVetoNotAsCompleteAbsence() {
        val rule = catalog("""{matches:'[text="ad"]',excludeMatches:'[text="不感兴趣"]'}""", emptyList())
            .summary("app.test").appIdToRules.getValue("app.test").single()
        val root = ExclusionNode().apply { add(ExclusionNode("ad")); add(ExclusionNode("不感兴趣")) }
        val adapter = ExclusionAdapter()
        val diagnostics = MatchDiagnostics()
        val session = diagnostics.start(MatchTimingPolicy(), detailed = true, recordQueries = true, recordSystem = true)
        assertNull(li.gkd.app.matching.diagnostics.recordRuleQuery(rule, root, { root }, adapter,
            diagnostics, session, 1, true, rootExclusions = true, precheckRootTextExclusions = true))
        val capture = diagnostics.export(session.id)
        val reasons = (capture.events + capture.keyEvents).map { it.reason }
        assertTrue(reasons.contains("excludeMatchesCandidates[0]:no_veto"))
        assertTrue(reasons.contains("matches[0]:hit"))
        assertTrue(reasons.contains("excludeMatches[0]:hit"))
        assertFalse(reasons.contains("excludeMatchesCandidates[0]:miss"))
        assertTrue(adapter.childReads > 0)
    }

    @Test fun rootVetoCandidateChecksRootItselfAndRejectsWrongClassWithoutTraversal() {
        val root = ExclusionNode("不感兴趣")
        val adapter = ExclusionAdapter()
        val options = li.gkd.selector.MatchOptions()
        assertSame(root, queryTextExclusionCandidate(root, exclusionSelector("""[text="不感兴趣"]"""), adapter, options))
        assertEquals(0, adapter.indexCalls)
        val body = ExclusionNode()
        val wrongClass = body.add(ExclusionNode("不感兴趣"))
        val falseCandidate = ExclusionAdapter().apply { indexed = listOf(wrongClass, wrongClass) }
        assertNull(queryTextExclusionCandidate(body, exclusionSelector("""TextView[text="不感兴趣"]"""), falseCandidate, options))
        assertEquals(0, falseCandidate.childReads)
        assertEquals(listOf("不感兴趣"), falseCandidate.indexTerms)
    }

    @Test fun rootVetoCandidateStrategyIsWiredWithoutChangingNativeQueriesOrSourceAssets() {
        val host = File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        assertTrue(host.contains("precheckRootTextExclusions = selectorOverride != null"))
        assertTrue(host.contains("val selectorOverride = model?.let { WechatArticleMatchAdaptation.forRule(it, rule) }"))
        assertFalse(host.contains("precheckRootTextExclusions = article"))
        val context = File("src/main/java/li/gkd/app/matching/query/A11yQueryContext.kt").readText()
        assertTrue(context.contains("precheckRootTextExclusions: Boolean = false"))
        assertEquals(2, Regex(Regex.escape("exclusionCandidateQuery = if (!precheckRootTextExclusions)")).findAll(context).count())
        assertTrue(context.contains("precheckRootTextExclusions = precheckRootTextExclusions"))
        val matcher = File("src/main/java/li/gkd/app/matching/query/RuleSelectorMatcher.kt").readText()
        assertTrue(matcher.contains("precheckExclusions = rootExclusions && !rule.matchOptions.fastQuery && exclusionCandidateQuery != null"))
        assertTrue(matcher.contains("else \"no_veto\""))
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
        assertEquals(603,adapter.childReads) // original eager positive scan plus two complete exclusion scans
        adapter.childReads=0
        assertSame(ad,matchRuleSelectors(rule,root,{root},::query,batchTextExclusions=true))
        assertEquals(402,adapter.childReads) // same positive pass; exclusions now share one complete scan
        adapter.childReads=0
        val diagnostics=MatchDiagnostics()
        val session=diagnostics.start(MatchTimingPolicy(),detailed=true,recordQueries=true,recordSystem=true)
        assertSame(ad,li.gkd.app.matching.diagnostics.recordRuleQuery(rule,root,{root},adapter,
            diagnostics,session,1,true,batchTextExclusions=true))
        assertEquals(402,adapter.childReads)
        val plan=diagnostics.export(session.id).queryRecordings.single().plan
        assertTrue(plan.batchTextExclusions)
        assertEquals(1,plan.excludeMatches.size)
        assertEquals(2,rule.excludeMatches.size) // source subscription remains untouched
        // Product opt-in must reach the real normal and recording query paths.
        val source=File("src/main/java/li/gkd/app/matching/query/A11yQueryContext.kt").readText()
        assertTrue(source.contains("batchTextExclusions = batchTextExclusions"))
    }

    private fun matchArticleExclusions(rule: ResolvedRule, scope: ExclusionNode, root: ExclusionNode,
        adapter: ExclusionAdapter, mode: String, enabled: Boolean = true): ExclusionNode? {
        fun query(at: ExclusionNode, selector: li.gkd.selector.Selector) =
            querySingleSelector(at,selector,{root},adapter,rule.matchOptions,true)
        fun excluded(at: ExclusionNode, selector: li.gkd.selector.Selector) =
            querySingleSelector(at,selector,{root},adapter,rule.matchOptions,true,existenceOnly=true)
        if (mode == "normal") return matchRuleSelectors(rule,scope,{root},::query,
            exclusionQuery=::excluded,batchTextExclusions=enabled)
        val diagnostics=MatchDiagnostics()
        val session=diagnostics.start(MatchTimingPolicy(),detailed=true,recordQueries=true,recordSystem=true)
        if (mode == "explained") return li.gkd.app.matching.diagnostics.matchRuleSelectorsExplained(
            rule,scope,{root},::query,li.gkd.app.matching.diagnostics.RuleSelectorDiagnostics(
                diagnostics,session.id,1,rule.matchIdentity()),
            exclusionQuery=::excluded,batchTextExclusions=enabled)
        return li.gkd.app.matching.diagnostics.recordRuleQuery(rule,scope,{root},adapter,
            diagnostics,session,1,true,batchTextExclusions=enabled).also {
            val plan=diagnostics.export(session.id).queryRecordings.single().plan
            assertFalse(plan.rootExclusions)
            assertEquals(enabled && !rule.matchOptions.fastQuery,plan.exclusionTextCandidates)
        }
    }

    @Test fun articleBatchedExclusionCandidatesAvoidSiblingReadsInAllQueryModes() {
        for (group in listOf("excludeMatches","excludeAllMatches")) {
            val rule=catalog("""{matches:'[text="ad"]',$group:['[text="感谢你的反馈"][visibleToUser=true]','[text="关闭此广告"][visibleToUser=true]']}""",emptyList())
                .summary("app.test").appIdToRules.getValue("app.test").single()
            val root=ExclusionNode()
            val source=root.add(ExclusionNode("ad"))
            repeat(200) { source.add(ExclusionNode("正文")) }
            val menu=source.add(ExclusionNode("关闭此广告"))
            for (mode in listOf("normal","explained","recorded")) {
                val old=ExclusionAdapter().apply { indexed=listOf(menu) }
                assertNull(matchArticleExclusions(rule,source,root,old,mode,enabled=false))
                assertEquals(402,old.childReads) // Two independent exclusion traversals.
                assertEquals(0,old.indexCalls)
                val optimized=ExclusionAdapter().apply { indexed=listOf(menu) }
                assertNull(matchArticleExclusions(rule,source,root,optimized,mode))
                assertEquals("verified veto skips sibling enumeration: $mode",0,optimized.childReads)
                assertEquals(listOf("感谢你的反馈","关闭此广告"),optimized.indexTerms)
            }
        }
    }

    @Test fun articleBatchedExclusionCandidateMissKeepsCompleteTraversalAndFirstTarget() {
        val rule=catalog("""{matches:'[text="ad"]',excludeMatches:['[text="one"][visibleToUser=true]','[text="two"][visibleToUser=true]']}""",emptyList())
            .summary("app.test").appIdToRules.getValue("app.test").single()
        val root=ExclusionNode()
        val first=root.add(ExclusionNode("ad"))
        val second=root.add(ExclusionNode("ad"))
        val falseCandidates=listOf(root.add(ExclusionNode(desc="one")),
            root.add(ExclusionNode("two body")),root.add(ExclusionNode("one",visible=false)))
        for (mode in listOf("normal","explained","recorded")) {
            for (candidates in listOf(emptyList(),falseCandidates,listOf(second)+falseCandidates)) {
                val adapter=ExclusionAdapter().apply { indexed=candidates }
                assertSame(first,matchArticleExclusions(rule,root,root,adapter,mode))
                assertEquals(10,adapter.childReads) // Same eager positive pass and complete veto pass.
                assertEquals(listOf("one","two"),adapter.indexTerms)
            }
        }
    }

    @Test fun articleBatchedExclusionCandidatesKeepFailuresAndScope() {
        val rule=catalog("""{matches:'[text="ad"]',excludeMatches:['[text="one"]','[text="two"]']}""",emptyList())
            .summary("app.test").appIdToRules.getValue("app.test").single()
        val root=ExclusionNode()
        val source=root.add(ExclusionNode("ad")).apply { add(ExclusionNode("body")) }
        root.add(ExclusionNode("two")) // A menu outside the source scope must not widen this query.
        for (mode in listOf("normal","explained","recorded")) {
            val local=ExclusionAdapter()
            assertSame(source,matchArticleExclusions(rule,source,root,local,mode))
            assertEquals(1,local.childReads)
            assertSame(source,local.indexScopes.single())
            for (failure in listOf(CancellationException("cancel"),
                MatchNodeReadUnavailable(MatchNodeReadFailure.Timeout),
                MatchQueryIncomplete(MatchQueryIncompleteReason.ChildLimit),
                MatchQueryIncomplete(MatchQueryIncompleteReason.DescendantLimit))) {
                val adapter=ExclusionAdapter().apply { indexFailure=failure }
                assertSame(failure,assertThrows(failure.javaClass) {
                    matchArticleExclusions(rule,source,root,adapter,mode)
                })
                assertEquals(0,adapter.childReads)
            }
            val incomplete=ExclusionAdapter().apply { failChild=true }
            assertThrows(MatchQueryIncomplete::class.java) {
                matchArticleExclusions(rule,source,root,incomplete,mode)
            }
            assertEquals(1,incomplete.indexCalls)
        }
    }

    @Test fun literalOrExclusionCandidatesAreVerifiedDeduplicatedAndLazy() {
        val selector=exclusionSelector("""([text="one"][visibleToUser=true]) || (([text="one"]) || (View[text="two"][visibleToUser=true]))""")
        val root=ExclusionNode()
        repeat(200) { root.add(ExclusionNode("body")) }
        val menu=root.add(ExclusionNode("two"))
        val adapter=ExclusionAdapter().apply { indexed=listOf(menu) }
        assertSame(menu,querySingleSelector(root,selector,{root},adapter,li.gkd.selector.MatchOptions(),true,existenceOnly=true))
        assertEquals(listOf("one","two"),adapter.indexTerms)
        assertEquals(0,adapter.childReads)
        val normal=ExclusionAdapter().apply { indexed=listOf(menu) }
        assertSame(menu,querySingleSelector(root,selector,{root},normal,li.gkd.selector.MatchOptions(),true))
        assertEquals(0,normal.indexCalls) // A positive target keeps its original DFS order.
        assertEquals(201,normal.childReads)
    }

    @Test fun literalOrExclusionCandidatesStillValidateNodeClassAndVisibility() {
        val root=ExclusionNode()
        val wrongClass=root.add(ExclusionNode("two"))
        val hidden=root.add(ExclusionNode("one",visible=false))
        val selector=exclusionSelector("""([text="one"][visibleToUser=true]) || (TextView[text="two"][visibleToUser=true])""")
        val adapter=ExclusionAdapter().apply { indexed=listOf(wrongClass,hidden) }
        assertNull(querySingleSelector(root,selector,{root},adapter,li.gkd.selector.MatchOptions(),true,existenceOnly=true))
        assertEquals(listOf("one","two"),adapter.indexTerms)
        assertEquals(2,adapter.childReads)
    }

    @Test fun literalOrExclusionCandidatesRejectEveryUnsupportedBranch() {
        val root=ExclusionNode().apply { add(ExclusionNode("body")) }
        for (branch in listOf("[desc=\"two\"]","[text*=\"two\"]",
            "[text=\"two\"][parent.text=null]","[text=\"two\"] < View",
            "!([text=\"two\"])","([text=\"two\"]) && ([text=\"one\"])")) {
            val adapter=ExclusionAdapter()
            querySingleSelector(root,exclusionSelector("([text=\"one\"]) || ($branch)"),{root},
                adapter,li.gkd.selector.MatchOptions(),true,existenceOnly=true)
            assertEquals("all branches must be safe: $branch",0,adapter.indexCalls)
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

    @Test fun existenceOnlyExclusionIndexFindsVerifiedMenuWithoutReadingItsSiblingTree() {
        val root = ExclusionNode()
        repeat(1000) { root.add(ExclusionNode("正文$it")) }
        val menu = root.add(ExclusionNode("不感兴趣"))
        val selector = exclusionSelector()
        val adapter = ExclusionAdapter().apply { indexed = listOf(menu) }
        val options = li.gkd.selector.MatchOptions(fastQuery=false)
        assertSame(menu, querySingleSelector(root,selector,{ root },adapter,options,true))
        assertTrue("native/default query retains its traversal", adapter.childReads >= 1001)
        assertEquals(0,adapter.indexCalls)
        adapter.childReads = 0
        assertSame(menu, querySingleSelector(root,selector,{ root },adapter,options,true,existenceOnly=true))
        assertEquals("only a verified positive index hit may skip traversal",0,adapter.childReads)
        assertEquals(1,adapter.indexCalls)
        assertEquals("a positive first word never queries later words",listOf("不感兴趣"),adapter.indexTerms)
    }
    @Test fun existenceOnlyExclusionIndexMissAndFalseCandidatesStillUseCompleteTraversal() {
        val root = ExclusionNode()
        val description = root.add(ExclusionNode(desc="不感兴趣"))
        val substring = root.add(ExclusionNode("不感兴趣的正文"))
        val hidden = root.add(ExclusionNode("不感兴趣",visible=false))
        val menu = root.add(ExclusionNode("不感兴趣"))
        val options = li.gkd.selector.MatchOptions()
        for (candidates in listOf(emptyList(),listOf(description,substring,hidden))) {
            val adapter = ExclusionAdapter().apply { indexed=candidates }
            assertSame(menu,querySingleSelector(root,exclusionSelector(),{ root },adapter,options,true,existenceOnly=true))
            assertTrue("index absence/false positives cannot establish absence",adapter.childReads >= 4)
            assertEquals(1,adapter.indexCalls)
            assertEquals(listOf("不感兴趣","与我无关","感谢你的反馈"),adapter.indexTerms)
        }
        root.children.remove(menu)
        val absent = ExclusionAdapter()
        assertNull(querySingleSelector(root,exclusionSelector(),{ root },absent,options,true,existenceOnly=true))
        assertTrue(absent.childReads >= 3)
    }
    @Test fun existenceOnlyExclusionLiteralTermsAreLazyAndRespectLocalVisibilityFilters() {
        val words = listOf("不感兴趣","与我无关","感谢你的反馈")
        for ((index,word) in words.withIndex()) {
            val root = ExclusionNode()
            val menu = root.add(ExclusionNode(word))
            for (source in listOf(
                "[text=\"$word\"]", "[visibleToUser=true][text=\"$word\"]",
                "View[text=\"不感兴趣\" || text=\"与我无关\" || text=\"感谢你的反馈\"][visibleToUser=true]")) {
                val adapter = ExclusionAdapter().apply { indexed=listOf(menu) }
                assertSame(menu,querySingleSelector(root,exclusionSelector(source),{ root },adapter,
                    li.gkd.selector.MatchOptions(),true,existenceOnly=true))
                assertEquals(0,adapter.childReads)
                assertEquals(if (source.startsWith("View")) words.take(index+1) else listOf(word),adapter.indexTerms)
            }
        }
    }
    @Test fun existenceOnlyExclusionIndexDoesNotAccelerateNonlocalOrNonliteralSelectors() {
        val root = ExclusionNode()
        root.add(ExclusionNode("不感兴趣"))
        val unsupported = listOf(
            "[text^=\"不感\"]", "[text*=\"感兴趣\"]", "[text$=\"兴趣\"]", "[text~=\".*兴趣\"]",
            "[text!=\"其他\"]", "[text=null]", "[text=\"\"]", "[desc=\"不感兴趣\"]",
            "[text=\"不感兴趣\"] < [childCount=1]", "([text=\"不感兴趣\"]) || ([desc=\"其他\"])",
            "!([text=\"不感兴趣\"])", "[text=\"不感兴趣\"][parent.text=null]",
            "[text=\"不感兴趣\"][visibleToUser=false]", "[text=\"不感兴趣\"][text.length<10]")
        for (raw in unsupported) {
            val adapter = ExclusionAdapter()
            querySingleSelector(root,exclusionSelector(raw),{ root },adapter,li.gkd.selector.MatchOptions(),true,existenceOnly=true)
            assertEquals("unsupported selector retains original traversal: $raw",0,adapter.indexCalls)
        }
    }
    @Test fun existenceOnlyExclusionNeverSwallowsCancellationTimeoutOrIncompleteReads() {
        val root = ExclusionNode().apply { add(ExclusionNode("正文")) }
        for (failure in listOf(CancellationException("cancelled"),
            MatchNodeReadUnavailable(MatchNodeReadFailure.Timeout), IllegalStateException("index failed"))) {
            val adapter = ExclusionAdapter().apply { indexFailure=failure }
            val error = assertThrows(failure.javaClass) {
                querySingleSelector(root,exclusionSelector(),{ root },adapter,li.gkd.selector.MatchOptions(),true,existenceOnly=true)
            }
            assertSame(failure,error)
            assertEquals(0,adapter.childReads)
        }
        val incomplete = ExclusionAdapter().apply { failChild=true }
        assertThrows(MatchQueryIncomplete::class.java) {
            querySingleSelector(root,exclusionSelector(),{ root },incomplete,li.gkd.selector.MatchOptions(),true,existenceOnly=true)
        }
    }
    @Test fun existenceOnlyExclusionKeepsSelfFirstAndDeduplicatesIndexCandidates() {
        val selector = exclusionSelector()
        val self = ExclusionNode("不感兴趣")
        val selfAdapter = ExclusionAdapter()
        assertSame(self,querySingleSelector(self,selector,{ self },selfAdapter,li.gkd.selector.MatchOptions(),true,existenceOnly=true))
        assertEquals(0,selfAdapter.indexCalls)
        val root = ExclusionNode()
        val bad = root.add(ExclusionNode("不感兴趣的正文"))
        val menu = root.add(ExclusionNode("不感兴趣"))
        val adapter = ExclusionAdapter().apply { indexed=listOf(root,bad,bad,menu) }
        assertSame(menu,querySingleSelector(root,selector,{ root },adapter,li.gkd.selector.MatchOptions(),true,existenceOnly=true))
        assertEquals(0,adapter.childReads)
        assertEquals(1,adapter.indexCalls)
    }
    @Test fun exclusionIndexRoutingPreservesPositiveTargetsAndDetailedRecording() {
        for (listName in listOf("excludeMatches","excludeAllMatches")) {
            val graph = catalog("""{matches:'[text="ad"]',$listName:'[text="不感兴趣"][visibleToUser=true]'}""",emptyList())
            val rule = graph.summary("app.test").appIdToRules.getValue("app.test").single()
            val root = ExclusionNode()
            val source = root.add(ExclusionNode("ad"))
            val menu = root.add(ExclusionNode("不感兴趣"))
            val adapter = ExclusionAdapter().apply { indexed=listOf(menu) }
            fun query(at: ExclusionNode, selector: li.gkd.selector.Selector) =
                querySingleSelector(at,selector,{ root },adapter,rule.matchOptions,true)
            var exclusionCalls = 0
            fun excluded(at: ExclusionNode, selector: li.gkd.selector.Selector): ExclusionNode? {
                assertSame(root,at)
                exclusionCalls++
                return querySingleSelector(at,selector,{ root },adapter,rule.matchOptions,true,existenceOnly=true)
            }
            assertSame(source,matchRuleSelectors(rule,source,{ root },::query,exclusionQuery=::excluded))
            assertEquals(0,exclusionCalls)
            assertEquals(0,adapter.indexCalls)
            assertNull(matchRuleSelectors(rule,source,{ root },::query,rootExclusions=true,exclusionQuery=::excluded))
            assertEquals(1,exclusionCalls)
            assertEquals(1,adapter.indexCalls)
            assertEquals(0,adapter.childReads)
            val diagnostics = MatchDiagnostics()
            val session = diagnostics.start(MatchTimingPolicy(),detailed=true,recordQueries=true,recordSystem=true)
            assertNull(li.gkd.app.matching.diagnostics.recordRuleQuery(rule,source,{ root },adapter,
                diagnostics,session,1,true,rootExclusions=true))
            assertEquals(2,adapter.indexCalls)
            assertEquals(0,adapter.childReads)
            val recording = diagnostics.export(session.id).queryRecordings.single()
            assertTrue(recording.plan.rootExclusions)
            assertTrue(recording.plan.exclusionTextCandidates)
            assertFalse("subscription fastQuery is not rewritten",recording.plan.fastQuery)
            assertTrue("recording must include the actual index call",recording.calls.any {
                it.operation == li.gkd.app.matching.diagnostics.MatchNodeOperation.Fast })
            // Empty indexes must still inspect the complete root, also with recording enabled.
            adapter.indexed=emptyList()
            assertNull(li.gkd.app.matching.diagnostics.recordRuleQuery(rule,source,{ root },adapter,
                diagnostics,session,2,true,rootExclusions=true))
            assertTrue(adapter.childReads >= 2)
        }
    }
    @Test fun articleMenuOutsideEventSubtreeWinsOverRepeatedEntry() {
        assertEquals(listOf(20), articleMenuQuery())
        assertEquals(listOf(20), articleMenuQuery(source = null))
    }

    @Test fun articleFeedbackAndReasonUseWindowRootAndStopAfterOneDispatch() {
        assertEquals(listOf(25), articleMenuQuery(menuKey = 25))
        assertEquals(listOf(50), articleMenuQuery(menuKey = 50, previousKey = 25))
    }

    @Test fun articleFollowUpMissStillAllowsOneProtectedEntry() {
        assertEquals(listOf(0), articleMenuQuery(menuKey = null))
    }

    @Test fun articleMenuCannotBypassMissingPrerequisite() {
        assertEquals(listOf(0), articleMenuQuery(previousKey = null))
    }

    @Test fun articleMissingOrForeignRootCannotReplaySourceEntry() {
        assertTrue(articleMenuQuery(rootAvailable = false).isEmpty())
        assertTrue(articleMenuQuery(rootPackage = "foreign.app").isEmpty())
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
        assertEquals(listOf(0), articleMenuQuery(followUpProps = "actionMaximum:0,"))
    }

    @Test fun articleStalePageAndExpiredForcedWindowCannotDispatch() {
        assertTrue(articleMenuQuery(current = false).isEmpty())
        assertTrue(articleMenuQuery(forced = true).isEmpty())
    }

    @Test fun articleRoutingOptOutPreservesNativeSourceOrder() {
        assertEquals(listOf(0), articleMenuQuery(optIn = false))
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
        assertTrue(nativeEntry.contains("e.enqueueNativeEvent(event)"))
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
