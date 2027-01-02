package com.sheepskip.app.engine

import com.sheepskip.app.data.Store
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import org.junit.Assert.*
import org.junit.Test

class RepositoryLayerTest {
    @Test fun hykbSplashTargetsOnlyVisibleCountdownInsideSkipView() {
        val pkg = "com.xmcy.hykb"
        val activity = "$pkg.app.ui.splash.SplashActivity"
        val brand = GkdRuleDocument.load(GkdRuleDocument.parse(
            java.io.File("src/main/assets/rules_brand.json").readText()), RuleSource.GKD)
        val model = brand.models.single { it.pkg == pkg }
        assertEquals(RuleCategory.SPLASH, model.category)
        assertNull(model.position)
        assertFalse(model.learnedRegion)
        assertEquals(1, model.actionMax)
        val graph = GkdExecutionCatalog(emptyList(), emptyList(), li.gkd.app.rule.RuleRuntime(now = { 10000L }),
            { null }, { _, _ -> true }, nativeDocuments = listOf(brand))
        val rule = graph.summary(pkg).appIdToRules.getValue(pkg).single()
        assertEquals("clickCenter", rule.parameters.action)
        assertTrue(rule.matchActivity(pkg, activity))
        assertFalse(rule.matchActivity(pkg, "$pkg.app.ui.main.MainActivity"))
        assertFalse(rule.matchActivity("other.app", null))
        val local = GkdRuleDocument.load(GkdRuleDocument.merge(GkdRuleDocument.empty(), GkdRuleDocument.parse(
            """{id:1,name:'local',version:1,apps:[{id:'$pkg',groups:[{key:0,name:'本地补充',rules:[{
                key:513467151,matches:'[vid="skip"]',_sheepskip:{id:'${model.id}',source:'LEARNED'}
            }]}]}]}""")))
        val combined = GkdExecutionCatalog(emptyList(), emptyList(), li.gkd.app.rule.RuleRuntime(now = { 10000L }),
            { null }, { _, _ -> true }, nativeDocuments = listOf(brand, local))
        val selected = combined.summary(pkg).appIdToRules.getValue(pkg).single()
        assertEquals(GkdRuleDocument.LOCAL_ID, selected.subsItem.id)
        fun targets(page: com.sheepskip.app.ai.AiSnapshot): Set<Int> {
            val adapter = com.sheepskip.app.ai.AiSnapshotAdapter(page)
            val selector = checkNotNull(SelectorCache.compile(model.matchSelector))
            val ids = page.nodes.mapNotNull { selector.match(it, adapter)?.id }.toSet()
            val actual = li.gkd.app.matching.query.matchRuleSelectors(rule, adapter.root, { adapter.root }, { node, s ->
                li.gkd.app.matching.query.querySingleSelector(node, s, { adapter.root }, adapter, rule.matchOptions, true)
            })
            assertEquals(ids.singleOrNull(), actual?.id)
            return ids
        }
        fun sample(text: String, parent: String = "skip_view", child: String = "skip",
                   visible: Boolean = true, clickable: Boolean = true) =
            kotlinx.serialization.json.Json.decodeFromString<com.sheepskip.app.ai.AiSnapshot>("""{
                "appId":"$pkg","activityId":"$activity","nodes":[
                {"id":0,"pid":-1,"attr":{"name":"android.widget.FrameLayout","vid":"$parent","id":"$pkg:id/$parent","clickable":$clickable,"visibleToUser":true,"childCount":1,"index":0}},
                {"id":1,"pid":0,"attr":{"name":"android.widget.TextView","vid":"$child","id":"$pkg:id/$child","text":"$text","visibleToUser":$visible,"childCount":0,"index":0}}]}
            """)
        for (n in 0..5) assertEquals(setOf(1), targets(sample("跳过 $n")))
        assertTrue(targets(sample("跳过 4", parent = "bottom_button")).isEmpty())
        assertTrue(targets(sample("跳过 4", child = "text_view")).isEmpty())
        assertTrue(targets(sample("跳过 4", visible = false)).isEmpty())
        assertTrue(targets(sample("跳过 4", clickable = false)).isEmpty())
        for (text in listOf("马上了解· 1月新游清单", "跳过", "跳过 5 秒后进入"))
            assertTrue(targets(sample(text)).isEmpty())
        System.getenv("SHEEPSKIP_HYKB_REPLAY_ZIP")?.let { path ->
            val saved = java.util.zip.ZipFile(path).use { zip ->
                zip.getInputStream(checkNotNull(zip.getEntry("snapshot.json"))).bufferedReader().use {
                    kotlinx.serialization.json.Json.parseToJsonElement(it.readText()) as kotlinx.serialization.json.JsonObject
                }
            }
            val page = kotlinx.serialization.json.Json.decodeFromString<com.sheepskip.app.ai.AiSnapshot>(saved.getValue("tree").toString())
            assertEquals(22, page.nodes.size)
            assertEquals(setOf(8), targets(page))
            println("HYKB snapshot replay passed, only target 8 of 22 nodes")
        }
    }

