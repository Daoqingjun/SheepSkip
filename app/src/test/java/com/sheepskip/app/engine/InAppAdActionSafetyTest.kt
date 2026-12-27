package com.sheepskip.app.engine

import java.io.File
import org.junit.Assert.*
import org.junit.Test
import com.sheepskip.app.engine.InAppAdActionSafety.Box
import com.sheepskip.app.engine.InAppAdActionSafety.Flow
import com.sheepskip.app.engine.InAppAdActionSafety.Part

class InAppAdActionSafetyTest {
    private class Node(var part: Part) {
        var parent: Node? = null
        val children = arrayListOf<Node>()
        fun add(node: Node): Node { node.parent = this; children.add(node); return node }
    }
    private class Tree : InAppAdActionSafety.Tree<Node> {
        var acquired = 0
        var released = 0
        override fun part(node: Node) = node.part
        override fun parent(node: Node) = node.parent?.also { acquired++ }
        override fun count(node: Node) = node.children.size
        override fun child(node: Node, index: Int) = node.children.getOrNull(index)?.also { acquired++ }
        override fun same(a: Node, b: Node) = a === b
        override fun release(node: Node) { released++ }
    }
    private fun node(id: String, box: Box, text: String = "", clickable: Boolean = false) =
        Node(Part(id, box, box.width, box.height, id = id, text = text, clickable = clickable))
    private fun overlay(id: String, box: Box, clickable: Boolean = true) =
        node(id, box, clickable = clickable).also { it.part = it.part.copy(order = 1) }
    private data class Scene(val root: Node, val viewport: Node, val card: Node, val button: Node)
    private fun scene(bottom: Int = 1200, flow: Flow = Flow.ARTICLE): Scene {
        val root = node("root", Box(0, 0, 900, 1200))
        val view = root.add(node("viewport", Box(0, 0, 900, bottom)))
        val card = view.add(node(if (flow != Flow.COOLAPK) "ad_container" else "com.coolapk.market:id/coolapk_card_view",
            Box(0, 600, 900, 1200)))
        val button = card.add(node("button", Box(800, 610, 880, 650), if (flow == Flow.ARTICLE) "广告" else "", true))
        return Scene(root, view, card, button)
    }
    private fun inspect(s: Scene, flow: Flow = Flow.ARTICLE, button: Node = s.button): InAppAdActionSafety.Decision {
        val tree = Tree()
        val result = InAppAdActionSafety.inspect(flow, button, s.root.part.box, tree)
        assertEquals("all acquired nodes released", tree.acquired, tree.released)
        return result
    }

    @Test fun relaxedExposureAllowsASliverWithoutAMinimumCardRatio() {
        for (flow in Flow.entries) {
            val s = scene(bottom = 650, flow = flow)
            assertTrue("$flow: a matched visible button does not require a mostly visible card", inspect(s, flow).allowed)
        }
    }

    @Test fun relaxedExposureIgnoresAncestorContainmentEvenWithoutOverlap() {
        for (flow in Flow.entries) {
            val s = scene(flow = flow)
            s.viewport.part = s.viewport.part.copy(box = Box(0, 0, 900, 600))
            assertTrue("$flow: ancestor bounds are not an extra display veto", inspect(s, flow).allowed)
        }
    }

    @Test fun relaxedExposureAllowsPartiallyOnScreenTargetsWithoutChangingTheirBounds() {
        for (flow in Flow.entries) {
            val s = scene(flow = flow)
            val box = Box(800, 1195, 880, 1235)
            s.button.part = s.button.part.copy(box = box)
            assertTrue("$flow: partial on-screen exposure is sufficient", inspect(s, flow).allowed)
            assertEquals(box, s.button.part.box)
        }
    }

    @Test fun relaxedExposureStillRejectsFullyOffscreenTargetsAndInvalidScreens() {
        for (flow in Flow.entries) {
            val s = scene(flow = flow)
            for (box in listOf(Box(800, 1200, 880, 1240), Box(-80, 610, 0, 650),
                    Box(800, -40, 880, 0), Box(900, 610, 980, 650))) {
                s.button.part = s.button.part.copy(box = box)
                val result = inspect(s, flow)
                assertEquals("ad_button_offscreen", result.reason)
                assertEquals(0L, result.visibleArea)
            }
            assertFalse(InAppAdActionSafety.inspect(flow, s.button, Box(0, 0, 0, 0), Tree()).allowed)
        }
    }

