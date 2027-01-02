package com.sheepskip.app.data

import android.content.SharedPreferences
import com.sheepskip.app.engine.SkipType
import com.sheepskip.app.engine.LearnStrategy
import com.sheepskip.app.engine.LearningSnapshotStore
import com.sheepskip.app.engine.logicalId
import com.sheepskip.app.ui.pages.LearningStatus
import com.sheepskip.app.ui.pages.detail
import com.sheepskip.app.ui.pages.status
import org.junit.Assert.*
import org.junit.Test

class SettingsSwitchTest {
    @Test fun mayaOriginalPhotoRulesAreOptInOnBothPages() {
        val doc = com.sheepskip.app.engine.GkdRuleDocument
        val settings = Settings(preferences(), SELF)
        val rules = doc.load(doc.parse(java.io.File("src/main/assets/rules_brand.json").readText())).models
            .filter { it.pkg == "my.maya.android" && it.skipType == "feature" }
        val group = "功能类-点击原图"
        assertEquals(setOf(group), rules.map { it.groupName }.toSet())
        assertEquals(1, rules.map { it.groupKey }.distinct().size)
        assertEquals(setOf(0, 1), rules.map { it.key }.toSet())
        val pkg = "my.maya.android"
        assertTrue(rules.none { settings.isRuleEnabled(pkg, it) })
        settings.setGroupEnabled(pkg, group, true)
        assertTrue(rules.all { settings.isRuleEnabled(pkg, it) })
        settings.setGroupEnabled(pkg, group, false)
        assertEquals(2, rules.size)
        rules.forEach {
            assertFalse(settings.isRuleEnabled(it.pkg, it))
            assertTrue(it.nativeRuleJson.orEmpty().contains("原图"))
        }
    }

    @Test fun promotedRulesUseSplashOnlyDefaultsAndCountOnce() {
        val doc = com.sheepskip.app.engine.GkdRuleDocument
        val models = doc.load(doc.parse(java.io.File("src/main/assets/rules_brand.json").readText())).models
            .filter { it.groupKey == 2027010201 }
        val settings = Settings(preferences(), SELF)
        assertEquals(8, models.size)
        assertEquals(8, models.map { it.pkg }.distinct().size)
        assertEquals(2, models.count { it.skipType == "splash" })
        models.forEach { rule ->
            assertEquals(rule.pkg, rule.skipType == "splash", settings.isRuleEnabled(rule.pkg, rule))
        }
        val own = models.map { it.copy(nativeSubscriptionId = doc.LOCAL_ID, groupName = "本地补充") }
        val inventory = com.sheepskip.app.engine.RuleInventory.count(models.asSequence(), emptySequence(), own.asSequence())
        assertEquals(8, inventory.total)
        assertEquals(8, inventory.byApp.size)
        assertEquals(8, inventory.local)
    }

    @Test fun hykbCopiesHaveIndependentSwitchesAndOneEligibleWinnerAfterReload() {
        val pkg = "com.xmcy.hykb"
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        val doc = com.sheepskip.app.engine.GkdRuleDocument
        val brand = doc.load(doc.parse(java.io.File("src/main/assets/rules_brand.json").readText()))
        val builtin = brand.models.single { it.pkg == pkg }
        val own = doc.load(doc.parse("""{id:${doc.LOCAL_ID},version:1,name:'本机',apps:[{id:'$pkg',groups:[{
            key:0,name:'${builtin.groupName}',rules:[{key:1,matches:'[vid="skip"]',action:'clickCenter',
            _sheepskip:{id:'${builtin.id}',source:'LEARNED',category:'SPLASH',type:'splash'}}]}]}]}"""))
        val local = own.models.single()
        assertEquals(local.id, builtin.id)
        assertNotEquals(local.switchId, builtin.switchId)
        assertNotEquals(local.switchGroup, builtin.switchGroup)
        val old = SkipRecord(pkg, "好游快爆", 1L, "splash", "", builtin.id, groupName = builtin.groupName)
        val differentGroup = listOf(local.copy(groupName = "快照"))
        assertEquals(builtin.switchId, old.withSourceSwitch(brand.models, differentGroup).ruleId)
        assertEquals(local.switchId, old.copy(groupName = "快照").withSourceSwitch(brand.models, differentGroup).ruleId)
        assertSame(old, old.withSourceSwitch(brand.models, own.models))
        settings.setAppEnabled(pkg, true)
        settings.setTypeEnabled(pkg, "splash", true)
        fun checkCopies(localOn: Boolean, builtinOn: Boolean) {
            val restored = Settings(prefs, SELF)
            assertEquals(localOn, restored.isRuleEnabled(pkg, local))
            assertEquals(builtinOn, restored.isRuleEnabled(pkg, builtin))
            val catalog = com.sheepskip.app.engine.GkdExecutionCatalog(emptyList(), emptyList(),
                li.gkd.app.rule.RuleRuntime(now={10000L}), { null }, { app, rule -> restored.isRuleEnabled(app, rule) },
                nativeDocuments = listOf(brand, own))
            val expected = when { localOn -> listOf(doc.LOCAL_ID); builtinOn -> listOf(doc.BUILTIN_ID); else -> emptyList() }
            assertEquals(expected, catalog.summary(pkg).appIdToRules[pkg].orEmpty().map { it.subsItem.id })
        }
        checkCopies(true, true)
        settings.setRuleDisabled(pkg, local.id, true) // 旧版学习 ID
        checkCopies(false, true)
        settings.setGroupEnabled(pkg, builtin.switchGroup, false)
        checkCopies(false, false)
        settings.enableConfirmedRule(local, listOf(builtin))
        checkCopies(true, false)
        settings.setGroupEnabled(pkg, builtin.switchGroup, true)
        checkCopies(true, true)
        settings.setRuleDisabled(pkg, builtin.switchId, true) // 从内置命中记录停用
        checkCopies(true, false)
        settings.setRuleDisabled(pkg, local.switchId, true)
        checkCopies(false, false)
        settings.setRuleDisabled(pkg, builtin.switchId, false)
        checkCopies(false, true)
        settings.setTypeEnabled(pkg, "splash", false)
        checkCopies(false, false)
    }

    @Test fun weiboHidesOnlyEightRetiredAuxGroupsEvenWhenPreviouslyEnabled() {
        val pkg = "com.sina.weibo"
        val targets = mapOf(
            1L to mapOf(5 to "局部广告-博文内容区与评论区中间卡片广告", 6 to "分段广告-评论区博主内容推荐",
                7 to "局部广告-首页顶部话题分享窗口", 11 to "局部广告-首页顶部签到卡片",
                13 to "局部广告-悬浮广告", 17 to "分段广告-信息流广告"),
            233L to mapOf(5 to "局部广告-博文内容区与评论区中间卡片式广告", 17 to "分段广告-评论区信息流广告"))
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        settings.setAppEnabled(pkg, true)
        for ((id, groups) in targets) {
            val source = "aux:seed-$id"
            val loaded = com.sheepskip.app.engine.GkdNativeLoader.load(
                java.io.File("src/main/assets/auxiliary/$id.json5").readText(), source)
            val rules = loaded.byApp.getValue(pkg)
            val retired = rules.filter { it.groupKey in groups }
            assertEquals(groups, retired.associate { it.groupKey to it.groupName })
            assertEquals(retired.map { it.id }, rules.filter { it.isHiddenSubscriptionGroup }.map { it.id })
            groups.values.forEach { settings.setAuxGroupEnabled(pkg, source, it, true) }
            val before = prefs.all
            val restored = Settings(prefs, SELF)
            for (r in retired) {
                assertFalse(r.copy(pkg = "com.sina.weibocare").isHiddenSubscriptionGroup)
                assertFalse(r.copy(nativeSourceKey = "aux:custom").isHiddenSubscriptionGroup)
                assertFalse(r.copy(nativeSourceKey = null, nativeSubscriptionId = 667L).isHiddenSubscriptionGroup)
                assertTrue(r.copy(groupKey = 999).isHiddenSubscriptionGroup)
                assertFalse(restored.isRuleConfiguredEnabled(r) || restored.isRuleGroupEnabled(pkg, r))
            }
            assertEquals(0, com.sheepskip.app.engine.RuleInventory.count(
                emptySequence(), retired.asSequence(), emptySequence()).total)
            val catalog = com.sheepskip.app.engine.GkdExecutionCatalog(
                listOf(com.sheepskip.app.engine.RuleRepository.SourceSubscription(source, loaded.subscription)),
                rules, li.gkd.app.rule.RuleRuntime(now = { 10_000L }), { null }, restored::isRuleGroupEnabled)
            assertTrue(catalog.summary(pkg).appIdToRules[pkg].orEmpty().none { it.g.group.key in groups })
            assertEquals(before, prefs.all)
        }
        val main = com.sheepskip.app.engine.GkdNativeLoader.load(java.io.File("src/main/assets/gkd.json5").readText())
        val weibo = main.byApp.getValue(pkg)
        assertTrue(weibo.none { it.isHiddenSubscriptionGroup })
        assertEquals(setOf(17, 26, 27), weibo.filter { it.groupName.startsWith("分段广告-") }.map { it.groupKey }.toSet())
    }

    @Test fun coolapkHidesOnlyMengnianCardAdsEvenWithSavedOptIn() {
        val pkg = "com.coolapk.market"
        val source = "aux:seed-1"
        val loaded = com.sheepskip.app.engine.GkdNativeLoader.load(
            java.io.File("src/main/assets/auxiliary/1.json5").readText(), source)
        val rules = loaded.byApp.getValue(pkg)
        val cards = rules.filter { it.groupKey == 0 }
        assertEquals(3, cards.distinctBy { it.logicalId() }.size)
        assertEquals(5, cards.size) // 后两条 anyMatches 各有两个分支
        assertEquals(setOf("分段广告-卡片广告"), cards.map { it.groupName }.toSet())
        assertEquals(cards, rules.filter { it.isHiddenSubscriptionGroup })
        val first = cards.first()
        assertFalse(first.copy(pkg = "other.app").isHiddenSubscriptionGroup)
        assertFalse(first.copy(nativeSourceKey = null, nativeSubscriptionId = 667L).isHiddenSubscriptionGroup)
        assertFalse(first.copy(nativeSourceKey = "aux:custom").isHiddenSubscriptionGroup)
        assertFalse(first.copy(nativeSubscriptionId = 233L).isHiddenSubscriptionGroup)
        assertFalse(first.copy(groupKey = 1, groupName = "分段广告-信息流广告").isHiddenSubscriptionGroup)
        assertTrue(first.copy(groupKey = 99).isHiddenSubscriptionGroup)
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        settings.setAppEnabled(pkg, true)
        settings.setAuxGroupEnabled(pkg, source, first.groupName, true)
        val before = prefs.all
        val restored = Settings(prefs, SELF)
        assertTrue(cards.none { restored.isRuleConfiguredEnabled(it) || restored.isRuleGroupEnabled(pkg, it) })
        assertEquals(0, com.sheepskip.app.engine.RuleInventory.count(
            emptySequence(), cards.asSequence(), emptySequence()).total)
        assertEquals(before, prefs.all)
    }

    @Test fun wechatAuxAdGroupsStayHiddenAcrossSubscriptionUpdatesAndSavedOptIns() {
        val pkg = "com.tencent.mm"
        for ((id, key, title) in listOf(
            Triple(825L, 30, "视频号-评论区广告"),
            Triple(777L, 45, "视频号评论区内广告"),
            Triple(1L, 6, "订阅号文章广告"),
            Triple(233L, 8, "订阅号文章广告反馈"),
            Triple(557L, 35, "订阅号消息内容-广告"),
        )) {
            val source = "aux:seed-$id"
            val original = com.sheepskip.app.engine.GkdNativeLoader.load(
                java.io.File("src/main/assets/auxiliary/$id.json5").readText(), source)
            val wx = original.byApp.getValue(pkg)
            val group = wx.filter { it.groupKey == key }
            assertEquals(setOf("分段广告-$title"), group.map { it.groupName }.toSet())
            assertTrue(title, group.all { it.isHiddenSubscriptionGroup })
            assertTrue(wx.filterNot { it.groupKey == key || it.groupKey == 5 }.none { it.isHiddenSubscriptionGroup })
            val first = group.first()
            assertTrue(first.copy(groupKey = 999).isHiddenSubscriptionGroup)
            assertFalse(first.copy(groupKey = 999, groupName = first.groupName + "-其他").isHiddenSubscriptionGroup)
            assertFalse(first.copy(pkg = "other.app").isHiddenSubscriptionGroup)
            assertFalse(first.copy(nativeSourceKey = "aux:custom").isHiddenSubscriptionGroup)
            assertFalse(first.copy(nativeSubscriptionId = 667L).isHiddenSubscriptionGroup)
            assertFalse(first.copy(nativeSourceKey = null, nativeSubscriptionId = 667L).isHiddenSubscriptionGroup)

            val renamed = "分段广告-更新后改名"
            val prefs = preferences()
            val settings = Settings(prefs, SELF)
            settings.setAppEnabled(pkg, true)
            settings.setAuxGroupEnabled(pkg, source, first.groupName, true)
            settings.setAuxGroupEnabled(pkg, source, renamed, true)
            val before = prefs.all
            val updated = com.sheepskip.app.engine.GkdNativeLoader.load("""{id:$id,name:'test',version:${original.subscription.version + 1},
                apps:[{id:'$pkg',groups:[{key:$key,name:'$renamed',enable:true,rules:[
                    {key:101,matches:'[text="new"]'},{key:102,matches:'[text="extra"]'}]}]}]}""", source)
            val rules = updated.byApp.getValue(pkg)
            assertEquals(2, rules.size)
            val restored = Settings(prefs, SELF)
            assertTrue((group + rules).none { restored.isRuleConfiguredEnabled(it) || restored.isRuleGroupEnabled(pkg, it) })
            val inventory = com.sheepskip.app.engine.RuleInventory.count(emptySequence(), rules.asSequence(), emptySequence())
            assertEquals(0, inventory.total)
            val catalog = com.sheepskip.app.engine.GkdExecutionCatalog(
                listOf(com.sheepskip.app.engine.RuleRepository.SourceSubscription(source, updated.subscription)),
                rules, li.gkd.app.rule.RuleRuntime(now = { 10_000L }), { null }, restored::isRuleGroupEnabled)
            assertTrue(catalog.summary(pkg).appIdToRules[pkg].orEmpty().isEmpty())
            assertEquals(before, prefs.all)
        }
    }

    @Test fun requestedWechatRedPacketGroupsAreHiddenAndCannotBeRevivedBySavedOptIn() {
        val pkg = "com.tencent.mm"
        for ((id, source) in listOf(233L to "aux:seed-233", 666L to "aux:seed-666", 777L to "aux:seed-777")) {
            val loaded = com.sheepskip.app.engine.GkdNativeLoader.load(
                java.io.File("src/main/assets/auxiliary/$id.json5").readText(), source)
            val target = loaded.byApp.getValue(pkg).filter { it.groupKey == 5 }
            assertTrue("$source red packet group exists", target.isNotEmpty())
            if (id != 777L) assertEquals(3, target.size)
            val prefs = preferences()
            val settings = Settings(prefs, SELF)
            settings.setAppEnabled(pkg, true)
            settings.setTypeEnabledFromAppDetail(pkg, SkipType.FEATURE.key, true)
            settings.setAuxGroupEnabled(pkg, source, target.first().groupName, true)
            val before = prefs.all
            assertTrue(target.all { it.isHiddenSubscriptionGroup })
            assertTrue(target.none { settings.isRuleGroupEnabled(pkg, it) })
            assertTrue(target.none { settings.isRuleConfiguredEnabled(it) })
            val catalog = com.sheepskip.app.engine.GkdExecutionCatalog(
                listOf(com.sheepskip.app.engine.RuleRepository.SourceSubscription(source, loaded.subscription)),
                loaded.byApp.values.flatten(), li.gkd.app.rule.RuleRuntime(now = { 10_000L }),
                { null }, settings::isRuleGroupEnabled)
            assertTrue(catalog.summary(pkg).appIdToRules[pkg].orEmpty().none { it.g.group.key == 5 })
            val first = target.first()
            assertFalse(first.copy(pkg = "other.app").isHiddenSubscriptionGroup)
            assertFalse(first.copy(groupKey = 6).isHiddenSubscriptionGroup)
            assertFalse(first.copy(nativeSourceKey = "aux:custom").isHiddenSubscriptionGroup)
            assertFalse(first.copy(nativeSourceKey = null, nativeSubscriptionId = 667L).isHiddenSubscriptionGroup)
            assertTrue(first.copy(groupName = "功能类-订阅更新后改名").isHiddenSubscriptionGroup)
            assertEquals(before, prefs.all)
        }
        val ui = java.io.File("src/main/java/com/sheepskip/app/ui/pages/AppDetailPage.kt").readText()
        val apps = java.io.File("src/main/java/com/sheepskip/app/ui/pages/AppsPage.kt").readText()
        val repo = java.io.File("src/main/java/com/sheepskip/app/engine/RuleRepository.kt").readText()
        assertTrue(ui.contains("!it.isHiddenSubscriptionGroup"))
        assertTrue(apps.contains("filterNot { it.isHiddenSubscriptionGroup }"))
        assertTrue(repo.contains("if (!r.isHiddenSubscriptionGroup) add(pkg, r)"))
    }

    @Test fun akunRedPacketRemainsHiddenAfterSubscriptionUpdateWithoutChangingOtherRulesOrPreferences() {
        val pkg = "com.tencent.mm"
        val source = "aux:seed-777"
        val original = com.sheepskip.app.engine.GkdNativeLoader.load(
            java.io.File("src/main/assets/auxiliary/777.json5").readText(), source)
        val oldGroup = original.byApp.getValue(pkg).first { it.groupKey == 5 }
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        settings.setAppEnabled(pkg, true)
        settings.setTypeEnabledFromAppDetail(pkg, SkipType.FEATURE.key, true)
        settings.setAuxGroupEnabled(pkg, source, oldGroup.groupName, true)
        val renamed = "功能类-订阅更新后的红包"
        settings.setAuxGroupEnabled(pkg, source, renamed, true)
        val before = prefs.all
        val refreshed = com.sheepskip.app.engine.GkdNativeLoader.load("""{id:777,name:'test',version:${original.subscription.version + 1},
            apps:[{id:'$pkg',groups:[{key:5,name:'$renamed',enable:true,rules:[
                {key:101,matches:'[text="new packet"]'},
                {key:102,matches:'[text="new open"]'}]}]}]}""", source)
        val target = refreshed.byApp.getValue(pkg)
        val restored = Settings(prefs, SELF)
        assertEquals(listOf(101, 102), target.map { it.key })
        assertTrue(target.all { it.defaultEnabled == true && it.isHiddenSubscriptionGroup })
        assertTrue(target.none { restored.isRuleConfiguredEnabled(it) || restored.isRuleGroupEnabled(pkg, it) })
        val catalog = com.sheepskip.app.engine.GkdExecutionCatalog(
            listOf(com.sheepskip.app.engine.RuleRepository.SourceSubscription(source, refreshed.subscription)),
            target, li.gkd.app.rule.RuleRuntime(now = { 10_000L }), { null }, restored::isRuleGroupEnabled)
        assertTrue(catalog.summary(pkg).appIdToRules[pkg].orEmpty().isEmpty())
        val first = target.first()
        val unrelated = listOf(first.copy(pkg = "other.app"), first.copy(groupKey = 6),
            first.copy(nativeSourceKey = "aux:custom"), first.copy(nativeSubscriptionId = 667L),
            first.copy(nativeSourceKey = null, nativeSubscriptionId = 667L))
        assertTrue(unrelated.none { it.isHiddenSubscriptionGroup })
        assertTrue(restored.isRuleConfiguredEnabled(first.copy(groupKey = 6)))
        assertTrue(restored.isRuleConfiguredEnabled(first.copy(nativeSourceKey = null, nativeSubscriptionId = 667L)))
        val inventory = com.sheepskip.app.engine.RuleInventory.count(emptySequence(), target.asSequence(), emptySequence())
        assertEquals(0, inventory.total)
        assertTrue(inventory.byApp.isEmpty())
        assertEquals(before, prefs.all)
    }