    @Test fun caihongDedicatedSplashRejectsTheObservedPlaceholderAndUsesNodeOnlyDelay() = kotlinx.coroutines.runBlocking {
        val loaded = GkdRuleDocument.load(GkdRuleDocument.parse(
            java.io.File("src/main/assets/rules_brand.json").readText()), RuleSource.GKD)
        val model = loaded.models.single { it.id == "brand_caihong_numeric_splash_skip" }
        assertEquals("com.ddyc.lotterytool", model.pkg)
        assertEquals("", model.groupDesc)
        assertEquals(500L, model.actionDelayMs)
        assertEquals(1, model.actionMax)
        assertNull(model.position)
        assertFalse(model.learnedRegion)
        val selector = checkNotNull(SelectorCache.compile(model.matchSelector))
        fun target(text: String, visible: Boolean = true, name: String = "android.widget.TextView") =
            com.sheepskip.app.ai.AiSnapshotNode(1, -1, kotlinx.serialization.json.buildJsonObject {
                put("text", kotlinx.serialization.json.JsonPrimitive(text))
                put("name", kotlinx.serialization.json.JsonPrimitive(name))
                put("visibleToUser", kotlinx.serialization.json.JsonPrimitive(visible))
                put("childCount", kotlinx.serialization.json.JsonPrimitive(0))
            })
        fun matches(text: String, visible: Boolean = true, name: String = "android.widget.TextView"): Boolean {
            val node = target(text, visible, name)
            val page = com.sheepskip.app.ai.AiSnapshot(model.pkg, null, listOf(node))
            return selector.match(node, com.sheepskip.app.ai.AiSnapshotAdapter(page)) != null
        }
        for (n in 0..5) assertTrue("real countdown $n", matches("跳过 $n"))
        for (fake in listOf(" 跳过 ", "跳过", "跳过广告", "点击跳过", "跳过 5 秒后进入", "广告 5"))
            assertFalse("placeholder or other text $fake", matches(fake))
        assertFalse(matches("跳过 5", false))
        assertFalse(matches("跳过 5", name = "android.widget.ImageView"))
        var clock = 10_000L
        val graph = GkdExecutionCatalog(emptyList(), emptyList(), li.gkd.app.rule.RuleRuntime(now = { clock }),
            { null }, { _, r -> r.id == model.id }, nativeDocuments = listOf(loaded))
        val raw = graph.summary(model.pkg).appIdToRules.getValue(model.pkg).single()
        assertEquals("clickNode", raw.parameters.action)
        assertEquals(li.gkd.app.rule.ResetMatchType.App, raw.parameters.resetMatchType)
        assertEquals(15000L, raw.parameters.matchTime)
        assertTrue(raw.matchActivity(model.pkg, model.pkg + ".module.startup.StartupActivity"))
        assertFalse(raw.matchActivity(model.pkg, model.pkg + ".module.main.MainActivity"))
        assertFalse(raw.matchActivity("other.app", null))
        assertTrue("native unknown activity semantics retained", raw.matchActivity(model.pkg, null))
        val snapshot = li.gkd.app.matching.ForegroundRuleSnapshot(li.gkd.app.rule.TopActivity(model.pkg), false,
            graph.summary(model.pkg))
        var currentText = " 跳过 "
        var nodeId = 1
        val actions = arrayListOf<Int>()
        val delays = arrayListOf<Long>()
        val nodes = object : li.gkd.app.matching.query.RuleQueryNodes<Int> {
            override suspend fun root() = 0
            override fun appId(node: Int) = model.pkg
            override suspend fun refresh(node: Int) = node
            override suspend fun match(rule: li.gkd.app.rule.ResolvedRule, node: Int): Int? =
                if (matches(currentText)) nodeId else null
            override suspend fun perform(rule: li.gkd.app.rule.ResolvedRule, node: Int): li.gkd.app.model.ActionResult {
                actions.add(node)
                return li.gkd.app.model.ActionResult("clickNode", true)
            }
        }
        suspend fun query() = li.gkd.app.matching.query.queryRules(
            li.gkd.app.matching.MatchWork(1, li.gkd.app.matching.input.MatchTimingPolicy(),
                li.gkd.app.matching.diagnostics.MatchDiagnostics()) { true }, snapshot, nodes, null, false,
            { true }, { _, _, delay -> delays.add(delay) }, {}, { r, _, _ -> r.trigger() })
        query()
        assertTrue(delays.isEmpty())
        currentText = "跳过 5"
        query()
        assertEquals(listOf(500L), delays)
        assertTrue(actions.isEmpty())
        clock += 499
        query()
        assertTrue(actions.isEmpty())
        clock++
        currentText = " 跳过 "
        query()
        assertTrue("old target is never clicked after it disappears", actions.isEmpty())
        currentText = "跳过 4"
        nodeId = 2
        query()
        assertEquals(listOf(2), actions)
        assertEquals(li.gkd.app.rule.RuleStatus.ActionLimitReached, raw.status)
    }

