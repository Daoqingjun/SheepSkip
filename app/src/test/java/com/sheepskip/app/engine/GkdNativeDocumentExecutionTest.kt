package com.sheepskip.app.engine

import com.sheepskip.app.data.freshModel
import kotlinx.coroutines.runBlocking
import li.gkd.app.matching.ForegroundRuleSnapshot
import li.gkd.app.matching.MatchWork
import li.gkd.app.matching.diagnostics.MatchDiagnostics
import li.gkd.app.matching.input.MatchTimingPolicy
import li.gkd.app.matching.query.RuleQueryNodes
import li.gkd.app.matching.query.queryRules
import li.gkd.app.model.ActionResult
import li.gkd.app.rule.*
import org.junit.Assert.*
import org.junit.Test

class GkdNativeDocumentExecutionTest {
    private val raw = """{id:-2,name:'用户本地规则',version:1,apps:[{id:'app.test',groups:[
        {key:7,name:'分段广告-local',scopeKeys:[8],rules:[{key:0,anyMatches:['[text="ad"]','[text="广告"]']},
            {key:25,preKeys:[0],matches:'[text="close"]'}]},
        {key:8,name:'分段广告-next',scopeKeys:[7],rules:[{key:50,preKeys:[25],matches:'[text="done"]'}]}
    ]}]}"""
    private fun loaded() = GkdRuleDocument.load(GkdRuleDocument.parse(raw))
    private fun catalog(document: GkdRuleDocument.Loaded = loaded()) = GkdExecutionCatalog(emptyList(), emptyList(),
        RuleRuntime(now = { 10000 }), { null }, { _, _ -> true }, nativeDocuments = listOf(document))

    @Test fun localRulesReusePackageActivitySelectionCompilationAndExplicitFastQuery() {
        val document = GkdRuleDocument.load(GkdRuleDocument.parse("""{id:-2,name:'local',version:1,apps:[
            {id:'app.test',groups:[{key:1,name:'本机',rules:[
                {key:0,matches:'[text="close"]',activityIds:['app.test.Page'],fastQuery:true},
                {key:1,matches:'[text="close"]',activityIds:['app.test.Other']},
                {key:2,matches:'[desc="close"]',enable:false}]}]},
            {id:'app.other',groups:[{key:1,name:'另一应用',rules:[{matches:'[text="other"]'}]}]}]}"""))
        val catalog = GkdExecutionCatalog(emptyList(), emptyList(), RuleRuntime(now = { 10000 }),
            { null }, { _, model -> model.key != 2 }, nativeDocuments = listOf(document))
        val summary = catalog.summary("app.test")
        val page = ForegroundRuleSnapshot(TopActivity("app.test", "app.test.Page"), false, summary)
        assertEquals(1, page.currentRules.size)
        val first = page.currentRules.single()
        val otherPage = ForegroundRuleSnapshot(TopActivity("app.test", "app.test.Other"), false, summary)
        assertSame(first.matches.single(), otherPage.currentRules.single().matches.single())
        assertSame(first.matches.single(), document.subscription.apps.first().groups.single().compilation.selector("[text=\"close\"]"))
        assertTrue(first.matchOptions.fastQuery)
        assertFalse(otherPage.currentRules.single().matchOptions.fastQuery)
        assertTrue(first.matches.single().fastQueryList.isNotEmpty())
        assertEquals(2, summary.appIdToRules.getValue("app.test").size)
        assertEquals(0, ForegroundRuleSnapshot(TopActivity("app.absent"), false, summary).currentRules.size)
    }

