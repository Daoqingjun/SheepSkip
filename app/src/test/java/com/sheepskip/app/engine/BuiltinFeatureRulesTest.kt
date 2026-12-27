package com.sheepskip.app.engine

import java.io.File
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

class BuiltinFeatureRulesTest {
    @Test fun djcityBundledRulesUseMatchedNodesRatherThanFixedPixelRegions() {
        val assets = File("src/main/assets")
        val sources = listOf(assets.resolve("gkd.json5"), assets.resolve("rules_brand.json")) +
            assets.resolve("auxiliary").listFiles().orEmpty().filter { it.extension == "json5" }
        var checked = 0
        for (file in sources) {
            val sub = li.gkd.app.subscription.RawSubscriptionParser.parse(file.readText())
            for (group in sub.apps.filter { it.id == "com.tencent.djcity" }.flatMap { it.groups }) {
                for (rule in group.rules) {
                    checked++
                    assertNull(file.name, rule.position)
                    assertNull(file.name, rule.swipeArg)
                    assertFalse(file.name, rule.getAllSelectorStrings().any {
                        Regex("\\[(?:left|top|right|bottom|width|height)\\s*=\\s*[0-9]+").containsMatchIn(it)
                    })
                }
            }
        }
        assertTrue(checked >= 5)
    }

    @Test fun douyinPromotionGroupsKeepNativeSwipeAndExistingSelectors() {
        val loaded = GkdNativeLoader.load(File("src/main/assets/gkd.json5").readText())
        for ((pkg, key) in mapOf("com.ss.android.ugc.aweme" to 24, "com.ss.android.ugc.aweme.lite" to 13)) {
            val raw = loaded.subscription.apps.single { it.id == pkg }.groups.single { it.key == key }
            assertNull(raw.validationError?.toString(), raw.validationError)
            val rule = raw.rules.single()
            assertTrue(rule.matches.orEmpty().any { it.contains("广告") })
            val swipe = requireNotNull(rule.swipeArg)
            assertEquals("screenWidth/2", swipe.start.x)
            assertEquals("screenHeight * 0.6", swipe.start.y)
            assertEquals("screenHeight * 0.3", swipe.end!!.y)
            assertEquals(200L, swipe.duration)
            assertNull(raw.matchTime)
        }
    }

    @Test fun promotedLocalSplashRulesUseNativeTargetsWithoutDevicePixelRegions() {
        val loaded=GkdRuleDocument.load(GkdRuleDocument.parse(File("src/main/assets/rules_brand.json").readText()),RuleSource.GKD)
        val promoted=loaded.models.filter { it.groupKey==2026121901 }
        assertEquals(4,promoted.size)
        assertEquals(setOf("com.tencent.djcity","com.MobileTicket","cmb.pb"),promoted.map {it.pkg}.toSet())
        assertTrue(promoted.all {it.category==RuleCategory.SPLASH && it.skipType=="splash" && !it.activityIds.isNullOrEmpty() && it.matchTimeMs==10000L})
        assertTrue("Device-bound learned regions must not become shared built-ins", loaded.models.none { it.learnedRegion })
        assertTrue(loaded.models.none { it.id=="learned:com.xunlei.downloadprovider:1797430962709" })
        assertTrue(loaded.models.none { rule -> (rule.contextSelectors + rule.matchSelector).any {
            Regex("\\[(?:left|top)\\s*=\\s*[1-9][0-9]*\\]").containsMatchIn(it)
        } })
        assertEquals(setOf("brand_xunlei_skip_vid","brand_xunlei_skip_text"),
            loaded.models.filter {it.pkg=="com.xunlei.downloadprovider"}.map {it.id}.toSet())
        assertEquals(listOf("cmb.pb.app.mainframe.container.PBMainActivity"),promoted.single {it.pkg=="cmb.pb"}.activityIds)
    }

    private fun rule() = BuiltinFeatureRules.load(File("src/main/assets/rules_features.json5").readText())
        .getValue("com.alibaba.android.rimet").single()

