package com.sheepskip.app.engine

import com.sheepskip.app.data.LearnCandidate
import org.junit.Assert.*
import org.junit.Test

class LearnedRuleFactoryTest {
    private val sample = LearnCandidate("demo.app", "Demo", "demo.app.Home", "关闭", null,
        null, null, "android.widget.Button", intArrayOf(1,2,3,4), null, 0, 101L,
        strategy = LearnStrategy.TEXT, step = 1, batch = 100L)

    private fun chainSamples() = listOf(sample.copy(text="广告菜单",skipType="segment_ad"),
        sample.copy(time=102L,step=2,text="另一广告菜单",skipType="segment_ad"),
        sample.copy(time=103L,step=3,text="不感兴趣",skipType="segment_ad"))
    private fun chainEdits(samples: List<LearnCandidate>) = samples.map {
        GkdRuleDocument.customEdit(GkdRuleDocument.load(GkdRuleDocument.fromModels(listOf(LearnedRuleFactory.create(it)))).models.single())
    }

    @Test fun explicitRecordingChainUsesNativeAlternativePrerequisitesAndPreservesFields() {
        val samples=chainSamples()
        val edits=chainEdits(samples).mapIndexed { index, edit -> if(index==0)
            edit.copy(contextMatches="[text=\"广告\"]",actionMaximum="",actionCd="1200") else edit }
        val document=LearnedRuleFactory.chain(samples,edits,listOf(emptySet(),emptySet(),setOf(0,1)),"信息流广告")
        val loaded=GkdRuleDocument.load(document)
        assertEquals(1,loaded.subscription.apps.single().groups.size)
        assertEquals(listOf(0,1,2),loaded.models.map { it.key })
        assertEquals(listOf(0,1),loaded.models[2].preKeys)
        assertEquals(listOf(samples.first().activity),loaded.models[0].activityIds)
        assertEquals(listOf("[text=\"广告\"]"),loaded.models[0].contextSelectors)
        assertEquals(1200L,loaded.models[0].nativeActionCdMs)
        assertEquals(samples.first().tap,loaded.models[0].learnedTap)
        val catalog=GkdExecutionCatalog(emptyList(),emptyList(),li.gkd.app.rule.RuleRuntime(now={10000L}),
            {null},{_,_->true},nativeDocuments=listOf(loaded))
        val rules=catalog.summary(sample.pkg).appIdToRules.getValue(sample.pkg)
        assertEquals(loaded.models.map { it.id }, rules.map { catalog.identities[it]?.id })
        assertEquals(li.gkd.app.rule.RuleStatus.PrerequisitePending,rules[2].status)
        rules[1].trigger()
        assertEquals(li.gkd.app.rule.RuleStatus.Ready,rules[2].status)
        assertTrue(GkdRuleDocument.load(GkdRuleDocument.fromModels(loaded.models)).models.all { it.groupName=="多步录制-信息流广告" })
    }

    @Test fun removeErroneousMiddleStepBridgesDependenciesWithoutChangingKeptIdentities() {
        val samples = chainSamples()
        val before = LearnedRuleFactory.chain(samples, chainEdits(samples), listOf(emptySet(), setOf(0), setOf(1)), "信息流")
        val original = GkdRuleDocument.load(before).models
        val links = GkdRuleDocument.withoutChainStep(listOf(emptySet(), setOf(0), setOf(1)), 1)
        assertEquals(listOf(emptySet<Int>(), setOf(0)), links)
        val after = GkdRuleDocument.editVisualChain(before,
            listOf(original[0], original[2]).map(GkdRuleDocument::customEdit), links, listOf(0, 2))
        val persisted = GkdRuleDocument.load(GkdRuleDocument.replaceVisualChain(before, before, after)).models
        assertEquals(listOf(original[0].id, original[2].id), persisted.map { it.id })
        assertEquals(listOf(0, 1), persisted.map { it.key })
        assertEquals(listOf(0), persisted[1].preKeys)
        assertEquals(original[2].creationTime, persisted[1].creationTime)
        val single = GkdRuleDocument.editVisualChain(after, listOf(GkdRuleDocument.customEdit(persisted[1])),
            listOf(emptySet()), listOf(1))
        assertEquals(1, GkdRuleDocument.load(GkdRuleDocument.replaceVisualChain(after, after, single)).models.size)
        assertEquals(listOf(setOf<Int>(), setOf(0)), GkdRuleDocument.withoutChainStep(
            listOf(emptySet(), setOf(0), setOf(1)), 0))
    }

