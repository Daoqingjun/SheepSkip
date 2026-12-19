package com.sheepskip.app.ai

import com.sheepskip.app.engine.GkdRuleDocument
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AiCaptureConfirmationTest {
    private class Node(val label: String, val children: List<Node?> = emptyList(), override val sensitive: Boolean = false) : AiCaptureNode {
        var released = 0
        override val childCount get() = children.size
        override fun attributes(index: Int, depth: Int) = buildJsonObject { put("name", "Button"); put("text", label) }
        override fun child(index: Int) = children[index]
        override fun release() { released++ }
    }
    private val candidate = """{"id":"app.test","groups":[{"key":0,"name":"开屏广告","enable":false,"scopeKeys":[0],"customGroup":42,"rules":[{"key":1,"matches":"[text=\"跳过\"]","customRule":7}]}]}"""
    private fun snapshot() = captureAiNodes("app.test", "app.test.Main", Node("root", listOf(Node("跳过"))), { true })
    private fun baseline() = GkdRuleDocument.parse("""{id:-2,name:'local',version:1,customRoot:42,apps:[{id:'app.test',enable:false,customApp:99,groups:[{key:0,name:'old',enable:false,rules:[{matches:'[text="old"]'}]}]}]}""").toString()

    @Test fun webViewControlsBeyondThirtyAncestorsRemainReadableWithinBudget() {
        val target = Node("不感兴趣")
        var root = target
        repeat(42) { root = Node("wrapper", listOf(root)) }
        val captured = captureAiNodes("com.tencent.mm", "com.tencent.mm.WebView", root, { true })
        assertTrue(captured.complete)
        assertEquals(43, captured.nodes.size)
        assertEquals("不感兴趣", captured.nodes.last().attr.getValue("text").jsonPrimitive.content)
        assertEquals(1, target.released)
        var over = Node("deep-target")
        repeat(80) { over = Node("wrapper", listOf(over)) }
        val bounded = captureAiNodes("com.tencent.mm", null, over, { true })
        assertFalse(bounded.complete)
        assertEquals(65, bounded.nodes.size)
    }

    @Test fun captureKeepsOriginalIndicesAndReleasesEveryHandle() {
        val child = Node("跳过")
        val root = Node("root", listOf(null, child))
        val result = captureAiNodes("app.test", null, root, { true })
        assertFalse(result.complete)
        assertEquals(1, result.nodes[1].attr.getValue("index").jsonPrimitive.int)
        assertEquals(2, result.nodes[0].attr.getValue("childCount").jsonPrimitive.int)
        assertEquals(1, root.released); assertEquals(1, child.released)
        assertTrue(reviewAiCandidate(result, setOf(1), candidate).single().incomplete)
    }

    @Test fun passwordOrEditableMarkerAbortsWithoutReturningPartialData() {
        val child = Node("secret", sensitive = true)
        val root = Node("root", listOf(child))
        assertThrows(IllegalArgumentException::class.java) { captureAiNodes("app.test", null, root, { true }) }
        assertEquals(1, root.released); assertEquals(1, child.released)
    }

    @Test fun searchExceptionRequiresOrdinaryTextAndAnEmptyOrVerifiedHint() {
        val text = android.text.InputType.TYPE_CLASS_TEXT
        assertTrue(emptySearchInput(text, false, "搜索") { null })
        assertTrue(emptySearchInput(text, true, "搜索") { "搜索" })
        assertFalse(emptySearchInput(text, false, "搜索") { "搜索" })
        assertFalse(emptySearchInput(text, true, "搜索") { "已输入" })
        assertFalse(emptySearchInput(text, true, null) { "已输入" })
        for (variation in listOf(android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD,
            android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)) {
            assertFalse(emptySearchInput(text or variation, false, "搜索") { error("must not read password") })
        }
        val numericPassword = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
        assertFalse(emptySearchInput(numericPassword, false, "搜索") { error("must not read password") })
    }

    @Test fun onlyExplicitLearningMayMaskAnEmptySearchLeafAndNeverReadItsAttributes() {
        var releases = 0
        val search = object : AiCaptureNode {
            override val childCount = 0
            override val sensitive = true
            override fun emptySearchBounds() = buildJsonObject {
                put("left", 5); put("top", 10); put("right", 35); put("bottom", 20)
                put("width", 30); put("height", 10)
                put("text", "discard"); put("desc", "discard")
            }
            override fun attributes(index: Int, depth: Int): JsonObject = error("must not read search content")
            override fun child(index: Int): AiCaptureNode? = null
            override fun release() { releases++ }
        }
        val button = Node("关闭")
        val root = object : AiCaptureNode by Node("root") {
            override val childCount = 2
            override fun child(index: Int) = if (index == 0) search else button
        }
        assertThrows(IllegalArgumentException::class.java) { captureAiNodes("app.test", null, root, { true }) }
        val result = captureAiNodes("app.test", null, root, { true }, maskEmptySearch = true)
        assertTrue(result.complete)
        assertEquals(2, releases)
        assertFalse(result.nodes[1].attr.containsKey("text"))
        assertFalse(result.nodes[1].attr.containsKey("desc"))
        assertEquals(JsonPrimitive(true), result.nodes[1].attr["editable"])
        assertEquals(JsonPrimitive(1), result.nodes[2].attr["index"])
        assertEquals(JsonPrimitive("关闭"), result.nodes[2].attr["text"])
        assertThrows(IllegalArgumentException::class.java) {
            captureAiNodes("app.test", null, Node("private", sensitive = true), { true }, maskEmptySearch = true)
        }
    }

    @Test fun explicitMaskNeverReadsSensitiveAttributesChildCountOrSubtree() {
        var released = 0
        val sensitive = object : AiCaptureNode {
            override val sensitive = true
            override val childCount: Int get() = error("must not read sensitive child count")
            override fun attributes(index: Int, depth: Int): JsonObject = error("must not read sensitive attributes")
            override fun child(index: Int): AiCaptureNode = error("must not traverse sensitive subtree")
            override fun maskedBounds() = buildJsonObject {
                put("left",0); put("top",0); put("right",100); put("bottom",50)
                put("width",100); put("height",50)
            }
            override fun release() { released++ }
        }
        val result = captureAiNodes("app.bank",null,sensitive,{ true },maskSensitive=true)
        assertEquals(1,released)
        assertTrue(result.complete)
        assertEquals(1,result.nodes.size)
        assertFalse(result.nodes.single().attr.containsKey("text"))
        assertEquals(JsonPrimitive(0),result.nodes.single().attr["childCount"])
        assertEquals(JsonPrimitive(true),result.nodes.single().attr["editable"])
    }

    @Test fun cancellationAndDeadlineReleaseRoot() {
        val cancelled = Node("root")
        assertThrows(IllegalStateException::class.java) { captureAiNodes("app.test", null, cancelled, { false }) }
        assertEquals(1, cancelled.released)
        var now = 0L
        val timeout = Node("root")
        assertThrows(IllegalStateException::class.java) {
            captureAiNodes("app.test", null, timeout, { true }, { now.also { now += 3_000_000_000L } })
        }
        assertEquals(1, timeout.released)
    }

    @Test fun nodeBudgetTruncationIsVisibleAndAllAcquiredNodesAreReleased() {
        val children = List(650) { Node("$it") }
        val root = Node("root", children)
        val result = captureAiNodes("app.test", null, root, { true })
        assertEquals(600, result.nodes.size); assertFalse(result.complete)
        assertEquals(599, children.sumOf { it.released })
        assertEquals(1, root.released)
    }

    @Test fun confirmationAppendsEnabledNativeGroupsAndKeepsExistingAppPause() {
        val before = baseline()
        val review = AiRuleReview.prepare(snapshot(), setOf(1), candidate, before)
        assertTrue(review.canImport)
        val next = review.prepareDocument(before)
        val old = GkdRuleDocument.parse(before)
        val app = next.getValue("apps").jsonArray.single().jsonObject
        val oldApp = old.getValue("apps").jsonArray.single().jsonObject
        assertEquals(oldApp["enable"], app["enable"])
        assertEquals(oldApp["customApp"], app["customApp"])
        assertEquals(old["customRoot"], next["customRoot"])
        val groups = app.getValue("groups").jsonArray
        assertEquals(oldApp.getValue("groups").jsonArray.single(), groups.first())
        val added = groups.last().jsonObject
        assertEquals(JsonPrimitive(true), added["enable"])
        val key = added.getValue("key").jsonPrimitive.int
        assertNotEquals(0, key)
        assertEquals(key, added.getValue("scopeKeys").jsonArray.single().jsonPrimitive.int)
        assertTrue(added.getValue("name").jsonPrimitive.content.startsWith("开屏广告"))
        assertEquals(JsonPrimitive(42), added["customGroup"])
        assertEquals(JsonPrimitive(7), added.getValue("rules").jsonArray.single().jsonObject["customRule"])
        GkdRuleDocument.load(next)
    }

    @Test fun changedDocumentAndRepeatedConfirmationAreRejected() {
        val before = baseline()
        val review = AiRuleReview.prepare(snapshot(), setOf(1), candidate, before)
        val next = review.prepareDocument(before).toString()
        assertThrows(IllegalArgumentException::class.java) { review.prepareDocument(next) }
    }

    @Test fun missingTreeOrOutsideSelectionCannotBeConfirmed() {
        val full = snapshot()
        for ((tree, ids) in listOf(full.copy(complete = false) to setOf(1), full to setOf(0))) {
            val review = AiRuleReview.prepare(tree, ids, candidate, baseline())
            assertFalse(review.canImport)
            assertThrows(IllegalArgumentException::class.java) { review.prepareDocument(baseline()) }
        }
    }

    @Test fun selectedSetAndSnapshotMapsAreFrozenByReview() {
        val selected = hashSetOf(1)
        val tree = snapshot()
        val review = AiRuleReview.prepare(tree, selected, candidate, baseline())
        selected.clear()
        assertTrue(review.canImport)
        assertEquals(setOf(1), review.selectedIds)
        assertEquals(2, GkdRuleDocument.load(review.prepareDocument(baseline())).subscription.apps.single().groups.size)
    }

    @Test fun modelSourceMetadataCannotChooseLocalIdentity() {
        val forged = candidate.replace("\"customRule\":7", "\"customRule\":7,\"_sheepskip\":{\"source\":\"LEARNED\",\"id\":\"old\"}")
        val next = AiRuleReview.prepare(snapshot(), setOf(1), forged, baseline()).prepareDocument(baseline())
        assertFalse(next.getValue("apps").jsonArray.single().jsonObject.getValue("groups").jsonArray.last()
            .jsonObject.getValue("rules").jsonArray.single().jsonObject.containsKey("_sheepskip"))
    }
}