    @Test fun viewOriginalRemainsBuiltinFeatureWithHistoricalIdentityAndVerifiedControl() {
        val r = rule()
        assertEquals("brand_dingtalk_view_original", r.id)
        assertEquals("功能类-查看原图", r.groupName)
        assertEquals(SkipType.FEATURE.key, r.skipType)
        assertEquals(RuleCategory.INAPP, r.category)
        assertNotNull(r.nativeScopeId)
        assertTrue(r.matchSelector.contains("photo_page_download_origin"))
        assertTrue(r.matchSelector.contains("查看原图"))
        assertTrue(r.fastQuery)
        assertNull(r.nativeActionMaximum)
        assertNull(r.nativeMatchTimeMs)
        assertEquals(1_000L, r.actionCooldownMs(999L))
        assertTrue(r.activityIds.orEmpty().any { it.endsWith("PicViewActivity") })
    }

    @Test fun eachNewImageCanRunAfterCooldownInSameActivityWithoutQuotaReset() {
        val r = rule()
        r.compile()
        assertTrue(r.valid)
        r.wakeAt = 10_000
        repeat(12) { image ->
            val now = 10_000L + image * 1_100L
            assertEquals(NativeRuleSchedule.Status.READY, NativeRuleSchedule.state(r, now, true).status)
            assertTrue(NativeRuleRuntime.actionAllowed(r, listOf(r), now))
            r.actionCount++
            r.lastActionAt = now
            assertFalse(NativeRuleRuntime.actionAllowed(r, listOf(r), now + 999L))
        }
        assertEquals(12, r.actionCount)
        assertFalse(r.dormant)
        assertFalse(ActionFeedbackPolicy.shouldPrompt(r.category, r.skipType))
    }

