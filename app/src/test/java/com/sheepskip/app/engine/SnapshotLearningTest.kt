package com.sheepskip.app.engine

import com.sheepskip.app.ai.AiSnapshot
import com.sheepskip.app.ai.AiSnapshotNode
import com.sheepskip.app.data.appendSnapshotDraft
import com.sheepskip.app.data.LearnCandidate
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SnapshotLearningTest {
    @Test fun postClickNodeCopiesPersistWithBatchStepAndNeverGuessMissingTarget() {
        val page = tree.copy(nodes = listOf(ad, node(1,880,75,160,90,text="不感兴趣")))
        val selected = SnapshotLearning.draft(page,980,115,1080,2376,false,5000)
            .copy(batch=2000,step=1,clickEventTime=100,clickWindowId=9)
        val target = RecordingNodeEvidence.target(page,selected)
        assertEquals(1,target)
        val entry = RecordingNodeEvidence(2000,1,5000,9,100,5010,page,target)
        val archive = LearningSnapshotStore(temp.root)
        archive.saveRecordingNodes(entry)
        assertEquals(entry,archive.loadRecordingNodes(selected))
        assertThrows(IllegalArgumentException::class.java) { archive.loadRecordingNodes(selected.copy(step=2)) }
        assertThrows(IllegalArgumentException::class.java) { archive.loadRecordingNodes(selected.copy(pkg="other.app")) }
        assertNull(RecordingNodeEvidence.target(page.copy(activityId="app.demo.Next"),selected))
        assertNull(RecordingNodeEvidence.target(page.copy(nodes=listOf(ad)),selected))
        assertNull(RecordingNodeEvidence.target(page.copy(nodes=page.nodes + page.nodes.last().copy(id=2)),selected))
        val incomplete = entry.copy(tree=page.copy(complete=false),targetId=null)
        archive.saveRecordingNodes(incomplete)
        assertFalse(checkNotNull(archive.loadRecordingNodes(selected)).tree.complete)
        val before = temp.root.resolve("recording-nodes-5000.json").readText()
        assertThrows(IllegalArgumentException::class.java) { archive.saveRecordingNodes(entry.copy(targetId=99)) }
        assertEquals(before,temp.root.resolve("recording-nodes-5000.json").readText())
        archive.delete(5000)
        assertNull(archive.loadRecordingNodes(selected))
    }

    @Test fun physicalClicksOnSameNodeKeepOrderButRedeliveredEventDoesNotDuplicate() {
        val page = tree.copy(nodes=listOf(ad,node(1,880,75,160,90,text="关闭")))
        val selected = SnapshotLearning.draft(page,980,115,1080,2376,false,5000)
            .copy(batch=2000,step=1,clickEventTime=100,clickWindowId=9)
        var disk = listOf<LearnCandidate>()
        fun add(item: LearnCandidate) = com.sheepskip.app.data.appendRecordingDraft(item,{disk}) { disk=it }
        assertNotNull(add(selected))
        assertNull(add(selected.copy(step=2,time=5001)))
        assertNotNull(add(selected.copy(step=2,time=5100,clickEventTime=200)))
        assertNotNull(add(selected.copy(step=3,time=5200,clickEventTime=300)))
        assertEquals(listOf(100L,200L,300L),disk.sortedBy { it.step }.map { it.clickEventTime })
        assertEquals(listOf(1,2,3),disk.sortedBy { it.step }.map { it.step })
        val models=disk.sortedBy { it.step }.map { load(LearnedRuleFactory.create(it)).models.single() }
        val chain=LearnedRuleFactory.chain(disk.sortedBy { it.step },models.map(GkdRuleDocument::customEdit),
            listOf(emptySet(),setOf(0),setOf(1)),"真实点击顺序")
        assertEquals(listOf(1),GkdRuleDocument.load(chain).models.last().preKeys)
    }

    @Test fun explicitStepsJoinSameBatchWithoutClickEventAndBuildNativeChain() {
        val page = tree.copy(nodes = listOf(ad, node(1,880,75,160,90,text="不感兴趣")))
        val selected = SnapshotLearning.draft(page,980,115,1080,2376,false,5000)
        SnapshotLearning.verify(page, 1, selected)
        val first = selected.copy(batch=2000,step=1,time=2100,text="关闭",viewId="app.demo:id/close",vid="close")
        val second = LearnedRuleFactory.recordingStep(selected, 2000, "app.demo", 1)
        assertEquals(2000L, second.batch)
        assertEquals(2, second.step)
        assertEquals(5000L, second.time)
        val third = LearnedRuleFactory.recordingStep(selected.copy(time=6000,text="确认关闭"), 2000,"app.demo",2)
        val items = listOf(first,second,third)
        val doc = LearnedRuleFactory.chain(items, items.map { GkdRuleDocument.customEdit(load(LearnedRuleFactory.create(it)).models.single()) },
            listOf(emptySet(),setOf(0),setOf(1)), "逐步选取")
        val rules = GkdRuleDocument.load(doc).models.sortedBy { it.key }
        assertEquals(3, rules.size)
        assertEquals(listOf(0), rules[1].preKeys)
        assertEquals(listOf(1), rules[2].preKeys)
        assertThrows(IllegalArgumentException::class.java) { LearnedRuleFactory.recordingStep(selected,0,"app.demo",1) }
        assertThrows(IllegalArgumentException::class.java) { LearnedRuleFactory.recordingStep(selected,2000,"other.app",1) }
        assertThrows(IllegalArgumentException::class.java) { LearnedRuleFactory.recordingStep(selected,2000,"app.demo",30) }
    }

    @Test fun plainIdSnapshotSelectionAndClickEchoDoNotDuplicateOrConsumeNextStep() {
        val button = node(1,880,75,160,90,clickable=true).let { it.copy(attr=JsonObject(it.attr + ("id" to JsonPrimitive("feedbackHotClick")))) }
        val page = tree.copy(nodes=listOf(ad,button))
        val selected = SnapshotLearning.draft(page,980,115,1080,2376,false,5000)
        SnapshotLearning.verify(page,1,selected)
        assertNull(selected.region)
        assertTrue(LearnedRuleFactory.create(selected).matchSelector.startsWith("[id=\"feedbackHotClick\"]"))
        val picked = LearnedRuleFactory.recordingStep(selected,2000,"app.demo",0)
        var disk = listOf<LearnCandidate>()
        assertNotNull(com.sheepskip.app.data.appendRecordingDraft(picked,{disk}) { disk=it })
        val echo = picked.copy(time=5100,step=2,vid="feedbackHotClick",skipType=SkipType.FULL_AD.key)
        assertNull(com.sheepskip.app.data.appendRecordingDraft(echo,{disk}) { disk=it })
        assertEquals(1,disk.size)
        assertFalse(picked.sameSample(echo.copy(viewId="otherHotClick")))
        assertFalse(picked.sameSample(echo.copy(actionKind=ActionKind.LONG_CLICK)))
        assertFalse(picked.sameSample(echo.copy(batch=3000)))
        val second = LearnedRuleFactory.recordingStep(selected.copy(time=5200,text="确认"),2000,"app.demo",disk.size)
        assertNotNull(com.sheepskip.app.data.appendRecordingDraft(second,{disk}) { disk=it })
        assertEquals(listOf(1,2),disk.sortedBy { it.step }.map { it.step })
    }

    private fun node(id: Int, x: Int, y: Int, w: Int, h: Int, vid: String? = null, text: String? = null,
                     clickable: Boolean = false, visible: Boolean = true) = AiSnapshotNode(id, if (id == 0) -1 else 0, buildJsonObject {
        put("left",x); put("top",y); put("right",x+w); put("bottom",y+h); put("width",w); put("height",h)
        put("name","android.view.View"); put("index",(id - 1).coerceAtLeast(0)); put("childCount",if (id == 0) 1 else 0)
        put("clickable",clickable); put("visibleToUser",visible); put("enabled",true)
        if (vid != null) put("vid",vid)
        if (text != null) put("text",text)
    })
    private val ad = node(0,0,0,1080,2376,"ad_container")
    private val blank = node(1,880,75,160,90)
    private val tree = AiSnapshot("app.demo","app.demo.Home",listOf(ad,blank))
    private fun draft(page: AiSnapshot = tree, force: Boolean = false) = SnapshotLearning.draft(page,980,115,1080,2376,force,111)
    private fun load(rule: Rule) = GkdRuleDocument.load(GkdRuleDocument.fromModels(listOf(rule)))

    @Test fun controlsSurviveCountdownAndHomeAfterDetachment() {
        val window = SnapshotWindow { 2000L }
        assertFalse(window.includeImage)
        window.observe(8,tree.appId,tree.activityId,1000)
        val original = tree.copy(activityId = window.confirm(tree.appId,8),
            nodes = listOf(ad,node(1,880,75,160,90,text="跳过 3秒")))
        val frame = com.sheepskip.app.ai.DirectMarkFrame(original,
            com.sheepskip.app.ai.AiRecordingContext(1,8,1,1000),1080,2376)
        window.observe(9,tree.appId,"app.demo.MainActivity",1900)
        assertNull(frame.bitmap)
        val target = SnapshotLearning.draft(frame.tree,980,115,frame.width,frame.height,false,6000)
        assertEquals("跳过 3秒", target.text)
        SnapshotLearning.verify(frame.tree,1,target)
        assertEquals("app.demo.MainActivity",window.confirm(tree.appId,9))
    }

    @get:org.junit.Rule val temp = org.junit.rules.TemporaryFolder()

    @Test fun reloadAfterLeavingAdAndRecreatingStoreCanVerifyWithoutService() {
        fun capture() {
            val window = SnapshotWindow { 2000L }
            window.observe(8, tree.appId, tree.activityId, 1000)
            val adPage = tree.copy(activityId = window.confirm(tree.appId, 8),
                nodes = listOf(ad, node(1,880,75,160,90,text="跳过 3秒")))
            LearningSnapshotStore(temp.root).save(LearningSnapshot(adPage,1080,2376,1000))
            window.observe(9,tree.appId,"app.demo.MainActivity",1900)
        }
        capture()
        val store = LearningSnapshotStore(temp.root)
        val restored = checkNotNull(store.load())
        val (x,y) = restored.sourcePoint(245f,28.75f,270,594)
        assertEquals(980 to 115, x to y)
        // 92% 宽度，画布高度按原图比例取整；触点来自滚动后的画布局部坐标。
        val enlarged = restored.sourcePoint(980.5f * 994 / 1080, 115.5f * 2187 / 2376, 994, 2187)
        assertEquals(x to y, enlarged)
        assertEquals(1079 to 2375, restored.sourcePoint(993.9f, 2186.9f, 994, 2187))
        assertThrows(IllegalArgumentException::class.java) { restored.sourcePoint(994f, 120f, 994, 2187) }
        val (id, candidate) = restored.select(x,y,6000)
        assertEquals("跳过 3秒", candidate.text)
        assertEquals(120L, candidate.tap.millis)
        store.verifyCurrent(restored,id,candidate) { false }
        assertThrows(IllegalArgumentException::class.java) { store.verifyCurrent(restored,id,candidate) { true } }
        store.save(restored.copy(savedAt = 2000))
        store.verifyCurrent(restored,id,candidate) { false }
        assertEquals(listOf(2000L, 1000L), store.list().map { it.savedAt })
        store.delete(1000)
        assertThrows(IllegalStateException::class.java) { store.verifyCurrent(restored,id,candidate) { false } }
        assertEquals(2000L, LearningSnapshotStore(temp.root).load()!!.savedAt)
        store.delete(2000)
        assertNull(LearningSnapshotStore(temp.root).load())
    }

    @Test fun preexistingDialogWindowIdentitySurvivesTransientSameAppOverlayButNotPageChange() {
        val hint = SnapshotPageHint()
        hint.observe(22837,"com.ct.client","com.ct.client.activity.CommMaskActivity",100,1000)
        hint.observe(22838,"com.ct.client",null,110,1010)
        hint.observe(22839,"com.ct.client",null,120,1020)
        assertEquals("com.ct.client.activity.CommMaskActivity",hint.forWindow("com.ct.client",22838,1100)?.activity)
        assertNull(hint.forWindow("other.app",22838,1100))
        assertNull(hint.forWindow("com.ct.client",22838,121001))
        hint.observe(22842,"com.ct.client","com.ct.client.activity.MainActivity",130,1110)
        assertNull(hint.forWindow("com.ct.client",22838,1120))
        hint.clear()
        assertNull(hint.forWindow("com.ct.client",22842,1120))
    }

    @Test fun financialDialogUsesTheSameWindowHandoffAsOrdinaryApps() {
        for (pkg in listOf("com.chinatelecom.bestpayclient", "app.demo")) {
            val activity = "$pkg.MainActivity"
            val hint = SnapshotPageHint()
            hint.observe(1,pkg,activity,1000)
            hint.observe(2,pkg,null,1100)
            val session = SnapshotWindow { 1200L }
            session.attach(hint.current(),hint.forWindow(pkg,1,1200))
            assertEquals(activity,session.confirm(pkg,2) { it == 2 })
            assertNull(session.confirm("other.app",2) { true })
            assertNull(session.confirm(pkg,3) { true })
        }
    }

    @Test fun stableUniqueSkipNeedsNoInventedSecondMarkerButRegionsStillDo() {
        val plain = tree.copy(nodes = listOf(node(0,0,0,1080,2376),
            node(1,880,75,160,90,"tvSkip","跳过",clickable=true)))
        val frame = LearningSnapshot(plain,1080,2376,1000)
        val (id, item) = frame.select(980,115,2000)
        assertTrue(item.conditions.isEmpty())
        val rule = load(LearnedRuleFactory.fromSnapshot(item,1000)).models.single()
        SnapshotLearning.verify(plain,id,rule)
        assertTrue(rule.matchSelector.contains("tvSkip"))
        assertTrue(rule.matchSelector.contains("跳过"))
        assertEquals(listOf(tree.activityId),rule.activityIds)
        val broad = rule.copy(matchSelector="[visibleToUser=true]").also { it.compile() }
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(plain,id,broad) }
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(plain.copy(complete=false),id,rule) }
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(plain.copy(nodes=plain.nodes +
            plain.nodes.last().copy(id=2)),id,rule) }
        val blankPage = tree.copy(nodes=listOf(node(0,0,0,1080,2376),blank))
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(blankPage,1,draft(blankPage)) }
    }

    @Test fun unknownOrdinaryIdentityDoesNotSuppressAnOtherwiseSafePicture() {
        val frame = LearningSnapshot(tree.copy(activityId=null),1080,2376,1000)
        val png = java.io.ByteArrayOutputStream().also { out ->
            javax.imageio.ImageIO.write(java.awt.image.BufferedImage(1080,2376,java.awt.image.BufferedImage.TYPE_INT_RGB),"png",out)
        }.toByteArray()
        val archive = LearningSnapshotStore(temp.root)
        archive.save(frame)
        archive.attachScreenshot(frame,png)
        assertArrayEquals(png,archive.load(1000)!!.screenshotBytes())
        assertThrows(IllegalStateException::class.java) { archive.load(1000)!!.select(980,115,2000) }
    }

    @Test fun recordingHistoryRemainsIndependentOfDraftRemovalAndRules() {
        val archive = LearningSnapshotStore(temp.root)
        val item = draft().copy(time=2000,batch=1000,step=2)
        val rule = load(LearnedRuleFactory.create(item)).models.single()
        archive.saveRecording(item,rule)
        val entry = archive.list().single()
        assertTrue(entry.recording)
        assertEquals(rule.id, entry.recordingRuleId)
        assertEquals(2000L,entry.savedAt)
        val restored = archive.loadRecording(2000)!!
        assertEquals(2,restored.step)
        assertEquals(1000L,restored.batch)
        assertEquals(rule.id,GkdRuleDocument.load(restored.document).models.single().id)
        assertNull(archive.load(2000))
        assertEquals(1,LearningSnapshotStore(temp.root).list().size)
        archive.delete(2000)
        assertTrue(archive.list().isEmpty())
    }

    @Test fun explicitFinancialCaptureAllowsPaymentPagesButStillRequiresIdentityForRules() {
        val own = "com.sheepskip.app"
        val bank = "com.shengjingbank.mobile.cust"
        val home = "com.csii.iap.ui.HomeActivity"
        for ((pkg, activity) in listOf(bank to home, "cmb.pb" to "cmb.pb.SplashActivity", bank to "$bank.HomeActivity",
            bank to "$bank.PaymentActivity", bank to "$bank.TransferActivity", bank to "$bank.VerifyActivity")) {
            assertTrue(com.sheepskip.app.SkipService.learningPageAllowed(pkg, activity, own))
            val page = tree.copy(appId = pkg, activityId = activity)
            val frame = LearningSnapshot(page,1080,2376,1000)
            LearningSnapshotStore(temp.root).save(frame)
            val candidate = draft(page)
            assertEquals(listOf(activity), LearnedRuleFactory.create(candidate).activityIds)
            SnapshotLearning.verify(page, 1, candidate)
            val window = SnapshotWindow { 2000L }
            window.observe(8,pkg,activity,1000)
            assertEquals(activity,window.confirm(pkg,8))
        }
        for ((pkg, activity) in listOf(bank to "$home.Alias", "app.demo" to "other.Home")) {
            assertFalse(com.sheepskip.app.SkipService.learningPageAllowed(pkg, activity, own))
            assertThrows(IllegalArgumentException::class.java) {
                LearningSnapshot(tree.copy(appId = pkg,activityId = activity),1080,2376,2000).validate()
            }
        }
        val unknown = LearningSnapshot(tree.copy(appId = bank, activityId = null),1080,2376,2000)
        unknown.validate()
        assertThrows(IllegalStateException::class.java) { unknown.select(980,115,2100) }
    }

    @Test fun financialSnapshotDoesNotRequirePromotionOrCouponKeywords() {
        for (label in listOf("公告", "普通页面", "请输入验证码", "支付密码", "确认转账")) {
            val page = tree.copy(appId="com.chinatelecom.bestpayclient",
                activityId="com.chinatelecom.bestpayclient.PayActivity",
                nodes=listOf(node(0,0,0,1080,2376,text=label),node(1,880,75,160,90,text="关闭")))
            LearningSnapshot(page,1080,2376,1000).validate()
            // Text labels are capturable; actual editable/password controls are masked by traversal.
            assertNotNull(SnapshotLearning.pick(page,980,115,1080,2376,false))
        }
    }

    @Test fun newerConfirmedWindowBeatsAnOlderDialogHintAndProtectionClearsIt() {
        val hint = SnapshotPageHint()
        val confirmed = SnapshotRoot(tree.appId, 8, tree.activityId!!, 1000)
        hint.observe(7, tree.appId, tree.activityId, 800, 900)
        assertEquals(confirmed, hint.current(confirmed))
        hint.observe(9, tree.appId, null, 850, 1050)
        assertEquals(9, hint.current(confirmed)?.window)
        assertEquals(900L, hint.current()?.at) // A dialog cannot extend the original page's lifetime.
        hint.clear()
        hint.observe(9, tree.appId, tree.activityId, 840, 1100)
        assertNull(hint.current())
        hint.observe(10, tree.appId, null, 950, 1150)
        assertNull(hint.current())
    }

    @Test fun existingMobileHomeDialogCanBeCapturedWithoutAnotherActivityEvent() {
        val pkg = "com.greenpoint.android.mc10086.activity"
        val activity = "com.mc10086.cmcc.view.tabs.AppTabFragment"
        val hint = SnapshotPageHint()
        hint.observe(21, pkg, activity, 800)
        hint.observe(22, pkg, null, 850)
        val session = SnapshotWindow { 1000L }
        session.attach(hint.current())
        assertNull(session.confirm(pkg, 21) { true })
        assertNull(session.confirm(pkg, 22) { false })
        assertEquals(activity, session.confirm(pkg, 22) { true })
        val direct = SnapshotWindow { 1000L }
        direct.observe(21, pkg, activity, 800)
        direct.observe(22, pkg, null, 850)
        assertEquals(activity, direct.confirm(pkg, 22))
        val page = tree.copy(appId = pkg, activityId = activity)
        LearningSnapshot(page,1080,2376,1000).validate()
        SnapshotLearning.verify(page, 1, draft(page))
        hint.clear()
        hint.observe(22, pkg, null, 900)
        assertNull(hint.current())
        hint.observe(23, pkg, "outside.PaymentActivity", 950)
        assertEquals("outside.PaymentActivity",hint.current()?.activity)
        hint.observe(24, "com.other.bank", "outside.MainActivity", 960)
        assertEquals("com.other.bank",hint.current()?.pkg)
        assertNull(hint.forWindow(pkg,23,1000))
    }

    @Test fun lateImageAttachesToItsSnapshotEvenAfterANewerCapture() {
        val store = LearningSnapshotStore(temp.root)
        val first = LearningSnapshot(tree,1080,2376,1000)
        store.save(first)
        store.save(first.copy(savedAt = 2000))
        val png = java.io.ByteArrayOutputStream().also { out ->
            javax.imageio.ImageIO.write(java.awt.image.BufferedImage(1080,2376,java.awt.image.BufferedImage.TYPE_INT_RGB), "png", out)
        }.toByteArray()
        val state = com.sheepskip.app.ui.pages.SnapshotListState()
        val revision = LearningSnapshotStore.revision
        kotlinx.coroutines.runBlocking { state.refresh(revision.value) { store.list() } }
        val before = checkNotNull(state.entries(revision.value))
        store.attachScreenshot(first,png)
        assertNull(state.entries(revision.value))
        kotlinx.coroutines.runBlocking { state.refresh(revision.value) { store.list() } }
        assertEquals(before, state.entries(revision.value))
        assertArrayEquals(png,store.load(1000)!!.screenshotBytes())
        assertNull(store.load(2000)!!.screenshotPng)
        val source = java.io.File("src/main/java/com/sheepskip/app/SkipService.kt").readText()
            .substringAfter("private fun captureLearningFrame(").substringBefore("internal fun markedEvidenceAllowed(")
        assertTrue(source.contains("archive.load(savedAt)"))
        assertFalse(source.contains("archive.load()"))
    }

    @Test fun reselectingOneSnapshotKeepsItsFirstSaveTimeAndNeverReplacesAnotherSource() {
        val sample = draft()
        fun snapshot(at: Long, selection: Long) = LearnedRuleFactory.fromSnapshot(sample.copy(time = selection), at)
        val recording = LearnedRuleFactory.create(sample)
        val manual = recording.copy(id = "user:${sample.pkg}:${sample.time}", source = RuleSource.USER)
        val first = snapshot(101, 201)
        val other = snapshot(102, 201)
        var doc = GkdRuleDocument.fromModels(listOf(recording, manual))
        doc = GkdRuleDocument.upsertLocal(doc, first, 301)
        doc = GkdRuleDocument.upsertLocal(doc, other, 302)
        val replacement = snapshot(101, 203).copy(note = "第二次选点")
        assertEquals(first.id, replacement.id)
        doc = GkdRuleDocument.upsertLocal(doc, replacement, 303)
        val rows = GkdRuleDocument.load(doc).models
        assertEquals(4, rows.size)
        val sorted = com.sheepskip.app.ui.pages.customByPackage(rows.filter { it.source == RuleSource.USER },
            rows.filter { it.source == RuleSource.LEARNED }).getValue(sample.pkg)
        assertEquals(listOf(other.id,first.id),sorted.take(2).map { it.id })
        assertEquals(listOf(302L,301L),sorted.take(2).map { it.creationTime })
        assertEquals("第二次选点",sorted[1].note)
        val edit = GkdRuleDocument.customEdit(sorted[1]).copy(note = "修改备注")
        val editedDoc = GkdRuleDocument.changeCustom(doc, sorted[1], edit)
        val editedRow = GkdRuleDocument.load(editedDoc).models.single { it.id == first.id }
        assertEquals(301L, editedRow.createdAt)
        assertEquals("修改备注", editedRow.note)
        assertEquals(recording.note,rows.single { it.id == recording.id }.note)
        assertEquals(manual.note,rows.single { it.id == manual.id }.note)
        assertNull(recording.creationTime)
        val legacy = recording.copy(id = "learned:${sample.pkg}:${System.currentTimeMillis()}")
        assertEquals(legacy.id.substringAfterLast(':').toLong(),legacy.creationTime)
    }

    @Test fun unchangedSnapshotListIsReadOnceAcrossEditorReturns() = kotlinx.coroutines.runBlocking {
        val store = LearningSnapshotStore(temp.root)
        repeat(10) { store.save(LearningSnapshot(tree,1080,2376,1000L + it)) }
        val state = com.sheepskip.app.ui.pages.SnapshotListState()
        var listings = 0
        suspend fun enterList(): List<LearningSnapshotStore.Entry> {
            val revision = LearningSnapshotStore.revision.value
            if (listings > 0) assertNotNull(state.entries(revision))
            state.refresh(revision) {
                listings++
                store.list()
            }
            return checkNotNull(state.entries(revision))
        }
        val first = enterList()
        assertEquals(10, first.size)
        repeat(5) {
            assertNotNull(store.load(first[4].savedAt))
            assertEquals(first, enterList())
        }
        assertEquals("list reads including initial open", 1, listings)
    }

    @Test fun snapshotListRefreshesAfterWritesAndRejectsOutdatedResults() = kotlinx.coroutines.runBlocking {
        val store = LearningSnapshotStore(temp.root)
        val other = LearningSnapshotStore(temp.root)
        val state = com.sheepskip.app.ui.pages.SnapshotListState()
        val revision = LearningSnapshotStore.revision
        suspend fun refresh(): List<LearningSnapshotStore.Entry> {
            state.refresh(revision.value) { store.list() }
            return checkNotNull(state.entries(revision.value))
        }
        assertNull(state.entries(revision.value))
        assertTrue(refresh().isEmpty())
        state.refresh(revision.value) { error("empty list must also be cached") }
        val first = LearningSnapshot(tree,1080,2376,1000)
        other.save(first)
        val oldRevision = revision.value
        assertNull(state.entries(oldRevision))
        state.refresh(oldRevision) {
            store.list().also { other.save(first.copy(savedAt = 2000)) }
        }
        assertNull(state.entries(oldRevision))
        assertEquals(listOf(2000L, 1000L), refresh().map { it.savedAt })
        other.save(first.copy(tree = tree.copy(complete = false)))
        assertFalse(refresh().last().complete)
        other.delete(1000)
        assertEquals(2000L, refresh().single().savedAt)
        state.labels[tree.appId] = "Demo"
        other.delete(2000)
        assertTrue(refresh().isEmpty())
        assertTrue(state.labels.isEmpty())
    }

    @Test fun legacySnapshotRemainsReadableAlongsideNewCopies() {
        val legacy = LearningSnapshot(tree,1080,2376,1000)
        temp.root.resolve("learning-controls.json").writeText(Json.encodeToString(LearningSnapshot.serializer(),legacy))
        val store = LearningSnapshotStore(temp.root)
        store.save(legacy.copy(savedAt = 2000))
        assertEquals(listOf(2000L,1000L),store.list().map { it.savedAt })
        assertEquals(legacy,store.load(1000))
        store.delete(2000)
        assertEquals(legacy,store.load())
        store.delete(1000)
        assertTrue(store.list().isEmpty())
    }

    @Test fun screenshotAndNodesReloadTogetherWithoutTheService() {
        val store = LearningSnapshotStore(temp.root)
        val frame = LearningSnapshot(tree,1080,2376,1000)
        store.save(frame)
        val png = java.io.ByteArrayOutputStream().also { out ->
            javax.imageio.ImageIO.write(java.awt.image.BufferedImage(1080,2376,java.awt.image.BufferedImage.TYPE_INT_RGB), "png", out)
        }.toByteArray()
        store.attachScreenshot(frame, png)
        val restored = checkNotNull(LearningSnapshotStore(temp.root).load())
        assertArrayEquals(png, restored.screenshotBytes())
        val (id, candidate) = restored.select(980,115,6000)
        store.verifyCurrent(restored,id,candidate) { false }
        store.save(frame.copy(savedAt = 2000))
        assertThrows(IllegalStateException::class.java) { store.attachScreenshot(frame,png) }
        assertArrayEquals(png, store.load(1000)!!.screenshotBytes())
        assertNull(store.load()!!.screenshotPng)
    }

    @Test fun invalidScreenshotCannotReplaceSavedNodesOrPairWithDifferentDimensions() {
        val store = LearningSnapshotStore(temp.root)
        val frame = LearningSnapshot(tree,1080,2376,1000)
        store.save(frame)
        assertThrows(IllegalArgumentException::class.java) { store.attachScreenshot(frame, byteArrayOf(1,2,3)) }
        val png = java.io.ByteArrayOutputStream().also { out ->
            javax.imageio.ImageIO.write(java.awt.image.BufferedImage(10,10,java.awt.image.BufferedImage.TYPE_INT_RGB), "png", out)
        }.toByteArray()
        assertThrows(IllegalArgumentException::class.java) { store.attachScreenshot(frame,png) }
        assertEquals(frame, store.load())
    }

    @Test fun failedPngWriteAndIncompleteNodesCannotDestroyTheDetachedCopy() {
        val store = LearningSnapshotStore(temp.root)
        val frame = LearningSnapshot(tree,1080,2376,1000)
        store.save(frame)
        val png = java.io.ByteArrayOutputStream().also { out ->
            javax.imageio.ImageIO.write(java.awt.image.BufferedImage(1080,2376,java.awt.image.BufferedImage.TYPE_INT_RGB), "png", out)
        }.toByteArray()
        val obstruction = temp.root.resolve("learning-controls.new")
        assertTrue(obstruction.mkdir())
        assertThrows(java.io.IOException::class.java) { store.attachScreenshot(frame,png) }
        assertEquals(frame, LearningSnapshotStore(temp.root).load())
        assertTrue(obstruction.delete())
        val incomplete = frame.copy(tree = tree.copy(complete = false))
        store.save(incomplete)
        assertThrows(IllegalArgumentException::class.java) { store.attachScreenshot(incomplete,png) }
        assertEquals(incomplete, store.load())
    }

    @Test fun recordingOnlyAdvancesAfterDistinctDraftIsWritten() {
        val sample = draft().copy(vid = "close_ad", batch = 999L)
        var disk = listOf(sample.copy(batch = 998L))
        var count = 0
        fun record(candidate: LearnCandidate, fail: Boolean = false) {
            val next = com.sheepskip.app.data.appendRecordingDraft(candidate.copy(step = count + 1), { disk }) {
                if (fail) throw java.io.IOException()
                disk = it
            } ?: return
            assertSame(disk, next)
            count++
        }
        record(sample)
        record(sample.copy(time = sample.time + 10))
        assertEquals(1, count)
        val other = sample.copy(vid = "skip_ad")
        assertThrows(java.io.IOException::class.java) { record(other, true) }
        assertEquals(1, count)
        assertEquals(2, disk.size)
        record(other)
        assertEquals(2, count)
        assertEquals(listOf(2, 1), disk.filter { it.batch == 999L }.map { it.step })
    }

    @Test fun snapshotDraftIsPrependedOnlyAfterSaveAndKeepsPriorOrder() {
        val candidate = draft()
        for (count in listOf(0, 2, 49)) {
            val old = List(count) { candidate.copy(batch = it.toLong() + 1) }
            var written: List<LearnCandidate>? = null
            val result = appendSnapshotDraft(candidate, { old }) { written = it }
            assertEquals(listOf(candidate) + old, result)
            assertSame(written, result)
            assertEquals(count, old.size)
        }
    }

    @Test fun unreadableOrFullDraftsAreNeverOverwritten() {
        val candidate = draft()
        var writes = 0
        assertThrows(IllegalStateException::class.java) {
            appendSnapshotDraft(candidate, { error("读取失败") }) { writes++ }
        }
        assertThrows(IllegalStateException::class.java) {
            appendSnapshotDraft(candidate, { List(50) { candidate } }) { writes++ }
        }
        assertEquals(0, writes)
    }

    @Test fun writeFailureLeavesPublishedDraftsUnchanged() {
        val candidate = draft()
        val old = mutableListOf(candidate.copy(batch = 1L))
        var published: List<LearnCandidate> = old
        assertThrows(java.io.IOException::class.java) {
            published = appendSnapshotDraft(candidate, { old }) { throw java.io.IOException() }
        }
        assertSame(old, published)
        assertEquals(1L, old.single().batch)
    }

    @Test fun invalidOrInterruptedReplacementDoesNotDestroySavedControls() {
        val store = LearningSnapshotStore(temp.root)
        val original = LearningSnapshot(tree,1080,2376,1000)
        store.save(original)
        val editable = blank.copy(attr = JsonObject(blank.attr + mapOf("editable" to JsonPrimitive(true), "text" to JsonPrimitive("private"))))
        for (bad in listOf(original.copy(width=0), original.copy(tree=tree.copy(nodes=listOf(ad,editable))),
            original.copy(tree=tree.copy(activityId="android.widget.FrameLayout")),
            original.copy(tree=tree.copy(appId="com.sheepskip.app")))) {
            assertTrue(runCatching { store.save(bad) }.isFailure)
            assertEquals(original,store.load())
        }
        val obstruction = temp.root.resolve("learning-controls.new")
        assertTrue(obstruction.mkdir())
        assertTrue(runCatching { store.save(original.copy(savedAt=2000)) }.isFailure)
        assertEquals(original, LearningSnapshotStore(temp.root).load())
    }

    @Test fun onlyTextRefreshInTheCapturedWindowCanContinue() {
        val window = SnapshotWindow { 1000L }
        window.reading(8, tree.appId)
        assertTrue(window.allowsTextRefresh(8,tree.appId))
        assertFalse(window.allowsTextRefresh(9,tree.appId))
        assertFalse(window.allowsTextRefresh(8,"app.other"))
        window.endRead()
        assertFalse(window.allowsTextRefresh(8,tree.appId))
        val image = SnapshotWindow(includeImage = true) { 1000L }
        image.reading(8,tree.appId)
        assertTrue(image.allowsTextRefresh(8,tree.appId))
    }

    @Test fun blankViewUsesItsOwnCenterWithAdEvidenceAndNoClickEvent() {
        val item = draft()
        assertEquals(LearnStrategy.REGION,item.strategy)
        assertEquals(SkipType.SPLASH.key,item.skipType)
        val rule = LearnedRuleFactory.create(item)
        assertTrue(rule.matchSelector.contains("[width=160]"))
        assertNull(rule.position)
        val doc = load(rule)
        val raw = doc.subscription.apps.single().groups.single().rules.single()
        assertEquals("clickCenter",raw.action)
        assertTrue(raw.matches.toString().contains("ad_container"))
        assertEquals(1,raw.actionMaximum)
        assertEquals(120L,doc.models.single().learnedTap?.millis)
    }
    @Test fun controlsOnlyCannotGuessAPointInsideALargeDrawingSurface() {
        fun controls(page: AiSnapshot) = SnapshotLearning.draft(page,980,115,1080,2376,false,111,controlsOnly = true)
        assertTrue(runCatching { controls(tree.copy(nodes=listOf(ad))) }.isFailure)
        val item = controls(tree)
        assertNotNull(item.region)
        assertNull(item.region?.x)
        SnapshotLearning.verify(tree,1,item)
    }
    @Test fun canvasUsesTheChosenSpotNotAdCenter() {
        val rule = LearnedRuleFactory.create(draft(tree.copy(nodes=listOf(ad,node(1,120,680,300,70,text="广告")))))
        assertEquals("width * 90740 / 100000",rule.position?.left)
        val doc = load(rule)
        assertNotNull(doc.subscription.apps.single().groups.single().rules.single().position)
        assertNotNull(doc.models.single().position)
        assertNotNull(draft(force=true).region?.x)
    }
    @Test fun popupWithoutClickEventKeepsTheLabelAndPage() {
        val item = draft(tree.copy(nodes=listOf(node(0,0,0,1080,2376),node(1,880,75,160,90,text="关闭"))))
        // A generic close button is not evidence that the page is an ad.
        assertEquals(SkipType.OTHER.key,item.skipType)
        assertTrue(item.conditions.isEmpty())
        assertNull(item.region)
        val rule = LearnedRuleFactory.create(item)
        assertEquals(ActionKind.CLICK_CENTER,rule.actionKind)
        assertEquals(listOf(tree.activityId),rule.activityIds)
        assertTrue(rule.matchSelector.contains("关闭"))
    }
    @Test fun noAdIdentityRequiresManualAnchorAndRejectsUnsafeSamples() {
        val page = tree.copy(nodes=listOf(node(0,0,0,1080,2376),blank,node(2,120,680,300,70,text="限时新人礼")))
        val item = draft(page)
        assertThrows(IllegalArgumentException::class.java) { LearnedRuleFactory.create(item) }
        val anchor = SnapshotLearning.anchor(page,140,700,1080,2376)
        val guarded = item.copy(region = item.region!!.copy(evidence=anchor))
        assertTrue(LearnedRuleFactory.create(guarded).contextSelectors.single().contains("限时新人礼"))
        assertThrows(IllegalArgumentException::class.java) { LearnedRuleFactory.create(guarded.copy(activity="app.demo.Other")) }
        assertThrows(IllegalArgumentException::class.java) { LearnedRuleFactory.create(guarded.copy(maximum=0)) }
        assertThrows(IllegalArgumentException::class.java) { draft(page.copy(complete=false)) }
        assertNull(SnapshotLearning.pick(page,-1,0,1080,2376,false))
    }
    @Test fun popupAndUnderlayRoundTripButNeverShareTargetsOrMarkers() {
        val popup = tree.copy(nodes = listOf(node(0,0,0,1080,2376,text="系统公告"),
            node(1,880,75,160,90,text="知道了")))
        val second = tree.copy(nodes = listOf(node(0,0,0,1080,2376,text="版本更新"),
            node(1,820,80,180,80,text="继续")))
        val third = tree.copy(nodes = listOf(node(0,0,0,1080,2376,text="底页公告"),
            node(1,820,80,180,80,text="首页操作")))
        val frame = LearningSnapshot(popup,1080,2376,2200,windows = listOf(
            SnapshotWindowLayer(10,3,true,true,popup), SnapshotWindowLayer(11,2,false,false,second),
            SnapshotWindowLayer(12,1,false,false,third)), selectedWindow = 10)
        val store = LearningSnapshotStore(temp.root)
        store.save(frame)
        val frozen = checkNotNull(store.load())
        assertEquals(6,store.list().single().nodeCount)
        assertEquals(3,frozen.windowLabels().size)
        val (id,item) = frozen.select(980,115,2300)
        assertEquals("知道了",item.text)
        store.verifyCurrent(frozen,id,item) { false }
        val secondLayer = frozen.windowLayer(1)
        val (secondId,secondControl) = secondLayer.select(900,120,2400)
        store.verifyWindow(frozen,1,secondId,secondControl) { false }
        val (other,under) = frozen.windowLayer(2).select(900,120,2400)
        store.verifyWindow(frozen,2,other,under) { false }
        val topRule = LearnedRuleFactory.fromSnapshot(item, frozen.savedAt, windowId = frozen.selectedWindow)
        val popupRule = LearnedRuleFactory.fromSnapshot(secondControl, frozen.savedAt, windowId = secondLayer.selectedWindow)
        val bottomRule = LearnedRuleFactory.fromSnapshot(under, frozen.savedAt, windowId = frozen.windowLayer(2).selectedWindow)
        val saved = GkdRuleDocument.upsertLocal(GkdRuleDocument.fromModels(listOf(topRule)),popupRule,2500)
            .let { GkdRuleDocument.upsertLocal(it,bottomRule,2501) }
        assertEquals(3,GkdRuleDocument.load(saved).models.size)
        assertEquals(3,GkdRuleDocument.load(saved).models.map { it.id }.distinct().size)
        assertThrows(IllegalArgumentException::class.java) { frame.copy(windows = frame.windows + frame.windows.first()).validate() }
        frame.copy(underlay = tree.copy(nodes=listOf(ad,node(1,880,75,160,90,text="短信验证码")))).validate()
        assertThrows(IllegalArgumentException::class.java) { store.verifyCurrent(frozen,other,under) { false } }
        assertThrows(IllegalArgumentException::class.java) { frame.copy(underlay = tree.copy(appId="app.other")).validate() }
        assertThrows(IllegalArgumentException::class.java) { frame.copy(underlay = tree.copy(activityId="app.demo.New")).validate() }
    }

    @Test fun stackedWindowsReplayEachUniqueControlAndNeverBorrowAnAddedAnchor() {
        fun page(title: String) = tree.copy(nodes=listOf(node(0,0,0,1080,2376).let {
            it.copy(attr=JsonObject(it.attr + ("childCount" to JsonPrimitive(2)))) },
            node(1,880,75,160,90,"dialog_close","关闭"),node(2,120,680,300,70,text=title)))
        val top = page("上层专属提示")
        val bottom = page("底层专属提示")
        val frame = LearningSnapshot(top,1080,2376,4100,windows=listOf(
            SnapshotWindowLayer(1,3,true,true,top),SnapshotWindowLayer(2,2,false,false,bottom),
            SnapshotWindowLayer(3,1,false,false,status="归属未确认或系统未提供控件")),selectedWindow=1)
        val store = LearningSnapshotStore(temp.root)
        store.save(frame)
        assertFalse(store.list().single().complete)
        assertThrows(IllegalStateException::class.java) { frame.windowLayer(2) }
        for (index in 0..1) {
            val layer = frame.windowLayer(index)
            val (id,item) = layer.select(980,115,4200)
            assertTrue(item.conditions.isEmpty())
            store.verifyWindow(frame,index,id,item) { false }
            val anchored = layer.withAnchor(id,item,140,700)
            store.verifyWindow(frame,index,id,anchored) { false }
            val other = frame.windowLayer(1-index)
            assertThrows(IllegalArgumentException::class.java) { other.verify(id,anchored) }
            val changed = LearnedRuleFactory.create(anchored).copy(contextSelectors=emptyList())
            layer.verify(id,changed)
        }
        assertThrows(IllegalArgumentException::class.java) {
            frame.copy(windows=frame.windows.map { if (it.windowId==2) it.copy(tree=bottom.copy(appId="other.app")) else it }).validate()
        }
        assertThrows(IllegalArgumentException::class.java) {
            frame.copy(windows=frame.windows.map { if (it.windowId==2) it.copy(bounds=listOf(0,0,-1,100)) else it }).validate()
        }
    }

    @Test fun eachBackingWindowTracksRefreshWithoutInvalidatingTheTopTarget() {
        val session = SnapshotWindow { 2000L }
        session.observe(1,tree.appId,tree.activityId,1000)
        session.observe(3,tree.appId,null,1100)
        session.reading(3,tree.appId)
        session.trackWindows(setOf(1,2,3))
        assertTrue(session.backingChanged(2,tree.appId))
        assertEquals(1L,session.revision(2))
        assertEquals(0L,session.revision(1))
        assertFalse(session.backingChanged(3,tree.appId))
        assertFalse(session.backingChanged(2,"other.app"))
        session.endRead()
        assertFalse(session.backingChanged(2,tree.appId))
    }

    @Test fun oneButtonDialogCanSaveWithoutInventingAnUnavailableSecondControl() {
        val page = tree.copy(activityId="app.demo.UpdateDialogActivity",nodes=listOf(
            node(0,0,0,1080,2376),node(1,880,75,160,90,text="知道了")))
        val frame = LearningSnapshot(page,1080,2376,9000)
        val (id,candidate) = frame.select(980,115,9100)
        assertTrue(candidate.conditions.isEmpty())
        val rule = load(LearnedRuleFactory.fromSnapshot(candidate,9000)).models.single()
        val edit = GkdRuleDocument.changeType(GkdRuleDocument.customEdit(rule),rule.skipType,SkipType.UPDATE)
        val changed = GkdRuleDocument.load(GkdRuleDocument.changeCustom(GkdRuleDocument.fromModels(listOf(rule)),rule,edit)).models.single()
        assertEquals("update",changed.skipType)
        assertEquals("更新提示 · 已确认",changed.note)
        frame.verify(id,changed)
        assertThrows(IllegalArgumentException::class.java) { frame.verify(id,changed.copy(matchSelector="[visibleToUser=true]")) }
    }

    @Test fun unknownOrdinaryPageStoresOnlySafeControlsAndCannotCreateActions() {
        val frame = LearningSnapshot(tree.copy(activityId=null),1080,2376,3500)
        frame.validate()
        assertThrows(IllegalStateException::class.java) { frame.select(980,115,3600) }
        frame.copy(tree=frame.tree.copy(complete=false)).validate()
        val labelled = frame.tree.copy(nodes=listOf(ad, node(1,880,75,160,90,text="短信验证码")))
        frame.copy(tree=labelled).validate()
        val sensitive = labelled.nodes.last().let { it.copy(attr=JsonObject(it.attr + ("editable" to JsonPrimitive(true)))) }
        assertThrows(IllegalArgumentException::class.java) { frame.copy(tree=labelled.copy(nodes=listOf(ad,sensitive))).validate() }
    }

    @Test fun damaiDialogAfterArmingSurvivesSystemUiAndLateHomeEvent() {
        val session = SnapshotWindow { 400_000L }
        val pkg = "cn.damai"
        val home = "$pkg.homepage.MainActivity"
        session.observe(22166, pkg, home, 100)
        session.observe(22168, pkg, null, 200)
        session.observe(22136, "com.android.systemui", null, 300)
        assertEquals(home, session.confirm(pkg, 22168) { it == 22168 })
        session.observe(22166, pkg, home, 400)
        assertNull(session.confirm(pkg, 22168) { false })
        assertEquals(home, session.confirm(pkg, 22168) { true })
        assertNull(session.confirm(pkg, 22169) { true })
        session.observe(22170, pkg, "$pkg.OtherActivity", 500)
        assertNull(session.confirm(pkg, 22168) { true })
    }

    @Test fun stablePopupKeepsItsIdentityWhileOnlyTheBackingPageRefreshes() {
        var now = 1_000L
        val session = SnapshotWindow(true) { now }
        val pkg = tree.appId
        session.observe(7, pkg, tree.activityId, 100)
        session.observe(8, pkg, null, 200)
        now += 600_000L
        session.observe(11, "com.android.systemui", null, 300)
        assertEquals(tree.activityId, session.confirm(pkg, 8) { it == 8 })
        assertFalse(session.backingChanged(7, pkg))
        session.reading(8, pkg)
        val before = session.backingRevision
        assertTrue(session.backingChanged(7, pkg))
        assertNotEquals(before, session.backingRevision)
        assertFalse(session.backingChanged(8, pkg))
        assertFalse(session.backingChanged(7, "app.other"))
        assertFalse(session.backingChanged(9, pkg))
        session.endRead()
        assertFalse(session.backingChanged(7, pkg))
        session.reading(7, pkg)
        assertFalse(session.backingChanged(7, pkg))
        session.endRead()
        session.observe(12, "app.other", "app.other.Main", 400)
        assertNull(session.confirm(pkg, 8) { true })
    }

    @Test fun stalePreSessionHintsCannotBecomeLiveHosts() {
        val hint = SnapshotPageHint()
        hint.observe(7,tree.appId,tree.activityId,100)
        hint.observe(8,tree.appId,null,200)
        val session = SnapshotWindow { 600_000L }
        session.attach(hint.current(),hint.current())
        assertNull(session.confirm(tree.appId,8) { true })
        assertNull(session.hostWindow(tree.appId))
    }

    @Test fun ordinaryPromptsUseTheirOwnTitleNotSkipOrAnUnrelatedAd() {
        for ((title, type) in listOf("发现新版本" to SkipType.UPDATE, "系统公告" to SkipType.NOTIFY,
            "限时促销" to SkipType.OTHER, "完善身份信息" to SkipType.FEATURE, "去评价" to SkipType.REVIEW)) {
            val page = tree.copy(nodes = listOf(ad.branch(-1,0,2,0), node(1,880,75,160,90,text="跳过"),
                node(2,120,680,300,70,text=title)))
            val item = draft(page)
            assertEquals(title, type.key, item.skipType)
            assertTrue(item.conditions.single().contains(title))
            assertEquals(0L, LearnedRuleFactory.create(item).matchTimeMs)
            SnapshotLearning.verify(page, 1, item)
        }
    }

    @Test fun localDialogHeadingBeatsUnrelatedHomeTextEvenWithoutKnownKeywords() {
        val root = node(0,0,0,1080,2376).branch(-1,0,2,0)
        val home = node(1,10,360,160,80,text="系统公告",clickable=true).branch(0,0,0,1)
        val panel = node(2,0,50,1080,1200,"popup_panel").branch(0,1,2,1)
        val target = node(3,880,75,160,90,text="跳过").branch(2,0,0,2)
        val title = node(4,50,330,500,80,"dialog_title","选择你感兴趣的频道").branch(2,1,0,2)
        val page = tree.copy(nodes = listOf(root,home,panel,target,title))
        val item = draft(page)
        assertEquals(SkipType.OTHER.key,item.skipType)
        assertTrue(item.conditions.single().contains("选择你感兴趣的频道"))
        SnapshotLearning.verify(page,3,item)
        val unmarked = page.copy(nodes=listOf(root,home,panel.branch(0,1,1,1),target))
        assertTrue(draft(unmarked).conditions.isEmpty())
        assertEquals(SkipType.OTHER.key,draft(unmarked).skipType)
        val idOnly = page.copy(nodes = listOf(root, home, panel, target,
            node(4,50,330,500,80,"update_dialog_title").branch(2,1,0,2)))
        assertEquals(SkipType.UPDATE.key, draft(idOnly).skipType)
        SnapshotLearning.verify(idOnly,3,draft(idOnly))
    }

    @Test fun sessionNeedsMatchingRootAndRejectsStaleWindows() {
        val session = SnapshotWindow { 1000L }
        val pkg = tree.appId
        assertNull(session.confirm(pkg, 7))
        session.observe(7, pkg, tree.activityId, 900)
        assertNull(session.confirm(pkg, 8))
        assertNull(session.confirm("app.other", 7))
        assertEquals(tree.activityId, session.confirm(pkg, 7))
        session.observe(8, pkg, null, 920) // same app, dialog window
        session.observe(7, pkg, "app.demo.Old", 910)
        assertNull(session.confirm(pkg, 7))
        assertEquals(tree.activityId, session.confirm(pkg, 8))
        session.observe(9, "app.other", "app.other.Main", 930)
        assertNull(session.confirm(pkg, 8))
        assertEquals("app.other.Main", session.confirm("app.other", 9))
        assertNull(SnapshotWindow { 1000L }.confirm(pkg, 7))
    }

    @Test fun alreadyOpenPopupSurvivesSwitchToRecorderAndDialogOnlyReturn() {
        val pkg = tree.appId
        val policy = li.gkd.app.matching.input.MatchTimingPolicy()
        val guard = GkdExecutionInput(now = { 1000L }) {}
        guard.windowState(7, pkg, tree.activityId, 800, policy)
        assertTrue(guard.acceptRoot(guard.page, 7, pkg, policy))
        guard.windowState(8, pkg, null, 810, policy)
        assertTrue(guard.acceptRoot(guard.page, 8, pkg, policy, rememberForSnapshot = true))
        assertEquals(tree.activityId, guard.captureActivity(pkg, 8))
        guard.pause(retainWindows = true)
        guard.windowState(9, "app.recorder", "app.recorder.Main", 820, policy)
        guard.pause(retainWindows = true)
        assertNull(guard.captureActivity(pkg, 8))

        val session = SnapshotWindow { 1000L }
        session.attach(guard.takeSnapshotRoot("app.recorder"))
        assertNull(guard.takeSnapshotRoot("app.recorder"))
        session.observe(8, pkg, null, 900)
        val activity = session.confirm(pkg, 8) { it == 8 }
        assertEquals(tree.activityId, activity)
        val restored = tree.copy(activityId = activity, nodes = listOf(node(0,0,0,1080,2376),
            node(1,880,75,160,90,text="关闭")))
        val candidate = draft(restored)
        SnapshotLearning.verify(restored, 1, candidate)
        val guarded = restored.copy(nodes = restored.nodes.map { n -> if (n.id == 0)
            n.copy(attr = JsonObject(n.attr + ("childCount" to JsonPrimitive(2)))) else n
        } + node(2,120,680,300,70,text="限时新人礼"))
        val marker = SnapshotLearning.anchor(guarded,140,700,1080,2376)
        SnapshotLearning.verify(guarded, 1, candidate.copy(conditions = listOf(marker)))
        assertThrows(IllegalArgumentException::class.java) {
            SnapshotLearning.verify(guarded, 1, candidate.copy(conditions = listOf("[text=\"不存在\"][visibleToUser=true]")))
        }
        assertEquals(listOf(tree.activityId), load(LearnedRuleFactory.create(candidate)).models.single().activityIds)
        assertNull(guard.captureActivity(pkg, 8))
    }

    @Test fun silentReturnNeedsExactRecentFocusedRootOnEveryCapture() {
        var now = 1000L
        val session = SnapshotWindow { now }
        val pkg = tree.appId
        session.attach(SnapshotRoot(pkg, 8, tree.activityId!!, 950))
        assertNull(session.confirm(pkg, 8) { false })
        assertEquals("focus_unconfirmed", session.rejection)
        assertNull(session.confirm(pkg, 7) { true })
        assertEquals("previous_window_mismatch", session.rejection)
        assertNull(session.confirm("app.other", 8) { true })
        assertNull(session.confirm(pkg, -1) { true })
        assertEquals(tree.activityId, session.confirm(pkg, 8) { true })
        assertNull(session.confirm(pkg, 8) { false })
        now = 120951L
        assertNull(session.confirm(pkg, 8) { true })
        assertNull(SnapshotWindow { now }.confirm(pkg, 8) { true })
    }

    @Test fun priorPopupCannotOverrideNewActivityOrFollowItIntoAnotherWindow() {
        val pkg = tree.appId
        val old = SnapshotRoot(pkg, 8, tree.activityId!!, 950)
        val session = SnapshotWindow { 1000L }
        session.attach(old)
        session.observe(8, pkg, "app.demo.New", 960)
        assertEquals("app.demo.New", session.confirm(pkg, 8) { error("new state should win") })
        val other = SnapshotWindow { 1000L }
        other.attach(old)
        other.observe(9, "app.other", "app.other.Page", 980)
        assertNull(other.confirm(pkg, 8) { true })
        other.observe(8, pkg, null, 990)
        assertNull(other.confirm(pkg, 8) { true })
        val dialog = SnapshotWindow { 1000L }
        dialog.attach(old)
        dialog.observe(10, pkg, null, 960)
        assertNull(dialog.confirm(pkg, 10) { true })
        assertNull(dialog.confirm(pkg, 8) { true })
    }

    @Test fun recentTasksOrMatchingHomeEventDoesNotHideTheFocusedDialog() {
        val pkg = tree.appId
        val old = SnapshotRoot(pkg, 8, tree.activityId!!, 950)
        val home = SnapshotWindow { 1000L }
        home.attach(old)
        home.observe(7, pkg, tree.activityId, 960)
        assertNull(home.confirm(pkg, 8) { false })
        assertEquals(tree.activityId, home.confirm(pkg, 8) { true })
        val recents = SnapshotWindow { 1000L }
        recents.attach(old)
        recents.observe(10, "app.launcher", "app.launcher.Recents", 960, launcher = true)
        recents.observe(11, "com.android.systemui", null, 965)
        assertNull(recents.confirm(pkg, 8) { false })
        assertEquals(tree.activityId, recents.confirm(pkg, 8) { true })
        recents.observe(8, pkg, null, 975)
        assertEquals(tree.activityId, recents.confirm(pkg, 8) { true })
    }

    @Test fun handoffRequiresConfirmedWindowAndCannotCrossAProtectionBoundary() {
        val pkg = tree.appId
        val policy = li.gkd.app.matching.input.MatchTimingPolicy()
        val guard = GkdExecutionInput(now = { 1000L }) {}
        guard.windowState(8, pkg, tree.activityId, 800, policy)
        assertNull(guard.takeSnapshotRoot("app.recorder"))
        assertTrue(guard.acceptRoot(guard.page, 8, pkg, policy, rememberForSnapshot = true))
        guard.pause(retainWindows = true)
        guard.forgetSnapshotRoot()
        assertNull(guard.takeSnapshotRoot("app.recorder"))
        assertTrue(guard.acceptRoot(guard.page, 8, pkg, policy, rememberForSnapshot = true))
        guard.windowState(8, pkg, "app.demo.Next", 810, policy)
        guard.windowState(9, "app.recorder", "app.recorder.Main", 820, policy)
        assertNull(guard.takeSnapshotRoot("app.recorder"))
    }

    @Test fun newerPageInDifferentWindowBeforeRecorderInvalidatesOldPopup() {
        val pkg = tree.appId
        val policy = li.gkd.app.matching.input.MatchTimingPolicy()
        val guard = GkdExecutionInput(now = { 1000L }) {}
        guard.windowState(8, pkg, tree.activityId, 800, policy)
        assertTrue(guard.acceptRoot(guard.page, 8, pkg, policy, rememberForSnapshot = true))
        guard.windowState(10, pkg, "app.demo.Details", 810, policy)
        guard.windowState(9, "app.recorder", "app.recorder.Main", 820, policy)
        assertNull(guard.takeSnapshotRoot("app.recorder"))
    }

    @Test fun replayRequiresBothAdAndTheSelectedView() {
        val doc = load(LearnedRuleFactory.create(draft()))
        assertEquals(true, doc.subscription.apps.single().groups.single().rules.single().matchRoot)
        fun target(vararg nodes: AiSnapshotNode) = com.sheepskip.app.ai.reviewAiCandidate(
            tree.copy(nodes = nodes.toList()), setOf(nodes.last().id), doc.document.toString()).single().target
        assertEquals(1, target(ad, blank))
        assertNull(target(node(0,0,0,1080,2376,"home_container"), blank))
        assertNull(target(ad))
        assertNull(target(ad, node(1,880,75,160,90,visible=false)))
    }

    @Test fun regionRuleCanEditQuotaAndEveryNativeResetWithoutChangingItsEvidence() {
        val doc = load(LearnedRuleFactory.create(draft()))
        val original = doc.models.single()
        val initial = GkdRuleDocument.customEdit(original)
        for (reset in listOf("activity", "app", "match")) for (maximum in listOf("1", "2", "0", "")) {
            val edited = GkdRuleDocument.load(GkdRuleDocument.changeCustom(doc.document, original,
                initial.copy(resetMatch=reset, actionMaximum=maximum)))
            val saved = edited.models.single()
            assertEquals(reset, GkdRuleDocument.customEdit(saved).resetMatch)
            assertEquals(maximum, GkdRuleDocument.customEdit(saved).actionMaximum.orEmpty())
            assertEquals(original.activityIds, saved.activityIds)
            assertEquals(original.contextSelectors, saved.contextSelectors)
            assertEquals(original.matchSelector, saved.matchSelector)
            assertEquals(original.position, saved.position)
            assertTrue(saved.learnedRegion)
            SnapshotLearning.verify(tree, 1, saved)
            val catalog = GkdExecutionCatalog(emptyList(), emptyList(),
                li.gkd.app.rule.RuleRuntime(now={10000L}), { null }, { _, _ -> true }, nativeDocuments=listOf(edited))
            val native = catalog.summary(saved.pkg).appIdToRules.getValue(saved.pkg).single()
            assertEquals(reset, native.parameters.resetMatchType.value)
            assertEquals(maximum.toIntOrNull(), native.parameters.actionMaximum)
        }
    }

    @Test fun editingPreservesRegionAndOriginalCoordinatesEvenAfterBack() {
        val doc = load(LearnedRuleFactory.create(draft(tree.copy(nodes=listOf(ad,node(1,120,680,300,70,text="广告"))))))
        val original = doc.models.single()
        assertTrue(original.learnedRegion)
        val edit = GkdRuleDocument.customEdit(original)
        for (bad in listOf(edit.copy(activityIds=""), edit.copy(targets="[text=\"关闭\"]"),
            edit.copy(actionMaximum="-1"), edit.copy(resetMatch="unknown"), edit.copy(action="clickNode"))) {
            assertThrows(IllegalArgumentException::class.java) { GkdRuleDocument.changeCustom(doc.document, original, bad) }
        }
        val back = GkdRuleDocument.load(GkdRuleDocument.changeCustom(doc.document, original, edit.copy(action="back")))
        val b = back.models.single()
        assertEquals(ActionKind.BACK, b.actionKind)
        val tap = GkdRuleDocument.load(GkdRuleDocument.changeCustom(back.document,b,GkdRuleDocument.customEdit(b).copy(action="clickCenter")))
        assertTrue(tap.models.single().learnedRegion)
        val position = tap.subscription.apps.single().groups.single().rules.single().position!!
        val (x,y) = position.calc(li.gkd.app.subscription.RuleBounds(0,0,1080,2376),li.gkd.app.model.ScreenSize(1080,2376))
        assertEquals(980f,x,0.05f)
        assertEquals(115f,y,0.05f)
    }

    @Test fun verifyBeforeSavingUsesTheFrozenTargetAndItsOriginalPage() {
        SnapshotLearning.verify(tree, 1, draft())
        val canvas = tree.copy(nodes=listOf(ad.copy(attr=JsonObject(ad.attr + ("childCount" to JsonPrimitive(0))))))
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(canvas, 0, draft(canvas)) }
        val markedCanvas = canvas.copy(nodes = listOf(ad.copy(attr = JsonObject(ad.attr + ("childCount" to JsonPrimitive(1)))),
            node(1,120,680,300,70,text="广告")))
        val canvasCandidate = draft(markedCanvas).let { it.copy(region = it.region!!.copy(
            evidence = SnapshotLearning.anchor(markedCanvas, 140, 700, 1080, 2376))) }
        SnapshotLearning.verify(markedCanvas, 0, canvasCandidate)
        val popup = tree.copy(nodes=listOf(node(0,0,0,1080,2376),node(1,880,75,160,90,text="关闭")))
        SnapshotLearning.verify(popup, 1, draft(popup))
        val markedPopup = popup.copy(nodes = listOf(node(0,0,0,1080,2376,"popup_dialog").let {
            it.copy(attr = JsonObject(it.attr + ("childCount" to JsonPrimitive(2)))) }, 
            node(1,880,75,160,90,text="关闭"), node(2,120,680,300,70,text="限时新人礼")))
        val markedCandidate = draft(markedPopup).copy(
            conditions = listOf(SnapshotLearning.anchor(markedPopup, 140, 700, 1080, 2376)))
        SnapshotLearning.verify(markedPopup, 1, markedCandidate)
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(tree, 0, draft()) }
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(popup, 1, draft()) }
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(tree.copy(activityId="app.demo.Other"), 1, draft()) }
    }

    @Test fun automaticSplashReplayVariesOnlyTheSkipCountdown() {
        fun page(label: String) = tree.copy(nodes = listOf(ad, node(1,880,75,160,90,"skip_btn",label)))
        val initial = page("跳过 5秒")
        val item = draft(initial)
        SnapshotLearning.verify(initial, 1, item)
        SnapshotLearning.verify(page("跳过 2秒"), 1, item)
        for (wrong in listOf("跳过片头", "跳过 2秒并打开", "领取 2秒", "跳过 123秒")) {
            assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(page(wrong), 1, item) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            SnapshotLearning.verify(page("跳过 2秒"), 1, item.copy(strategy = LearnStrategy.TEXT))
        }
        val other = page("5s Skip")
        SnapshotLearning.verify(page("3s Skip"), 1, draft(other))
        val described = node(1,880,75,160,90,"skip_btn")
        fun description(label: String) = tree.copy(nodes = listOf(ad, described.copy(
            attr = JsonObject(described.attr + ("desc" to JsonPrimitive(label))))))
        val descItem = draft(description("跳过 | 10s"))
        SnapshotLearning.verify(description("跳过 | 3s"), 1, descItem)
        assertThrows(IllegalArgumentException::class.java) {
            SnapshotLearning.verify(description("跳过 | 3秒"), 1, descItem)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SnapshotLearning.verify(page("跳过 2秒"), 1, item.copy(skipType=SkipType.FULL_AD.key))
        }
    }

    private fun AiSnapshotNode.branch(parent: Int, index: Int, count: Int, depth: Int) = copy(pid = parent,
        attr = JsonObject(attr + mapOf("index" to JsonPrimitive(index), "childCount" to JsonPrimitive(count),
            "depth" to JsonPrimitive(depth))))

    private fun selected(page: AiSnapshot): Rule {
        val frame = LearningSnapshot(page,1080,2376,1000)
        val (id, item) = frame.select(980,115,2000)
        SnapshotLearning.verify(page,id,item)
        val rule = LearnedRuleFactory.fromSnapshot(item,frame.savedAt)
        val doc = load(rule)
        val base = doc.models.single()
        val edit = GkdRuleDocument.customEdit(base).copy(delay = "250")
        val changed = GkdRuleDocument.load(GkdRuleDocument.changeCustom(doc.document,base,edit)).models.single()
        SnapshotLearning.verify(page,id,changed)
        assertEquals(rule.id,changed.id)
        assertEquals(rule.matchSelector,GkdRuleDocument.customEdit(changed).targets)
        return rule
    }

    @Test fun snapshotUniqueIdIgnoresChangingCaptionButKeepsSkipSemantics() {
        fun page(label: String) = tree.copy(nodes = listOf(ad,node(1,880,75,160,90,"dismiss_banner",label)))
        val rule = selected(page("5s"))
        assertTrue(rule.matchSelector.contains("[vid=\"dismiss_banner\"]"))
        SnapshotLearning.verify(page("4s"),1,rule)
        val skip = selected(page("跳过 5秒"))
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(page("立即领取"),1,skip) }
    }

    @Test fun snapshotDuplicateLabelsUseTypeThenClickabilityNotUnstableIds() {
        val chosen = node(1,880,75,160,90,"1234","跳过 5秒",true)
        val other = node(2,120,680,160,90,"0_resource_name_2","跳过 2秒")
        val page = tree.copy(nodes = listOf(ad.branch(-1,0,2,0),chosen,other))
        val rule = selected(page)
        assertFalse(rule.learnedRegion)
        assertTrue(rule.matchSelector.contains("[clickable=true]"))
        assertFalse(rule.matchSelector.contains("1234"))
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(page,2,rule) }
        val typed = selected(page.copy(nodes = page.nodes.take(2) + other.copy(attr = JsonObject(other.attr +
            ("name" to JsonPrimitive("android.widget.TextView"))))))
        assertFalse(typed.matchSelector.contains("clickable"))
    }

    @Test fun snapshotOverlappingParentAndChildKeepTheSelectedLeaf() {
        val outer = node(1,880,75,160,90,text="跳过").branch(0,0,1,1)
        val inner = node(2,880,75,160,90,text="跳过").branch(1,0,0,2)
        val page = tree.copy(nodes = listOf(ad,outer,inner))
        val rule = selected(page)
        assertFalse(rule.learnedRegion)
        SnapshotLearning.verify(page,2,rule)
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(page,1,rule) }
    }

    private fun twins(parentId: String?, otherX: Int = 120, root: AiSnapshotNode = ad) = tree.copy(nodes = listOf(
        root.branch(-1,0,2,0),node(1,800,60,270,130,parentId).branch(0,0,1,1),
        node(2,880,75,160,90,text="跳过 5秒").branch(1,0,0,2),
        node(3,otherX,60,270,130,"another_container").branch(0,1,1,1),
        node(4,otherX,75,160,90,text="跳过 2秒").branch(3,0,0,2)))

    @Test fun snapshotRepeatedBranchesPreferStableParentBeforeGeometry() {
        val page = twins("banner_controls")
        val rule = selected(page)
        assertFalse(rule.learnedRegion)
        assertTrue(rule.matchSelector.contains("parent.vid"))
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(page,4,rule) }
    }

    @Test fun snapshotRegionFallbackKeepsMarkerAndNeverGuessesInIdenticalBranches() {
        val rule = selected(twins(null))
        assertTrue(rule.learnedRegion)
        assertEquals("app",rule.resetMatch)
        assertNull(rule.position)
        assertTrue(rule.contextSelectors.single().contains("ad_container"))
        val plain = twins(null,root = node(0,0,0,1080,2376))
        val item = LearningSnapshot(plain,1080,2376,1000).select(980,115,2000).second
        assertEquals("",item.region?.evidence)
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(plain,2,item) }
        val conflict = assertThrows(IllegalArgumentException::class.java) {
            LearningSnapshot(twins(null,880),1080,2376,1000).select(980,115,2000)
        }
        assertTrue(conflict.message.orEmpty().contains("重新选点"))
    }

    @Test fun regionFallbackRetainsStructureWhenGeometryAloneWouldReintroduceAnotherTarget() {
        val page = tree.copy(nodes = listOf(
            ad.branch(-1,0,3,0),
            node(1,800,60,270,130,"banner_controls").branch(0,0,1,1),
            node(2,880,75,160,90,text="跳过 5秒").branch(1,0,0,2),
            node(3,120,60,270,130,"banner_controls").branch(0,1,1,1),
            node(4,120,75,160,90,text="跳过 2秒").branch(3,0,0,2),
            node(5,800,60,270,130,"other_controls").branch(0,2,1,1),
            node(6,880,75,160,90,text="跳过 1秒").branch(5,0,0,2)))
        val rule = selected(page)
        assertTrue(rule.learnedRegion)
        assertTrue(rule.matchSelector.contains("[parent.vid=\"banner_controls\"]"))
        assertTrue(rule.matchSelector.contains("[left=880]"))
        SnapshotLearning.verify(page,2,rule)
        for (other in listOf(4,6)) assertThrows(IllegalArgumentException::class.java) {
            SnapshotLearning.verify(page,other,rule)
        }
    }

    @Test fun manualAnchorReplaysTheSameDisambiguatedTargetBeforeSaving() {
        for (parent in listOf("banner_controls",null)) {
            val plain = twins(parent,root = node(0,0,0,1080,2376))
            val title = node(5,120,680,300,70,text="限时新人礼").branch(0,2,0,1)
            val page = plain.copy(nodes = listOf(plain.nodes.first().branch(-1,0,3,0)) + plain.nodes.drop(1) + title)
            val frame = LearningSnapshot(page,1080,2376,1000)
            val store = LearningSnapshotStore(temp.root)
            store.save(frame)
            val restored = checkNotNull(store.load(frame.savedAt))
            val (id, item) = restored.select(980,115,2000)
            assertEquals(2,id)
            assertEquals(parent == null,item.region != null)
            assertThrows(IllegalArgumentException::class.java) { store.verifyCurrent(restored,id,item) { false } }
            assertThrows(IllegalArgumentException::class.java) { restored.withAnchor(id,item,980,115) }
            assertThrows(IllegalArgumentException::class.java) { restored.withAnchor(4,item,140,700) }
            val marked = restored.withAnchor(id,item,140,700)
            assertEquals(item.targetQualifier,marked.targetQualifier)
            assertEquals(item.region?.selector,marked.region?.selector)
            store.verifyCurrent(restored,id,marked) { false }
            val rule = load(LearnedRuleFactory.fromSnapshot(marked,restored.savedAt)).models.single()
            assertTrue(rule.contextSelectors.single().contains("限时新人礼"))
            SnapshotLearning.verify(page,id,rule)
            assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(plain,id,rule) }
        }
    }

    @Test fun disabledVisibleDuplicateCountsButHiddenDuplicateDoesNot() {
        val chosen = node(1,880,75,160,90,text="跳过")
        val other = node(2,120,680,160,90,text="跳过")
        fun duplicate(visible: Boolean) = tree.copy(nodes = listOf(ad.branch(-1,0,2,0),chosen,
            other.copy(attr = JsonObject(other.attr + mapOf("enabled" to JsonPrimitive(false),
                "visibleToUser" to JsonPrimitive(visible))))))
        val guarded = selected(duplicate(true))
        assertTrue(guarded.matchSelector.contains("[index=0]"))
        assertFalse(guarded.matchSelector.contains("[enabled="))
        assertFalse(selected(duplicate(false)).matchSelector.contains("[index="))
    }

    @Test fun editedSelectorCountsDistinctActionTargetsNotMatchingChildren() {
        val page = tree.copy(nodes = listOf(ad,
            node(1,880,75,160,90,"button_wrap",clickable=true).branch(0,0,2,1),
            node(2,880,75,60,90,text="跳过").branch(1,0,0,2),
            node(3,990,75,50,90,text="跳过").branch(1,1,0,2)))
        val doc = load(selected(page))
        val original = doc.models.single()
        val edit = GkdRuleDocument.customEdit(original).copy(targets="@[vid=\"button_wrap\"] > [text=\"跳过\"]")
        val changed = GkdRuleDocument.load(GkdRuleDocument.changeCustom(doc.document,original,edit)).models.single()
        SnapshotLearning.verify(page,1,changed)
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(page,2,changed) }
    }

    @Test fun countdownMustNotMakeTwoDifferentTargetsInterchangeable() {
        val root = ad.copy(attr = JsonObject(ad.attr + ("childCount" to JsonPrimitive(2))))
        val chosen = node(1,880,75,160,90,"skip_btn","跳过 5秒")
        fun page(id: String): AiSnapshot {
            val other = node(2,120,680,160,90,id,"跳过 2秒")
            return tree.copy(nodes = listOf(root, chosen, other.copy(
                attr = JsonObject(other.attr + ("index" to JsonPrimitive(1))))))
        }
        val ambiguous = page("skip_btn")
        val resolved = selected(ambiguous)
        assertTrue(resolved.matchSelector.contains("[index=0]"))
        val doc = load(resolved)
        val original = doc.models.single()
        val broad = GkdRuleDocument.customEdit(original).copy(targets = "[vid=\"skip_btn\"][visibleToUser=true]")
        val edited = GkdRuleDocument.load(GkdRuleDocument.changeCustom(doc.document,original,broad)).models.single()
        val conflict = assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(ambiguous,1,edited) }
        assertTrue(conflict.message.orEmpty().contains("2 个控件"))
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(ambiguous,2,resolved) }
        SnapshotLearning.verify(ambiguous, 1, draft(ambiguous, force = true))
        val distinct = page("other_btn")
        SnapshotLearning.verify(distinct, 1, draft(distinct))
    }

    @Test fun maskedSearchCannotFallThroughToAnAdContainer() {
        val field = blank.copy(attr = JsonObject(blank.attr + ("editable" to JsonPrimitive(true))))
        val page = tree.copy(nodes = listOf(ad, field))
        assertNull(SnapshotLearning.pick(page,980,115,1080,2376,true))
        assertNull(SnapshotLearning.pick(page,980,115,1080,2376,false))
    }

    @Test fun genericDialogAndSplashActivityAloneAreNotAdMarkers() {
        val page = tree.copy(activityId="app.demo.SplashActivity", nodes=listOf(node(0,0,0,1080,2376,"popup_dialog"),blank))
        assertEquals("", draft(page).region!!.evidence)
        assertThrows(IllegalArgumentException::class.java) { LearnedRuleFactory.create(draft().copy(strategy=LearnStrategy.TEXT,text="关闭")) }
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(page, 1, draft(page)) }
        val doc = load(LearnedRuleFactory.create(draft()))
        val rule = doc.models.single()
        assertThrows(IllegalArgumentException::class.java) {
            GkdRuleDocument.changeCustom(doc.document, rule, GkdRuleDocument.customEdit(rule).copy(action="click"))
        }
    }

    @Test fun editedSnapshotRuleReplaysAllConditionsAndKeepsOnlyTheSelectedTarget() {
        val page = tree.copy(nodes = listOf(ad.copy(attr = JsonObject(ad.attr + ("childCount" to JsonPrimitive(2)))),
            node(1,880,75,160,90,"skip_btn","跳过 3秒"), node(2,120,680,300,70,text="广告")))
        val candidate = draft(page)
        assertTrue(candidate.conditions.single().contains("广告"))
        val doc = load(LearnedRuleFactory.create(candidate))
        val original = doc.models.single()
        val edit = GkdRuleDocument.customEdit(original).copy(delay="250", action="back")
        val changed = GkdRuleDocument.load(GkdRuleDocument.changeCustom(doc.document, original, edit)).models.single()
        assertEquals(250L,changed.actionDelayMs)
        assertEquals(ActionKind.BACK,changed.actionKind)
        assertEquals(original.contextSelectors,changed.contextSelectors)
        SnapshotLearning.verify(page,1,changed)
        assertThrows(IllegalArgumentException::class.java) {
            SnapshotLearning.verify(page.copy(nodes = listOf(ad, page.nodes[1])),1,changed)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SnapshotLearning.verify(page,1,changed.copy(activityIds=listOf("app.demo.Other")))
        }
        val wrong = GkdRuleDocument.load(GkdRuleDocument.changeCustom(doc.document, original,
            edit.copy(targets="[text=\"广告\"][visibleToUser=true]"))).models.single()
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(page,1,wrong) }
    }

    @Test fun pictureSelectionAllowsLargeSurfaceButRequiresAnIndependentMarker() {
        val png = java.io.ByteArrayOutputStream().also { out ->
            javax.imageio.ImageIO.write(java.awt.image.BufferedImage(1080,2376,java.awt.image.BufferedImage.TYPE_INT_RGB),"png",out)
        }.toByteArray()
        val page = tree.copy(nodes=listOf(ad))
        val controls = LearningSnapshot(page,1080,2376,1000)
        assertThrows(IllegalArgumentException::class.java) { controls.select(980,115,2000) }
        val picture = controls.copy(screenshotPng=kotlin.io.encoding.Base64.encode(png))
        val (id,candidate) = picture.select(980,115,2000)
        assertEquals(0,id)
        assertNotNull(candidate.region?.x)
        assertEquals("",candidate.region?.evidence)
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(page,id,candidate) }
    }

    @Test fun routeAndDurationSurviveSaveAndReedit() {
        val tap = LearnedTap(TapRoute.PRIVILEGED,160)
        val doc = load(LearnedRuleFactory.create(draft().copy(tap=tap)))
        val original = doc.models.single()
        assertEquals(tap,original.learnedTap)
        val edited = GkdRuleDocument.customEdit(original).copy(learnedTap=LearnedTap(TapRoute.GESTURE,120))
        val result = GkdRuleDocument.load(GkdRuleDocument.changeCustom(doc.document,original,edited))
        assertEquals(edited.learnedTap,result.models.single().learnedTap)
        assertEquals(original.contextSelectors,result.models.single().contextSelectors)
        assertThrows(IllegalArgumentException::class.java) { LearnedRuleFactory.create(draft().copy(tap=LearnedTap(millis=0))) }
    }
}
