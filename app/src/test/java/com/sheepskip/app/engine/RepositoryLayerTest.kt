package com.sheepskip.app.engine

import com.sheepskip.app.data.Store
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import org.junit.Assert.*
import org.junit.Test

class RepositoryLayerTest {
    private val hongguoPrompt = "[text=\"上滑继续观看短剧\" || text=\"上滑继续观看剧集\" || desc=\"上滑继续观看短剧\" || desc=\"上滑继续观看剧集\"][visibleToUser=true]"

    @Test fun hongguoExplicitPromptsMatchTextAndDescriptionWithoutCountdownOrBlindSwipe() {
        val loaded = GkdNativeLoader.load(java.io.File("src/main/assets/gkd.json5").readText())
        val model = loaded.byApp.getValue("com.phoenix.read").single { it.groupKey == 1 }
        val selector = checkNotNull(SelectorCache.compile(model.matchSelector))
        fun matches(field: String, value: String, visible: Boolean, width: Int, height: Int): Boolean {
            val root = com.sheepskip.app.ai.AiSnapshotNode(0, -1, kotlinx.serialization.json.buildJsonObject {
                put("name", kotlinx.serialization.json.JsonPrimitive("android.widget.FrameLayout"))
                put("childCount", kotlinx.serialization.json.JsonPrimitive(1))
            })
            val hint = com.sheepskip.app.ai.AiSnapshotNode(1, 0, kotlinx.serialization.json.buildJsonObject {
                put(field, kotlinx.serialization.json.JsonPrimitive(value))
                put("visibleToUser", kotlinx.serialization.json.JsonPrimitive(visible))
                put("left", kotlinx.serialization.json.JsonPrimitive(width / 2))
                put("top", kotlinx.serialization.json.JsonPrimitive(height / 10))
                put("right", kotlinx.serialization.json.JsonPrimitive(width * 9 / 10))
                put("bottom", kotlinx.serialization.json.JsonPrimitive(height / 5))
                put("index", kotlinx.serialization.json.JsonPrimitive(0))
                put("childCount", kotlinx.serialization.json.JsonPrimitive(0))
            })
            val page = com.sheepskip.app.ai.AiSnapshot(model.pkg,
                "com.dragon.read.component.shortvideo.impl.fullscreen.ShortSeriesLandActivity", listOf(root, hint))
            return selector.match(hint, com.sheepskip.app.ai.AiSnapshotAdapter(page)) != null
        }
        for ((width, height) in listOf(1080 to 2400, 2400 to 1080)) {
            for (field in listOf("text", "desc")) {
                for (prompt in listOf("上滑继续观看短剧", "上滑继续观看剧集")) {
                    assertTrue("$field/$prompt/$width", matches(field, prompt, true, width, height))
                    assertFalse(matches(field, prompt, false, width, height))
                    assertFalse(matches(field, "5秒后" + prompt, true, width, height))
                    assertFalse(matches(field, prompt + "，还需5秒", true, width, height))
                }
                for (normal in listOf("", "广告", "选集", "继续观看剧集", "上滑继续观看"))
                    assertFalse(matches(field, normal, true, width, height))
            }
        }
        val catalog = GkdExecutionCatalog(listOf(loaded.subscription), listOf(model),
            li.gkd.app.rule.RuleRuntime(now = { 10_000L }), { null }, { _, _ -> true })
        val native = catalog.summary(model.pkg).appIdToRules.getValue(model.pkg).single()
        assertTrue(native.matchActivity(model.pkg, "com.dragon.read.component.shortvideo.impl.fullscreen.ShortSeriesLandActivity"))
        assertTrue(native.matchActivity(model.pkg, "com.dragon.read.component.shortvideo.impl.ShortSeriesActivity"))
        assertFalse(native.matchActivity(model.pkg, model.pkg + ".OtherActivity"))
        assertTrue(catalog.summary("other.app").appIdToRules["other.app"].isNullOrEmpty())
        assertEquals(1, catalog.summary(model.pkg).appIdToRules.getValue(model.pkg).size)
    }

    @Test fun hongguoOnlyKeepsExplicitContinuePromptInsteadOfBlindFiveSecondSwipe() {
        val loaded = GkdNativeLoader.load(java.io.File("src/main/assets/gkd.json5").readText())
        val pkg = "com.phoenix.read"
        val group = loaded.subscription.apps.single { it.id == pkg }.groups.single { it.key == 1 }
        assertEquals(listOf(1), group.rules.map { it.key })
        assertEquals("显示[上滑继续观看短剧/剧集]的文字或描述时上滑跳过；不按固定间隔自动上滑。", group.desc)
        val rule = loaded.byApp.getValue(pkg).single { it.groupKey == 1 }
        assertEquals("gkd:$pkg:1:0:0", rule.id)
        assertEquals(hongguoPrompt, rule.matchSelector)
        assertEquals(0L, rule.actionDelayMs)
        assertEquals("screenHeight * 0.7", rule.swipeStartY)
        assertEquals("screenHeight * 0.3", rule.swipeEndY)
        assertEquals(200L, rule.swipeDurationMs)
        // The other same-name app already has an explicit prompt only. Do not alter it.
        val kuaishou = loaded.subscription.apps.single { it.id == "com.kuaishou.nebula" }
            .groups.single { it.key == 11 }
        assertEquals(listOf(1), kuaishou.rules.map { it.key })
        assertEquals("出现 广告 时上滑跳过, ①读秒结束后[上滑]", kuaishou.desc)
    }

    @Test fun hongguoDownloadedAndArchivedRulesCannotRestoreTheRetiredBranch() {
        for (version in listOf(668, 669, 700)) {
            val original = legacyHongguo(version)
            val before = li.gkd.app.subscription.SubscriptionJson.toJson5String(original)
            val patched = RuleRepository.shortDramaSubscription(original)
            val app = patched.apps.single { it.id == "com.phoenix.read" }
            val group = app.groups.single { it.key == 1 }
            val oldGroup = original.apps.single { it.id == app.id }.groups.single { it.key == 1 }
            assertEquals(listOf(1), group.rules.map { it.key })
            assertEquals("显示[上滑继续观看短剧/剧集]的文字或描述时上滑跳过；不按固定间隔自动上滑。", group.desc)
            assertEquals(oldGroup.rules.first().copy(matches = listOf(hongguoPrompt)), group.rules.single())
            assertEquals(oldGroup.activityIds, group.activityIds)
            assertEquals(oldGroup.enable, group.enable)
            assertEquals(original.id, patched.id)
            assertEquals(version, patched.version)
            assertSame(original.globalGroups, patched.globalGroups)
            assertSame(original.apps.last(), patched.apps.last())
            assertSame(oldGroup.rules.first().swipeArg, group.rules.single().swipeArg)
            assertEquals(before, li.gkd.app.subscription.SubscriptionJson.toJson5String(original))
            assertSame(patched, RuleRepository.shortDramaSubscription(patched))
            val loaded = GkdNativeLoader.adapt(patched, "gkd")
            val catalog = GkdExecutionCatalog(listOf(patched), loaded.byApp.values.flatten() + loaded.global,
                li.gkd.app.rule.RuleRuntime(now = { 10_000L }), { null }, { _, _ -> true })
            val native = catalog.summary(app.id).appIdToRules.getValue(app.id).filter { it.g.group.key == 1 }
            assertEquals(1, native.size)
            assertEquals(1, native.single().rule.key)
            assertSame(group.rules.single(), native.single().rule)
            assertEquals("gkd:${app.id}:1:0:0", catalog.identities.getValue(native.single()).id)
            val off = GkdExecutionCatalog(listOf(patched), loaded.byApp.values.flatten() + loaded.global,
                li.gkd.app.rule.RuleRuntime(now = { 10_000L }), { null }, { _, _ -> false })
            assertTrue(off.summary(app.id).appIdToRules[app.id].orEmpty().isEmpty())
        }
    }