    @Test fun promotedBuiltinYieldsOnlyToAnEnabledLocalCopy() {
        fun document(id: Long, action: String) = GkdRuleDocument.load(GkdRuleDocument.parse("""{
          id:$id,name:'test',version:1,apps:[{id:'app.test',groups:[{key:1,name:'开屏广告',rules:[{
            key:0,action:'$action',matches:'[text="跳过"]',_sheepskip:{id:'promoted:id',source:'LEARNED',category:'SPLASH',type:'splash'}
          }]}]}]}"""))
        val builtin = document(GkdRuleDocument.BUILTIN_ID, "clickCenter")
        val local = document(GkdRuleDocument.LOCAL_ID, "clickNode")
        fun rules(docs: List<GkdRuleDocument.Loaded>, enableLocal: Boolean) = GkdExecutionCatalog(emptyList(), emptyList(),
            RuleRuntime(now={10000L}), {null}, {_,model -> enableLocal || model.nativeSubscriptionId!=GkdRuleDocument.LOCAL_ID},
            nativeDocuments=docs).summary("app.test").appIdToRules["app.test"].orEmpty()
        assertEquals(1,rules(listOf(builtin),true).size)
        assertEquals("clickNode",rules(listOf(builtin,local),true).single().rule.action)
        assertEquals("clickCenter",rules(listOf(builtin,local),false).single().rule.action)
        assertEquals("clickCenter",rules(listOf(local,builtin),false).single().rule.action)
        val differentId = GkdRuleDocument.load(GkdRuleDocument.parse(local.document.toString()
            .replace("promoted:id", "user:other")))
        assertEquals(2, rules(listOf(builtin,differentId),true).size)
        val sameDefinition = GkdRuleDocument.load(GkdRuleDocument.parse(differentId.document.toString()
            .replace("clickNode", "clickCenter")))
        assertEquals(GkdRuleDocument.LOCAL_ID, rules(listOf(builtin,sameDefinition),true).single().subsItem.id)
        assertEquals(GkdRuleDocument.BUILTIN_ID, rules(listOf(sameDefinition,builtin),false).single().subsItem.id)
    }

    @Test fun differentPageAndPrerequisiteStepsCannotBeDeduplicatedBySelector() {
        fun doc(id: Long, page: String, extra: String = "") = GkdRuleDocument.load(GkdRuleDocument.parse("""{
            id:$id,name:'test',version:1,apps:[{id:'app.test',groups:[{key:1,name:'开屏广告',activityIds:['$page'],
            rules:[{key:1,matches:'[text="跳过"]',action:'clickCenter'}$extra]}]}]}"""))
        val local = doc(GkdRuleDocument.LOCAL_ID, ".Splash")
        fun graph(builtin: GkdRuleDocument.Loaded) = GkdExecutionCatalog(emptyList(), emptyList(),
            RuleRuntime(now={10000L}), {null}, {_,_ -> true}, nativeDocuments=listOf(local,builtin))
            .summary("app.test").appIdToRules.getValue("app.test")
        assertEquals(2, graph(doc(GkdRuleDocument.BUILTIN_ID, ".Home")).size)
        val chain = graph(doc(GkdRuleDocument.BUILTIN_ID, ".Splash",
            """,{key:2,preKeys:[1],matches:'[text="关闭"]'}"""))
        assertEquals(3, chain.size)
        val last = chain.single { it.key == 2 }
        assertEquals(GkdRuleDocument.BUILTIN_ID, last.executionDependencies().single().subsItem.id)
    }

    @Test fun persistedNativeObjectsReachExecutionWithoutRuleReconstruction() {
        val document = loaded()
        val catalog = catalog(document)
        val rules = catalog.summary("app.test").appIdToRules.getValue("app.test")
        assertEquals(3, rules.size)
        rules.forEach { rule ->
            val group = document.subscription.apps.single().groups.single { it.key == rule.g.group.key }
            assertSame(group.rules[rule.index], rule.rule)
            assertFalse(catalog.isSupplement(rule)) // local chains use the normal native traversal
            assertEquals(RuleSource.USER, catalog.identities.getValue(rule).source)
        }
        assertEquals(2, rules[0].anyMatches.size)
    }

    @Test fun persistedLocalThreeStepChainCompletesInOneNativePass() = runBlocking {
        val catalog = catalog()
        val actions = arrayListOf<Int?>()
        val nodes = object : RuleQueryNodes<Int> {
            override suspend fun root() = 1
            override fun appId(node: Int) = "app.test"
            override suspend fun refresh(node: Int) = node
            override suspend fun match(rule: ResolvedRule, node: Int) = node.takeIf { rule.key == listOf(0, 25, 50).getOrNull(actions.size) }
            override suspend fun perform(rule: ResolvedRule, node: Int): ActionResult {
                actions.add(rule.key)
                return ActionResult("clickNode", true)
            }
        }
        queryRules(MatchWork(1, MatchTimingPolicy(), MatchDiagnostics()) { true },
            ForegroundRuleSnapshot(TopActivity("app.test"), false, catalog.summary("app.test")), nodes,
            null, false, { true }, { _, _, _ -> fail("No invented inter-step delay") }, {}, { r, _, _ -> r.trigger() })
        assertEquals(listOf(0, 25, 50), actions)
    }