    @Test fun unlimitedInformationFlowChainRepeatsAfterCooldownWithoutLeavingThePage() {
        val samples=chainSamples()
        val edits=chainEdits(samples).map { it.copy(skipType="segment_ad",resetMatch="match",actionMaximum="") }
        val loaded=GkdRuleDocument.load(LearnedRuleFactory.chain(samples,edits,listOf(emptySet(),setOf(0),setOf(1)),"信息流"))
        var now=10000L
        val runtime=li.gkd.app.rule.RuleRuntime(now={now})
        val catalog=GkdExecutionCatalog(emptyList(),emptyList(),runtime,{null},{_,_->true},nativeDocuments=listOf(loaded))
        val rules=catalog.summary(sample.pkg).appIdToRules.getValue(sample.pkg)
        assertTrue(loaded.models.all { it.skipType=="segment_ad" && it.resetMatch=="match" && it.nativeActionMaximum==null })
        repeat(4) {
            for(rule in rules) {
                assertEquals(li.gkd.app.rule.RuleStatus.Ready,rule.status)
                rule.trigger()
            }
            now+=1100L
        }
    }

    @Test fun chainRefusesCrossRecordingPackagesCyclesAndSingleSteps() {
        val samples=chainSamples();val edits=chainEdits(samples)
        fun rejected(items:List<LearnCandidate>, links:List<Set<Int>>) = assertThrows(IllegalArgumentException::class.java) {
            LearnedRuleFactory.chain(items,edits.take(items.size),links,"test")
        }
        rejected(samples.take(1),listOf(emptySet()))
        rejected(samples.toMutableList().also {it[1]=it[1].copy(batch=999)},listOf(emptySet(),setOf(0),setOf(1)))
        rejected(samples.toMutableList().also {it[1]=it[1].copy(pkg="other.app")},listOf(emptySet(),setOf(0),setOf(1)))
        rejected(samples,listOf(emptySet(),setOf(1),setOf(1)))
        rejected(samples,listOf(setOf(1),emptySet(),setOf(1)))
        rejected(samples.reversed(),listOf(emptySet(),setOf(0),setOf(1)))
        rejected(samples.toMutableList().also {it[1]=it[1].copy(step=1)},listOf(emptySet(),setOf(0),setOf(1)))
    }

    @Test fun chainReopensEditsAsOneGroupAndRejectsStaleReplacementAndOrphanDeletion() {
        val samples=chainSamples();val edits=chainEdits(samples);val links=listOf(emptySet<Int>(),setOf(0),setOf(1))
        val before=LearnedRuleFactory.chain(samples,edits,links,"关闭广告")
        val models=GkdRuleDocument.load(before).models
        val after=GkdRuleDocument.editVisualChain(before,models.mapIndexed {index,r->
            GkdRuleDocument.customEdit(r).let {if(index==1) it.copy(delay="250",note="菜单确认") else it}
        },listOf(emptySet(),setOf(0),setOf(0,1)))
        val changed=GkdRuleDocument.replaceVisualChain(before,before,after)
        assertEquals("菜单确认",GkdRuleDocument.load(changed).models[1].note)
        assertEquals(listOf(0,1),GkdRuleDocument.load(changed).models[2].preKeys)
        assertThrows(IllegalArgumentException::class.java) {GkdRuleDocument.replaceVisualChain(changed,before,after)}
        assertThrows(IllegalArgumentException::class.java) {GkdRuleDocument.changeCustom(before,models.first(),null)}
        assertTrue(GkdRuleDocument.load(GkdRuleDocument.replaceVisualChain(before,before,null)).models.isEmpty())
    }