    @Test fun caihongBrandTakeoverStopsEveryGlobalSplashBranchOnlyForItsOwnPackage() {
        val loaded = GkdNativeLoader.load(java.io.File("src/main/assets/gkd.json5").readText())
        val brand = GkdRuleDocument.load(GkdRuleDocument.parse(
            java.io.File("src/main/assets/rules_brand.json").readText()), RuleSource.GKD)
        val metadata = brand.document.getValue("_sheepskip") as kotlinx.serialization.json.JsonObject
        val disabled = (metadata.getValue("disabledRuleIds") as kotlinx.serialization.json.JsonArray)
            .mapTo(hashSetOf()) { (it as kotlinx.serialization.json.JsonPrimitive).content }
        val pkg = "com.ddyc.lotterytool"
        val global = loaded.global.filter { it.groupKey == 0 }
        assertTrue(global.isNotEmpty())
        assertTrue(global.all { RuleRepository.isBrandDisabled(disabled, pkg, it) })
        assertTrue(global.none { RuleRepository.isBrandDisabled(disabled, "other.app", it) })
        assertTrue(loaded.byApp.getValue(pkg).none { RuleRepository.isBrandDisabled(disabled, pkg, it) })
        val graph = GkdExecutionCatalog(listOf(loaded.subscription), loaded.global + loaded.byApp.values.flatten(),
            li.gkd.app.rule.RuleRuntime(now = { 10_000L }), { null },
            { app, model -> !RuleRepository.isBrandDisabled(disabled, app, model) }, nativeDocuments = listOf(brand))
        assertTrue(graph.summary(pkg).globalRules.none { it.g.group.key == 0 })
        assertTrue(graph.summary("other.app").globalRules.any { it.g.group.key == 0 })
        val dedicated = graph.summary(pkg).appIdToRules.getValue(pkg).single {
            graph.identities[it]?.id == "brand_caihong_numeric_splash_skip"
        }
        assertEquals(500L, dedicated.actionDelay)
        assertEquals("clickNode", dedicated.parameters.action)
    }

    private val hongguoPrompt = "[text=\"上滑继续观看短剧\" || text=\"上滑继续观看剧集\" || text=\"上滑继续看短剧\" || desc=\"上滑继续观看短剧\" || desc=\"上滑继续观看剧集\" || desc=\"上滑继续看短剧\"][visibleToUser=true]"

    private fun loadedBundled(): GkdNativeLoader.Loaded {
        val raw = li.gkd.app.subscription.RawSubscriptionParser.parse(
            java.io.File("src/main/assets/gkd.json5").readText(), preservePositions = true)
        return GkdNativeLoader.adapt(RuleRepository.shortDramaSubscription(raw), "gkd")
    }