    @Test fun coolapkLoggedAncestorClippingNoLongerVetoesVisibleTargets() {
        val root = node("root", Box(0, 0, 1440, 3168))
        // Both shapes were rejected as ancestor_viewport in the 197 diagnostic archive.
        val parent = root.add(node("parent", Box(0, 0, 1440, 2300)))
        val close = parent.add(node("close", Box(1314, 2332, 1384, 2402), clickable = true))
        assertTrue(InAppAdActionSafety.inspect(Flow.COOLAPK, close, root.part.box, Tree()).allowed)
        val menu = root.add(node("menu", Box(172, 1144, 1268, 1187)))
        val feedback = menu.add(node("feedback", Box(172, 1144, 1268, 1215), clickable = true))
        assertTrue(InAppAdActionSafety.inspect(Flow.COOLAPK, feedback, root.part.box, Tree()).allowed)
    }

    @Test fun relaxedExposureStillRejectsInvisibleOrEmptyTargetsForEveryFlow() {
        for (flow in Flow.entries) {
            val s = scene(flow = flow)
            s.button.part = s.button.part.copy(visible = false)
            assertEquals("ad_button_unproven", inspect(s, flow).reason)
            s.button.part = s.button.part.copy(visible = true, box = Box(0, 0, 0, 40))
            assertEquals("ad_button_unproven", inspect(s, flow).reason)
        }
    }

    @Test fun wechatVisibilityGuardReadsOnlyTheMatchedTarget() {
        for (flow in listOf(Flow.ARTICLE,Flow.MOMENTS)) {
            val s = scene()
            repeat(80) { s.root.add(overlay("external$it",s.button.part.box)) }
            val tree = object : InAppAdActionSafety.Tree<Node> by Tree() {
                override fun part(node: Node): Part {
                    assertSame(s.button, node)
                    return node.part
                }
                override fun parent(node: Node): Node? = error("no ancestor reads")
                override fun count(node: Node): Int = error("no subtree reads")
                override fun child(node: Node,index: Int): Node? = error("no subtree reads")
            }
            assertTrue(InAppAdActionSafety.inspect(flow,s.button,s.root.part.box,tree).allowed)
        }
    }

    @Test fun momentsFirstStepAllowsPartialExposureAndFollowupsRemainNative() {
        val moments = rule("com.tencent.mm","分段广告-朋友圈广告")
        assertEquals(Flow.MOMENTS,InAppAdActionSafety.flow(moments))
        for (keys in listOf(listOf(0),listOf(1,2),listOf(25)))
            assertNull(InAppAdActionSafety.flow(moments,keys))
        val s = scene()
        s.button.part = s.button.part.copy(box=Box(800,1195,880,1235),parentWidth=80,parentHeight=40)
        assertTrue(inspect(s,Flow.MOMENTS).allowed)
    }

    @Test fun momentsThinStripAndFullButtonBothPassExposureAdmission() {
        val root = node("root",Box(0,0,1440,3168))
        val button = root.add(node("com.tencent.mm:id/kbe",Box(240,3163,1399,3245),clickable=true))
        button.part = button.part.copy(parentWidth=1159,parentHeight=82)
        repeat(50) {
            assertTrue(InAppAdActionSafety.inspect(Flow.MOMENTS,button,root.part.box,Tree()).allowed)
        }
        button.part = button.part.copy(box=Box(240,1968,1399,2050))
        assertTrue(InAppAdActionSafety.inspect(Flow.MOMENTS,button,root.part.box,Tree()).allowed)
    }

    @Test fun readPruningNeverDescendsIntoABranchThatCannotCoverTheTarget() {
        for (order in listOf(0, -1)) {
            val s = scene()
            val background = s.root.add(node("background", s.root.part.box))
            background.part = background.part.copy(order = order)
            repeat(40) { background.add(node("body$it", s.root.part.box)).add(node("text$it", s.root.part.box)) }
            val base = Tree()
            var childReads = 0
            val tree = object : InAppAdActionSafety.Tree<Node> by base {
                override fun child(node: Node, index: Int): Node? {
                    childReads++
                    return base.child(node, index)
                }
            }
            val result = InAppAdActionSafety.inspect(Flow.ARTICLE, s.button, s.root.part.box, tree)
            assertTrue(result.allowed)
            assertEquals("WeChat clipping does not enumerate siblings", 0, childReads)
            assertEquals(base.acquired, base.released)
        }
    }
    @Test fun readPruningKeepsBudgetForARealOverlayAfterDeepBackgroundContent() {
        val s = scene(flow = Flow.COOLAPK)
        val background = s.root.add(node("background", s.root.part.box))
        repeat(48) { index ->
            val column = background.add(node("column$index", s.root.part.box))
            repeat(5) { column.add(node("text$index-$it", s.root.part.box)) }
        }
        s.root.add(overlay("actual_cover", s.button.part.box))
        assertEquals("ad_button_covered", inspect(s,Flow.COOLAPK).reason)
    }
    @Test fun readPruningSamplesEachPartOnlyOncePerInspectionButNeverAcrossInspections() {
        val s = scene()
        s.root.add(overlay("bottom_band", Box(0, 1100, 900, 1200)))
        val samples = hashMapOf<Node, Int>()
        val base = Tree()
        val tree = object : InAppAdActionSafety.Tree<Node> by base {
            override fun part(node: Node): Part {
                samples[node] = samples.getOrDefault(node, 0) + 1
                return base.part(node)
            }
        }
        assertTrue(InAppAdActionSafety.inspect(Flow.ARTICLE, s.button, s.root.part.box, tree).allowed)
        assertTrue("attributes are sampled once", samples.values.all { it == 1 })
        samples.clear()
        s.button.part = s.button.part.copy(box = Box(800, 1190, 880, 1230))
        assertTrue(InAppAdActionSafety.inspect(Flow.ARTICLE, s.button, s.root.part.box, tree).allowed)
        assertEquals(1, samples[s.button])
        assertEquals(base.acquired, base.released)
    }