    @Test fun generatedChainCommitsOnlyAcknowledgedActionsAndDisabledFirstStepStaysBound() = kotlinx.coroutines.runBlocking {
        val samples=chainSamples().take(2)
        val document=GkdRuleDocument.load(LearnedRuleFactory.chain(samples,chainEdits(samples),listOf(emptySet(),setOf(0)),"双步"))
        suspend fun execute(success: Boolean, disabled: Boolean = false): List<Int?> {
            val catalog=GkdExecutionCatalog(emptyList(),emptyList(),li.gkd.app.rule.RuleRuntime(now={10000L}),
                {null},{_,r-> !disabled || r.key!=0},nativeDocuments=listOf(document))
            val actions=arrayListOf<Int?>()
            val nodes=object:li.gkd.app.matching.query.RuleQueryNodes<Int> {
                override suspend fun root()=1
                override fun appId(node:Int)=sample.pkg
                override suspend fun refresh(node:Int)=node
                override suspend fun match(rule:li.gkd.app.rule.ResolvedRule,node:Int)=node
                override suspend fun perform(rule:li.gkd.app.rule.ResolvedRule,node:Int):li.gkd.app.model.ActionResult {
                    actions.add(rule.key)
                    return li.gkd.app.model.ActionResult("clickNode",success)
                }
            }
            li.gkd.app.matching.query.queryRules(
                li.gkd.app.matching.MatchWork(1,li.gkd.app.matching.input.MatchTimingPolicy(),li.gkd.app.matching.diagnostics.MatchDiagnostics()){true},
                li.gkd.app.matching.ForegroundRuleSnapshot(li.gkd.app.rule.TopActivity(sample.pkg),false,catalog.summary(sample.pkg)),nodes,
                null,false,{true},{_,_,_->fail("No invented delay")},{},{r,_,_->r.trigger()})
            return actions
        }
        assertEquals(listOf(0),execute(false))
        assertEquals(listOf(0,1),execute(true))
        assertEquals(emptyList<Int>(),execute(true,disabled=true))
    }

    @Test fun chainPreservesCreationAndDoesNotConsumeUnrelatedGroupsOnReplaceOrDelete() {
        val samples=chainSamples().mapIndexed {index,c->c.copy(time=1797568800000L+index)}
        val document=LearnedRuleFactory.chain(samples,chainEdits(samples),listOf(emptySet(),setOf(0),setOf(1)),"广告")
        val models=GkdRuleDocument.load(document).models
        assertEquals(samples.map {it.time},models.map {it.creationTime})
        val other=GkdRuleDocument.fromModels(listOf(LearnedRuleFactory.create(sample.copy(time=1797568900000L))))
        val root=GkdRuleDocument.merge(other,document)
        val changed=GkdRuleDocument.editVisualChain(document,models.map {GkdRuleDocument.customEdit(it).copy(note="已核对")},
            listOf(emptySet(),setOf(0),setOf(1)))
        val replaced=GkdRuleDocument.replaceVisualChain(root,document,changed)
        val originalOther=GkdRuleDocument.load(other).models.single()
        assertEquals(originalOther.nativeRuleJson,GkdRuleDocument.load(replaced).models.single {it.id==originalOther.id}.nativeRuleJson)
        assertEquals(listOf(originalOther.id),GkdRuleDocument.load(GkdRuleDocument.replaceVisualChain(replaced,changed,null)).models.map {it.id})
        assertThrows(IllegalArgumentException::class.java) {GkdRuleDocument.editVisualChain(root,
            models.map(GkdRuleDocument::customEdit),listOf(emptySet(),setOf(0),setOf(1)))}
        assertThrows(IllegalArgumentException::class.java) {GkdRuleDocument.replaceVisualChain(root,document,root)}
    }

