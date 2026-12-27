package com.sheepskip.app.engine

import com.sheepskip.app.ai.AiSnapshot
import com.sheepskip.app.ai.AiSnapshotNode
import com.sheepskip.app.ai.int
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

    @Test fun backWithoutMarkerRequiresTheExactUniqueCloseOnItsOriginalPage() {
        val root = node(0,0,0,1080,2376)
        val close = node(1,880,75,160,90,vid="atom_alexhome_iv_close",clickable=true).let {
            it.copy(attr=JsonObject(it.attr + ("name" to JsonPrimitive("android.widget.ImageView"))))
        }
        val page = tree.copy(nodes=listOf(root,close))
        val doc = load(LearnedRuleFactory.create(draft(page)))
        val original = doc.models.single()
        assertTrue(original.contextSelectors.isEmpty())
        fun back(target: String = original.matchSelector): Rule {
            val fields = GkdRuleDocument.customEdit(original).copy(action="back", targets=target)
            return GkdRuleDocument.load(GkdRuleDocument.changeCustom(doc.document,original,fields)).models.single()
        }
        val rule = back()
        assertEquals(ActionKind.BACK,rule.actionKind)
        SnapshotLearning.verify(page,1,rule)
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(page.copy(complete=false),1,rule) }
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(page.copy(activityId="app.demo.Other"),1,rule) }
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(page,1,back("[visibleToUser=true]")) }
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(page.copy(nodes=page.nodes+close.copy(id=2)),1,rule) }
        val ordinary = page.copy(nodes=listOf(root,node(1,880,75,160,90,vid="home_icon")))
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(ordinary,1,draft(ordinary).copy(actionKind=ActionKind.BACK)) }
    }

    private fun imagePopup(panelId: String? = "offer_panel"): AiSnapshot {
        fun image(n: AiSnapshotNode) = n.copy(attr = JsonObject(n.attr +
            ("name" to JsonPrimitive("android.widget.ImageView"))))
        return tree.copy(nodes = listOf(
            node(0,0,0,1080,2376).branch(-1,0,2,0),
            node(1,0,0,1080,2376,"home_feed").branch(0,0,1,1),
            image(node(2,60,250,960,1500,"news_artwork")).branch(1,0,0,2),
            node(3,60,250,960,1500,panelId).branch(0,1,2,1),
            image(node(4,100,300,880,1200)).branch(3,0,0,2),
            node(5,440,1630,80,80).branch(3,1,0,2)))
    }

    @Test fun smartImageMarkerLoadsAnonymousImageThroughItsRealParentWithoutTappingPoster() {
        val page = imagePopup()
        val frame = LearningSnapshot(page,1080,2376,1000)
        val (target,item) = frame.select(480,1670,2000)
        assertEquals(5,target)
        val marker = SnapshotLearning.imageMarkers(page,target,1080,2376).single()
        assertEquals(4,marker.nodeId)
        assertNotNull(marker.selector)
        assertTrue(marker.selector!!.contains("offer_panel"))
        assertFalse(marker.selector.contains("[left=") || marker.selector.contains("[width="))
        val changed = frame.withImageMarker(target,item,marker.nodeId)
        assertEquals(item.region!!.selector,changed.region!!.selector)
        assertEquals(item.region.position(),changed.region.position())
        frame.verify(target,changed)
        val rule = LearnedRuleFactory.fromSnapshot(changed,1000)
        val noImage = page.copy(nodes = page.nodes.map { if (it.id == 4) it.copy(attr = JsonObject(it.attr +
            ("name" to JsonPrimitive("android.view.View")))) else it })
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(noImage,target,rule) }
    }

    @Test fun smartImageSelectionAndManualMarkersNeverBorrowTheOverlappingHomeBranch() {
        val page = imagePopup()
        assertEquals(listOf(4),SnapshotLearning.imageMarkers(page,5,1080,2376).map { it.nodeId })
        assertEquals(4,SnapshotLearning.imageAnchor(page,150,700,1080,2376,5).first)
        // A readable home label under the popup must not win the ordinary point picker.
        val withHomeText = page.copy(nodes = page.nodes.map { if (it.id == 2)
            it.copy(attr = JsonObject(it.attr + ("text" to JsonPrimitive("首页专属活动详情")))) else it })
        assertThrows(IllegalStateException::class.java) {
            SnapshotLearning.anchor(withHomeText,150,700,1080,2376,5)
        }
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.imageAnchor(page,20,700,1080,2376,5) }
        val frame = LearningSnapshot(page,1080,2376,1000)
        val (_,item) = frame.select(480,1670,2000)
        assertThrows(NoSuchElementException::class.java) { frame.withImageMarker(5,item,2) }
    }

    @Test fun smartImageCandidatesKeepOverlapsExplicitAndDoNotGuessDrawingOrder() {
        val base = imagePopup()
        val second = base.nodes.single { it.id == 4 }.copy(id = 6, attr = JsonObject(
            base.nodes.single { it.id == 4 }.attr + ("index" to JsonPrimitive(2))))
        val page = base.copy(nodes = base.nodes.map { if (it.id == 3) it.copy(attr = JsonObject(
            it.attr + ("childCount" to JsonPrimitive(3)))) else it } + second)
        assertEquals(setOf(4,6),SnapshotLearning.imageMarkers(page,5,1080,2376).map { it.nodeId }.toSet())
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.imageAnchor(page,150,700,1080,2376,5) }
        val frame = LearningSnapshot(page,1080,2376,1000)
        val (_,item) = frame.select(480,1670,2000)
        frame.verify(5,frame.withImageMarker(5,item,6))
    }

    @Test fun localCloseWinsOverTheNamedPosterAndAmbiguousPanelsAreNotOrderedByIndex() {
        val base = imagePopup()
        val page = base.copy(nodes = base.nodes.map { if (it.id == 4)
            node(4,60,250,960,1500,"offer_artwork").branch(3,0,0,2).let { n -> n.copy(attr = JsonObject(
                n.attr + ("name" to JsonPrimitive("android.widget.ImageView")))) } else it })
        assertEquals(5,SnapshotLearning.pick(page,480,1670,1080,2376,false)?.id)
        val otherPanel = node(6,60,250,960,1500,"another_popup").branch(0,2,1,1)
        val otherClose = node(7,440,1630,80,80,"other_close").branch(6,0,0,2)
        val twoPanels = page.copy(nodes = page.nodes.map { if (it.id == 0) it.copy(attr = JsonObject(
            it.attr + ("childCount" to JsonPrimitive(3)))) else it } + listOf(otherPanel,otherClose))
        assertNull(SnapshotLearning.pick(twoPanels,480,1670,1080,2376,false))
    }

    @Test fun manyImageCandidatesKeepIndependentReplayBudgets() {
        val base = imagePopup()
        val count = 480
        val image = base.nodes.single { it.id == 4 }
        val page = base.copy(nodes = base.nodes.filter { it.id != 4 }.map {
            when (it.id) {
                3 -> it.copy(attr = JsonObject(it.attr + ("childCount" to JsonPrimitive(count + 1))))
                5 -> it.copy(attr = JsonObject(it.attr + ("index" to JsonPrimitive(count))))
                else -> it
            }
        } + (0 until count).map { offset -> image.copy(id = 6 + offset,
            attr = JsonObject(image.attr + ("index" to JsonPrimitive(offset)))) })
        val markers = SnapshotLearning.imageMarkers(page,5,1080,2376)
        assertEquals(count,markers.size)
        assertTrue(markers.all { it.selector != null && it.issue == null })
        val frame = LearningSnapshot(page,1080,2376,1000)
        val (target,item) = frame.select(480,1670,2000)
        assertEquals(5,target)
        frame.verify(target,frame.withImageMarker(target,item,markers.last().nodeId))
    }

    @Test fun smartImageMarkersRejectMissingIdentityIncompleteTreesAndMissingLocalPanel() {
        val anonymous = imagePopup(null)
        val marker = SnapshotLearning.imageMarkers(anonymous,5,1080,2376).single()
        assertNull(marker.selector)
        assertNotNull(marker.issue)
        val frame = LearningSnapshot(anonymous,1080,2376,1000)
        val (_,item) = frame.select(480,1670,2000)
        assertThrows(IllegalArgumentException::class.java) { frame.withImageMarker(5,item,marker.nodeId) }
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.imageMarkers(anonymous.copy(complete=false),5,1080,2376) }
        val broken = anonymous.copy(nodes = anonymous.nodes.map { if (it.id == 3) it.copy(attr = JsonObject(
            it.attr + ("childCount" to JsonPrimitive(3)))) else it })
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.imageMarkers(broken,5,1080,2376) }
        val rootOnly = tree.copy(nodes = listOf(node(0,0,0,1080,2376).branch(-1,0,1,0),
            node(1,440,1630,80,80).branch(0,0,0,1)))
        assertTrue(SnapshotLearning.imageMarkers(rootOnly,1,1080,2376).isEmpty())
    }

    @Test fun snapshotShareUsesReadableAppNameAndTimestampWithoutOverwritingEarlierShares() {
        val frame = LearningSnapshot(tree,1080,2376,2000)
        val dir = temp.newFolder("readable-share")
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss",java.util.Locale.CHINA)
            .format(java.util.Date(frame.savedAt))
        val first = SnapshotShareFiles.write(dir,frame,versionName="test",versionCode=1,appName="小猿智能设备")
        val original = first.readBytes()
        val second = SnapshotShareFiles.write(dir,frame,versionName="test",versionCode=1,appName="小猿智能设备")
        assertEquals("羊跳跳_快照_小猿智能设备_$stamp.zip",first.name)
        assertEquals("羊跳跳_快照_小猿智能设备_${stamp}_2.zip",second.name)
        assertArrayEquals(original,first.readBytes())
        java.util.zip.ZipFile(second).use { zip ->
            val exported = zip.getInputStream(zip.getEntry("snapshot.json")).reader().use {
                Json.decodeFromString(LearningSnapshot.serializer(),it.readText())
            }
            assertEquals(frame,exported)
        }
        val bad = SnapshotShareFiles.write(dir,frame,versionName="test",versionCode=1,
            appName="../不安全/名称:\n")
        assertEquals(dir.resolve("snapshot-shares").canonicalFile,bad.parentFile.canonicalFile)
        assertFalse(bad.name.contains('/') || bad.name.contains(':') || bad.name.contains('\n'))
        assertTrue(SnapshotShareFiles.displayName(frame," " ).contains(frame.tree.appId))
        assertTrue(SnapshotShareFiles.displayName(frame,"长".repeat(200)).length < 100)
    }

    @Test fun snapshotSharePreservesWindowsAndSelectionButOmitsPixelsByDefault() {
        val page = imagePopup()
        val png = java.io.ByteArrayOutputStream().also { out ->
            javax.imageio.ImageIO.write(java.awt.image.BufferedImage(1080,2376,java.awt.image.BufferedImage.TYPE_INT_RGB), "png", out)
        }.toByteArray()
        val layer = SnapshotWindowLayer(9,2,true,true,page)
        val frame = LearningSnapshot(page,1080,2376,2000,screenshotPng=kotlin.io.encoding.Base64.encode(png),
            windows=listOf(layer,SnapshotWindowLayer(10,1,false,false,null,"unreadable")), selectedWindow=9)
        val dir = temp.newFolder("share")
        val store = LearningSnapshotStore(temp.newFolder("source"))
        store.save(frame)
        val before = store.load(2000)
        val exported = SnapshotShareFiles.write(dir,frame,targetId=5,message="test diagnostic",
            versionName="test",versionCode=1)
        java.util.zip.ZipFile(exported).use { zip ->
            assertEquals(setOf("snapshot.json","selection.json"), zip.entries().asSequence().map { it.name }.toSet())
            val snapshot = zip.getInputStream(zip.getEntry("snapshot.json")).reader().use { it.readText() }
            assertFalse(snapshot.contains("screenshotPng"))
            assertEquals(frame.copy(screenshotPng=null),Json.decodeFromString(LearningSnapshot.serializer(),snapshot))
            val diagnostic = zip.getInputStream(zip.getEntry("selection.json")).reader().use {
                Json.parseToJsonElement(it.readText()).jsonObject
            }
            assertEquals(5,diagnostic.getValue("targetId").jsonPrimitive.int)
            assertEquals(9,diagnostic.getValue("windowId").jsonPrimitive.int)
            assertFalse(diagnostic.getValue("screenshotIncluded").jsonPrimitive.boolean)
            assertEquals(4,diagnostic.getValue("imageMarkers").jsonArray.single().jsonObject.getValue("nodeId").jsonPrimitive.int)
            assertTrue(diagnostic.toString().contains("offer_panel"))
        }
        assertEquals(before,store.load(2000))
        val withImage = SnapshotShareFiles.write(dir,frame,includeScreenshot=true,versionName="test",versionCode=1)
        assertNotEquals(exported,withImage)
        assertTrue(exported.isFile)
        java.util.zip.ZipFile(withImage).use { zip ->
            assertArrayEquals(png,zip.getInputStream(zip.getEntry("screenshot.png")).use { it.readBytes() })
        }
    }

    @Test fun snapshotShareWorksForUnsaveableTargetsAndRejectsInvalidSelectionsWithoutFiles() {
        val page = imagePopup(null)
        val frame = LearningSnapshot(page,1080,2376,2000)
        val dir = temp.newFolder("unresolved-share")
        val exported = SnapshotShareFiles.write(dir,frame,targetId=5,versionName="test",versionCode=1)
        java.util.zip.ZipFile(exported).use { zip ->
            val text = zip.getInputStream(zip.getEntry("selection.json")).reader().use { it.readText() }
            assertTrue(text.contains("issue"))
            assertTrue(text.contains("缺少独立唯一"))
        }
        val count = dir.resolve("snapshot-shares").listFiles()!!.size
        assertThrows(IllegalArgumentException::class.java) {
            SnapshotShareFiles.write(dir,frame,targetId=999,versionName="test",versionCode=1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SnapshotShareFiles.write(dir,frame,includeScreenshot=true,versionName="test",versionCode=1)
        }
        assertEquals(count,dir.resolve("snapshot-shares").listFiles()!!.size)
        val partial = frame.copy(tree=page.copy(complete=false))
        val partialFile = SnapshotShareFiles.write(dir,partial,targetId=5,versionName="test",versionCode=1)
        java.util.zip.ZipFile(partialFile).use { zip ->
            val text = zip.getInputStream(zip.getEntry("selection.json")).reader().use { it.readText() }
            assertTrue(text.contains("控件树不完整"))
            val saved = zip.getInputStream(zip.getEntry("snapshot.json")).reader().use { it.readText() }
            assertFalse(Json.decodeFromString(LearningSnapshot.serializer(),saved).tree.complete)
        }
        assertFalse(dir.resolve("snapshot-shares").listFiles()!!.any { it.extension == "pending" })
    }

    @Test fun snapshotShareKeepsTheSelectedWindowAndMissingLayersWithoutMergingTrees() {
        val page = imagePopup()
        val other = page.copy(activityId="app.demo.OtherActivity")
        val frame = LearningSnapshot(page,1080,2376,2000,selectedWindow=9,
            windows=listOf(SnapshotWindowLayer(9,2,true,true,page),SnapshotWindowLayer(10,1,false,false,other)))
        val exported = SnapshotShareFiles.write(temp.newFolder("windows-share"),frame,windowIndex=1,targetId=5,
            versionName="test",versionCode=1)
        java.util.zip.ZipFile(exported).use { zip ->
            val d = zip.getInputStream(zip.getEntry("selection.json")).reader().use {
                Json.parseToJsonElement(it.readText()).jsonObject
            }
            assertEquals(1,d.getValue("windowIndex").jsonPrimitive.int)
            assertEquals(10,d.getValue("windowId").jsonPrimitive.int)
            val saved = zip.getInputStream(zip.getEntry("snapshot.json")).reader().use {
                Json.decodeFromString(LearningSnapshot.serializer(),it.readText())
            }
            assertEquals(frame,saved)
            assertEquals(other,saved.windowLayer(1).tree)
        }
    }

    @Test fun anonymousFullScreenGkdPopupNeedsDifferentEvidenceThanTheHomeImage() {
        // Anonymized structural reduction of the supplied GKD capture: real photo #24,
        // close #25, full-screen anonymous parent #21; #31 is the home image behind it.
        fun item(id: Int, pid: Int, index: Int, children: Int, name: String,
            left: Int, top: Int, width: Int, height: Int, clickable: Boolean = false) =
            node(id,left,top,width,height).branch(pid,index,children,0).let { n ->
                n.copy(attr=JsonObject(n.attr + buildJsonObject { put("name",name); put("clickable",clickable) }))
            }
        val page = tree.copy(nodes=listOf(
            item(0,-1,0,1,"android.widget.FrameLayout",0,0,1440,3168),
            item(19,0,0,2,"android.view.ViewGroup",0,0,1440,3168),
            item(21,19,0,3,"android.view.ViewGroup",0,0,1440,3168),
            item(22,21,0,0,"android.widget.Button",0,0,1440,3168,true),
            item(23,21,1,1,"android.view.ViewGroup",56,835,1328,1358,true),
            item(24,23,0,0,"android.widget.ImageView",56,835,1328,1358),
            item(25,21,2,0,"android.widget.ImageView",678,2250,84,84),
            item(30,19,1,2,"android.view.ViewGroup",0,0,1440,2972),
            item(31,30,0,0,"android.widget.ImageView",0,0,1440,840),
            item(42,30,1,0,"android.view.ViewGroup",0,377,1440,2595)))
        // The home viewport covers the close point too; it must not own the hit scope.

        assertEquals(25,SnapshotLearning.pick(page,720,2292,1440,3168,false)?.id)
        val imageMarker = SnapshotLearning.imageMarkers(page,25,1440,3168).single()
        assertEquals(24,imageMarker.nodeId)
        assertNotNull(imageMarker.selector)
        assertTrue(imageMarker.selector!!.contains("[index=1]") && imageMarker.selector!!.contains("[index=0]"))
        val frame = LearningSnapshot(page,1440,3168,2000)
        frame.verify(25,frame.withImageMarker(25,SnapshotLearning.draft(page,720,2292,1440,3168,false,2000),24))
        val exported = SnapshotShareFiles.write(temp.newFolder("gkd-share"),frame,
            targetId=25,markerId=24,versionName="test",versionCode=1)
        java.util.zip.ZipFile(exported).use { zip ->
            val d = zip.getInputStream(zip.getEntry("selection.json")).reader().use {
                Json.parseToJsonElement(it.readText()).jsonObject
            }
            assertEquals(25,d.getValue("targetId").jsonPrimitive.int)
            assertEquals(24,d.getValue("imageMarkers").jsonArray.single().jsonObject.getValue("nodeId").jsonPrimitive.int)
            assertNotNull(d.getValue("imageMarkers").jsonArray.single().jsonObject["selector"])
            val saved = zip.getInputStream(zip.getEntry("snapshot.json")).reader().use {
                Json.decodeFromString(LearningSnapshot.serializer(),it.readText())
            }
            assertEquals(23,saved.tree.nodes.single { it.id==24 }.pid)
            assertEquals(21,saved.tree.nodes.single { it.id==25 }.pid)
        }
    }

    // Same 112-node topology/bounds as the user-provided GKD capture, without user text.
    // An optional local ZIP exercises the untouched capture as well; it is never bundled.
    private fun capturedImagePopups(): List<AiSnapshot> {
        val nodes = checkNotNull(javaClass.getResourceAsStream("/gkd-anonymous-popup-shape.txt"))
            .bufferedReader().useLines { lines -> lines.filter { it.isNotBlank() }.map { row ->
                val f = row.split(',')
                AiSnapshotNode(f[0].toInt(),f[1].toInt(),buildJsonObject {
                    put("index",f[2].toInt()); put("childCount",f[3].toInt()); put("depth",f[4].toInt())
                    put("name",f[5]); put("left",f[6].toInt()); put("top",f[7].toInt())
                    put("right",f[8].toInt()); put("bottom",f[9].toInt())
                    put("width",f[8].toInt()-f[6].toInt()); put("height",f[9].toInt()-f[7].toInt())
                    put("clickable",f[10]=="1"); put("visibleToUser",f[11]=="1"); put("enabled",true)
                })
            }.toList() }
        val fixture = AiSnapshot("com.fenbi.megrez.parent","com.fenbi.megrez.parent.MainActivity",nodes)
        val external = System.getenv("SHEEPSKIP_GKD_REPLAY_ZIP")?.let { path ->
            java.util.zip.ZipFile(path).use { zip ->
                val entry = zip.entries().asSequence().single { it.name.endsWith(".json") }
                val page = zip.getInputStream(entry).bufferedReader().use { AiSnapshot.parse(it.readText()) }
                // GKD's AttrInfo has no enabled field; normalize only this absent attribute.
                page.copy(nodes=page.nodes.map { n -> n.copy(attr=JsonObject(
                    n.attr + ("enabled" to (n.attr["enabled"] ?: JsonPrimitive(true))))) })
            }
        }
        return listOfNotNull(fixture,external).onEach { page ->
            assertEquals(112,page.nodes.size)
            page.validate()
            assertFalse(com.sheepskip.app.ai.AiSnapshotAdapter(page).incomplete)
        }
    }

    private fun selectorTargets(page: AiSnapshot, text: String): Set<Int> {
        val selector = checkNotNull(SelectorCache.compile(text)) { text }
        val adapter = com.sheepskip.app.ai.AiSnapshotAdapter(page)
        return page.nodes.mapNotNull { selector.match(it,adapter)?.id }.toSet()
    }

    private fun resized(page: AiSnapshot, width: Int, height: Int, left: Int = 0, top: Int = 0): AiSnapshot {
        val root = page.nodes.first().attr
        return page.copy(nodes=page.nodes.map { node ->
            fun edge(key: String, origin: String, size: String, extent: Int, start: Int) =
                start + ((node.attr.int(key).toLong()-root.int(origin))*extent/root.int(size)).toInt()
            val x1 = edge("left","left","width",width,left)
            val x2 = edge("right","left","width",width,left)
            val y1 = edge("top","top","height",height,top)
            val y2 = edge("bottom","top","height",height,top)
            node.copy(attr=JsonObject(node.attr + buildJsonObject {
                put("left",x1); put("right",x2); put("top",y1); put("bottom",y2)
                put("width",x2-x1); put("height",y2-y1)
            }))
        })
    }

    private fun posterPopup(buttonClass: String = "android.widget.ImageView", inset: Boolean = false): AiSnapshot {
        fun part(id: Int, pid: Int, index: Int, name: String, x: Int, y: Int, w: Int, h: Int,
            count: Int = 0, clickable: Boolean = false) = node(id,x,y,w,h,clickable=clickable).copy(pid=pid,
                attr=JsonObject(node(id,x,y,w,h,clickable=clickable).attr + buildJsonObject {
                    put("index",index); put("childCount",count); put("name",name)
                    put("depth",when (id) { 0 -> 0; 1 -> 1; else -> 2 })
                }))
        return AiSnapshot("app.demo","app.demo.Home",listOf(
            part(0,-1,0,"android.widget.FrameLayout",0,0,900,1600,count=1),
            part(1,0,0,"android.view.ViewGroup",if (inset) 20 else 0,if (inset) 100 else 0,
                if (inset) 860 else 900,if (inset) 1400 else 1600,count=2,clickable=true),
            part(2,1,0,"android.widget.ImageView",150,300,600,600),
            part(3,1,1,buttonClass,400,1000,80,80,clickable=true)))
    }

    @Test fun posterImageButtonKeepsItsOwnClassAndNativeActionAcrossSaveAndRestore() {
        val page = posterPopup("android.widget.ImageButton")
        val frame = LearningSnapshot(page,900,1600,7000)
        val (target,item) = frame.select(440,1040,7001)
        assertEquals(3,target)
        assertEquals(LearnStrategy.STRUCTURE,item.strategy)
        assertEquals(SkipType.FULL_AD.key,item.skipType)
        assertEquals(ActionKind.CLICK,item.actionKind)
        val rule = load(LearnedRuleFactory.fromSnapshot(item,frame.savedAt)).models.single()
        assertEquals(setOf(3),selectorTargets(page,rule.matchSelector))
        assertEquals(setOf(2),selectorTargets(page,rule.contextSelectors.single()))
        assertFalse(rule.learnedRegion)
        assertNull(rule.position)
        for (action in listOf(ActionKind.CLICK,ActionKind.CLICK_NODE,ActionKind.CLICK_CENTER,ActionKind.BACK)) {
            val changed = item.copy(actionKind=action)
            frame.verify(target,changed)
            assertEquals(action,LearnedRuleFactory.fromSnapshot(changed,frame.savedAt).actionKind)
        }
        val selectedMarker = frame.withImageMarker(target,item,2)
        assertEquals(ActionKind.CLICK,selectedMarker.actionKind)
        val saved = GkdRuleDocument.saveSnapshot(GkdRuleDocument.empty(),rule)
        val restored = SnapshotRuleRestore.restore(frame,GkdRuleDocument.load(saved.document).models,false).single()
        assertEquals(3,restored.targetId)
        assertEquals(2,restored.markerId)
        frame.verify(target,restored.rule)
        assertThrows(IllegalArgumentException::class.java) { frame.verify(target,rule.copy(contextSelectors=emptyList())) }
        assertThrows(IllegalArgumentException::class.java) {
            LearnedRuleFactory.fromSnapshot(item.copy(region=checkNotNull(item.region).copy(x=50000,y=50000)),7000)
        }
        val noPoster = page.copy(nodes=page.nodes.map { n -> if (n.id == 2)
            n.copy(attr=JsonObject(n.attr+("visibleToUser" to JsonPrimitive(false)))) else n })
        assertTrue(selectorTargets(noPoster,rule.matchSelector).isEmpty())
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(noPoster,target,rule) }
    }

    @Test fun imageStructureDiagnosticsDistinguishLocalMotifFromNativeUniqueEvidence() {
        val page = posterPopup(inset=true)
        fun details(tree: AiSnapshot, id: Int) = SnapshotLearning.imageStructureDiagnostics(tree,900,1600)
            .getValue("candidates").jsonArray.map { it.jsonObject }.single { it.getValue("targetId").jsonPrimitive.int == id }
        val valid = details(page,3)
        assertEquals(JsonPrimitive(true),valid["motifRecognized"])
        assertEquals(JsonPrimitive(true),valid["nativeUnique"])
        assertEquals(JsonPrimitive(true),valid["recognized"])
        val doubled = page.copy(nodes=page.nodes.map { n -> if (n.id == 0)
            n.copy(attr=JsonObject(n.attr+("childCount" to JsonPrimitive(2)))) else n } +
            page.nodes.filter { it.id != 0 }.map { n -> n.copy(id=n.id+10,pid=if (n.pid == 0) 0 else n.pid+10,
                attr=if (n.id == 1) JsonObject(n.attr+("index" to JsonPrimitive(1))) else n.attr) })
        doubled.validate()
        val ambiguous = details(doubled,3)
        assertEquals(JsonPrimitive(true),ambiguous["motifRecognized"])
        assertEquals(JsonPrimitive(false),ambiguous["nativeUnique"])
        assertEquals(JsonPrimitive(false),ambiguous["recognized"])
        assertTrue(ambiguous.getValue("issue").jsonPrimitive.content.isNotBlank())
        val malformed = page.copy(nodes=page.nodes.map { n -> if (n.id == 2)
            n.copy(attr=JsonObject(n.attr+("clickable" to JsonPrimitive(true)))) else n })
        assertEquals(JsonPrimitive(false),details(malformed,3)["recognized"])
        assertEquals(JsonPrimitive(false),details(malformed,3)["motifRecognized"])
    }

    @Test fun carouselPosterKeepsItsCardGeometryAndRejectsReplacementWithSmallOrShiftedImages() {
        val file = java.io.File("D:/Downloads/羊跳跳_快照_及时司机_20261225_230626.zip")
        org.junit.Assume.assumeTrue("optional untouched user capture",file.isFile)
        val frame = java.util.zip.ZipFile(file).use { zip ->
            Json.decodeFromString(LearningSnapshot.serializer(),zip.getInputStream(zip.getEntry("snapshot.json"))
                .bufferedReader().use { it.readText() }) }
        val (target,item) = frame.select(539,1705,frame.savedAt+1)
        assertEquals(360,target)
        assertEquals(LearnStrategy.STRUCTURE,item.strategy)
        assertEquals(SkipType.FULL_AD.key,item.skipType)
        assertEquals(ActionKind.CLICK,item.actionKind)
        val generated = LearnedRuleFactory.fromSnapshot(item,frame.savedAt,false,frame.selectedWindow)
        val saved = GkdRuleDocument.saveSnapshot(GkdRuleDocument.empty(),load(generated).models.single())
        val rule = saved.rule
        frame.verify(target,rule)
        assertEquals(setOf(360),selectorTargets(frame.tree,rule.matchSelector))
        assertEquals(setOf(343),selectorTargets(frame.tree,rule.contextSelectors.single()))
        assertFalse(rule.matchSelector.contains("LPACI"))
        assertFalse(rule.matchSelector.contains("enabled="))
        assertEquals(343,SnapshotRuleRestore.restore(frame,listOf(rule),false).single().markerId)
        for ((small,shift) in listOf(true to false,false to true)) {
            val changed = frame.tree.copy(nodes=frame.tree.nodes.map { n -> if (n.id !in setOf(342,343)) n else {
                val left = n.attr.int("left")+if (shift) 10 else 0
                val top = n.attr.int("top")+if (shift) 10 else 0
                val width = if (small) 100 else n.attr.int("width")
                val height = if (small) 100 else n.attr.int("height")
                n.copy(attr=JsonObject(n.attr+buildJsonObject {
                    put("left",left); put("top",top); put("width",width); put("height",height)
                    put("right",left+width); put("bottom",top+height)
                }))
            } })
            assertTrue("replacement image must remain bound to the full card: small=$small shift=$shift",
                selectorTargets(changed,rule.matchSelector).isEmpty())
            assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(changed,target,rule) }
        }
        val editable = GkdRuleDocument.customEdit(rule).copy(action="swipe",actionMaximum="",swipeDirection="left")
        val edited = GkdRuleDocument.load(GkdRuleDocument.changeCustom(saved.document,rule,editable)).models.single()
        frame.verify(target,edited)
        assertEquals(ActionKind.SWIPE_ARG,edited.actionKind)
        assertNull(edited.nativeActionMaximum)
        println("carousel capture replayed: selected=360 marker=343, native save/restore and explicit edits verified")
    }

    @Test fun savedSnapshotAdmissionRejectsUnavailableTargetWithoutExtendingNativeSelectorProperties() {
        val page = capturedImagePopups().first()
        val rule = popupRule(page)
        for ((key,value) in listOf("enabled" to false,"visibleToUser" to false,"editable" to true)) {
            val changed = page.copy(nodes=page.nodes.map { n -> if (n.id == 25)
                n.copy(attr=JsonObject(n.attr+(key to JsonPrimitive(value)))) else n })
            assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(changed,25,rule) }
        }
        for (visible in listOf(false,true)) for (enabled in listOf(false,true)) for (editable in listOf(false,true)) {
            assertEquals(visible && enabled && !editable,SnapshotTapPolicy.permitsTarget(rule,visible,enabled,editable))
            assertTrue("third-party native subscriptions keep their original semantics",
                SnapshotTapPolicy.permitsTarget(rule.copy(source=RuleSource.GKD),visible,enabled,editable))
            assertTrue("non-snapshot recordings are not silently changed",
                SnapshotTapPolicy.permitsTarget(rule.copy(id="learned:app.demo:recording:1"),visible,enabled,editable))
        }
        val host = java.io.File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        val safety = host.substringAfter("fun safeTarget(): Boolean {").substringBefore("if (!safeTarget()")
        assertTrue(safety.contains("SnapshotTapPolicy.permitsTarget(model,node.isVisibleToUser,node.isEnabled,node.isEditable)"))
        assertTrue(host.substringAfter("return withContext(GkdActionGuard {").substringBefore("} + actionContext")
            .contains("safeTarget()"))
    }

    private fun popupRule(page: AiSnapshot): Rule {
        val frame = LearningSnapshot(page,1440,3168,2000)
        val (id,item) = frame.select(720,2292,2001)
        assertEquals(25,id)
        assertEquals(LearnStrategy.STRUCTURE,item.strategy)
        assertEquals(SkipType.FULL_AD.key,item.skipType)
        val automatic = LearnedRuleFactory.fromSnapshot(item,frame.savedAt)
        frame.verify(id,item)
        assertFalse(automatic.learnedRegion)
        assertNull(automatic.position)
        assertEquals(setOf(25),selectorTargets(page,automatic.matchSelector))
        assertEquals(setOf(24),selectorTargets(page,automatic.contextSelectors.single()))
        assertThrows(IllegalArgumentException::class.java) { frame.verify(id,automatic.copy(contextSelectors=emptyList())) }
        val marker = SnapshotLearning.imageMarkers(page,id,1440,3168).single()
        assertEquals(24,marker.nodeId)
        assertEquals(setOf(24),selectorTargets(page,checkNotNull(marker.selector)))
        assertEquals(setOf(25),selectorTargets(page,checkNotNull(marker.targetSelector)))
        assertEquals(24,SnapshotLearning.imageAnchor(page,720,1400,1440,3168,id).first)
        val updated = frame.withImageMarker(id,item,24)
        frame.verify(id,updated)
        assertEquals(item.actionKind,updated.actionKind)
        assertFalse(checkNotNull(updated.region).selector.contains("[left=678]"))
        return LearnedRuleFactory.fromSnapshot(updated,2000).also {
            frame.verify(id,updated.copy(actionKind=ActionKind.BACK))
            assertEquals(setOf(25),selectorTargets(page,checkNotNull(it.matchSelector)))
            assertNull(it.position)
            assertEquals(1,it.nativeActionMaximum)
        }
    }

    @Test fun complete112NodeCaptureLoadsPosterAndKeepsCloseAsTheOnlyActionTarget() {
        val pages = capturedImagePopups()
        for (page in pages) {
            val rule = popupRule(page)
            val document = GkdRuleDocument.fromModels(listOf(rule))
            val restored = GkdRuleDocument.load(document).models.single()
            SnapshotLearning.verify(page,25,restored)
            assertEquals(setOf(25),selectorTargets(page,checkNotNull(restored.matchSelector)))
        }
        println("112-node replay inputs checked: ${pages.size}; target=25; marker=24")
    }

    @Test fun anonymous112NodeModalUsesParentEdgesAfterWindowTranslationResizeAndLayoutPreservingRotation() {
        val page = capturedImagePopups().first()
        val rule = load(popupRule(page)).models.single()
        assertFalse(rule.matchSelector.contains("[left=0]") || rule.matchSelector.contains("[top=0]"))
        assertTrue(rule.matchSelector.contains("[left=parent.left]"))
        for (changed in listOf(resized(page,720,1584,37,81),resized(page,2880,6336),
                resized(page,3168,1440),resized(page,3168,1440,63,109))) {
            assertEquals(setOf(25),selectorTargets(changed,rule.matchSelector))
            assertEquals(setOf(24),selectorTargets(changed,rule.contextSelectors.single()))
            SnapshotLearning.verify(changed,25,rule)
            val marker = SnapshotLearning.imageMarkers(changed,25,
                changed.nodes.first().attr.int("width"),changed.nodes.first().attr.int("height")).single()
            assertEquals(24,marker.nodeId)
            assertNotNull(marker.selector)
            assertEquals(setOf(24),selectorTargets(changed,checkNotNull(marker.selector)))
        }
        // A scrim/card/close-shaped subtree still needs its real window-filling parent relation.
        val detachedPanel = page.copy(nodes=page.nodes.map { if (it.id == 19)
            it.copy(attr=JsonObject(it.attr + ("left" to JsonPrimitive(1)))) else it })
        assertTrue(selectorTargets(detachedPanel,rule.matchSelector).isEmpty())
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(detachedPanel,25,rule) }
    }

    @Test fun savedSnapshotRestoresExactRuleTargetAndPosterWithoutRegenerating() {
        val page = capturedImagePopups().first()
        val frame = LearningSnapshot(page,1440,3168,2000)
        val saved = GkdRuleDocument.saveSnapshot(GkdRuleDocument.empty(), load(popupRule(page)).models.single(), now=3000)
        val reopened = GkdRuleDocument.load(Json.parseToJsonElement(saved.document.toString()).jsonObject).models
        val restored = SnapshotRuleRestore.restore(frame,reopened,false).single()
        assertEquals(25,restored.targetId)
        assertEquals(24,restored.markerId)
        assertEquals(saved.rule.id,restored.rule.id)
        assertEquals(saved.rule.nativeRuleJson,restored.rule.nativeRuleJson)
        frame.verify(restored.targetId,restored.rule)
        val fields = GkdRuleDocument.customEdit(restored.rule).copy(note="我的弹窗", action="back", delay="123")
        val edited = GkdRuleDocument.changeCustom(saved.document,restored.rule,fields)
        val again = SnapshotRuleRestore.restore(frame,GkdRuleDocument.load(edited).models,false).single()
        assertEquals(saved.rule.id,again.rule.id)
        assertEquals("我的弹窗",again.rule.note)
        assertEquals(ActionKind.BACK,again.rule.actionKind)
        assertEquals("123",GkdRuleDocument.customEdit(again.rule).delay)
        assertTrue(SnapshotRuleRestore.restore(frame,emptyList(),false).isEmpty())
        assertTrue(SnapshotRuleRestore.restore(frame.copy(savedAt=2001),reopened,false).isEmpty())
        assertTrue(SnapshotRuleRestore.restore(frame.copy(tree=page.copy(complete=false)),reopened,false).isEmpty())
        val removed = GkdRuleDocument.changeCustom(saved.document,saved.rule,null)
        assertTrue(SnapshotRuleRestore.restore(frame,GkdRuleDocument.load(removed).models,false).isEmpty())
        assertThrows(GkdRuleDocument.CustomRuleConflict::class.java) {
            GkdRuleDocument.changeCustom(edited,restored.rule,fields)
        }
    }

    @Test fun coordinateClickSurvivesBackSwitchSaveAndSnapshotRestore() {
        val page = tree.copy(nodes=listOf(ad,node(1,880,75,160,90,text="关闭")))
        val frame = LearningSnapshot(page,1080,2376,5000)
        val (_, candidate) = frame.select(980,115,5001)
        val original = load(LearnedRuleFactory.fromSnapshot(candidate,frame.savedAt)).models.single()
        var document = GkdRuleDocument.fromModels(listOf(original))
        var current = GkdRuleDocument.load(document).models.single()
        val target = current.matchSelector
        val conditions = current.contextSelectors
        val pages = current.activityIds
        val position = current.position
        for (action in listOf("clickCenter", "back", "clickCenter")) {
            val edit = GkdRuleDocument.customEdit(current).copy(action=action)
            document = GkdRuleDocument.changeCustom(document,current,edit)
            current = GkdRuleDocument.load(document).models.single()
            assertEquals(target,current.matchSelector)
            assertEquals(conditions,current.contextSelectors)
            assertEquals(pages,current.activityIds)
            assertEquals(position,current.position)
            frame.verify(1,current)
        }
        val saved = GkdRuleDocument.saveSnapshot(GkdRuleDocument.empty(),current,now=6000)
        val restored = SnapshotRuleRestore.restore(frame,GkdRuleDocument.load(saved.document).models,false).single()
        assertEquals(ActionKind.CLICK_CENTER,restored.rule.actionKind)
        assertEquals("clickCenter",GkdRuleDocument.customEdit(restored.rule).action)
        assertEquals(1,restored.targetId)
        assertEquals(target,restored.rule.matchSelector)
        assertEquals(pages,restored.rule.activityIds)
        assertEquals(position,restored.rule.position)
    }

    @Test fun missingPageNameStillSavesStableControlAndRestoresWithoutInventingActivity() {
        val page = tree.copy(activityId=null,nodes=listOf(ad,node(1,880,75,160,90,"dialog_close",clickable=true)))
        val frame = LearningSnapshot(page,1080,2376,7000)
        val (id,item) = frame.select(980,115,7100)
        assertEquals(1,id)
        assertNull(item.activity)
        val rule = load(LearnedRuleFactory.fromSnapshot(item,frame.savedAt)).models.single()
        assertTrue(rule.activityIds.isNullOrEmpty())
        assertTrue(rule.matchSelector.contains("dialog_close"))
        assertFalse(rule.matchSelector.contains("[left="))
        frame.verify(id,rule)
        val saved = GkdRuleDocument.saveSnapshot(GkdRuleDocument.empty(),rule,now=7200)
        val restored = SnapshotRuleRestore.restore(frame,GkdRuleDocument.load(saved.document).models,false).single()
        assertEquals(id,restored.targetId)
        assertNull(restored.candidate.activity)
        assertTrue(restored.rule.activityIds.isNullOrEmpty())
        val edited = GkdRuleDocument.changeCustom(saved.document,restored.rule,
            GkdRuleDocument.customEdit(restored.rule).copy(action="back"))
        frame.verify(id,GkdRuleDocument.load(edited).models.single())
        assertThrows(IllegalArgumentException::class.java) { frame.verify(id,rule.copy(pkg="other.app")) }
        assertThrows(IllegalArgumentException::class.java) { frame.verify(id,rule.copy(activityIds=listOf("app.demo.GuessedActivity"))) }
        assertThrows(IllegalArgumentException::class.java) { frame.verify(id,rule.copy(matchSelector="[visibleToUser=true]",nativeRuleJson=null,nativeGroupJson=null)) }
        assertThrows(IllegalStateException::class.java) { LearnedRuleFactory.create(item) } // natural recording remains separate
    }

    @Test fun missingPageNameUsesPosterStructureAndRelativePointInsteadOfBareScreenCoordinate() {
        val page = imagePopup().copy(activityId=null)
        val frame = LearningSnapshot(page,1080,2376,8000)
        val (id,item) = frame.select(480,1670,8100)
        val marker = SnapshotLearning.imageMarkers(page,id,1080,2376).single { it.selector != null }
        val marked = frame.withImageMarker(id,item,marker.nodeId)
        val rule = load(LearnedRuleFactory.fromSnapshot(marked,frame.savedAt)).models.single()
        frame.verify(id,rule)
        assertTrue(rule.activityIds.isNullOrEmpty())
        assertTrue(rule.contextSelectors.isNotEmpty())
        var document = GkdRuleDocument.fromModels(listOf(rule))
        var current = rule
        for (action in listOf("back","clickCenter")) {
            document = GkdRuleDocument.changeCustom(document,current,GkdRuleDocument.customEdit(current).copy(action=action))
            current = GkdRuleDocument.load(document).models.single()
            frame.verify(id,current)
        }
        assertThrows(IllegalArgumentException::class.java) { frame.verify(id,current.copy(contextSelectors=emptyList())) }
        val rootOnly = LearningSnapshot(tree.copy(activityId=null,nodes=listOf(node(0,0,0,1080,2376),blank)),1080,2376,9000)
        val (bareId,bare) = rootOnly.select(980,115,9100)
        assertThrows(IllegalArgumentException::class.java) { rootOnly.verify(bareId,bare) }
    }

    @Test fun missingPageNameRelativePointSurvivesSaveRestoreAndTargetMovement() {
        val page = tree.copy(activityId=null,nodes=listOf(ad,node(1,880,75,160,90,"dialog_close")))
        val frame = LearningSnapshot(page,1080,2376,11000)
        val candidate = draft(page,force=true)
        assertNotNull(candidate.region?.x)
        assertNull(candidate.region?.activity)
        val encoded = Json.encodeToString(MarkedRegion.serializer(),candidate.region!!)
        assertEquals(candidate.region,Json.decodeFromString(MarkedRegion.serializer(),encoded))
        val old = candidate.region.copy(activity="app.demo.Home")
        assertEquals(old,Json.decodeFromString(MarkedRegion.serializer(),Json.encodeToString(MarkedRegion.serializer(),old)))
        val rule = load(LearnedRuleFactory.fromSnapshot(candidate,frame.savedAt)).models.single()
        frame.verify(1,rule)
        assertEquals("width * ${candidate.region.x} / 100000",rule.position?.left)
        assertEquals("height * ${candidate.region.y} / 100000",rule.position?.top)
        assertFalse(rule.matchSelector.contains("[left="))
        val moved = page.copy(nodes=listOf(ad,node(1,400,1000,120,100,"dialog_close")))
        SnapshotLearning.verify(moved,1,rule)
        val saved = GkdRuleDocument.saveSnapshot(GkdRuleDocument.empty(),rule,now=12000)
        val restored = SnapshotRuleRestore.restore(frame,GkdRuleDocument.load(saved.document).models,false).single()
        val changed = GkdRuleDocument.changeCustom(saved.document,restored.rule,
            GkdRuleDocument.customEdit(restored.rule).copy(note="图片关闭",delay="123",action="back"))
        val back = GkdRuleDocument.load(changed).models.single()
        frame.verify(1,back)
        assertEquals(rule.position,back.position)
        val again = GkdRuleDocument.load(GkdRuleDocument.changeCustom(changed,back,
            GkdRuleDocument.customEdit(back).copy(action="clickCenter"))).models.single()
        frame.verify(1,again)
        assertEquals(rule.position,again.position)
        assertThrows(IllegalArgumentException::class.java) {
            frame.verify(1,again.copy(contextSelectors=emptyList(),nativeRuleJson=null,nativeGroupJson=null))
        }
    }

    @Test fun missingPageNameAnonymousImageModalKeepsMarkerAndTargetStructureAfterRestore() {
        val page = capturedImagePopups().first().copy(activityId=null)
        val frame = LearningSnapshot(page,1440,3168,13000)
        val target = page.nodes.single { it.id == 25 }
        val (id,item) = frame.select((target.attr.int("left")+target.attr.int("right"))/2,
            (target.attr.int("top")+target.attr.int("bottom"))/2,13001)
        val marked = frame.withImageMarker(id,item,24)
        assertNull(marked.region?.activity)
        val rule = load(LearnedRuleFactory.fromSnapshot(marked,frame.savedAt)).models.single()
        frame.verify(25,rule)
        val saved = GkdRuleDocument.saveSnapshot(GkdRuleDocument.empty(),rule,now=13002)
        val restored = SnapshotRuleRestore.restore(frame,GkdRuleDocument.load(saved.document).models,false).single()
        assertEquals(25,restored.targetId)
        assertEquals(24,restored.markerId)
        assertTrue(restored.rule.activityIds.isNullOrEmpty())
        val edited = GkdRuleDocument.changeCustom(saved.document,restored.rule,
            GkdRuleDocument.customEdit(restored.rule).copy(note="无页面图片弹窗",delay="200"))
        val updated = GkdRuleDocument.load(edited).models.single()
        frame.verify(25,updated)
        val broken = page.copy(nodes=page.nodes.map { if (it.id == 24)
            it.copy(attr=JsonObject(it.attr + ("name" to JsonPrimitive("android.view.View")))) else it })
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(broken,25,updated) }
    }

    @Test fun missingPageNameRuleRunsThroughNativeCatalogWithoutChangingPageScopeSemantics() = kotlinx.coroutines.runBlocking {
        val page = tree.copy(activityId=null,nodes=listOf(ad,node(1,880,75,160,90,"dialog_close",clickable=true)))
        val frame = LearningSnapshot(page,1080,2376,15000)
        val (target,candidate) = frame.select(980,115,15001)
        val rule = load(LearnedRuleFactory.fromSnapshot(candidate,frame.savedAt)).models.single()
        val saved = GkdRuleDocument.saveSnapshot(GkdRuleDocument.empty(),rule,now=15002)
        val loaded = GkdRuleDocument.load(saved.document)
        fun catalog(enabled: Boolean) = GkdExecutionCatalog(emptyList(),emptyList(),
            li.gkd.app.rule.RuleRuntime(now={ 20000L }).apply { onAppChanged(20000L) },
            { null },{ _,_ -> enabled },nativeDocuments=listOf(loaded))
        val graph = catalog(true)
        fun at(activity: String?) = li.gkd.app.matching.ForegroundRuleSnapshot(
            li.gkd.app.rule.TopActivity(page.appId,activity),false,graph.summary(page.appId))
        assertEquals(1,at(null).currentRules.size)
        assertEquals(1,at("app.demo.AnotherActivity").currentRules.size)
        val snapshot = at(null)
        snapshot.currentRules.forEach { it.resetState(20000L) } // the Android host resets eligible rules on app/page entry
        assertEquals(li.gkd.app.rule.RuleStatus.Ready,snapshot.currentRules.single().status)
        val actions = arrayListOf<Int>()
        val nodes = object : li.gkd.app.matching.query.RuleQueryNodes<com.sheepskip.app.ai.AiSnapshotNode> {
            override suspend fun root() = page.nodes.first()
            override fun appId(node: com.sheepskip.app.ai.AiSnapshotNode) = page.appId
            override suspend fun refresh(node: com.sheepskip.app.ai.AiSnapshotNode) = node
            override suspend fun match(rule: li.gkd.app.rule.ResolvedRule, node: com.sheepskip.app.ai.AiSnapshotNode): com.sheepskip.app.ai.AiSnapshotNode? {
                val document = GkdRuleDocument.fromModels(listOf(graph.identities.getValue(rule)))
                val hit = com.sheepskip.app.ai.reviewAiCandidate(page,setOf(target),document.toString(),true).single()
                return page.nodes.singleOrNull { it.id == hit.target }
            }
            override suspend fun perform(rule: li.gkd.app.rule.ResolvedRule, node: com.sheepskip.app.ai.AiSnapshotNode): li.gkd.app.model.ActionResult {
                actions.add(node.id)
                return li.gkd.app.model.ActionResult("clickNode",true)
            }
        }
        queryGkdWithSupplements(
            li.gkd.app.matching.MatchWork(1,li.gkd.app.matching.input.MatchTimingPolicy(),li.gkd.app.matching.diagnostics.MatchDiagnostics()) { true },
            graph.tier(snapshot,false),graph.tier(snapshot,true),nodes,null,
            { true },{ _,_,_ -> },{},{ r,_,_ -> r.trigger() })
        assertEquals(listOf(target),actions)
        val disabled = catalog(false)
        assertTrue(li.gkd.app.matching.ForegroundRuleSnapshot(li.gkd.app.rule.TopActivity(page.appId),
            false,disabled.summary(page.appId)).currentRules.isEmpty())
        assertFalse(snapshot.currentRules.single().matchActivity("another.app",null))
    }

    @Test fun realMissingPageSnapshotsSaveIdentifiedCloseButNeverInventDisabledCountdownAction() {
        val paths = listOf(
            "snapshot-cn.caocaokeji.dcdriver-1798170259304-5edff09a-f5d8-43ff-818e-49416a3639c2.zip" to 18,
            "snapshot-com.mf22eaaad8.pe45a96a52.ac0be335ea20261220.rt45-1798170529298-c8503c43-480a-44ce-9840-c307e6b553e4.zip" to 10)
        for ((name,target) in paths) {
            val file = java.io.File("D:/Downloads",name)
            org.junit.Assume.assumeTrue("Optional local user snapshot",file.isFile)
            java.util.zip.ZipFile(file).use { zip ->
                val frame = zip.getInputStream(zip.getEntry("snapshot.json")).reader().use {
                    Json.decodeFromString(LearningSnapshot.serializer(),it.readText())
                }
                frame.validate()
                assertNull(frame.tree.activityId)
                val node = frame.tree.nodes.single { it.id == target }
                if (node.attr["enabled"] == JsonPrimitive(false)) {
                    assertNotEquals(target,SnapshotLearning.pick(frame.tree,
                        (node.attr.int("left")+node.attr.int("right"))/2,
                        (node.attr.int("top")+node.attr.int("bottom"))/2,frame.width,frame.height,false)?.id)
                    assertThrows(IllegalArgumentException::class.java) {
                        frame.select((node.attr.int("left")+node.attr.int("right"))/2,
                            (node.attr.int("top")+node.attr.int("bottom"))/2,frame.savedAt+1)
                    }
                    return@use // the raw countdown is disabled; never invent a close button or alter the supplied tree
                }
                val (id,item) = frame.select((node.attr.int("left")+node.attr.int("right"))/2,
                    (node.attr.int("top")+node.attr.int("bottom"))/2,frame.savedAt+1)
                assertEquals(target,id)
                val rule = load(LearnedRuleFactory.fromSnapshot(item,frame.savedAt,windowId=frame.selectedWindow)).models.single()
                frame.verify(id,rule)
                assertTrue(rule.activityIds.isNullOrEmpty())
                assertTrue(rule.matchSelector.contains(node.attr["vid"]!!.jsonPrimitive.content))
                val saved = GkdRuleDocument.saveSnapshot(GkdRuleDocument.empty(),rule,now=frame.savedAt+2)
                val restored = SnapshotRuleRestore.restore(frame,GkdRuleDocument.load(saved.document).models,false).single()
                assertEquals(id,restored.targetId)
                assertTrue(restored.rule.activityIds.isNullOrEmpty())
            }
        }
    }

    @Test fun savedSnapshotRestoresAliasesAndSeparatesWindowsAndMultipleTargets() {
        val root = ad.copy(attr=JsonObject(ad.attr + ("childCount" to JsonPrimitive(2))))
        val page = tree.copy(nodes=listOf(root,node(1,880,75,160,90,text="关闭"),node(2,100,500,200,100,text="取消")))
        val frame = LearningSnapshot(page,1080,2376,5000)
        fun rule(at: Long, x: Int, y: Int, window: Int? = null) =
            load(LearnedRuleFactory.fromSnapshot(frame.select(x,y,at+1).second,at,windowId=window)).models.single()
        val first = GkdRuleDocument.saveSnapshot(GkdRuleDocument.empty(),rule(5000,980,115),now=100)
        val other = GkdRuleDocument.saveSnapshot(first.document,rule(5000,150,550),now=200)
        assertEquals(listOf(2,1),SnapshotRuleRestore.restore(frame,GkdRuleDocument.load(other.document).models,false).map { it.targetId })
        val window = GkdRuleDocument.saveSnapshot(GkdRuleDocument.empty(),rule(5000,980,115,7))
        assertTrue(SnapshotRuleRestore.restore(frame,listOf(window.rule),false).isEmpty())
        assertEquals(1,SnapshotRuleRestore.restore(frame.copy(selectedWindow=7),listOf(window.rule),false).single().targetId)
        val replaced = GkdRuleDocument.saveSnapshot(first.document,rule(6000,980,115),
            GkdRuleDocument.SnapshotSaveMode.REPLACE,listOf(first.rule))
        assertEquals(first.rule.id,SnapshotRuleRestore.restore(frame.copy(savedAt=6000),listOf(replaced.rule),false).single().rule.id)
        assertEquals(first.rule.id,SnapshotRuleRestore.restore(frame,listOf(replaced.rule),false).single().rule.id)
    }

    @Test fun shared111NodeSnapshotReplaysSelectionMarkerEditingAndPersistence() {
        val old = capturedImagePopups().first()
        val shape = old.copy(nodes=old.nodes.filter { it.id != 35 }.map { n ->
            n.copy(id=if (n.id > 35) n.id-1 else n.id, pid=if (n.pid > 35) n.pid-1 else n.pid,
                attr=JsonObject(n.attr + when {
                    n.id == 33 -> mapOf("childCount" to JsonPrimitive(3))
                    n.pid == 33 && n.attr.int("index") > 1 ->
                        mapOf("index" to JsonPrimitive(n.attr.int("index")-1))
                    else -> emptyMap()
                }))
        })
        val fixture = LearningSnapshot(shape,1440,3168,2000)
        val external = System.getenv("SHEEPSKIP_SHARED_REPLAY_ZIP")?.let { path ->
            java.util.zip.ZipFile(path).use { zip ->
                val snapshot = zip.getInputStream(zip.getEntry("snapshot.json")).bufferedReader().use {
                    kotlinx.serialization.json.Json.decodeFromString(LearningSnapshot.serializer(),it.readText())
                }
                val png = zip.getEntry("screenshot.png")?.let { entry ->
                    zip.getInputStream(entry).use { kotlin.io.encoding.Base64.encode(it.readBytes()) }
                }
                snapshot.copy(screenshotPng=png)
            }
        }
        for ((index,frame) in listOfNotNull(fixture,external).withIndex()) {
            frame.validate()
            assertEquals(111,frame.tree.nodes.size)
            assertTrue(frame.tree.complete)
            assertFalse(com.sheepskip.app.ai.AiSnapshotAdapter(frame.tree).incomplete)
            val (id,item) = frame.select(720,2292,frame.savedAt+1)
            assertEquals(25,id)
            assertEquals(LearnStrategy.STRUCTURE,item.strategy)
            assertEquals(SkipType.FULL_AD.key,item.skipType)
            frame.verify(id,item)
            val automatic = LearnedRuleFactory.fromSnapshot(item,frame.savedAt)
            assertEquals(setOf(25),selectorTargets(frame.tree,automatic.matchSelector))
            assertEquals(setOf(24),selectorTargets(frame.tree,automatic.contextSelectors.single()))
            assertThrows(IllegalArgumentException::class.java) { frame.verify(id,automatic.copy(contextSelectors=emptyList())) }
            println("111 replay[$index] selected=$id automatic_structure=valid marker=24")
            val marker = SnapshotLearning.imageMarkers(frame.tree,id,frame.width,frame.height).single()
            assertEquals(24,marker.nodeId)
            assertNotNull(marker.issue,marker.selector)
            val updated = frame.withImageMarker(id,item,marker.nodeId)
            val source = LearnedRuleFactory.fromSnapshot(updated,frame.savedAt,false,frame.selectedWindow)
            val base = GkdRuleDocument.load(GkdRuleDocument.fromModels(listOf(source))).models.single()
            val edit = GkdRuleDocument.customEdit(base)
            val changed = GkdRuleDocument.load(GkdRuleDocument.changeCustom(
                GkdRuleDocument.fromModels(listOf(base)),base,edit)).models.single()
            frame.verify(id,changed)
            val archive = LearningSnapshotStore(temp.newFolder("shared111-$index"))
            archive.save(frame)
            assertEquals(frame,archive.load(frame.savedAt))
            val saved = GkdRuleDocument.saveSnapshot(GkdRuleDocument.empty(),changed)
            frame.verify(id,saved.rule)
            val restoredEditor = SnapshotRuleRestore.restore(frame,listOf(saved.rule),false).single()
            assertEquals(id,restoredEditor.targetId)
            assertEquals(24,restoredEditor.markerId)
            assertEquals(GkdRuleDocument.customEdit(saved.rule),GkdRuleDocument.customEdit(restoredEditor.rule))
            assertEquals(setOf(25),selectorTargets(frame.tree,checkNotNull(saved.rule.matchSelector)))
            assertEquals(setOf(24),selectorTargets(frame.tree,saved.rule.contextSelectors.single()))
            println("111 replay[$index] marker=24 native_save=valid action=${saved.rule.actionKind}")
        }
    }

    @Test fun capturedPopupRuleSurvivesMovingAndScalingWithoutFrozenCoordinates() {
        for (page in capturedImagePopups()) {
            val rule = popupRule(page)
            val moved = page.copy(nodes=page.nodes.map { n ->
                if (n.id !in setOf(23,24,25)) n else n.copy(attr=JsonObject(n.attr + buildJsonObject {
                    put("left",n.attr.int("left")+12); put("right",n.attr.int("right")+12)
                    put("top",n.attr.int("top")-100); put("bottom",n.attr.int("bottom")-100)
                }))
            })
            SnapshotLearning.verify(moved,25,rule)
            val scaled = page.copy(nodes=page.nodes.map { n -> n.copy(attr=JsonObject(n.attr + buildJsonObject {
                for (key in listOf("left","top","right","bottom","width","height"))
                    put(key,n.attr.int(key)/2)
            })) })
            SnapshotLearning.verify(scaled,25,rule)
        }
    }

    @Test fun capturedPopupRuleRejectsHomeAfterDismissalAndChangedModalRoles() {
        for (page in capturedImagePopups()) {
            val rule = popupRule(page)
            val home = page.copy(nodes=page.nodes.filter { it.id !in 21..25 }.map { n ->
                when {
                    n.id == 19 -> n.copy(attr=JsonObject(n.attr + ("childCount" to JsonPrimitive(3))))
                    n.pid == 19 && n.attr.int("index")>1 -> n.copy(attr=JsonObject(
                        n.attr + ("index" to JsonPrimitive(n.attr.int("index")-1))))
                    else -> n
                }
            })
            assertFalse(com.sheepskip.app.ai.AiSnapshotAdapter(home).incomplete)
            assertTrue(selectorTargets(home,checkNotNull(rule.matchSelector)).isEmpty())
            assertTrue(rule.contextSelectors.all { selectorTargets(home,it).isEmpty() })
            for ((id,key,value) in listOf(
                Triple(22,"clickable",JsonPrimitive(false)), Triple(23,"clickable",JsonPrimitive(false)),
                Triple(24,"name",JsonPrimitive("android.widget.TextView")),
                Triple(24,"visibleToUser",JsonPrimitive(false)),
                Triple(25,"index",JsonPrimitive(1)), Triple(25,"width",JsonPrimitive(1400)),
                Triple(22,"bottom",JsonPrimitive(2000)), Triple(23,"bottom",JsonPrimitive(2400))
            )) {
                val changed = page.copy(nodes=page.nodes.map { n ->
                    if (n.id != id) n else n.copy(attr=JsonObject(n.attr + (key to value)))
                })
                assertTrue("$id/$key",selectorTargets(changed,checkNotNull(rule.matchSelector)).isEmpty())
            }
            assertThrows(IllegalArgumentException::class.java) {
                SnapshotLearning.verify(page.copy(complete=false),25,rule)
            }
        }
    }

    @Test fun duplicateAnonymousModalsNeverBecomeAnAutomaticMarker() {
        for (page in capturedImagePopups()) {
            val copies = page.nodes.filter { it.id in 21..25 }.map { n ->
                n.copy(id=n.id+200,pid=if (n.pid==19) 19 else n.pid+200,attr=
                    if (n.id != 21) n.attr else JsonObject(n.attr + ("index" to JsonPrimitive(4))))
            }
            val two = page.copy(nodes=page.nodes.map { n -> if (n.id!=19) n else
                n.copy(attr=JsonObject(n.attr + ("childCount" to JsonPrimitive(5)))) } + copies)
            assertFalse(com.sheepskip.app.ai.AiSnapshotAdapter(two).incomplete)
            assertNull(SnapshotLearning.pick(two,720,2292,1440,3168,false))
            val marker = SnapshotLearning.imageMarkers(two,25,1440,3168).single()
            assertNull(marker.selector)
            assertNull(marker.targetSelector)
            assertNotNull(marker.issue)
            val item = SnapshotLearning.draft(page,720,2292,1440,3168,false,2000)
            assertThrows(IllegalArgumentException::class.java) {
                LearningSnapshot(two,1440,3168,2000).withImageMarker(25,item,24)
            }
        }
    }

    @Test fun snapshotSharingDoesNotRedactSavedNodeStrings() {
        val literal = "原样示例 姓名 账号 13800138000 <node> & \"quoted\""
        val page = imagePopup().copy(nodes=imagePopup().nodes.map { n ->
            if (n.id!=2) n else n.copy(attr=JsonObject(n.attr + buildJsonObject {
                put("text",literal); put("desc",literal); put("id","demo:id/raw_personal_label")
            }))
        })
        val frame = LearningSnapshot(page,1080,2376,2000)
        val exported = SnapshotShareFiles.write(temp.newFolder("raw-share"),frame,versionName="test",versionCode=1)
        java.util.zip.ZipFile(exported).use { zip ->
            val restored = zip.getInputStream(zip.getEntry("snapshot.json")).bufferedReader().use {
                Json.decodeFromString(LearningSnapshot.serializer(),it.readText())
            }
            assertEquals(frame,restored)
            assertEquals(literal,restored.tree.nodes.single { it.id==2 }.attr.getValue("text").jsonPrimitive.content)
        }
    }

    @Test fun manualPosterAnchorUsesTheImageIdButStillActsOnClose() {
        val root = node(0,0,0,1080,2376).let { it.copy(attr=JsonObject(it.attr + ("childCount" to JsonPrimitive(3)))) }
        val close = node(1,880,75,160,90,"dismiss_banner")
        val image = node(2,60,210,960,1700).let { it.copy(attr=JsonObject(it.attr + buildJsonObject {
            put("name","android.widget.ImageView"); put("id","sdk.ui:id/promo_poster")
        })) }
        val badge = node(3,120,650,150,80,text="活动详情")
        val page = tree.copy(nodes=listOf(root,close,image,badge))
        val frame = LearningSnapshot(page,1080,2376,111L)
        val (id,item) = frame.select(980,115,112L)
        assertEquals(1,id)
        assertTrue(SnapshotLearning.anchor(page,140,700,1080,2376,id).contains("活动详情"))
        val marker = SnapshotLearning.imageAnchor(page,140,700,1080,2376,id)
        assertEquals(2,marker.first)
        assertEquals("[id=\"sdk.ui:id/promo_poster\"][visibleToUser=true]",marker.second)
        val marked = frame.applyAnchor(id,item,marker.second)
        assertEquals("dismiss_banner",marked.vid)
        frame.verify(id,marked)
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.imageAnchor(page,140,700,1080,2376,2) }
        val duplicate = badge.copy(attr=JsonObject(badge.attr + ("id" to JsonPrimitive("sdk.ui:id/promo_poster"))))
        val masked = badge.copy(attr=JsonObject(badge.attr + ("editable" to JsonPrimitive(true))))
        for (other in listOf(duplicate,masked)) assertThrows(IllegalArgumentException::class.java) {
            SnapshotLearning.imageAnchor(page.copy(nodes=listOf(root,close,image,other)),140,700,1080,2376,id)
        }
    }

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

    @Test fun largeSnapshotReopensAndVerifiesLastButtonInRecordingEvidence() {
        val root = ad.copy(attr = JsonObject(ad.attr + ("childCount" to JsonPrimitive(2501))))
        val filler = "a".repeat(1800) // The tree alone exceeds the external import budget.
        val page = tree.copy(nodes = listOf(root) + (1..2500).map { node(it,0,600,20,20,text=filler,visible=false) } +
            node(2501,880,75,160,90,"dismiss_banner"))
        assertTrue(Json.encodeToString(AiSnapshot.serializer(), page).encodeToByteArray().size > 4 * 1024 * 1024)
        val layer = SnapshotWindowLayer(21,1,true,true,page)
        val frame = LearningSnapshot(page,1080,2376,3111,windows=listOf(layer),selectedWindow=21)
        LearningSnapshotStore(temp.root).save(frame)
        val store = LearningSnapshotStore(temp.root)
        val restored = checkNotNull(store.load(3111))
        val (id, item) = restored.select(980,115,5000)
        assertEquals(2501,id)
        store.verifyCurrent(restored,id,item) { false }
        val evidence = RecordingNodeEvidence(3000,1,3111,21,100,3200,page,id)
        store.saveRecordingNodes(evidence)
        assertEquals(evidence,store.loadRecordingNodes(item.copy(batch=3000,step=1,time=3111)))
    }

    @Test fun wholeImageDoesNotUseAnUnrelatedHomeContainerOrGuessBetweenOverlays() {
        val home = node(2,30,180,980,1600,"home_feed")
        fun pick(vararg layers: AiSnapshotNode) = SnapshotLearning.imageAnchor(
            tree.copy(nodes=listOf(ad,blank) + layers),140,700,1080,2376,1)
        assertThrows(IllegalArgumentException::class.java) { pick(home) }
        val poster = node(3,60,210,960,1500,"promo_poster")
        assertEquals(3, pick(home,poster).first)
        assertThrows(IllegalArgumentException::class.java) { pick(poster,node(4,60,210,960,1500,"dialog_banner")) }
        val noId = node(4,60,210,960,1500).let { it.copy(pid=3,attr=JsonObject(it.attr +
            ("name" to JsonPrimitive("android.widget.ImageView")))) }
        assertEquals(3,pick(home,poster,noId).first)
        assertThrows(IllegalArgumentException::class.java) { pick(home,noId) }
    }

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
        val selected = archive.load(1000)!!.select(980,115,2000)
        assertNull(selected.second.activity)
        archive.load(1000)!!.verify(selected.first,selected.second) // the captured ad container supplies an independent marker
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
        val selected = unknown.select(980,115,2100)
        assertNull(selected.second.activity)
        unknown.verify(selected.first,selected.second)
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

    @Test fun unrelatedWindowContentCannotCancelAnExplicitSnapshotRead() {
        val session = SnapshotWindow(true) { 1000L }
        session.reading(8,tree.appId)
        assertTrue(session.ignoresContentRefresh(8,tree.appId))
        assertTrue(session.ignoresContentRefresh(99,"com.android.systemui"))
        assertTrue(session.ignoresContentRefresh(99,"com.other.notification"))
        assertFalse(session.ignoresContentRefresh(9,tree.appId))
        assertFalse(session.ignoresContentRefresh(8,"other.app"))
        assertFalse(session.ignoresContentRefresh(-1,"other.app"))
        assertFalse(session.ignoresContentRefresh(99,null))
        session.endRead()
        assertFalse(session.ignoresContentRefresh(8,tree.appId))
        assertFalse(session.ignoresContentRefresh(99,"com.android.systemui"))
    }

    @Test fun legacySnapshotImageOffsetsAreGuardedWithoutTouchingNativeSubscriptions() {
        val rule = Rule("learned:app.demo:snapshot:1000",RuleSource.LEARNED,RuleCategory.SPLASH,
            "app.demo","[vid=\"ivImage\"]",actionKind=ActionKind.CLICK_CENTER,
            position=RulePosition(left="width * 84250 / 100000",top="height * 7303 / 100000"))
        val screen = GlobalSplashPolicy.Box(0,0,1200,2670)
        assertTrue(SnapshotTapPolicy.rejects(rule,"android.widget.ImageView",screen,1200,2670))
        assertFalse(SnapshotTapPolicy.rejects(rule.copy(source=RuleSource.GKD),"android.widget.ImageView",screen,1200,2670))
        assertFalse(SnapshotTapPolicy.rejects(rule.copy(source=RuleSource.USER),"android.widget.ImageView",screen,1200,2670))
        assertFalse(SnapshotTapPolicy.rejects(rule.copy(position=null),"android.widget.ImageView",screen,1200,2670))
        assertFalse(SnapshotTapPolicy.rejects(rule.copy(actionKind=ActionKind.BACK),"android.widget.ImageView",screen,1200,2670))
        assertFalse(SnapshotTapPolicy.rejects(rule,"android.widget.ImageView",GlobalSplashPolicy.Box(950,100,1050,200),1200,2670))
        assertFalse(SnapshotTapPolicy.rejects(rule,"android.view.View",screen,1200,2670))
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
        assertFalse(Regex("\\[(?:left|top|right|bottom|width|height)=-?\\d+]").containsMatchIn(rule.matchSelector))
        assertTrue(rule.matchSelector.contains("left.minus(parent.left)=parent.width.div(27).times(22)"))
        assertEquals(setOf(1),selectorTargets(tree,rule.matchSelector))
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
        assertEquals("更新提示·自建",changed.note)
        frame.verify(id,changed)
        assertThrows(IllegalArgumentException::class.java) { frame.verify(id,changed.copy(matchSelector="[visibleToUser=true]")) }
    }

    @Test fun unknownOrdinaryPageStillRequiresIdentifiableTargetAndSafeControls() {
        val frame = LearningSnapshot(tree.copy(activityId=null),1080,2376,3500)
        frame.validate()
        val selected = frame.select(980,115,3600)
        assertNull(selected.second.activity)
        frame.verify(selected.first,selected.second)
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

    @Test fun updateDialogUsesSemanticHeadingWithoutVersionOrGeometry() {
        val root = node(0,0,0,1080,2376).branch(-1,0,4,0)
        val target = node(1,52,430,976,130,text="暂不更新",clickable=true).branch(0,0,0,1)
        val title = node(2,52,100,976,80,text="发现新版本 10.24.0.1215").branch(0,1,0,1)
        val subtitle = node(3,52,210,976,70,text="欢迎参加内测，抢先体验新版本~").branch(0,2,0,1)
        val update = node(4,52,300,976,90,text="立即更新",clickable=true).branch(0,3,0,1)
        val page = tree.copy(nodes=listOf(root,target,title,subtitle,update))
        val item = SnapshotLearning.draft(page,980,495,1080,2376,false,now = 1234, controlsOnly = false)
        assertNull(item.region)
        assertEquals("[text^=\"发现新版本\"][visibleToUser=true]", item.conditions.single())
        assertFalse(item.conditions.single().contains("10.24.0.1215"))
        val rule = LearnedRuleFactory.create(item)
        assertTrue(rule.matchSelector.contains("[text=\"暂不更新\"]"))
        assertFalse(rule.matchSelector.contains("[left="))
        assertFalse(rule.matchSelector.contains("[width="))
        SnapshotLearning.verify(page,1,item)
        val saved = load(rule).models.single()
        assertNull(saved.position)
        assertFalse(saved.learnedRegion)
        assertEquals(item.conditions.single(), SnapshotLearning.anchor(page,100,120,1080,2376,1))
        val next = page.copy(nodes = listOf(root, node(1,20,600,780,88,text="暂不更新",clickable=true),
            node(2,20,120,800,70,text="发现新版本V11.1.0"),subtitle,update))
        SnapshotLearning.verify(next,1,saved)
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(next,4,saved) }
        assertThrows(IllegalArgumentException::class.java) {
            SnapshotLearning.verify(next.copy(nodes=next.nodes.map { if (it.id == 2) title.copy(attr=JsonObject(
                title.attr + ("text" to JsonPrimitive("未发现新版本")))) else it }),1,saved)
        }
    }

    @Test fun wideTextViewReplaysWithDescriptionOrIdAndNoPixelConditions() {
        for (key in listOf("text", "desc", "vid", "id")) {
            val title = node(1,105,2400,1230,110).let { it.copy(attr=JsonObject(it.attr +
                ("desc" to JsonPrimitive("发现新版本：v10.24.0.1215")))) }
            val target = node(2,105,2955,1230,213).let { it.copy(attr=JsonObject(it.attr + buildJsonObject {
                put("name","android.widget.TextView")
                put(key, if (key == "vid" || key == "id") "later_button" else "暂不更新")
                if (key == "vid" || key == "id") put("text","暂不更新")
            })) }
            val page = tree.copy(nodes=listOf(node(0,0,0,1440,3200).branch(-1,0,2,0),title,target))
            val (id,item) = LearningSnapshot(page,1440,3200,111).select(720,3050,1234)
            val rule = load(LearnedRuleFactory.create(item)).models.single()
            assertEquals(2,id)
            assertEquals("[desc^=\"发现新版本\"][visibleToUser=true]", rule.contextSelectors.single())
            val label = if (key == "vid" || key == "id") "later_button" else "暂不更新"
            assertEquals("[$key=\"$label\"][name=\"android.widget.TextView\"][visibleToUser=true]",rule.matchSelector)
            assertFalse(rule.learnedRegion)
            assertNull(rule.position)
            SnapshotLearning.verify(page,id,rule)
        }
    }

    @Test fun ambiguousVersionHeadingsDoNotPinOneVersionOrBroadenOtherNumbers() {
        val root = node(0,0,0,1080,2376).branch(-1,0,3,0)
        val button = node(1,52,430,976,130,text="暂不更新",clickable=true)
        val first = node(2,52,100,976,80,text="发现新版本 1.2")
        val page = tree.copy(nodes=listOf(root,button,first,node(3,52,200,976,80,text="发现新版本 3.4")))
        assertTrue(LearningSnapshot(page,1080,2376,111).select(500,480,1234).second.conditions.isEmpty())
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.anchor(page,100,120,1080,2376,1) }
        val offer = page.copy(nodes=listOf(root.branch(-1,0,2,0),button,node(2,52,100,976,80,text="限时优惠 12.50")))
        assertEquals("[text=\"限时优惠 12.50\"][visibleToUser=true]",SnapshotLearning.anchor(offer,100,120,1080,2376,1))
    }

    @Test fun fullWindowLayerDoesNotOverrideAControlAndExplicitPointsStayRelative() {
        val layer = node(1,0,0,1080,2376,"promo_surface",clickable=true).branch(0,0,2,1)
        val child = node(2,880,75,160,90).branch(1,0,0,2)
        val target = node(3,50,410,980,120,"later_button","暂不更新",true).branch(1,1,0,2)
        val page = tree.copy(nodes=listOf(ad,layer,child,target))
        assertEquals(2,SnapshotLearning.pick(page,980,115,1080,2376,false)?.id)
        val item = SnapshotLearning.draft(page,300,450,1080,2376,true,111)
        val rule = LearnedRuleFactory.create(item)
        assertNotNull(rule.position)
        assertTrue(rule.matchSelector.contains("later_button"))
        assertFalse(rule.matchSelector.contains("[width="))
        SnapshotLearning.verify(page,3,rule)
    }

    @Test fun anonymousChildCanUseItsNamedParentWithoutFixedBounds() {
        fun panel(x: Int) = tree.copy(nodes=listOf(ad,node(1,x,50,270,160,"banner_controls").branch(0,0,1,1),
            node(2,x+40,75,160,90).branch(1,0,0,2)))
        val page = panel(800)
        val rule = load(LearnedRuleFactory.create(draft(page))).models.single()
        assertTrue(rule.matchSelector.contains("[parent.vid=\"banner_controls\"]"))
        assertFalse(rule.matchSelector.contains("[left="))
        SnapshotLearning.verify(panel(300),2,rule)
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
            // Disabled nodes do not win point selection, but still count in native matching.
            node(6,880,75,160,90,text="跳过 1秒").branch(5,0,0,2).let { n ->
                n.copy(attr=JsonObject(n.attr + ("enabled" to JsonPrimitive(false))))
            }))
        val rule = selected(page)
        assertTrue(rule.learnedRegion)
        assertTrue(rule.matchSelector.contains("[parent.vid=\"banner_controls\"]"))
        assertFalse(Regex("\\[(?:left|top|right|bottom|width|height)=-?\\d+]").containsMatchIn(rule.matchSelector))
        assertTrue(rule.matchSelector.contains("left.minus(parent.left)=parent.width.div(27).times(8)"))
        assertEquals(setOf(2),selectorTargets(page,rule.matchSelector))
        SnapshotLearning.verify(page,2,rule)
        for (other in listOf(4,6)) assertThrows(IllegalArgumentException::class.java) {
            SnapshotLearning.verify(page,other,rule)
        }
        for (changed in listOf(resized(page,2160,4752),resized(page,1080,2376,71,113))) {
            assertEquals(setOf(2),selectorTargets(changed,rule.matchSelector))
            SnapshotLearning.verify(changed,2,rule)
        }
        val brokenParent = page.copy(nodes=page.nodes.map { if (it.id == 1)
            it.copy(attr=JsonObject(it.attr + ("vid" to JsonPrimitive("other_controls")))) else it })
        assertTrue(selectorTargets(brokenParent,rule.matchSelector).isEmpty())
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(brokenParent,2,rule) }
        val wrongLabel = page.copy(nodes=page.nodes.map { if (it.id == 2)
            it.copy(attr=JsonObject(it.attr + ("text" to JsonPrimitive("立即体验")))) else it })
        assertTrue(selectorTargets(wrongLabel,rule.matchSelector).isEmpty())
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(wrongLabel,2,rule) }
    }

    @Test fun anonymousRegionNativeRatiosSurviveArchiveResizeMovementAndLayoutPreservingRotation() {
        // Fractions do not round: all four edges use reduced native rem/div/times arithmetic.
        val page = tree.copy(activityId=null,nodes=listOf(
            node(0,0,0,1200,2400,"ad_container").branch(-1,0,1,0),
            node(1,900,200,100,100).branch(0,0,0,1)))
        val frame = LearningSnapshot(page,1200,2400,17000)
        val store = LearningSnapshotStore(temp.root)
        store.save(frame)
        val original = checkNotNull(store.load(17000))
        val id = original.select(975,225,17001).first
        val candidate = SnapshotLearning.draft(original.tree,975,225,1200,2400,true,17001)
        assertEquals(1,id)
        val rule = load(LearnedRuleFactory.fromSnapshot(candidate,frame.savedAt)).models.single()
        original.verify(id,rule)
        assertFalse(Regex("\\[(?:left|top|right|bottom|width|height)=-?\\d+]").containsMatchIn(rule.matchSelector))
        assertTrue(rule.matchSelector.contains("left.minus(parent.left)=parent.width.div(4).times(3)"))
        assertEquals("width * 75000 / 100000",rule.position?.left)
        assertEquals("height * 25000 / 100000",rule.position?.top)
        assertEquals(setOf(id),selectorTargets(page,rule.matchSelector))
        val saved = GkdRuleDocument.saveSnapshot(GkdRuleDocument.empty(),rule,now=17002)
        val restored = SnapshotRuleRestore.restore(original,GkdRuleDocument.load(saved.document).models,false).single()
        assertEquals(id,restored.targetId)
        assertEquals(rule.matchSelector,restored.rule.matchSelector)
        assertEquals(rule.position,restored.rule.position)
        for (changed in listOf(resized(page,600,1200),resized(page,2400,4800,73,91),
                resized(page,2400,1200),resized(page,2400,1200,101,203))) {
            assertEquals(setOf(id),selectorTargets(changed,restored.rule.matchSelector))
            SnapshotLearning.verify(changed,id,restored.rule)
        }
        fun changed(id: Int, fields: JsonObject) = page.copy(nodes=page.nodes.map {
            if (it.id == id) it.copy(attr=JsonObject(it.attr + fields)) else it
        })
        val invalid = listOf(
            changed(0,buildJsonObject { put("vid","home_feed") }),
            changed(0,buildJsonObject { put("name","android.widget.FrameLayout") }),
            changed(1,buildJsonObject { put("left",901); put("right",1001) }),
            changed(1,buildJsonObject { put("bottom",301); put("height",101) }),
            changed(0,buildJsonObject { put("width",0) }),
            resized(page,1201,2400), // non-divisible parent dimensions must not silently round the ratio
            changed(1,buildJsonObject { put("left",1201); put("right",1301) }),
            page.copy(nodes=listOf(page.nodes.first().branch(-1,0,2,0),page.nodes.last(),
                node(2,0,1000,100,100).branch(0,1,0,1))))
        for (broken in invalid) {
            assertTrue(selectorTargets(broken,restored.rule.matchSelector).isEmpty())
            assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(broken,id,restored.rule) }
        }
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(page.copy(complete=false),id,rule) }
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.verify(page,id,rule.copy(contextSelectors=emptyList())) }
    }

    @Test fun unanchoredRegionsRejectAnonymousRootsAndInvalidParentBounds() {
        val anonymousRoot = tree.copy(nodes=listOf(node(0,0,0,1080,2376)))
        assertThrows(IllegalArgumentException::class.java) { draft(anonymousRoot,force=true) }
        val invalidParent = tree.copy(nodes=listOf(ad.copy(attr=JsonObject(ad.attr + ("width" to JsonPrimitive(0)))),blank))
        assertThrows(IllegalArgumentException::class.java) { draft(invalidParent) }
        val outsideParent = tree.copy(nodes=listOf(ad.branch(-1,0,1,0),
            node(1,800,50,200,160).branch(0,0,1,1),node(2,950,75,80,80).branch(1,0,0,2)))
        assertThrows(IllegalArgumentException::class.java) { draft(outsideParent) }
        val rootRule = LearnedRuleFactory.create(draft(tree.copy(nodes=listOf(ad,node(1,120,680,300,70,text="广告")))))
        assertTrue(rootRule.matchSelector.contains("[vid=\"ad_container\"]"))
        assertTrue(rootRule.matchSelector.contains("[parent=null]"))
        assertFalse(Regex("\\[(?:left|top|right|bottom|width|height)=-?\\d+]").containsMatchIn(rootRule.matchSelector))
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

    @Test fun disabledVisibleBadgeDoesNotFallThroughToAnAdvertisingImage() {
        val poster = node(1,0,0,1080,2376,"ivImage",clickable=true).let { it.copy(attr=JsonObject(it.attr +
            ("name" to JsonPrimitive("android.widget.ImageView")))) }.branch(0,0,0,1)
        val disabled = node(2,875,130,180,108,"tvCounter","剩余04s").let {
            it.copy(attr=JsonObject(it.attr + ("enabled" to JsonPrimitive(false)))) }.branch(0,1,0,1)
        val root = node(0,0,0,1080,2376,"splash_container").branch(-1,0,2,0)
        val page = tree.copy(nodes=listOf(root,poster,disabled))
        assertNull(SnapshotLearning.pick(page,980,180,1080,2376,false))
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.draft(page,980,180,1080,2376,false,5000) }
        val close = node(3,950,140,60,60,"ivClose",clickable=true).branch(0,2,0,1)
        val labelled = page.copy(nodes=listOf(root.copy(attr=JsonObject(root.attr + ("childCount" to JsonPrimitive(3)))),poster,
            disabled.copy(attr=JsonObject(disabled.attr + mapOf("left" to JsonPrimitive(600),"right" to JsonPrimitive(780)))),close))
        assertEquals(3,SnapshotLearning.pick(labelled,980,170,1080,2376,false)?.id)
    }

    @Test fun fullScreenAdvertisingImageCannotAutomaticallyBecomeAnOffsetCloseTarget() {
        val root = node(0,0,0,1080,2376,"splash_container")
        val poster = node(1,0,0,1080,2376,"ivImage",clickable=true).let { it.copy(attr=JsonObject(it.attr +
            ("name" to JsonPrimitive("android.widget.ImageView")))) }
        val page = tree.copy(nodes=listOf(root,poster))
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.draft(page,980,180,1080,2376,false,5000) }
        assertThrows(IllegalArgumentException::class.java) { SnapshotLearning.draft(page,980,180,1080,2376,true,5000) }
    }

    @Test fun suppliedMisclickLogImageTargetIsBlockedButIndependentCloseRemainsAvailable() {
        val file = java.io.File("D:/Downloads/羊跳跳_诊断日志_20261225_131304.zip")
        org.junit.Assume.assumeTrue("Optional local diagnostic",file.isFile)
        java.util.zip.ZipFile(file).use { zip ->
            val d = zip.getInputStream(zip.getEntry("gkd/diagnostic.json")).reader().use {
                Json.parseToJsonElement(it.readText()).jsonObject
            }
            val definition = d.getValue("ruleDefinitions").jsonObject.values.map { it.jsonObject }
                .single { it["definition"]?.jsonObject?.get("position")?.jsonObject?.get("left")?.jsonPrimitive?.content == "width * 84250 / 100000" }
            val raw = definition.getValue("definition").jsonObject
            val native = GkdRuleDocument.load(buildJsonObject {
                put("id",-2); put("name","log replay"); put("version",1)
                put("apps",buildJsonArray { add(buildJsonObject {
                    put("id","com.mf22eaaad8.pe45a96a52.ac0be335ea20261220.rt45")
                    put("groups",buildJsonArray { add(buildJsonObject {
                        put("key",0); put("name","log replay"); put("rules",buildJsonArray { add(raw) })
                    }) })
                }) })
            }).models.single().copy(source=RuleSource.LEARNED,id="learned:log:snapshot:1798171243947")
            val targets = d.getValue("keyEvents").jsonArray.map { it.jsonObject }.mapNotNull { e ->
                (e["actionTarget"] as? JsonObject)?.takeIf { it["viewId"]?.jsonPrimitive?.content?.endsWith("/ivImage") == true }
            }
            assertEquals(2,targets.size)
            for (target in targets) assertTrue(SnapshotTapPolicy.rejects(native,"android.widget.ImageView",
                GlobalSplashPolicy.Box(target.getValue("left").jsonPrimitive.int,target.getValue("top").jsonPrimitive.int,
                    target.getValue("right").jsonPrimitive.int,target.getValue("bottom").jsonPrimitive.int),1200,2670))
            assertFalse(SnapshotTapPolicy.rejects(native.copy(position=null),"android.widget.ImageView",
                GlobalSplashPolicy.Box(561,2238,639,2316),1200,2670))
        }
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