    @Test fun localAndExternalSameGroupNamesDoNotReplaceOrShareScopes() {
        val local = loaded()
        val external = GkdNativeLoader.load(raw.replace("id:-2", "id:667"))
        val catalog = GkdExecutionCatalog(listOf(external.subscription), external.byApp.values.flatten(),
            RuleRuntime(now = { 10000 }), { null }, { _, _ -> true }, nativeDocuments = listOf(local))
        val rules = catalog.summary("app.test").appIdToRules.getValue("app.test")
        assertEquals(6, rules.size)
        rules.single { it.subsItem.id == 667L && it.key == 0 }.trigger()
        assertEquals(RuleStatus.PrerequisitePending, rules.single { it.subsItem.id == -2L && it.key == 25 }.status)
        assertEquals(RuleStatus.Ready, rules.single { it.subsItem.id == 667L && it.key == 25 }.status)
    }

    @Test fun nativeBrandAndLocalAllUseTheSameDefinitionGraphWithoutConverters() {
        val brand = GkdRuleDocument.load(GkdRuleDocument.parse(java.io.File("src/main/assets/rules_brand.json").readText()), RuleSource.GKD)
        val catalog = GkdExecutionCatalog(emptyList(), emptyList(), RuleRuntime(now = { 10000 }),
            { null }, { _, _ -> true }, nativeDocuments = listOf(brand, loaded()))
        val summary = catalog.definitions
        val rules = summary.appIdToRules.values.flatten()
        val brandCount = brand.subscription.apps.sumOf { a -> a.groups.sumOf { it.rules.size } }
        assertEquals(brandCount + 3, rules.size)
        assertEquals(brandCount, rules.count { catalog.isSupplement(it) })
        rules.filter { catalog.isSupplement(it) }.forEach { rule ->
            val app = brand.subscription.apps.single { it.id == rule.appId }
            val group = app.groups.single { it.key == rule.g.group.key }
            assertSame(group.rules[rule.index], rule.rule)
        }
        val source = java.io.File("src/main/java/com/sheepskip/app/engine/GkdExecutionCatalog.kt").readText()
        assertFalse(source.contains("GkdSupplementRules"))
        assertFalse(source.contains("fromModels("))
    }

    @Test fun nativeLocalRuleDisablingOneStepDoesNotUnbindItsSuccessor() {
        val document = loaded()
        val first = document.models.first { it.key == 0 }.id
        val catalog = GkdExecutionCatalog(emptyList(), emptyList(), RuleRuntime(now = { 10000 }),
            { null }, { _, rule -> rule.id != first }, nativeDocuments = listOf(document))
        val rules = catalog.summary("app.test").appIdToRules.getValue("app.test")
        assertEquals(2, rules.size)
        assertEquals(RuleStatus.PrerequisitePending, rules.first().status)
    }

    @Test fun hostCapturesNativeDefinitionsAndIdentitiesTogether() {
        val source = java.io.File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        val prepare = source.substringAfter("private fun prepareCatalog(").substringBefore("private fun update()")
        assertTrue(prepare.contains("repo.nativeSnapshot()"))
        assertTrue(prepare.contains("nativeDocuments = listOfNotNull(source.local, source.brand)"))
        assertFalse(prepare.contains("supplements()"))
        val repository = java.io.File("src/main/java/com/sheepskip/app/engine/RuleRepository.kt").readText()
        val local = repository.substringAfter("private fun loadLocalLayer()").substringBefore("fun localLearned()")
        val store = java.io.File("src/main/java/com/sheepskip/app/data/Store.kt").readText()
        assertTrue(local.contains("readLocalRules()"))
        assertTrue(repository.contains("Store(context).nativeRuleSnapshot()"))
        assertTrue(store.contains("cache.local.publish(key, GkdRuleDocument.load(root))"))
        assertTrue(store.substringAfter("fun nativeRuleSnapshot()").substringBefore("private fun readNativeRuleDocument")
            .contains("validatedLocal()"))
        assertTrue(local.contains("for (model in next.models)"))
        assertTrue(local.contains("nativeLocal = next"))
        assertFalse(local.contains("parseGkdText"))
        assertFalse(local.contains("skipDuplicateSelectors"))
    }
}