    @Test fun editingChainKeepsQuotaResetExclusionsAndRejectsInvalidSelectorsAndLinks() {
        val samples=chainSamples()
        val before=LearnedRuleFactory.chain(samples,chainEdits(samples),listOf(emptySet(),setOf(0),setOf(1)),"广告")
        val edits=GkdRuleDocument.load(before).models.map(GkdRuleDocument::customEdit)
        val requested=edits.toMutableList().also {it[1]=it[1].copy(actionMaximum="2",resetMatch="app",
            excludeMatches="[text=\"保留\"]",contextMatches="[text=\"广告\"]",targets="[text=\"关闭推荐\"]")}
        val after=GkdRuleDocument.editVisualChain(before,requested,listOf(emptySet(),setOf(0),setOf(0,1)))
        val rule=GkdRuleDocument.load(after).models[1]
        assertEquals(2,rule.nativeActionMaximum)
        assertEquals("app",rule.resetMatch)
        assertEquals(listOf("[text=\"广告\"]"),rule.contextSelectors)
        assertTrue(rule.nativeRuleJson.orEmpty().contains("关闭推荐"))
        assertEquals("[text=\"保留\"]",GkdRuleDocument.customEdit(rule).excludeMatches)
        assertThrows(IllegalArgumentException::class.java) {GkdRuleDocument.editVisualChain(before,edits,listOf(emptySet(),setOf(2),setOf(0)))}
        assertThrows(IllegalArgumentException::class.java) {GkdRuleDocument.editVisualChain(before,
            edits.toMutableList().also {it[1]=it[1].copy(targets="[text=")},listOf(emptySet(),setOf(0),setOf(1)))}
    }

    @Test fun stableUnqualifiedResourceIdUsesNativeExactIdSelector() {
        val sample = this.sample.copy(text = null, viewId = "feedbackHotClick", vid = null,
            strategy = LearnStrategy.AUTO)
        val rule = LearnedRuleFactory.create(sample)
        assertTrue(rule.valid)
        assertTrue(rule.matchSelector.orEmpty().startsWith("[id=\"feedbackHotClick\"]"))
        assertFalse(rule.matchSelector.orEmpty().contains("[vid="))

        val qualified = LearnedRuleFactory.create(sample.copy(viewId = "demo.app:id/close_button", vid = null))
        assertTrue(qualified.matchSelector.orEmpty().startsWith("[vid=\"close_button\"]"))
        assertTrue(runCatching { LearnedRuleFactory.create(sample.copy(viewId = "0_resource_name_obfuscated")) }.isFailure)
        assertTrue(runCatching { LearnedRuleFactory.create(sample.copy(viewId = "demo.app:id/123", vid = null)) }.isFailure)
        assertTrue(runCatching { LearnedRuleFactory.create(sample.copy(viewId = "demo.app:id/a", vid = null)) }.isFailure)
        assertTrue(runCatching { LearnedRuleFactory.create(sample.copy(viewId = "ab", vid = null)) }.isFailure)
    }

    @Test fun recordedUnqualifiedIdSelectorSurvivesNativeDocumentPersistence() {
        val pkg = "com.tencent.mm"
        val candidate = sample.copy(pkg = pkg, appName = "微信",
            activity = "$pkg.plugin.brandservice.ui.timeline.preload.ui.TmplWebViewMMUI", text = null,
            viewId = "feedbackHotClick", vid = "feedbackHotClick", className = "android.widget.TextView",
            strategy = LearnStrategy.AUTO, skipType = SkipType.SEGMENT_AD.key)
        val learned = LearnedRuleFactory.create(candidate)
        assertTrue(learned.matchSelector.orEmpty().startsWith("[id=\"feedbackHotClick\"]"))
        assertFalse(learned.matchSelector.orEmpty().contains("[vid="))
        val loaded = GkdRuleDocument.load(GkdRuleDocument.fromModels(listOf(learned)))
        val native = loaded.subscription.apps.single().groups.single().rules.single()
        assertEquals(learned.matchSelector, native.matches?.single())
        assertEquals(listOf(candidate.activity), native.activityIds)
        // Detached native attributes: Android reports a plain id, so native getVid is null.
        val tree = com.sheepskip.app.ai.AiSnapshot.parse("""{
            "appId":"com.tencent.mm","nodes":[
                {"id":0,"pid":-1,"attr":{"childCount":1,"index":0}},
                {"id":1,"pid":0,"attr":{"childCount":0,"index":0,"id":"feedbackHotClick",
                    "name":"android.widget.TextView","visibleToUser":true}}
            ]} """)
        val adapter = com.sheepskip.app.ai.AiSnapshotAdapter(tree)
        val target = tree.nodes.last()
        assertNull(checkNotNull(SelectorCache.compile("[vid=\"feedbackHotClick\"]")).match(target, adapter))
        val compiled = loaded.subscription.apps.single().groups.single().compilation.selector(checkNotNull(native.matches).single())
        assertSame(target, compiled.match(target, adapter))
        val foreign = LearnedRuleFactory.create(candidate.copy(viewId = "sdk.vendor:id/close", vid = "close"))
        assertTrue(foreign.matchSelector.startsWith("[id=\"sdk.vendor:id/close\"]"))
    }