    @Test fun qqOriginalRearmsOnlyAfterAllImagesAreDeselectedAndSurvivesActivityTransition() = runBlocking {
        val loaded = GkdNativeLoader.load(File("src/main/assets/rules_features.json5").readText())
        var time = 10000L
        val runtime = RuleRuntime(now = { time })
        val catalog = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten(),
            runtime, { null }, { _, _ -> true })
        val pkg = "com.tencent.mobileqq"
        fun snapshot(activity: String) = ForegroundRuleSnapshot(TopActivity(pkg, activity), false, catalog.summary(pkg))
        val qqGroup = loaded.subscription.apps.single { it.id == pkg }.groups.single()
        assertNull(qqGroup.validationError?.toString(), qqGroup.validationError)
        var current = snapshot("com.tencent.mobileqq.activity.SplashActivity")
        assertEquals(3, current.currentRules.size)
        val foreground = GkdForegroundRuleState()
        var selected = 1
        var checked = false
        var clicks = 0
        val nodes = object : RuleQueryNodes<Int> {
            override suspend fun root() = 1
            override fun appId(node: Int) = pkg
            override suspend fun refresh(node: Int) = node
            override suspend fun match(rule: ResolvedRule, node: Int) = node.takeIf {
                if (rule.key == 1) selected == 0 else selected > 0 && !checked
            }
            override suspend fun perform(rule: ResolvedRule, node: Int): ActionResult {
                if (rule.parameters.action != "none") { clicks++; checked = true }
                return ActionResult(rule.parameters.action ?: "clickNode", true)
            }
        }
        suspend fun query() = queryRules(MatchWork(time, MatchTimingPolicy(), MatchDiagnostics()) { true },
            current, nodes, null, false, { true }, { _, _, _ -> }, {}, { rule, _, _ -> rule.trigger() })
        query()
        assertEquals(1, clicks)
        time += 75
        val next = snapshot("com.tencent.qqnt.qbasealbum.WinkHomeActivity")
        foreground.apply(runtime, catalog.definitions, current, next, false, true, false, time)
        current = next
        checked = false // QQ may report an older unchecked node during the transition.
        query()
        assertEquals(1, clicks)
        time += 2000
        query() // Explicitly unchecking original while an image remains selected is respected.
        assertEquals(1, clicks)
        repeat(4) {
            selected = 0; checked = false; time += 2000; query()
            query() // Repeated zero-selection events do not consume the next selection cycle.
            selected = 1; time += 1100; query()
            assertTrue(checked)
            val previousClicks = clicks
            checked = false; time += 2000; query()
            assertEquals(previousClicks, clicks)
        }
        assertEquals(5, clicks)
    }

    @Test fun qqBuiltinReplacesSubscriptionGroupWithoutChangingItsHistoricalClickId() {
        val loaded = GkdNativeLoader.load(File("src/main/assets/rules_features.json5").readText())
        val qq = loaded.byApp.getValue("com.tencent.mobileqq")
        assertEquals("gkd:com.tencent.mobileqq:10:0:0", qq.first().id)
        assertEquals(listOf(0, 1, 2), qq.map { it.key })
        assertEquals(ActionKind.NONE, qq[1].actionKind)
        assertEquals("app", qq.first().resetMatch)
    }

    @Test fun wechatViewerRemainsExecutableAfterBuiltinReplacesSubscriptionModels() {
        val bundled = GkdNativeLoader.load(File("src/main/assets/gkd.json5").readText())
        val builtin = GkdNativeLoader.load(File("src/main/assets/rules_features.json5").readText())
        val pkg = "com.tencent.mm"
        builtin.subscription.apps.flatMap { it.groups }.forEach { assertNull(it.validationError?.toString(), it.validationError) }
        val replacements = builtin.byApp.getValue(pkg)
        val ids = replacements.map { it.id }.toSet()
        val models = bundled.byApp.values.flatten().filterNot { it.id in ids } + bundled.global +
            builtin.byApp.values.flatten()
        val catalog = GkdExecutionCatalog(listOf(bundled.subscription, builtin.subscription), models,
            RuleRuntime(now = { 10_000L }), { null }, { _, _ -> true })
        val group = builtin.subscription.apps.single { it.id == pkg }.groups.single { it.key == 9 }
        assertNull(group.validationError?.toString(), group.validationError)
        val viewer = catalog.summary(pkg).appIdToRules.getValue(pkg).filter { it.g.group.key == 9 }
        assertEquals(2, viewer.size)
        assertTrue(viewer.all { it.matchActivity(pkg, "$pkg.ui.chatting.gallery.ImageGalleryUI") })
        assertTrue(viewer.all { catalog.identities[it]?.nativeSubscriptionId == builtin.subscriptionId })
        val sender = catalog.summary(pkg).appIdToRules.getValue(pkg).filter { it.g.group.key == 7 }
        assertEquals(13, sender.size)
        assertEquals(12, sender.count { it.matchActivity(pkg, "$pkg.plugin.gallery.ui.ImagePreviewUI") })
        assertEquals(7, sender.count { it.matchActivity(pkg, "$pkg.plugin.gallery.ui.AlbumPreviewUI") })
    }

    @Test fun wechatOriginalRearmsAcrossSelectionCyclesWithoutUndoingManualChoice() = runBlocking {
        val loaded = GkdNativeLoader.load(File("src/main/assets/rules_features.json5").readText())
        var time = 10_000L
        val runtime = RuleRuntime(now = { time })
        val pkg = "com.tencent.mm"
        val catalog = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten(),
            runtime, { null }, { _, _ -> true })
        var snapshot = ForegroundRuleSnapshot(TopActivity(pkg, "$pkg.plugin.gallery.ui.AlbumPreviewUI"), false, catalog.summary(pkg))
        val foreground = GkdForegroundRuleState()
        fun move(activity: String) {
            val next = ForegroundRuleSnapshot(TopActivity(pkg, "$pkg.$activity"), false, catalog.summary(pkg))
            foreground.apply(runtime, catalog.definitions, snapshot, next, false, true, false, time)
            snapshot = next
        }
        assertEquals(7, snapshot.currentRules.size)
        var selected = false
        var checked = false
        var clicks = 0
        val recorded = mutableListOf<com.sheepskip.app.data.SkipRecord>()
        val nodes = object : RuleQueryNodes<Int> {
            override suspend fun root() = 1
            override fun appId(node: Int) = pkg
            override suspend fun refresh(node: Int) = node
            override suspend fun match(rule: ResolvedRule, node: Int) = node.takeIf {
                when (rule.key) {
                    4 -> !selected
                    1, 5 -> selected && !checked
                    else -> false
                }
            }
            override suspend fun perform(rule: ResolvedRule, node: Int): ActionResult {
                if (rule.parameters.action != "none") { clicks++; checked = true }
                return ActionResult(rule.parameters.action ?: "clickNode", true)
            }
        }
        suspend fun query() = queryRules(MatchWork(time, MatchTimingPolicy(), MatchDiagnostics()) { true },
            snapshot, nodes, null, false, { true }, { _, _, _ -> }, {}, { rule, _, result ->
                rule.trigger()
                val model = checkNotNull(catalog.identities[rule])
                if (result.result && result.action != "none")
                    recorded.add(com.sheepskip.app.data.SkipRecord(pkg, "微信", time, "inapp", result.action,
                        model.id, groupName = model.groupName, skipType = model.skipType))
            })
        query()
        assertEquals(0, clicks)
        assertTrue(recorded.isEmpty())
        repeat(4) { cycle ->
            selected = true; checked = false; time += 1500; query()
            assertEquals(cycle + 1, clicks)
            assertTrue(checked)
            checked = false; time += 1500; query()
            assertEquals(cycle + 1, clicks)
            // 相册 -> 预览 -> 相册仍是同轮，不能重新勾回用户取消的原图。
            move("plugin.gallery.ui.ImagePreviewUI"); time += 1500; query()
            move("plugin.gallery.ui.AlbumPreviewUI"); time += 1500; query()
            assertEquals(cycle + 1, clicks)
            if (cycle % 2 == 0) {
                // 对照111419日志：直接退出换聊天，无零选图事件，再进入相册。
                move("ui.LauncherUI"); time += 1500
                move("plugin.gallery.ui.AlbumPreviewUI")
            } else {
                selected = false; time += 1500; query(); query()
            }
        }
        assertEquals(clicks, recorded.size)
        assertEquals(4, recorded.size)
        assertTrue(recorded.all { it.groupName == "功能类-自动[选中]发送原图" && it.skipType == "feature" })
        assertEquals(4, com.sheepskip.app.data.skipStatsByType(pkg, recorded, emptyList())["feature"]?.count)
    }

    @Test fun wechatViewOriginalRecordsOnlyAcceptedClicksAndKeepsGroupIdentity() = runBlocking {
        val loaded = GkdNativeLoader.load(File("src/main/assets/rules_features.json5").readText())
        var time = 10000L
        val runtime = RuleRuntime(now = { time })
        val pkg = "com.tencent.mm"
        val catalog = GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten(),
            runtime, { null }, { _, _ -> true })
        val snapshot = ForegroundRuleSnapshot(TopActivity(pkg, "$pkg.ui.chatting.gallery.ImageGalleryUI"), false, catalog.summary(pkg))
        var accepted = false
        val recorded = mutableListOf<String>()
        val nodes = object : RuleQueryNodes<Int> {
            override suspend fun root() = 1
            override fun appId(node: Int) = pkg
            override suspend fun refresh(node: Int) = node
            override suspend fun match(rule: ResolvedRule, node: Int) = node.takeIf { rule.g.group.key == 9 && rule.key == 0 }
            override suspend fun perform(rule: ResolvedRule, node: Int) = ActionResult("clickNode", accepted)
        }
        suspend fun query() = queryRules(MatchWork(time, MatchTimingPolicy(), MatchDiagnostics()) { true },
            snapshot, nodes, null, false, { true }, { _, _, _ -> }, {}, { rule, _, result ->
                rule.trigger()
                val model = checkNotNull(catalog.identities[rule])
                if (result.result && result.action != "none") recorded.add(model.groupName)
                assertFalse(ActionFeedbackPolicy.shouldPrompt(model.category, model.skipType))
            })
        query()
        assertTrue(recorded.isEmpty())
        accepted = true; time += 1500; query()
        assertEquals(listOf("功能类-自动查看原图"), recorded)
    }

    @Test fun builtinFeatureIsNotOverwrittenByOpeningAdQuotaOrTimeLimit() {
        val feature = rule()
        feature.wakeAt = 10_000
        feature.actionCount = 500
        assertEquals(NativeRuleSchedule.Status.READY,
            NativeRuleSchedule.state(feature, 86_400_000, true).status)
        assertEquals(NativeRuleSchedule.Status.PREREQUISITE,
            NativeRuleSchedule.state(feature, 86_400_000, false).status)
    }

    @Test fun hongguoMainAndBrandDefaultOffIsOnlyAnAdapterPolicy() {
        val loaded = GkdNativeLoader.load(File("src/main/assets/gkd.json5").readText())
        val before = li.gkd.app.subscription.SubscriptionJson.toJson5String(loaded.subscription)
        for (pkg in listOf("com.phoenix.read", "com.kylin.read")) {
            val app = loaded.subscription.apps.single { it.id == pkg }
            val group = app.groups.single { it.key == 1 }
            val rules = loaded.byApp.getValue(pkg).filter { it.groupKey == 1 }
            assertEquals(if (pkg == "com.phoenix.read") 2 else 1, rules.size)
            assertEquals(group.rules.map { it.swipeArg?.duration }, rules.map { it.swipeDurationMs })
            assertTrue(rules.all { it.defaultEnabled == false })
            assertNull("第三方定义不改写", group.enable)
            for (enable in listOf<Boolean?>(null, true, false)) {
                val updated = loaded.subscription.copy(version = 700, apps = listOf(app.copy(
                    groups = listOf(group.copy(enable = enable)))))
                assertEquals(rules.map { false }, GkdNativeLoader.adapt(updated, "gkd")
                    .byApp.getValue(pkg).filter { it.groupKey == 1 }.map { it.defaultEnabled })
                assertEquals(rules.map { enable }, GkdNativeLoader.adapt(updated, "aux:test")
                    .byApp.getValue(pkg).filter { it.groupKey == 1 }.map { it.defaultEnabled })
                assertEquals(rules.map { enable }, GkdNativeLoader.adapt(updated.copy(id = -2), "gkd")
                    .byApp.getValue(pkg).filter { it.groupKey == 1 }.map { it.defaultEnabled })
            }
            val other = loaded.subscription.copy(apps = listOf(app.copy(groups = listOf(group.copy(key = 99, enable = true)))))
            assertTrue(GkdNativeLoader.adapt(other, "gkd").byApp.getValue(pkg).all { it.defaultEnabled == true })
            val renamed = loaded.subscription.copy(apps = listOf(app.copy(groups = listOf(
                group.copy(name = "功能类-其它上滑用途", enable = true)))))
            assertTrue(GkdNativeLoader.adapt(renamed, "gkd").byApp.getValue(pkg).all { it.defaultEnabled == true })
        }
        val originals = GkdNativeLoader.load(File("src/main/assets/rules_features.json5").readText())
        val dingtalk = originals.byApp.getValue("com.alibaba.android.rimet").single()
        assertEquals(true, dingtalk.defaultEnabled)
        assertTrue(dingtalk.matchSelector.contains("查看原图"))
        assertEquals(before, li.gkd.app.subscription.SubscriptionJson.toJson5String(loaded.subscription))
        val brands = GkdNativeLoader.load(File("src/main/assets/rules_brand.json").readText())
        assertEquals(false, brands.byApp.getValue("com.kylin.read").single().defaultEnabled)
        assertNull(brands.subscription.apps.single { it.id == "com.kylin.read" }.groups.single().enable)
    }

    @Test fun hongguoManjuSwipeUpRuleLoadsAsExecutableSwipe() {
        val loaded = GkdNativeLoader.load(File("src/main/assets/rules_brand.json").readText())
        val pkg = "com.kylin.read"
        val group = loaded.subscription.apps.single { it.id == pkg }.groups.single()
        assertNull(group.validationError?.toString(), group.validationError)
        val rule = loaded.byApp.getValue(pkg).single()
        assertEquals("gkd:com.kylin.read:202611141:0:0", rule.id)
        assertEquals(SkipType.FEATURE.key, rule.skipType)
        assertEquals(RuleCategory.INAPP, rule.category)
        assertEquals(ActionKind.SWIPE_ARG, rule.actionKind)
        assertTrue(rule.matchSelector.contains("desc='广告'"))
        assertTrue(rule.activityIds.orEmpty().any { it.endsWith("ShortSeriesLandActivity") })
        assertEquals(250L, rule.swipeDurationMs)
        assertEquals(1_000L, rule.actionCooldownMs(999L))
        assertFalse(ActionFeedbackPolicy.shouldPrompt(rule.category, rule.skipType))
    }

}
