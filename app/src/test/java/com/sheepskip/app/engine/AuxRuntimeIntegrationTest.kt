package com.sheepskip.app.engine

import java.io.File
import java.security.MessageDigest
import li.gkd.app.rule.RuleRuntime
import li.gkd.app.rule.RuleStatus
import li.gkd.app.subscription.RawSubscriptionParser
import org.junit.Assert.*
import org.junit.Test

/**
 * 多订阅接入阶段 2/3：ID 命名空间、来源感知索引、辅助层装载的运行时契约。
 * AC-030/031/034、AC-042/043/057/058、AC-070/071。
 */
class AuxRuntimeIntegrationTest {
    private fun digest(ids: List<String>): String = MessageDigest.getInstance("SHA-256")
        .digest(ids.sorted().joinToString("\n").toByteArray(Charsets.UTF_8))
        .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    private fun allIds(loaded: GkdNativeLoader.Loaded): List<String> =
        loaded.byApp.values.flatten().map { it.id } + loaded.global.map { it.id }

    private fun source(id: Long, body: String) = RawSubscriptionParser.parse(
        "{id:$id,name:'s',version:1,$body}", preservePositions = true)

    private fun appGroup(name: String, rules: String) =
        "{key:0,name:'$name',rules:[$rules]}"

    @Test fun mainSubscriptionIdsStayByteIdenticalUnderNamespaceOverload() {
        val raw = File("src/main/assets/gkd.json5").readText()
        val legacy = GkdNativeLoader.load(raw)
        val explicit = GkdNativeLoader.load(raw, "gkd")
        assertEquals(digest(allIds(legacy)), digest(allIds(explicit)))
        assertTrue(allIds(explicit).all { it.startsWith("gkd:") })
        assertFalse(allIds(explicit).any { it.startsWith("gkdaux:") })
        assertTrue((explicit.byApp.values.flatten() + explicit.global).all { it.nativeSourceKey == null })
        assertEquals("main", explicit.sourceKey)
        assertTrue("known ids must survive", "gkd:cn.damai:0:0:0" in allIds(explicit))
        // 升级前的 v642 全量 ID 摘要由 GkdNativeLoaderTest.previousSubscriptionKeepsExistingIds 锁定并仍通过。
    }

    @Test fun auxIdsUseNamespaceAndCarrySourceKey() {
        val loaded = GkdNativeLoader.load(
            "{id:900,name:'a',version:1,apps:[{id:'app.x',groups:[${appGroup("开屏广告", "{matches:'[text=\"skip\"]'}")}]}]}",
            "aux:seed-x")
        val rule = loaded.byApp.getValue("app.x").single()
        assertTrue(rule.id.startsWith("gkdaux:seed-x:app.x:"))
        assertEquals("aux:seed-x", rule.nativeSourceKey)
        assertEquals("aux:seed-x", loaded.sourceKey)
    }

    @Test fun twoSourcesSamePackageSameGroupNameDoNotOverride() {
        val main = GkdNativeLoader.load(
            "{id:667,name:'m',version:1,apps:[{id:'app.x',groups:[${appGroup("开屏广告", "{matches:'[text=\"main\"]'}")}]}]}",
            "gkd")
        val aux = GkdNativeLoader.load(
            "{id:900,name:'a',version:1,apps:[{id:'app.x',groups:[${appGroup("开屏广告", "{matches:'[text=\"aux\"]'}")}]}]}",
            "aux:seed-x")
        val catalog = GkdExecutionCatalog(
            listOf(RuleRepository.SourceSubscription("main", main.subscription),
                RuleRepository.SourceSubscription("aux:seed-x", aux.subscription)),
            main.byApp.values.flatten() + aux.byApp.values.flatten(),
            RuleRuntime(now = { 10_000L }), { null }, { _, _ -> true })
        val rules = catalog.definitions.appIdToRules.getValue("app.x")
        assertEquals(2, rules.size)
        val selectors = rules.mapNotNull { catalog.identities[it]?.matchSelector }
        assertTrue(selectors.any { it.contains("main") })
        assertTrue(selectors.any { it.contains("aux") })
        val modelIds = rules.mapNotNull { catalog.identities[it]?.id }.toSet()
        assertEquals(2, modelIds.size)
        assertTrue(modelIds.any { it.startsWith("gkd:") })
        assertTrue(modelIds.any { it.startsWith("gkdaux:") })
    }

    @Test fun featuresKeepOverridingMainSameGroupNameInSharedEmptySlot() {
        val main = GkdNativeLoader.load(
            "{id:667,name:'m',version:1,apps:[{id:'app.x',groups:[${appGroup("功能类-自动查看原图", "{matches:'[text=\"main\"]'}")}]}]}",
            "gkd")
        val features = GkdNativeLoader.load(
            "{id:-244,name:'f',version:1,apps:[{id:'app.x',groups:[${appGroup("功能类-自动查看原图", "{matches:'[text=\"feature\"]'}")}]}]}",
            "gkd")
        // 与 loadDynamicLayers 一致：features 在主订阅之后、共享空槽位 → 后写覆盖，避免同屏双击。
        val catalog = GkdExecutionCatalog(
            listOf(RuleRepository.SourceSubscription("main", main.subscription),
                RuleRepository.SourceSubscription("main", features.subscription)),
            main.byApp.values.flatten() + features.byApp.values.flatten(),
            RuleRuntime(now = { 10_000L }), { null }, { _, _ -> true })
        val rules = catalog.definitions.appIdToRules.getValue("app.x")
        assertEquals(1, rules.size)
        assertTrue(catalog.identities[rules.single()]!!.matchSelector.contains("feature"))
    }