    @Test fun hongguoExplicitPromptMatchesTextAndDescriptionWithoutCountingDownText() {
        val loaded = loadedBundled()
        val model = loaded.byApp.getValue("com.phoenix.read").single { it.groupKey == 1 && it.key == 1 }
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
                for (prompt in listOf("上滑继续观看短剧", "上滑继续观看剧集", "上滑继续看短剧")) {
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
        val native = catalog.summary(model.pkg).appIdToRules.getValue(model.pkg).single { it.rule.key == 1 }
        assertTrue(native.matchActivity(model.pkg, "com.dragon.read.component.shortvideo.impl.fullscreen.ShortSeriesLandActivity"))
        assertTrue(native.matchActivity(model.pkg, "com.dragon.read.component.shortvideo.impl.ShortSeriesActivity"))
        assertFalse(native.matchActivity(model.pkg, model.pkg + ".OtherActivity"))
        assertTrue(catalog.summary("other.app").appIdToRules["other.app"].isNullOrEmpty())
        assertEquals(1, catalog.summary(model.pkg).appIdToRules.getValue(model.pkg).size)
    }

    @Test fun hongguoPromptUsesOneAndroidLookupAndStillChecksTheExactVisibleCandidate() {
        val loaded = loadedBundled()
        val pkg = "com.phoenix.read"
        val models = loaded.byApp.getValue(pkg).filter { it.groupKey == 1 }
        val catalog = GkdExecutionCatalog(listOf(loaded.subscription), models,
            li.gkd.app.rule.RuleRuntime(now = { 10_000L }), { null }, { _, _ -> true })
        val rules = catalog.summary(pkg).appIdToRules.getValue(pkg)
        val model = models.single { it.key == 1 }
        val rule = rules.single { it.key == 1 }
        val override = checkNotNull(ShortDramaPromptQuery.forRule(model, rule))
        assertNull(ShortDramaPromptQuery.forRule(model.copy(nativeSourceKey = "aux"), rule))
        assertNull(ShortDramaPromptQuery.forRule(model.copy(matchSelector = "[text=\"上滑\"]"), rule))
        assertNull(ShortDramaPromptQuery.forRule(model, rules.single { it.key == 2 }))
        assertTrue(rule.matches.single().fastQueryList.isEmpty())
        val adapter = object : li.gkd.selector.NodeAdapter<Int>() {
            var children = 0
            var lookups = 0
            var field = "text"
            var value = ""
            var visible = true
            override fun getAttr(target: Any, name: String): Any? = if (target != 300) null else when (name) {
                field -> value
                "visibleToUser" -> visible
                else -> null
            }
            override fun getName(node: Int) = "TextView"
            override fun getNodeKey(node: Int): Any = node
            override fun getParent(node: Int) = if (node == 0) null else 0
            override fun getChildCount(node: Int) = if (node == 0) 300 else 0
            override fun getChild(node: Int, index: Int): Int { children++; return index + 1 }
            override fun getFastQueryDescendants(node: Int, fastQueryList: List<li.gkd.selector.FastQuery>): Sequence<Int> {
                lookups++
                val term = fastQueryList.single() as li.gkd.selector.FastQuery.Text
                assertEquals("上滑继续", term.value)
                return if (value.contains(term.value)) sequenceOf(300) else emptySequence()
            }
        }
        fun run(indexed: Boolean = true) = li.gkd.app.matching.query.matchRuleSelectors(rule, 0, { 0 },
            { target, selector -> li.gkd.app.matching.query.querySingleSelector(target, selector, { 0 },
                adapter, rule.matchOptions, rootOnlySelectors = true) }, selectorOverride = if (indexed) override else null)
        assertNull(run(false))
        assertEquals(300, adapter.children)
        adapter.children = 0
        assertNull(run())
        assertEquals(1, adapter.lookups)
        for (field in listOf("text", "desc")) for (prompt in listOf("上滑继续观看短剧", "上滑继续观看剧集", "上滑继续看短剧")) {
            adapter.field = field
            adapter.value = prompt
            adapter.visible = true
            assertEquals(300, run())
            adapter.visible = false
            assertNull(run())
            adapter.visible = true
            adapter.value = "5秒后$prompt"
            assertNull(run())
            adapter.value = "上滑继续"
            assertNull(run())
        }
        assertEquals(0, adapter.children)
    }

    @Test fun hongguoKeepsExplicitPromptAndRestoredFiveSecondSwipeWithGuards() {
        val loaded = loadedBundled()
        val pkg = "com.phoenix.read"
        val group = loaded.subscription.apps.single { it.id == pkg }.groups.single { it.key == 1 }
        assertEquals(listOf(1, 2), group.rules.map { it.key })
        assertEquals("出现 广告/直播间 时上滑跳过, ①读秒结束后[上滑] ②未显示[选集/合集]时,每5秒[上滑]1次", group.desc)
        val rule = loaded.byApp.getValue(pkg).single { it.groupKey == 1 && it.key == 1 }
        assertEquals("gkd:$pkg:1:0:0", rule.id)
        assertEquals(hongguoPrompt, rule.matchSelector)
        assertEquals(0L, rule.actionDelayMs)
        assertEquals("screenHeight * 0.7", rule.swipeStartY)
        assertEquals("screenHeight * 0.3", rule.swipeEndY)
        assertEquals(200L, rule.swipeDurationMs)
        val periodic = group.rules.single { it.key == 2 }
        assertEquals("②5秒[上滑]1次", periodic.name)
        assertEquals(4000L, periodic.actionCd)
        assertEquals(1000L, periodic.actionDelay)
        assertNull(periodic.actionMaximum)
        assertEquals(listOf("""[text="选集" || text^="合集"][visibleToUser=false][text!="合集" || vid!="ao_"]"""), periodic.matches)
        assertEquals(listOf(
            """[vid="i_3"][visibleToUser=true][desc^="选集 ·"]""",
            "[text=\"选集\" || text*=\"剧评\"][visibleToUser=true]",
            "[text*=\"剧备字\" || text=\"全屏观看\"][height>0]",
            "TextView[text$=\"%\"][text.length<5][height>-50 && height<1]",
        ), periodic.excludeMatches)
        assertEquals(200L, periodic.swipeArg!!.duration)
        val loadedPeriodic = loaded.byApp.getValue(pkg).single { it.groupKey == 1 && it.key == 2 }
        assertEquals("gkd:$pkg:1:1:0", loadedPeriodic.id)
        assertEquals("screenWidth/2", loadedPeriodic.swipeStartX)
        assertEquals("screenHeight * 0.7", loadedPeriodic.swipeStartY)
        assertEquals("screenWidth/2", loadedPeriodic.swipeEndX)
        assertEquals("screenHeight * 0.3", loadedPeriodic.swipeEndY)
        assertEquals(200L, loadedPeriodic.swipeDurationMs)
        assertEquals(1000L, loadedPeriodic.actionDelayMs)
        assertEquals(4000L, loadedPeriodic.nativeActionCdMs)
        val runtime = li.gkd.app.rule.RuleRuntime(now = { 10_000L })
        val catalog = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten(),
            runtime, { null }, { _, _ -> true })
        val periodicResolved = catalog.summary(pkg).appIdToRules.getValue(pkg).single { it.key == 2 }
        assertNull(periodicResolved.parameters.action)
        assertEquals(4000L, periodicResolved.parameters.actionCd)
        assertEquals(1000L, periodicResolved.parameters.actionDelay)
        assertEquals(200L, periodicResolved.parameters.swipeArg?.duration)
        // The other same-name app already has an explicit prompt only. Do not alter it.
        val kuaishou = loaded.subscription.apps.single { it.id == "com.kuaishou.nebula" }
            .groups.single { it.key == 11 }
        assertEquals(listOf(1), kuaishou.rules.map { it.key })
        assertEquals("出现 广告 时上滑跳过, ①读秒结束后[上滑]", kuaishou.desc)
    }