    @Test fun hongguoPromptPatchAlsoUpdatesSingleBranchDownloadsAndPreservesAllGuards() {
        val raw = legacyHongguo(700)
        val app = raw.apps.first()
        val group = app.groups.single()
        val rule = group.rules.first().copy(action = "swipe",
            excludeMatches = listOf("[text=\"5秒后继续\"][visibleToUser=true]"),
            anyMatches = listOf("[desc=\"广告\"]"), preKeys = listOf(9),
            actionDelay = 500L, actionCd = 2000L, actionMaximum = 1)
        val singleGroup = group.copy(rules = listOf(rule))
        val input = raw.copy(apps = listOf(app.copy(groups = listOf(singleGroup))))
        val before = li.gkd.app.subscription.SubscriptionJson.toJson5String(input)
        val patched = RuleRepository.shortDramaSubscription(input)
        val actual = patched.apps.single().groups.single()
        assertEquals(group.copy(rules = listOf(rule.copy(matches = listOf(hongguoPrompt))),
            desc = "显示[上滑继续观看短剧/剧集]的文字或描述时上滑跳过；不按固定间隔自动上滑。"), actual)
        assertEquals(before, li.gkd.app.subscription.SubscriptionJson.toJson5String(input))
        assertSame(patched, RuleRepository.shortDramaSubscription(patched))
        for (different in listOf(rule.copy(key = 3), rule.copy(swipeArg = null),
            rule.copy(action = "click"), rule.copy(matches = listOf("[text=\"其他提示\"]")))) {
            val differentGroup = group.copy(rules = listOf(different))
            val untouched = input.copy(apps = listOf(app.copy(groups = listOf(differentGroup))))
            assertSame(untouched, RuleRepository.shortDramaSubscription(untouched))
        }
    }

    @Test fun shortDramaRetirementDoesNotRemoveDifferentSourcesAppsGroupsOrNewTargets() {
        val original = legacyHongguo(669)
        val other = original.copy(id = 999L)
        assertSame(other, RuleRepository.shortDramaSubscription(other))
        val app = original.apps.first()
        val group = app.groups.first()
        fun unchanged(groups: List<li.gkd.app.subscription.RawSubscription.RawAppGroup>, pkg: String = app.id) {
            val candidate = original.copy(apps = listOf(app.copy(id = pkg, groups = groups)))
            assertSame(candidate, RuleRepository.shortDramaSubscription(candidate))
        }
        unchanged(listOf(group), "com.kylin.read")
        unchanged(listOf(group.copy(key = 20)))
        unchanged(listOf(group.copy(name = "其他功能组")))
        unchanged(listOf(group.copy(rules = listOf(group.rules[1].copy(key = 3)))))
        unchanged(listOf(group.copy(rules = listOf(group.rules[1].copy(swipeArg = null)))))
        unchanged(listOf(group.copy(rules = listOf(group.rules[1].copy(matches = listOf("[text=\"继续观看\"][visibleToUser=true]"))))))
        val source = java.io.File("src/main/java/com/sheepskip/app/engine/RuleRepository.kt").readText()
        assertTrue(source.substringAfter("private val baseline by lazy").substringBefore("private fun mergeCategoryDefaults").contains("shortDramaSubscription("))
        assertTrue(source.substringAfter("private fun readMainRaw(").substringBefore("private fun readMainFile(").contains("shortDramaSubscription(raw)"))
        assertFalse(source.substringAfter("private fun loadAuxLayer(").substringBefore("internal fun reloadAuxLayer(").contains("shortDramaSubscription("))
        assertFalse(source.substringAfter("private fun loadLocalLayer(").substringBefore("fun localLearned(").contains("shortDramaSubscription("))
    }

    @Test fun hongguoManjuStillRequiresTheVisibleAdAndHasNoFiveSecondFallback() {
        val raw = li.gkd.app.subscription.RawSubscriptionParser.parse(
            java.io.File("src/main/assets/gkd.json5").readText(), preservePositions = true)
        val app = raw.apps.single { it.id == "com.kylin.read" }
        val group = app.groups.single { it.key == 1 }
        assertEquals("功能类-[上滑]继续观看剧集", group.name)
        assertEquals(1, group.rules.size)
        val rule = group.rules.single()
        assertEquals(listOf("@[desc=\"广告\"][visibleToUser=true] < [index=parent.childCount.minus(1)] <n ViewGroup < FrameLayout < FrameLayout < * < [vid=\"container\"]"), rule.matches)
        assertEquals(listOf("com.dragon.read.component.shortvideo.impl.fullscreen.ShortSeriesLandActivity"), rule.activityIds)
        assertNull(rule.actionDelay)
        assertNull(rule.actionCd)
        assertEquals(200L, rule.swipeArg!!.duration)
        assertSame(app, RuleRepository.shortDramaSubscription(raw).apps.single { it.id == app.id })
    }

    private fun legacyHongguo(version: Int) = li.gkd.app.subscription.RawSubscriptionParser.parse(
        """{id:667,name:'test',version:$version,apps:[{id:'com.phoenix.read',groups:[{
            key:1,name:'功能类-[上滑]继续看短剧',enable:false,fastQuery:true,activityIds:['.Video'],
            desc:'旧说明：未显示选集/合集时每5秒上滑',rules:[
                {key:1,matches:'[text="上滑继续观看短剧"][visibleToUser=true]',
                    swipeArg:{start:{x:'screenWidth/2',y:'screenHeight * 0.7'},end:{x:'screenWidth/2',y:'screenHeight * 0.3'},duration:200}},
                {key:2,actionCd:4000,actionDelay:1000,matches:'[text="选集" || text^="合集"][visibleToUser=false]',
                    swipeArg:{start:{x:'screenWidth/2',y:'screenHeight * 0.7'},end:{x:'screenWidth/2',y:'screenHeight * 0.3'},duration:200}}
            ]}]},{id:'other.app',groups:[{key:1,name:'other',rules:[{matches:'[text="keep"]'}]}]}]}""",
        preservePositions = true)