    @Test fun exactScopedRule() {
        val rule = LearnedRuleFactory.create(sample)
        assertTrue(rule.valid)
        assertEquals(listOf(sample.activity), rule.activityIds)
        assertTrue(rule.matchSelector.orEmpty().contains("[text=\"关闭\"]"))
        assertEquals(RuleSource.LEARNED, rule.source)
    }

    @Test fun rejectsUnsafeSamples() {
        listOf(sample.copy(batch = 0), sample.copy(step = 0), sample.copy(activity = "other.Home"),
            sample.copy(strategy = LearnStrategy.REGION), sample.copy(strategy = LearnStrategy.TEXT_CONTAINS),
            sample.copy(strategy = LearnStrategy.VIEW_ID, vid = "123"), sample.copy(text = null))
            .forEach { assertTrue(runCatching { LearnedRuleFactory.create(it) }.isFailure) }
    }

    @Test fun deduplicatesOnlySameEvidence() {
        assertTrue(sample.sameSample(sample.copy(time = 102L)))
        assertFalse(sample.sameSample(sample.copy(text = "跳过")))
        assertFalse(sample.sameSample(sample.copy(activity = "demo.app.Other")))
        assertFalse(sample.sameSample(sample.copy(batch = 102L)))
    }

    @Test fun switchingOnlyTheCategoryPublishesEvenForRegionDrafts() {
        val region = sample.copy(strategy = LearnStrategy.REGION, text = null, skipType = SkipType.FULL_AD.key)
        val drafts = kotlinx.coroutines.flow.MutableStateFlow(listOf(region))
        drafts.value = listOf(region.copy(skipType = SkipType.SPLASH.key))
        assertEquals(SkipType.SPLASH.key, drafts.value.single().skipType)
        assertTrue(runCatching { LearnedRuleFactory.create(drafts.value.single()) }.isFailure)
        drafts.value = listOf(region)
        assertEquals(SkipType.FULL_AD.key, drafts.value.single().skipType)
    }

    @Test fun switchingCategoryChangesGeneratedGroupAndWindow() {
        val popup = LearnedRuleFactory.create(sample.copy(skipType = SkipType.FULL_AD.key))
        val splash = LearnedRuleFactory.create(sample.copy(skipType = SkipType.SPLASH.key))
        assertEquals(RuleCategory.POPUP, popup.category)
        assertEquals(0L, popup.matchTimeMs)
        assertEquals(RuleCategory.SPLASH, splash.category)
        assertEquals(10000L, splash.matchTimeMs)
        assertEquals(popup.matchSelector, splash.matchSelector)
    }

    @Test fun allEditableFieldsAndNativeActionsSurviveRuleGeneration() {
        for (kind in listOf(ActionKind.CLICK, ActionKind.CLICK_NODE, ActionKind.CLICK_CENTER,
            ActionKind.LONG_CLICK, ActionKind.LONG_CLICK_NODE, ActionKind.LONG_CLICK_CENTER,
            ActionKind.BACK, ActionKind.SWIPE_ARG)) {
            val rule = LearnedRuleFactory.create(sample.copy(actionKind = kind, swipeDirection = "up",
                skipType = SkipType.UPDATE.key, matchSeconds = 4, maximum = 2, delayMs = 250))
            assertEquals(kind, rule.actionKind)
            assertEquals(4000L, rule.matchTimeMs)
            assertEquals(2, rule.nativeActionMaximum)
            assertEquals(250L, rule.actionDelayMs)
            assertEquals("height * 0.8", rule.swipeStartY)
            assertEquals("height * 0.2", rule.swipeEndY)
            val loaded = GkdRuleDocument.load(GkdRuleDocument.replace(GkdRuleDocument.empty(), listOf(rule)) { false })
            val native = loaded.subscription.apps.single().groups.single().rules.single()
            assertEquals(if (kind == ActionKind.SWIPE_ARG) "swipe" else when (kind) {
                ActionKind.CLICK -> "click"; ActionKind.CLICK_NODE -> "clickNode"; ActionKind.CLICK_CENTER -> "clickCenter"
                ActionKind.LONG_CLICK -> "longClick"; ActionKind.LONG_CLICK_NODE -> "longClickNode"
                ActionKind.LONG_CLICK_CENTER -> "longClickCenter"; else -> "back"
            }, native.action)
        }
    }