    @Test fun hongguoPeriodicSwipeSkipsVisibleEpisodeEntryAndProfileTabOnly() {
        val loaded = loadedBundled()
        val pkg = "com.phoenix.read"
        assertSame(loaded.subscription, RuleRepository.shortDramaSubscription(loaded.subscription))
        val catalog = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.getValue(pkg),
            li.gkd.app.rule.RuleRuntime(now = { 10_000L }), { null }, { _, _ -> true })
        val rule = catalog.summary(pkg).appIdToRules.getValue(pkg).single { it.key == 2 }
        assertTrue(rule.matchActivity(pkg, "com.dragon.read.pages.main.MainFragmentActivity"))
        assertTrue(rule.matchActivity(pkg, "com.dragon.read.component.shortvideo.impl.ShortSeriesActivity"))
        assertTrue(rule.matchOptions.fastQuery)
        assertTrue((rule.matches + rule.excludeMatches).all { it.fastQueryList.isNotEmpty() })
        fun target(vararg attrs: String): Int? {
            val nodes = attrs.mapIndexed { i, attr ->
                """{"id":${i+1},"pid":0,"attr":{"index":$i,"childCount":0,$attr}}"""
            }
            val page = kotlinx.serialization.json.Json.decodeFromString<com.sheepskip.app.ai.AiSnapshot>("""{
                "appId":"$pkg","activityId":"com.dragon.read.pages.main.MainFragmentActivity","nodes":[
                {"id":0,"pid":-1,"attr":{"childCount":${nodes.size}}},${nodes.joinToString(",")}]}""")
            val adapter = com.sheepskip.app.ai.AiSnapshotAdapter(page)
            return li.gkd.app.matching.query.matchRuleSelectors(rule, adapter.root, { adapter.root }, { node, s ->
                li.gkd.app.matching.query.querySingleSelector(node, s, { adapter.root }, adapter, rule.matchOptions, true)
            })?.id
        }
        val episode = """"vid":"apf","text":"选集","visibleToUser":false"""
        val profileTab = """"vid":"ao_","text":"合集","visibleToUser":false"""
        val entry = """"vid":"i_3","desc":"选集 · 已完结 · 全113集""""
        assertNull(target(episode, "$entry,\"visibleToUser\":true"))
        assertNull(target(profileTab, """"desc":"合集","visibleToUser":false"""))
        assertNull(target(episode, """"text":"剧评","visibleToUser":true"""))
        // 游戏广告不给出广告文字，隐藏的播放器控件仍能触发；分类标签不否决其他候选。
        assertEquals(1, target(episode, "$entry,\"visibleToUser\":false"))
        assertEquals(1, target(episode, """"vid":"i_3","desc":"其他","visibleToUser":true"""))
        assertEquals(1, target(""""text":"合集","visibleToUser":false"""))
        assertEquals(2, target(profileTab, episode))
    }

    @Test fun hongguoPeriodicProtectionIsScopedToTheMainSwipeAndLandscapeHome() {
        val loaded = loadedBundled()
        val pkg = "com.phoenix.read"
        val catalog = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.getValue(pkg),
            li.gkd.app.rule.RuleRuntime(now = { 10_000L }), { null }, { _, _ -> true })
        val rules = catalog.summary(pkg).appIdToRules.getValue(pkg).filter { it.g.group.key == 1 }
        val explicit = rules.single { it.key == 1 }
        val periodic = rules.single { it.key == 2 }
        val model = catalog.identities.getValue(periodic)
        assertTrue(ShortDramaSwipeProtection.applies(model, periodic))
        assertTrue(ShortDramaSwipeProtection.knownSelector(periodic))
        assertFalse(ShortDramaSwipeProtection.knownSelector(explicit))
        assertNull(ShortDramaSwipeProtection.cardSelector.excludeMatches)
        assertFalse(ShortDramaSwipeProtection.applies(catalog.identities.getValue(explicit), explicit))
        assertFalse(ShortDramaSwipeProtection.applies(model.copy(nativeSourceKey = "aux"), periodic))
        assertTrue(ShortDramaSwipeProtection.landscapeHome("com.dragon.read.pages.main.MainFragmentActivity", true))
        assertFalse(ShortDramaSwipeProtection.landscapeHome("com.dragon.read.pages.main.MainFragmentActivity", false))
        assertFalse(ShortDramaSwipeProtection.landscapeHome(
            "com.dragon.read.component.shortvideo.impl.fullscreen.ShortSeriesLandActivity", true))
    }

    @Test fun hongguoOnlyVisibleControlsVetoTheCurrentAd() {
        fun marker(vararg attrs: String): Boolean {
            val nodes = attrs.mapIndexed { i, attr ->
                """{"id":${i+1},"pid":0,"attr":{"index":$i,"childCount":0,$attr}}"""
            }
            val page = kotlinx.serialization.json.Json.decodeFromString<com.sheepskip.app.ai.AiSnapshot>("""{
                "appId":"com.phoenix.read","nodes":[
                {"id":0,"pid":-1,"attr":{"childCount":${nodes.size}}},${nodes.joinToString(",")}] }""")
            val adapter = com.sheepskip.app.ai.AiSnapshotAdapter(page)
            return ShortDramaSwipeProtection.markers.any { selector ->
                li.gkd.app.matching.query.querySingleSelector(adapter.root, selector, { adapter.root }, adapter,
                    li.gkd.selector.MatchOptions.default, true) != null
            }
        }
        val hiddenEpisode = """"vid":"apf","text":"选集","visibleToUser":false"""
        val hiddenEntry = """"vid":"i_3","desc":"选集 · 已完结 · 全155集","visibleToUser":false"""
        assertFalse(marker(hiddenEpisode, hiddenEntry))
        assertTrue(marker(""""text":"5秒后可继续观看","visibleToUser":true"""))
        assertTrue(marker(""""text":"上滑继续看短剧","visibleToUser":true"""))
        assertTrue(marker(""""text":"选集","visibleToUser":true"""))
        assertTrue(marker(""""desc":"观看全集","visibleToUser":true"""))
        assertTrue(marker(""""text":"下集预告","visibleToUser":true"""))
        assertTrue(marker(""""desc":"预先观看","visibleToUser":true"""))
        assertFalse(marker(""""text":"预约","visibleToUser":true"""))
    }

    @Test fun hongguoSameWindowGameAndCanvasRequireCurrentCardEvidence() {
        fun detect(label: String = "", frames: Int = 1, leaf: String = "TextureView",
                   other: String = "", adjacentVisible: Boolean = false, missing: Boolean = false): String? {
            val nodes = mutableListOf<String>()
            fun add(pid: Int, name: String, count: Int, text: String = "", index: Int = 0, shown: Boolean = true) {
                nodes.add("""{"id":${nodes.size},"pid":$pid,"attr":{"index":$index,"childCount":$count,"name":"android.widget.$name","text":"$text","visibleToUser":$shown,"left":0,"top":0,"right":900,"bottom":1800,"clickable":false}}""")
            }
            add(-1, "RecyclerView", 2)
            repeat(frames) { add(it, "FrameLayout", 1) }
            add(frames, leaf, if (missing) 1 else 0, label)
            add(0, "TextView", 0, other, 1, adjacentVisible)
            val page = kotlinx.serialization.json.Json.decodeFromString<com.sheepskip.app.ai.AiSnapshot>(
                """{"appId":"com.phoenix.read","nodes":[${nodes.joinToString(",")}]}""")
            val tree = com.sheepskip.app.ai.AiSnapshotAdapter(page)
            return ShortDramaSwipeProtection.detect(tree.root, tree)?.reason
        }
        assertNull(detect("选集"))
        assertEquals("short_drama_game", detect("点击进入游戏", other = "选集"))
        assertNull(detect(other = "立即试玩"))
        assertNull(detect("立即试玩", adjacentVisible = true))
        assertNull(detect("立即试玩", missing = true))
        assertEquals("short_drama_live", detect("点击进入直播间"))
        assertEquals("short_drama_canvas", detect(frames = 5))
        assertNull(detect(frames = 4))
        for (name in listOf("SeekBar", "RelativeLayout", "ImageView", "TextView")) assertNull(detect(frames = 6, leaf = name))
        for (text in listOf("下集预告", "预先观看", "全集", "5s 后可继续上滑观看")) assertNull(detect(text, 6))
    }

    @Test fun hongguoPromptAdaptationPreservesFiveSecondRuleAcrossDownloadedAndArchivedVersions() {
        for (version in listOf(668, 669, 700)) {
            val original = legacyHongguo(version)
            val before = li.gkd.app.subscription.SubscriptionJson.toJson5String(original)
            val patched = RuleRepository.shortDramaSubscription(original)
            val app = patched.apps.single { it.id == "com.phoenix.read" }
            val group = app.groups.single { it.key == 1 }
            val oldGroup = original.apps.single { it.id == app.id }.groups.single { it.key == 1 }
            assertEquals(listOf(1, 2), group.rules.map { it.key })
            assertEquals(oldGroup.desc, group.desc)
            assertEquals(oldGroup.rules.first().copy(matches = listOf(hongguoPrompt)), group.rules.first())
            assertSame(oldGroup.rules[1], group.rules[1])
            assertEquals(oldGroup.activityIds, group.activityIds)
            assertEquals(oldGroup.enable, group.enable)
            assertEquals(original.id, patched.id)
            assertEquals(version, patched.version)
            assertSame(original.globalGroups, patched.globalGroups)
            assertSame(original.apps.last(), patched.apps.last())
            assertSame(oldGroup.rules.first().swipeArg, group.rules.first().swipeArg)
            assertEquals(before, li.gkd.app.subscription.SubscriptionJson.toJson5String(original))
            assertSame(patched, RuleRepository.shortDramaSubscription(patched))
            val loaded = GkdNativeLoader.adapt(patched, "gkd")
            val catalog = GkdExecutionCatalog(listOf(patched), loaded.byApp.values.flatten() + loaded.global,
                li.gkd.app.rule.RuleRuntime(now = { 10_000L }), { null }, { _, _ -> true })
            val native = catalog.summary(app.id).appIdToRules.getValue(app.id).filter { it.g.group.key == 1 }
            assertEquals(listOf(1, 2), native.map { it.rule.key })
            assertSame(group.rules.first(), native.first().rule)
            assertSame(group.rules[1], native[1].rule)
            assertEquals(listOf("gkd:${app.id}:1:0:0", "gkd:${app.id}:1:1:0"),
                native.map { catalog.identities.getValue(it).id })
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
        assertEquals(group.copy(rules = listOf(rule.copy(matches = listOf(hongguoPrompt)))), actual)
        assertEquals(before, li.gkd.app.subscription.SubscriptionJson.toJson5String(input))
        assertSame(patched, RuleRepository.shortDramaSubscription(patched))
        for (different in listOf(rule.copy(key = 3), rule.copy(swipeArg = null),
            rule.copy(action = "click"), rule.copy(matches = listOf("[text=\"其他提示\"]")))) {
            val differentGroup = group.copy(rules = listOf(different))
            val untouched = input.copy(apps = listOf(app.copy(groups = listOf(differentGroup))))
            assertSame(untouched, RuleRepository.shortDramaSubscription(untouched))
        }
    }

    @Test fun shortDramaPromptPatchDoesNotAlterDifferentSourcesAppsGroupsOrNewTargets() {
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

    private fun drawnHongguoDocument() = GkdRuleDocument.load(GkdRuleDocument.parse(
        java.io.File("src/test/resources/hongguo-drawn-rule.json").readText()), RuleSource.GKD)

    private fun drawnHongguoModel(): Rule = drawnHongguoDocument().models.single {
        it.id == "brand_hongguo_drawn_ad_swipe"
    }

    private fun drawnHongguoSnapshot(): com.sheepskip.app.ai.AiSnapshot = kotlinx.serialization.json.Json.decodeFromString(
        java.io.File("src/test/resources/hongguo-drawn-ad-20261227.json").readText())

    private fun drawnHongguoTarget(page: com.sheepskip.app.ai.AiSnapshot): Int? {
        val model=drawnHongguoModel()
        val graph=GkdExecutionCatalog(emptyList<li.gkd.app.subscription.RawSubscription>(),emptyList(),
            li.gkd.app.rule.RuleRuntime(now={10000L}),{null},{_,_->true},nativeDocuments=listOf(
                drawnHongguoDocument()))
        val rule=graph.summary(model.pkg).appIdToRules.getValue(model.pkg).single {
            graph.identities[it]?.id == model.id }
        val adapter=com.sheepskip.app.ai.AiSnapshotAdapter(page)
        return li.gkd.app.matching.query.matchRuleSelectors(rule,adapter.root,{adapter.root},{node,selector ->
            li.gkd.app.matching.query.querySingleSelector(node,selector,{adapter.root},adapter,rule.matchOptions,true)
        })?.id
    }

    @Test fun drawnHongguoAdMatchesObservedTextureAndArrowWithoutOcrOrPixels() {
        val page=drawnHongguoSnapshot()
        assertEquals(20,page.nodes.size)
        assertTrue(page.nodes.none { it.attr["visibleToUser"] == kotlinx.serialization.json.JsonPrimitive(true) &&
            listOf("text","desc").any { k -> (it.attr[k] as? kotlinx.serialization.json.JsonPrimitive)?.content?.isNotEmpty() == true && it.attr[k] != kotlinx.serialization.json.JsonNull } })
        assertEquals(119,drawnHongguoTarget(page))
        // Optional local replay keeps the user's full, unmodified snapshot out of repository fixtures.
        System.getenv("SHEEPSKIP_HONGGUO_REPLAY_ZIP")?.let { path ->
            val full = java.util.zip.ZipFile(path).use { zip ->
                val json = zip.getInputStream(checkNotNull(zip.getEntry("snapshot.json")))
                    .bufferedReader(Charsets.UTF_8).use { it.readText() }
                val saved = kotlinx.serialization.json.Json.parseToJsonElement(json) as kotlinx.serialization.json.JsonObject
                kotlinx.serialization.json.Json.decodeFromString<com.sheepskip.app.ai.AiSnapshot>(saved.getValue("tree").toString())
            }
            assertEquals(396,full.nodes.size)
            assertEquals(119,drawnHongguoTarget(full))
            val selector=checkNotNull(SelectorCache.compile(drawnHongguoModel().matchSelector))
            val fullAdapter=com.sheepskip.app.ai.AiSnapshotAdapter(full)
            val targets=full.nodes.mapNotNull { selector.match(it,fullAdapter)?.id }.toSet()
            assertEquals("complete snapshot has exactly one returned container",setOf(119),targets)
            assertEquals(full.nodes.filter { it.id in 117..136 }.map { it.id },page.nodes.map { it.id })
            println("Full Hongguo snapshot replay: nodes=${full.nodes.size}, targets=$targets")
        }
        val adapter=com.sheepskip.app.ai.AiSnapshotAdapter(page)
        val textRule=checkNotNull(SelectorCache.compile(hongguoPrompt))
        assertNull(li.gkd.app.matching.query.querySingleSelector(adapter.root,textRule,{adapter.root},adapter,
            li.gkd.selector.MatchOptions.default,true))
        for (rotate in listOf(false,true)) for (scale in listOf(1,2,4)) {
            val transformed=page.copy(nodes=page.nodes.map { node ->
                val values=node.attr.toMutableMap()
                val left=node.attr.getValue("left").toString().toInt()
                val top=node.attr.getValue("top").toString().toInt()
                val right=node.attr.getValue("right").toString().toInt()
                val bottom=node.attr.getValue("bottom").toString().toInt()
                for ((key,value) in mapOf("left" to (if(rotate) top else left),"top" to (if(rotate) left else top),
                    "right" to (if(rotate) bottom else right),"bottom" to (if(rotate) right else bottom)))
                    values[key]=kotlinx.serialization.json.JsonPrimitive(value*scale+100)
                node.copy(attr=kotlinx.serialization.json.JsonObject(values))
            })
            assertEquals(119,drawnHongguoTarget(transformed))
        }
    }

    @Test fun drawnHongguoAdRequiresAllObservedContainerTextureAndArrowEvidence() {
        val page=drawnHongguoSnapshot()
        val changes=listOf(119 to ("vid" to "other"),122 to ("vid" to "other"),
            131 to ("name" to "android.view.View"),135 to ("name" to "android.view.View"),
            131 to ("visibleToUser" to false),135 to ("visibleToUser" to false),
            136 to ("visibleToUser" to false),136 to ("name" to "android.widget.TextView"),
            136 to ("childCount" to 1),136 to ("text" to "其他内容"),136 to ("desc" to "其他描述"),
            135 to ("text" to "其他内容"),135 to ("desc" to "其他描述"),135 to ("childCount" to 1),
            122 to ("visibleToUser" to false),120 to ("name" to "android.view.ViewGroup"),
            119 to ("visibleToUser" to false),124 to ("childCount" to 3),125 to ("childCount" to 3))
        for ((id,change) in changes) {
            val modified=page.copy(nodes=page.nodes.map { node -> if(node.id != id) node else {
                val attr=node.attr.toMutableMap()
                attr[change.first]=when(val value=change.second) {
                    is Boolean -> kotlinx.serialization.json.JsonPrimitive(value)
                    is Int -> kotlinx.serialization.json.JsonPrimitive(value)
                    else -> kotlinx.serialization.json.JsonPrimitive(value.toString())
                }
                node.copy(attr=kotlinx.serialization.json.JsonObject(attr))
            } })
            assertNull("missing evidence $id/$change",drawnHongguoTarget(modified))
        }
    }

    @Test fun drawnHongguoAdNeverCombinesEvidenceAcrossSeparateAdContainers() {
        val page=drawnHongguoSnapshot()
        val root=com.sheepskip.app.ai.AiSnapshotNode(0,-1,kotlinx.serialization.json.buildJsonObject {
            put("name",kotlinx.serialization.json.JsonPrimitive("android.widget.FrameLayout"))
            put("childCount",kotlinx.serialization.json.JsonPrimitive(2))
            put("index",kotlinx.serialization.json.JsonPrimitive(0))
        })
        fun branch(offset:Int,hidden:Int):List<com.sheepskip.app.ai.AiSnapshotNode> = page.nodes.map { node ->
            val attr=node.attr.toMutableMap()
            if(node.id == 117) attr["index"]=kotlinx.serialization.json.JsonPrimitive(if(offset == 0) 0 else 1)
            if(node.id == hidden) attr["visibleToUser"]=kotlinx.serialization.json.JsonPrimitive(false)
            node.copy(id=node.id+offset,pid=if(node.pid == -1) 0 else node.pid+offset,
                attr=kotlinx.serialization.json.JsonObject(attr))
        }
        for(missing in listOf(135,136)) {
            val mixed=page.copy(nodes=listOf(root)+branch(0,131)+branch(1000,missing))
            assertNull("video and $missing must belong to the same container",drawnHongguoTarget(mixed))
        }
        val empty=page.copy(nodes=listOf(root.copy(attr=kotlinx.serialization.json.buildJsonObject {
            put("name",kotlinx.serialization.json.JsonPrimitive("android.widget.FrameLayout"))
            put("childCount",kotlinx.serialization.json.JsonPrimitive(0))
            put("index",kotlinx.serialization.json.JsonPrimitive(0))
        })))
        assertNull(drawnHongguoTarget(empty))
    }

    @Test fun drawnHongguoAdIsExplicitOptInAndUsesNativeActivityAndCounterSemantics() {
        val model=drawnHongguoModel()
        assertEquals(false,model.defaultEnabled)
        assertEquals(ActionKind.SWIPE_ARG,model.actionKind)
        assertEquals(1,model.actionMax)
        assertEquals(listOf("com.dragon.read.component.shortvideo.impl.ShortSeriesActivity"),model.activityIds)
        assertEquals("screenHeight * 0.7",model.swipeStartY)
        assertEquals("screenHeight * 0.3",model.swipeEndY)
        assertEquals(200L,model.swipeDurationMs)
        for (forbidden in listOf("[width","[height","[left","[top","[right","[bottom","点击进入游戏","text=\"选集\""))
            assertFalse(model.matchSelector.contains(forbidden))
        val loaded=drawnHongguoDocument()
        val graph=GkdExecutionCatalog(emptyList<li.gkd.app.subscription.RawSubscription>(),emptyList(),
            li.gkd.app.rule.RuleRuntime(now={10000L}),{null},{_,r -> r.id == model.id},nativeDocuments=listOf(loaded))
        val rule=graph.summary(model.pkg).appIdToRules.getValue(model.pkg).single()
        assertTrue(rule.matchActivity(model.pkg,model.activityIds!!.single()))
        assertFalse(rule.matchActivity(model.pkg,"com.dragon.read.component.shortvideo.impl.fullscreen.ShortSeriesLandActivity"))
        assertFalse(rule.matchActivity("other.app",model.activityIds!!.single()))
        assertTrue("unknown activity follows native matching semantics",rule.matchActivity(model.pkg,null))
        assertTrue("activity allowlist uses native prefix matching",rule.matchActivity(model.pkg,model.activityIds!!.single()+"Alias"))
        rule.trigger()
        assertEquals(li.gkd.app.rule.RuleStatus.ActionLimitReached,rule.status)
        rule.resetState(12000L)
        assertEquals("native lifecycle reset restores the quota",li.gkd.app.rule.RuleStatus.Ready,rule.status)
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