    @Test fun inventoryCountsDefinitionsNotBranchesAndKeepsSourceBoundaries() {
        val raw = """{id:12,name:'source',version:1,apps:[{id:'app.a',groups:{key:3,name:'group',rules:[
            {key:5,anyMatches:['[text="a"]','[text="b"]']},
            {matches:'[text="a"]',action:'clickNode'}, {matches:'[text="a"]',action:'clickCenter'}
        ]}}],globalGroups:[{key:3,name:'global',rules:[{key:5,anyMatches:['[text="a"]','[text="b"]']}]}]}"""
        val loaded = GkdNativeLoader.load(raw)
        assertEquals(6, loaded.ruleCount)
        assertEquals(4, loaded.logicalCount())
        val rules = loaded.byApp.getValue("app.a")
        val first = rules.first()
        val main = rules + loaded.global + first.copy(nativeSubscriptionId = 22L) +
            first.copy(nativeRuleIndex = 8, groupName = "renamed") + first.copy(pkg = "ignored").also { it.valid = false }
        val aux = listOf("aux:a", "aux:b").map { first.copy(nativeSourceKey = it) }
        val local = listOf(RuleSource.USER, RuleSource.LEARNED).map {
            first.copy(nativeSubscriptionId = null, nativeRuleIndex = null, source = it, pkg = "app.b")
        }
        val result = RuleInventory.count(main.asSequence(), aux.asSequence(), local.asSequence())
        assertEquals(RuleInventory(5, 2, 2, 1, mapOf("app.a" to 6, "app.b" to 2)), result)
        assertEquals(result.total, result.byApp.values.sum() + result.global)
    }

    @Test fun bundledDamaiSurvivesBrandFilteringAsItsOriginalCoordinateRule() {
        val raw = java.io.File("src/main/assets/gkd.json5").readText()
        val loaded = GkdNativeLoader.load(raw)
        val brand = kotlinx.serialization.json.Json.parseToJsonElement(
            java.io.File("src/main/assets/rules_brand.json").readText()) as kotlinx.serialization.json.JsonObject
        val metadata = brand.getValue("_sheepskip") as kotlinx.serialization.json.JsonObject
        val disabled = (metadata.getValue("disabledRuleIds") as kotlinx.serialization.json.JsonArray)
            .mapTo(hashSetOf()) { (it as kotlinx.serialization.json.JsonPrimitive).content }
        val remaining = loaded.byApp.values.flatten().filterNot { RuleRepository.isBrandDisabled(disabled, it.pkg, it) }
        val damai = remaining.filter { it.pkg == "cn.damai" && it.groupName == "开屏广告" }.single()
        assertEquals("gkd:cn.damai:0:0:0", damai.id)
        assertEquals("[vid=\"homepage_advert_pb\"]", damai.matchSelector)
        val sourceGroup = loaded.subscription.apps.single { it.id == "cn.damai" }.groups.single { it.key == 0 }
        assertEquals("clickCenter", sourceGroup.rules.single().action)
        assertEquals(1, sourceGroup.actionMaximum)
        val runtime = li.gkd.app.rule.RuleRuntime(now = { 10_000L })
        fun catalog(on: Boolean) = GkdExecutionCatalog(listOf(loaded.subscription), remaining, runtime,
            { null }, { _, model -> on && model.id == damai.id })
        val enabled = catalog(true)
        val selected = enabled.summary("cn.damai").appIdToRules.getValue("cn.damai").single()
        assertEquals(damai.id, enabled.identities[selected]?.id)
        assertTrue(catalog(false).summary("cn.damai").appIdToRules["cn.damai"].isNullOrEmpty())
        assertTrue("Unrelated subscription deny must remain", "gkd:com.xunmeng.pinduoduo:2:0:0" in disabled)
        assertFalse(remaining.any { it.id == "gkd:com.xunmeng.pinduoduo:2:0:0" })
    }

    @Test fun systemDefaultWhitelistUsesCachedPackageFlagsAndTheSameGlobalScopeAsCandidates() {
        val source = java.io.File("src/main/java/com/sheepskip/app/engine/RuleRepository.kt").readText()
        val policy = source.substringAfter("fun isDefaultWhitelistedSystemApp(")
            .substringBefore("@Volatile")
        assertTrue(policy.contains("val kinds = globalAppKind(pkg) ?: return false"))
        assertTrue(policy.contains("!hasAnyRule(pkg, emptyList(), emptyList())"))
        assertTrue(policy.contains("globalSplashRules.none { matchesGlobalSplashDefault(pkg, it, kinds) }"))
        assertTrue(source.contains("Intent.CATEGORY_LAUNCHER"))
        assertTrue(source.contains("GlobalSplashPolicy.defaultSystemAppAllowed"))
        assertTrue(source.contains("globalAppKinds.get(pkg)"))
        assertFalse(source.contains("}.getOrDefault(true)"))
        assertTrue(source.contains("ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP"))
        assertFalse(policy.contains("getInstalledApplications"))
        assertFalse(policy.contains("getRoot"))
    }

    @Test fun missingPackageBeforeInstallationIsNotCachedAsSystemWhitelist() {
        var installed: Pair<Boolean, Boolean>? = null
        var reads = 0
        val cache = PackageKindCache { reads++; installed }
        assertNull(cache.get("com.tencent.djcity"))
        assertNull(cache.get("com.tencent.djcity"))
        assertEquals(2, reads)
        installed = false to false
        assertEquals(false to false, cache.get("com.tencent.djcity"))
        assertEquals(false to false, cache.get("com.tencent.djcity"))
        assertEquals(3, reads)
        installed = true to false
        assertEquals(false to false, cache.get("com.tencent.djcity"))
        cache.clear()
        assertEquals(true to false, cache.get("com.tencent.djcity"))
        assertEquals(4, reads)
    }

    @Test fun onlyManualRuleIdsForTheirOwnPackageAreDeletable() {
        val manual = rule("user:test.app:1795700000000", "", -1).copy(source = RuleSource.USER)
        assertTrue(Store.isManualRule(manual))
        assertFalse(Store.isManualRule(manual.copy(pkg = "other.app")))
        assertFalse(Store.isManualRule(manual.copy(source = RuleSource.GKD)))
        assertFalse(Store.isManualRule(manual.copy(source = RuleSource.LEARNED)))
        assertFalse(Store.isManualRule(manual.copy(id = "user:splash:test.app")))
        assertFalse(Store.isManualRule(manual.copy(id = "user:test.app:imported")))
        assertFalse(Store.isManualRule(manual.copy(note = "开屏自动固化 · 文案")))
    }

    @Test fun downloadedGroupsReplaceByNameNotByNumericKeyAndKeepBrandRules() {
        val brand = rule("brand_safe", "同名组", 10)
        val unrelated = rule("other", "另一组", 10)
        val baseline = mutableListOf(brand, rule("old", "同名组", 1), unrelated)
        val downloaded = rule("new", "同名组", 99)

        assertEquals(1, RuleRepository.mergeSubscriptionRules(baseline, listOf(downloaded), setOf(brand.id)))
        assertEquals(listOf(brand, unrelated, downloaded), baseline)
    }