    @Test fun mijiaGlobalSplashDefaultsOffWithoutChangingDedicatedSplashOrSavedChoices() {
        val pkg = "com.xiaomi.smarthome"
        val prefs = preferences()
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { true }, hasGlobalSplash = { true })
        val before = prefs.all
        assertFalse(settings.isGlobalSplashEnabled(pkg))
        assertTrue(settings.isTypeDefaultDisabled(pkg, Settings.GLOBAL_SPLASH_TYPE))
        assertTrue(settings.isTypeEnabled(pkg, SkipType.SPLASH.key))
        assertTrue(settings.isAppEnabled(pkg))
        assertNull(settings.appEnabledOverride(pkg))
        assertTrue(settings.explicitGlobalSplashApps().isEmpty())
        for (other in listOf("com.xiaomi.smarthome.beta", "com.xiaomi.smarthome2", "other.app"))
            assertTrue(other, settings.isGlobalSplashEnabled(other))
        assertEquals(before, prefs.all)
        settings.setAppEnabled(pkg, true)
        assertFalse(settings.isGlobalSplashEnabled(pkg))
        settings.setGlobalSplashEnabledFromAppDetail(pkg, true)
        val restored = Settings(prefs, SELF, hasDedicatedSplash = { true }, hasGlobalSplash = { true })
        assertTrue(restored.isGlobalSplashEnabled(pkg))
        assertEquals(setOf(pkg), restored.explicitGlobalSplashApps())
        restored.setGlobalSplashEnabledFromAppDetail(pkg, false)
        assertFalse(settings.isGlobalSplashEnabled(pkg))
        assertTrue(settings.isTypeEnabled(pkg, SkipType.SPLASH.key))
        assertFalse(Settings(prefs, SELF, hasGlobalSplash = { true }).isGlobalSplashEnabled(pkg))
    }

    @Test fun splashPackageDefaultsAgreeWithNativeAdmissionAndRespectEverySavedGate() {
        val loaded = com.sheepskip.app.engine.GkdNativeLoader.load(java.io.File("src/main/assets/gkd.json5").readText())
        val kugou = "com.kugou.android"
        val mijia = "com.xiaomi.smarthome"
        val raw = loaded.subscription.copy(apps = loaded.subscription.apps.filter { it.id in setOf(kugou, mijia) })
        val group = raw.globalGroups.single { it.key == 0 }
        val effective = com.sheepskip.app.engine.GlobalSplashPolicy.localDefaultSubscription(raw, group, "main")
        val defaults = com.sheepskip.app.engine.GkdNativeLoader.adapt(effective, "gkd")
        val globalSplash = defaults.global.filter { it.category == com.sheepskip.app.engine.RuleCategory.SPLASH }
        assertTrue(globalSplash.isNotEmpty())
        assertTrue("loader preserves global admission markers", globalSplash.all { it.isUnifiedGlobalSplash })
        assertTrue(kugou in loaded.subscription.globalGroupAppGroupNameDisableMap.getValue(0))
        assertTrue(globalSplash.any { it.matchesGlobalApp(kugou, false, false) })
        for (pkg in listOf(kugou, mijia)) for (gate in listOf("default", "choice", "app", "whitelist", "fallback", "group", "excluded", "brand")) {
            val prefs = preferences()
            fun restoredSettings() = Settings(prefs, SELF,
                hasDedicatedSplash = { id -> defaults.byApp[id].orEmpty().any { it.category == com.sheepskip.app.engine.RuleCategory.SPLASH } },
                hasGlobalSplash = { id -> globalSplash.any { rule ->
                    rule.matchesGlobalApp(id, false, false) &&
                        rule.groupName !in prefs.getStringSet("disabled_groups_$id", mutableSetOf()).orEmpty() &&
                        (rule.groupName in prefs.getStringSet("enabled_groups_$id", mutableSetOf()).orEmpty() || rule.defaultEnabled != false)
                } }, hasGlobalSplashCandidate = { globalSplash.isNotEmpty() })
            val settings = restoredSettings()
            val before = prefs.all
            assertEquals(pkg, pkg == kugou, settings.isGlobalSplashEnabled(pkg))
            assertNull(settings.typeEnabledOverride(kugou, Settings.GLOBAL_SPLASH_TYPE))
            assertTrue(settings.explicitGlobalSplashApps().isEmpty())
            assertEquals(before, prefs.all)
            if (pkg == mijia && gate != "default") settings.setGlobalSplashEnabledFromAppDetail(pkg, true)
            when (gate) {
                "choice" -> settings.setGlobalSplashEnabledFromAppDetail(pkg, pkg == mijia)
                "app" -> settings.setAppEnabled(pkg, false)
                "whitelist" -> settings.setWhitelisted(pkg, true)
                "fallback" -> settings.fallbackEnabled = false
                "group" -> settings.setGroupEnabled(pkg, group.name, false)
                "excluded" -> settings.setTextFallbackExcluded(pkg, true)
                "brand" -> prefs.edit().putStringSet("brand_adapt_off_v2", mutableSetOf(pkg)).commit()
            }
            fun admitted(value: Settings): Boolean {
                val catalog = com.sheepskip.app.engine.GkdExecutionCatalog(listOf(raw),
                    defaults.byApp.values.flatten() + defaults.global, li.gkd.app.rule.RuleRuntime(now = { 10_000L }),
                    { null }, value::isRuleGroupEnabled, globalSplashEnabledApps = value.explicitGlobalSplashApps())
                // 更新提示和青少年模式仍独立授权，不能计为全局开屏准入。
                return catalog.summary(pkg).globalRules.any {
                    catalog.identities.getValue(it).isUnifiedGlobalSplash && it.matchActivity(pkg, "$pkg.Home")
                }
            }
            fun uiOn(value: Settings) = value.isGlobalSplashEnabled(pkg) &&
                globalSplash.any { value.isRuleGroupEnabled(pkg, it) }
            val expected = (gate == "default" && pkg == kugou) || (gate == "choice" && pkg == mijia)
            assertEquals("$pkg/$gate UI", expected, uiOn(settings))
            assertEquals("$pkg/$gate native", expected, admitted(settings))
            val saved = prefs.all
            val restored = restoredSettings()
            assertEquals("$pkg/$gate restored UI", expected, uiOn(restored))
            assertEquals("$pkg/$gate restored native", expected, admitted(restored))
            assertEquals(saved, prefs.all)
            if (gate == "group") {
                settings.setGroupEnabled(pkg, group.name, true)
                assertTrue(settings.isGlobalSplashEnabled(pkg))
                assertTrue(admitted(settings))
            }
        }
    }

    @Test fun biliMiddleAdRemainsOffEvenWithOldOptInAndRefreshedSubscription() {
        val pkg = "tv.danmaku.bili"
        val source = "aux:seed-557"
        val raw = java.io.File("src/main/assets/auxiliary/557.json5").readText()
        val loaded = com.sheepskip.app.engine.GkdNativeLoader.load(raw, source)
        val target = loaded.byApp.getValue(pkg).filter { it.groupKey == 14 }
        assertEquals(listOf(0, 1), target.map { it.key })
        assertTrue(target.all { it.defaultEnabled == false && it.groupName == "局部广告-视频播放页中间的广告" })
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        settings.setAppEnabled(pkg, true)
        settings.setTypeEnabledFromAppDetail(pkg, SkipType.LOCAL_AD.key, true)
        settings.setAuxGroupEnabled(pkg, source, target.first().groupName, true)
        val before = prefs.all
        assertTrue(target.none { settings.isRuleGroupEnabled(pkg, it) })
        val refreshed = com.sheepskip.app.engine.GkdNativeLoader.load("""{id:557,name:'test',version:${loaded.subscription.version + 1},
            apps:[{id:'$pkg',groups:[{key:14,name:'局部广告-改名',enable:true,rules:['[text="new"]']}]}]}""", source)
        val updated = refreshed.byApp.getValue(pkg).single()
        assertTrue(updated.isHiddenBiliMiddleAd)
        assertFalse(Settings(prefs, SELF).isRuleConfiguredEnabled(updated))
        assertTrue(target.all { it.isHiddenBiliMiddleAd })
        val first = target.first()
        val unrelated = listOf(first.copy(pkg = "other.app"), first.copy(groupKey = 15),
            first.copy(nativeSourceKey = null), first.copy(nativeSourceKey = "aux:custom"),
            first.copy(nativeSubscriptionId = 667L))
        assertTrue(unrelated.none { it.isHiddenBiliMiddleAd })
        assertTrue(settings.isRuleGroupEnabled(pkg, first.copy(groupKey = 15)))
        assertEquals(before, prefs.all)
    }

    @Test fun douyinAutoplayIsOptInAndEachAppKeepsItsOwnThreeSteps() {
        val loaded = com.sheepskip.app.engine.GkdNativeLoader.load(java.io.File("src/main/assets/gkd.json5").readText())
        val prefs = preferences()
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { true }, hasDedicatedTeen = { true },
            hasGlobalSplash = { false }, hasGlobalSplashCandidate = { false })
        val groups = mapOf("com.ss.android.ugc.aweme" to 40, "com.ss.android.ugc.aweme.lite" to 19)
        for ((pkg, key) in groups) {
            val steps = loaded.byApp.getValue(pkg).filter { it.groupKey == key }
            assertEquals(3, steps.size)
            assertTrue(steps.none { settings.isRuleGroupEnabled(pkg, it) })
            settings.setAppEnabled(pkg, true)
            settings.setGroupEnabled(pkg, steps.first().groupName, true)
            settings.setTypeEnabledFromAppDetail(pkg, SkipType.FEATURE.key, true)
            val graph = com.sheepskip.app.engine.GkdExecutionCatalog(listOf(loaded.subscription),
                loaded.byApp.values.flatten() + loaded.global, li.gkd.app.rule.RuleRuntime(now = { 10_000L }),
                { null }, settings::isRuleGroupEnabled)
            val current = li.gkd.app.matching.ForegroundRuleSnapshot(li.gkd.app.rule.TopActivity(pkg,
                "com.ss.android.ugc.aweme.main.MainActivity"), false, graph.summary(pkg))
            assertEquals(listOf(1, 2, 3), current.activityRules.filter { it.g.group.key == key }.map { it.key })
            settings.setGroupEnabled(pkg, steps.first().groupName, false)
            assertTrue(steps.none { settings.isRuleGroupEnabled(pkg, it) })
        }
    }

    @Test fun douyinPromotionDefaultsOffUntilExplicitlyEnabled() {
        val loaded = com.sheepskip.app.engine.GkdNativeLoader.load(java.io.File("src/main/assets/gkd.json5").readText())
        for ((pkg, key) in mapOf("com.ss.android.ugc.aweme" to 24, "com.ss.android.ugc.aweme.lite" to 13)) {
            val prefs = preferences()
            val settings = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasDedicatedTeen = { false },
                hasGlobalSplash = { false }, hasGlobalSplashCandidate = { false })
            val rules = loaded.byApp.getValue(pkg)
            val promotion = rules.single { it.groupKey == key }
            val before = prefs.all
            assertFalse(settings.isAppEnabled(pkg))
            assertFalse(settings.isTypeEnabled(pkg, SkipType.FEATURE.key))
            assertFalse(settings.isRuleGroupEnabled(pkg, promotion))
            assertFalse(Settings(prefs, SELF).isRuleGroupEnabled(pkg, promotion))
            assertEquals(before, prefs.all)
            val defaultCatalog = com.sheepskip.app.engine.GkdExecutionCatalog(listOf(loaded.subscription),
                loaded.byApp.values.flatten() + loaded.global, li.gkd.app.rule.RuleRuntime(now = { 10_000L }),
                { null }, settings::isRuleGroupEnabled)
            assertTrue(defaultCatalog.summary(pkg).appIdToRules[pkg].orEmpty()
                .none { defaultCatalog.identities.getValue(it).skipType == SkipType.FEATURE.key })
            settings.setAppEnabled(pkg, true)
            assertFalse(settings.isRuleGroupEnabled(pkg, promotion))
            assertFalse(settings.isRuleGroupEnabled(pkg, promotion.copy(nativeSubscriptionId = 666L)))
            assertFalse(settings.isRuleGroupEnabled(pkg, promotion.copy(nativeSourceKey = "aux:test")))
            assertFalse(settings.isRuleGroupEnabled(pkg, promotion.copy(defaultEnabled = false)))
            settings.setGroupEnabled(pkg, promotion.groupName, true)
            assertTrue(settings.isRuleGroupEnabled(pkg, promotion))
            assertTrue(Settings(prefs, SELF).isRuleGroupEnabled(pkg, promotion))
            val catalog = com.sheepskip.app.engine.GkdExecutionCatalog(listOf(loaded.subscription),
                loaded.byApp.values.flatten() + loaded.global, li.gkd.app.rule.RuleRuntime(now = { 10_000L }),
                { null }, settings::isRuleGroupEnabled)
            val active = catalog.summary(pkg).appIdToRules.getValue(pkg)
                .filter { catalog.identities.getValue(it).skipType == SkipType.FEATURE.key }
            assertEquals(listOf(key), active.map { it.g.group.key }.distinct())
            val native = active.single()
            val action = native.parameters.action ?: native.parameters.position?.let { "clickCenter" }
                ?: native.parameters.swipeArg?.let { "swipe" } ?: "click"
            assertEquals("swipe", action)
            assertTrue(rules.filter { it.skipType == SkipType.FEATURE.key && it.groupKey != key }
                .none { settings.isRuleGroupEnabled(pkg, it) })
            assertFalse(settings.isGlobalSplashEnabled(pkg))
            settings.setGroupEnabled(pkg, promotion.groupName, false)
            assertFalse(settings.isRuleGroupEnabled(pkg, promotion))
            assertFalse(settings.isTypeEnabled(pkg, SkipType.FEATURE.key))
            assertFalse(Settings(prefs, SELF).isRuleGroupEnabled(pkg, promotion))
            settings.setGroupEnabled(pkg, promotion.groupName, true)
            settings.setTypeEnabled(pkg, SkipType.FEATURE.key, false)
            assertFalse(settings.isRuleGroupEnabled(pkg, promotion))
            settings.setTypeEnabled(pkg, SkipType.FEATURE.key, true)
            settings.setAppEnabled(pkg, false)
            assertFalse(settings.isRuleGroupEnabled(pkg, promotion))
            settings.setAppEnabled(pkg, true)
            settings.setWhitelisted(pkg, true)
            assertFalse(settings.isRuleGroupEnabled(pkg, promotion))
        }
    }

    @Test fun douyinPromotionDefaultPreservesExistingOptOutsAndDoesNotWritePreferences() {
        val loaded = com.sheepskip.app.engine.GkdNativeLoader.load(java.io.File("src/main/assets/gkd.json5").readText())
        val pkg = "com.ss.android.ugc.aweme"
        val rule = loaded.byApp.getValue(pkg).single { it.groupKey == 24 }
        for (off in listOf("category", "group", "app", "paused")) {
            val prefs = preferences()
            val editor = prefs.edit()
            when (off) {
                "category" -> editor.putStringSet("disabled_types", setOf("$pkg|feature"))
                "group" -> editor.putStringSet("disabled_groups_$pkg", setOf(rule.groupName))
                "app" -> editor.putBoolean("app_$pkg", false)
                "paused" -> editor.putBoolean("app_$pkg", false).putStringSet("paused_types", setOf("$pkg|feature"))
            }
            editor.commit()
            val settings = Settings(prefs, SELF)
            val before = prefs.all
            assertFalse(off, settings.isRuleGroupEnabled(pkg, rule))
            assertEquals(before, prefs.all)
        }
        val settings = Settings(preferences(), SELF)
        assertFalse(settings.isTypeEnabled("org.example.other", SkipType.FEATURE.key))
        assertFalse(settings.isTypeEnabled("com.ss.android.ugc.aweme.mobile", SkipType.FEATURE.key))
    }

    @Test fun learningCardsTrackLinkedRulesAndSwitchesNotJustArchiveExistence() {
        val settings = Settings(preferences(), SELF)
        val pkg = "app.test"
        val frame = LearningSnapshotStore.Entry(5000, pkg, 194, false)
        val history = LearningSnapshotStore.Entry(5000, pkg, 0, true, true, 2, "learned:$pkg:5000")
        val candidate = LearnCandidate(pkg, "Demo", "$pkg.Home", "关闭", null, null, null,
            "android.widget.Button", intArrayOf(1,2,3,4), null, 0, 5000, strategy = LearnStrategy.TEXT,
            skipType = "segment_ad", step = 2, batch = 4000)
        val factory = com.sheepskip.app.engine.LearnedRuleFactory
        val rule = factory.fromSnapshot(candidate, 5000)
        val window = factory.fromSnapshot(candidate, 5000, windowId = 12)
        val recorded = factory.create(candidate)
        settings.enableConfirmedRule(rule, emptyList())
        assertEquals("194 个节点（不完整）", frame.detail())
        assertEquals("194 个节点", frame.copy(complete = true).detail())
        assertEquals("第 2 步", history.detail())
        assertEquals(LearningStatus.DRAFT, frame.status(settings, emptyList()))
        assertEquals(LearningStatus.DRAFT, frame.status(settings, listOf(recorded, rule.copy(pkg = "other"),
            factory.fromSnapshot(candidate, 50001), rule.copy(id = "${rule.id}:window:bad:1"))))
        assertEquals(LearningStatus.DRAFT, history.status(settings, listOf(rule)))
        assertEquals(LearningStatus.ACTIVE, history.status(settings, listOf(recorded)))
        assertEquals(LearningStatus.ACTIVE, frame.status(settings, listOf(factory.fromSnapshot(candidate, 5000, background = true))))
        val rules = listOf(rule, window)
        settings.setRuleDisabled(pkg, rule.id, true)
        assertEquals(LearningStatus.ACTIVE, frame.status(settings, rules))
        settings.setRuleDisabled(pkg, window.id, true)
        assertEquals(LearningStatus.SAVED, frame.status(settings, rules))
        settings.setRuleDisabled(pkg, rule.id, false)
        settings.setTypeEnabled(pkg, rule.skipType, false)
        assertEquals(LearningStatus.SAVED, frame.status(settings, rules))
        settings.setTypeEnabled(pkg, rule.skipType, true)
        settings.setAppEnabled(pkg, false)
        assertEquals(LearningStatus.SAVED, frame.status(settings, rules))
        settings.setAppEnabled(pkg, true)
        assertEquals(LearningStatus.ACTIVE, frame.status(settings, rules))
        settings.setWhitelisted(pkg, true)
        assertEquals(LearningStatus.SAVED, frame.status(settings, rules))
    }

    @Test fun peerAdSkippingToolsDefaultGlobalSplashOffButExplicitChoiceWins() {
        for(pkg in listOf("me.app.xad","sf.tiaotiaohu.app","com.microfield.dingskip","hello.litiaotiao.app")) {
            val settings=Settings(preferences(),SELF,hasGlobalSplash={true},hasGlobalSplashCandidate={true})
            assertFalse(settings.isGlobalSplashEnabled(pkg))
            settings.setGlobalSplashEnabledFromAppDetail(pkg,true)
            assertTrue(settings.isGlobalSplashEnabled(pkg))
            settings.setGlobalSplashEnabledFromAppDetail(pkg,false)
            assertFalse(settings.isGlobalSplashEnabled(pkg))
        }
    }

    @Test fun confirmedMixedCategoryChainEnablesEveryStepWithoutEnablingOutsideRules() {
        val settings=Settings(preferences(),SELF)
        val pkg="app.test"
        val samples=listOf("segment_ad","other","segment_ad").mapIndexed {index,type->LearnCandidate(
            pkg,"Demo","$pkg.Home","步骤$index",null,null,null,"android.widget.Button",intArrayOf(1,2,3,4),null,0,
            1797568800000L+index,strategy=LearnStrategy.TEXT,skipType=type,step=index+1,batch=1797568800000L)}
        val edits=samples.map {com.sheepskip.app.engine.GkdRuleDocument.customEdit(com.sheepskip.app.engine.GkdRuleDocument.load(
            com.sheepskip.app.engine.GkdRuleDocument.fromModels(listOf(com.sheepskip.app.engine.LearnedRuleFactory.create(it)))).models.single())}
        val models=com.sheepskip.app.engine.GkdRuleDocument.load(com.sheepskip.app.engine.LearnedRuleFactory.chain(
            samples,edits,listOf(emptySet(),setOf(0),setOf(1)),"广告")).models
        val outside=models.first().copy(id="outside",groupName="订阅-分段广告",nativeSubscriptionId=667L)
        settings.setTypeEnabled(pkg,"segment_ad",false)
        settings.setTypeEnabled(pkg,"other",false)
        settings.setAppEnabled(pkg,false)
        models.forEach { settings.enableConfirmedRule(it,listOf(outside)) }
        models.forEach {assertTrue(settings.isRuleConfiguredEnabled(it))}
        assertTrue(settings.isAppEnabled(pkg))
        assertFalse(settings.isRuleGroupEnabled(pkg,outside))
        settings.setRuleDisabled(pkg,models[1].id,true)
        assertFalse(settings.isRuleConfiguredEnabled(models[1]))
        assertTrue(settings.isRuleConfiguredEnabled(models[0]))
    }
    @Test fun snapshotOverwriteKeepsDisabledIdentityAndLinksBothArchives() {
        val settings = Settings(preferences(), SELF)
        val pkg = "app.test"
        val candidate = LearnCandidate(pkg, "Demo", "$pkg.Home", "关闭", null, null, null,
            "android.widget.Button", intArrayOf(1,2,3,4), null, 0, 5000, strategy = LearnStrategy.TEXT,
            skipType = "segment_ad", step = 1, batch = 4000)
        val doc = com.sheepskip.app.engine.GkdRuleDocument
        val factory = com.sheepskip.app.engine.LearnedRuleFactory
        fun sample(at: Long) = doc.load(doc.fromModels(listOf(factory.fromSnapshot(candidate, at)))).models.single()
        val first = doc.saveSnapshot(doc.empty(), sample(5000), now = 100)
        settings.enableConfirmedRule(first.rule, emptyList())
        settings.setRuleDisabled(pkg, first.rule.id, true)
        val next = doc.saveSnapshot(first.document, sample(6000), com.sheepskip.app.engine.GkdRuleDocument.SnapshotSaveMode.REPLACE, listOf(first.rule), now = 200)
        assertEquals(first.rule.id, next.rule.id)
        assertTrue(settings.isRuleDisabled(pkg, next.rule.id))
        val old = LearningSnapshotStore.Entry(5000, pkg, 10, true)
        val newer = LearningSnapshotStore.Entry(6000, pkg, 10, true)
        assertEquals(LearningStatus.SAVED, old.status(settings, listOf(next.rule)))
        assertEquals(LearningStatus.SAVED, newer.status(settings, listOf(next.rule)))
        settings.setRuleDisabled(pkg, next.rule.id, false)
        assertEquals(LearningStatus.ACTIVE, old.status(settings, listOf(next.rule)))
        assertEquals(LearningStatus.ACTIVE, newer.status(settings, listOf(next.rule)))
    }

    @Test fun singleCustomSwitchSurvivesReopenWithoutChangingParentsOrSiblings() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        val pkg = "app.test"
        val rule = com.sheepskip.app.engine.GkdRuleDocument.quickPopupRule(pkg, "App", "提示", "关闭", 1L)
        val sibling = rule.copy(id="sibling")
        settings.enableConfirmedRule(rule, emptyList())
        settings.setRuleDisabled(pkg, sibling.id, true)
        settings.setRuleDisabled(pkg, rule.id, true)
        val reopened = Settings(prefs, SELF)
        assertFalse(reopened.isRuleConfiguredEnabled(rule))
        assertTrue(reopened.isAppEnabled(pkg))
        reopened.setRuleDisabled(pkg, rule.id, false)
        assertTrue(reopened.isRuleConfiguredEnabled(rule))
        assertFalse(reopened.isRuleConfiguredEnabled(sibling))
        reopened.setTypeEnabled(pkg, rule.skipType, false)
        reopened.setAppEnabled(pkg, false)
        reopened.setRuleDisabled(pkg, rule.id, true)
        reopened.setRuleDisabled(pkg, rule.id, false)
        assertFalse(reopened.isAppEnabled(pkg))
        assertFalse(reopened.isRuleConfiguredEnabled(rule))
    }

    @Test fun newConfirmedRuleEnablesCategoryAndApplicationWithoutRevivingSiblings() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        val pkg = "app.test"
        fun local(id: String, type: String = "update") = com.sheepskip.app.engine.GkdRuleDocument.load(
            com.sheepskip.app.engine.GkdRuleDocument.fromModels(listOf(com.sheepskip.app.engine.Rule(
                id, com.sheepskip.app.engine.RuleSource.USER, com.sheepskip.app.engine.RuleCategory.POPUP,
                pkg, "[text=\"知道了\"]", skipType=type)))).models.single()
        val target = local("user:target")
        val old = local("user:old")
        val sibling = target.copy(id="subscription",nativeSubscriptionId=667L,groupName="更新提示-订阅")
        val aux = sibling.copy(id="aux",nativeSourceKey="aux:test",groupName="更新提示-辅助")
        settings.setTypeEnabled(pkg,"update",false)
        settings.enableConfirmedRule(target,listOf(old,sibling,aux))
        assertTrue(settings.isTypeEnabled(pkg,"update"))
        assertTrue(settings.isRuleGroupEnabled(pkg,target))
        assertFalse(settings.isRuleDisabled(pkg,target.id))
        assertTrue(settings.isRuleDisabled(pkg,old.id))
        assertFalse(settings.isRuleGroupEnabled(pkg,sibling))
        assertFalse(settings.isRuleGroupEnabled(pkg,aux))
        val restored=Settings(prefs,SELF)
        assertTrue(restored.isTypeEnabled(pkg,"update"))
        assertTrue(restored.isRuleDisabled(pkg,old.id))
        settings.setAppEnabled(pkg,false)
        settings.enableConfirmedRule(local("new"),listOf(old,sibling))
        assertEquals(true,settings.appEnabledOverride(pkg))
        assertTrue(settings.isAppEnabled(pkg))
        assertEquals(true,settings.typeEnabledOverride(pkg,"update"))
    }

    @Test fun categoryEnableKeepsPreviouslyEnabledLocalAndExplicitlyDisabledRule() {
        val settings=Settings(preferences(),SELF)
        val pkg="app.test"
        fun rule(id:String)=com.sheepskip.app.engine.GkdRuleDocument.load(com.sheepskip.app.engine.GkdRuleDocument.fromModels(listOf(
            com.sheepskip.app.engine.Rule(id,com.sheepskip.app.engine.RuleSource.LEARNED,
                com.sheepskip.app.engine.RuleCategory.INAPP,pkg,"[text=\"知道了\"]",skipType="feature")))).models.single()
        val a=rule("a"); val b=rule("b"); val fresh=rule("fresh")
        settings.setRuleDisabled(pkg,b.id,true)
        settings.enableConfirmedRule(fresh,listOf(a,b))
        assertFalse(settings.isRuleDisabled(pkg,a.id))
        assertTrue(settings.isRuleDisabled(pkg,b.id))
        assertTrue(settings.isRuleGroupEnabled(pkg,a))
        assertTrue(settings.isTypeEnabled(pkg,"feature"))
        settings.setAppEnabled(pkg,false)
        settings.enableConfirmedRule(rule("while-paused"),listOf(a,b,fresh))
        assertFalse("Application pause must not turn previously enabled siblings into disabled rules",settings.isRuleDisabled(pkg,a.id))
        assertTrue(settings.isRuleDisabled(pkg,b.id))
    }

    @Test fun confirmedLocalRuleDoesNotInheritSubscriptionCategoryDefaultOff() {
        val settings = Settings(preferences(), SELF)
        val pkg = "com.chinatelecom.bestpayclient"
        val rule = com.sheepskip.app.engine.Rule("learned:test",com.sheepskip.app.engine.RuleSource.LEARNED,
            com.sheepskip.app.engine.RuleCategory.INAPP,pkg,"[vid=\"btn_wait\"]",skipType="feature",
            activityIds=listOf("$pkg.ui.MainActivity"))
        val loaded = com.sheepskip.app.engine.GkdRuleDocument.load(
            com.sheepskip.app.engine.GkdRuleDocument.fromModels(listOf(rule))).models.single()
        assertTrue("A user-confirmed local rule is enabled without enabling every subscription feature",settings.isRuleGroupEnabled(pkg,loaded))
        assertFalse("Do not enable unrelated subscription feature rules",settings.isTypeEnabled(pkg,"feature"))
        assertFalse(settings.isRuleGroupEnabled(pkg,loaded.copy(defaultEnabled=false)))
        val catalog = com.sheepskip.app.engine.GkdExecutionCatalog(emptyList(),emptyList(),
            li.gkd.app.rule.RuleRuntime(now={10000L}),{ null },settings::isRuleGroupEnabled,
            nativeDocuments=listOf(com.sheepskip.app.engine.GkdRuleDocument.load(
                com.sheepskip.app.engine.GkdRuleDocument.fromModels(listOf(rule)))))
        assertEquals(1,catalog.summary(pkg).appIdToRules[pkg]?.size)
        settings.setTypeEnabledFromAppDetail(pkg,"feature",false)
        assertFalse(settings.isRuleGroupEnabled(pkg,loaded))
        settings.setTypeEnabledFromAppDetail(pkg,"feature",true)
        assertTrue(settings.isRuleGroupEnabled(pkg,loaded))
        settings.setGroupEnabled(pkg,loaded.groupName,false)
        assertFalse(settings.isRuleGroupEnabled(pkg,loaded))
    }

    @Test fun danmuNeedsIndividualConsentEvenAfterLegacyBulkEnable() {
        val pkg = "tv.danmaku.bili"
        val prefs = preferences()
        val s = Settings(prefs, SELF)
        val rule = com.sheepskip.app.engine.GkdNativeLoader.load("""{id:667,name:'test',version:1,apps:[{id:'tv.danmaku.bili',groups:[{key:4,name:'功能类-自动[关闭]弹幕',rules:[{matches:'[desc="关闭弹幕"]'}]}]}]}""").byApp.getValue(pkg).single()
        s.setTypeEnabledFromAppDetail(pkg, rule.skipType, true)
        s.setGroupEnabled(pkg, rule.groupName, true)
        assertFalse(s.isRuleGroupEnabled(pkg, rule))
        s.setGroupEnabled(pkg, rule.groupName, true, individualDanmu = true)
        assertTrue(Settings(prefs, SELF).isRuleGroupEnabled(pkg, rule))
        s.setGroupEnabled(pkg, rule.groupName, false)
        s.setGroupEnabled(pkg, rule.groupName, true)
        assertFalse(s.isRuleGroupEnabled(pkg, rule))
        assertFalse(rule.copy(nativeSourceKey = "aux").requiresDanmuConsent)
        assertFalse(rule.copy(nativeSubscriptionId = 233L).requiresDanmuConsent)
    }

    @Test fun recentSkipSortAndSharedScopeFiltersPersistApartFromApplications() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        settings.appsSortOrder = "RECENT_SKIP"
        settings.setScopeSortOrder(true, "RECENT_SKIP")
        settings.setScopeSortOrder(false, "RECENT_INSTALL")
        settings.setScopeShowsSystem(true, false)
        settings.setScopeShowsUser(false, false)
        val restored = Settings(prefs, SELF)
        assertEquals("RECENT_SKIP", restored.appsSortOrder)
        assertEquals("RECENT_INSTALL", restored.scopeSortOrder(true))
        assertEquals("RECENT_INSTALL", restored.scopeSortOrder(false))
        assertFalse(restored.scopeShowsSystem(true))
        assertFalse(restored.scopeShowsUser(true))
        assertFalse(restored.scopeShowsSystem(false))
        assertFalse(restored.scopeShowsUser(false))
    }

    @Test fun doubanNativeTwoStepChainIsInterruptedByOrdinaryCounterRevisionWrites() = kotlinx.coroutines.runBlocking {
        val pkg = "com.douban.frodo"
        val loaded = com.sheepskip.app.engine.GkdNativeLoader.load(
            java.io.File("src/main/assets/gkd.json5").readText())
        for (scenario in listOf("legacy", "atomic", "configuration")) {
            val atomicStatistics = scenario != "legacy"
            val interrupted = scenario != "atomic"
            val settings = Settings(preferences(), SELF)
            val catalog = com.sheepskip.app.engine.GkdExecutionCatalog(
                listOf(loaded.subscription), loaded.byApp.getValue(pkg),
                li.gkd.app.rule.RuleRuntime(now = { 5_000L }), { null },
                { _, model -> model.pkg == pkg && model.groupName == "开屏广告" })
            val summary = catalog.summary(pkg).copy(globalRules = emptyList())
            val capturedRevision = settings.revision.intValue
            val actions = arrayListOf<Int?>()
            var rejectedCurrent = false
            var statisticsPending = false
            val nodes = object : li.gkd.app.matching.query.RuleQueryNodes<Int> {
                override suspend fun root() = 1
                override fun appId(node: Int) = pkg
                override suspend fun refresh(node: Int) = node
                override suspend fun match(rule: li.gkd.app.rule.ResolvedRule, node: Int): Int? {
                    if (rule.key == 11 && statisticsPending) {
                        // The first action posts recording separately; force its write to arrive
                        // while step two is matching, exactly before the production action recheck.
                        statisticsPending = false
                        if (atomicStatistics) settings.recordAdSkip(0L)
                        else {
                            settings.todayCount = settings.todayCount + 1
                            settings.monthCount = settings.monthCount + 1
                            settings.totalCount = settings.totalCount + 1
                        }
                        if (scenario == "configuration") settings.setGroupEnabled(pkg, "开屏广告", false)
                    }
                    return node.takeIf { rule.key == 10 || rule.key == 11 }
                }
                override suspend fun perform(rule: li.gkd.app.rule.ResolvedRule, node: Int): li.gkd.app.model.ActionResult {
                    actions.add(rule.key)
                    return li.gkd.app.model.ActionResult("clickCenter", true)
                }
            }
            li.gkd.app.matching.query.queryRules(
                li.gkd.app.matching.MatchWork(1, li.gkd.app.matching.input.MatchTimingPolicy(),
                    li.gkd.app.matching.diagnostics.MatchDiagnostics()) { true },
                li.gkd.app.matching.ForegroundRuleSnapshot(li.gkd.app.rule.TopActivity(pkg), false, summary),
                nodes, null, false, {
                    (settings.revision.intValue == capturedRevision).also { if (!it) rejectedCurrent = true }
                }, { _, _, _ -> fail("No invented inter-step delay") }, {},
                { rule, _, _ ->
                    rule.trigger()
                    if (rule.key == 10) statisticsPending = true
                })
            assertEquals(scenario, if (interrupted) listOf(10) else listOf(10, 11), actions)
            assertEquals(scenario, interrupted, rejectedCurrent)
            assertEquals(capturedRevision + when (scenario) {
                "legacy" -> 3
                "configuration" -> 1
                else -> 0
            }, settings.revision.intValue)
            assertEquals(1, settings.todayCount)
            assertEquals(1, settings.monthCount)
            assertEquals(1, settings.totalCount)
        }
    }

    @Test fun ordinaryAccessibilityRecordingUsesStatisticsWithoutInvalidatingNativeRules() {
        val service = java.io.File("src/main/java/com/sheepskip/app/SkipService.kt").readText()
        val recording = service.substringAfter("private fun handleSkip(")
            .substringBefore("private fun showSkipToast(")
        assertTrue(recording.contains("settings.recordAdSkip(now)"))
        assertFalse(recording.contains("settings.todayCount ="))
        assertFalse(recording.contains("settings.monthCount ="))
        assertFalse(recording.contains("settings.totalCount ="))
        assertTrue(recording.contains("AppState.todayCount.value = counts.today"))
        assertTrue(recording.contains("AppState.monthCount.value = counts.month"))
        assertTrue(recording.contains("AppState.totalCount.value = settings.totalCount"))
    }

    @Test fun adCountersCommitOnceAndDoNotInvalidateRuleConfiguration() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        val now = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.ROOT).parse("2026-12-11 12:00")!!.time
        val before = prefs.commits
        val revision = settings.revision.intValue
        val first = settings.recordAdSkip(now)
        assertEquals(1, prefs.commits - before)
        assertEquals(revision, settings.revision.intValue)
        assertEquals(SkipPeriodCounts(1, 1, 1, true), first)
        val readCommits = prefs.commits
        repeat(3) { assertEquals(first, settings.periodCounts(now)) }
        assertEquals(readCommits, prefs.commits)
        val nextDay = java.util.Calendar.getInstance().apply { timeInMillis = now; add(java.util.Calendar.DAY_OF_MONTH, 1) }.timeInMillis
        assertEquals(SkipPeriodCounts(1, 2, 2, true), settings.recordAdSkip(nextDay))
        val nextMonday = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.ROOT).parse("2026-12-14 12:00")!!.time
        assertEquals(SkipPeriodCounts(1, 1, 3, false), settings.recordAdSkip(nextMonday))
        val restored = Settings(prefs, SELF)
        assertEquals(settings.periodCounts(nextMonday), restored.periodCounts(nextMonday))
        assertEquals(3, restored.totalCount)
    }

    @Test fun ordinarySkipCounterWritesRefreshNotificationWithoutRecountingApps() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        val now = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.ROOT)
            .parse("2026-12-13 12:00")!!.time
        settings.setStatDate("2026-12-13"); settings.todayCount = 26
        var queued = false
        var notificationCount = 26
        var appInvalidations = 0
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            com.sheepskip.app.refreshNotificationForPreference(key, { appInvalidations++ }, { queued = true })
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        // Ordinary accessibility writes these directly; it has no explicit refreshStats call.
        repeat(3) { settings.todayCount = settings.todayCount + 1 }
        assertTrue(queued)
        if (queued) notificationCount = settings.periodCounts(now).today
        assertEquals(29, notificationCount)
        assertEquals(0, appInvalidations)
        queued = false
        settings.recordAdSkip(now) // Automation uses an atomic multi-key commit.
        assertTrue(queued)
        assertEquals(30, settings.periodCounts(now).today)
        assertEquals(0, appInvalidations)
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    @Test fun nonCountSettingsInvalidateAppsAndUnregisteredListenerStopsUpdating() {
        val prefs = preferences()
        var refreshes = 0
        var appInvalidations = 0
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            com.sheepskip.app.refreshNotificationForPreference(key, { appInvalidations++ }, { refreshes++ })
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        prefs.edit().putBoolean("app_enabled_test", false).commit()
        assertEquals(1, refreshes)
        assertEquals(1, appInvalidations)
        prefs.edit().putInt("today_count", 1).putString("stat_date", "2026-12-13").commit()
        assertEquals(3, refreshes)
        assertEquals(1, appInvalidations)
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
        prefs.edit().putInt("today_count", 2).commit()
        assertEquals(3, refreshes)
    }

    @Test fun legacyCountersRemainAndPartialWeekDoesNotClaimCompleteHistory() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        val now = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.ROOT).parse("2026-12-11 12:00")!!.time
        settings.setStatDate("2026-12-11"); settings.setMonthKey("2026-12")
        settings.todayCount = 10; settings.monthCount = 80; settings.totalCount = 200
        val counts = settings.recordAdSkip(now)
        assertEquals(SkipPeriodCounts(11, 11, 81, true), counts)
        assertEquals(201, settings.totalCount)
        assertTrue(counts.notificationText().contains("本周至少"))
    }

    @Test fun sharedScopeMigratesUnionOnceAndEmptySelectionCannotResurrectLegacyApps() {
        val prefs = preferences()
        prefs.edit().putStringSet("scoped_service_apps", setOf(APP, SELF, " "))
            .putStringSet("companion_paused_apps", setOf(APP, OTHER)).commit()
        val before = prefs.commits
        val settings = Settings(prefs, SELF)
        assertEquals(setOf(APP, OTHER), settings.serviceScopeApps())
        assertEquals(before + 1, prefs.commits)
        assertEquals(setOf(APP, OTHER), settings.companionPausedApps())
        assertFalse(settings.scopedServiceEnabled)
        assertEquals(before + 1, prefs.commits)
        assertTrue(settings.setScopedServiceApp(APP, false))
        assertEquals(setOf(OTHER), settings.companionPausedApps())
        assertTrue(settings.setCompanionPaused(OTHER, false))
        assertTrue(Settings(prefs, SELF).serviceScopeApps().isEmpty())
        assertTrue(prefs.contains("scoped_service_apps"))
        assertTrue(prefs.contains("companion_paused_apps"))
        assertFalse(settings.setServiceScopeApp(SELF, true))
        assertFalse(settings.setServiceScopeApp(" ", true))
        assertTrue(settings.setScopedServiceEnabled(true))
        assertTrue(settings.setScopedServiceEnabled(false))
        assertTrue(settings.serviceScopeApps().isEmpty())
    }

    @Test fun scopeStopsOrdinaryMatchingButDoesNotChangeAppSwitchOrAutomation() {
        val prefs = preferences()
        val s = Settings(prefs, SELF)
        val before = s.isAppEnabled(APP)
        s.setServiceScopeApp(APP, true)
        assertFalse(s.blocksScopedMatch(APP))
        s.setScopedServiceEnabled(true)
        assertTrue(s.blocksScopedMatch(APP))
        assertFalse(s.blocksScopedMatch(OTHER))
        assertEquals(before, s.isAppEnabled(APP))
        prefs.edit().putBoolean("automation_mode", true).commit()
        assertFalse(s.blocksScopedMatch(APP))
        assertTrue(APP in s.companionPausedApps())
        prefs.edit().putBoolean("automation_mode", false).commit()
        assertTrue(s.blocksScopedMatch(APP))
        s.setServiceScopeApp(APP, false)
        assertFalse(s.blocksScopedMatch(APP))
    }

    @Test fun scopeFiltersInheritLegacyPreferencesAndThenStayShared() {
        val prefs = preferences()
        prefs.edit().putString("companion_sort_order", "RECENT_SKIP")
            .putBoolean("companion_show_user", false).commit()
        val settings = Settings(prefs, SELF)
        assertEquals("RECENT_SKIP", settings.scopeSortOrder(true))
        assertFalse(settings.scopeShowsUser(true))
        settings.setScopeSortOrder(false, "NAME")
        settings.setScopeShowsUser(true, true)
        assertEquals("NAME", Settings(prefs, SELF).scopeSortOrder(true))
        assertTrue(Settings(prefs, SELF).scopeShowsUser(false))
    }

    @Test fun companionPausePersistsIndependentlyOfRulesAndWhitelist() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        settings.setAppEnabled(APP, true)
        settings.setGroupEnabled(APP, GROUP, false)
        val before = prefs.all
        assertTrue(settings.companionPausedApps().isEmpty())
        assertTrue(settings.setCompanionPaused(APP, true))
        assertTrue(APP in Settings(prefs, SELF).companionPausedApps())
        assertEquals(before, prefs.all.filterKeys { it != "service_scope_apps" })
        assertTrue(settings.setCompanionPaused(APP, true))
        assertTrue(settings.setCompanionPaused(APP, false))
        assertTrue(Settings(prefs, SELF).companionPausedApps().isEmpty())
        assertFalse(settings.setCompanionPaused(" ", true))
        assertEquals(before, prefs.all.filterKeys { it != "service_scope_apps" })
    }

    @Test fun newlyAvailableOrdinaryAppDefaultsToGlobalWithoutWritingAWhitelistOrEnableOverride() {
        val pkg = "com.tencent.djcity"
        var installed = false
        val prefs = preferences()
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false },
            hasGlobalSplash = { installed }, defaultSystemWhitelisted = { false })
        val before = prefs.all
        assertFalse(settings.isWhitelisted(pkg))
        assertFalse(settings.isAppEnabled(pkg))
        installed = true
        assertFalse(settings.isWhitelisted(pkg))
        assertTrue(settings.isAppEnabled(pkg))
        assertTrue(settings.isGlobalSplashEnabled(pkg))
        assertNull(settings.appEnabledOverride(pkg))
        assertEquals(before, prefs.all)
    }

    @Test fun launchableSystemDefaultsDoNotRewriteManualWhitelistOrDisabledSwitches() {
        val prefs = preferences()
        val pkg = "system.browser"
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false },
            hasGlobalSplash = { it == pkg }, defaultSystemWhitelisted = { it == "hidden.system" },
            hasGlobalSplashCandidate = { true })
        val before = prefs.all
        assertFalse(settings.isWhitelisted(pkg))
        assertTrue(settings.isWhitelisted("hidden.system"))
        assertTrue(settings.isAppEnabled(pkg))
        assertTrue(settings.isGlobalSplashEnabled(pkg))
        assertTrue(settings.explicitGlobalSplashApps().isEmpty())
        assertEquals(before, prefs.all)
        settings.setGlobalSplashEnabledFromAppDetail(pkg, false)
        assertFalse(settings.isGlobalSplashEnabled(pkg))
        assertFalse(settings.isAppEnabled(pkg))
        settings.setGlobalSplashEnabledFromAppDetail(pkg, true)
        settings.setAppEnabled(pkg, false)
        assertFalse(settings.isGlobalSplashEnabled(pkg))
        settings.setAppEnabled(pkg, true)
        settings.setWhitelisted(pkg, true)
        assertFalse(settings.isGlobalSplashEnabled(pkg))
        assertFalse(settings.isAppEnabled(pkg))
        assertTrue(Settings(prefs, SELF, hasGlobalSplash = { true }).isWhitelisted(pkg))
    }

    @Test fun systemDedicatedPopupCanBeSelectedWithoutTurningOnExcludedGlobalSplash() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { false },
            defaultSystemWhitelisted = { false }, hasGlobalSplashCandidate = { true })
        assertFalse(settings.isWhitelisted(APP))
        assertFalse(settings.isAppEnabled(APP))
        assertFalse(settings.isGlobalSplashEnabled(APP))
        settings.setTypeEnabledFromAppDetail(APP, "popup", true)
        assertTrue(settings.isAppEnabled(APP))
        assertFalse(settings.isGlobalSplashEnabled(APP))
        assertNull(settings.typeEnabledOverride(APP, Settings.GLOBAL_SPLASH_TYPE))
        settings.setWhitelisted(APP, true)
        assertFalse(settings.isAppEnabled(APP))
    }

    @Test fun builtInSystemToolsKeepGlobalSplashOffByDefaultUntilUserTurnsThemOn() {
        // 2026-12-11 用户点名：这些系统内置工具默认不参与全局开屏。
        val pkgs = listOf("com.coloros.gallery3d", "com.android.documentsui",
            "com.coloros.digitalwellbeing", "com.android.contacts", "com.oplus.aimemory",
            "com.heytap.speechassist", "com.heytap.cloud", "com.android.stk", "com.oplus.camera")
        val settings = Settings(preferences(), SELF, hasDedicatedSplash = { false },
            hasGlobalSplash = { true }, hasGlobalSplashCandidate = { true })
        for (pkg in pkgs) {
            assertTrue(pkg, "$pkg|${Settings.GLOBAL_SPLASH_TYPE}" in Settings.DEFAULT_DISABLED_TYPES)
            assertFalse(pkg, settings.isGlobalSplashEnabled(pkg))
            assertFalse(pkg, settings.isAppEnabled(pkg))
            // 未手选时按内置默认关闭；存储里没有人为开关记录。
            assertFalse(pkg, settings.typeEnabledOverride(pkg, Settings.GLOBAL_SPLASH_TYPE) != false)
            assertTrue(pkg, settings.isTypeDefaultDisabled(pkg, Settings.GLOBAL_SPLASH_TYPE))
        }
        // 默认关闭不等于锁定：用户仍可在详情页单独开启。
        val pkg = pkgs.first()
        settings.setGlobalSplashEnabledFromAppDetail(pkg, true)
        assertTrue(settings.isGlobalSplashEnabled(pkg))
        assertTrue(settings.isAppEnabled(pkg))
    }

    @Test fun systemCamerasAndGalleriesKeepGlobalSplashOffByDefaultUntilUserTurnsThemOn() {
        // 2026-12-15 用户点名：各厂商系统相机/相册、谷歌相机/相册默认不跑全局开屏。
        // 取景框与全屏看图节点极少，容易被「自绘开屏」判据误点并弹「翻篇吧」。
        val pkgs = listOf(
            "com.oplus.camera", "com.android.camera", "com.google.android.camera",
            "com.google.android.GoogleCamera", "com.sec.android.app.camera", "com.hihonor.camera",
            "com.coloros.gallery3d", "com.android.gallery3d", "com.miui.gallery",
            "com.google.android.apps.photos"
        )
        val settings = Settings(preferences(), SELF, hasDedicatedSplash = { false },
            hasGlobalSplash = { true }, hasGlobalSplashCandidate = { true })
        for (pkg in pkgs) {
            assertTrue(pkg, "$pkg|${Settings.GLOBAL_SPLASH_TYPE}" in Settings.DEFAULT_DISABLED_TYPES)
            assertFalse(pkg, settings.isGlobalSplashEnabled(pkg))
            assertFalse(pkg, settings.isAppEnabled(pkg))
            assertTrue(pkg, settings.isTypeDefaultDisabled(pkg, Settings.GLOBAL_SPLASH_TYPE))
        }
        // 默认关闭不等于锁定：用户仍可在详情页单独开启。
        val pkg = pkgs.first()
        settings.setGlobalSplashEnabledFromAppDetail(pkg, true)
        assertTrue(settings.isGlobalSplashEnabled(pkg))
        assertTrue(settings.isAppEnabled(pkg))
    }

    @Test fun listFilterAndSortChoicesCommitImmediatelyAndRestoreWithNoRuleChanges() {
        val prefs = preferences()
        val ui = Settings(prefs, SELF)
        ui.setTypeEnabled(APP, "feature", true)
        ui.setGroupEnabled(APP, GROUP, false)
        val before = prefs.all
        assertEquals("NAME", ui.appsSortOrder)
        assertTrue(ui.appsShowSystem)
        assertTrue(ui.appsShowUser)
        ui.appsSortOrder = "RECENT_INSTALL"
        ui.appsShowSystem = false
        ui.appsShowUser = true
        val restored = Settings(prefs, SELF)
        assertEquals("RECENT_INSTALL", restored.appsSortOrder)
        assertFalse(restored.appsShowSystem)
        assertTrue(restored.appsShowUser)
        assertEquals(before, prefs.all.filterKeys { it !in setOf("apps_sort_order", "apps_show_system", "apps_show_user") })
        restored.appsSortOrder = "ENABLED_FIRST"
        restored.appsShowUser = false
        assertEquals("ENABLED_FIRST", ui.appsSortOrder)
        assertFalse(ui.appsShowUser)
        prefs.edit().putString("apps_sort_order", "future_invalid").commit()
        assertEquals("NAME", Settings(prefs, SELF).appsSortOrder)
    }

    @Test fun dedicatedSplashDoesNotDisableGlobalFallbackAndManualOffPersists() {
        val prefs = preferences()
        val pkg = "com.douban.frodo"
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { true }, hasGlobalSplash = { true })
        assertTrue(settings.isAppEnabled(pkg))
        assertTrue(settings.isTypeEnabled(pkg, "splash"))
        assertTrue(settings.isGlobalSplashEnabled(pkg))
        settings.setGlobalSplashEnabledFromAppDetail(pkg, false)
        assertFalse(settings.isGlobalSplashEnabled(pkg))
        assertTrue(settings.isTypeEnabled(pkg, "splash"))
        assertFalse(Settings(prefs, SELF, hasDedicatedSplash = { true }, hasGlobalSplash = { true })
            .isGlobalSplashEnabled(pkg))
        settings.setGlobalSplashEnabledFromAppDetail(pkg, true)
        settings.setTypeEnabledFromAppDetail(pkg, "splash", false)
        assertTrue(settings.isGlobalSplashEnabled(pkg))
        assertFalse(settings.isTypeEnabled(pkg, "splash"))
    }

    @Test fun subscriptionDefaultOffCanBeExplicitlyEnabledWithoutChangingDedicatedOrOtherChoices() {
        val prefs = preferences()
        val pkg = "com.tencent.mobileqq"
        val type = Settings.GLOBAL_SPLASH_TYPE
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { true },
            hasGlobalSplash = { false }, hasGlobalSplashCandidate = { true })
        settings.setGlobalSplashEnabledFromAppDetail(OTHER, false)
        assertFalse(settings.isGlobalSplashEnabled(pkg))
        assertTrue(settings.isTypeEnabled(pkg, "splash"))
        assertTrue(settings.explicitGlobalSplashApps().isEmpty())
        settings.setGlobalSplashEnabledFromAppDetail(pkg, true)
        assertTrue(settings.isGlobalSplashEnabled(pkg))
        assertEquals(setOf(pkg), settings.explicitGlobalSplashApps())
        val reloaded = Settings(prefs, SELF, hasDedicatedSplash = { true },
            hasGlobalSplash = { false }, hasGlobalSplashCandidate = { true })
        assertTrue(reloaded.isGlobalSplashEnabled(pkg))
        assertEquals(false, reloaded.typeEnabledOverride(OTHER, type))
        reloaded.setGlobalSplashEnabledFromAppDetail(pkg, false)
        assertFalse(reloaded.isGlobalSplashEnabled(pkg))
        assertTrue(reloaded.isTypeEnabled(pkg, "splash"))
        assertTrue(reloaded.explicitGlobalSplashApps().isEmpty())
    }

    @Test fun explicitGlobalCanEnableAnAppWithoutDedicatedRulesDespiteSubscriptionDefaultOff() {
        val settings = Settings(preferences(), SELF, hasDedicatedSplash = { false },
            hasGlobalSplash = { false }, hasGlobalSplashCandidate = { true })
        assertFalse(settings.isAppEnabled(OTHER))
        settings.setGlobalSplashEnabledFromAppDetail(OTHER, true)
        assertTrue(settings.isAppEnabled(OTHER))
        assertTrue(settings.isGlobalSplashEnabled(OTHER))
        settings.setAppEnabled(OTHER, false)
        assertFalse(settings.isGlobalSplashEnabled(OTHER))
        assertEquals(setOf(OTHER), settings.explicitGlobalSplashApps())
    }

    @Test fun fluidCloudPreferencePersistsAndDoesNotChangeOtherSettings() {
        val prefs = preferences()
        val ui = Settings(prefs, SELF)
        val service = Settings(prefs, SELF)
        assertFalse(ui.fluidCloudEnabled)
        ui.toastEnabled = false
        ui.recordEnabled = false
        ui.themeMode = "dark"
        val before = prefs.all
        val revision = service.revision.intValue
        ui.fluidCloudEnabled = true
        assertTrue(service.fluidCloudEnabled)
        assertTrue(service.revision.intValue > revision)
        assertEquals(before, prefs.all.filterKeys { it != "fluid_cloud_enabled" })
        val disk = preferences().apply {
            edit().putBoolean("fluid_cloud_enabled", prefs.getBoolean("fluid_cloud_enabled", false)).commit()
        }
        assertTrue(Settings(disk, SELF).fluidCloudEnabled)
        assertTrue(Settings(prefs, SELF).fluidCloudEnabled)
        ui.fluidCloudEnabled = false
        assertFalse(service.fluidCloudEnabled)
        assertFalse(Settings(prefs, SELF).fluidCloudEnabled)
        assertFalse(ui.toastEnabled)
        assertFalse(ui.recordEnabled)
        assertEquals("dark", ui.themeMode)
    }

    @Test fun builtInDefaultDisabledTypesStayOffUntilUserTurnsThemOn() {
        val prefs = preferences()
        val pkg = "com.tencent.workbuddy.app"
        val type = Settings.GLOBAL_SPLASH_TYPE
        assertTrue("$pkg|$type" in Settings.DEFAULT_DISABLED_TYPES)
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true })

        // 未显式选择：该类按内置默认关闭，总闸也跟着关，不给任何路径绕过。
        assertTrue(settings.isTypeDefaultDisabled(pkg, type))
        assertEquals(false, settings.typeEnabledOverride(pkg, type))
        assertFalse(settings.isGlobalSplashEnabled(pkg))
        assertFalse(settings.isAppEnabled(pkg))

        // 名单外的应用保持原有默认，不受牵连。
        assertFalse(settings.isTypeDefaultDisabled(OTHER, type))
        assertTrue(settings.isGlobalSplashEnabled(OTHER))
        assertTrue(settings.isAppEnabled(OTHER))

        // 用户主动开启 = 显式选择，优先于内置默认。
        settings.setGlobalSplashEnabledFromAppDetail(pkg, true)
        assertFalse(settings.isTypeDefaultDisabled(pkg, type))
        assertTrue(settings.isGlobalSplashEnabled(pkg))
        assertTrue(settings.isAppEnabled(pkg))

        // 再关闭写的是显式关闭，不会退化成「默认未启用」。
        settings.setGlobalSplashEnabledFromAppDetail(pkg, false)
        assertFalse(settings.isTypeDefaultDisabled(pkg, type))
        assertFalse(settings.isGlobalSplashEnabled(pkg))
    }

    @Test fun builtInDefaultDisabledSplashPairsAlsoCoverDedicatedCategory() {
        val prefs = preferences()
        val pkg = "com.wpengapp.lightstart"
        assertTrue("$pkg|${SkipType.SPLASH.key}" in Settings.DEFAULT_DISABLED_TYPES)
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { true })

        assertTrue(settings.isTypeDefaultDisabled(pkg, SkipType.SPLASH.key))
        assertFalse(settings.isTypeEnabled(pkg, SkipType.SPLASH.key))
        assertFalse(settings.isAppEnabled(pkg))

        settings.setTypeEnabledFromAppDetail(pkg, SkipType.SPLASH.key, true)
        assertTrue(settings.isTypeEnabled(pkg, SkipType.SPLASH.key))
        assertTrue(settings.isAppEnabled(pkg))
    }

    @Test fun builtInDefaultDisabledAppsStayOffUntilUserTurnsThemOn() {
        val prefs = preferences()
        val pkg = "li.songe.gkd"
        assertTrue(pkg in Settings.DEFAULT_DISABLED_APPS)
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { it == APP })

        // 未显式覆盖：总闸、全局兜底、小程序兜底一起关，但不动存储里的用户选择。
        assertTrue(settings.isDefaultDisabled(pkg))
        assertNull(settings.appEnabledOverride(pkg))
        assertFalse(settings.isAppEnabled(pkg))
        assertFalse(settings.isGlobalSplashEnabled(pkg))
        assertFalse(settings.canUseMiniProgramFallback(pkg))
        // 名单外应用不受影响。
        assertFalse(settings.isDefaultDisabled(APP))
        assertTrue(settings.isAppEnabled(APP))
        assertFalse(settings.isAppEnabled(OTHER))

        // 详情页打开总闸 = 显式开启，优先于默认名单。
        settings.setAppEnabled(pkg, true)
        assertEquals(true, settings.appEnabledOverride(pkg))
        assertTrue(settings.isAppEnabled(pkg))
        // 恢复默认回到未启用。
        settings.resetAppToDefault(pkg)
        assertNull(settings.appEnabledOverride(pkg))
        assertFalse(settings.isAppEnabled(pkg))

        // 主动开启任意类别也要把默认未启用的应用带起来，且要写成显式开启。
        settings.setTypeEnabledFromAppDetail(pkg, SkipType.SPLASH.key, true)
        assertEquals(true, settings.appEnabledOverride(pkg))
        assertTrue(settings.isAppEnabled(pkg))
        // 关掉唯一类别后覆盖被移除，重新回到默认未启用。
        settings.setTypeEnabledFromAppDetail(pkg, SkipType.SPLASH.key, false)
        assertNull(settings.appEnabledOverride(pkg))
        assertFalse(settings.isAppEnabled(pkg))
    }

    @Test fun runningServiceSeesSwitchChangesMadeByAnotherSettingsInstance() {
        val prefs = preferences()
        val ui = Settings(prefs, SELF, hasDedicatedSplash = { false }, subscribedTypeDefault = { null })
        val service = Settings(prefs, SELF, hasDedicatedSplash = { false }, subscribedTypeDefault = { null })
        val type = SkipType.FEATURE.key
        val rule = com.sheepskip.app.engine.Rule(
            id = "gkd:$APP:1:0:0",
            source = com.sheepskip.app.engine.RuleSource.GKD,
            category = com.sheepskip.app.engine.RuleCategory.INAPP,
            pkg = APP,
            matchSelector = "[text=\"test\"]",
            skipType = type,
            groupName = GROUP,
            defaultEnabled = false,
        )
        fun assertChange(expected: Boolean, change: () -> Unit) {
            val previous = service.revision.intValue
            change()
            assertEquals(expected, service.isRuleGroupEnabled(APP, rule))
            assertTrue(service.revision.intValue > previous)
        }

        // Warm both type caches before the UI touches a default-off app.
        assertNull(service.typeEnabledOverride(APP, type))
        assertFalse(service.isRuleGroupEnabled(APP, rule))
        assertChange(true) {
            ui.setGroupEnabled(APP, GROUP, true)
            ui.setTypeEnabled(APP, type, true)
            ui.setAppEnabled(APP, true)
        }
        assertChange(false) { ui.setTypeEnabled(APP, type, false) }
        assertChange(true) { ui.setTypeEnabled(APP, type, true) }
        assertChange(false) { ui.setGroupEnabled(APP, GROUP, false) }
        assertChange(true) { ui.setGroupEnabled(APP, GROUP, true) }
        assertChange(false) { ui.setAppEnabled(APP, false) }
        assertChange(true) { ui.setAppEnabled(APP, true) }
    }

    @Test fun defaultDedicatedSplashAndGlobalFallbackAreIndependent() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { it == APP })
        assertTrue(settings.isAppEnabled(APP))
        assertFalse(settings.isAppEnabled(OTHER))
        assertNull(settings.appEnabledOverride(OTHER))
        assertFalse(settings.isTypeEnabled(OTHER, SkipType.SPLASH.key))
        assertFalse(settings.canUseBrandFallback(OTHER))
        assertFalse(settings.canUseBrandFallback(SELF))
        assertNull(settings.appEnabledOverride(OTHER))

        settings.setTextFallbackExcluded(OTHER, true)
        assertFalse(settings.canUseBrandFallback(OTHER))
        settings.setTextFallbackExcluded(OTHER, false)
        settings.fallbackEnabled = false
        assertFalse(settings.canUseBrandFallback(OTHER))
        assertTrue(settings.isAppEnabled(APP))
        settings.fallbackEnabled = true

        settings.setAppEnabled(OTHER, true)
        assertTrue(settings.isAppEnabled(OTHER))
        settings.setAllApps(listOf(APP, OTHER), false)
        assertFalse(settings.isAppEnabled(APP))
        assertFalse(settings.canUseBrandFallback(APP))
        assertFalse(settings.canUseBrandFallback(OTHER))
        assertEquals(false, settings.appEnabledOverride(OTHER))
    }

    @Test fun teenOnlyAppsInheritTeenDefaultWithoutEnablingUnrelatedAppsOrCategories() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false },
            hasDedicatedTeen = { it == APP }, subscribedTypeDefault = { false })
        assertEquals(setOf(SkipType.SPLASH.key, SkipType.TEEN.key), Settings.DEFAULT_ON_TYPES)
        assertTrue(settings.isAppEnabled(APP))
        assertTrue(settings.isTypeEnabled(APP, SkipType.TEEN.key))
        assertNull(settings.appEnabledOverride(APP))
        assertNull(settings.typeEnabledOverride(APP, SkipType.TEEN.key))
        assertFalse(settings.isAppEnabled(OTHER))
        for (type in listOf(SkipType.UPDATE, SkipType.FEATURE, SkipType.FULL_AD, SkipType.PERMISSION)) {
            assertFalse(type.key, settings.isTypeEnabled(APP, type.key))
        }
        assertTrue(settings.enabledTypeKeys().isEmpty())
        assertFalse(settings.isAppEnabled(SELF))
    }

    @Test fun teenDefaultKeepsExplicitAppCategoryAndGroupDisablesAcrossMigration() {
        val prefs = preferences()
        val group = "青少年模式-提示弹窗"
        prefs.edit()
            .putInt("types_default_v", 4)
            .putBoolean("app_$OTHER", false)
            .putStringSet("disabled_types", mutableSetOf("$APP|teen"))
            .putStringSet("enabled_types", mutableSetOf("$APP|feature"))
            .putStringSet("disabled_groups_$APP", mutableSetOf(group))
            .commit()
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false },
            hasDedicatedTeen = { true }, subscribedTypeDefault = { false })
        assertEquals(Settings.TYPE_DEFAULT_VERSION, prefs.getInt("types_default_v", 0))
        assertFalse(settings.isTypeEnabled(APP, SkipType.TEEN.key))
        assertTrue(settings.isTypeEnabled(APP, SkipType.FEATURE.key))
        assertFalse(settings.isAppEnabled(OTHER))
        assertEquals(setOf("$APP|teen"), settings.disabledTypeKeys())
        assertEquals(setOf(group), settings.disabledGroups(APP))
        assertEquals(false, settings.appEnabledOverride(OTHER))
        assertEquals(setOf("$APP|feature"), settings.enabledTypeKeys())
    }

    @Test fun teenRulesUseTheCategoryDefaultButKeepExplicitSubscriptionAndGroupDisables() {
        val settings = Settings(preferences(), SELF, hasDedicatedSplash = { false },
            hasDedicatedTeen = { it == APP }, subscribedTypeDefault = { false })
        val rule = com.sheepskip.app.engine.Rule(
            id = "gkd:$APP:1:0:0", source = com.sheepskip.app.engine.RuleSource.GKD,
            category = com.sheepskip.app.engine.RuleCategory.INAPP, pkg = APP,
            matchSelector = "[text=\"我知道了\"]", skipType = SkipType.TEEN.key,
            groupName = "青少年模式-提示弹窗",
        )
        assertTrue(settings.isRuleGroupEnabled(APP, rule))
        assertFalse(settings.isRuleGroupEnabled(APP, rule.copy(defaultEnabled = false)))
        settings.setGroupEnabled(APP, rule.groupName, false)
        assertFalse(settings.isRuleGroupEnabled(APP, rule))
        settings.setGroupEnabled(APP, rule.groupName, true)
        settings.setTypeEnabled(APP, SkipType.TEEN.key, false)
        assertFalse(settings.isRuleGroupEnabled(APP, rule))
        settings.resetTypesToDefault()
        assertTrue(settings.isTypeEnabled(APP, SkipType.TEEN.key))
        settings.setAppEnabled(APP, false)
        assertFalse(settings.isRuleGroupEnabled(APP, rule))
    }

    @Test fun unifiedGlobalSplashEnablesOrdinaryAppsWithoutWritingAppPreferences() {
        val prefs = preferences()
        val commits = prefs.commits
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { it == APP })
        assertTrue(settings.fallbackEnabled)
        assertTrue(settings.isAppEnabled(APP))
        assertTrue(settings.isTypeEnabled(APP, SkipType.SPLASH.key))
        assertTrue(settings.canUseBrandFallback(APP))
        assertFalse(settings.isAppEnabled(OTHER))
        assertFalse(settings.canUseBrandFallback(OTHER))
        assertFalse(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertFalse(prefs.contains("app_$APP"))
        assertTrue(settings.enabledTypeKeys().isEmpty())
        assertEquals(commits, prefs.commits)

        settings.fallbackEnabled = false
        assertFalse(settings.isAppEnabled(APP))
        settings.fallbackEnabled = true
        settings.setAppEnabled(APP, false)
        assertFalse(settings.isAppEnabled(APP))
        assertFalse(settings.canUseBrandFallback(APP))
        val reloaded = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true })
        assertEquals(false, reloaded.appEnabledOverride(APP))
        assertFalse(reloaded.isAppEnabled(APP))
    }

    @Test fun unifiedScopeCannotBeExpandedByExplicitApplicationOrUpdateSwitches() {
        val settings = Settings(preferences(), SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { it == APP })
        settings.setAppEnabled(OTHER, true)
        settings.setTypeEnabled(OTHER, SkipType.UPDATE.key, true)
        settings.setTypeEnabled(OTHER, SkipType.SPLASH.key, true)
        assertTrue(settings.isAppEnabled(OTHER))
        assertFalse(settings.canUseBrandFallback(OTHER))

        settings.setTextFallbackExcluded(APP, true)
        assertFalse(settings.isAppEnabled(APP))
        assertFalse(settings.canUseBrandFallback(APP))
        settings.setTextFallbackExcluded(APP, false)
        settings.setTypeEnabled(APP, SkipType.SPLASH.key, false)
        assertTrue(settings.isAppEnabled(APP))
        assertTrue(settings.canUseBrandFallback(APP))
        settings.setGlobalSplashEnabledFromAppDetail(APP, false)
        assertFalse(settings.isAppEnabled(APP))
        assertFalse(settings.canUseBrandFallback(APP))
    }

    @Test fun unifiedGlobalSplashUsesTheSameMasterAndGroupGatesButDedicatedRulesStayIndependent() {
        val settings = Settings(preferences(), SELF, hasDedicatedSplash = { it == APP }, hasGlobalSplash = { true })
        val global = com.sheepskip.app.engine.GkdNativeLoader.load("""
            {id:1,name:'测试',version:1,globalGroups:[
                {key:0,name:'开屏广告-全局',rules:[{matches:'[text="跳过"]'}]}]}
        """.trimIndent()).global.single()
        val dedicated = global.copy(pkg = APP, nativeScopeId = null)
        assertTrue(settings.isRuleGroupEnabled(OTHER, global))
        settings.fallbackEnabled = false
        assertFalse(settings.isRuleGroupEnabled(OTHER, global))
        assertTrue(settings.isRuleGroupEnabled(APP, dedicated))
        settings.fallbackEnabled = true
        settings.setGroupEnabled(OTHER, global.groupName, false)
        assertFalse(settings.isRuleGroupEnabled(OTHER, global))
        settings.setGroupEnabled(OTHER, global.groupName, true)
        settings.setTypeEnabled(OTHER, SkipType.SPLASH.key, false)
        assertTrue(settings.isRuleGroupEnabled(OTHER, global))
        settings.setGlobalSplashEnabledFromAppDetail(OTHER, false)
        assertFalse(settings.isRuleGroupEnabled(OTHER, global))
        assertTrue(settings.isRuleGroupEnabled(APP, dedicated))
        settings.setGlobalSplashEnabledFromAppDetail(OTHER, true)
        settings.setAppEnabled(OTHER, false)
        assertFalse(settings.isRuleGroupEnabled(OTHER, global))
    }

    @Test fun resettingAnAppToDefaultOnlyRemovesItsMasterOverrideAndTouchedFlag() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true })
        settings.setTypeEnabled(APP, SkipType.UPDATE.key, true)
        settings.setGroupEnabled(APP, GROUP, false)
        settings.setAppEnabled(APP, false)
        val types = settings.enabledTypeKeys()
        val groups = settings.disabledGroups(APP)
        val revision = settings.revision.intValue
        settings.resetAppToDefault(APP)
        assertNull(settings.appEnabledOverride(APP))
        assertFalse(settings.isAppTouched(APP))
        assertTrue(settings.isAppEnabled(APP))
        assertEquals(types, settings.enabledTypeKeys())
        assertEquals(groups, settings.disabledGroups(APP))
        assertEquals(revision + 1, settings.revision.intValue)
    }

    @Test fun miniProgramFallbackRetainsItsOwnAuthorizationOutsideGlobalScope() {
        val settings = Settings(preferences(), SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { false })
        assertFalse(settings.canUseBrandFallback(APP))
        assertTrue(settings.canUseMiniProgramFallback(APP))
        settings.setTextFallbackExcluded(APP, true)
        assertFalse(settings.canUseMiniProgramFallback(APP))
        settings.setTextFallbackExcluded(APP, false)
        settings.setAppEnabled(APP, false)
        assertFalse(settings.canUseMiniProgramFallback(APP))
        settings.resetAppToDefault(APP)
        settings.setTypeEnabled(APP, SkipType.SPLASH.key, false)
        assertFalse(settings.canUseMiniProgramFallback(APP))
        settings.setTypeEnabled(APP, SkipType.SPLASH.key, true)
        settings.fallbackEnabled = false
        assertFalse(settings.canUseMiniProgramFallback(APP))
    }

    @Test fun closingTheLastAvailableGlobalGroupReturnsAnUntouchedAppToOff() {
        val prefs = preferences()
        val group = "开屏广告-全局"
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { pkg ->
            pkg == APP && group !in prefs.getStringSet("disabled_groups_$pkg", mutableSetOf<String>()).orEmpty()
        })
        assertTrue(settings.isAppEnabled(APP))
        settings.setGroupEnabled(APP, group, false)
        assertFalse(settings.isAppEnabled(APP))
        assertFalse(settings.canUseBrandFallback(APP))
        assertNull(settings.appEnabledOverride(APP))
        settings.setGroupEnabled(APP, group, true)
        assertTrue(settings.isAppEnabled(APP))
        assertTrue(settings.canUseBrandFallback(APP))
        assertNull(settings.appEnabledOverride(APP))
    }

    @Test fun unifiedGlobalSplashPreservesBrandAndFeatureOnlyExplicitChoices() {
        val prefs = preferences()
        prefs.edit().putStringSet("brand_adapt_off_v2", mutableSetOf(APP))
            .putBoolean("app_$OTHER", false).commit()
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true })
        assertFalse(settings.isAppEnabled(APP))
        assertFalse(settings.canUseBrandFallback(APP))
        assertFalse(settings.isAppEnabled(OTHER))
        assertEquals(false, settings.appEnabledOverride(OTHER))
        settings.setTypeEnabledFromAppDetail(APP, SkipType.UPDATE.key, true)
        assertTrue(settings.isAppEnabled(APP))
        assertTrue(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertFalse(settings.canUseBrandFallback(APP))
        assertEquals(setOf(APP), settings.brandAdaptOffSet())
    }

    @Test fun resetAppMasterRestoresGlobalDefaultWithoutChangingOtherChoices() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true })
        settings.setTypeEnabled(APP, SkipType.FEATURE.key, true)
        settings.setGroupEnabled(APP, GROUP, false)
        settings.setAppEnabled(APP, false)
        val off = settings.disabledGroups(APP)
        val on = settings.enabledTypeKeys()
        settings.resetAppToDefault(APP)
        assertNull(settings.appEnabledOverride(APP))
        assertFalse(settings.isAppTouched(APP))
        assertTrue(settings.isAppEnabled(APP))
        assertEquals(off, settings.disabledGroups(APP))
        assertEquals(on, settings.enabledTypeKeys())
        assertTrue(settings.canUseMiniProgramFallback(APP))
        assertFalse(Settings(preferences(), SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { false })
            .canUseBrandFallback("com.tencent.mm"))
    }

    @Test fun customSplashLabelsPersistAcrossSettingsAndClearWithoutChangingFallbackSwitch() {
        val prefs = preferences()
        val ui = Settings(prefs, SELF)
        val service = Settings(prefs, SELF)
        assertTrue(ui.setCustomSplashLabels(listOf(" 跳过网易广告 ", "跳过网易广告", "Skip", "CLICK TO SKIP")))
        assertEquals(setOf("跳过网易广告", "skip", "click to skip"), service.customSplashLabels())
        assertFalse(ui.setCustomSplashLabels(listOf("换\n行")))
        assertEquals(3, service.customSplashLabels().size)
        assertTrue(ui.setCustomSplashLabels(listOf("立即进入", "跳过支付", "下载", "5s")))
        assertEquals(setOf("立即进入", "跳过支付", "下载", "5s"), Settings(prefs, SELF).customSplashLabels())
        assertTrue(ui.setCustomSplashLabels(listOf("略过", "No thanks", "X")))
        assertEquals(setOf("略过", "no thanks", "x"), service.customSplashLabels())
        assertFalse(ui.setCustomSplashLabels((1..31).map { "跳过第${it}号广告" }))
        assertTrue(ui.setCustomSplashLabels(emptyList()))
        assertTrue(service.customSplashLabels().isEmpty())
        assertTrue(service.fallbackEnabled)
    }

    @Test fun explicitGlobalSplashOffIsNotBypassedByDedicatedSplashOrFullAdType() {
        val settings = Settings(preferences(), SELF, hasGlobalSplash = { true })
        settings.setTypeEnabled(OTHER, SkipType.FULL_AD.key, true)
        settings.setGlobalSplashEnabledFromAppDetail(OTHER, false)
        assertFalse(settings.canUseBrandFallback(OTHER))
        assertTrue(settings.isTypeEnabled(OTHER, SkipType.SPLASH.key))
        assertTrue(settings.isTypeEnabled(OTHER, SkipType.FULL_AD.key))
        settings.setTypeEnabled(OTHER, SkipType.SPLASH.key, false)
        settings.setGlobalSplashEnabledFromAppDetail(OTHER, true)
        assertTrue(settings.canUseBrandFallback(OTHER))
        assertFalse(settings.isTypeEnabled(OTHER, SkipType.SPLASH.key))
        assertTrue(settings.isTypeEnabled(OTHER, SkipType.FULL_AD.key))
    }

    @Test fun savedCategoriesOpenAnUntouchedAppWithoutChangingItsMasterPreference() {
        val prefs = preferences()
        val ui = Settings(prefs, SELF, hasDedicatedSplash = { false })
        val service = Settings(prefs, SELF, hasDedicatedSplash = { false })
        assertFalse(service.isAppEnabled(APP))

        ui.setTypeEnabledBulk(setOf("$APP|feature", "$APP|update"), disabled = false)
        assertNull(service.appEnabledOverride(APP))
        assertTrue(service.isAppEnabled(APP))
        assertTrue(service.isTypeEnabled(APP, SkipType.FEATURE.key))
        assertFalse(service.isAppEnabled(OTHER))

        ui.setTypeEnabledFromAppDetail(APP, SkipType.FEATURE.key, false)
        assertTrue(service.isAppEnabled(APP))
        ui.setTypeEnabledFromAppDetail(APP, SkipType.UPDATE.key, false)
        assertFalse(service.isAppEnabled(APP))
        assertNull(service.appEnabledOverride(APP))
    }

    @Test fun explicitPauseWinsOverStoredTypesUntilUserTurnsOnAnAppCategory() {
        val settings = Settings(preferences(), SELF, hasDedicatedSplash = { false })
        settings.setAppEnabled(APP, false)
        settings.setTypeEnabledBulk(setOf("$APP|feature"), disabled = false)
        assertFalse(settings.isAppEnabled(APP))
        assertFalse(settings.canUseBrandFallback(APP))

        settings.setTypeEnabledFromAppDetail(APP, SkipType.FEATURE.key, true)
        assertNull(settings.appEnabledOverride(APP))
        assertTrue(settings.isTypeEnabled(APP, SkipType.FEATURE.key))
        settings.setTypeEnabledFromAppDetail(APP, SkipType.FEATURE.key, false)
        assertFalse(settings.isAppEnabled(APP))
        assertFalse(settings.canUseBrandFallback(APP))
    }

    @Test fun turningOffTheLastCategoryKeepsFallbackIndependentAndCanReopenDefaultSplash() {
        val settings = Settings(preferences(), SELF, hasDedicatedSplash = { it == APP })
        assertTrue(settings.isAppEnabled(APP))
        assertTrue(settings.isTypeEnabled(APP, SkipType.SPLASH.key))
        settings.setTypeEnabledFromAppDetail(APP, SkipType.SPLASH.key, false)
        assertFalse(settings.isAppEnabled(APP))
        assertNull(settings.appEnabledOverride(APP))

        settings.setAppEnabled(APP, true)
        settings.setTypeEnabledFromAppDetail(APP, SkipType.FEATURE.key, true)
        settings.setTypeEnabledFromAppDetail(APP, SkipType.FEATURE.key, false)
        assertFalse(settings.isAppEnabled(APP))
        assertNull(settings.appEnabledOverride(APP))
        settings.setTypeEnabledFromAppDetail(APP, SkipType.SPLASH.key, true)
        assertTrue(settings.isAppEnabled(APP))
        assertTrue(settings.isTypeEnabled(APP, SkipType.SPLASH.key))
    }

    @Test fun appPausePreservesCategoryAndLegacyGroupChoices() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        settings.setTypeEnabled(APP, SkipType.UPDATE.key, true)
        settings.setTypeEnabled(APP, SkipType.SPLASH.key, false)
        settings.setGroupEnabled(APP, GROUP, false)
        val on = settings.enabledTypeKeys()
        val off = settings.disabledTypeKeys()

        settings.setAppEnabled(APP, false)
        assertFalse(settings.isAppEnabled(APP))
        assertFalse(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertFalse(settings.isTypeEnabled(APP, ""))
        assertFalse(settings.isBrandAdapt(APP))
        assertEquals(on, settings.enabledTypeKeys())
        assertEquals(off, settings.disabledTypeKeys())
        assertEquals(setOf(GROUP), settings.disabledGroups(APP))

        settings.setAppEnabled(APP, true)
        assertTrue(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertFalse(settings.isTypeEnabled(APP, SkipType.SPLASH.key))
        assertFalse(settings.isTypeEnabled(APP, SkipType.REVIEW.key))
        assertTrue(settings.isBrandAdapt(APP))
        assertEquals(on, settings.enabledTypeKeys())
        assertEquals(off, settings.disabledTypeKeys())
        assertEquals(setOf(GROUP), prefs.getStringSet("disabled_groups_$APP", null))
        assertTrue(settings.disabledGroups(OTHER).isEmpty())
    }

    @Test fun batchPausePreservesCategoryChoicesAndPerAppDefaults() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        val quark = "com.quark.browser"
        settings.setTypeEnabled(APP, SkipType.FEATURE.key, true)
        settings.setTypeEnabled(APP, SkipType.SPLASH.key, false)
        settings.setGroupEnabled(APP, GROUP, false)
        val on = settings.enabledTypeKeys()
        val off = settings.disabledTypeKeys()
        val types = SkipType.entries.map { it.key }

        settings.setAllAppsAndTypes(listOf(APP, quark), types, false)
        assertFalse(settings.isTypeEnabled(APP, SkipType.FEATURE.key))
        assertFalse(settings.isTypeEnabled(quark, SkipType.LOCAL_AD.key))
        assertFalse(settings.isBrandAdapt(APP))
        assertTrue(settings.isBrandAdapt(OTHER))
        assertEquals(on, settings.enabledTypeKeys())
        assertEquals(off, settings.disabledTypeKeys())

        settings.setAllAppsAndTypes(listOf(APP, quark), types, true)
        assertTrue(settings.isTypeEnabled(APP, SkipType.FEATURE.key))
        assertFalse(settings.isTypeEnabled(APP, SkipType.SPLASH.key))
        assertFalse(settings.isTypeEnabled(APP, SkipType.PERMISSION.key))
        assertTrue(settings.isTypeEnabled(quark, SkipType.LOCAL_AD.key))
        assertEquals(on, settings.enabledTypeKeys())
        assertEquals(off, settings.disabledTypeKeys())
        assertEquals(setOf(GROUP), settings.disabledGroups(APP))
    }

    @Test fun reopeningRestoresOnlyThatAppsLegacyPausedTypesInOneCommit() {
        val prefs = preferences()
        prefs.edit()
            .putBoolean("app_$APP", false)
            .putStringSet("paused_types", mutableSetOf("$APP|update", "$APP|popup", "$OTHER|feature"))
            .putStringSet("disabled_types", mutableSetOf("$APP|splash"))
            .commit()
        val settings = Settings(prefs, SELF)
        assertFalse(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        val commits = prefs.commits
        val revision = settings.revision.intValue

        settings.setAppEnabled(APP, true)

        assertEquals(commits + 1, prefs.commits)
        assertEquals(revision + 1, settings.revision.intValue)
        assertTrue(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertTrue(settings.isTypeEnabled(APP, SkipType.FULL_AD.key))
        assertFalse(settings.isTypeEnabled(APP, SkipType.SPLASH.key))
        assertEquals(setOf("$OTHER|feature"), prefs.getStringSet("paused_types", null))
        assertTrue(settings.isAppTouched(APP))
    }

    @Test fun batchReopeningRestoresLegacyPausedTypesForEveryTargetOnly() {
        val prefs = preferences()
        prefs.edit()
            .putBoolean("app_$APP", false)
            .putBoolean("app_$OTHER", false)
            .putStringSet("paused_types", mutableSetOf("$APP|update", "$OTHER|feature", "untouched.app|review"))
            .commit()
        val settings = Settings(prefs, SELF)
        val commits = prefs.commits

        settings.setAllAppsAndTypes(listOf(APP, OTHER), listOf(SkipType.SPLASH.key), true)

        assertEquals(commits + 1, prefs.commits)
        assertTrue(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertTrue(settings.isTypeEnabled(OTHER, SkipType.FEATURE.key))
        assertEquals(setOf("untouched.app|review"), prefs.getStringSet("paused_types", null))
    }

    @Test fun brandRulesRemainGloballyDefaultOnWithoutPerAppAuthorization() {
        val prefs = preferences()
        prefs.edit()
            .putStringSet("brand_adapt_on", mutableSetOf())
            .putStringSet("brand_adapt_off_v2", mutableSetOf(APP))
            .commit()
        val settings = Settings(prefs, SELF)
        assertTrue(settings.isBrandAdapt(APP))
        assertTrue(settings.isBrandAdapt(OTHER))
        assertFalse(settings.isBrandAdapt(""))
        assertFalse(settings.isBrandAdapt(SELF))

        settings.setAppEnabled(APP, false)
        assertFalse(settings.isBrandAdapt(APP))
        assertTrue(settings.isBrandAdapt(OTHER))
        settings.setAppEnabled(APP, true)
        assertTrue(settings.isBrandAdapt(APP))
    }

    @Test fun globalCategoryEnableCannotBypassApplicationPause() {
        val settings = Settings(preferences(), SELF)
        settings.setTypeGlobal(SkipType.UPDATE.key, true)
        assertTrue(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        settings.setAppEnabled(APP, false)
        assertFalse(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        settings.setAppEnabled(APP, true)
        assertTrue(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
    }

    @Test fun emptyBatchDoesNotWriteOrBumpRevision() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF)
        val commits = prefs.commits
        val revision = settings.revision.intValue
        settings.setAllAppsAndTypes(emptyList(), SkipType.entries.map { it.key }, true)
        assertEquals(commits, prefs.commits)
        assertEquals(revision, settings.revision.intValue)
    }

    @Test fun selfRemainsDisabledEvenWhenItsStoredGateIsEnabled() {
        val settings = Settings(preferences(), SELF)
        settings.setAppEnabled(SELF, true)
        assertFalse(settings.isAppEnabled(SELF))
        assertFalse(settings.isTypeEnabled(SELF, SkipType.SPLASH.key))
        assertFalse(settings.isBrandAdapt(SELF))
    }

    @Test fun explicitLocalOffWinsOverGlobalAndSubscribedDefaults() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF) { true }
        settings.setTypeGlobal(SkipType.UPDATE.key, true)
        assertTrue(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        settings.setTypeEnabled(APP, SkipType.UPDATE.key, false)
        assertEquals(false, settings.typeEnabledOverride(APP, SkipType.UPDATE.key))
        assertFalse(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertTrue(settings.isTypeEnabled(OTHER, SkipType.UPDATE.key))
        settings.setAppEnabled(APP, false)
        settings.setAppEnabled(APP, true)
        assertFalse(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertTrue("$APP|update" in settings.disabledTypeKeys())
        assertFalse("$APP|update" in settings.enabledTypeKeys())
    }

    @Test fun explicitChoicesSurviveSubscriptionDefaultFlipsAndReload() {
        val prefs = preferences()
        val defaults = mutableMapOf("update" to true, "feature" to false)
        val settings = Settings(prefs, SELF) { defaults[it] }
        settings.setTypeEnabled(APP, SkipType.UPDATE.key, true)
        settings.setTypeEnabled(APP, SkipType.FEATURE.key, false)
        assertTrue("$APP|update" in settings.enabledTypeKeys())
        assertTrue("$APP|feature" in settings.disabledTypeKeys())

        defaults["update"] = false
        defaults["feature"] = true
        val reloaded = Settings(prefs, SELF) { defaults[it] }
        assertTrue(reloaded.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertFalse(reloaded.isTypeEnabled(APP, SkipType.FEATURE.key))
        assertFalse(reloaded.isTypeEnabled(OTHER, SkipType.UPDATE.key))
        assertTrue(reloaded.isTypeEnabled(OTHER, SkipType.FEATURE.key))
        reloaded.setAppEnabled(APP, false)
        assertEquals(true, reloaded.typeEnabledOverride(APP, SkipType.UPDATE.key))
        assertEquals(false, reloaded.typeEnabledOverride(APP, SkipType.FEATURE.key))
        reloaded.setAppEnabled(APP, true)
        assertTrue(reloaded.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertFalse(reloaded.isTypeEnabled(APP, SkipType.FEATURE.key))
    }

    @Test fun defaultVersionMigrationKeepsExistingExplicitChoices() {
        val prefs = preferences()
        prefs.edit()
            .putInt("types_default_v", Settings.TYPE_DEFAULT_VERSION - 1)
            .putStringSet("enabled_types", mutableSetOf("$APP|feature"))
            .putStringSet("disabled_types", mutableSetOf("$APP|splash"))
            .commit()
        val settings = Settings(prefs, SELF) { null }
        assertTrue(settings.isTypeEnabled(APP, SkipType.FEATURE.key))
        assertFalse(settings.isTypeEnabled(APP, SkipType.SPLASH.key))
        assertEquals(Settings.TYPE_DEFAULT_VERSION, prefs.getInt("types_default_v", 0))
    }

    @Test fun explicitChangeWhilePausedOverridesLegacySavedChoice() {
        val prefs = preferences()
        prefs.edit()
            .putBoolean("app_$APP", false)
            .putStringSet("paused_types", mutableSetOf("$APP|popup", "$OTHER|update"))
            .commit()
        val settings = Settings(prefs, SELF) { null }
        settings.setTypeEnabled(APP, SkipType.FULL_AD.key, false)
        assertEquals(setOf("$OTHER|update"), prefs.getStringSet("paused_types", null))
        settings.setAppEnabled(APP, true)
        assertFalse(settings.isTypeEnabled(APP, SkipType.FULL_AD.key))
        assertEquals(false, settings.typeEnabledOverride(APP, SkipType.FULL_AD.key))
    }

    @Test fun ambiguousExistingDisableWinsOverLegacyPausedEnable() {
        val prefs = preferences()
        prefs.edit()
            .putBoolean("app_$APP", false)
            .putStringSet("paused_types", mutableSetOf("$APP|update"))
            .putStringSet("disabled_types", mutableSetOf("$APP|update", "$APP|splash"))
            .commit()
        val settings = Settings(prefs, SELF) { null }
        settings.setAppEnabled(APP, true)
        assertFalse(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertFalse(settings.isTypeEnabled(APP, SkipType.SPLASH.key))
        assertTrue(prefs.getStringSet("paused_types", null).orEmpty().isEmpty())
        assertFalse("$APP|update" in settings.enabledTypeKeys())
    }

    @Test fun groupDefaultsAndExplicitChoicesPersistPerAppAcrossPause() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF) { null }
        assertNull(settings.groupEnabledOverride(APP, GROUP))
        assertFalse(settings.isGroupEnabled(APP, GROUP, false))
        assertTrue(settings.isGroupEnabled(APP, GROUP, true))
        settings.setGroupEnabled(APP, GROUP, true)
        assertEquals(true, settings.groupEnabledOverride(APP, GROUP))
        assertTrue(settings.isGroupEnabled(APP, GROUP, false))
        assertEquals(setOf(GROUP), prefs.getStringSet("enabled_groups_$APP", null))
        assertTrue(settings.disabledGroups(APP).isEmpty())
        assertFalse(settings.isGroupEnabled(OTHER, GROUP, false))

        settings.setAppEnabled(APP, false)
        assertFalse(settings.isGroupEnabled(APP, GROUP, false))
        assertEquals(true, settings.groupEnabledOverride(APP, GROUP))
        assertEquals(setOf(GROUP), prefs.getStringSet("enabled_groups_$APP", null))
        settings.setAppEnabled(APP, true)
        assertTrue(Settings(prefs, SELF).isGroupEnabled(APP, GROUP, false))
        settings.setGroupEnabled(APP, GROUP, false)
        assertEquals(false, settings.groupEnabledOverride(APP, GROUP))
        assertFalse(settings.isGroupEnabled(APP, GROUP, true))
        assertEquals(setOf(GROUP), prefs.getStringSet("disabled_groups_$APP", null))
        assertTrue(prefs.getStringSet("enabled_groups_$APP", null).orEmpty().isEmpty())
    }

    @Test fun ruleGroupAdmissionRespectsAppAndCategoryBeforeGroupDefaults() {
        val settings = Settings(preferences(), SELF) { null }
        val type = SkipType.FEATURE.key
        val rule = com.sheepskip.app.engine.Rule(
            id = "gkd:$APP:1:0:0",
            source = com.sheepskip.app.engine.RuleSource.GKD,
            category = com.sheepskip.app.engine.RuleCategory.INAPP,
            pkg = APP,
            matchSelector = "[text=\"test\"]",
            skipType = type,
            groupName = GROUP,
            defaultEnabled = false,
        )
        assertFalse(settings.isRuleGroupEnabled(APP, rule))
        settings.setTypeGlobal(type, true)
        assertFalse(settings.isRuleGroupEnabled(APP, rule))
        settings.setTypeEnabled(APP, type, true)
        assertFalse(settings.isRuleGroupEnabled(APP, rule))
        settings.setGroupEnabled(APP, GROUP, true)
        assertTrue(settings.isRuleGroupEnabled(APP, rule))
        settings.setTypeEnabled(APP, type, false)
        assertFalse(settings.isRuleGroupEnabled(APP, rule))
        settings.setTypeEnabled(APP, type, true)
        assertTrue(settings.isRuleGroupEnabled(APP, rule))
        settings.setGroupEnabled(APP, GROUP, false)
        assertFalse(settings.isRuleGroupEnabled(APP, rule))
        settings.setGroupEnabled(APP, GROUP, true)
        settings.setAppEnabled(APP, false)
        assertFalse(settings.isRuleGroupEnabled(APP, rule))
    }

    @Test fun legacyGroupDisableRemainsAnExplicitOverride() {
        val prefs = preferences()
        prefs.edit().putStringSet("disabled_groups_$APP", mutableSetOf(GROUP)).commit()
        val settings = Settings(prefs, SELF)
        assertEquals(false, settings.groupEnabledOverride(APP, GROUP))
        assertFalse(settings.isGroupEnabled(APP, GROUP, true))
        settings.setAppEnabled(APP, false)
        settings.setAppEnabled(APP, true)
        assertEquals(setOf(GROUP), settings.disabledGroups(APP))
        assertNull(settings.groupEnabledOverride(OTHER, GROUP))
        settings.setGroupEnabled(APP, GROUP, true)
        assertEquals(true, settings.groupEnabledOverride(APP, GROUP))
        assertTrue(settings.disabledGroups(APP).isEmpty())
    }

    @Test fun importedExplicitTypesRemainMutuallyExclusiveRegardlessOfDefaults() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF) { true }
        settings.setTypeEnabledBulk(setOf("$APP|splash", "$APP|feature"), disabled = false)
        assertEquals(true, settings.typeEnabledOverride(APP, SkipType.SPLASH.key))
        assertEquals(true, settings.typeEnabledOverride(APP, SkipType.FEATURE.key))
        settings.setTypeEnabledBulk(setOf("$APP|splash", "$APP|feature"), disabled = true)
        assertEquals(false, settings.typeEnabledOverride(APP, SkipType.SPLASH.key))
        assertEquals(false, settings.typeEnabledOverride(APP, SkipType.FEATURE.key))
        assertTrue(settings.enabledTypeKeys().isEmpty())
        assertEquals(setOf("$APP|splash", "$APP|feature"), settings.disabledTypeKeys())
    }

    @Test fun legacyTypeAliasesKeepExplicitChoicesAndOffWinsConflicts() {
        val prefs = preferences()
        prefs.edit()
            .putStringSet("enabled_types", mutableSetOf("$APP|gesture", "$APP|popup"))
            .putStringSet("disabled_types", mutableSetOf("$APP|full_ad", "$APP|countdown"))
            .commit()
        val settings = Settings(prefs, SELF) { null }
        assertEquals(true, settings.typeEnabledOverride(APP, SkipType.FEATURE.key))
        assertEquals(false, settings.typeEnabledOverride(APP, SkipType.FULL_AD.key))
        assertEquals(false, settings.typeEnabledOverride(APP, SkipType.SPLASH.key))
        assertTrue(settings.isTypeEnabled(APP, SkipType.FEATURE.key))
        assertFalse(settings.isTypeEnabled(APP, SkipType.FULL_AD.key))
        settings.setTypeEnabled(APP, SkipType.FULL_AD.key, true)
        assertEquals(true, settings.typeEnabledOverride(APP, "popup"))
        assertFalse("$APP|full_ad" in settings.disabledTypeKeys())
    }

    @Test fun resettingTypesClearsPausedChoicesWithoutChangingAppOrGroups() {
        val prefs = preferences()
        prefs.edit()
            .putBoolean("app_$APP", false)
            .putStringSet("enabled_types", mutableSetOf("$APP|feature"))
            .putStringSet("disabled_types", mutableSetOf("$APP|splash"))
            .putStringSet("paused_types", mutableSetOf("$APP|update"))
            .putStringSet("disabled_groups_$APP", mutableSetOf(GROUP))
            .commit()
        val settings = Settings(prefs, SELF) { null }
        val commits = prefs.commits
        val revision = settings.revision.intValue

        settings.resetTypesToDefault()

        assertEquals(commits + 1, prefs.commits)
        assertEquals(revision + 1, settings.revision.intValue)
        assertTrue(settings.enabledTypeKeys().isEmpty())
        assertTrue(settings.disabledTypeKeys().isEmpty())
        assertFalse(prefs.contains("paused_types"))
        assertFalse(settings.isAppEnabled(APP))
        assertEquals(setOf(GROUP), settings.disabledGroups(APP))
        settings.setAppEnabled(APP, true)
        assertTrue(settings.isTypeEnabled(APP, SkipType.SPLASH.key))
        assertFalse(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertFalse(settings.isTypeEnabled(APP, SkipType.FEATURE.key))
    }

    @Test fun resettingOnlyEnabledTypesAlsoClearsPausedChoicesAndKeepsDisables() {
        val prefs = preferences()
        prefs.edit()
            .putStringSet("enabled_types", mutableSetOf("$APP|feature"))
            .putStringSet("disabled_types", mutableSetOf("$APP|splash"))
            .putStringSet("paused_types", mutableSetOf("$APP|update"))
            .commit()
        val settings = Settings(prefs, SELF) { null }
        val revision = settings.revision.intValue

        settings.resetTypesToDefault(bumpRevision = false, clearDisabled = false)

        assertEquals(revision, settings.revision.intValue)
        val reloaded = Settings(prefs, SELF) { null }
        assertTrue(reloaded.enabledTypeKeys().isEmpty())
        assertEquals(setOf("$APP|splash"), reloaded.disabledTypeKeys())
        assertFalse(prefs.contains("paused_types"))
        reloaded.setAppEnabled(APP, true)
        assertFalse(reloaded.isTypeEnabled(APP, SkipType.SPLASH.key))
        assertFalse(reloaded.isTypeEnabled(APP, SkipType.UPDATE.key))
    }

    @Test fun explicitGroupOffWinsConflictingStoredOnUntilUserEnablesIt() {
        val prefs = preferences()
        prefs.edit()
            .putStringSet("enabled_groups_$APP", mutableSetOf(GROUP))
            .putStringSet("disabled_groups_$APP", mutableSetOf(GROUP))
            .commit()
        val settings = Settings(prefs, SELF) { null }
        assertEquals(false, settings.groupEnabledOverride(APP, GROUP))
        assertFalse(settings.isGroupEnabled(APP, GROUP, true))
        settings.setAppEnabled(APP, false)
        settings.setAppEnabled(APP, true)
        assertEquals(false, settings.groupEnabledOverride(APP, GROUP))
        settings.setGroupEnabled(APP, GROUP, true)
        assertTrue(settings.isGroupEnabled(APP, GROUP, false))
        assertTrue(settings.disabledGroups(APP).isEmpty())
        assertEquals(setOf(GROUP), prefs.getStringSet("enabled_groups_$APP", null))
        settings.setGroupEnabled(APP, GROUP, false)
        assertFalse(settings.isGroupEnabled(APP, GROUP, true))
        assertTrue(prefs.getStringSet("enabled_groups_$APP", null).orEmpty().isEmpty())
    }

    @Test fun oldDedicatedSplashDisableDoesNotDisableGlobalSplashOrRewriteStoredChoices() {
        val prefs = preferences()
        prefs.edit().putStringSet("disabled_types", mutableSetOf("$APP|splash"))
            .putBoolean("app_$OTHER", false).commit()
        val commits = prefs.commits
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { true }, hasGlobalSplash = { true })
        assertTrue(settings.isGlobalSplashEnabled(APP))
        assertTrue(settings.isAppEnabled(APP))
        assertFalse(settings.isTypeEnabled(APP, SkipType.SPLASH.key))
        assertFalse(settings.isGlobalSplashEnabled(OTHER))
        assertEquals(setOf("$APP|splash"), settings.disabledTypeKeys())
        assertTrue(settings.enabledTypeKeys().isEmpty())
        assertEquals(commits, prefs.commits)
    }

    @Test fun globalSplashChoiceSurvivesPauseAndReloadWithoutEnablingOtherCategories() {
        val prefs = preferences()
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true })
        settings.setGlobalSplashEnabledFromAppDetail(APP, true)
        val on = settings.enabledTypeKeys()
        assertEquals(setOf("$APP|${Settings.GLOBAL_SPLASH_TYPE}"), on)
        settings.setAppEnabled(APP, false)
        assertFalse(settings.isGlobalSplashEnabled(APP))
        assertEquals(true, settings.typeEnabledOverride(APP, Settings.GLOBAL_SPLASH_TYPE))
        assertEquals(on, settings.enabledTypeKeys())
        val reloaded = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true })
        assertFalse(reloaded.isGlobalSplashEnabled(APP))
        reloaded.setAppEnabled(APP, true)
        assertTrue(reloaded.isGlobalSplashEnabled(APP))
        assertFalse(reloaded.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertFalse(reloaded.isTypeEnabled(APP, SkipType.PERMISSION.key))
        reloaded.setGlobalSplashEnabledFromAppDetail(APP, false)
        assertFalse(settings.isGlobalSplashEnabled(APP))
        assertFalse(settings.isAppEnabled(APP))
        assertEquals(false, Settings(prefs, SELF, hasGlobalSplash = { true })
            .typeEnabledOverride(APP, Settings.GLOBAL_SPLASH_TYPE))
    }

    @Test fun enablingAnotherCategoryResumesGlobalSplashWithoutPermanentlyChangingItsChoice() {
        val settings = Settings(preferences(), SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true })
        settings.setAppEnabled(APP, false)
        assertFalse(settings.isGlobalSplashEnabled(APP))
        assertNull(settings.typeEnabledOverride(APP, Settings.GLOBAL_SPLASH_TYPE))
        settings.setTypeEnabledFromAppDetail(APP, SkipType.FEATURE.key, true)
        assertTrue(settings.isGlobalSplashEnabled(APP))
        assertTrue(settings.isTypeEnabled(APP, SkipType.FEATURE.key))
        assertNull(settings.typeEnabledOverride(APP, Settings.GLOBAL_SPLASH_TYPE))
        assertFalse(settings.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertFalse(settings.isTypeEnabled(APP, SkipType.PERMISSION.key))
    }

    @Test fun explicitlyEnablingGlobalSplashResumesOnlyItsAppAndClearsOnlyItsLegacyExclusions() {
        val prefs = preferences()
        prefs.edit().putBoolean("app_$APP", false)
            .putBoolean("app_$OTHER", false)
            .putStringSet("disabled_types", mutableSetOf("$APP|splash", "$APP|global_splash"))
            .putStringSet("text_fallback_excluded", mutableSetOf(APP, OTHER))
            .putStringSet("brand_adapt_off_v2", mutableSetOf(APP, OTHER))
            .putStringSet("disabled_groups_$APP", mutableSetOf(GROUP))
            .commit()
        val ui = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true })
        val service = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true })
        assertFalse(service.isGlobalSplashEnabled(APP))
        val revision = service.revision.intValue
        val commits = prefs.commits
        ui.setGlobalSplashEnabledFromAppDetail(APP, true)
        assertEquals(commits + 1, prefs.commits)
        assertEquals(revision + 1, service.revision.intValue)
        assertNull(service.appEnabledOverride(APP))
        assertTrue(service.isAppEnabled(APP))
        assertTrue(service.isGlobalSplashEnabled(APP))
        assertFalse(service.isTypeEnabled(APP, SkipType.SPLASH.key))
        assertFalse(service.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertFalse(service.isTypeEnabled(APP, SkipType.PERMISSION.key))
        assertEquals(setOf(OTHER), service.textFallbackExcluded())
        assertEquals(setOf(OTHER), service.brandAdaptOffSet())
        assertEquals(setOf(GROUP), service.disabledGroups(APP))
        assertEquals(false, service.appEnabledOverride(OTHER))
        assertFalse(service.isGlobalSplashEnabled(OTHER))
    }

    @Test fun explicitGlobalSplashOnCannotExpandNativeScopeOrEnableDisabledGroupsOrMaster() {
        val prefs = preferences()
        val group = "开屏广告-全局"
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { pkg ->
            pkg == APP && group !in prefs.getStringSet("disabled_groups_$pkg", mutableSetOf<String>()).orEmpty()
        })
        settings.setGlobalSplashEnabledFromAppDetail(OTHER, true)
        assertFalse(settings.isGlobalSplashEnabled(OTHER))
        assertFalse(settings.isAppEnabled(OTHER))
        settings.setGroupEnabled(APP, group, false)
        settings.setGlobalSplashEnabledFromAppDetail(APP, true)
        assertFalse(settings.isGlobalSplashEnabled(APP))
        assertEquals(setOf(group), settings.disabledGroups(APP))
        settings.setGroupEnabled(APP, group, true)
        settings.fallbackEnabled = false
        settings.setGlobalSplashEnabledFromAppDetail(APP, true)
        assertFalse(settings.isGlobalSplashEnabled(APP))
        assertFalse(settings.isAppEnabled(APP))
        settings.fallbackEnabled = true
        assertTrue(settings.isGlobalSplashEnabled(APP))
    }

    @Test fun importedGlobalSplashChoiceDoesNotResumePausedAppOrClearLegacyExclusions() {
        val prefs = preferences()
        prefs.edit().putBoolean("app_$APP", false)
            .putStringSet("text_fallback_excluded", mutableSetOf(APP))
            .putStringSet("brand_adapt_off_v2", mutableSetOf(APP)).commit()
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true })
        settings.setTypeEnabledBulk(setOf("$APP|global_splash"), disabled = false)
        assertEquals(true, settings.typeEnabledOverride(APP, Settings.GLOBAL_SPLASH_TYPE))
        assertFalse(settings.isGlobalSplashEnabled(APP))
        assertEquals(false, settings.appEnabledOverride(APP))
        assertEquals(setOf(APP), settings.textFallbackExcluded())
        assertEquals(setOf(APP), settings.brandAdaptOffSet())
    }

    @Test fun formerHardExcludedPackagesUseExistingPreferencesInsteadOfAFixedBlock() {
        for (pkg in listOf("com.oplus.safecenter", "com.coloros.securityguard", "com.android.permissioncontroller")) {
            val prefs = preferences()
            val settings = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { false },
                hasGlobalSplashCandidate = { true })
            val before = prefs.all
            assertFalse(settings.isAppSwitchOn(pkg))
            assertFalse(settings.isGlobalSplashEnabled(pkg))
            assertEquals(before, prefs.all)
            settings.setTypeEnabled(pkg, SkipType.FEATURE.key, true)
            assertTrue(pkg, settings.isAppSwitchOn(pkg))
            assertFalse("专属类别不能带开全局兜底", settings.isGlobalSplashEnabled(pkg))
            settings.setGlobalSplashEnabledFromAppDetail(pkg, true)
            assertTrue(settings.isGlobalSplashEnabled(pkg))
            settings.setGlobalSplashEnabledFromAppDetail(pkg, false)
            assertFalse(settings.isGlobalSplashEnabled(pkg))
            assertTrue(settings.isAppSwitchOn(pkg))
            settings.setWhitelisted(pkg, true)
            assertFalse(settings.isAppSwitchOn(pkg))
            assertFalse(settings.isGlobalSplashEnabled(pkg))
        }
    }

    @Test fun oplusInstallerRulesRemainOptInAndRespectManualWhitelistAndOptOuts() {
        // OnePlus, OPPO and realme share this package; no manufacturer-specific preference rewrite.
        val pkg = "com.oplus.appdetail"
        val loaded = com.sheepskip.app.engine.GkdNativeLoader.load(java.io.File("src/main/assets/gkd.json5").readText())
        val rules = loaded.byApp.getValue(pkg)
        assertEquals(setOf(1, 2), rules.map { it.groupKey }.toSet())
        assertTrue(rules.all { it.skipType == SkipType.FEATURE.key })
        val prefs = preferences()
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { false })
        val before = prefs.all
        assertFalse(settings.isWhitelisted(pkg))
        assertFalse(settings.isAppSwitchOn(pkg))
        assertTrue(rules.none { settings.isRuleGroupEnabled(pkg, it) })
        assertEquals(before, prefs.all)
        settings.setTypeEnabled(pkg, SkipType.FEATURE.key, true)
        assertTrue(settings.isAppSwitchOn(pkg))
        assertTrue(rules.all { settings.isRuleGroupEnabled(pkg, it) })
        val group = rules.first { it.groupKey == 2 }.groupName
        settings.setGroupEnabled(pkg, group, false)
        assertTrue(rules.filter { it.groupKey == 2 }.none { settings.isRuleGroupEnabled(pkg, it) })
        assertTrue(rules.filter { it.groupKey == 1 }.all { settings.isRuleGroupEnabled(pkg, it) })
        settings.setWhitelisted(pkg, true)
        assertTrue(settings.isWhitelisted(pkg))
        assertFalse(settings.isAppSwitchOn(pkg))
        assertTrue(rules.none { settings.isRuleGroupEnabled(pkg, it) })
        val reloaded = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { false })
        assertTrue(reloaded.isWhitelisted(pkg))
        reloaded.setWhitelisted(pkg, false)
        assertTrue(reloaded.isAppSwitchOn(pkg))
        assertTrue(rules.filter { it.groupKey == 2 }.none { reloaded.isRuleGroupEnabled(pkg, it) })
        reloaded.setAppEnabled(pkg, false)
        assertFalse(reloaded.isAppSwitchOn(pkg))
        assertTrue(rules.none { reloaded.isRuleGroupEnabled(pkg, it) })
        assertTrue(loaded.byApp.getValue("com.android.packageinstaller").all { it.pkg != pkg })
    }

    @Test fun defaultSystemWhitelistIsDerivedReadOnlyAndCanBeRemovedAcrossSettingsAndReload() {
        val prefs = preferences()
        val commits = prefs.commits
        val ui = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true },
            defaultSystemWhitelisted = { it == APP })
        val service = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true },
            defaultSystemWhitelisted = { it == APP })
        assertTrue(service.isWhitelisted(APP))
        assertFalse(service.isWhitelisted(OTHER))
        assertFalse(service.isAppEnabled(APP))
        assertFalse(service.isGlobalSplashEnabled(APP))
        assertFalse(prefs.contains("whitelist_pkgs"))
        assertFalse(prefs.contains("system_whitelist_excluded"))
        assertEquals(commits, prefs.commits)
        val revision = service.revision.intValue
        ui.setWhitelisted(APP, false)
        assertEquals(revision + 1, service.revision.intValue)
        assertFalse(service.isWhitelisted(APP))
        assertTrue(service.isAppEnabled(APP))
        assertTrue(service.isGlobalSplashEnabled(APP))
        assertEquals(setOf(APP), prefs.getStringSet("system_whitelist_excluded", null))
        val reloaded = Settings(prefs, SELF, defaultSystemWhitelisted = { it == APP })
        assertFalse(reloaded.isWhitelisted(APP))
        ui.setWhitelisted(APP, true)
        assertTrue(service.isWhitelisted(APP))
        assertFalse(service.isAppEnabled(APP))
        assertTrue(prefs.getStringSet("system_whitelist_excluded", null).orEmpty().isEmpty())
    }

    @Test fun manualWhitelistWinsStoredSystemExclusionAndIsNeverAutomaticallyRemoved() {
        val prefs = preferences()
        val camera = "com.oplus.camera"
        val wechat = "com.tencent.mm"
        prefs.edit().putStringSet("whitelist_pkgs", mutableSetOf(APP, camera, wechat))
            .putStringSet("system_whitelist_excluded", mutableSetOf(APP))
            .putBoolean("app_$APP", true).commit()
        val commits = prefs.commits
        val settings = Settings(prefs, SELF, hasGlobalSplash = { true }, defaultSystemWhitelisted = { false })
        assertTrue(settings.isWhitelisted(APP))
        assertFalse(settings.isAppEnabled(APP))
        assertFalse(settings.isTypeEnabled(APP, SkipType.SPLASH.key))
        assertFalse(settings.isGlobalSplashEnabled(APP))
        assertTrue(settings.isWhitelisted(camera))
        assertTrue(settings.isWhitelisted(wechat))
        settings.setGlobalSplashEnabledFromAppDetail(APP, true)
        assertTrue(settings.isWhitelisted(APP))
        assertFalse(settings.isGlobalSplashEnabled(APP))
        assertEquals(setOf(APP, camera, wechat), settings.whitelist())
        assertEquals(commits + 1, prefs.commits)
        settings.setWhitelisted(APP, false)
        assertFalse(settings.isWhitelisted(APP))
        assertTrue(settings.isAppEnabled(APP))
        assertEquals(setOf(camera, wechat), settings.whitelist())
    }

    @Test fun batchAppToggleInvalidatesWarmServiceCachesWithoutChangingGroupOrTypeChoices() {
        val prefs = preferences()
        val ui = Settings(prefs, SELF)
        val service = Settings(prefs, SELF)
        ui.setTypeEnabled(APP, SkipType.UPDATE.key, true)
        ui.setGroupEnabled(APP, GROUP, false)
        assertTrue(service.isAppEnabled(APP))
        assertTrue(service.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertFalse(service.isWhitelisted(APP))
        val types = service.enabledTypeKeys()
        val groups = service.disabledGroups(APP)
        val before = service.revision.intValue
        ui.setAllAppsAndTypes(listOf(APP, OTHER), SkipType.entries.map { it.key }, false)
        assertTrue(service.revision.intValue > before)
        assertFalse(service.isAppEnabled(APP))
        assertFalse(service.isTypeEnabled(APP, SkipType.UPDATE.key))
        val pausedRevision = service.revision.intValue
        ui.setAllAppsAndTypes(listOf(APP, OTHER), SkipType.entries.map { it.key }, true)
        assertTrue(service.revision.intValue > pausedRevision)
        assertTrue(service.isAppEnabled(APP))
        assertTrue(service.isTypeEnabled(APP, SkipType.UPDATE.key))
        assertEquals(types, service.enabledTypeKeys())
        assertEquals(groups, service.disabledGroups(APP))
        assertFalse(service.isGroupEnabled(APP, GROUP))
    }

    @Test fun choosingOnlyOriginalImageGroupsCannotAuthorizeTheBundledVideoCallChain() {
        val pkg = "com.tencent.mm"
        val prefs = preferences()
        val sender = "功能类-自动[选中]发送原图"
        val viewer = "功能类-自动查看原图"
        prefs.edit().putBoolean("app_$pkg", true)
            .putStringSet("enabled_types", setOf("$pkg|feature"))
            .putStringSet("enabled_groups_$pkg", setOf(sender, viewer))
            .putStringSet("disabled_groups_$pkg", setOf("功能类-自动接龙")).commit()
        val settings = Settings(prefs, SELF)
        val main = com.sheepskip.app.engine.GkdNativeLoader.load(java.io.File("src/main/assets/gkd.json5").readText())
        val features = com.sheepskip.app.engine.GkdNativeLoader.load(java.io.File("src/main/assets/rules_features.json5").readText())
        val coverage = com.sheepskip.app.engine.AuxCoverage().apply {
            add(main.subscription)
            add(features.subscription)
        }
        val auxiliary = com.sheepskip.app.engine.GkdNativeLoader.load(
            java.io.File("src/main/assets/auxiliary/777.json5").readText(), "aux:seed-777")
        val filtered = com.sheepskip.app.engine.GkdNativeLoader.adapt(
            coverage.differences(auxiliary.subscription), "aux:seed-777")
        val call = filtered.byApp.getValue(pkg).filter { it.groupKey == 46 }
        assertEquals(3, call.size)
        assertTrue(call.all { it.defaultEnabled == false })
        assertTrue(call.first().matchSelector.contains("更多功能按钮"))
        assertTrue(call[1].matchSelector.contains("视频通话"))
        val before = prefs.all
        assertTrue("Selecting original images must not enable calls", call.none { settings.isRuleGroupEnabled(pkg, it) })
        val ids = features.byApp.getValue(pkg).map { it.id }.toSet()
        fun catalog() = com.sheepskip.app.engine.GkdExecutionCatalog(listOf(
            com.sheepskip.app.engine.RuleRepository.SourceSubscription("main", main.subscription),
            com.sheepskip.app.engine.RuleRepository.SourceSubscription("main", features.subscription),
            com.sheepskip.app.engine.RuleRepository.SourceSubscription("aux:seed-777", filtered.subscription)),
            main.byApp.values.flatten().filterNot { it.id in ids } + features.byApp.values.flatten() + filtered.byApp.values.flatten(),
            li.gkd.app.rule.RuleRuntime(now = { 10000L }), { null }, settings::isRuleGroupEnabled)
        val selected = catalog()
        val chat = li.gkd.app.matching.ForegroundRuleSnapshot(li.gkd.app.rule.TopActivity(pkg,
            "$pkg.ui.LauncherUI"), false, selected.summary(pkg))
        assertTrue(chat.currentRules.none { selected.identities[it]?.nativeSourceKey == "aux:seed-777" &&
            selected.identities[it]?.groupKey == 46 })
        assertEquals(before, prefs.all)
        settings.setAppEnabled(pkg, false)
        assertTrue(call.none { settings.isRuleGroupEnabled(pkg, it) })
        settings.setAppEnabled(pkg, true)
        assertTrue(call.none { settings.isRuleGroupEnabled(pkg, it) })
        settings.setGroupEnabled(pkg, call.first().groupName, true)
        assertTrue("Main group switches cannot authorize auxiliary calls", call.none { settings.isRuleGroupEnabled(pkg, it) })
        settings.setAuxGroupEnabled(pkg, "aux:seed-777", call.first().groupName, true)
        assertTrue(call.all { settings.isRuleGroupEnabled(pkg, it) })
        settings.setAuxGroupEnabled(pkg, "aux:seed-777", call.first().groupName, false)
        assertTrue(call.none { settings.isRuleGroupEnabled(pkg, it) })
    }

    @Test fun originalImagePersistedGroupChoicesWorkInFreshNativeCatalogWithoutRetoggling() {
        val pkg = "com.tencent.mm"
        val group = "功能类-自动查看原图"
        val prefs = preferences()
        // Seed persisted preferences directly, as after an APK replacement; no UI setters.
        prefs.edit().putBoolean("app_$pkg", true)
            .putStringSet("enabled_types", mutableSetOf("$pkg|feature"))
            .putStringSet("enabled_groups_$pkg", mutableSetOf(group))
            .putStringSet("disabled_groups_$pkg", mutableSetOf("功能类-自动[选中]发送原图")).commit()
        val before = prefs.all
        val settings = Settings(prefs, SELF)
        val loaded = com.sheepskip.app.engine.GkdNativeLoader.load(java.io.File("src/main/assets/rules_features.json5").readText())
        val catalog = com.sheepskip.app.engine.GkdExecutionCatalog(listOf(loaded.subscription), loaded.byApp.values.flatten(),
            li.gkd.app.rule.RuleRuntime(now = { 10000L }), { null }, { app, rule -> settings.isRuleGroupEnabled(app, rule) })
        val snapshot = li.gkd.app.matching.ForegroundRuleSnapshot(li.gkd.app.rule.TopActivity(pkg,
            "$pkg.ui.chatting.gallery.ImageGalleryUI"), false, catalog.summary(pkg))
        assertEquals(2, snapshot.currentRules.size)
        assertTrue(snapshot.currentRules.all { catalog.identities[it]?.groupName == group })
        assertTrue(snapshot.currentRules.all { it.status == li.gkd.app.rule.RuleStatus.Ready })
        assertEquals(before, prefs.all)
    }

    @Test fun rulesBecomingReadyRecomputesDefaultAppEligibilityWithoutTogglingPreferences() {
        var ready = false
        val settings = Settings(preferences(), SELF, hasDedicatedSplash = { ready }, hasGlobalSplash = { false })
        assertFalse(settings.isAppEnabled(APP))
        assertFalse(settings.isWhitelisted(APP))
        settings.enabledTypeKeys(); settings.disabledTypeKeys()
        val revision = settings.revision.intValue
        ready = true
        assertEquals(revision, settings.revision.intValue)
        assertTrue(settings.isAppEnabled(APP))
        assertTrue(settings.isTypeEnabled(APP, SkipType.SPLASH.key))
        assertNull(settings.appEnabledOverride(APP))
    }

    @Test fun requestedGlobalSplashDefaultsKeepDedicatedRulesAndAllowManualOverride() {
        val packages = listOf("com.tencent.wework", "com.alibaba.android.rimet", "com.ss.android.lark",
            "com.ss.android.auto", "io.github.hexue3.oupao", "com.lianjia.beike", "com.wzwh.bzpaipan",
            "com.taobao.idlefish", "com.mymoney", "hk.alipay.wallet", "com.lab.tag",
            "com.fenbi.megrez.parent", "com.ss.android.ugc.aweme.lite", "com.ss.android.ugc.aweme",
            "com.ss.android.ugc.aweme.mobile", "com.unionpay", "li.songe.gkdx", "custom.GKD.variant")
        for (pkg in packages) {
            val prefs = preferences()
            val settings = Settings(prefs, SELF, hasDedicatedSplash = { true }, hasGlobalSplash = { true })
            assertTrue(pkg, settings.isTypeDefaultDisabled(pkg, Settings.GLOBAL_SPLASH_TYPE))
            assertFalse(pkg, settings.isGlobalSplashEnabled(pkg))
            assertTrue(pkg, settings.isAppEnabled(pkg))
            assertTrue(pkg, settings.isTypeEnabled(pkg, SkipType.SPLASH.key))
            settings.setGlobalSplashEnabledFromAppDetail(pkg, true)
            assertTrue(pkg, settings.isGlobalSplashEnabled(pkg))
            assertFalse(pkg, settings.isTypeDefaultDisabled(pkg, Settings.GLOBAL_SPLASH_TYPE))
            assertTrue(pkg, Settings(prefs, SELF, hasDedicatedSplash = { true }, hasGlobalSplash = { true })
                .isGlobalSplashEnabled(pkg))
            settings.setGlobalSplashEnabledFromAppDetail(pkg, false)
            assertFalse(pkg, settings.isGlobalSplashEnabled(pkg))
        }
    }

    @Test fun gkdGlobalDefaultDoesNotLeaveAnEmptyAppEnabledOrChangeExistingExplicitChoice() {
        val prefs = preferences()
        val pkg = "org.example.gkd.plus"
        val settings = Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true })
        assertFalse(settings.isAppEnabled(pkg))
        assertFalse(settings.isGlobalSplashEnabled(pkg))
        settings.setAppEnabled(pkg, true)
        assertFalse(settings.isGlobalSplashEnabled(pkg))
        settings.setGlobalSplashEnabledFromAppDetail(pkg, true)
        assertTrue(settings.isGlobalSplashEnabled(pkg))
        assertTrue(Settings(prefs, SELF, hasDedicatedSplash = { false }, hasGlobalSplash = { true })
            .isGlobalSplashEnabled(pkg))
        assertTrue(settings.isGlobalSplashEnabled("org.example.ordinary"))
    }

    @Test fun hongguoSwipeFeatureDefaultsOffForFreshInstallAndRespectsExplicitChoice() {
        fun fresh() = MemoryPreferences().apply {
            val editor = edit()
            listOf(
                "run_log_default_off_v1", "groups_scoped_v1", "brand_adapt_v5",
                "brand_adapt_on_v1", "brand_adapt_v2", "brand_adapt_v3",
                "big_category_off_v1", "groups_reset_v2", "brand_adapt_rev3",
                "brand_pos_enable_rev1", "fallback_on_rev1", "self_whitelisted_v1",
                "whitelist_no_wechat_v1", "whitelist_no_camera_v1"
            ).forEach { editor.putBoolean(it, true) }
            (5..13).forEach { editor.putBoolean("brand_pos_rev$it", true) }
            editor.putInt("types_default_v", Settings.TYPE_DEFAULT_VERSION).commit()
        }
        val pkgs = listOf("com.phoenix.read", "com.kylin.read")
        // 全新安装不再播种整个功能类别，上滑必须由用户逐组开启。
        val fresh = fresh()
        val settings = Settings(fresh, SELF, hasDedicatedSplash = { false },
            hasDedicatedTeen = { false }, hasGlobalSplash = { false },
            hasGlobalSplashCandidate = { false })
        for (pkg in pkgs) {
            assertFalse(pkg, settings.isAppEnabled(pkg))
            assertFalse(pkg, settings.isTypeEnabled(pkg, "feature"))
            assertNull(pkg, settings.typeEnabledOverride(pkg, "feature"))
        }
        assertFalse("org.example.other", settings.isTypeEnabled("org.example.other", "feature"))
        assertFalse("不再写旧的默认开启标记", fresh.contains("hongguo_swipe_default_on_v1"))
        assertTrue(fresh.getStringSet("enabled_types", mutableSetOf()).orEmpty().isEmpty())
        // 用户此前显式关过的不被播种覆盖。
        val opted = fresh()
        opted.edit().putStringSet("disabled_types", setOf("com.phoenix.read|feature")).commit()
        val afterOptOut = Settings(opted, SELF, hasDedicatedSplash = { false },
            hasDedicatedTeen = { false }, hasGlobalSplash = { false })
        assertFalse("显式关闭保留", afterOptOut.isTypeEnabled("com.phoenix.read", "feature"))
        assertFalse("未选择的漫剧不再播种", afterOptOut.isTypeEnabled("com.kylin.read", "feature"))
        // 显式开过的不被重复写入，保持开启。
        val optedIn = fresh()
        optedIn.edit().putStringSet("enabled_types", setOf("com.phoenix.read|feature")).commit()
        val afterOptIn = Settings(optedIn, SELF, hasDedicatedSplash = { false },
            hasDedicatedTeen = { false }, hasGlobalSplash = { false })
        assertTrue(afterOptIn.isTypeEnabled("com.phoenix.read", "feature"))
    }

    private fun hongguoSwipeRules(): List<com.sheepskip.app.engine.Rule> {
        val main = com.sheepskip.app.engine.GkdNativeLoader.load(java.io.File("src/main/assets/gkd.json5").readText())
        val brand = com.sheepskip.app.engine.GkdRuleDocument.load(
            com.sheepskip.app.engine.GkdRuleDocument.parse(java.io.File("src/main/assets/rules_brand.json").readText()),
            com.sheepskip.app.engine.RuleSource.GKD)
        assertTrue(brand.models.none { it.pkg == "com.phoenix.read" && it.groupKey == 2026122701 })
        return listOf("com.phoenix.read", "com.kylin.read").flatMap { pkg ->
            main.byApp.getValue(pkg).filter { it.groupKey == 1 }
        } + brand.models.filter { it.pkg == "com.kylin.read" && it.groupKey == 202611141 }
    }

    @Test fun hongguoSwipeGroupsDefaultOffEvenWithLegacySeededCategoryAndGlobalFeature() {
        val rules = hongguoSwipeRules()
        assertEquals(4, rules.size)
        assertTrue(rules.any { it.id == "brand_manju_ad_swipe_up" })
        assertTrue(rules.any { it.id == "gkd:com.phoenix.read:1:0:0" })
        assertTrue(rules.any { it.id == "gkd:com.phoenix.read:1:1:0" })
        for (rule in rules) {
            val prefs = preferences()
            prefs.edit().putStringSet("enabled_types", setOf("com.phoenix.read|feature", "com.kylin.read|feature"))
                .putStringSet("global_on_types", setOf("feature")).commit()
            val settings = Settings(prefs, SELF, hasDedicatedSplash = { true }, subscribedTypeDefault = { true })
            val before = prefs.all
            assertEquals(rule.id, false, rule.defaultEnabled)
            assertTrue("保留旧类别选择", settings.isTypeEnabled(rule.pkg, "feature"))
            assertFalse(rule.id, settings.isRuleConfiguredEnabled(rule))
            assertFalse(rule.id, settings.isRuleGroupEnabled(rule.pkg, rule))
            assertEquals("不清理无法区分来源的旧偏好", before, prefs.all)
            assertEquals("不改变原有开屏专属默认", "${rule.pkg}|splash" !in Settings.DEFAULT_DISABLED_TYPES,
                settings.isTypeEnabled(rule.pkg, "splash"))
            assertTrue(settings.isRuleConfiguredEnabled(rule.copy(groupKey = 99,
                groupName = "功能类-其它已选功能", defaultEnabled = null)))
        }
    }

    @Test fun hongguoNativeCatalogDoesNotScheduleSwipesUntilTheGroupIsSelected() {
        val main = com.sheepskip.app.engine.GkdNativeLoader.load(java.io.File("src/main/assets/gkd.json5").readText())
        val brand = com.sheepskip.app.engine.GkdRuleDocument.load(
            com.sheepskip.app.engine.GkdRuleDocument.parse(java.io.File("src/main/assets/rules_brand.json").readText()),
            com.sheepskip.app.engine.RuleSource.GKD)
        val prefs = preferences()
        prefs.edit().putStringSet("enabled_types", setOf("com.phoenix.read|feature", "com.kylin.read|feature")).commit()
        val settings = Settings(prefs, SELF)
        fun catalog() = com.sheepskip.app.engine.GkdExecutionCatalog(
            listOf(main.subscription), main.byApp.values.flatten() + main.global + brand.models,
            li.gkd.app.rule.RuleRuntime(now = { 10_000L }), { null },
            { pkg, rule -> settings.isRuleGroupEnabled(pkg, rule) }, nativeDocuments = listOf(brand))
        settings.setGroupEnabled("com.phoenix.read", "功能类-自绘短剧广告上滑（实验）", true)
        assertTrue(catalog().summary("com.phoenix.read").appIdToRules["com.phoenix.read"].orEmpty()
            .none { it.g.group.key == 2026122701 })
        for (rule in hongguoSwipeRules()) {
            assertTrue(rule.id, catalog().summary(rule.pkg).appIdToRules[rule.pkg].orEmpty()
                .none { it.g.group.key == rule.groupKey })
            settings.setGroupEnabled(rule.pkg, rule.groupName, true)
            assertTrue(rule.id, catalog().summary(rule.pkg).appIdToRules.getValue(rule.pkg)
                .any { it.g.group.key == rule.groupKey })
            settings.setGroupEnabled(rule.pkg, rule.groupName, false)
        }
    }

    @Test fun hongguoSwipeGroupChoicesAndLocalRulesRemainUserOwnedAcrossReload() {
        for (rule in hongguoSwipeRules()) {
            val prefs = preferences()
            val settings = Settings(prefs, SELF)
            settings.setTypeEnabled(rule.pkg, "feature", true)
            settings.setGroupEnabled(rule.pkg, rule.groupName, true)
            assertTrue(rule.id, settings.isRuleGroupEnabled(rule.pkg, rule))
            assertTrue(Settings(prefs, SELF).isRuleGroupEnabled(rule.pkg, rule))
            settings.setTypeEnabled(rule.pkg, "feature", false)
            assertFalse("类别关优先于逐组开", settings.isRuleGroupEnabled(rule.pkg, rule))
            settings.setTypeEnabled(rule.pkg, "feature", true)
            settings.setGroupEnabled(rule.pkg, rule.groupName, false)
            assertFalse(Settings(prefs, SELF).isRuleGroupEnabled(rule.pkg, rule))
            settings.setGroupEnabled(rule.pkg, rule.groupName, true)
            settings.setAppEnabled(rule.pkg, false)
            assertFalse(settings.isRuleGroupEnabled(rule.pkg, rule))
            settings.setAppEnabled(rule.pkg, true)
            assertTrue(settings.isRuleGroupEnabled(rule.pkg, rule))
            settings.setWhitelisted(rule.pkg, true)
            assertFalse(settings.isRuleGroupEnabled(rule.pkg, rule))
            settings.setWhitelisted(rule.pkg, false)
            val local = rule.copy(id = "user:${rule.pkg}:123", groupName = "自定义上滑",
                source = com.sheepskip.app.engine.RuleSource.USER,
                nativeSubscriptionId = com.sheepskip.app.engine.GkdRuleDocument.LOCAL_ID, defaultEnabled = null)
            assertTrue("不改用户自建规则", settings.isRuleGroupEnabled(rule.pkg, local))
        }
    }

    private fun preferences(): MemoryPreferences = MemoryPreferences().apply {
        val editor = edit()
        listOf(
            "run_log_default_off_v1", "groups_scoped_v1", "brand_adapt_v5",
            "brand_adapt_on_v1", "brand_adapt_v2", "brand_adapt_v3",
            "big_category_off_v1", "groups_reset_v2", "brand_adapt_rev3",
            "brand_pos_enable_rev1", "fallback_on_rev1", "self_whitelisted_v1",
            "whitelist_no_wechat_v1", "whitelist_no_camera_v1",
            "hongguo_swipe_default_on_v1"
        ).forEach { editor.putBoolean(it, true) }
        (5..13).forEach { editor.putBoolean("brand_pos_rev$it", true) }
        editor.putInt("types_default_v", Settings.TYPE_DEFAULT_VERSION).commit()
    }

    private class MemoryPreferences : SharedPreferences {
        private val values = mutableMapOf<String?, Any>()
        private val listeners = mutableSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()
        var commits = 0
            private set

        override fun getAll(): MutableMap<String?, *> = HashMap(values)
        override fun getString(key: String?, defValue: String?): String? = values[key] as String? ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (values[key] as Set<String>?)?.toMutableSet() ?: defValues?.toMutableSet()
        override fun getInt(key: String?, defValue: Int): Int = values[key] as Int? ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = values[key] as Long? ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = values[key] as Float? ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as Boolean? ?: defValue
        override fun contains(key: String?): Boolean = key in values
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            if (listener != null) listeners.add(listener)
        }
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            listeners.remove(listener)
        }

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val updates = mutableMapOf<String?, Any?>()
            private var cleared = false
            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply { updates[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply { updates[key] = values?.toSet() }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply { updates[key] = value }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { updates[key] = value }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply { updates[key] = value }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { updates[key] = value }
            override fun remove(key: String?): SharedPreferences.Editor = apply { updates[key] = null }
            override fun clear(): SharedPreferences.Editor = apply { cleared = true }
            override fun commit(): Boolean {
                val changed = updates.keys.filter { values[it] != updates[it] }
                if (cleared) values.clear()
                updates.forEach { (key, value) ->
                    if (value == null) values.remove(key) else values[key] = value
                }
                commits++
                changed.forEach { key -> listeners.toList().forEach { it.onSharedPreferenceChanged(this@MemoryPreferences, key) } }
                return true
            }
            override fun apply() { commit() }
        }
    }

    companion object {
        private const val APP = "test.settings.app"
        private const val OTHER = "other.settings.app"
        private const val SELF = "com.sheepskip.app"
        private const val GROUP = "更新提示-以后再说"
    }

}