    private fun articleOverflow(buttonBox: Box, wrapperBox: Box): Scene {
        val root = node("root", Box(0, 0, 1440, 3168))
        val web = root.add(node("web", Box(0, 150, 1440, 3000)))
        web.part = web.part.copy(className = "android.webkit.WebView", scrollable = true)
        val anchor = web.add(node("html_anchor", wrapperBox))
        val button = anchor.add(node("button", buttonBox, clickable = true))
        return Scene(root, web, anchor, button)
    }
    @Test fun articleEntryCanOverflowANonClippingHtmlWrapper() {
        val s = articleOverflow(Box(1214, 704, 1398, 776), Box(0, 0, 1374, 3000))
        assertTrue(inspect(s).allowed)
    }
    @Test fun articleFeedbackCanOverflowItsHtmlAnchor() {
        val s = articleOverflow(Box(930, 598, 1388, 714), Box(0, 0, 951, 3000))
        assertTrue(inspect(s).allowed)
    }

    @Test fun articleAllowsPartialExposureAtTheWebViewViewport() {
        val s = articleOverflow(Box(1214, 704, 1398, 776), Box(0, 0, 1374, 3000))
        s.viewport.part = s.viewport.part.copy(box = Box(0, 150, 1380, 3000))
        assertTrue(inspect(s).allowed)
    }
    @Test fun articleAllowsOverflowAtANestedScrollingViewport() {
        val s = articleOverflow(Box(1214, 704, 1398, 776), Box(0, 0, 1374, 3000))
        s.card.part = s.card.part.copy(scrollable = true)
        assertTrue(inspect(s).allowed)
    }
    @Test fun articleAllowsPartialScreenExposure() {
        val s = articleOverflow(Box(1214, 704, 1398, 776), Box(0, 0, 1374, 3000))
        s.root.part = s.root.part.copy(box = Box(0, 0, 1350, 3168))
        assertTrue(inspect(s).allowed)
    }
    @Test fun articleNoLongerRequiresACardRatioInWebView() {
        val s = scene()
        s.viewport.part = s.viewport.part.copy(className = "android.webkit.WebView", scrollable = true)
        val wrapper = node("html_wrapper", Box(0, 0, 900, 900))
        s.viewport.children.clear()
        s.viewport.add(wrapper).add(s.card)
        assertTrue(inspect(s).allowed)
        s.viewport.part = s.viewport.part.copy(box = Box(0, 0, 900, 900))
        assertTrue(inspect(s).allowed)
    }
    @Test fun articleNativeViewsWithoutWebContentAllowPartialExposure() {
        val s = scene(900)
        assertTrue(inspect(s).allowed)
    }
    @Test fun coolapkWebContentAllowsOverflowOutsideAncestors() {
        val s = articleOverflow(Box(1214, 704, 1398, 776), Box(0, 0, 1374, 3000))
        assertTrue(inspect(s, Flow.COOLAPK).allowed)
    }
    @Test fun articleFollowupsBypassDisplayGuardButCoolapkKeepsOverlayInspection() {
        val article = rule("com.tencent.mm", "分段广告-公众号文章内广告")
        assertEquals(Flow.ARTICLE, InAppAdActionSafety.flow(article, emptyList()))
        for (preKeys in listOf(listOf(0), listOf(20), listOf(20, 25)))
            assertNull(InAppAdActionSafety.flow(article, preKeys))
        val coolapk = rule("com.coolapk.market", "分段广告-信息流广告")
        assertEquals(Flow.COOLAPK, InAppAdActionSafety.flow(coolapk, listOf(0)))
        val host = File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        assertTrue(host.contains("InAppAdActionSafety.flow(model, rule.parameters.preKeys)"))
    }