    @Test fun appScopesDoNotReplaceAnotherAppsSameGroup() {
        val first = mutableListOf(rule("first", "同名组", 1))
        val second = mutableListOf(rule("second", "同名组", 1, pkg = "other.app"))
        RuleRepository.mergeSubscriptionRules(first, listOf(rule("download", "同名组", 2)), emptySet())
        assertEquals(listOf("download"), first.map { it.id })
        assertEquals(listOf("second"), second.map { it.id })
    }

    @Test fun omittedAndUnnamedBaselineGroupsRemainIncremental() {
        val omitted = rule("omitted", "保留组", 2)
        val unnamed = rule("unnamed", "", -1)
        val baseline = mutableListOf(omitted, unnamed)
        RuleRepository.mergeSubscriptionRules(baseline, listOf(rule("new", "新增组", 2)), emptySet())
        assertEquals(listOf("omitted", "unnamed", "new"), baseline.map { it.id })
    }

    @Test fun downloadedIdentityCannotOverwriteABrandFix() {
        val brand = rule("brand_safe", "同名组", -1)
        val downloaded = brand.copy(matchSelector = "[text=\"错误落点\"]")
        val baseline = mutableListOf(brand)
        RuleRepository.mergeSubscriptionRules(baseline, listOf(downloaded), setOf(brand.id))
        assertEquals(listOf(brand), baseline)
    }

    @Test fun coldAndCachedBaselinesProduceTheSameDynamicLayers() {
        val brand = rule("brand_safe", "开屏广告", -1)
        val baseline = listOf(brand, rule("baseline", "开屏广告", 0), rule("retained", "其他组", 2))
        val downloaded = listOf(rule("downloaded", "开屏广告", 5), rule("unsafe", "新组", 6))
        val disabled = setOf("unsafe*")
        fun overlay(rules: List<Rule>): List<List<Any?>> {
            val merged = rules.toMutableList()
            RuleRepository.mergeSubscriptionRules(merged, downloaded, setOf(brand.id))
            merged.removeAll { RuleRepository.isBrandDisabled(disabled, "test.app", it) }
            return merged.map { listOf(it.id, it.pkg, it.groupName, it.groupKey, it.source, it.matchSelector, it.nativeSubscriptionId, it.nativeScopeId) }
        }
        val cold = overlay(baseline)
        val cached = overlay(cacheRoundTrip(baseline))
        assertEquals(cold.size, cached.size)
        assertEquals(cold, cached)
        assertEquals(listOf("brand_safe", "retained", "downloaded"), cold.map { it.first() })
    }

    @Test fun deletingOrSwitchingSubscriptionStartsFromTheBaselineCache() {
        val baseline = listOf(rule("baseline", "内置组", 0))
        val previousLoad = cacheRoundTrip(baseline)
        RuleRepository.mergeSubscriptionRules(previousLoad, listOf(rule("old_sub", "旧订阅独有组", 8)), emptySet())
        assertTrue(previousLoad.any { it.id == "old_sub" })

        val afterDelete = cacheRoundTrip(baseline)
        assertEquals(listOf("baseline"), afterDelete.map { it.id })
        val afterSwitch = cacheRoundTrip(baseline)
        RuleRepository.mergeSubscriptionRules(afterSwitch, listOf(rule("new_sub", "新订阅组", 8)), emptySet())
        assertEquals(listOf("baseline", "new_sub"), afterSwitch.map { it.id })
        assertFalse(afterSwitch.any { it.id == "old_sub" })
    }

    @Test fun brandDeniesRespectWildcardsLegacyAliasesAndAppScope() {
        val global = rule("gkd:global:-1:0:1", "全局组", -1, pkg = "")
            .copy(legacyDisableId = "gkd:global:0:0:1")
        assertTrue(RuleRepository.isBrandDisabled(setOf("gkd:global:0:*"), null, global))
        assertTrue(RuleRepository.isBrandDisabled(setOf("test.app|gkd:global:0:*"), "test.app", global))
        assertFalse(RuleRepository.isBrandDisabled(setOf("test.app|gkd:global:0:*"), "other.app", global))
        assertFalse(RuleRepository.isBrandDisabled(setOf("test.app|gkd:global:0:*"), null, global))
        assertFalse(RuleRepository.isBrandDisabled(setOf("gkd:global:0:0:0"), null, global))
    }

    @Test fun subscriptionUpdatesKeepGlobalExclusionsWithoutBroadeningUntouchedApplications() {
        fun load(version: Int, scope: String) = GkdNativeLoader.load("""{
            id:1,name:'测试',version:$version,globalGroups:[{
                key:0,name:'开屏广告-全局',$scope,rules:[{matches:'[text="跳过"]'}]
            }]}""").global
        val baseline = load(1, "apps:[{id:'excluded',enable:false}]")
        val downloaded = load(2, "matchAnyApp:false,apps:[{id:'allowed',enable:true},{id:'excluded',enable:false}]")
        fun merge(source: List<Rule>): List<Rule> = source.toMutableList().also {
            RuleRepository.mergeSubscriptionRules(it, downloaded, emptySet())
        }
        for (merged in listOf(merge(baseline), merge(cacheRoundTrip(baseline)))) {
            val rule = merged.single()
            assertFalse(rule.matchesGlobalApp("excluded", false, false))
            assertFalse(rule.matchesGlobalApp("ordinary", false, false))
            assertFalse(rule.matchesGlobalApp("system", true, false))
            assertTrue(rule.matchesGlobalApp("allowed", true, true))
        }
    }

    @Test fun supportedCategoryHeaderKeepsExistingDefaults() {
        val raw = """{id:1,name:'测试',version:1,categories:[
            {key:0,name:'开屏广告',enable:true},{key:1,name:'局部广告'}
        ],apps:[]}"""
        assertEquals(GkdNativeLoader.load(raw).categoryEnable, GkdNativeLoader.parseCategoriesHeader(raw))
        assertTrue(GkdNativeLoader.parseCategoriesHeader("").isEmpty())
    }

    @Test fun renamedGroupIsReplacedOnceInCacheModelsAndExecutionWhileSameNameOtherKeySurvives() {
        val old = GkdNativeLoader.load(subscription(667, 1, """
            {key:17,name:'旧名',rules:'[text="old"]'},
            {key:18,name:'新名',rules:'[text="other"]'}"""))
        val fresh = GkdNativeLoader.load(subscription(667, 2,
            """{key:17,name:'新名',rules:'[text="new"]'}"""))
        val base = old.byApp.getValue("test.app")
        for (models in listOf(base.toMutableList(), cacheRoundTrip(base))) {
            repeat(2) { RuleRepository.mergeSubscriptionRules(models, fresh.byApp.getValue("test.app"), emptySet()) }
            assertEquals(listOf(18, 17), models.map { it.groupKey })
            val graph = GkdExecutionCatalog(listOf(old.subscription, fresh.subscription), models,
                li.gkd.app.rule.RuleRuntime(now = { 10000L }), { null }, { _, _ -> true })
            val summary = graph.summary("test.app")
            assertEquals(2, summary.appIdToGroups.getValue("test.app").size)
            assertEquals(setOf(17, 18), summary.appIdToRules.getValue("test.app").map { graph.identities.getValue(it).groupKey }.toSet())
            assertFalse(models.any { it.matchSelector.contains("old") })
        }
    }

