package com.sheepskip.app.engine

import java.io.File
import kotlinx.coroutines.runBlocking
import li.gkd.app.matching.ForegroundRuleSnapshot
import li.gkd.app.matching.MatchWork
import li.gkd.app.matching.diagnostics.MatchDiagnostics
import li.gkd.app.matching.input.MatchTimingPolicy
import li.gkd.app.matching.query.MatchQueryIncomplete
import li.gkd.app.matching.query.MatchQueryIncompleteReason
import li.gkd.app.matching.query.QueryPriorityInterrupt
import li.gkd.app.matching.query.RuleQueryNodes
import li.gkd.app.model.ActionResult
import li.gkd.app.rule.*
import org.junit.Assert.*
import org.junit.Test

class GkdGlobalSplashFallbackTest {
    private fun loaded(appRule: String = "{matches:'[text=\"dedicated\"]'}", globalProps: String = "") =
        GkdNativeLoader.load("""{id:667,name:'test',version:1,globalGroups:[
            {key:0,name:'开屏广告-全局',order:-20,disableIfAppGroupMatch:'开屏广告',$globalProps
                rules:[{matches:'[text="global"]',actionMaximum:2,resetMatch:'app'}]},
            {key:1,name:'更新提示-全局',disableIfAppGroupMatch:'更新提示',rules:[{matches:'[text="update"]'}]}
        ],apps:[{id:'com.douban.frodo',groups:[
            {key:0,name:'开屏广告',resetMatch:'app',rules:[$appRule]},
            {key:1,name:'更新提示',rules:[{matches:'[text="update-local"]'}]}
        ]}]}""")

