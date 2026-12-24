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
            isArticleRule = { rule -> optIn && graph.identities[rule]?.let {
                InAppAdActionSafety.flow(it) == InAppAdActionSafety.Flow.ARTICLE
            } == true })
        if (optIn) assertTrue(queryScopes.all { it == 1 })
        for ((rule, count) in counts) {
            assertEquals(count + if (result) actions.count { it == rule.key } else 0,                 (rule.executionIdentity as RuleExecutionState).actionCount.value)
        }
        actions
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
        assertEquals(68, nativeCount)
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