    @Test fun displayOnlyIgnoresHiddenNamedAncestorWhenGeometryIsComplete() {
        val s = scene(flow = Flow.COOLAPK)
        s.viewport.part = s.viewport.part.copy(visible = false, enabled = false, focusable = true)
        assertTrue(inspect(s, Flow.COOLAPK).allowed)
    }
    @Test fun displayOnlyDoesNotVetoOnWideSiblingTrees() {
        val s = scene()
        repeat(80) { s.card.add(node("content$it", Box(0, 700, 200, 800))) }
        assertTrue(inspect(s).allowed)
    }
    @Test fun displayOnlyLeavesMenuSemanticsToTheSubscription() {
        val s = scene()
        s.card.add(node("feedback", Box(0, 700, 300, 800), "不感兴趣"))
        assertTrue(inspect(s).allowed)
    }
    @Test fun displayOnlyDoesNotRequireAnExactContainerId() {
        val s = scene()
        s.card.part = s.card.part.copy(id = "provider.new_container")
        assertTrue(inspect(s).allowed)
    }
    @Test fun fullScreenInvisibleRootAndIntermediateAncestorsDoNotVetoTheButton() {
        val s = scene(flow = Flow.COOLAPK)
        s.root.part = s.root.part.copy(visible = false, id = "android:id/content")
        s.viewport.part = s.viewport.part.copy(visible = false)
        assertTrue(inspect(s, Flow.COOLAPK).allowed)
    }
    @Test fun noExactRootIdentityOrCompleteParentChainIsRequired() {
        val s = scene()
        s.card.parent = null
        assertTrue(inspect(s).allowed)
    }
    @Test fun ancestorCycleIsBoundedAndReleasesNodes() {
        val s = scene(flow = Flow.COOLAPK)
        s.root.parent = s.viewport
        assertTrue(inspect(s, Flow.COOLAPK).allowed)
    }
    @Test fun deepAncestryIsBoundedWithoutAnIncompleteTreeVeto() {
        val s = scene(flow = Flow.COOLAPK)
        var parent = s.root
        repeat(80) { parent = node("ancestor$it", s.root.part.box).also { p -> parent.parent = p } }
        assertTrue(inspect(s, Flow.COOLAPK).allowed)
    }
    @Test fun missingSiblingDoesNotInvalidateKnownCompleteGeometry() {
        val s = scene()
        val tree = object : InAppAdActionSafety.Tree<Node> by Tree() {
            override fun child(node: Node, index: Int): Node? = null
        }
        assertTrue(InAppAdActionSafety.inspect(Flow.ARTICLE, s.button, s.root.part.box, tree).allowed)
    }
    @Test fun unrelatedLabelsAndDescriptionNeverChangeAdmission() {
        val s = scene()
        s.button.part = s.button.part.copy(text = "感谢你的反馈", desc = "无法关闭", className = "provider.Custom")
        assertTrue(inspect(s).allowed)
    }
    @Test fun noPermanentAttemptLedgerBlocksRepeatedDisplayedTargets() {
        val s = scene()
        repeat(300) { assertTrue(inspect(s).allowed) }
        val host = File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        assertFalse(host.contains("inAppAdAttempts"))
    }
    @Test fun refreshedTargetDoesNotRequireSemanticEqualityOrASecondSelectorQuery() {
        val bridge = File("src/main/java/com/sheepskip/app/engine/InAppAdTargetReader.kt").readText()
        assertTrue(bridge.contains("!target.refresh()"))
        assertFalse(bridge.contains("rematch"))
        assertFalse(bridge.contains("node.text"))
        val s = scene()
        s.button.part = s.button.part.copy(identity = "new_snapshot", order = 99, text = "new label")
        assertTrue(inspect(s).allowed)
    }
    @Test fun webViewCssDimensionsDoNotHaveToEqualPhysicalScreenPixels() {
        val s = scene()
        s.viewport.part = s.viewport.part.copy(className = "android.webkit.WebView")
        s.button.part = s.button.part.copy(box = Box(51, 656, 181, 714), parentWidth = 38, parentHeight = 17)
        assertTrue(inspect(s).allowed)
        s.viewport.part = s.viewport.part.copy(box = Box(0, 0, 900, 690))
        assertTrue(inspect(s).allowed)
    }
    @Test fun absentTransformOrParentDimensionsAreNotIndependentVetoes() {
        val s = scene()
        s.button.part = s.button.part.copy(parentWidth = 0, parentHeight = 0)
        assertTrue(inspect(s).allowed)
        s.button.part = s.button.part.copy(parentWidth = 23, parentHeight = 12)
        assertTrue(inspect(s).allowed)
    }
    @Test fun matchedButtonsDoNotDependOnParentOrWindowPixelDimensions() {
        for (flow in Flow.entries) {
            val s = scene(flow = flow)
            for ((width, height) in listOf(61 to 61, 61 to 62, 62 to 61, 300 to 160)) {
                s.button.part = s.button.part.copy(box = Box(500, 610, 500 + width, 610 + height),
                    parentWidth = 1440, parentHeight = 3168, windowBox = Box(0, 0, 2880, 6336))
                s.root.part = s.root.part.copy(windowBox = Box(0, 0, 900, 1200))
                assertTrue("$flow: physical button=$width x $height", inspect(s, flow).allowed)
            }
        }
    }
    @Test fun geometryAdmissionIsInvariantAcrossRotationScalingAndWindowOffsets() {
        for (flow in Flow.entries) for (rotated in listOf(false, true)) for (scale in listOf(1, 2, 4)) {
            val s = scene(flow = flow)
            fun transform(box: Box): Box {
                val b = if (rotated) Box(box.top, box.left, box.bottom, box.right) else box
                return Box(100 + b.left * scale, 200 + b.top * scale,
                    100 + b.right * scale, 200 + b.bottom * scale)
            }
            listOf(s.root, s.viewport, s.card, s.button).forEach { n ->
                n.part = n.part.copy(box = transform(n.part.box), parentWidth = 6000, parentHeight = 6000)
            }
            s.card.part = s.card.part.copy(parentWidth = s.card.part.box.width, parentHeight = s.card.part.box.height)
            assertTrue("$flow rotated=$rotated scale=$scale", inspect(s, flow).allowed)
            s.viewport.part = s.viewport.part.copy(box = transform(Box(0, 0, 900, 900)))
            assertTrue("partial card exposure is allowed across transforms", inspect(s, flow).allowed)
            s.viewport.part = s.viewport.part.copy(box = s.root.part.box)
            val b = s.button.part.box
            s.viewport.part = s.viewport.part.copy(box = Box(s.root.part.box.left, s.root.part.box.top,
                b.right - 1, s.root.part.box.bottom))
            assertTrue("ancestor containment is not required across transforms", inspect(s, flow).allowed)
        }
    }
    @Test fun windowLocalDimensionsDoNotVetoAContainedMatchedButton() {
        val s = scene()
        s.root.part = s.root.part.copy(windowBox = Box(0, 0, 450, 600))
        s.button.part = s.button.part.copy(parentWidth = 40, parentHeight = 20, windowBox = Box(400, 305, 440, 325))
        assertTrue(inspect(s).allowed)
        s.button.part = s.button.part.copy(box = Box(800, 610, 860, 650))
        assertTrue(inspect(s).allowed)
        s.viewport.part = s.viewport.part.copy(box = Box(0, 0, 850, 1200))
        assertTrue(inspect(s).allowed)
    }
    @Test fun nonUniformWindowScaleDoesNotBecomeAnExtraVeto() {
        val s = scene()
        s.root.part = s.root.part.copy(windowBox = Box(0, 0, 450, 500))
        s.button.part = s.button.part.copy(parentWidth = 40, parentHeight = 20, windowBox = Box(400, 305, 440, 325))
        assertTrue(inspect(s).allowed)
    }
    @Test fun formerTwoThirdsBoundaryNoLongerChangesAdmission() {
        for (flow in Flow.entries) for (bottom in listOf(999, 1000, 1001, 1200))
            assertTrue(inspect(scene(bottom, flow), flow).allowed)
    }
    @Test fun halfShownAdCanProceedAndCoolapkAreaRemainsDiagnosticOnly() {
        val result = inspect(scene(900, Flow.COOLAPK), Flow.COOLAPK)
        assertTrue(result.allowed)
        assertEquals(270000L, result.visibleArea)
        assertEquals(540000L, result.fullArea)
    }
    @Test fun horizontalCardClippingNoLongerBlocksAMatchedButton() {
        val s = scene()
        s.viewport.part = s.viewport.part.copy(box = Box(400, 0, 900, 1200))
        assertTrue(inspect(s).allowed)
    }
    @Test fun ninetyPercentCardAllowsPartiallyClippedButton() {
        val s = scene(1190)
        s.button.part = s.button.part.copy(box = Box(800, 1170, 880, 1210))
        assertTrue(inspect(s).allowed)
    }
    @Test fun clippedNativeCardBoundsDoNotCreateAnExposureGate() {
        val s = scene(900)
        s.card.part = s.card.part.copy(box = Box(0, 600, 900, 900))
        assertTrue(inspect(s).allowed)
    }
    @Test fun partialViewportClippingDoesNotRequireAnIntrinsicSizeGuess() {
        val s = scene()
        s.button.part = s.button.part.copy(box = Box(800, 610, 880, 630))
        assertTrue(inspect(s).allowed)
        s.viewport.part = s.viewport.part.copy(box = Box(0, 0, 900, 620))
        assertTrue(inspect(s).allowed)
    }
    @Test fun notDisplayedOrEmptyButtonIsRejected() {
        val s = scene()
        s.button.part = s.button.part.copy(visible = false)
        assertEquals("ad_button_unproven", inspect(s).reason)
        s.button.part = s.button.part.copy(visible = true, box = Box(0, 0, 80, 0))
        assertEquals("ad_button_unproven", inspect(s).reason)
    }
    @Test fun enabledFlagIsLeftToNativeActionSemantics() {
        val s = scene()
        s.button.part = s.button.part.copy(enabled = false)
        assertTrue(inspect(s).allowed)
    }
    @Test fun coolapkCardAndNativeAdContainersAreRecognized() {
        val s = scene(flow = Flow.COOLAPK)
        assertTrue(inspect(s, Flow.COOLAPK).allowed)
        s.card.part = s.card.part.copy(id = "com.coolapk.market:id/to_native_ad_view")
        assertTrue(inspect(s, Flow.COOLAPK).allowed)
        assertTrue(inspect(scene(900, Flow.COOLAPK), Flow.COOLAPK).allowed)
    }
    @Test fun cardItselfIsNotRejectedForSemanticReasons() {
        val s = scene()
        s.card.children.clear()
        assertTrue(inspect(s, button = s.card).allowed)
    }
    @Test fun cardImageAndBodyAreContentNotExternalOccluders() {
        val s = scene()
        s.card.add(node("ad_image", Box(0, 660, 900, 1150), clickable = true))
        s.card.add(node("ad_body", Box(0, 1150, 900, 1200), clickable = true))
        val result = inspect(s)
        assertTrue(result.allowed)
        assertEquals(s.button.part.box.area, result.visibleArea)
    }
    @Test fun cardContentStillCannotCoverTheOperationButton() {
        val s = scene()
        s.card.add(overlay("ad_image", Box(790, 600, 900, 700)))
        assertEquals("ad_button_covered", inspect(s,Flow.COOLAPK).reason)
    }
    @Test fun fixedClickableBottomBarReducesVisibleArea() {
        val s = scene(flow = Flow.COOLAPK)
        s.root.add(overlay("bottom_bar", Box(0, 900, 900, 1200)))
        assertTrue(inspect(s,Flow.COOLAPK).allowed)
    }
    @Test fun externalBottomBarAwayFromButtonDoesNotBlockPartialCard() {
        val s = scene(flow = Flow.COOLAPK)
        s.card.add(node("ad_image", Box(0, 660, 900, 1200), clickable = true))
        s.root.add(overlay("bottom_bar", Box(0, 900, 900, 1200)))
        assertTrue(inspect(s,Flow.COOLAPK).allowed)
    }
    @Test fun partialOverlapOfButtonIsRejectedEvenWhenItsCenterIsUncovered() {
        val s = scene()
        val band = s.root.add(overlay("bar", Box(0, 640, 900, 700), clickable = false))
        band.add(node("other_button", Box(850, 640, 900, 700), clickable = true))
        assertEquals("ad_button_covered", inspect(s,Flow.COOLAPK).reason)
    }
    @Test fun hiddenWrapperDoesNotHideAVisibleOccludingChild() {
        val s = scene()
        val wrapper = s.root.add(overlay("wrapper", s.root.part.box, clickable = false))
        wrapper.part = wrapper.part.copy(visible = false)
        wrapper.add(node("cover", s.button.part.box, clickable = true))
        assertEquals("ad_button_covered", inspect(s,Flow.COOLAPK).reason)
    }
    @Test fun overlappingOccludersAreSubtractedOnlyOnce() {
        val s = scene()
        s.root.add(overlay("band1", Box(0, 1100, 900, 1200)))
        s.root.add(overlay("band2", Box(0, 1100, 900, 1200)))
        assertTrue(inspect(s).allowed)
    }
    @Test fun provenBehindControlsDoNotOccludeTheButton() {
        val s = scene()
        s.viewport.part = s.viewport.part.copy(order = 5)
        s.root.add(node("behind", s.button.part.box, clickable = true)).part.let { assertEquals(0, it.order) }
        assertTrue(inspect(s).allowed)
    }
    @Test fun equalOrUnknownDrawingOrderCannotProveAnOccluder() {
        val s = scene()
        s.root.add(node("equal_order_content", s.button.part.box, clickable = true))
        assertTrue(inspect(s).allowed)
    }
    @Test fun ancestorSiblingDrawingOrderAppliesToAllItsDescendants() {
        val s = scene()
        s.viewport.part = s.viewport.part.copy(order = 5)
        val band = s.root.add(node("band", Box(0, 600, 900, 700)))
        band.part = band.part.copy(order = 6)
        band.add(node("cover", s.button.part.box, clickable = true))
        assertEquals("ad_button_covered", inspect(s,Flow.COOLAPK).reason)
    }
    @Test fun feedbackButtonDoesNotRequireTheOldCardToRemainVisible() {
        val s = scene()
        val panel = s.root.add(node("menu", Box(0, 0, 900, 400)))
        val button = panel.add(node("feedback", Box(100, 100, 400, 200), "不感兴趣", true))
        assertTrue(inspect(s, button = button).allowed)
    }
    @Test fun clippedFeedbackButtonsAreAllowedWithoutACard() {
        val s = scene()
        val panel = s.root.add(node("menu", Box(0, 0, 900, 190)))
        val button = panel.add(node("feedback", Box(100, 100, 400, 200), "不感兴趣", true))
        assertTrue(inspect(s, button = button).allowed)
    }
    @Test fun invalidOrHugeRectanglesNeverOverflowTheRatio() {
        assertEquals(0L, Box(10, 10, 5, 5).area)
        assertEquals(0L, Box(Int.MIN_VALUE, 0, Int.MAX_VALUE, 100).area)
        assertFalse(Box(0, 0, 100, 100).contains(Box(0, 0, 0, 100)))
    }
    @Test fun offscreenDiagnosticsRetainMeasuredAreasAndPart() {
        val s = scene()
        s.button.part = s.button.part.copy(box = Box(800, 1200, 880, 1240))
        val result = inspect(s)
        assertEquals("ad_button_offscreen", result.reason)
        assertEquals("screen", result.detail)
        assertEquals(s.button.part, result.part)
        assertEquals(0L, result.visibleArea)
        assertEquals(3200L, result.fullArea)
    }