    @Test fun replacedGroupDoesNotHideAnAuxiliaryTargetOrResurrectAnEmptyGroup() {
        val old = GkdNativeLoader.load(subscription(667, 1, """{key:3,name:'old',rules:'[text="old"]'}"""))
        val fresh = GkdNativeLoader.load(subscription(667, 2, """{key:3,name:'new',rules:[]}"""))
        val aux = GkdNativeLoader.load(subscription(11, 1, """{key:8,name:'extra',rules:'[text="old"]'}"""))
        val inputs = listOf(old, fresh).map { RuleRepository.SourceSubscription("main", it.subscription) }
        val resolved = RuleRepository.resolvedSources(inputs).single().subscription
        assertEquals("new", resolved.apps.single().groups.single().name)
        val coverage = AuxCoverage().apply { add(resolved) }
        assertEquals(1, coverage.differences(aux.subscription).apps.size)
        val models = old.byApp.getValue("test.app")
        RuleRepository.mergeSubscriptionRules(models, emptyList(), emptySet(), 667L, fresh.subscription.apps.single().groups)
        assertTrue(models.isEmpty())
    }

    @Test fun ignoredDuplicateKeysCannotHideAuxiliaryRules() {
        val raw = GkdNativeLoader.load(subscription(667, 1, """
            {key:3,name:'primary',rules:[{key:2,matches:'[text="a"]'},{key:2,matches:'[text="b"]'}]},
            {key:3,name:'shadow',rules:'[text="c"]'}"""))
        val aux = GkdNativeLoader.load(subscription(1, 1, """
            {key:8,name:'extra',rules:[{matches:'[text="a"]'},{matches:'[text="b"]'},{matches:'[text="c"]'}]}"""))
        val sources = RuleRepository.resolvedSources(listOf(RuleRepository.SourceSubscription("main", raw.subscription)))
        assertEquals("primary", sources.single().subscription.apps.single().groups.single().name)
        val result = AuxCoverage().apply { add(sources.single().subscription) }.differences(aux.subscription)
        assertEquals(listOf("[text=\"b\"]", "[text=\"c\"]"), result.apps.single().groups.single().rules.map { it.matches!!.last() })
    }

    @Test fun filteringFirstAuxiliaryRuleDoesNotPromoteADuplicateKey() {
        val main = GkdNativeLoader.load(subscription(667, 1, """{key:3,name:'main',rules:'[text="a"]'}"""))
        val aux = GkdNativeLoader.load(subscription(12, 1, """
            {key:1,name:'extra',rules:[{key:9,matches:'[text="a"]'},{key:9,matches:'[text="b"]'}]},
            {key:1,name:'shadow',rules:'[text="c"]'}"""))
        val filtered = AuxCoverage().apply { add(main.subscription) }.differences(aux.subscription)
        assertTrue(filtered.apps.isEmpty())
    }

    @Test fun globalExclusionsPreserveAlternativeQuotaAndGlobalFlags() {
        val globals = GkdNativeLoader.load("""{id:1,name:'G',version:1,globalGroups:[
            {key:3,name:'开屏广告',rules:[{anyMatches:['[text="a"]','[text="b"]']}]}]}""").global
        val changed = globals.map { it.withGlobalExclusions(setOf("app.a")) }
        assertEquals(2, changed.size)
        assertTrue(changed.all { it.isGlobal && it.nativeGlobalExcludedApps == setOf("app.a") })
        assertEquals(globals.first().isGlobalSplash, changed.first().isGlobalSplash)
        changed.first().actionCount = 1
        assertEquals(1, changed.last().actionCount)
        assertSame(changed.first(), changed.first().withGlobalExclusions(setOf("app.a")))
    }

    @Test fun incrementalUpdatesUseFirstNonemptyAppAndFirstGroupLikeNativeParser() {
        val old = subscription(667, 1, """{key:2,name:'retained',rules:'[text="r"]'}""")
        val fresh = """{id:667,name:'next',version:2,apps:[{id:'test.app',groups:[]},
            {id:'test.app',groups:[{key:1,name:'first',rules:'[text="a"]'},{key:1,name:'shadow',rules:'[text="b"]'}]},
            {id:'test.app',groups:{key:3,name:'ignored',rules:'[text="c"]'}}]}"""
        val merged = SubscriptionClient.mergeAuxIncremental(old, fresh, 667)
        val actual = GkdNativeLoader.load(merged.text).byApp.getValue("test.app")
        assertEquals(listOf("first", "retained"), actual.map { it.groupName })
        assertEquals(merged.text, SubscriptionClient.mergeAuxIncremental(merged.text, fresh, 667).text)
    }

    @Test fun numericKeysNeverReplaceUnrelatedSourcesOrBrandModels() {
        val base = rule("old", "原组", 7).copy(nativeSubscriptionId = 667L)
        val brand = rule("brand", "新组", 7).copy(nativeSubscriptionId = GkdRuleDocument.BUILTIN_ID)
        val next = rule("new", "新组", 7).copy(nativeSubscriptionId = 668L)
        val models = mutableListOf(base, brand)
        RuleRepository.mergeSubscriptionRules(models, listOf(next), setOf(brand.id))
        assertEquals(listOf(base, brand, next), models)
    }

    @Test fun omittedAppsAndSingletonGroupsSurviveRepeatedMainAndAuxUpdates() {
        val old = """{id:1,name:'old',version:1,apps:[
            {id:'a',groups:{key:1,name:'A',rules:'[text="a"]'}},
            {id:'b',groups:[{key:1,name:'B',rules:'[text="b"]'}]}]}"""
        val fresh = """{id:1,name:'new',version:2,apps:[
            {id:'a',groups:{key:2,name:'C',rules:'[text="c"]'}}]}"""
        withSubscriptionFile { file ->
            file.writeText(old)
            repeat(2) {
                val result = SubscriptionClient.mergeIncremental(file, fresh)
                val parsed = GkdNativeLoader.load(result.text)
                assertEquals(setOf("a", "b"), parsed.byApp.keys)
                assertEquals(listOf(2, 1), parsed.byApp.getValue("a").map { it.groupKey })
                assertEquals(3, parsed.ruleCount)
                assertEquals(result.text, SubscriptionClient.mergeAuxIncremental(file.readText(), fresh, 1).text)
                file.writeText(result.text)
            }
        }
    }

