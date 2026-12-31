package com.sheepskip.app.engine

import java.io.File
import java.io.IOException
import java.net.URL
import li.gkd.app.rule.RuleRuntime
import li.gkd.app.subscription.RawSubscriptionParser
import org.junit.Assert.*
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AuxBundledReplayTest {
    @get:org.junit.Rule val temp = TemporaryFolder()

    @Test fun offlineAndTwoSameVersionRoundsHaveIdenticalModelsAndDefinitions() {
        AuxReplay(temp.root).verifyRounds()
    }

    @Test fun everySourceValidatesFullResponseAfterProbeFailure() {
        val replay = AuxReplay(temp.root)
        val before = replay.snapshot()
        replay.syncSameVersion(forceFull = true)
        assertEquals(before, replay.snapshot())
    }

    private val seed = AuxSourceModels.BUILTIN_SOURCES.single { it.config.expectedId == 1L }.config
    private val file get() = temp.root.resolve(seed.cacheFile)
    private val asset = { path: String -> File("src/main/assets", path).readText() }
    private fun sample(v: Int, id: Long = 1L, label: String = "old") = """{id:$id,name:'test',version:$v,
        apps:[{id:'sample.pkg',groups:[{key:10,name:'开屏广告',rules:[{matches:'[text="$label"]'}]}]}]}"""

    @Test fun invalidAndStaleCachesNeverDisplaceTheShippedRules() {
        val v = seed.expectedVersion
        val original = asset("auxiliary/1.json5")
        for (text in listOf("{", sample(v - 1), sample(v), sample(v + 1, 777L),
            "{id:1,name:'empty',version:${v + 1},apps:[]}", sample(v + 1).replace("[text=\"old\"]", "["))) {
            file.writeText(text)
            val base = SubscriptionClient.selectAuxBase(seed.copy(expectedVersion = v + 9), file, asset)
            assertTrue("unexpected cache winner: $text", base?.text == original)
            assertEquals(text, file.readText())
        }
    }

    @Test fun successiveHigherVersionsReplaceExistingCacheAndRetainOmittedApps() {
        val v = seed.expectedVersion
        fun refresh(text: String) = SubscriptionClient.refreshAux(seed, file, asset,
            { _, _ -> throw IOException() }, { text })
        file.writeText(sample(v - 1))
        var probes = 0
        val update = SubscriptionClient.refreshAux(seed, file, asset, { url, current ->
            probes++
            assertEquals(SubscriptionClient.Identity(1, v), current)
            SubscriptionClient.versionCheck("{id:1,version:${v + 1}}", current, url)
        }, { sample(v + 1) })
        assertEquals(1, probes)
        assertTrue(update.message, update.ok && update.updated && update.version == v + 1)
        val first = checkNotNull(SubscriptionClient.selectAuxBase(seed, file, asset)).subscription
        assertEquals(v + 1, first.version)
        val shipped = RawSubscriptionParser.parse(asset("auxiliary/1.json5"), preservePositions = true)
        assertEquals(shipped.apps.map { it.id }.toSet() + "sample.pkg", first.apps.map { it.id }.toSet())
        val second = refresh(sample(v + 2, label = "new"))
        assertTrue(second.message, second.ok && second.updated && second.version == v + 2)
        val selected = checkNotNull(SubscriptionClient.selectAuxBase(seed, file, asset)).subscription
        assertEquals(v + 2, selected.version)
        assertEquals(first.apps.size, selected.apps.size)
        assertEquals(listOf("[text=\"new\"]"), selected.apps.single { it.id == "sample.pkg" }.groups.single().rules.single().matches)
        val before = file.readBytes()
        assertTrue(file.setLastModified(1_600_000_000_000L))
        val stamp = file.lastModified()
        for ((response, status) in listOf(sample(v + 2) to "up_to_date", sample(v + 1) to "up_to_date",
            sample(v + 3, 777L) to "identity_mismatch", sample(v + 3).dropLast(10) to "failed")) {
            val result = refresh(response)
            assertEquals(result.message, status, result.status)
            assertEquals(status == "up_to_date", result.ok)
            assertFalse(result.updated)
            if (result.ok) assertEquals(v + 2, result.version)
            assertEquals(stamp, file.lastModified())
            assertArrayEquals(before, file.readBytes())
            assertFalse(temp.root.resolve("${file.name}.tmp").exists())
        }
    }

    @Test fun disabledAndCustomSourcesCannotReadBuiltins() {
        file.writeText(sample(seed.expectedVersion + 1))
        val off = seed.copy(enabled = false)
        assertNull(SubscriptionClient.selectAuxBase(off, file) { throw AssertionError(it) })
        val result = SubscriptionClient.refreshAux(off, file, { throw AssertionError(it) },
            { url, _ -> throw AssertionError(url) }, { throw AssertionError(it) })
        assertFalse(result.ok || result.updated)
        val custom = seed.copy(builtin = false, expectedId = 0L)
        assertTrue(file.delete())
        assertNull(SubscriptionClient.selectAuxBase(custom, file) { throw AssertionError(it) })
        val accepted = SubscriptionClient.refreshAux(custom, file, { throw AssertionError(it) },
            { url, _ -> throw AssertionError(url) }, { sample(1, 1234L) })
        assertTrue(accepted.ok && accepted.updated && accepted.id == 1234L)
        assertEquals(sample(1, 1234L), file.readText())
    }

    @Test fun sameSourceGroupsWithIdenticalNamesKeepIndependentKeys() {
        val loaded = GkdNativeLoader.load("""{id:900,name:'test',version:1,apps:[{id:'sample.pkg',groups:[
            {key:1,name:'启动广告',activityIds:['sample.First'],rules:[{matches:'[text="skip"]'}]},
            {key:2,name:'启动广告',activityIds:['sample.Second'],rules:[{matches:'[text="close"]'}]}
        ]}]}""", "aux:user-1000")
        val catalog = GkdExecutionCatalog(listOf(RuleRepository.SourceSubscription(loaded.sourceKey, loaded.subscription)),
            loaded.byApp.values.flatten(), RuleRuntime(now = { 10000L }), { null }, { _, _ -> true })
        val rules = catalog.definitions.appIdToRules.getValue("sample.pkg")
        assertEquals(setOf(1, 2), rules.map { it.group.key }.toSet())
        for ((key, page) in listOf(1 to "sample.First", 2 to "sample.Second")) {
            val rule = rules.single { it.matchActivity("sample.pkg", page) }
            assertEquals("gkdaux:user-1000:sample.pkg:$key:0:0", catalog.identities.getValue(rule).id)
        }
    }

    @Test fun fixed5506HasNoUpdateEndpointAndRetainsItsRules() {
        val fixed = AuxSourceModels.FIXED_5506.config
        val result = SubscriptionClient.refreshAux(fixed, temp.root.resolve(fixed.cacheFile),
            { throw AssertionError(it) }, { _, _ -> throw AssertionError("probe") }, { throw AssertionError(it) })
        assertFalse(result.ok || result.updated)
        assertEquals(26, SubscriptionClient.selectAuxBase(fixed, temp.root.resolve(fixed.cacheFile), asset)!!.subscription.version)
        assertTrue(AuxSourceModels.BUILTIN_SOURCES.none { it.config.expectedId == 5506L })
    }

    @Test fun removalAndMainTakeoverPreserveTheLocalDocument() {
        val local = GkdRuleDocument.load(GkdRuleDocument.parse(sample(1, -2, "local")))
        val main = GkdNativeLoader.load(sample(1, 667, "main"))
        val raw = RawSubscriptionParser.parse(sample(1), preservePositions = true)
        fun ids(withMain: Boolean, withAux: Boolean): List<String> {
            val layers = mutableListOf<GkdNativeLoader.Loaded>()
            val index = AuxCoverage()
            if (withMain) {
                index.add(main.subscription)
                layers.add(main)
            }
            if (withAux) layers.add(GkdNativeLoader.adapt(index.differences(raw), "aux:seed-1"))
            val catalog = GkdExecutionCatalog(layers.map { RuleRepository.SourceSubscription(it.sourceKey, it.subscription) },
                layers.flatMap { it.byApp.values.flatten() }, RuleRuntime(now = { 10000L }), { null }, { _, _ -> true }, listOf(local))
            val models = catalog.definitions.appIdToRules.getValue("sample.pkg").map { catalog.identities.getValue(it) }
            assertSame(local.models.single(), models.single { it.source == RuleSource.USER })
            assertEquals(layers.sumOf { it.ruleCount } + 1, models.size)
            return models.filterNot { it.source == RuleSource.USER }.map { it.id }
        }
        assertEquals(listOf("gkdaux:seed-1:sample.pkg:10:0:0"), ids(false, true))
        assertTrue(ids(false, false).isEmpty())
        assertEquals(listOf("gkd:sample.pkg:10:0:0"), ids(true, true))
        assertEquals(ids(true, true), ids(true, false))
    }
}