    @Test fun auxGlobalGroupDoesNotDeriveSystemAppScope() {
        val global = "{key:0,name:'开屏广告',rules:[{matches:'[text=\"skip\"]'}]}"
        val main = GkdNativeLoader.load("{id:667,name:'m',version:1,globalGroups:[$global]}", "gkd")
        val aux = GkdNativeLoader.load("{id:900,name:'a',version:1,globalGroups:[$global]}", "aux:seed-x")
        fun graph(sources: List<Any>) = GkdExecutionCatalog(sources, emptyList(),
            RuleRuntime(now = { 10_000L }), { null }, { _, _ -> true },
            launchableSystemApps = setOf("sys.app"))
        val mainApps = graph(listOf(RuleRepository.SourceSubscription("main", main.subscription)))
            .definitions.globalGroups.single().group.apps.orEmpty().map { it.id }
        val auxApps = graph(listOf(RuleRepository.SourceSubscription("aux:seed-x", aux.subscription)))
            .definitions.globalGroups.single().group.apps.orEmpty().map { it.id }
        assertTrue("main group derives system apps", "sys.app" in mainApps)
        assertFalse("aux global must not expand scope", "sys.app" in auxApps)
    }

    @Test fun removingOneAuxSourceKeepsOtherSourcesRuleIdsStable() {
        val a = GkdNativeLoader.load(
            "{id:901,name:'a',version:1,apps:[{id:'app.x',groups:[${appGroup("开屏广告", "{matches:'[text=\"a\"]'}")}]}]}",
            "aux:seed-a")
        val b = GkdNativeLoader.load(
            "{id:902,name:'b',version:1,apps:[{id:'app.x',groups:[${appGroup("开屏广告", "{matches:'[text=\"b\"]'}")}]}]}",
            "aux:seed-b")
        val both = setOf(RuleRepository.SourceSubscription("aux:seed-a", a.subscription),
            RuleRepository.SourceSubscription("aux:seed-b", b.subscription))
        fun ids(sources: List<Any>, metadata: List<Rule>): List<String> {
            val catalog = GkdExecutionCatalog(sources, metadata,
                RuleRuntime(now = { 10_000L }), { null }, { _, _ -> true })
            return catalog.definitions.appIdToRules.getValue("app.x")
                .mapNotNull { catalog.identities[it]?.id }
        }
        val allModels = a.byApp.values.flatten() + b.byApp.values.flatten()
        val before = ids(both.toList(), allModels)
        assertEquals(2, before.size)
        val onlyA = ids(listOf(RuleRepository.SourceSubscription("aux:seed-a", a.subscription)),
            a.byApp.values.flatten())
        assertEquals(listOf("gkdaux:seed-a:app.x:0:0:0"), onlyA)
        assertTrue("a id unchanged after removing b", before.containsAll(onlyA))
    }

    @Test fun disabledPredecessorInAuxSourceDoesNotMakeSuccessorUnconditional() {
        val aux = GkdNativeLoader.load(
            "{id:900,name:'a',version:1,apps:[{id:'app.x',groups:[{key:0,name:'分段广告-x',rules:[" +
                "{key:0,matches:'[text=\"广告\"]'},{key:1,preKeys:[0],matches:'[text=\"关闭\"]'}]}]}]}",
            "aux:seed-x")
        val catalog = GkdExecutionCatalog(
            listOf(RuleRepository.SourceSubscription("aux:seed-x", aux.subscription)),
            aux.byApp.values.flatten(), RuleRuntime(now = { 10_000L }), { null },
            { _, rule -> rule.key != 0 })
        val rules = catalog.definitions.appIdToRules.getValue("app.x")
        assertEquals(1, rules.size)
        assertEquals(RuleStatus.PrerequisitePending, rules.single().status)
    }

    @Test fun repositoryAggregationsIncludeAuxTables() {
        val source = File("src/main/java/com/sheepskip/app/engine/RuleRepository.kt").readText()
        for (name in listOf("rulesFor", "globalRules", "publishInventory",
            "hasAnyRule", "buildTypeIndex", "updateDedicatedSets")) {
            val body = source.substringAfter("fun $name(").substringBefore("\n    }")
            assertTrue("$name must merge aux tables", "auxByApp" in body || "auxGlobal" in body)
        }
        // 辅助全局组绝不进 gkdByApp；来源感知索引由 sourceKey 槽位隔离。
        assertTrue(source.contains("val filtered = coverage.differences(raw)"))
        assertTrue(source.contains("if (expectedId != 0L && raw.id != expectedId)"))
        assertTrue(source.contains("GkdNativeLoader.adapt(filtered, namespace)"))
        assertTrue(source.contains("SourceSubscription(namespace, filtered)"))
    }
}
