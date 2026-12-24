package com.sheepskip.app.engine

/** Extra host admission is geometry-only; selectors, cooldowns and limits belong to the subscription. */
internal object InAppAdActionSafety {
    enum class Flow { ARTICLE, COOLAPK }

    fun flow(rule: Rule, preKeys: Collection<Int> = emptyList()): Flow? {
        if (rule.category == RuleCategory.SPLASH || rule.skipType !in setOf("segment_ad", "local_ad") ||
            rule.actionKind !in setOf(ActionKind.CLICK, ActionKind.CLICK_CENTER, ActionKind.CLICK_NODE)) return null
        return when {
            rule.pkg == "com.tencent.mm" && (rule.groupName.substringAfter("文章", "").contains("广告") ||
                rule.groupName.contains("公众号评论广告")) -> if (preKeys.isEmpty()) Flow.ARTICLE else null
            rule.pkg == "com.coolapk.market" && (rule.groupName.contains("信息流") ||
                rule.groupName.contains("卡片广告")) -> Flow.COOLAPK
            else -> null
        }
    }

    data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width get() = right.toLong() - left
        val height get() = bottom.toLong() - top
        val area get() = if (width in 1..100_000 && height in 1..100_000) width * height else 0L
        fun intersect(other: Box) = Box(maxOf(left, other.left), maxOf(top, other.top),
            minOf(right, other.right), minOf(bottom, other.bottom))
        fun contains(other: Box) = other.area > 0 && intersect(other) == other
        fun subtract(other: Box): List<Box> {
            val cut = intersect(other)
            if (cut.area == 0L) return listOf(this)
            return listOf(Box(left, top, right, cut.top), Box(left, cut.bottom, right, bottom),
                Box(left, cut.top, cut.left, cut.bottom), Box(cut.right, cut.top, right, cut.bottom))
                .filter { it.area > 0 }
        }
    }

    data class Part(val identity: String, val box: Box, val parentWidth: Long, val parentHeight: Long,
        val id: String = "", val text: String = "", val visible: Boolean = true, val enabled: Boolean = true,
        val clickable: Boolean = false, val order: Int = 0,
        val appId: String = "", val className: String = "", val desc: String = "",
        val scrollable: Boolean = false, val focusable: Boolean = false, val windowBox: Box? = null) {
        val shortId get() = id.substringAfterLast('/')

        // Use a larger intrinsic rectangle only when its coordinate units can be compared.
        // A missing transform or WebView CSS dimensions are not independent rejection reasons.
        fun fullArea(root: Part, webContent: Boolean): Long {
            val local = windowBox
            val reference = root.windowBox
            if (local != null && local.area > 0 && reference != null && reference.area > 0 && root.box.area > 0) {
                val sx = root.box.width.toDouble() / reference.width
                val sy = root.box.height.toDouble() / reference.height
                if (kotlin.math.abs(sx - sy) <= 0.001) {
                    val width = kotlin.math.round(local.width * sx).toLong()
                    val height = kotlin.math.round(local.height * sy).toLong()
                    if (width in 1..100_000 && height in 1..100_000) return maxOf(box.area, width * height)
                }
            }
            return if (!webContent && parentWidth in box.width.coerceAtLeast(1)..100_000 &&
                parentHeight in box.height.coerceAtLeast(1)..100_000) maxOf(box.area, parentWidth * parentHeight)
            else box.area
        }
    }

    interface Tree<N : Any> {
        fun part(node: N): Part
        fun parent(node: N): N?
        fun count(node: N): Int
        fun child(node: N, index: Int): N?
        fun same(a: N, b: N): Boolean
        fun release(node: N)
    }

    data class Decision(val reason: String?, val visibleArea: Long = 0L, val fullArea: Long = 0L,
        val detail: String = "", val part: Part? = null, val depth: Int = 0) {
        val allowed get() = reason == null
    }
    private fun isCard(flow: Flow, part: Part): Boolean = when (flow) {
        Flow.ARTICLE -> part.shortId == "ad_container"
        Flow.COOLAPK -> part.shortId in setOf("coolapk_card_view", "to_native_ad_view")
    }

    /** Bounded geometric inspection. Missing sibling/ancestor evidence is not a semantic veto. */
    fun <N : Any> inspect(flow: Flow, target: N, screen: Box, tree: Tree<N>): Decision {
        val owned = arrayListOf<N>()
        val chain = arrayListOf(target)
        // One immutable attribute sample per node, scoped to this inspection only.
        val snapshots = hashMapOf<N, Part>()
        fun readPart(node: N) = snapshots.getOrPut(node) { tree.part(node) }
        var reads = 0
        fun takeChild(node: N, index: Int): N? {
            if (++reads > 192) return null
            return tree.child(node, index)?.also { owned.add(it) }
        }
        try {
            while (chain.size < 64) {
                val parent = tree.parent(chain.last()) ?: break
                owned.add(parent)
                if (chain.any { tree.same(it, parent) }) break
                chain.add(parent)
            }
            val parts = chain.map(::readPart)
            val button = parts.first()
            val root = parts.last()
            val webIndex = parts.indexOfFirst { it.className == "android.webkit.WebView" }
            val webContent = webIndex >= 0
            // HTML overflow is not clipping: popovers and absolutely positioned controls can extend
            // outside a DOM wrapper. Only real scrolling viewports, the WebView and native ancestors clip.
            fun clips(index: Int) = parts[index].box.area > 0 &&
                (flow != Flow.ARTICLE || !webContent || index >= webIndex || parts[index].scrollable)
            val buttonArea = button.fullArea(root, webContent)
            if (!button.visible || button.box.area == 0L)
                return Decision("ad_button_unproven", detail = "not_displayed", part = button)
            var viewport = screen
            val clippingIndices = (1 until parts.size).filter(::clips)
            clippingIndices.forEach { viewport = viewport.intersect(parts[it].box) }
            if (!viewport.contains(button.box) || buttonArea > button.box.area) {
                val blockingIndex = clippingIndices.firstOrNull { !parts[it].box.contains(button.box) }
                return Decision("ad_button_clipped", button.box.intersect(viewport).area, buttonArea,
                    detail = if (buttonArea > button.box.area) "intrinsic_size"
                        else if (blockingIndex != null) "ancestor_viewport" else "screen",
                    part = button, depth = blockingIndex ?: 0)
            }

            // Feedback steps need only their own button; a known card ancestor adds the card ratio.
            val cardIndex = parts.indexOfFirst { isCard(flow, it) }
            val card = parts.getOrNull(cardIndex)
            var cardViewport = screen
            if (card != null) clippingIndices.filter { it > cardIndex }
                .forEach { cardViewport = cardViewport.intersect(parts[it].box) }
            var visible = card?.let { listOf(it.box.intersect(cardViewport)).filter { box -> box.area > 0 } }
                ?: emptyList()
            val fullArea = card?.fullArea(root, webContent) ?: 0L

            // Subtract explicit, visible actionable overlays only. Never guess a menu from text,
            // require a complete subtree, or equate ordinary card content with external coverage.
            fun examine(node: N, mayCover: Boolean, external: Boolean, depth: Int): Boolean {
                // The ancestor branch's drawing order applies to all descendants. This branch
                // cannot affect either button coverage or visible area, so do not spend Binder reads on it.
                if (!mayCover) return false
                val part = readPart(node)
                val relevant = part.box.intersect(button.box).area > 0 ||
                    card != null && part.box.intersect(card.box).area > 0
                if (!relevant) return false
                if (part.visible && mayCover && part.clickable) {
                    if (part.box.intersect(button.box).area > 0) return true
                    if (external) {
                        val remaining = visible.flatMap { it.subtract(part.box) }
                        if (remaining.size <= 64) visible = remaining
                    }
                }
                if (depth == 0) return false
                for (index in 0 until minOf(tree.count(node), 48)) {
                    val child = takeChild(node, index) ?: continue
                    if (examine(child, mayCover, external, depth - 1)) return true
                }
                return false
            }
            for (index in 1 until chain.size) {
                val parent = chain[index]
                for (childIndex in 0 until minOf(tree.count(parent), 64)) {
                    val sibling = takeChild(parent, childIndex) ?: continue
                    if (tree.same(sibling, chain[index - 1])) continue
                    // Equal/unknown drawing order does not prove that a sibling is above the target.
                    val mayCover = readPart(sibling).order > parts[index - 1].order
                    if (examine(sibling, mayCover, card == null || index > cardIndex, 5))
                        return Decision("ad_button_covered", part = button)
                }
            }
            val area = visible.sumOf { it.area }
            if (card != null && (fullArea == 0L || area * 3 <= fullArea * 2))
                return Decision("ad_less_than_two_thirds", area, fullArea, part = card, depth = cardIndex)
            return Decision(null, area, fullArea)
        } finally { owned.asReversed().forEach(tree::release) }
    }
}