    @Test fun globalOnlyUpdateRetainsAppsButUsesNewGlobalDefinitions() {
        withSubscriptionFile { file ->
            file.writeText(subscription(1, 1, """{key:1,name:'app',rules:'[text="a"]'}"""))
            val fresh = """{id:1,name:'new',version:2,globalGroups:[{key:2,name:'G',rules:[{matches:'[text="g"]'}]}]}"""
            val merged = GkdNativeLoader.load(SubscriptionClient.mergeIncremental(file, fresh).text)
            assertEquals(1, merged.byApp.size)
            assertEquals("G", merged.global.single().groupName)
            assertEquals(2, merged.version)
        }
    }

    @Test fun sameSubscriptionKeepsExistingGroupKeyIncrementalPolicy() {
        withSubscriptionFile { file ->
            file.writeText(subscription(1, 1, """
                {key:7,name:'旧组名',rules:'[text=\"old\"]'},
                {key:8,name:'保留组',rules:'[text=\"kept\"]'}
            """))
            val merged = SubscriptionClient.mergeIncremental(file, subscription(1, 2, """
                {key:7,name:'重命名组',rules:'[text=\"new\"]'}
            """))
            val loaded = GkdNativeLoader.load(merged.text)
            assertEquals(1L, loaded.subscriptionId)
            assertEquals(2, loaded.version)
            assertEquals(listOf(7, 8), loaded.byApp.getValue("test.app").map { it.groupKey })
            assertEquals(listOf("重命名组", "保留组"), loaded.byApp.getValue("test.app").map { it.groupName })
            assertEquals(1, merged.replaced)
            assertEquals(1, merged.kept)
        }
    }

    @Test fun validJson5CommentBesideGroupKeyDoesNotLoseRetainedGroups() {
        withSubscriptionFile { file ->
            val old = subscription(1, 1, """
                {key:7/* 保留原分组编号 */,name:'旧组名',rules:'[text="old"]'},
                {key:8/* 下次未下发 */,name:'保留组',rules:'[text="kept"]'},
            """)
            file.writeText(old)
            assertEquals(listOf(7, 8), GkdNativeLoader.load(old).byApp.getValue("test.app").map { it.groupKey })
            val fresh = subscription(1, 2, """{key:7,name:'新组名',rules:'[text="new"]'}""")
            val merged = SubscriptionClient.mergeIncremental(file, fresh)
            val groups = GkdNativeLoader.load(merged.text).byApp.getValue("test.app")
            assertEquals(listOf(7 to "新组名", 8 to "保留组"), groups.map { it.groupKey to it.groupName })
            assertEquals(1, merged.replaced)
            assertEquals(1, merged.kept)
        }
    }

    @Test fun anotherSubscriptionCannotInheritOldSourceGroups() {
        withSubscriptionFile { file ->
            file.writeText(subscription(1, 9, """
                {key:8,name:'旧源同key',rules:'[text="old"]'},
                {key:9,name:'旧源独有',rules:'[text="stale"]'}
            """))
            val fresh = subscription(2, 1, "{key:8,name:'新源',rules:'[text=\"new\"]'}")
            val merged = SubscriptionClient.mergeIncremental(file, fresh)
            assertEquals(fresh, merged.text)
            val loaded = GkdNativeLoader.load(merged.text)
            assertEquals(2L, loaded.subscriptionId)
            assertEquals(listOf("新源"), loaded.byApp.getValue("test.app").map { it.groupName })
        }
    }

    @Test fun repeatedSubscriptionMergeDoesNotAccumulateRules() {
        withSubscriptionFile { file ->
            file.writeText(subscription(1, 1, "{key:8,name:'保留组',rules:'[text=\"kept\"]'}"))
            val fresh = subscription(1, 2, "{key:7,name:'新组',rules:'[text=\"new\"]'}")
            val first = SubscriptionClient.mergeIncremental(file, fresh)
            file.writeText(first.text)
            val second = SubscriptionClient.mergeIncremental(file, fresh)
            fun identities(text: String) = GkdNativeLoader.load(text).byApp.getValue("test.app")
                .map { Triple(it.id, it.groupName, it.matchSelector) }
            assertEquals(identities(first.text), identities(second.text))
            assertEquals(2, identities(second.text).size)
            val runtime = mutableListOf(rule("baseline", "新组", 0))
            val download = GkdNativeLoader.load(fresh).byApp.getValue("test.app")
            RuleRepository.mergeSubscriptionRules(runtime, download, emptySet())
            val once = runtime.map { it.id }
            RuleRepository.mergeSubscriptionRules(runtime, download, emptySet())
            assertEquals(once, runtime.map { it.id })
        }
    }

    @Test fun onlyNewerDownloadsOfTheSameSourceCanOverrideTheBundle() {
        val bundle = SubscriptionClient.Identity(667L, 651)
        fun overrides(id: Long, version: Int) =
            SubscriptionClient.canOverrideBundled(SubscriptionClient.Identity(id, version), bundle)
        assertFalse(overrides(667L, 646))
        assertFalse(overrides(667L, 651))
        assertTrue(overrides(667L, 652))
        assertTrue(overrides(668L, 1))
        assertTrue(SubscriptionClient.canOverrideBundled(bundle, null))
    }

    @Test fun subscriptionFileIdentityAndVersionMustMatchBeforeSettingsChange() {
        withSubscriptionFile { file ->
            file.writeText(subscription(2, 3, "{key:7,name:'组',rules:'[text=\"new\"]'}"))
            SubscriptionClient.validateSubscriptionFile(file, 2L, 3)
            assertThrows(IllegalStateException::class.java) { SubscriptionClient.validateSubscriptionFile(file, 1L, 3) }
            assertThrows(IllegalStateException::class.java) { SubscriptionClient.validateSubscriptionFile(file, 2L, 2) }
        }
    }

    @Test fun baselineCacheAndBrandFilteringNeverCaptureRuntimeUserDisables() {
        val source = java.io.File("src/main/java/com/sheepskip/app/engine/RuleRepository.kt").readText()
        val cold = source.substringAfter("val tBrand =").substringBefore("private fun loadDynamicLayers")
        assertTrue(cold.indexOf("RuleCache.write(") in 0 until cold.indexOf("loadDynamicLayers()"))
        val dynamic = source.substringAfter("private fun loadDynamicLayers()").substringBefore("/** 优先读本地")
        assertTrue(dynamic.indexOf("loadSubscriptionLayer(") in 0 until dynamic.indexOf("applyDisabledRuleIds()"))
        assertTrue(dynamic.indexOf("applyDisabledRuleIds()") < dynamic.indexOf("loadLocalLayer()"))
        val brandFilter = source.substringAfter("private fun applyDisabledRuleIds()").substringBefore("private fun readLocalRules()")
        assertFalse(brandFilter.contains("userDisabled"))
        assertFalse(brandFilter.contains("isDisabledFor("))
        val client = java.io.File("src/main/java/com/sheepskip/app/engine/SubscriptionClient.kt").readText()
        val update = client.substringAfter("fun refreshOne(").substringBefore("settings.subUpdatedAt")
        assertTrue(update.indexOf("commitMain(") in 0 until update.indexOf("settings.subId"))
    }