/** Pure JVM replay. Only the optional caller supplies downloaded files in an isolated directory. */
internal class AuxReplay(private val dir: File) {
    private val configs = AuxSourceModels.BUILTIN_SOURCES.map { it.config }.sortedBy { it.key }
    private fun asset(path: String) = File("src/main/assets", path).readText()
    private val main = GkdNativeLoader.load(asset("gkd.json5"))
    private val downloaded = dir.resolve("gkd_subscription.json5").takeIf { it.isFile }?.let {
        GkdNativeLoader.load(it.readText()).also { layer ->
            check(SubscriptionClient.canOverrideBundled(SubscriptionClient.Identity(layer.subscriptionId, layer.version),
                SubscriptionClient.Identity(main.subscriptionId, main.version)))
        }
    }
    private val brand = GkdRuleDocument.load(GkdRuleDocument.parse(asset("rules_brand.json")), RuleSource.GKD)
    private val features = GkdNativeLoader.load(asset("rules_features.json5"))
    private val primary = listOfNotNull(main, downloaded, features)

    fun syncSameVersion(forceFull: Boolean) {
        assertEquals(setOf(1L, 233L, 557L, 666L, 777L, 825L), configs.map { it.expectedId }.toSet())
        assertEquals(6, configs.size)
        var probes = 0
        var downloads = 0
        for (config in configs) {
            val file = dir.resolve(config.cacheFile)
            val id = config.expectedId
            val v = config.expectedVersion
            val old = file.takeIf { it.isFile }?.readBytes()
            val stamp = file.lastModified()
            val urls = mutableListOf<String>()
            val result = SubscriptionClient.refreshAux(config, file, ::asset, { url, current ->
                probes++
                urls.add(url)
                assertEquals(SubscriptionClient.Identity(id, v), current)
                if (forceFull) throw IOException("offline")
                SubscriptionClient.versionCheck("{id:$id,version:$v}", current, url)
            }, { url ->
                downloads++
                urls.add(url)
                asset("auxiliary/$id.json5")
            })
            val expectedUrls = buildList {
                val declared = RawSubscriptionParser.parse(asset("auxiliary/$id.json5"), preservePositions = true).checkUpdateUrl
                add(URL(URL(config.primaryUrl), checkNotNull(declared)).toExternalForm())
                if (forceFull) add(config.primaryUrl)
            }
            assertEquals(config.key, expectedUrls, urls)
            assertTrue("$id $result", result.ok && !result.updated && result.status == "up_to_date")
            assertEquals(id, result.id)
            assertEquals(v, result.version)
            assertEquals(stamp, file.lastModified())
            if (old == null) assertFalse(file.exists()) else assertArrayEquals(old, file.readBytes())
            assertFalse(dir.resolve("${file.name}.tmp").exists())
        }
        assertEquals(6, probes)
        assertEquals(if (forceFull) 6 else 0, downloads)
        println("AUX probes=$probes downloads=$downloads unchanged=6 updated=0")
    }