    private fun rule(pkg: String, group: String, type: String = "segment_ad") =
        Rule("example", RuleSource.GKD, RuleCategory.INAPP, pkg, "[text=\"广告\"]", groupName = group, skipType = type)
    @Test fun scopeIncludesMainAuxAndBrandArticleAndCoolapkFlowsOnly() {
        val article = rule("com.tencent.mm", "分段广告-公众号文章内广告")
        val coolapk = rule("com.coolapk.market", "分段广告-信息流广告")
        for (source in listOf<String?>(null, "aux:seed-1", "aux:seed-233", "aux:seed-666")) {
            assertEquals(Flow.ARTICLE, InAppAdActionSafety.flow(article.copy(nativeSourceKey = source)))
            assertEquals(Flow.COOLAPK, InAppAdActionSafety.flow(coolapk.copy(nativeSourceKey = source)))
        }
        assertEquals(Flow.ARTICLE, InAppAdActionSafety.flow(article.copy(groupName = "分段广告-公众号评论广告")))
        assertEquals(Flow.COOLAPK, InAppAdActionSafety.flow(coolapk.copy(groupName = "局部广告-卡片广告", skipType = "local_ad")))
        for (r in listOf(article.copy(category = RuleCategory.SPLASH), coolapk.copy(skipType = "splash"),
            article.copy(skipType = "feature"),
            article.copy(pkg = "other.app"), coolapk.copy(actionKind = ActionKind.BACK),
            article.copy(actionKind = ActionKind.NONE), coolapk.copy(actionKind = ActionKind.SWIPE_ARG)))
            assertNull(InAppAdActionSafety.flow(r))
    }
    @Test fun nativeCountersAndPrerequisitesRemainInForceWithoutTheHostAttemptLedger() = kotlinx.coroutines.runBlocking {
        val raw = GkdNativeLoader.load("""{id:1,name:'test',version:1,apps:[{id:'com.tencent.mm',groups:[{key:6,
            name:'分段广告-订阅号文章广告',actionMaximum:1,actionCd:1000,rules:[{key:0,matches:'[text="广告"]'},
            {key:1,preKeys:[0],matches:'[text="不感兴趣"]'},
            {key:2,preKeys:[1],matches:'[text="与我无关"]'}]}]}]}""", "aux:seed-1")
        var clock = 10000L
        val runtime = li.gkd.app.rule.RuleRuntime(now = { clock })
        val catalog = GkdExecutionCatalog(listOf(RuleRepository.SourceSubscription("aux:seed-1", raw.subscription)),
            raw.byApp.values.flatten(), runtime, { null }, { _, _ -> true })
        val snapshot = li.gkd.app.matching.ForegroundRuleSnapshot(li.gkd.app.rule.TopActivity("com.tencent.mm"),
            false, catalog.summary("com.tencent.mm"))
        val s = scene()
        val row = s.root.add(node("menu", Box(0, 0, 900, 200)))
        val next = row.add(node("feedback", Box(0, 0, 500, 100), "不感兴趣", true))
        val third = row.add(node("reason", Box(0, 100, 500, 200), "与我无关", true))
        row.part = row.part.copy(visible = false, box = Box(0, 0, 900, 50))
        assertTrue(inspect(s, button = next).allowed)
        assertTrue(inspect(s, button = third).allowed)
        val actions = arrayListOf<Int?>()
        val commits = arrayListOf<Int?>()
        val nodes = object : li.gkd.app.matching.query.RuleQueryNodes<Node> {
            override suspend fun root() = s.root
            override fun appId(node: Node) = "com.tencent.mm"
            override suspend fun refresh(node: Node) = node
            override suspend fun match(rule: li.gkd.app.rule.ResolvedRule, node: Node): Node? =
                when (rule.key) {
                    0 -> s.button
                    1 -> next.takeIf { row.part.visible }
                    else -> third.takeIf { 1 in actions }
                }
            override suspend fun perform(rule: li.gkd.app.rule.ResolvedRule, node: Node): li.gkd.app.model.ActionResult {
                val flow = InAppAdActionSafety.flow(checkNotNull(catalog.identities[rule]), rule.parameters.preKeys)
                if (flow != null && !inspect(s, flow, node).allowed) return li.gkd.app.model.ActionResult("none", false)
                actions.add(rule.key)
                row.part = row.part.copy(visible = true)
                return li.gkd.app.model.ActionResult("clickCenter", true)
            }
        }
        suspend fun query() {
            li.gkd.app.matching.query.queryRules(li.gkd.app.matching.MatchWork(clock,
                li.gkd.app.matching.input.MatchTimingPolicy(), li.gkd.app.matching.diagnostics.MatchDiagnostics()) { true },
                snapshot, nodes, null, false, { true }, { _, _, _ -> }, {}, { r, _, _ -> r.trigger(); commits.add(r.key) })
        }
        s.viewport.part = s.viewport.part.copy(box = Box(0, 0, 900, 650))
        s.button.part = s.button.part.copy(visible = false)
        query()
        assertTrue(actions.isEmpty())
        assertTrue(commits.isEmpty())
        assertNull(runtime.lastTriggerRule)
        s.button.part = s.button.part.copy(visible = true)
        repeat(5) { query(); clock += 2000 }
        assertEquals(listOf(0, 1, 2), actions)
        assertEquals(listOf(0, 1, 2), commits)
        assertEquals(2, runtime.lastTriggerRule?.key)
    }
    @Test fun hostSharesBothTransportsAndPreservesBasicSafetyWithoutExtraRematchOrAttemptMemory() {
        val host = File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        val body = host.substringAfter("val adFlow = InAppAdActionSafety.flow(model, rule.parameters.preKeys)").substringBefore("else if (!SplashNodeClickPolicy")
        assertTrue(body.contains("reader.query"))
        assertFalse(body.contains("context.queryRule"))
        assertFalse(body.contains("reserve("))
        assertFalse(body.contains("delay("))
        assertFalse(body.contains("schedule"))
        assertTrue(body.contains("ActionPerformer.getAction(action).perform(actionNode, rule.parameters)"))
        assertTrue(host.contains("input.isCurrentWindow(actionNode.windowId"))
        assertTrue(host.contains("settings.blocksScopedMatch"))
        val bridge = File("src/main/java/com/sheepskip/app/engine/InAppAdTargetReader.kt").readText()
        assertTrue(bridge.contains("AccessibilityNodeInfo.obtain(node)"))
        assertTrue(bridge.contains("reader.read(timeout"))
        assertTrue(bridge.contains("target.windowId != windowId"))
        val automation = File("src/main/java/com/sheepskip/app/priv/AutomationRuntime.kt").readText()
        assertTrue(automation.contains("GkdExecutionHost("))
    }
}