    @Test fun historyRestoresBundledUpgradeOnceAfterSwitchInExecutionCatalog() {
        val base = GkdNativeLoader.load(subscription(667, 665, """
            {key:1,name:'同名',rules:'[text="obsolete"]'},
            {key:2,name:'随包',rules:'[text="baseline"]'}""")).subscription
        val file = directory.root.resolve("gkd_subscription.json5")
        val bundled = SubscriptionClient.Identity(667, 665)
        SubscriptionClient.commitMain(file, subscription(667, 670, """
            {key:1,name:'同名',rules:{anyMatches:['[text="shared"]','[text="update"]']}}"""), bundled)
        SubscriptionClient.commitMain(file, subscription(900, 10,
            """{key:1,name:'同名',rules:'[text="shared"]'}"""), bundled)
        val current = GkdNativeLoader.load(file.readText())
        val archived = GkdNativeLoader.load(SubscriptionClient.historyFile(file, 667).readText()).subscription
        val coverage = AuxCoverage().apply { add(current.subscription) }
        val history = RuleRepository.bundledHistory(base, archived, coverage)
        assertEquals(670, history.version)
        assertEquals("gkd:test.app:1:0:1", history.byApp.getValue("test.app").single { it.groupKey == 1 }.legacyDisableId)
        val sources = listOf(RuleRepository.SourceSubscription("main", current.subscription),
            RuleRepository.SourceSubscription("main", history.subscription, true))
        val models = current.byApp.getValue("test.app") + history.byApp.getValue("test.app")
        val graph = GkdExecutionCatalog(RuleRepository.resolvedSources(sources), models,
            li.gkd.app.rule.RuleRuntime(now = { 10_000L }), { null }, { _, _ -> true })
        val executed = graph.summary("test.app").appIdToRules.getValue("test.app").map { graph.identities.getValue(it) }
        assertEquals(listOf("[text=\"shared\"]", "[text=\"baseline\"]", "[text=\"update\"]"), executed.map { it.matchSelector })
        assertEquals(3, executed.toSet().size)
        coverage.add(history.subscription)
        assertEquals(0, RuleRepository.bundledHistory(base, archived, coverage).ruleCount)
    }

    @Test fun historyRetainsOriginalNegativeGroupAliasAndRepeatedBranchPositions() {
        val current = GkdNativeLoader.load(subscription(901, 1, """{key:1,name:'new',rules:'A'}"""))
        val old = GkdNativeLoader.load(subscription(900, 1, """
            {key:-1,name:'fallback',rules:{anyMatches:['A','B','B']}},
            {key:0,name:'explicit',rules:'A'}"""))
        val rules = AuxCoverage().apply { add(current.subscription) }.history(old.subscription).byApp.getValue("test.app")
        assertEquals(listOf("history:900:gkd:test.app:-1:0:1", "history:900:gkd:test.app:-1:0:2"), rules.map { it.id })
        assertTrue(RuleRepository.isBrandDisabled(setOf("gkd:test.app:0:0:1"), "test.app", rules.first()))
        assertFalse(RuleRepository.isBrandDisabled(setOf("gkd:test.app:0:0:1"), "test.app", rules.last()))
        rules.first().actionCount = 1
        assertEquals(1, rules.last().actionCount)
    }

    @Test fun historyKeepsDistinctTargetsAndOriginalBranchIdsInExecutionCatalog() {
        val current = GkdNativeLoader.load(subscription(901, 1,
            """{key:1,name:'同名',rules:[{matches:'[text="a"]'}]}"""))
        val old = GkdNativeLoader.load(subscription(900, 2, """
            {key:1,name:'同名',rules:[{matches:'[text="a"]'},
                {anyMatches:['[text="a"]','[text="b"]'],activityIds:['.One']},
                {anyMatches:['[text="a"]','[text="b"]'],activityIds:['.Two']}]},
            {key:3,name:'另一个名字',rules:'[text="a"]'}"""))
        val coverage = AuxCoverage().apply { add(current.subscription) }
        val history = coverage.history(old.subscription)
        val rules = history.byApp.getValue("test.app")
        assertEquals(listOf("gkd:test.app:1:1:1", "gkd:test.app:1:2:1"), rules.map { it.legacyDisableId })
        assertEquals(listOf(0, 1), rules.map { it.nativeRuleIndex })
        assertEquals(2, rules.toSet().size)
        val sources = listOf(RuleRepository.SourceSubscription("main", current.subscription),
            RuleRepository.SourceSubscription("main", history.subscription, historical = true))
        val models = current.byApp.getValue("test.app") + rules
        fun selected(deny: Set<String>): List<String> {
            val catalog = GkdExecutionCatalog(RuleRepository.resolvedSources(sources), models,
                li.gkd.app.rule.RuleRuntime(now = { 10_000L }), { null },
                { pkg, model -> !RuleRepository.isBrandDisabled(deny, pkg, model) })
            return catalog.summary("test.app").appIdToRules.getValue("test.app").map { catalog.identities.getValue(it).id }
        }
        assertEquals(models.map { it.id }, selected(emptySet()))
        assertEquals(listOf(models.first().id, rules.last().id), selected(setOf("test.app|gkd:test.app:1:1:*")))
        coverage.add(history.subscription)
        assertEquals(0, coverage.history(old.subscription).ruleCount)
    }

    @Test fun historyDoesNotDropDisjointGlobalScopesOrBroadenAnExcludedApp() {
        fun source(id: Int, pkg: String) = GkdNativeLoader.load("""{id:$id,name:'g',version:1,globalGroups:[
            {key:1,name:'全局',matchAnyApp:false,apps:[{id:'$pkg',activityIds:['.Home']}],rules:[{matches:'[text="x"]'}]}]}""")
        val active = source(901, "one.app")
        val index = AuxCoverage().apply { add(active.subscription) }
        assertEquals(0, index.history(source(900, "one.app").subscription).ruleCount)
        val other = index.history(source(900, "two.app").subscription)
        assertEquals(1, other.global.size)
        val old = GkdNativeLoader.load("""{id:902,name:'old',version:1,
            apps:[{id:'test.app',groups:{key:2,name:'专属',rules:'[text="a"]'}}],globalGroups:[
            {key:9,name:'开屏广告',disableIfAppGroupMatch:'专属',apps:[{id:'test.app',activityIds:['.Home']}],
             rules:[{matches:'[text="close"]'}]}]}""")
        index.add(GkdNativeLoader.load(subscription(901, 2, """{key:2,name:'新',rules:'[text="a"]'}""")).subscription)
        val diff = index.history(old.subscription)
        assertTrue(diff.byApp.isEmpty())
        assertEquals(setOf("test.app"), diff.global.single().nativeGlobalExcludedApps)
        assertEquals(old.subscription.globalGroups.single().apps, diff.subscription.globalGroups.single().apps)
        val graph = GkdExecutionCatalog(listOf(RuleRepository.SourceSubscription("main", diff.subscription, true)),
            diff.global, li.gkd.app.rule.RuleRuntime(now = { 10_000L }), { null }, { _, _ -> true })
        assertFalse(graph.summary("test.app").globalRules.single().matchActivity("test.app", "test.app.Home"))
    }