    fun verifyRounds() {
        val before = snapshot()
        repeat(2) {
            syncSameVersion(forceFull = false)
            assertEquals(before, snapshot())
        }
    }

    data class Snapshot(val models: List<String>, val graph: List<String>)

    fun snapshot(): Snapshot {
        val coverage = AuxCoverage().apply {
            primary.forEach { add(it.subscription) }
            add(brand.subscription)
        }
        val runtimeConfigs = AuxSourceModels.runtimeSources(AuxSourceModels.BUILTIN_SOURCES).map { it.config }
        assertEquals(7, runtimeConfigs.size)
        val aux = runtimeConfigs.map { config ->
            val raw = checkNotNull(SubscriptionClient.selectAuxBase(config, dir.resolve(config.cacheFile), ::asset)) { config.key }.subscription
            assertEquals(config.expectedId, raw.id)
            assertEquals(config.expectedVersion, raw.version)
            val namespace = "aux:${config.key}"
            val original = GkdNativeLoader.adapt(raw, namespace)
            assertTrue(config.key, original.byApp.values.any { rules -> rules.any { it.valid } })
            val accepted = coverage.differences(raw)
            assertTrue(accepted.globalGroups.isEmpty())
            coverage.add(accepted)
            GkdNativeLoader.adapt(accepted, namespace).also {
                assertTrue(config.key, it.ruleCount > 0)
                println("${config.key} raw=${original.ruleCount} diff=${it.ruleCount}")
            }
        }
        val models = aux.flatMap { it.byApp.values.flatten() }
        val ids = models.map { it.id }
        assertTrue(models.isNotEmpty())
        assertEquals(ids.size, ids.toSet().size)
        val metadata = main.byApp.mapValuesTo(hashMapOf()) { it.value.toMutableList() }
        downloaded?.byApp?.forEach { (pkg, rules) ->
            RuleRepository.mergeSubscriptionRules(metadata.getOrPut(pkg) { mutableListOf() }, rules, emptySet())
        }
        val catalog = GkdExecutionCatalog((primary + aux).map { RuleRepository.SourceSubscription(it.sourceKey, it.subscription) },
            metadata.values.flatten() + BuiltinFeatureRules.load(asset("rules_features.json5")).values.flatten() + models,
            RuleRuntime(now = { 10000L }), { null }, { _, _ -> true }, listOf(brand))
        val graph = catalog.definitions.appIdToRules.values.flatten().map { catalog.identities.getValue(it) }
        val qq10 = graph.filter { it.pkg == "com.tencent.mobileqq" && it.groupKey == 10 }
        assertEquals((0..2).map { "gkd:com.tencent.mobileqq:10:$it:0" }, qq10.map { it.id })
        // QQ 组 10 由共享 main 槽位的 rules_features.json5 接管。
        assertTrue(qq10.all { it.nativeSourceKey == null && it.nativeSubscriptionId == -244L })
        assertFalse(models.any { it.pkg == "com.tencent.mobileqq" && it.groupKey == 10 })
        val auxGraph = graph.filter { it.nativeSourceKey != null }
        // anyMatches 的多个 UI 分支共享一条原生规则，执行身份应绑定第一分支。
        val expected = models.distinctBy { Triple(it.nativeSourceKey, it.pkg, it.nativeGroupIndex to it.nativeRuleIndex) }
            .map { it.id }.sorted()
        assertTrue(expected.all { it.endsWith(":0") })
        val executed = auxGraph.map { it.id }.sorted()
        println("AUX main=${downloaded?.version ?: main.version} apps=${models.map { it.pkg }.distinct().size} models=${ids.size} valid=${models.count { it.valid }} expected=${expected.size} graph=${executed.size}")
        assertTrue(executed.isNotEmpty())
        assertEquals("missing=${(expected - executed.toSet()).take(10)} extra=${(executed - expected.toSet()).take(10)}", expected.size, executed.size)
        assertEquals(expected, executed)
        // v673 将 AppShare 自动签到拆为半自动和全自动，原同名过滤不再覆盖 3 条辅助分支。
        assertEquals(if (downloaded?.version == 661) 2378 else 2382, models.size)
        if (downloaded == null) {
            val weibo = main.byApp.getValue("com.sina.weibo") + models.filter { it.pkg == "com.sina.weibo" }
            val rows = weibo.distinctBy { it.nativeSourceKey to it.switchGroup }
            val visible = rows.filterNot { it.isHiddenSubscriptionGroup }
            assertEquals(8, rows.size - visible.size)
            assertEquals(3, visible.count { it.groupName.startsWith("分段广告-") })
            assertTrue(visible.none { it.groupName.startsWith("局部广告-") })
            assertEquals(setOf("gkdaux:seed-1:info.muge.appshare:2:0:0",
                "gkdaux:seed-1:info.muge.appshare:2:1:0", "gkdaux:seed-666:info.muge.appshare:2:0:0"),
                models.filter { it.pkg == "info.muge.appshare" && it.groupName == "功能类-自动签到" }
                    .map { it.id }.toSet())
        }
        assertEquals(618, models.map { it.pkg }.distinct().size)
        val pkg = "com.yek.android.kfc.activitys"
        val kfc = catalog.definitions.appIdToRules.getValue(pkg).filter {
            val model = catalog.identities.getValue(it)
            model.nativeSourceKey == "aux:seed-5506" && model.groupName == "启动广告"
        }
        assertEquals(listOf(1, 2), kfc.map { it.group.key })
        val pages = listOf("com.yum.android.superkfc.ui.v5.HomeV5Activity", "com.yum.brandkfc.ui.SplashProgressNewDialog")
        pages.forEachIndexed { index, page ->
            val rule = kfc.single { it.matchActivity(pkg, page) }
            assertEquals("gkdaux:seed-5506:$pkg:${index + 1}:0:0", catalog.identities.getValue(rule).id)
        }
        return Snapshot(models.map { "${it.id}|${it.groupName}|${it.matchSelector}" }.sorted(), graph.map { it.id })
    }
}