    @Test fun doubanCrossDefaultsSurviveSingleDraftConfirmationWithoutChangingTheEvidence() {
        val pkg = "com.douban.frodo"
        val draft = sample.copy(pkg = pkg, activity = "$pkg.group.activity.GroupTopicActivity2", text = null,
            viewId = "$pkg:id/ad_not_interest", className = "android.widget.ImageView", strategy = LearnStrategy.AUTO,
            skipType = "full_ad")
        for (scene in listOf("full_ad", "splash")) {
            assertEquals("segment_ad", LearnedRuleFactory.guessType(null, draft.viewId, null, scene))
            val model = LearnedRuleFactory.fromRecording(draft.copy(skipType = scene))
            val doc = GkdRuleDocument.fromModels(listOf(model))
            val base = GkdRuleDocument.load(doc).models.single()
            val edit = GkdRuleDocument.customEdit(base)
            assertEquals("segment_ad", edit.skipType)
            assertEquals("match", edit.resetMatch)
            val confirmed = GkdRuleDocument.load(GkdRuleDocument.changeCustom(doc, base, edit)).models.single()
            assertEquals("match", confirmed.resetMatch)
            assertEquals(RuleCategory.INAPP, confirmed.category)
            assertTrue(confirmed.matchSelector.contains("[vid=\"ad_not_interest\"]"))
            assertEquals(base.id, confirmed.id)
            val changed = GkdRuleDocument.changeCustom(doc, base, edit.copy(resetMatch = "app"))
            assertEquals("app", GkdRuleDocument.load(changed).models.single().resetMatch)
        }
        assertEquals("full_ad", draft.skipType)
        assertEquals("activity", LearnedRuleFactory.fromSnapshot(draft, 101L).resetMatch)
    }

    @Test fun recordingDefaultsDoNotTurnContentOrGenericCloseButtonsIntoFeedRules() {
        val card = sample.copy(text = null, viewId = "demo.app:id/content_view", strategy = LearnStrategy.AUTO, skipType = "full_ad")
        assertEquals("full_ad", LearnedRuleFactory.fromRecording(card).skipType)
        assertEquals("activity", LearnedRuleFactory.fromRecording(card).resetMatch)
        assertEquals("splash", LearnedRuleFactory.fromRecording(sample.copy(skipType = "splash")).skipType)
        assertEquals("match", LearnedRuleFactory.fromRecording(sample.copy(text = "不感兴趣", skipType = "segment_ad")).resetMatch)
        assertEquals("activity", LearnedRuleFactory.fromSnapshot(sample.copy(skipType = "segment_ad"), 101L).resetMatch)
    }

    @Test fun suggestionsAndTextEditsRemainObservable() {
        assertEquals(SkipType.TEEN.key, LearnedRuleFactory.guessType("青少年模式", null, null, "full_ad"))
        assertEquals(SkipType.UPDATE.key, LearnedRuleFactory.guessType(null, "upgrade_close", null, "full_ad"))
        assertEquals(SkipType.NOTIFY.key, LearnedRuleFactory.guessType(null, null, "关闭通知提示", "full_ad"))
        assertNotEquals(sample, sample.copy(text = "跳过"))
        assertNotEquals(sample, sample.copy(desc = "关闭"))
        assertNotEquals(sample, sample.copy(delayMs = 200))
        assertNotEquals(sample, sample.copy(swipeDirection = "up"))
    }

    @Test fun selectionChangesAreObservable() {
        val selected = sample.copy(strategy = LearnStrategy.VIEW_ID)
        assertNotEquals(sample, selected)
        assertEquals(LearnStrategy.VIEW_ID, selected.strategy)
        assertEquals(LearnStrategy.TEXT, sample.strategy)
        assertNotEquals(sample, sample.copy(actionKind = ActionKind.BACK))
    }
}
