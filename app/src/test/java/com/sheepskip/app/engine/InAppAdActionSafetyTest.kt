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
        val card = view.add(node(if (flow == Flow.ARTICLE) "ad_container" else "com.coolapk.market:id/coolapk_card_view",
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
            assertEquals("only the ancestor-path siblings are fetched", 4, childReads)
            assertEquals(base.acquired, base.released)
        }
    }
    @Test fun readPruningKeepsBudgetForARealOverlayAfterDeepBackgroundContent() {
        val s = scene()
        val background = s.root.add(node("background", s.root.part.box))
        repeat(48) { index ->
            val column = background.add(node("column$index", s.root.part.box))
            repeat(5) { column.add(node("text$index-$it", s.root.part.box)) }
        }
        s.root.add(overlay("actual_cover", s.button.part.box))
        assertEquals("ad_button_covered", inspect(s).reason)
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
        assertEquals("ad_button_clipped", InAppAdActionSafety.inspect(Flow.ARTICLE, s.button, s.root.part.box, tree).reason)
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

    @Test fun articleStillClipsAtTheWebViewViewport() {
        val s = articleOverflow(Box(1214, 704, 1398, 776), Box(0, 0, 1374, 3000))
        s.viewport.part = s.viewport.part.copy(box = Box(0, 150, 1380, 3000))
        val result = inspect(s)
        assertEquals("ad_button_clipped", result.reason)
        assertEquals("ancestor_viewport", result.detail)
        assertEquals(2, result.depth)
    }
    @Test fun articleStillClipsAtANestedScrollingViewport() {
        val s = articleOverflow(Box(1214, 704, 1398, 776), Box(0, 0, 1374, 3000))
        s.card.part = s.card.part.copy(scrollable = true)
        assertEquals("ad_button_clipped", inspect(s).reason)
    }
    @Test fun articleStillClipsAtTheScreenAndNativeAncestors() {
        val s = articleOverflow(Box(1214, 704, 1398, 776), Box(0, 0, 1374, 3000))
        s.root.part = s.root.part.copy(box = Box(0, 0, 1350, 3168))
        assertEquals("ad_button_clipped", inspect(s).reason)
    }
    @Test fun articleCardRatioUsesWebViewportNotAnHtmlWrapper() {
        val s = scene()
        s.viewport.part = s.viewport.part.copy(className = "android.webkit.WebView", scrollable = true)
        val wrapper = node("html_wrapper", Box(0, 0, 900, 900))
        s.viewport.children.clear()
        s.viewport.add(wrapper).add(s.card)
        assertTrue(inspect(s).allowed)
        s.viewport.part = s.viewport.part.copy(box = Box(0, 0, 900, 900))
        assertEquals("ad_less_than_two_thirds", inspect(s).reason)
    }
    @Test fun articleNativeViewsWithoutWebContentKeepTheirOriginalClipping() {
        val s = scene(900)
        assertEquals("ad_less_than_two_thirds", inspect(s).reason)
    }
    @Test fun coolapkWebContentRetainsThe188AncestorClippingPolicy() {
        val s = articleOverflow(Box(1214, 704, 1398, 776), Box(0, 0, 1374, 3000))
        assertEquals("ad_button_clipped", inspect(s, Flow.COOLAPK).reason)
    }
    @Test fun articleFollowupsBypassDisplayGuardButCoolapkRemainsUnchanged() {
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
        val s = scene()
        s.root.parent = s.viewport
        assertTrue(inspect(s).allowed)
    }
    @Test fun deepAncestryIsBoundedWithoutAnIncompleteTreeVeto() {
        val s = scene()
        var parent = s.root
        repeat(80) { parent = node("ancestor$it", s.root.part.box).also { p -> parent.parent = p } }
        assertTrue(inspect(s).allowed)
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
        assertEquals("ad_button_clipped", inspect(s).reason)
    }
    @Test fun absentTransformOrParentDimensionsAreNotIndependentVetoes() {
        val s = scene()
        s.button.part = s.button.part.copy(parentWidth = 0, parentHeight = 0)
        assertTrue(inspect(s).allowed)
        s.button.part = s.button.part.copy(parentWidth = 23, parentHeight = 12)
        assertTrue(inspect(s).allowed)
    }
    @Test fun windowScaleCanRecoverAClippedNativeButtonSize() {
        val s = scene()
        s.root.part = s.root.part.copy(windowBox = Box(0, 0, 450, 600))
        s.button.part = s.button.part.copy(parentWidth = 40, parentHeight = 20, windowBox = Box(400, 305, 440, 325))
        assertTrue(inspect(s).allowed)
        s.button.part = s.button.part.copy(box = Box(800, 610, 860, 650))
        assertEquals("ad_button_clipped", inspect(s).reason)
    }
    @Test fun nonUniformWindowScaleDoesNotBecomeAnExtraVeto() {
        val s = scene()
        s.root.part = s.root.part.copy(windowBox = Box(0, 0, 450, 500))
        s.button.part = s.button.part.copy(parentWidth = 40, parentHeight = 20, windowBox = Box(400, 305, 440, 325))
        assertTrue(inspect(s).allowed)
    }
    @Test fun strictlyMoreThanTwoThirdsNotEqualityIsRequired() {
        assertEquals("ad_less_than_two_thirds", inspect(scene(1000)).reason)
        assertEquals("ad_less_than_two_thirds", inspect(scene(999)).reason)
        assertTrue(inspect(scene(1001)).allowed)
        assertTrue(inspect(scene()).allowed)
    }
    @Test fun halfShownAdCannotClickEvenWhenItsButtonIsFullyVisible() {
        val result = inspect(scene(900))
        assertEquals("ad_less_than_two_thirds", result.reason)
        assertEquals(270000L, result.visibleArea)
        assertEquals(540000L, result.fullArea)
    }
    @Test fun ratioUsesAreaAndClipsHorizontallyAsWellAsVertically() {
        val s = scene()
        s.viewport.part = s.viewport.part.copy(box = Box(400, 0, 900, 1200))
        assertEquals("ad_less_than_two_thirds", inspect(s).reason)
    }
    @Test fun ninetyPercentCardDoesNotAllowPartiallyClippedButton() {
        val s = scene(1190)
        s.button.part = s.button.part.copy(box = Box(800, 1170, 880, 1210))
        assertEquals("ad_button_clipped", inspect(s).reason)
    }
    @Test fun clippedNativeScreenBoundsDoNotBecomeACompleteDenominator() {
        val s = scene(900)
        s.card.part = s.card.part.copy(box = Box(0, 600, 900, 900))
        assertEquals("ad_less_than_two_thirds", inspect(s).reason)
    }
    @Test fun knownClippedNativeButtonIsStillRejected() {
        val s = scene()
        s.button.part = s.button.part.copy(box = Box(800, 610, 880, 630))
        assertEquals("ad_button_clipped", inspect(s).reason)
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
        assertFalse(inspect(scene(900, Flow.COOLAPK), Flow.COOLAPK).allowed)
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
        assertEquals(540000L, result.visibleArea)
    }
    @Test fun cardContentStillCannotCoverTheOperationButton() {
        val s = scene()
        s.card.add(overlay("ad_image", Box(790, 600, 900, 700)))
        assertEquals("ad_button_covered", inspect(s).reason)
    }
    @Test fun fixedClickableBottomBarReducesVisibleArea() {
        val s = scene()
        s.root.add(overlay("bottom_bar", Box(0, 900, 900, 1200)))
        assertEquals("ad_less_than_two_thirds", inspect(s).reason)
    }
    @Test fun ownContentDoesNotHideTheEffectOfAnExternalBottomBar() {
        val s = scene()
        s.card.add(node("ad_image", Box(0, 660, 900, 1200), clickable = true))
        s.root.add(overlay("bottom_bar", Box(0, 900, 900, 1200)))
        assertEquals("ad_less_than_two_thirds", inspect(s).reason)
    }
    @Test fun partialOverlapOfButtonIsRejectedEvenWhenItsCenterIsUncovered() {
        val s = scene()
        val band = s.root.add(overlay("bar", Box(0, 640, 900, 700), clickable = false))
        band.add(node("other_button", Box(850, 640, 900, 700), clickable = true))
        assertEquals("ad_button_covered", inspect(s).reason)
    }
    @Test fun hiddenWrapperDoesNotHideAVisibleOccludingChild() {
        val s = scene()
        val wrapper = s.root.add(overlay("wrapper", s.root.part.box, clickable = false))
        wrapper.part = wrapper.part.copy(visible = false)
        wrapper.add(node("cover", s.button.part.box, clickable = true))
        assertEquals("ad_button_covered", inspect(s).reason)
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
        assertEquals("ad_button_covered", inspect(s).reason)
    }
    @Test fun feedbackButtonDoesNotRequireTheOldCardToRemainVisible() {
        val s = scene()
        val panel = s.root.add(node("menu", Box(0, 0, 900, 400)))
        val button = panel.add(node("feedback", Box(100, 100, 400, 200), "不感兴趣", true))
        assertTrue(inspect(s, button = button).allowed)
    }
    @Test fun clippedFeedbackButtonsAreRejectedEvenWithoutACard() {
        val s = scene()
        val panel = s.root.add(node("menu", Box(0, 0, 900, 190)))
        val button = panel.add(node("feedback", Box(100, 100, 400, 200), "不感兴趣", true))
        assertEquals("ad_button_clipped", inspect(s, button = button).reason)
    }
    @Test fun invalidOrHugeRectanglesNeverOverflowTheRatio() {
        assertEquals(0L, Box(10, 10, 5, 5).area)
        assertEquals(0L, Box(Int.MIN_VALUE, 0, Int.MAX_VALUE, 100).area)
        assertFalse(Box(0, 0, 100, 100).contains(Box(0, 0, 0, 100)))
    }
    @Test fun clippingDiagnosticsRetainMeasuredAreasAndPart() {
        val s = scene()
        s.button.part = s.button.part.copy(box = Box(800, 1170, 880, 1210))
        val result = inspect(s)
        assertEquals(s.button.part, result.part)
        assertEquals(2400L, result.visibleArea)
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
            article.copy(groupName = "分段广告-朋友圈广告"), article.copy(skipType = "feature"),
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
        assertEquals("ad_button_clipped", inspect(s, button = next).reason)
        assertEquals("ad_button_clipped", inspect(s, button = third).reason)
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
        s.viewport.part = s.viewport.part.copy(box = Box(0, 0, 900, 900))
        query()
        assertTrue(actions.isEmpty())
        assertTrue(commits.isEmpty())
        assertNull(runtime.lastTriggerRule)
        s.viewport.part = s.viewport.part.copy(box = Box(0, 0, 900, 1200))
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