    @Test fun historyWithdrawsBrokenGlobalChainsWithoutRemovingUnrelatedBranches() {
        fun raw(id: Int, groups: String) = GkdNativeLoader.load("""{id:$id,name:'g',version:1,globalGroups:[$groups]}""").subscription
        val index = AuxCoverage().apply { add(raw(901, """{key:1,name:'A',rules:[{matches:'A'}]}""")) }
        val old = raw(900, """{key:1,name:'B',rules:[{key:1,matches:'A'},{key:2,matches:'B',preKeys:[1]},
            {key:3,matches:'C',actionCdKey:2},{key:4,matches:'D',actionMaximumKey:3}]},
            {key:2,name:'C',scopeKeys:[1],rules:[{preKeys:[4],matches:'E'}]},
            {key:3,name:'D',rules:[{anyMatches:['A','F']}]}""")
        val kept = index.history(old).global.single()
        assertEquals("F", kept.matchSelector)
        assertEquals("gkd:global:3:0:1", kept.legacyDisableId)
        assertTrue(kept.isGlobal)
    }

    @Test fun sameSourceGlobalGroupsMergeByKeyAndStayIdempotent() {
        val old = """{id:900,name:'g',version:1,globalGroups:[{key:1,name:'old',rules:[{matches:'A'}]},
            {key:2,name:'retained',apps:[{id:'test.app',enable:false}],rules:[{matches:'B'}]}]}"""
        val next = """{id:900,name:'g',version:2,globalGroups:[{key:1,name:'new',rules:[{matches:'C'}]}]}"""
        val merged = SubscriptionClient.mergeAuxIncremental(old, next, 900)
        val models = GkdNativeLoader.load(merged.text).global
        assertEquals(listOf("C", "B"), models.map { it.matchSelector })
        assertTrue("test.app" in models.last().disabledApps)
        assertEquals(merged.text, SubscriptionClient.mergeAuxIncremental(merged.text, next, 900).text)
    }

    @get:org.junit.Rule val directory = org.junit.rules.TemporaryFolder()

    @Test fun switchesRestoreOwnBaseWithoutDowngradeAndCanReturnToBundle() {
        val file = directory.root.resolve("gkd_subscription.json5")
        val bundled = SubscriptionClient.Identity(667, 665)
        fun commit(id: Int, version: Int, key: Int) = SubscriptionClient.commitMain(file, subscription(id, version,
            """{key:$key,name:'group$key',rules:'[text="$id-$key"]'}"""), bundled)
        fun keys() = GkdNativeLoader.load(file.readText()).byApp.getValue("test.app").map { it.groupKey }.sorted()
        commit(900, 10, 1)
        commit(901, 1, 2)
        assertEquals(listOf(2), keys())
        assertEquals(11, commit(900, 11, 3).version)
        assertEquals(listOf(1, 3), keys())
        repeat(2) {
            commit(902, 2, 4)
            assertEquals(1, commit(901, 1, 2).version)
            assertEquals(listOf(2), keys())
            assertEquals(11, commit(900, 9, 5).version)
            assertEquals(listOf(1, 3), keys())
        }
        val result = commit(667, 664, 6)
        assertTrue(result.updated)
        assertEquals(665, result.version)
        assertFalse(file.exists())
        directory.root.resolve("gkd_subscription_900.json5.tmp").writeText("interrupted")
        assertEquals(listOf(900L, 901L, 902L), SubscriptionClient.historyFiles(file).map { it.first }.sorted())
        assertFalse(commit(667, 665, 6).updated)
        assertEquals(11, commit(900, 10, 1).version)
        assertEquals(listOf(1, 3), keys())
    }

    @Test fun badHistoryOrFailedCommitNeverReplacesActiveFile() {
        val file = directory.root.resolve("gkd_subscription.json5")
        val group = """{key:1,name:'popup',rules:'[text="close"]'}"""
        val original = subscription(900, 2, group)
        file.writeText(original)
        val wrong = SubscriptionClient.historyFile(file, 901)
        wrong.writeText(original)
        fun reject(id: Int) {
            assertTrue(runCatching { SubscriptionClient.commitMain(file, subscription(id, 1, group), null) }.isFailure)
            assertEquals(original, file.readText())
        }
        reject(901)
        wrong.writeText("{")
        reject(901)
        val blocked = directory.newFolder("gkd_subscription_900.json5.tmp")
        blocked.resolve("keep").writeText("blocked")
        reject(902)
    }

    @Test fun interruptionAfterArchiveLeavesOneUsableActiveCopy() {
        val file = directory.root.resolve("gkd_subscription.json5")
        val group = """{key:1,name:'popup',rules:'[text="close"]'}"""
        val original = subscription(900, 2, group)
        file.writeText(original)
        directory.newFolder("${file.name}.tmp").resolve("keep").writeText("blocked")
        assertTrue(runCatching { SubscriptionClient.commitMain(file, subscription(901, 1, group), null) }.isFailure)
        assertEquals(original, file.readText())
        assertEquals(original, SubscriptionClient.historyFile(file, 900).readText())
    }

    private fun subscription(id: Int, version: Int, groups: String) =
        """{id:$id,name:'测试',version:$version,apps:[{id:'test.app',groups:[$groups]}]}"""

    private fun withSubscriptionFile(block: (java.io.File) -> Unit) {
        val file = java.io.File.createTempFile("repository-layer-", ".json5")
        try { block(file) } finally { file.delete() }
    }

    private fun rule(id: String, group: String, key: Int, pkg: String = "test.app") = Rule(
        id = id, source = RuleSource.GKD, category = RuleCategory.POPUP, pkg = pkg,
        matchSelector = "[text=\"$id\"]", groupName = group, groupKey = key,
    )

    private fun cacheRoundTrip(rules: List<Rule>): MutableList<Rule> {
        val write = RuleCache::class.java.getDeclaredMethod(
            "writeRuleList", DataOutputStream::class.java, List::class.java,
        ).apply { isAccessible = true }
        val read = RuleCache::class.java.getDeclaredMethod(
            "readRuleList", DataInputStream::class.java,
        ).apply { isAccessible = true }
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { write.invoke(RuleCache, it, rules) }
        return DataInputStream(ByteArrayInputStream(bytes.toByteArray())).use { stream ->
            val restored = (read.invoke(RuleCache, stream) as List<*>).filterIsInstance<Rule>().toMutableList()
            assertEquals(rules.size, restored.size)
            assertEquals(-1, stream.read())
            restored
        }
    }
}
