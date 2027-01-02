package com.sheepskip.app.engine

import java.io.File
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class GkdRuleDocumentTest {
    @Test fun unscopedCustomRulesRequireUiConsentNotMissBasedSleep() {
        val rule=GkdRuleDocument.quickPopupRule("com.tencent.mm","WeChat","关闭","不显示该聊天",123L)
        val edit=GkdRuleDocument.customEdit(rule)
        assertTrue(edit.needsScopeConfirmation())
        assertThrows(IllegalArgumentException::class.java) { edit.requireScopeAcknowledged() }
        edit.copy(scopeAcknowledged=true).requireScopeAcknowledged()
        edit.copy(activityIds="com.tencent.mm.ui.LauncherUI").requireScopeAcknowledged()
        edit.copy(matchTime="10000").requireScopeAcknowledged()
        assertTrue(edit.copy(matchTime="0",actionMaximum="1",actionCd="30000").needsScopeConfirmation())
        val root=GkdRuleDocument.fromModels(listOf(rule))
        // UI consent is never a runtime switch or silent rule migration.
        assertEquals(root,GkdRuleDocument.changeCustom(root,rule,edit.copy(scopeAcknowledged=true)))
        assertFalse(GkdRuleDocument.changeCustom(root,rule,edit.copy(scopeAcknowledged=true)).toString().contains("scopeAcknowledged"))
    }

    @Test fun quickPopupExplicitPageScopeSurvivesRoundTrip() {
        val page="com.tencent.mm.ui.LauncherUI"
        val rule=GkdRuleDocument.quickPopupRule("com.tencent.mm","WeChat","关闭","不显示该聊天",124L,
            activityIds=listOf(page))
        val saved=GkdRuleDocument.load(GkdRuleDocument.fromModels(listOf(rule))).models.single()
        assertEquals(listOf(page),saved.activityIds)
        assertFalse(GkdRuleDocument.customEdit(saved).needsScopeConfirmation())
        assertEquals("[text*=\"不显示该聊天\"]",saved.matchSelector)
        val input=GkdNativeLoader.load(GkdRuleDocument.fromModels(listOf(rule)).toString())
        val graph=GkdExecutionCatalog(listOf(input.subscription),input.byApp.values.flatten(),
            li.gkd.app.rule.RuleRuntime(now={10000L}),{null},{_,_->true})
        assertTrue(graph.hasMatchDemand("com.tencent.mm",page))
        assertFalse(graph.hasMatchDemand("com.tencent.mm","com.tencent.mm.plugin.brandservice.ui.timeline.preload.ui.TmplWebViewMMUI"))
    }

    @Test fun customCreationAndEditExposeScopeConsentBeforePersistence() {
        val popup=File("src/main/java/com/sheepskip/app/ui/pages/AppDetailPage.kt").readText()
        assertTrue(popup.contains("pages.isNotEmpty() || broadScopeConfirmed"))
        assertTrue(popup.contains("createdAt, useBack, pages"))
        val fields=File("src/main/java/com/sheepskip/app/ui/pages/CustomRulesPage.kt").readText()
        assertTrue(fields.contains("requested?.requireScopeAcknowledged()"))
        assertTrue(fields.contains("edit.needsScopeConfirmation()"))
        val manual=File("src/main/java/com/sheepskip/app/ui/pages/RulesPage.kt").readText()
        assertTrue(manual.contains("fields.requireScopeAcknowledged()"))
    }

    @Test fun quickPopupUsesButtonTextAndPreservesTitleAndNativeSemantics() {
        val rule = GkdRuleDocument.quickPopupRule("app.test", "App", "  关闭提示  ", "我知道了", 1234L)
        assertEquals("user:app.test:1234", rule.id)
        assertEquals("关闭提示", rule.note)
        assertEquals("[text*=\"我知道了\"]", rule.matchSelector)
        assertEquals("full_ad", rule.skipType)
        assertEquals(RuleSource.USER, rule.source)
        assertEquals(RuleCategory.POPUP, rule.category)
        assertEquals(ActionKind.CLICK, rule.actionKind)
        assertEquals(ActionKind.BACK, GkdRuleDocument.quickPopupRule("app.test", "App", "", "弹窗", 1235L, back = true).actionKind)
        assertEquals("match", rule.resetMatch)
        assertEquals(1, rule.nativeActionMaximum)
        assertEquals(1000L, rule.nativeActionCdMs)
        assertTrue(com.sheepskip.app.data.Store.isManualRule(rule))
        val root = GkdRuleDocument.upsertLocal(GkdRuleDocument.empty(), rule)
        val saved = GkdRuleDocument.load(root).models.single()
        assertEquals(rule.id, saved.id)
        assertEquals(rule.note, saved.note)
        assertEquals(rule.matchSelector, saved.matchSelector)
        assertEquals(root, GkdRuleDocument.upsertLocal(root, rule))
    }

    @Test fun quickPopupAcceptsExplicitIdsAndSelectorsButDoesNotGuessBareId() {
        assertEquals("[id=\"app.test:id/close\"]",
            GkdRuleDocument.quickPopupRule("app.test", "App", "关闭", "app.test:id/close", 1L).matchSelector)
        assertEquals("[vid=\"btn_close\"]",
            GkdRuleDocument.quickPopupRule("app.test", "App", "关闭", "[vid=\"btn_close\"]", 1L).matchSelector)
        assertEquals("[text*=\"btn_close\"]",
            GkdRuleDocument.quickPopupRule("app.test", "App", "关闭", "btn_close", 1L).matchSelector)
        assertNotNull(SelectorCache.compile(
            GkdRuleDocument.quickPopupRule("app.test", "App", "特殊文案", "a\"b\\c", 1L).matchSelector))
        assertEquals("快捷弹窗 · 关闭", GkdRuleDocument.quickPopupRule("app.test", "App", "", "关闭", 2L).note)
        for ((title, target) in listOf("关闭" to "  ", "关闭" to "a\nb", "关闭" to "[unknownAttr=true]")) {
            assertThrows(IllegalArgumentException::class.java) {
                GkdRuleDocument.quickPopupRule("app.test", "App", title, target, 1L)
            }
        }
    }

    @Test fun quickPopupDeleteOnlyRemovesAddressedRuleAndKeepsSibling() {
        val first = GkdRuleDocument.quickPopupRule("app.test", "App", "关闭A", "知道了", 1L)
        val second = GkdRuleDocument.quickPopupRule("app.test", "App", "关闭B", "稍后再说", 2L)
        val root = GkdRuleDocument.upsertLocal(GkdRuleDocument.upsertLocal(GkdRuleDocument.empty(), first, now = 1L), second, now = 2L)
        assertEquals(2, GkdRuleDocument.load(root).models.size)
        val next = GkdRuleDocument.replace(root, emptyList()) { it.id == first.id && it.pkg == first.pkg }
        assertEquals(listOf(second.id), GkdRuleDocument.load(next).models.map { it.id })
        assertEquals(second.nativeRuleJson, GkdRuleDocument.load(next).models.single().nativeRuleJson)
    }

    @Test fun manualCreationUsesTheSameNativeEditorAndCategoryMetadata() {
        val original=GkdRuleDocument.newManualRule("app.test","App",1234L)
        val initial=GkdRuleDocument.customEdit(original)
        val selector=GkdRuleDocument.manualSelector("知道了","app.test:id/close","关闭","android.widget.Button")
        assertEquals("[text*=\"知道了\"][id=\"app.test:id/close\"][desc*=\"关闭\"][name=\"android.widget.Button\"]",selector)
        val edit=GkdRuleDocument.changeType(initial.copy(targets=selector),original.skipType,SkipType.UPDATE)
            .copy(action="back",matchTime="5000",actionMaximum="2")
        val changed=GkdRuleDocument.load(GkdRuleDocument.changeCustom(GkdRuleDocument.fromModels(listOf(original)),original,edit)).models.single()
        assertEquals("update",changed.skipType)
        assertEquals("更新提示·自建",changed.note)
        assertEquals(ActionKind.BACK,changed.actionKind)
        assertEquals(5000L,changed.nativeMatchTimeMs)
        assertEquals(2,changed.nativeActionMaximum)
        assertEquals("user:app.test:1234",changed.id)
        assertEquals("",GkdRuleDocument.manualSelector("","","",""))
        assertNotNull(SelectorCache.compile(GkdRuleDocument.manualSelector("a\"b\\c","","","")))
    }

    @Test fun categoryChangeUpdatesOnlyGeneratedNotesAndKeepsExplicitExecutionFields() {
        val generated = GkdRuleDocument.CustomEdit("[text=\"知道了\"]","其他 · 已确认","",skipType="other")
        val updated = GkdRuleDocument.changeType(generated,"other",SkipType.UPDATE)
        assertEquals("更新提示·自建",updated.note)
        assertEquals("update",updated.skipType)
        val customized = generated.copy(note="只关这个提示")
        assertEquals(customized.note,GkdRuleDocument.changeType(customized,"other",SkipType.UPDATE).note)
        val splash = generated.copy(skipType="splash",note="开屏广告 · 已确认",matchTime="10000")
        assertEquals("10000",GkdRuleDocument.changeType(splash,"splash",SkipType.UPDATE).matchTime)
        assertEquals("5000",GkdRuleDocument.changeType(splash.copy(matchTime="5000"),"splash",SkipType.UPDATE).matchTime)
    }

    private fun snapshot(at: Long, selector: String = "[vid=\"close\"]", action: ActionKind = ActionKind.CLICK) =
        GkdRuleDocument.load(GkdRuleDocument.fromModels(listOf(Rule(
            "learned:app.test:snapshot:$at", RuleSource.LEARNED, RuleCategory.SPLASH, "app.test", selector,
            activityIds = listOf("app.test.Main"), contextSelectors = listOf("[text=\"广告\"]"),
            actionKind = action, skipType = SkipType.SPLASH.key, learnedTap = LearnedTap(),
            note = "开屏广告·自建", nativeActionCdMs = 0L)))).models.single()

    @Test fun snapshotSameFrameUpdatesOneTargetButDoesNotReplaceAnother() {
        val first = GkdRuleDocument.saveSnapshot(GkdRuleDocument.empty(), snapshot(10), now = 100)
        val again = GkdRuleDocument.saveSnapshot(first.document, snapshot(10), now = 101)
        assertEquals(first.rule.id, again.rule.id)
        assertEquals(1, GkdRuleDocument.load(again.document).models.size)
        val other = GkdRuleDocument.saveSnapshot(again.document, snapshot(10, "[vid=\"dismiss\"]"), now = 102)
        assertNotEquals(first.rule.id, other.rule.id)
        assertEquals("开屏广告·自建2", other.rule.note)
        assertEquals(2, GkdRuleDocument.load(other.document).models.size)
    }

    @Test fun snapshotAcrossFramesRequiresChoiceAndOverwriteRetainsIdentity() {
        val first = GkdRuleDocument.saveSnapshot(GkdRuleDocument.empty(), snapshot(10), now = 100)
        val conflict = assertThrows(GkdRuleDocument.SnapshotDuplicates::class.java) {
            GkdRuleDocument.saveSnapshot(first.document, snapshot(20), now = 200)
        }
        val overwritten = GkdRuleDocument.saveSnapshot(first.document, snapshot(20),
            GkdRuleDocument.SnapshotSaveMode.REPLACE, conflict.rules, now = 201)
        assertEquals(first.rule.id, overwritten.rule.id)
        assertEquals(first.rule.key, overwritten.rule.key)
        assertEquals(1, GkdRuleDocument.load(overwritten.document).models.size)
        // Reopening the newer snapshot remains an update, despite retaining the original ID.
        assertEquals(first.rule.id, GkdRuleDocument.saveSnapshot(overwritten.document, snapshot(20), now = 202).rule.id)
        val both = GkdRuleDocument.saveSnapshot(first.document, snapshot(20),
            GkdRuleDocument.SnapshotSaveMode.KEEP_BOTH, conflict.rules, now = 203)
        assertNotEquals(first.rule.id, both.rule.id)
        assertEquals("开屏广告·自建2", both.rule.note)
        assertEquals(2, GkdRuleDocument.load(both.document).models.size)
    }

    @Test fun snapshotDuplicateScopeSeparatesActionsPagesAndPopupMarkers() {
        val rule = snapshot(10)
        assertNotEquals(GkdRuleDocument.snapshotKey(rule), GkdRuleDocument.snapshotKey(snapshot(20, action = ActionKind.BACK)))
        fun changed(edit: GkdRuleDocument.CustomEdit) = GkdRuleDocument.load(GkdRuleDocument.changeCustom(
            GkdRuleDocument.fromModels(listOf(rule)), rule, edit)).models.single()
        assertNotEquals(GkdRuleDocument.snapshotKey(rule), GkdRuleDocument.snapshotKey(
            changed(GkdRuleDocument.customEdit(rule).copy(activityIds = "app.test.Other"))))
        val raw = GkdRuleDocument.parse(rule.nativeRuleJson!!)
        assertNotEquals(GkdRuleDocument.snapshotKey(rule), GkdRuleDocument.snapshotKey(rule.copy(
            nativeRuleJson = JsonObject(raw + ("matches" to JsonArray(listOf(
                JsonPrimitive("[text=\"更新\"]"), JsonPrimitive(rule.matchSelector))))).toString())))
        assertEquals(GkdRuleDocument.snapshotKey(rule), GkdRuleDocument.snapshotKey(
            changed(GkdRuleDocument.customEdit(rule).copy(note = "私人备注", delay = "500"))))
    }

    @Test fun snapshotNamingCountsLegacyTitlesAndEditedIdentityDoesNotOverwriteAnotherTarget() {
        val original = snapshot(10)
        val legacy = GkdRuleDocument.load(GkdRuleDocument.changeCustom(
            GkdRuleDocument.fromModels(listOf(original)), original,
            GkdRuleDocument.customEdit(original).copy(note = "开屏广告 · 已确认"))).models.single()
        val old = GkdRuleDocument.upsertLocal(GkdRuleDocument.empty(), legacy, now = 100)
        val added = GkdRuleDocument.saveSnapshot(old, snapshot(20),
            GkdRuleDocument.SnapshotSaveMode.KEEP_BOTH, now = 200)
        assertEquals("开屏广告·自建2", added.rule.note)
        val first = GkdRuleDocument.saveSnapshot(GkdRuleDocument.empty(), snapshot(30), now = 300)
        val edited = GkdRuleDocument.changeCustom(first.document, first.rule,
            GkdRuleDocument.customEdit(first.rule).copy(targets = "[vid=\"other_button\"]"))
        val restored = GkdRuleDocument.saveSnapshot(edited, snapshot(30), now = 301)
        assertNotEquals(first.rule.id, restored.rule.id)
        assertEquals(2, GkdRuleDocument.load(restored.document).models.size)
        assertEquals("[vid=\"other_button\"]", GkdRuleDocument.load(restored.document).models
            .single { it.id == first.rule.id }.matchSelector)
    }

    @Test fun snapshotOverwriteRejectsStaleConfirmationAndPreservesOtherEntries() {
        val first = GkdRuleDocument.saveSnapshot(GkdRuleDocument.empty(), snapshot(10), now = 100)
        val changed = GkdRuleDocument.changeCustom(first.document, first.rule,
            GkdRuleDocument.customEdit(first.rule).copy(note = "后来编辑"))
        assertThrows(GkdRuleDocument.CustomRuleConflict::class.java) {
            GkdRuleDocument.saveSnapshot(changed, snapshot(20), GkdRuleDocument.SnapshotSaveMode.REPLACE,
                listOf(first.rule), now = 200)
        }
        val fresh = GkdRuleDocument.load(changed).models.single()
        val result = GkdRuleDocument.saveSnapshot(changed, snapshot(20), GkdRuleDocument.SnapshotSaveMode.REPLACE,
            listOf(fresh), now = 201)
        assertEquals("后来编辑", result.rule.note)
        assertEquals(first.rule.id, result.rule.id)
    }

    private fun doc(groups: String, extra: String = "") = GkdRuleDocument.parse("""{
        id:-2,name:'local',version:1,$extra apps:[{id:'app.test',name:'App',customApp:{keep:true},groups:[$groups]}]
    }""")
    private val group = """{key:7,name:'分段广告-test',customGroup:[1,2],actionMaximum:0,actionCd:0,rules:[
        {key:0,anyMatches:['[text="a"]','[text="b"]'],order:-2,matchTime:0,customRule:{v:42}},
        {key:1,preKeys:[0],matches:['[text="context"]','[text="target"]'],action:'clickCenter',
         position:{left:'width / 2',top:'height / 2'},actionDelay:800},
        {key:2,matches:'[text="swipe"]',action:'swipe',swipeArg:{start:{x:'screenWidth / 2',y:'screenHeight / 2'},end:{x:'0',y:'screenHeight / 2'},duration:300}}
    ]}"""

    @Test fun editLearnedPreservesIdentityAndDependenciesAndRejectsStaleDelete() {
        val root = doc(group.replace("key:1,preKeys", "key:1,_sheepskip:{id:'learn',source:'LEARNED',extra:8},preKeys"))
        val target = GkdRuleDocument.load(root).models.first { it.key == 1 }
        val next = GkdRuleDocument.changeCustom(root, target, GkdRuleDocument.CustomEdit("[text=\"new\"]", "改后", "120"))
        val loaded = GkdRuleDocument.load(next)
        val saved = loaded.models.single { it.id == "learn" }
        assertEquals(RuleSource.LEARNED, saved.source)
        assertEquals("改后", saved.note)
        val raw = loaded.subscription.apps.single().groups.single().rules[1]
        assertEquals(listOf("[text=\"context\"]", "[text=\"new\"]"), raw.matches)
        assertEquals(listOf(0), raw.preKeys)
        assertEquals(120L, raw.actionDelay)
        assertNotNull(raw.position)
        assertTrue(saved.nativeRuleJson!!.contains("\"extra\":8"))
        assertThrows(IllegalArgumentException::class.java) { GkdRuleDocument.changeCustom(next, target, null) }
        assertThrows(IllegalArgumentException::class.java) { GkdRuleDocument.changeCustom(next, loaded.models.first(), null) }
        assertFalse(GkdRuleDocument.load(GkdRuleDocument.changeCustom(next, saved, null)).models.any { it.id == "learn" })
    }

    @Test fun sameIdEditPublishesNewDocumentAndRequiresFreshDeleteConfirmation() {
        val root = doc(group)
        val before = GkdRuleDocument.load(root)
        val state = kotlinx.coroutines.flow.MutableStateFlow(before)
        val original = before.models.single { it.key == 2 }
        val changed = GkdRuleDocument.changeCustom(root, original, GkdRuleDocument.customEdit(original).copy(note="编辑后的规则"))
        state.value = GkdRuleDocument.load(changed)
        val fresh = state.value.models.single { it.key == 2 }
        assertEquals(original, fresh) // Engine identity intentionally has not changed.
        assertEquals("编辑后的规则",fresh.note)
        assertThrows(GkdRuleDocument.CustomRuleConflict::class.java) { GkdRuleDocument.changeCustom(changed,original,null) }
        val after = GkdRuleDocument.load(GkdRuleDocument.changeCustom(changed,fresh,null))
        assertEquals(setOf(0,1),after.models.map { it.key }.toSet())
        assertThrows(GkdRuleDocument.CustomRuleConflict::class.java) { GkdRuleDocument.currentCustom(after.models,fresh) }
        assertThrows(GkdRuleDocument.CustomRuleConflict::class.java) { GkdRuleDocument.currentCustom(before.models, original.copy(pkg="other.app")) }
    }

    @Test fun manualAlternativesStayOneNativeEntryAndMalformedInputFails() {
        val root = doc(group)
        val target = GkdRuleDocument.load(root).models.first()
        val draft = GkdRuleDocument.customEdit(target)
        val updated = GkdRuleDocument.changeCustom(root, target, draft.copy(targets = "A\nB\nC"))
        val models = GkdRuleDocument.load(updated).models.filter { it.id == target.id }
        assertEquals(3, models.size)
        assertTrue(models.all { it.source == RuleSource.USER && it.nativeRuleJson!!.contains("customRule") })
        for (invalid in listOf(draft.copy(delay = "-1"), draft.copy(targets = ""), draft.copy(targets = "[unknownAttr=true]"))) {
            assertThrows(IllegalArgumentException::class.java) { GkdRuleDocument.changeCustom(root, target, invalid) }
        }
    }

    @Test fun customListCountsByPackageAndIdentityNotLabelOrSelector() {
        val rows = GkdRuleDocument.load(doc(group)).models
        val learned = rows.first().copy(pkg = "app.other", source = RuleSource.LEARNED)
        val groups = com.sheepskip.app.ui.pages.customByPackage(rows, listOf(learned))
        assertEquals(3, groups.getValue("app.test").size)
        assertEquals(listOf(learned), groups.getValue("app.other"))
    }

    @Test fun nativeAnyMatchesKeepsOneLogicalIdentityAndEveryField() {
        val root = doc(group)
        val loaded = GkdRuleDocument.load(root)
        assertEquals(4, loaded.models.size) // UI alternatives, not executable identities
        assertEquals(3, loaded.models.map { it.id }.distinct().size)
        val roundTrip = GkdRuleDocument.fromModels(loaded.models)
        val rules = roundTrip["apps"]!!.jsonArray.single().jsonObject["groups"]!!.jsonArray.single().jsonObject["rules"]!!.jsonArray
        assertEquals(3, rules.size)
        assertEquals(2, rules[0].jsonObject["anyMatches"]!!.jsonArray.size)
        assertEquals(JsonPrimitive(42), rules[0].jsonObject["customRule"]!!.jsonObject["v"])
        val native = GkdRuleDocument.load(roundTrip).subscription.apps.single().groups.single()
        assertEquals(0, native.actionMaximum)
        assertEquals(0L, native.actionCd)
        assertEquals(0L, native.rules[0].matchTime)
        assertEquals(listOf(0), native.rules[1].preKeys)
        assertNotNull(native.rules[1].position)
        assertNotNull(native.rules[2].swipeArg)
    }

    @Test fun noOpAndUnrelatedInsertPreserveOriginalJsonAndMetadata() {
        val root = doc(group, "customRoot:{keep:[1,2]},")
        assertEquals(root, GkdRuleDocument.replace(root, emptyList()) { false })
        val incoming = Rule("new", RuleSource.USER, RuleCategory.POPUP, "app.other", "[text=\"new\"]")
        val next = GkdRuleDocument.replace(root, listOf(incoming)) { false }
        assertEquals(root["apps"]!!.jsonArray.single(), next["apps"]!!.jsonArray.first())
        assertEquals(root["customRoot"], next["customRoot"])
    }

    @Test fun keylessNamelessRulesMustNotCollapseIntoOne() {
        val loaded = GkdRuleDocument.load(doc("""{key:0,name:'popup',rules:['[text="a"]','[text="b"]']}"""))
        val next = GkdRuleDocument.fromModels(loaded.models)
        assertEquals(2, GkdRuleDocument.load(next).subscription.apps.single().groups.single().rules.size)
    }

    @Test fun shorthandGroupAndRulesUseNativeFlexibleListSemantics() {
        val root = GkdRuleDocument.parse("""{id:-2,name:'local',version:1,apps:[{id:'app.test',groups:{key:0,name:'popup',rules:'[text="a"]'}}]}""")
        assertEquals(1, GkdRuleDocument.load(root).models.size)
        assertEquals(root, GkdRuleDocument.replace(root, emptyList()) { false })
    }

    @Test fun detailedCustomEditRoundTripsCategoryScopesActionsAndLimits() {
        val root = doc("""{key:7,name:'开屏广告-edit',rules:[{key:1,_sheepskip:{id:'editable',source:'USER',type:'splash',category:'SPLASH',note:'原备注'},
            matches:['[text="dialog"]','[vid="close"]'],excludeMatches:'[text="buy"]',
            excludeAllMatches:['[text="legal"]'],activityIds:['.MainActivity'],matchTime:9000,matchDelay:300,
            action:'clickCenter',actionMaximum:2,actionCd:1500,actionDelay:120,resetMatch:'activity'}]}""")
        val target = GkdRuleDocument.load(root).models.single()
        val initial = GkdRuleDocument.customEdit(target)
        assertEquals("[vid=\"close\"]", initial.targets)
        assertEquals("[text=\"buy\"]", initial.excludeMatches)
        assertEquals(".MainActivity", initial.activityIds)
        assertEquals("clickCenter", initial.action)
        val updated = GkdRuleDocument.changeCustom(root, target, initial.copy(
            note = "新备注", skipType = "segment_ad", targets = "[desc*=\"dismiss\"]",
            excludeMatches = "[text*=\"购买\"]", excludeAllMatches = "[text*=\"会员\"]",
            activityIds = ".PayActivity", matchTime = "12000", matchDelay = "500",
            actionMaximum = "3", actionCd = "2000", delay = "250", action = "swipe",
            swipeDirection = "down", swipeDuration = "600", resetMatch = "match"))
        val saved = GkdRuleDocument.load(updated).models.single()
        val edit = GkdRuleDocument.customEdit(saved)
        assertEquals("新备注", saved.note)
        assertEquals("segment_ad", saved.skipType)
        assertEquals(RuleCategory.INAPP, saved.category)
        assertEquals("[desc*=\"dismiss\"]", edit.targets)
        assertEquals("[text*=\"购买\"]", edit.excludeMatches)
        assertEquals("[text*=\"会员\"]", edit.excludeAllMatches)
        assertEquals(".PayActivity", edit.activityIds)
        assertEquals("12000", edit.matchTime)
        assertEquals("500", edit.matchDelay)
        assertEquals("3", edit.actionMaximum)
        assertEquals("2000", edit.actionCd)
        assertEquals("250", edit.delay)
        assertEquals("swipe", edit.action)
        assertEquals("down", edit.swipeDirection)
        assertEquals("600", edit.swipeDuration)
        assertEquals("match", edit.resetMatch)
        val native = GkdRuleDocument.parse(saved.nativeRuleJson!!)
        assertTrue(native["swipeArg"]!!.jsonObject["start"].toString().contains("0.15"))
        assertTrue(native["swipeArg"]!!.jsonObject["end"].toString().contains("0.85"))
    }

    @Test fun editingOneEntryKeepsItsPositionAndUntouchedSiblings() {
        val root = doc(group)
        val loaded = GkdRuleDocument.load(root)
        val target = loaded.models.first { it.key == 1 }
        val next = GkdRuleDocument.replace(root, listOf(target)) { it.id == target.id }
        val before = root["apps"]!!.jsonArray.single().jsonObject["groups"]!!.jsonArray.single().jsonObject
        val after = next["apps"]!!.jsonArray.single().jsonObject["groups"]!!.jsonArray.single().jsonObject
        assertEquals(before["rules"]!!.jsonArray[0], after["rules"]!!.jsonArray[0])
        assertEquals(before["rules"]!!.jsonArray[2], after["rules"]!!.jsonArray[2])
        assertEquals(listOf(0, 1, 2), GkdRuleDocument.load(next).subscription.apps.single().groups.single().rules.map { it.key })
    }

    @Test fun globalNativeRulesAreNotDroppedByLocalEdits() {
        val root = GkdRuleDocument.parse("""{id:-2,name:'local',version:1,globalGroups:[{key:0,name:'开屏广告-global',matchAnyApp:false,
            apps:[{id:'app.test',enable:true}],rules:[{key:1,matches:'[text="skip"]',actionMaximum:0}]}]}""")
        val model = GkdRuleDocument.load(root).models.single()
        assertEquals("", model.pkg)
        val next = GkdRuleDocument.replace(root, listOf(model)) { true }
        assertEquals(1, GkdRuleDocument.load(next).subscription.globalGroups.single().rules.size)
        assertEquals(false, GkdRuleDocument.load(next).subscription.globalGroups.single().matchAnyApp)
    }

    @Test fun invalidOrDuplicateDefinitionsFailBeforeReplacement() {
        assertThrows(IllegalArgumentException::class.java) { GkdRuleDocument.load(doc("""{key:0,name:'bad',rules:'[unknownAttr=true]'}""")) }
        assertThrows(IllegalArgumentException::class.java) { GkdRuleDocument.load(doc("""{key:0,name:'dup',rules:[{key:1,matches:'[text="a"]'},{key:1,matches:'[text="b"]'}]}""")) }
        assertThrows(IllegalArgumentException::class.java) { GkdRuleDocument.fromModels(listOf(
            Rule("blind", RuleSource.USER, RuleCategory.POPUP, "app.test", "[text=\"a\"]", coordPoint = .9f to .1f))) }
    }

    @Test fun mergePreservesUnknownNativeFieldsAndRejectsGroupKeyCollisions() {
        val original = doc(group, "customRoot:42,")
        val incoming = doc("""{key:8,name:'new',futureField:{keep:1},rules:[{matches:'[text="new"]'}]}""")
        val merged = GkdRuleDocument.merge(original, incoming)
        assertEquals(original["customRoot"], merged["customRoot"])
        assertEquals(2, GkdRuleDocument.load(merged).subscription.apps.single().groups.size)
        val repeated = GkdRuleDocument.merge(merged, incoming)
        assertEquals(merged, repeated)
        val conflict = doc("""{key:7,name:'different',rules:'[text="wrong"]'}""")
        assertThrows(IllegalArgumentException::class.java) { GkdRuleDocument.merge(original, conflict) }
        assertEquals(3, GkdRuleDocument.load(original).subscription.apps.single().groups.single().rules.size)
    }

    @Test fun deletingBoundPredecessorMustNotUnlockRemainingSuccessor() {
        val root = doc(group)
        assertThrows(IllegalArgumentException::class.java) {
            GkdRuleDocument.replace(root, emptyList()) { it.key == 0 }
        }
        val next = GkdRuleDocument.replace(root, emptyList()) { it.key in listOf(0, 1) }
        assertEquals(listOf(2), GkdRuleDocument.load(next).subscription.apps.single().groups.single().rules.map { it.key })
    }

    @Test fun storeHasNoShortFormatWriterAndPropagatesMigrationFailure() {
        val source = File("src/main/java/com/sheepskip/app/data/Store.kt").readText()
        assertFalse(source.contains("fun ruleToGkdJson"))
        assertFalse(source.contains("fun newLocalRuleDocument"))
        val save = source.substringAfter("private fun saveLocalRules(").substringBefore("private fun writeLocalRuleDocument")
        assertTrue(save.contains("GkdRuleDocument.replace"))
        assertFalse(save.contains("catch ("))
        assertTrue(source.contains("gkd_local.pre-native.json"))
        assertTrue(source.contains("localRulesError.value = e.message"))
        val backup = File("src/main/java/com/sheepskip/app/data/RuleBackup.kt").readText()
        assertTrue(backup.contains("put(\"rules\", native.document)"))
        assertFalse(backup.contains("fun ruleToJson"))
        assertTrue(backup.contains("store.importNativeRules(checkNotNull(parsed.nativeRulesText), parsed.damagedGroups, issues)"))
        val ui = File("src/main/java/com/sheepskip/app/ui/pages/RulesPage.kt").readText()
        assertTrue(ui.contains("RuleBackup.applyBackup(context, checked, settings, store, repo)"))
        assertTrue(ui.contains("p?.hasData == true"))
        assertFalse(ui.contains("acceptPartial"))
    }
}