    private fun catalog(loaded: GkdNativeLoader.Loaded, globalOn: Boolean = true,
        dedicatedOn: Boolean = true, manual: Boolean = false): GkdExecutionCatalog =
        GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten() + loaded.global,
            RuleRuntime(now = { 10000L }), { null }, { _, model ->
                if (model.isUnifiedGlobalSplash) globalOn else dedicatedOn
            }, globalSplashEnabledApps = if (manual) setOf("com.douban.frodo") else emptySet())

    private fun query(hit: Boolean = false, result: Boolean = true, incomplete: Boolean = false,
        missingRoot: Boolean = false, source: Int? = null, globalOn: Boolean = true,
        dedicatedOn: Boolean = true, manual: Boolean = true, rootHit: Boolean = false,
        ordinaryHit: Boolean = false, changePage: Boolean = false, cooldown: Boolean = false,
        raw: String = "{matches:'[text=\"dedicated\"]'}"): List<String> = runBlocking {
        val loaded = loaded(raw)
        val catalog = catalog(loaded, globalOn, dedicatedOn, manual = manual)
        val snapshot = ForegroundRuleSnapshot(TopActivity("com.douban.frodo"), false,
            catalog.summary("com.douban.frodo"))
        val calls = arrayListOf<String>()
        var current = true
        if (cooldown) {
            val rule = snapshot.activityRules.single { catalog.identities.getValue(it).category == RuleCategory.SPLASH }
            rule.trigger()
            assertEquals(RuleStatus.Cooldown, rule.status)
        }
        val nodes = object : RuleQueryNodes<Int> {
            override suspend fun root(): Int? = if (missingRoot) null else 1
            override fun appId(node: Int) = "com.douban.frodo"
            override suspend fun refresh(node: Int) = node
            override suspend fun match(rule: ResolvedRule, node: Int): Int? {
                val model = catalog.identities.getValue(rule)
                if (model.category != RuleCategory.SPLASH) return node.takeIf { ordinaryHit }
                if (changePage) current = false
                if (!model.isUnifiedGlobalSplash && incomplete)
                    throw MatchQueryIncomplete(MatchQueryIncompleteReason.ChildUnavailable)
                return node.takeIf { model.isUnifiedGlobalSplash || hit || (rootHit && node == 1) }
            }
            override suspend fun perform(rule: ResolvedRule, node: Int): ActionResult {
                val model = catalog.identities.getValue(rule)
                calls.add(when {
                    model.isUnifiedGlobalSplash -> "global"
                    model.category == RuleCategory.SPLASH -> "dedicated"
                    else -> "normal"
                })
                return ActionResult("clickNode", result)
            }
        }
        queryGkdWithSupplements(MatchWork(1, MatchTimingPolicy(), MatchDiagnostics()) { true },
            catalog.tier(snapshot, false), catalog.tier(snapshot, true), nodes, source,
            { current }, { _, _, _ -> }, {}, { rule, _, _ -> rule.trigger() },
            modelOf = { catalog.identities[it] })
        calls
    }

    @Test fun pageChangeBeforeActionOrHandoffStopsBoth() {
        assertTrue(query(changePage = true, hit = true, ordinaryHit = true).isEmpty())
        assertTrue(query(changePage = true, source = 2, ordinaryHit = true).isEmpty())
    }

    @Test fun waitingSplashBlocksGlobalButLeavesUnrelatedFeaturesAvailable() {
        assertEquals(listOf("normal"), query(ordinaryHit = true, cooldown = true,
            raw = "{matches:'[text=\"dedicated\"]',actionCd:1000,actionMaximum:2}"))
        assertEquals(listOf("normal"), query(ordinaryHit = true,
            raw = "{matches:'[text=\"dedicated\"]',matchDelay:20000}"))
        assertEquals(listOf("global"), query(ordinaryHit = true))
    }

    @Test fun onlyNewSignalsWithinTheQueriedSetCanInterrupt() {
        val graph = catalog(loaded(globalProps = "priorityTime:20000,"), manual = true)
        val snapshot = ForegroundRuleSnapshot(TopActivity("com.douban.frodo"), false,
            graph.summary("com.douban.frodo"))
        val normal = snapshot.activityRules.first()
        val high = snapshot.globalRules.single()
        assertTrue(snapshot.activePriority)
        val signal = QueryPriorityInterrupt()
        signal.rules = snapshot
        signal.sourceArrived()
        signal.beginQuery()
        assertFalse(signal.shouldInterrupt(normal))
        signal.sourceArrived()
        assertTrue(signal.shouldInterrupt(normal))
        assertFalse(signal.shouldInterrupt(normal))
        signal.sourceArrived()
        assertFalse(signal.shouldInterrupt(high))
        signal.rules = ForegroundRuleSnapshot(snapshot.topActivity, false,
            snapshot.ruleSummary.copy(globalRules = emptyList()))
        signal.sourceArrived()
        assertFalse(signal.shouldInterrupt(normal))
    }

    @Test fun lateHykbSkipSurvivesContinuousEventsWithUnspentCounters() = runBlocking {
        val pkg = "com.xmcy.hykb"
        val loaded = GkdNativeLoader.load("""{id:667,name:'test',version:1,globalGroups:[
            {key:0,name:'开屏广告-全局',priorityTime:10000,actionMaximum:2,rules:[{matches:'[text="跳过"]'}]},
            {key:2,name:'青少年模式-全局',order:-90,rules:[{matches:'[text="青少年模式"]'}]}
        ],apps:[{id:'$pkg',groups:[{key:0,name:'开屏广告',rules:[{matches:'[vid="skip"]'}]}]}]}""")
        val brand = GkdRuleDocument.load(GkdRuleDocument.parse(
            File("src/main/assets/rules_brand.json").readText()), RuleSource.GKD)
        val local = GkdRuleDocument.load(GkdRuleDocument.merge(GkdRuleDocument.empty(), GkdRuleDocument.parse(
            """{id:1,name:'local',version:1,apps:[{id:'$pkg',groups:[{key:7,name:'开屏广告',rules:[{
                key:1,matches:'[vid="skip"]',_sheepskip:{id:'local-skip',source:'LEARNED',category:'SPLASH'}
            }]}]}]}""")))
        val order = listOf("local", "app", "brand", "global", "normal")
        for ((rounds, winner) in listOf(51 to "local", 48 to "brand", 1 to "app", 1 to "global")) {
            var now = 2000L
            val graph = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten() + loaded.global,
                RuleRuntime(now = { now }), { null }, { _, _ -> true }, nativeDocuments = listOf(brand, local))
            val snapshot = ForegroundRuleSnapshot(TopActivity(pkg, "$pkg.app.ui.splash.SplashActivity"), false, graph.summary(pkg))
            assertTrue(snapshot.activePriority)
            val signal = QueryPriorityInterrupt()
            val checked = mutableListOf<String>()
            val tapped = mutableListOf<String>()
            var visible = false
            fun label(rule: ResolvedRule) = when {
                graph.isSupplement(rule) -> "brand"
                rule.subsItem.id == GkdRuleDocument.LOCAL_ID -> "local"
                rule is AppRule -> "app"
                graph.identities.getValue(rule).isUnifiedGlobalSplash -> "global"
                else -> "normal"
            }
            val nodes = object : RuleQueryNodes<Int> {
                override suspend fun root() = 1
                override fun appId(node: Int) = pkg
                override suspend fun refresh(node: Int) = node
                override suspend fun match(rule: ResolvedRule, node: Int): Int? {
                    assertSame(rule, signal.rules!!.currentRules.single())
                    signal.sourceArrived()
                    assertFalse(signal.shouldInterrupt(rule))
                    checked.add(label(rule))
                    return node.takeIf { visible && order.indexOf(label(rule)) >= order.indexOf(winner) }
                }
                override suspend fun perform(rule: ResolvedRule, node: Int): ActionResult {
                    tapped.add(label(rule))
                    return ActionResult("clickCenter", true)
                }
            }
            repeat(rounds + 1) { i ->
                visible = i == rounds
                now += 100
                signal.sourceArrived()
                signal.beginQuery()
                checked.clear()
                queryGkdWithSupplements(MatchWork(i + 1L, MatchTimingPolicy(), MatchDiagnostics()) { true },
                    graph.tier(snapshot, false), graph.tier(snapshot, true), nodes, null,
                    { true }, { _, _, _ -> fail("unexpected delay") }, {}, { rule, _, _ -> rule.trigger() },
                    modelOf = { graph.identities[it] }, onQueryRules = { signal.rules = it })
                assertEquals(if (visible) order.take(order.indexOf(winner) + 1) else order, checked)
                assertEquals(if (visible) listOf(winner) else emptyList<String>(), tapped)
                for (rule in snapshot.currentRules) assertEquals(if (visible && label(rule) == winner) 1 else 0,
                    (rule.executionIdentity as RuleExecutionState).actionCount.value)
            }
        }
    }

    @Test fun dedicatedPresenceExcludesGlobalByDefaultAndExplicitEnableOnlyOverridesSplash() {
        val loaded = loaded()
        val catalog = catalog(loaded)
        val snapshot = ForegroundRuleSnapshot(TopActivity("com.douban.frodo"), false,
            catalog.summary("com.douban.frodo"))
        assertFalse(loaded.global.first().matchesGlobalApp("com.douban.frodo", false, false))
        assertTrue(snapshot.globalRules.isEmpty())
        val explicit = catalog(loaded, manual = true)
        assertEquals(listOf("开屏广告-全局"), ForegroundRuleSnapshot(TopActivity("com.douban.frodo"), false,
            explicit.summary("com.douban.frodo")).globalRules.map { it.group.name })
        // 原生订阅和静态信息保留，产品仅对开屏应用运行适配。
        assertEquals(setOf("com.douban.frodo"), loaded.subscription.globalGroupAppGroupNameDisableMap[0])
        assertEquals("开屏广告", loaded.subscription.globalGroups.first().disableIfAppGroupMatch)
    }

    @Test fun subscriptionDefaultOffNeverClicksChatTextAfterDedicatedMiss() {
        // match() 会把全局文字视为命中；默认排除必须让它根本不进入执行。
        assertTrue(query(manual = false).isEmpty())
    }
    @Test fun completeDedicatedMissHandsOffToGlobalAfterExplicitEnable() { assertEquals(listOf("global"), query()) }
    @Test fun dedicatedSuccessWinsEvenWhenGlobalOrderIsEarlier() {
        assertEquals(listOf("dedicated"), query(hit = true))
    }
    @Test fun dedicatedFalseActionDoesNotRunGlobalInSamePass() {
        assertEquals(listOf("dedicated"), query(hit = true, result = false))
    }
    @Test fun partialReadIsNotASelectorMiss() { assertTrue(query(incomplete = true).isEmpty()) }
    @Test fun unavailableRootDoesNotEnableGlobal() { assertTrue(query(missingRoot = true).isEmpty()) }
    @Test fun eventSubtreeMissOnlyHandsOffAfterCompleteRootMiss() {
        assertEquals(listOf("global"), query(source = 2))
        assertEquals(listOf("dedicated"), query(source = 2, rootHit = true))
        assertTrue(query(source = 2, incomplete = true).isEmpty())
        assertTrue(query(source = 2, missingRoot = true).isEmpty())
    }
    @Test fun manualGlobalOffRemovesFallback() { assertTrue(query(globalOn = false).isEmpty()) }
    @Test fun noEnabledDedicatedRuleAllowsGlobalEventSourceDirectly() {
        assertEquals(listOf("global"), query(dedicatedOn = false, source = 1))
    }
    @Test fun dedicatedActionDelayKeepsItsPlace() {
        assertTrue(query(hit = true, raw = "{matches:'[text=\"dedicated\"]',actionDelay:800}").isEmpty())
    }
    @Test fun dedicatedMatchDelayKeepsItsPlace() {
        assertTrue(query(raw = "{matches:'[text=\"dedicated\"]',matchDelay:20000}").isEmpty())
    }
    @Test fun doubanPrerequisiteStepsStillExecuteBeforeGlobal() {
        assertEquals(listOf("dedicated", "dedicated"), query(hit = true,
            raw = "{key:10,actionMaximum:1,actionCd:0,matches:'[text=\"first\"]'}," +
                "{key:11,preKeys:[10],actionMaximum:1,actionCd:0,matches:'[text=\"second\"]'}"))
    }
    @Test fun explicitAppAndSystemScopeExclusionsArePreserved() {
        val loaded = loaded(globalProps = "apps:[{id:'com.douban.frodo',enable:false}],")
        val model = loaded.global.first()
        assertFalse(model.matchesGlobalApp("com.douban.frodo", false, false))
        assertFalse(model.matchesGlobalApp("system.app", true, false))
        assertFalse(model.matchesGlobalApp("launcher.app", false, true))
        val snapshot = ForegroundRuleSnapshot(TopActivity("com.douban.frodo"), false,
            catalog(loaded).summary("com.douban.frodo"))
        assertTrue(snapshot.globalRules.isEmpty())
    }
    @Test fun bundledDefaultsAndManualOverridesAgreeForQqWeChatAndOriginalDualApps() {
        val loaded = GkdNativeLoader.load(File("src/main/assets/gkd.json5").readText())
        val closed = setOf("com.tencent.mobileqq", "com.tencent.mm", "com.coolapk.market", "com.douban.frodo")
        fun graph(manual: Set<String>) = GkdExecutionCatalog(listOf(loaded.subscription),
            loaded.byApp.values.flatten() + loaded.global, RuleRuntime(now = { 10000L }), { null },
            { _, _ -> true }, globalSplashEnabledApps = manual)
        val defaults = graph(emptySet())
        for (pkg in closed) {
            assertTrue(pkg, ForegroundRuleSnapshot(TopActivity(pkg), false, defaults.summary(pkg)).globalRules
                .none { defaults.identities[it]?.isUnifiedGlobalSplash == true })
        }
        val manual = graph(closed)
        for (pkg in closed) {
            assertTrue(pkg, ForegroundRuleSnapshot(TopActivity(pkg), false, manual.summary(pkg)).globalRules
                .any { manual.identities[it]?.isUnifiedGlobalSplash == true })
        }
        val dual = loaded.subscription.apps.filter { app ->
            val splash = app.groups.filter { it.name.startsWith("开屏广告") }
            splash.isNotEmpty() && splash.all { it.ignoreGlobalGroupMatch == true }
        }.map { it.id }.toSet()
        assertEquals(setOf("com.excean.gspace", "com.mm.android.lc", "com.Qunar", "com.sys.washmashine", "com.UCMobile"), dual)
        for (pkg in dual) assertTrue(pkg,
            ForegroundRuleSnapshot(TopActivity(pkg), false, defaults.summary(pkg)).globalRules
                .any { defaults.identities[it]?.isUnifiedGlobalSplash == true })
        // 纳入仅作用于目标应用，不顺开同名更新提示或其它包。
        assertTrue(ForegroundRuleSnapshot(TopActivity("com.tencent.mobileqq"), false,
            manual.summary("com.tencent.mobileqq")).globalRules.all {
                manual.identities[it]?.isUnifiedGlobalSplash == true })
    }

    @Test fun explicitEnableStillRespectsNativePageExclusions() {
        val loaded = loaded(globalProps = "apps:[{id:'com.douban.frodo',enable:false,excludeActivityIds:['.Chat']}],")
        val graph = catalog(loaded, manual = true)
        fun splashAt(activity: String) = ForegroundRuleSnapshot(TopActivity("com.douban.frodo", activity), false,
            graph.summary("com.douban.frodo")).globalRules.filter {
                graph.identities[it]?.isUnifiedGlobalSplash == true }
        assertTrue(splashAt("com.douban.frodo.Home").isNotEmpty())
        assertTrue(splashAt("com.douban.frodo.Chat").isEmpty())
    }

    @Test fun unrelatedGlobalSourceMissCannotStarveWeiboSplashAndRootRetryIsBounded() = runBlocking {
        val pkg = "com.sina.weibo"
        val loaded = GkdNativeLoader.load("""{id:667,name:'test',version:654,globalGroups:[
            {key:0,name:'开屏广告-全局',rules:[{matches:'[text="跳过"]'}]},
            {key:2,name:'更新提示-全局',rules:[{matches:'[text="更新"]'}]}
        ]}""")
        val graph = GkdExecutionCatalog(listOf(loaded.subscription), loaded.global,
            RuleRuntime(now = { 10000L }), { null }, { _, _ -> true })
        val snapshot = ForegroundRuleSnapshot(TopActivity(pkg), false, graph.summary(pkg))
        val queries = arrayListOf<Pair<Int, Int>>()
        val actions = arrayListOf<Int>()
        var roots = 0
        val nodes = object : RuleQueryNodes<Int> {
            override suspend fun root(): Int { roots++; return 1 }
            override fun appId(node: Int) = pkg
            override suspend fun refresh(node: Int) = node
            override suspend fun match(rule: ResolvedRule, node: Int): Int? {
                val key = graph.identities.getValue(rule).groupKey!!
                queries.add(key to node)
                return node.takeIf { key == 0 && node == 1 }
            }
            override suspend fun perform(rule: ResolvedRule, node: Int): ActionResult {
                actions.add(graph.identities.getValue(rule).groupKey!!)
                return ActionResult("clickNode", true)
            }
        }
        queryGkdWithSupplements(MatchWork(1, MatchTimingPolicy(), MatchDiagnostics()) { true },
            graph.tier(snapshot, false), graph.tier(snapshot, true), nodes, 2,
            { true }, { _, _, _ -> }, {}, { rule, _, _ -> rule.trigger() },
            modelOf = { graph.identities[it] })
        assertEquals(listOf(0 to 1), queries)
        assertEquals(1, roots)
        assertEquals(listOf(0), actions)
    }

    @Test fun customLabelsExtendOneNativeRuleAndKeepScopeExclusionsAndQuota() {
        val loaded = GkdNativeLoader.load(File("src/main/assets/gkd.json5").readText())
        val original = loaded.subscription.globalGroups.first { it.key == 0 }
        fun graph(labels: Set<String>) = GkdExecutionCatalog(listOf(loaded.subscription),
            loaded.byApp.values.flatten() + loaded.global, RuleRuntime(now = { 10000L }),
            { null }, { _, _ -> true }, customSplashLabels = labels)
        val plain = graph(emptySet())
        val custom = graph(setOf("略过", "No thanks"))
        val before = plain.definitions.globalRules.first { it.g.group.key == 0 }
        val after = custom.definitions.globalRules.first { it.g.group.key == 0 }
        assertEquals(before.parameters.actionMaximum, after.parameters.actionMaximum)
        assertEquals(before.parameters.actionCd, after.parameters.actionCd)
        assertEquals(before.parameters.excludeMatches, after.parameters.excludeMatches)
        assertEquals(before.key, after.key)
        assertEquals(before.index, after.index)
        assertEquals(before.anyMatches.size + 1, after.anyMatches.size)
        assertEquals(plain.definitions.globalRules.size, custom.definitions.globalRules.size)
        assertFalse(after.matchActivity("com.tencent.mobileqq"))
        assertFalse(after.matchActivity("com.tencent.mm"))
        val sibling = custom.definitions.globalRules.first { it.g.group.key == 0 && it.key == 1 }
        assertTrue("原生计数共享必须仍绑定到扩展后的组", after.sharesState(sibling))
        assertSame("持久化订阅原文不可被自定义词改写", original, loaded.subscription.globalGroups.first { it.key == 0 })
        assertTrue(original.rules.first().anyMatches.orEmpty().none { it.contains("No thanks", true) })
    }

    @Test fun launchableSystemDefaultsOnlyExpandSplashAndPreserveNativeRestrictions() {
        val pkg = "system.browser"
        fun load(props: String = "", ruleProps: String = "", dedicated: String = "") =
            GkdNativeLoader.load("""{id:667,name:'test',version:1,globalGroups:[
                {key:0,name:'开屏广告-全局',$props rules:[{matches:'[text="跳过"]',$ruleProps}]},
                {key:1,name:'更新提示-全局',rules:[{matches:'[text="更新"]'}]}
            ],apps:[$dedicated]}""")
        fun graph(loaded: GkdNativeLoader.Loaded, icons: Set<String> = setOf(pkg)) =
            GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten() + loaded.global,
                RuleRuntime(environment = { RuleMatchEnvironment("home.app", setOf(pkg, "hidden.system", "home.app")) }),
                { id -> li.gkd.app.model.AppInfo(id, id, 5, "5", true, 0, false, 0) },
                { _, _ -> true }, launchableSystemApps = icons)
        fun splashAt(loaded: GkdNativeLoader.Loaded, activity: String? = null,
            icons: Set<String> = setOf(pkg)) = graph(loaded, icons).let { g ->
            ForegroundRuleSnapshot(TopActivity(pkg, activity), false, g.summary(pkg)).globalRules
                .filter { g.identities[it]?.isUnifiedGlobalSplash == true }
        }
        val ordinary = load()
        assertTrue(splashAt(ordinary).isNotEmpty())
        assertTrue(splashAt(ordinary, icons = emptySet()).isEmpty())
        val base = graph(ordinary)
        assertTrue(ForegroundRuleSnapshot(TopActivity(pkg), false, base.summary(pkg)).globalRules
            .all { base.identities[it]?.isUnifiedGlobalSplash == true })
        assertTrue(ForegroundRuleSnapshot(TopActivity("hidden.system"), false,
            base.summary("hidden.system")).globalRules.isEmpty())
        assertTrue(ForegroundRuleSnapshot(TopActivity("home.app"), false,
            base.summary("home.app")).globalRules.isEmpty())
        assertTrue(splashAt(load("apps:[{id:'$pkg',enable:false}],")).isEmpty())
        assertTrue(splashAt(load("matchSystemApp:false,")).isEmpty())
        assertTrue(splashAt(load("matchAnyApp:false,")).isEmpty())
        assertTrue(splashAt(load("apps:[{id:'$pkg',enable:true}],"), icons = emptySet()).isNotEmpty())
        val scoped = load(ruleProps = "apps:[{id:'$pkg',activityIds:['.Splash'],excludeActivityIds:['.SplashPay'],versionCode:{include:[5]}}]")
        assertTrue(splashAt(scoped, "$pkg.Splash").isNotEmpty())
        assertTrue(splashAt(scoped, "$pkg.Home").isEmpty())
        assertTrue(splashAt(scoped, "$pkg.SplashPay").isEmpty())
        assertTrue(splashAt(load(ruleProps = "apps:[{id:'$pkg',versionCode:{include:[99]}}]")).isEmpty())
        val dedicated = "{id:'$pkg',groups:[{key:2,name:'开屏广告',rules:[{matches:'[text=\"专属\"]'}]}]}"
        assertTrue(splashAt(load("disableIfAppGroupMatch:'开屏广告',", dedicated = dedicated)).isEmpty())
        assertNull("源订阅不得被默认策略改写", ordinary.subscription.globalGroups.first().matchSystemApp)
    }

    @Test fun bundledSystemBrowserGlobalScopeAndPopupOnlyAppsKeepNativeChoices() {
        val loaded = GkdNativeLoader.load(File("src/main/assets/gkd.json5").readText())
        val pkgs = setOf("com.heytap.browser", "com.android.thememanager", "com.xiaomi.market", "com.bbk.theme")
        val graph = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten() + loaded.global,
            RuleRuntime(environment = { RuleMatchEnvironment(systemAppIds = pkgs) }),
            { id -> li.gkd.app.model.AppInfo(id, id, 1, "1", true, 0, false, 0) },
            { _, _ -> true }, launchableSystemApps = pkgs)
        fun hasGlobal(pkg: String) = ForegroundRuleSnapshot(TopActivity(pkg), false, graph.summary(pkg))
            .globalRules.any { graph.identities[it]?.isUnifiedGlobalSplash == true }
        assertTrue(hasGlobal("com.heytap.browser"))
        assertTrue(hasGlobal("com.android.thememanager"))
        assertTrue(hasGlobal("com.xiaomi.market"))
        assertFalse("同名专属开屏让位不能被桌面入口覆盖", hasGlobal("com.bbk.theme"))
        assertTrue(graph.definitions.appIdToRules.getValue("com.android.thememanager").isNotEmpty())
    }

    @Test fun actualBundledDoubanRequiresManualEnableForGlobalSplash() {
        val loaded = GkdNativeLoader.load(File("src/main/assets/gkd.json5").readText())
        val global = loaded.global.filter { it.isUnifiedGlobalSplash }
        assertTrue(global.isNotEmpty())
        assertTrue(global.none { it.matchesGlobalApp("com.douban.frodo", false, false) })
        val catalog = catalog(loaded)
        val snapshot = ForegroundRuleSnapshot(TopActivity("com.douban.frodo"), false,
            catalog.summary("com.douban.frodo"))
        assertTrue(snapshot.activityRules.any { catalog.identities[it]?.category == RuleCategory.SPLASH })
        assertTrue(snapshot.globalRules.none { catalog.identities[it]?.isUnifiedGlobalSplash == true })
        val explicit = catalog(loaded, manual = true)
        assertTrue(ForegroundRuleSnapshot(TopActivity("com.douban.frodo"), false,
            explicit.summary("com.douban.frodo")).globalRules.isNotEmpty())
    }
}
