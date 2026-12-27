package com.sheepskip.app.engine

import com.sheepskip.app.ai.AiSnapshot
import com.sheepskip.app.ai.AiSnapshotNode
import com.sheepskip.app.ai.int
import com.sheepskip.app.data.LearnCandidate
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

@Serializable
enum class TapRoute(val label: String) { AUTO("自动"), GESTURE("无障碍手势"), PRIVILEGED("特权输入") }

@Serializable
data class LearnedTap(val route: TapRoute = TapRoute.AUTO, val millis: Long = 120) {
    fun checked() = apply { require(millis in 1..499) { "点击时长应为 1 至 499 毫秒" } }
}
internal class TapContext(val tap: LearnedTap) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TapContext>
}

/** The selector describes a real view. Only a larger drawing surface needs a relative offset. */
@Serializable
data class MarkedRegion(val selector: String, val evidence: String, val activity: String? = null,
    val x: Int? = null, val y: Int? = null) {
    fun position(): RulePosition? {
        if (x == null && y == null) return null
        require(x != null && y != null && x in 1..99999 && y in 1..99999) { "选点超出控件" }
        return RulePosition(left = "width * $x / 100000", top = "height * $y / 100000")
    }
}

/** Metadata only. The previous root is not proof that its window is still on screen. */
internal data class SnapshotRoot(val pkg: String, val window: Int, val activity: String, val at: Long,
    val hostWindow: Int = window)

/** Keep only the last declared page and its current dialog, never UI content. */
internal class SnapshotPageHint {
    private var last: SnapshotRoot? = null
    private var lastEvent = Long.MIN_VALUE
    private var windowObservedAt = Long.MIN_VALUE
    private val known = linkedMapOf<Int, SnapshotRoot>()

    @Synchronized fun forWindow(pkg: String, window: Int, now: Long): SnapshotRoot? =
        known[window]?.takeIf { it.pkg == pkg && now - it.at in 0L..120_000L }

    @Synchronized fun observe(window: Int, pkg: String, activity: String?, time: Long, observedAt: Long = time) {
        if (time < lastEvent || pkg.isBlank() || window < 0) return
        lastEvent = time
        windowObservedAt = observedAt
        val old = last
        last = when {
            activity != null && com.sheepskip.app.SkipService.learningPageAllowed(pkg, activity, "com.sheepskip.app") ->
                SnapshotRoot(pkg, window, activity, observedAt)
            activity == null && old?.pkg == pkg ->
                old.copy(window = window)
            else -> null
        }
        val next = last
        if (next == null || old?.pkg != next.pkg || old.activity != next.activity) known.clear()
        if (next != null) {
            known[window] = next
            while (known.size > 8) known.remove(known.keys.first())
        }
    }

    @Synchronized fun current(confirmed: SnapshotRoot? = null): SnapshotRoot? {
        val hint = last ?: return confirmed
        return if (confirmed == null || windowObservedAt > confirmed.at) hint else confirmed
    }
    @Synchronized fun clear() { last = null; known.clear() }
}

/** Session-local window evidence. No rule queries, node reads or actions on window events. */
internal class SnapshotWindow(val includeImage: Boolean = false,
    private val now: () -> Long = { li.gkd.app.util.monotonicTimeMillis() }) {
    private val input = GkdExecutionInput(now = now) {}
    private val policy = li.gkd.app.matching.input.MatchTimingPolicy()
    @Volatile private var previous: SnapshotRoot? = null
    // A declared page and its dialog are two different windows. Keep both even when
    // Android repeats the host event after the dialog has already taken focus.
    private var host: SnapshotRoot? = null
    private var dialog: Int? = null

    fun hostFor(pkg: String, window: Int): SnapshotRoot? = host?.takeIf {
        it.pkg == pkg && (window == it.window || window == dialog)
    }

    fun hostWindow(pkg: String): Int? = host?.takeIf { it.pkg == pkg }?.window
    private data class Reading(val id: Int, val pkg: String, val backing: Int?)
    @Volatile private var readingWindow: Reading? = null
    @Volatile var backingRevision = 0L
        private set

    fun reading(id: Int, pkg: String) {
        readingWindow = Reading(id, pkg, hostFor(pkg, id)?.window?.takeIf { it != id })
    }
    private var readingWindows = emptySet<Int>()
    private val windowRevisions = hashMapOf<Int, Long>()
    @Synchronized fun trackWindows(ids: Set<Int>) { readingWindows = ids; windowRevisions.clear() }
    @Synchronized fun revision(id: Int) = windowRevisions[id] ?: 0L
    @Synchronized fun endRead() { readingWindow = null; readingWindows = emptySet(); windowRevisions.clear() }
    // Main thread: invalidate each detached backing layer, not the focused popup.
    @Synchronized fun backingChanged(id: Int, pkg: String?): Boolean {
        val source = readingWindow ?: return false
        if (id == source.id || pkg != source.pkg || (id != source.backing && id !in readingWindows)) return false
        backingRevision++
        windowRevisions[id] = (windowRevisions[id] ?: 0L) + 1
        return true
    }
    val isReading: Boolean get() = readingWindow != null

    fun allowsTextRefresh(id: Int, pkg: String?): Boolean {
        val source = readingWindow ?: return false
        return id >= 0 && source.id == id && source.pkg == pkg
    }

    fun ignoresContentRefresh(id: Int, pkg: String?): Boolean {
        val source = readingWindow ?: return false
        if (id < 0 || pkg.isNullOrBlank()) return false
        return allowsTextRefresh(id,pkg) || id != source.id && pkg != source.pkg
    }

    fun attach(root: SnapshotRoot?, declared: SnapshotRoot? = null) {
        previous = root
        host = declared?.takeIf { it.pkg == root?.pkg && it.activity == root.activity &&
            now() - it.at in 0L..120_000L &&
            com.sheepskip.app.SkipService.learningPageAllowed(it.pkg, it.activity, "com.sheepskip.app")
        }?.let { it.copy(window = it.hostWindow) }
        dialog = root?.window?.takeIf { host != null && it != host?.window }
    }

    var rejection: String? = null
        private set

    fun observe(window: Int, pkg: String, activity: String?, time: Long, launcher: Boolean = false) {
        if (window < 0 || pkg.isBlank() || input.isStale(time)) return
        if (!launcher && pkg != "com.android.systemui") {
            if (activity != null || host?.pkg != pkg) {
                val next = activity?.takeIf {
                    com.sheepskip.app.SkipService.learningPageAllowed(pkg, it, "com.sheepskip.app") }
                if (host?.window != window || host?.activity != next || host?.pkg != pkg) dialog = null
                host = next?.let { SnapshotRoot(pkg, window, it, now()) }
            } else if (window != host?.window) dialog = window
        } else if (window == host?.window || window == dialog) {
            host = null
            dialog = null
        }
        // Recents can be the last reported window before the previous dialog regains focus.
        // Keep the hint for the same underlying Activity, never for a different page or reused ID.
        previous?.let { old ->
            val compatible = if (pkg == old.pkg) {
                if (activity != null) activity == old.activity else window == old.window
            } else window != old.window && (launcher || pkg == "com.android.systemui")
            if (!compatible) previous = null
        }
        input.windowState(window, pkg, activity, time, policy)
    }

    /** Only the root already obtained by the user's snapshot can confirm this window. */
    fun confirm(pkg: String, window: Int, focused: (Int) -> Boolean = { false }): String? {
        rejection = null
        fun reject(reason: String): String? { rejection = reason; return null }
        if (window < 0 || pkg.isBlank()) return reject("invalid_window")
        val current = input.isCurrentWindow(window, pkg)
        if (current && input.acceptRoot(input.page, window, pkg, policy)) {
            val activity = input.captureActivity(pkg, window)
            if (activity != null) return if (com.sheepskip.app.SkipService.learningPageAllowed(pkg, activity, "com.sheepskip.app")) activity else reject("activity_namespace")
        }
        hostFor(pkg, window)?.let { page ->
            return if (focused(window)) page.activity else reject("focus_unconfirmed")
        }
        // A restored dialog may emit only its View class, or no state event at all.
        // Do not write the handoff back as a new event or let it seed another window.
        val old = previous ?: return reject(if (input.windowKnown && !current) "window_changed" else "missing_activity")
        if (old.pkg != pkg || old.window != window) return reject("previous_window_mismatch")
        if (!com.sheepskip.app.SkipService.learningPageAllowed(pkg, old.activity, "com.sheepskip.app")) return reject("activity_namespace")
        if (now() - old.at !in 0L..120_000L) return reject("previous_window_expired")
        if (!focused(window)) return reject("focus_unconfirmed")
        return old.activity
    }
}

/** Applies only to our generated snapshot points, never imported subscription positions. */
internal object SnapshotTapPolicy {
    fun permitsTarget(rule: Rule, visible: Boolean, enabled: Boolean, editable: Boolean): Boolean =
        rule.source != RuleSource.LEARNED || ":snapshot:" !in rule.id || visible && enabled && !editable

    fun fullScreenImage(name: String?, bounds: GlobalSplashPolicy.Box, width: Int, height: Int): Boolean =
        width > 0 && height > 0 && name == "android.widget.ImageView" &&
            bounds.contains(GlobalSplashPolicy.Box(0,0,width,height))

    fun rejects(rule: Rule, name: String?, bounds: GlobalSplashPolicy.Box, width: Int, height: Int): Boolean =
        rule.source == RuleSource.LEARNED && ":snapshot:" in rule.id && rule.position != null &&
            rule.actionKind != ActionKind.BACK && fullScreenImage(name,bounds,width,height)
}

internal object SnapshotLearning {
    private fun AiSnapshotNode.value(key: String) = attr[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() && it.length <= 200 }
    private fun AiSnapshotNode.usable() = value("visibleToUser") == "true" && value("enabled") == "true" &&
        value("editable") != "true" && attr.int("width") > 0 && attr.int("height") > 0
    private fun AiSnapshotNode.small(w: Int, h: Int) = attr.int("width") <= w * .42 && attr.int("height") <= h * .18
    private val adId = Regex("(?i)(?:^|_)(?:ad|ads|advert|splash|interstitial|promotion)(?:_|$)|splashad|adcontainer|adlayout")
    private val genericIds = setOf("root", "content", "container", "contentview", "image", "imageview",
        "button", "button1", "button2", "button3", "text1", "text2", "title", "message")
    private fun AiSnapshotNode.controlId(): String? = LearnedRuleFactory.stableVid(
        value("id")?.substringAfterLast('/') ?: value("vid"))?.takeUnless { it.lowercase() in genericIds }

    // A window or drawing surface is not the button at the point, even with a unique ID.
    private fun AiSnapshotNode.stable(root: AiSnapshotNode): Boolean {
        if (pid < 0 || (attr.int("left") <= root.attr.int("left") && attr.int("top") <= root.attr.int("top") &&
                attr.int("right") >= root.attr.int("right") && attr.int("bottom") >= root.attr.int("bottom") &&
                value("name")?.endsWith("Button") != true && value("name")?.endsWith("TextView") != true)) return false
        val name = value("name").orEmpty()
        if (name.endsWith("WebView") || name.endsWith("SurfaceView")) return false
        val label = value("text") != null || value("desc") != null
        val id = controlId()
        if (id != null && closeId.containsMatchIn(id)) return true
        if (id != null && (id.endsWith("_container", true) || id.endsWith("_layout", true) ||
                id.equals("popup_dialog", true) || id.equals("adcontainer", true))) return false
        if (attr.int("childCount") > 0 && !label && value("clickable") != "true") return false
        return label || id != null && (!adId.containsMatchIn(id) || value("clickable") == "true")
    }

    // Only a recognized update heading may lose a version suffix, never an ID, amount or action label.
    private val updateHeading = Regex("""^(发现新版本|检测到新版本|有新版本|版本更新|更新提示|版本升级|升级提示|检查到更新)[\s:：]*[vV]?\s*\d+(?:\.\d+)+(?:[-_+][a-zA-Z0-9.]+)?\s*$""")
    private fun markerSelector(key: String, value: String, nodes: List<AiSnapshotNode>): String? {
        val prefix = if (key == "text" || key == "desc") updateHeading.matchEntire(value)?.groupValues?.get(1) else null
        if (prefix == null) return "[$key=${JsonPrimitive(value)}][visibleToUser=true]"
        if (nodes.count { it.value("visibleToUser") == "true" &&
                it.attr[key]?.jsonPrimitive?.contentOrNull?.startsWith(prefix) == true } != 1) return null
        return "[$key^=${JsonPrimitive(prefix)}][visibleToUser=true]"
    }
    private val clues = listOf("扭一扭", "扭动手机", "摇一摇", "点击或上滑", "第三方应用", "跳过广告", "滑动查看详情", "广告剩余", "Shake")
    private val prompts = listOf(
        SkipType.UPDATE to Regex("发现新版本|检测到新版本|有新版本|版本更新|更新提示|版本升级|立即更新|立即升级|检查到更新|升级提示"),
        SkipType.REVIEW to Regex("去评价|去评分|给个好评|给我们评分|给我们评价|评价一下|满意度调查|邀请您评价"),
        SkipType.FEATURE to Regex("完善身份|补充身份|完善个人信息|完善资料|稍后认证|立即认证"),
        SkipType.NOTIFY to Regex("公告|重要通知|开启通知|消息提醒|通知权限"),
        SkipType.OTHER to Regex("促销|限时优惠|限时折扣|限时活动|新人专享|新人礼包|领取优惠券|福利来袭"),
        SkipType.TEEN to Regex("青少年模式|未成年人模式"),
        SkipType.PERMISSION to Regex("权限申请|申请权限|权限说明"),
        SkipType.LOCATION to Regex("开启定位|获取位置")
    )
    private val promptIds = listOf(
        SkipType.UPDATE to Regex("upgrade|update|new_version"), SkipType.REVIEW to Regex("review|rating|rate_us"),
        SkipType.FEATURE to Regex("identity|complete_profile"), SkipType.NOTIFY to Regex("notice|announcement"),
        SkipType.OTHER to Regex("promotion|coupon|campaign|poster|benefit")
    )
    // Inline dialogs share a window with the home page. Keep evidence inside the nearest panel,
    // but still check uniqueness against the entire window that GKD will query.
    private fun panelNodes(tree: AiSnapshot, target: AiSnapshotNode): List<AiSnapshotNode> {
        val byId = tree.nodes.associateBy { it.id }
        imageModal(tree,target.id,tree.nodes.first().attr.int("width"),
            tree.nodes.first().attr.int("height"))?.let { modal ->
            val ids = scopeIds(tree,byId.getValue(modal.panelId))
            return tree.nodes.filter { it.id in ids }
        }
        fun ancestors(node: AiSnapshotNode) = generateSequence(node) { byId[it.pid] }.take(32)
        val panel = ancestors(target).drop(1).firstOrNull { node ->
            val name = node.value("vid").orEmpty() + " " + node.value("name").orEmpty()
            name.contains("dialog", true) || name.contains("popup", true) || name.contains("bottom_sheet", true)
        } ?: return tree.nodes
        return tree.nodes.filter { node -> ancestors(node).any { it.id == panel.id } }
    }
    private fun prompt(tree: AiSnapshot, target: AiSnapshotNode, panel: List<AiSnapshotNode>): Pair<String, SkipType>? {
        val visible = tree.nodes.filter { it.value("visibleToUser") == "true" }
        for (key in listOf("text", "desc", "vid")) {
            val hits = panel.mapNotNull { node ->
                if (node.id == target.id || !node.usable()) return@mapNotNull null
                val value = node.value(key)?.takeIf { it.length in 2..60 } ?: return@mapNotNull null
                val type = if (key == "vid") {
                    val id = LearnedRuleFactory.stableVid(value)?.lowercase() ?: return@mapNotNull null
                    if (listOf("dialog", "popup", "title", "prompt", "poster").none(id::contains)) return@mapNotNull null
                    promptIds.firstOrNull { it.second.containsMatchIn(id) }?.first
                } else prompts.firstOrNull { it.second.containsMatchIn(value) }?.first ?: SkipType.OTHER.takeIf {
                    val id = node.value("vid").orEmpty().lowercase()
                    "title" in id && ("dialog" in id || "popup" in id || panel.size < tree.nodes.size) &&
                        node.value("clickable") != "true" && value.length >= 4 && !value.all(Char::isDigit)
                }
                if (type == null || visible.count { it.value(key) == value } != 1) return@mapNotNull null
                val marker = markerSelector(key, value, visible) ?: return@mapNotNull null
                node to (marker to type)
            }
            // Prefer siblings in the same panel, then a heading rather than another action.
            hits.minWithOrNull(compareBy({ it.first.pid != target.pid }, { it.first.value("clickable") == "true" }))
                ?.let { return it.second }
        }
        return null
    }
    private fun evidence(tree: AiSnapshot, excluding: Int, panel: List<AiSnapshotNode>): Pair<String, Boolean>? {
        val visible = panel.filter { it.id != excluding && it.usable() }
        for (node in visible) for (key in listOf("text", "desc")) {
            val text = node.value(key) ?: continue
            if (text == "广告" && tree.nodes.count { it.usable() && it.value(key) == text } == 1)
                return "[$key=${JsonPrimitive(text)}][visibleToUser=true]" to false
        }
        for (node in visible) {
            val id = node.value("vid") ?: continue
            if (adId.containsMatchIn(id) && tree.nodes.count { it.usable() && it.value("vid") == id } == 1)
                return "[vid=${JsonPrimitive(id)}][visibleToUser=true]" to
                (id.contains("splash", true) || tree.activityId.orEmpty().contains("splash", true))
        }
        for (node in visible) for (key in listOf("text", "desc")) {
            val text = node.value(key) ?: continue
            val clue = clues.firstOrNull { it in text } ?: continue
            if (tree.nodes.count { it.usable() && it.value(key)?.contains(clue) == true } == 1)
                return "[$key*=${JsonPrimitive(clue)}][visibleToUser=true]" to true
        }
        return null
    }

    data class ImageMarker(val nodeId: Int, val label: String, val selector: String?, val issue: String? = null,
        val targetSelector: String? = null, val pattern: String? = null, val panelId: Int? = null)

    private data class AnonymousImageModal(val panelId: Int, val imageId: Int,
        val imageSelector: String, val closeSelector: String, val pattern: String = "scrim-poster-close")

    // A full-screen host is not itself an identifying marker. An anonymous modal
    // needs the complete local scrim / one-image card / close-image sibling motif.
    // These native predicates must hold together at runtime, not merely in a saved path.
    private fun anonymousImageModal(tree: AiSnapshot, targetId: Int, w: Int, h: Int): AnonymousImageModal? {
        val byId = tree.nodes.associateBy { it.id }
        val target = byId[targetId] ?: return null
        val panel = byId[target.pid] ?: return null
        val host = byId[panel.pid] ?: return null
        val root = tree.nodes.first()
        if (panel.value("name") != "android.view.ViewGroup" || !panel.usable() ||
            panel.value("clickable") != "false" || panel.attr.int("childCount") != 3 ||
            listOf("left","top","right","bottom").any { panel.attr.int(it) != host.attr.int(it) } ||
            panel.attr.int("left") > root.attr.int("left") || panel.attr.int("top") > root.attr.int("top") ||
            panel.attr.int("right") < root.attr.int("right") || panel.attr.int("bottom") < root.attr.int("bottom") ||
            target.value("name") != "android.widget.ImageView" || !target.usable() ||
            !target.small(w,h) || target.value("clickable") != "false" ||
            target.attr.int("childCount") != 0 || target.attr.int("index") != 2) return null
        val children = tree.nodes.filter { it.pid == panel.id }.associateBy { it.attr.int("index") }
        val scrim = children[0] ?: return null
        val card = children[1] ?: return null
        if (children.size != 3 || children[2]?.id != targetId ||
            scrim.value("name") != "android.widget.Button" || !scrim.usable() ||
            scrim.value("clickable") != "true" || scrim.attr.int("childCount") != 0 ||
            listOf("left","top","right","bottom").any { scrim.attr.int(it) != panel.attr.int(it) } ||
            card.value("name") != "android.view.ViewGroup" || !card.usable() ||
            card.value("clickable") != "true" || card.attr.int("childCount") != 1) return null
        val image = tree.nodes.singleOrNull { it.pid == card.id } ?: return null
        if (image.value("name") != "android.widget.ImageView" || !image.usable() || image.small(w,h) ||
            image.attr.int("index") != 0 || image.attr.int("childCount") != 0 ||
            image.value("clickable") != "false" || image.attr.int("bottom") > target.attr.int("top") ||
            target.attr.int("left") < image.attr.int("left") || target.attr.int("right") > image.attr.int("right")) return null
        val modalSelector = buildString {
            append("[name=\"android.view.ViewGroup\"][visibleToUser=true][clickable=false][childCount=3]")
            for ((path, child) in listOf("getChild(0)" to scrim, "getChild(1)" to card,
                    "getChild(1).getChild(0)" to image, "getChild(2)" to target)) {
                append("[$path.name=${JsonPrimitive(child.value("name"))}]")
                append("[$path.childCount=${child.attr.int("childCount")}]")
                append("[$path.clickable=${child.value("clickable")}][$path.visibleToUser=true]")
            }
            // Verify the local motif at runtime, without a frozen root path or pixel sizes.
            for (edge in listOf("left","top","right","bottom")) {
                append("[getChild(0).$edge=$edge]")
                append("[getChild(1).getChild(0).$edge=getChild(1).$edge]")
            }
            for (edge in listOf("left","top","right","bottom")) append("[$edge=parent.$edge]")
            append("[getChild(1).left>left][getChild(1).top>top]")
            append("[getChild(1).right<right][getChild(1).bottom<bottom]")
            append("[getChild(1).width.times(100)>width.times(42) || getChild(1).height.times(100)>height.times(18)]")
            append("[getChild(2).width>0][getChild(2).height>0]")
            append("[getChild(2).width.times(100)<=width.times(42)]")
            append("[getChild(2).height.times(100)<=height.times(18)]")
            append("[getChild(1).bottom<=getChild(2).top]")
            append("[getChild(2).left>=getChild(1).left][getChild(2).right<=getChild(1).right]")
        }
        return AnonymousImageModal(panel.id,image.id,
            "$modalSelector > [name=\"android.view.ViewGroup\"][index=1] > " +
                "[name=\"android.widget.ImageView\"][index=0]",
            "$modalSelector > [name=\"android.widget.ImageView\"][index=2]")
    }

    private fun imageModal(tree: AiSnapshot, targetId: Int, w: Int, h: Int): AnonymousImageModal? {
        if (!tree.complete || w <= 0 || h <= 0) return null
        return anonymousImageModal(tree,targetId,w,h) ?: posterImageModal(tree,targetId,w,h)
    }

    // A user-selected close below an inset poster. Full-screen ancestors are accepted
    // only with the complete local poster / optional pager dots / close relationship.
    private fun posterImageModal(tree: AiSnapshot, targetId: Int, w: Int, h: Int): AnonymousImageModal? {
        val byId = tree.nodes.associateBy { it.id }
        val children = tree.nodes.groupBy { it.pid }
        val target = byId[targetId] ?: return null
        val panel = byId[target.pid] ?: return null
        val host = byId[panel.pid] ?: return null
        val layouts = setOf("android.view.ViewGroup", "android.widget.FrameLayout",
            "android.widget.RelativeLayout", "android.widget.LinearLayout")
        val pagers = setOf("androidx.viewpager.widget.ViewPager", "androidx.viewpager2.widget.ViewPager2")
        val edges = listOf("left","top","right","bottom")
        fun sameBounds(a: AiSnapshotNode, b: AiSnapshotNode) = edges.all { a.attr.int(it) == b.attr.int(it) }
        if (!target.usable() || !target.small(w,h) || target.value("name") !in
            setOf("android.widget.ImageView", "android.widget.ImageButton") ||
            target.attr.int("childCount") != 0 || target.value("text") != null ||
            target.value("clickable") !in setOf("true","false") ||
            !panel.usable() || panel.value("name") !in layouts ||
            panel.value("clickable") !in setOf("true","false")) return null
        val siblings = children[panel.id].orEmpty().sortedBy { it.attr.int("index") }
        if (siblings.size !in 2..3 || panel.attr.int("childCount") != siblings.size ||
            siblings.map { it.attr.int("index") } != siblings.indices.toList() || siblings.last().id != targetId) return null
        val card = siblings.first()
        val closeIndex = siblings.lastIndex
        if (!card.usable() || card.small(w,h) ||
            card.attr.int("left") <= panel.attr.int("left") || card.attr.int("top") <= panel.attr.int("top") ||
            card.attr.int("right") >= panel.attr.int("right") || card.attr.int("bottom") >= panel.attr.int("bottom") ||
            target.attr.int("top") < card.attr.int("bottom") ||
            target.attr.int("left") < card.attr.int("left") || target.attr.int("right") > card.attr.int("right") ||
            target.attr.int("bottom") > panel.attr.int("bottom") ||
            target.attr.int("width") >= card.attr.int("width") || target.attr.int("height") >= card.attr.int("height")) return null
        val fullScreen = panel.attr.int("width") >= w && panel.attr.int("height") >= h
        if (fullScreen && (!sameBounds(panel,host) || host.attr.int("childCount") != 1)) return null
        val chain = mutableListOf(card)
        var terminal = card
        while (terminal.value("name") != "android.widget.ImageView" && terminal.value("name") !in pagers) {
            if (chain.size >= 8 || terminal.value("name") !in layouts || terminal.attr.int("childCount") != 1) return null
            val child = children[terminal.id].orEmpty().singleOrNull() ?: return null
            if (!child.usable() || child.attr.int("index") != 0 || !sameBounds(child,card)) return null
            chain.add(child)
            terminal = child
        }
        val paging = terminal.value("name") in pagers
        if (siblings.size == 3 && !paging) return null
        val imageIds = scopeIds(tree,terminal)
        val images = tree.nodes.filter { it.id in imageIds && it.usable() && !it.small(w,h) &&
            it.value("name") == "android.widget.ImageView" }
        val image = images.singleOrNull() ?: return null
        if (image.value("clickable") != "false" || image.attr.int("childCount") != 0 || !sameBounds(image,card) ||
            image.id != card.id && !sameBounds(image,byId[image.pid] ?: return null)) return null
        val dots = siblings.getOrNull(1)?.takeIf { siblings.size == 3 }
        if (dots != null) {
            val items = children[dots.id].orEmpty()
            if (!dots.usable() || dots.value("name") !in layouts || items.size !in 1..12 ||
                dots.attr.int("childCount") != items.size || dots.attr.int("top") < card.attr.int("bottom") ||
                dots.attr.int("bottom") > target.attr.int("top") ||
                dots.attr.int("left") < card.attr.int("left") || dots.attr.int("right") > card.attr.int("right") ||
                items.any { !it.usable() || it.value("name") != "android.view.ViewGroup" ||
                    it.attr.int("childCount") != 0 || it.value("text") != null || it.value("desc") != null ||
                    it.attr.int("width") >= target.attr.int("width") || it.attr.int("height") >= target.attr.int("height") }) return null
        }
        val panelSelector = buildString {
            append("[name=${JsonPrimitive(panel.value("name"))}][visibleToUser=true]")
            append("[clickable=${panel.value("clickable")}][childCount=${siblings.size}]")
            if (fullScreen) {
                for (edge in edges) append("[$edge=parent.$edge]")
                append("[parent.childCount=1]")
            }
            var path = "getChild(0)"
            for ((index, member) in chain.withIndex()) {
                if (index > 0) path += ".getChild(0)"
                append("[$path.name=${JsonPrimitive(member.value("name"))}][$path.visibleToUser=true]")
                if (member.value("name") !in pagers) append("[$path.childCount=${member.attr.int("childCount")}]")
                if (index > 0) for (edge in edges) append("[$path.$edge=getChild(0).$edge]")
            }
            // Matching runs from the image back to this panel. Bind that very image to
            // the card, not merely to a same-sized descendant somewhere inside the pager.
            val imageContext = if (paging) chain.size else chain.lastIndex
            for (edge in edges) append("[getPrev($imageContext).$edge=getChild(0).$edge]")
            append("[getPrev($imageContext).width=getChild(0).width][getPrev($imageContext).height=getChild(0).height]")
            append("[getChild(0).left>left][getChild(0).top>top][getChild(0).right<right][getChild(0).bottom<bottom]")
            append("[getChild(0).width.times(100)>width.times(42) || getChild(0).height.times(100)>height.times(18)]")
            append("[getChild($closeIndex).top>=getChild(0).bottom][getChild($closeIndex).bottom<=bottom]")
            append("[getChild($closeIndex).left>=getChild(0).left][getChild($closeIndex).right<=getChild(0).right]")
            append("[getChild($closeIndex).width>0][getChild($closeIndex).height>0]")
            append("[getChild($closeIndex).width<getChild(0).width][getChild($closeIndex).height<getChild(0).height]")
            append("[getChild($closeIndex).width.times(100)<=width.times(42)][getChild($closeIndex).height.times(100)<=height.times(18)]")
            if (dots != null) {
                append("[getChild(1).name=${JsonPrimitive(dots.value("name"))}][getChild(1).visibleToUser=true]")
                append("[getChild(1).childCount>0][getChild(1).childCount<=12]")
                append("[getChild(1).top>=getChild(0).bottom][getChild(1).bottom<=getChild($closeIndex).top]")
                append("[getChild(1).left>=getChild(0).left][getChild(1).right<=getChild(0).right]")
            }
        }
        val imagePath = chain.joinToString("") { member ->
            " > [name=${JsonPrimitive(member.value("name"))}][index=0][visibleToUser=true]"
        } + if (paging) " >n [name=\"android.widget.ImageView\"][visibleToUser=true]" else ""
        val imageSelector = panelSelector + imagePath +
            "[childCount=0][clickable=false][width>0][height>0]" +
            if (image.id != card.id) "[width=parent.width][height=parent.height]" else ""
        val close = "[name=${JsonPrimitive(target.value("name"))}][index=$closeIndex][childCount=0]" +
            "[clickable=${target.value("clickable")}][visibleToUser=true]"
        return AnonymousImageModal(panel.id,image.id,imageSelector,
            "@$close <n $imageSelector", if (paging) "carousel-poster-close" else "poster-close")
    }

    private val imagePanelId = Regex("(?i)dialog|popup|poster|promo|campaign|interstitial")

    // Accessibility traversal order is not Z order. Build one detached index per selection.
    private class ImageScopes(val tree: AiSnapshot, val w: Int, val h: Int) {
        val byId = tree.nodes.associateBy { it.id }
        private val children = tree.nodes.groupBy { it.pid }
        private val imageCounts = hashMapOf<Int, Int>()

        init {
            val stack = ArrayDeque<Pair<AiSnapshotNode, Boolean>>()
            tree.nodes.filter { it.pid !in byId }.forEach { stack.addLast(it to false) }
            val visited = hashSetOf<Int>()
            while (stack.isNotEmpty()) {
                val (node, exiting) = stack.removeLast()
                if (exiting) {
                    val image = node.usable() && !node.small(w,h) && node.value("name")?.endsWith("ImageView") == true
                    imageCounts[node.id] = (if (image) 1 else 0) +
                        children[node.id].orEmpty().sumOf { imageCounts[it.id] ?: 0 }
                } else if (visited.add(node.id)) {
                    stack.addLast(node to true)
                    children[node.id].orEmpty().forEach { stack.addLast(it to false) }
                }
            }
        }

        fun find(targetId: Int): AiSnapshotNode? {
            val target = byId[targetId] ?: return null
            return generateSequence(byId[target.pid]) { byId[it.pid] }.take(tree.nodes.size).firstOrNull { panel ->
                panel.pid in byId && panel.usable() && !panel.small(w,h) &&
                    (panel.attr.int("width") < w || panel.attr.int("height") < h) &&
                    panel.attr.int("left") <= target.attr.int("left") &&
                    panel.attr.int("top") <= target.attr.int("top") &&
                    panel.attr.int("right") >= target.attr.int("right") &&
                    panel.attr.int("bottom") >= target.attr.int("bottom") &&
                    (imagePanelId.containsMatchIn(panel.value("vid").orEmpty() + panel.value("id").orEmpty() +
                        panel.value("name").orEmpty()) ||
                        (imageCounts[panel.id] ?: 0) > (imageCounts[target.id] ?: 0))
            }
        }
    }

    private fun imageScope(tree: AiSnapshot, targetId: Int, w: Int, h: Int): AiSnapshotNode? =
        imageModal(tree,targetId,w,h)?.let { modal -> tree.nodes.single { it.id == modal.panelId } }
            ?: ImageScopes(tree,w,h).find(targetId)

    private fun scopeIds(tree: AiSnapshot, panel: AiSnapshotNode): Set<Int> {
        val children = tree.nodes.groupBy { it.pid }
        val ids = hashSetOf<Int>()
        val queue = ArrayDeque<AiSnapshotNode>().apply { add(panel) }
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (ids.add(node.id)) queue.addAll(children[node.id].orEmpty())
        }
        return ids
    }

    /** Detached same-panel candidates: independent identity or a verified local modal motif. */
    fun imageMarkers(tree: AiSnapshot, targetId: Int, w: Int, h: Int): List<ImageMarker> {
        tree.validate()
        require(tree.complete) { "控件树不完整，请重新采集" }
        val adapter = com.sheepskip.app.ai.AiSnapshotAdapter(tree)
        require(!adapter.incomplete) { "控件树结构不完整，请重新采集" }
        val target = tree.nodes.single { it.id == targetId }
        require(target.usable()) { "操作目标不可用，请重新选择" }
        val byId = tree.nodes.associateBy { it.id }
        val modal = imageModal(tree,targetId,w,h)
        val panel = modal?.let { byId.getValue(it.panelId) } ?: imageScope(tree,targetId,w,h) ?: return emptyList()
        val ids = scopeIds(tree,panel) - scopeIds(tree,target)
        val images = tree.nodes.filter { it.id in ids && it.usable() && !it.small(w,h) &&
            it.value("name")?.endsWith("ImageView") == true }
        if (modal != null) require(images.map { it.id } == listOf(modal.imageId)) {
            "匿名弹窗图片结构不唯一，请从控件树核对"
        }
        val candidates = images.ifEmpty { listOf(panel).filter { it.id in ids } }
        fun unique(selector: String, node: AiSnapshotNode): Boolean {
            val compiled = SelectorCache.compile(selector) ?: return false
            if (compiled.validateType(li.gkd.selector.createDefaultSelectorTypeModel()) !is
                li.gkd.selector.SelectorTypeResult.Success) return false
            // Each detached replay has its own budget; earlier candidates must not exhaust later ones.
            val replay = com.sheepskip.app.ai.AiSnapshotAdapter(tree)
            return tree.nodes.mapNotNull { compiled.match(it,replay)?.id }.toSet() == setOf(node.id)
        }
        return candidates.map { node ->
            var selector = if (modal?.imageId == node.id) modal.imageSelector
                else imageSelector(tree,node)?.takeIf { unique(it,node) }
            // Prefer an independently identified ancestor when available.
            if (selector == null) {
                var current = node
                var suffix = ""
                while (current.id != panel.id) {
                    val name = current.value("name") ?: break
                    suffix = " > [name=${JsonPrimitive(name)}][index=${current.attr.int("index")}][visibleToUser=true]" + suffix
                    val parent = byId[current.pid] ?: break
                    val anchor = imageSelector(tree,parent)
                    if (anchor != null && unique(anchor,parent)) {
                        selector = (anchor + suffix).takeIf { unique(it,node) }
                        break
                    }
                    current = parent
                }
            }
            val targetSelector = modal?.closeSelector
            if (modal != null && (selector == null || !unique(selector,node) || !unique(modal.closeSelector,target))) {
                selector = null
            }
            ImageMarker(node.id, "${if (images.isEmpty()) "弹窗容器" else "图片"} #${node.id} · " +
                (node.value("vid") ?: node.value("id") ?: node.value("desc") ?: node.value("name").orEmpty()),
                selector, if (selector == null)
                    "缺少独立唯一的 ID、描述或可靠同层弹窗结构，不能仅凭外框作标识" else null,
                targetSelector = targetSelector.takeIf { selector != null },
                pattern = modal?.pattern, panelId = panel.id)
        }
    }

    // Included only in an explicit local export. No extra live traversal or screenshots.
    fun imageStructureDiagnostics(tree: AiSnapshot, w: Int, h: Int): JsonObject {
        val targets = tree.nodes.filter { it.usable() && it.small(w,h) && it.attr.int("childCount") == 0 &&
            it.value("name") in setOf("android.widget.ImageView","android.widget.ImageButton") }
        return buildJsonObject {
            put("complete", tree.complete)
            put("scope", "detached-snapshot-candidates-only")
            put("candidateCount", targets.size)
            put("truncated", targets.size > 32)
            put("candidates", buildJsonArray { targets.take(32).forEach { target ->
                val modal = imageModal(tree,target.id,w,h)
                val replay = if (modal == null) null else runCatching {
                    imageMarkers(tree,target.id,w,h).singleOrNull { it.nodeId == modal.imageId }
                }
                val nativeUnique = replay?.getOrNull()?.let { it.selector != null && it.targetSelector != null } == true
                add(buildJsonObject {
                    put("targetId", target.id)
                    put("targetParentId", target.pid)
                    put("targetClickable", target.value("clickable") == "true")
                    put("motifRecognized", modal != null)
                    put("nativeUnique", nativeUnique)
                    put("recognized", nativeUnique)
                    if (modal != null) {
                        put("panelId", modal.panelId); put("markerId", modal.imageId)
                        put("pattern", modal.pattern); put("defaultType", SkipType.FULL_AD.key)
                        put("candidateMarkerSelector", modal.imageSelector)
                        put("candidateTargetSelector", modal.closeSelector)
                        if (!nativeUnique) put("issue", replay?.exceptionOrNull()?.message?.take(256)
                            ?: "局部结构存在，但原生选择器未完整且唯一地关联图片和目标")
                    } else put("issue", "尚未识别出可靠的同层海报与关闭结构；不凭图片或坐标猜测")
                })
            } })
        }
    }

    fun pick(tree: AiSnapshot, x: Int, y: Int, w: Int, h: Int, pointOnly: Boolean, within: Set<Int>? = null): AiSnapshotNode? {
        if (x !in 0 until w || y !in 0 until h) return null
        fun contains(n: AiSnapshotNode) = x in n.attr.int("left") until n.attr.int("right") &&
            y in n.attr.int("top") until n.attr.int("bottom")
        if (tree.nodes.any { it.value("editable") == "true" && contains(it) }) return null
        // A disabled badge is not a close button. Do not fall through it to a larger,
        // unrelated advertising image whose tap opens the landing page.
        val unavailable = tree.nodes.filter { (within == null || it.id in within) &&
            it.value("visibleToUser") == "true" && it.value("enabled") == "false" && contains(it) }
        var hits = tree.nodes.filter { n -> (within == null || n.id in within) && n.usable() && contains(n) }
        // Match GKD's snapshot hit testing: discard ancestors whose bounds contain
        // another hit, then discard branch containers that only wrap a smaller hit.
        // Accessibility traversal order is not Z order, so never infer layering from node index.
        val byId = tree.nodes.associateBy { it.id }
        fun ancestors(id: Int): Sequence<Int> = sequence {
            var parent = byId[id]?.pid
            var remaining = tree.nodes.size
            while (parent != null && parent in byId && remaining-- > 0) {
                yield(parent)
                parent = byId[parent]?.pid
            }
        }
        fun containsNode(outer: AiSnapshotNode, inner: AiSnapshotNode) =
            outer.attr.int("left") <= inner.attr.int("left") && outer.attr.int("top") <= inner.attr.int("top") &&
                outer.attr.int("right") >= inner.attr.int("right") && outer.attr.int("bottom") >= inner.attr.int("bottom")
        val hitIds = hits.mapTo(hashSetOf()) { it.id }
        val ancestorContainers = hits.asSequence().flatMap { hit -> ancestors(hit.id)
            .filter { it in hitIds && containsNode(byId.getValue(it),hit) } }.toSet()
        hits = hits.filterNot { it.id in ancestorContainers }
        val branchContainers = hits.filter { outer -> hits.any { inner ->
            inner.id != outer.id && (outer.pid in ancestors(inner.id) || outer.pid !in byId) &&
                containsNode(outer,inner) && !containsNode(inner,outer)
        } }.mapTo(hashSetOf()) { it.id }
        hits = hits.filterNot { it.id in branchContainers }
        // Area, not semantic strength: a large home image with an ID must not
        // steal a small close control. Equal unrelated leaves stay ambiguous.
        val ordered = hits.sortedBy { it.attr.int("width").toLong() * it.attr.int("height") }
        val first = ordered.firstOrNull() ?: return null
        val area = first.attr.int("width").toLong() * first.attr.int("height")
        if (unavailable.any { it.attr.int("width").toLong() * it.attr.int("height") < area }) return null
        if (ordered.drop(1).any { it.attr.int("width").toLong() * it.attr.int("height") == area }) return null
        return first
    }

    fun anchor(tree: AiSnapshot, x: Int, y: Int, w: Int, h: Int, targetId: Int? = null): String {
        val within = targetId?.let { imageScope(tree,it,w,h) }?.let { scopeIds(tree,it) }
        val node = pick(tree,x,y,w,h,false,within) ?: error("请选择操作目标所在弹窗内的独立标识，不能选择下层页面")
        require(node.id != targetId) { "标识须独立于操作目标，请另选标题或控件" }
        val key = listOf("text", "desc", "vid").firstOrNull { key ->
            val value = node.value(key) ?: return@firstOrNull false
            value.length in 2..60 && value !in setOf("关闭", "确定", "取消", "返回", "首页", "搜索", "content") &&
                !value.all(Char::isDigit) && tree.nodes.count { it.value(key) == value } == 1
        } ?: error("标识为空、太常见或有重复，请另选独有标题或控件")
        return requireNotNull(markerSelector(key, checkNotNull(node.value(key)), tree.nodes)) {
            "更新标题有重复，请另选独有标识"
        }
    }

    /** Explicit marker only: a small badge over a poster is not the poster, and the poster is never the tap. */
    fun imageAnchor(tree: AiSnapshot, x: Int, y: Int, w: Int, h: Int, targetId: Int): Pair<Int, String> {
        require(tree.complete && x in 0 until w && y in 0 until h) { "请在完整快照中选择图片" }
        val hits = tree.nodes.filter { x in it.attr.int("left") until it.attr.int("right") &&
            y in it.attr.int("top") until it.attr.int("bottom") }
        require(hits.none { it.value("editable") == "true" }) { "不能使用输入区域作为标识" }
        if (imageScope(tree,targetId,w,h) != null) {
            val markers = imageMarkers(tree,targetId,w,h).filter { marker -> hits.any { it.id == marker.nodeId } }
            require(markers.size <= 1) { "多张图片重叠，请使用智能载入的候选列表" }
            val marker = requireNotNull(markers.singleOrNull()) { "此处不属于目标弹窗的图片，请使用智能载入图片标识" }
            return marker.nodeId to requireNotNull(marker.selector) { marker.issue.orEmpty() }
        }
        val candidates = hits.filter { it.usable() && !it.small(w,h) }
        val images = candidates.filter { it.value("name")?.endsWith("ImageView") == true }
        require(images.size <= 1) { "多张图片重叠，请选不重叠的位置" }
        val image = images.singleOrNull()
        require(image?.id != targetId) { "图片标识不能与操作目标相同" }
        if (image != null) imageSelector(tree, image)?.let { return image.id to it }
        // An anonymous image may use its own panel, never the feed behind it.
        val panelId = Regex("(?i)dialog|popup|poster|promo|campaign|interstitial|splash|banner")
        val panels = candidates.filter { node ->
            node.id != targetId && node.pid >= 0 && (image == null || node.id == image.pid) &&
                (node.attr.int("width") < w || node.attr.int("height") < h) &&
                panelId.containsMatchIn((node.value("vid") ?: node.value("id")).orEmpty().substringAfterLast('/'))
        }
        val panel = requireNotNull(panels.singleOrNull()) { "未找到唯一图片或弹窗容器，请改选其他标识" }
        return panel.id to requireNotNull(imageSelector(tree,panel)) { "容器没有唯一 ID 或描述，请改选其他标识" }
    }

    private fun imageSelector(tree: AiSnapshot, node: AiSnapshotNode): String? {
        for (key in listOf("vid", "id", "desc")) {
            val value = node.value(key) ?: continue
            val local = value.substringAfterLast('/')
            if (local.lowercase() in setOf("content","root","container","image","imageview","图片","关闭","返回","首页")) continue
            if (key == "desc") {
                if (value.length !in 2..60 || value.all(Char::isDigit)) continue
            } else if (LearnedRuleFactory.stableVid(local) == null) continue
            if (tree.nodes.count { it.value(key) == value } == 1)
                return "[$key=${JsonPrimitive(value)}][visibleToUser=true]"
        }
        return null
    }

    private val closeId = Regex("(?:^|_)(?:close|dismiss|cancel)(?:_|$)", RegexOption.IGNORE_CASE)

    private fun isCloseIdentity(key: String, value: String): Boolean = when (key) {
        "id", "vid" -> LearnedRuleFactory.stableVid(value.substringAfterLast('/'))?.let(closeId::containsMatchIn) == true
        else -> value.lowercase() in setOf("关闭", "关闭弹窗", "关闭广告", "取消", "暂不更新", "close", "dismiss")
    }

    /** Replay the generated native document against detached nodes, never the live application. */
    fun verify(tree: AiSnapshot, targetId: Int, candidate: LearnCandidate) {
        require(tree.appId == candidate.pkg && tree.activityId == candidate.activity) { "快照页面与草稿不一致" }
        verify(tree, targetId, LearnedRuleFactory.create(candidate, requireActivity = false))
    }

    fun verify(tree: AiSnapshot, targetId: Int, rule: Rule) {
        require(tree.appId == rule.pkg && rule.activityIds.orEmpty() == listOfNotNull(tree.activityId)) { "请保留快照的应用和页面范围" }
        require(tree.complete) { "控件树不完整，请重新采集" }
        val selected = tree.nodes.singleOrNull { it.id == targetId } ?: error("目标控件不存在")
        require(SnapshotTapPolicy.permitsTarget(rule,selected.value("visibleToUser") == "true",
            selected.value("enabled") == "true",selected.value("editable") == "true")) {
            "快照目标已不可见、禁用或变为输入控件，请重新选择"
        }
        val root = tree.nodes.first()
        require(!SnapshotTapPolicy.rejects(rule,selected.value("name"),GlobalSplashPolicy.Box(
            selected.attr.int("left"),selected.attr.int("top"),selected.attr.int("right"),selected.attr.int("bottom")),
            root.attr.int("width"),root.attr.int("height"))) {
            "原规则把整张广告图片当作偏移点击目标，请重新选择独立关闭控件"
        }
        if (rule.contextSelectors.isEmpty()) {
            val target = tree.nodes.singleOrNull { it.id == targetId }
                ?: error("目标控件不存在")
            val adapter = com.sheepskip.app.ai.AiSnapshotAdapter(tree)
            require(!rule.learnedRegion && rule.position == null && target.stable(tree.nodes.first()) &&
                (LearnedRuleFactory.stableVid(target.value("vid")) != null ||
                    target.value("id")?.let { LearnedRuleFactory.stableVid(it.substringAfterLast('/')) } != null ||
                    listOfNotNull(target.value("text"), target.value("desc")).any(GlobalSplashPolicy::isDefaultLabel) ||
                    SkipType.of(rule.skipType) != SkipType.SPLASH &&
                        listOfNotNull(target.value("text"), target.value("desc")).isNotEmpty()) &&
                target.usable() &&
                rule.actionKind in setOf(ActionKind.CLICK, ActionKind.CLICK_NODE, ActionKind.CLICK_CENTER, ActionKind.BACK) &&
                listOf("vid", "id", "text", "desc").any { key ->
                    val value = target.value(key) ?: return@any false
                    val identity = "[$key=${JsonPrimitive(value)}]"
                    val selector = SelectorCache.compile(identity) ?: return@any false
                    if (rule.actionKind == ActionKind.BACK) {
                        // Only the exact visible close control can replace an independent popup marker.
                        val name = target.value("name") ?: return@any false
                        if (!isCloseIdentity(key, value) ||
                            rule.matchSelector != "$identity[name=${JsonPrimitive(name)}][visibleToUser=true]" ||
                            tree.nodes.count { selector.match(it, adapter) != null } != 1) return@any false
                    }
                    rule.matchSelector.orEmpty().contains(identity) && selector.match(target, adapter) != null
                }) { if (rule.actionKind == ActionKind.BACK) "返回需要唯一的关闭控件，请补选弹窗标识"
                    else "区域、通用目标或此动作仍须独立页面标识" }
        }
        val document = GkdRuleDocument.fromModels(listOf(rule))
        val hit = com.sheepskip.app.ai.reviewAiCandidate(tree, setOf(targetId), document.toString(),
            requireUniqueLearningTarget = true).single()
        require(hit.selected && !hit.incomplete) { "规则没有完整且唯一地命中选定目标，请重选或重拍" }
    }

    /** Last resort: the real parent chain plus exact, native parent-relative edge ratios. */
    private fun relativeRegionSelector(tree: AiSnapshot, node: AiSnapshotNode, predicate: String?): String {
        val byId = tree.nodes.associateBy { it.id }
        val parent = byId[node.pid]
        return buildString {
            append(predicate ?: "[name=${JsonPrimitive(node.value("name"))}][visibleToUser=true]")
            if (predicate == null) {
                val vid = LearnedRuleFactory.stableVid(node.value("vid"))
                if (vid != null) append("[vid=${JsonPrimitive(vid)}]")
                else node.value("id")?.takeIf {
                    LearnedRuleFactory.stableVid(it.substringAfterLast('/')) != null
                }?.let { append("[id=${JsonPrimitive(it)}]") }
            }
            append("[index=${node.attr.int("index")}][childCount=${node.attr.int("childCount")}]")
            if (parent == null) {
                // Preserve the existing explicitly identified drawing-root route, never an anonymous screen point.
                require(node.id == tree.nodes.first().id && node.pid < 0 && node.controlId() != null) {
                    "区域没有有效父控件或稳定标识，请重新选点"
                }
                append("[parent=null]")
                return@buildString
            }
            var current: AiSnapshotNode = parent
            var path = "parent"
            val visited = hashSetOf(node.id)
            while (true) {
                require(visited.add(current.id)) { "控件树结构不完整，请重新采集" }
                val name = requireNotNull(current.value("name")) { "缺少父控件类型，请重新采集" }
                append("[$path.name=${JsonPrimitive(name)}][$path.visibleToUser=true]")
                append("[$path.index=${current.attr.int("index")}][$path.childCount=${current.attr.int("childCount")}]")
                current.controlId()?.let {
                    val vid = LearnedRuleFactory.stableVid(current.value("vid"))
                    if (vid != null) append("[$path.vid=${JsonPrimitive(vid)}]")
                    else current.value("id")?.let { id -> append("[$path.id=${JsonPrimitive(id)}]") }
                }
                val next = byId[current.pid]
                if (next == null) {
                    require(current.id == tree.nodes.first().id && current.pid < 0) { "父控件链不完整，请重新采集" }
                    append("[$path.parent=null]")
                    break
                }
                current = next
                path += ".parent"
            }
            require(parent.attr.int("width").toLong() == parent.attr.int("right").toLong() - parent.attr.int("left") &&
                parent.attr.int("height").toLong() == parent.attr.int("bottom").toLong() - parent.attr.int("top")) {
                "父控件边界不完整，请重新采集"
            }
            require(parent.attr.int("left") >= 0 && parent.attr.int("top") >= 0) { "父控件区域超出画面，请重新采集" }
            append("[parent.left>=0][parent.top>=0][parent.right>parent.left][parent.bottom>parent.top]")
            append("[parent.width>0][parent.height>0]")
            append("[parent.width=parent.right.minus(parent.left)][parent.height=parent.bottom.minus(parent.top)]")
            for ((edge, origin, size) in listOf(
                    Triple("left","left","width"), Triple("right","left","width"),
                    Triple("top","top","height"), Triple("bottom","top","height"))) {
                val extent = parent.attr.int(size).toLong()
                require(extent > 0) { "父控件区域无效，请重新采集" }
                val offset = node.attr.int(edge).toLong() - parent.attr.int(origin)
                require(offset in 0L..extent) { "区域不在父控件内，请重新选点" }
                var divisor = extent
                var remainder = kotlin.math.abs(offset)
                while (remainder != 0L) {
                    val next = divisor % remainder
                    divisor = remainder
                    remainder = next
                }
                // Exact reduced fractions, divided first so native Int multiplication cannot overflow.
                // A valid numerator is at most its denominator; the result stays inside parent.$size.
                val denominator = extent / divisor
                val numerator = offset / divisor
                append("[parent.$size.rem($denominator)=0]")
                append("[$edge>=parent.$origin][$edge.minus(parent.$origin)=parent.$size.div($denominator).times($numerator)]")
            }
        }
    }

    fun draft(tree: AiSnapshot, x: Int, y: Int, w: Int, h: Int, pointOnly: Boolean, now: Long,
        controlsOnly: Boolean = false): LearnCandidate {
        val node = requireNotNull(pick(tree,x,y,w,h,pointOnly)) {
            "这里没有可唯一定位的页面区域，请重新选点"
        }
        val a = node.attr
        val activity = tree.activityId
        require(activity == null || com.sheepskip.app.SkipService.learningPageAllowed(tree.appId, activity, "com.sheepskip.app")) {
            "页面信息无效，请重新采集"
        }
        val bounds = intArrayOf(a.int("left"), a.int("top"), a.int("right"), a.int("bottom"))
        require(!SnapshotTapPolicy.fullScreenImage(node.value("name"),
            GlobalSplashPolicy.Box(bounds[0],bounds[1],bounds[2],bounds[3]),w,h)) {
            "此处只能定位整张广告图片，不能把它当作关闭按钮；请选择独立控件"
        }
        val small = node.small(w,h)
        val semantic = !pointOnly && node.stable(tree.nodes.first())
        require(!controlsOnly || (!pointOnly && (small || semantic))) {
            "这里没有独立可辨认控件，请另选目标或改用画面定格"
        }
        val modal = imageModal(tree,node.id,w,h)
        val panel = modal?.let { found ->
            val ids = scopeIds(tree,tree.nodes.single { it.id == found.panelId })
            tree.nodes.filter { it.id in ids }
        } ?: panelNodes(tree, node)
        val prompt = prompt(tree, node, panel)
        val ad = if (prompt == null) evidence(tree, node.id, panel) else null
        val marker = prompt?.first ?: ad?.first ?: modal?.imageSelector
        val fallback = when {
            modal != null -> SkipType.FULL_AD.key
            activity?.contains("splash",true) == true || ad?.second == true || (y < h/5 && x > w/2 && ad != null) -> SkipType.SPLASH.key
            ad != null -> SkipType.FULL_AD.key
            else -> SkipType.OTHER.key
        }
        val id = node.value("id")
        val text = node.value("text")
        val desc = node.value("desc")
        val parent = tree.nodes.find { it.id == node.pid }
        // Bare “跳过” is also used by onboarding. A genuine countdown still needs the
        // variable-digit selector so two simultaneous timers cannot look artificially unique.
        val countdown = listOfNotNull(text, desc).any { it.any(Char::isDigit) && GlobalSplashPolicy.isDefaultLabel(it) }
        val base = LearnCandidate(tree.appId, tree.appId, activity, text, id, node.value("vid"), desc,
            node.value("name"), bounds, parent?.value("id"), a.int("index"), now,
            skipType = prompt?.second?.key ?: if (modal != null) SkipType.FULL_AD.key
                else LearnedRuleFactory.guessType(text,id,desc,fallback).let {
                    if (it == SkipType.SPLASH.key && fallback == SkipType.OTHER.key && !countdown) fallback else it
                },
            actionKind = if (node.value("clickable") == "true") ActionKind.CLICK else ActionKind.CLICK_CENTER,
            step = 1, batch = now, conditions = listOfNotNull(marker))

        // The poster is evidence, never the tap target. Prefer its bound local structure
        // to an opaque close description; retain null Activity rather than inventing one.
        if (!pointOnly && modal != null && prompt == null) {
            val structured = base.copy(strategy = LearnStrategy.STRUCTURE,
                region = MarkedRegion(modal.closeSelector,modal.imageSelector,activity),
                conditions = emptyList())
            verify(tree,node.id,structured)
            return structured
        }

        // Replay only detached nodes. Even disabled duplicates count because GKD does not filter enabled.
        val adapter = com.sheepskip.app.ai.AiSnapshotAdapter(tree)
        fun unique(selector: Selector): Boolean = selector.match(node,adapter)?.id == node.id &&
            tree.nodes.none { it.id != node.id && selector.match(it,adapter) != null }
        var predicate: String? = null
        if (semantic) {
            // Never use a literal countdown to distinguish two otherwise interchangeable targets.
            if (listOfNotNull(text, desc).none(GlobalSplashPolicy::isDefaultLabel)) {
                fun uniqueCandidate(item: LearnCandidate) = unique(checkNotNull(LearnedRuleFactory.create(item, requireActivity = false).compiled))
                if (node.controlId() != null) {
                    val byId = base.copy(strategy = LearnStrategy.VIEW_ID)
                    if (uniqueCandidate(byId)) return byId
                }
                if (text != null && !text.all(Char::isDigit) && updateHeading.matchEntire(text) == null) {
                    val byText = base.copy(strategy = LearnStrategy.TEXT)
                    if (uniqueCandidate(byText)) return byText
                }
                if (desc != null && !desc.all(Char::isDigit) && updateHeading.matchEntire(desc) == null) {
                    val byDesc = base.copy(text = null, viewId = null, vid = null)
                    if (uniqueCandidate(byDesc)) return byDesc
                }
            }
            val initial = LearnedRuleFactory.create(base, requireActivity = false)
            if (unique(checkNotNull(initial.compiled))) return base
            val qualifiers = buildList {
                a["clickable"]?.jsonPrimitive?.booleanOrNull?.let { add("[clickable=$it]") }
                a["depth"]?.jsonPrimitive?.intOrNull?.let { add("[depth=$it]") }
                LearnedRuleFactory.stableVid(parent?.value("vid"))?.let { add("[parent.vid=${JsonPrimitive(it)}]") }
                add("[index=${base.index}]")
            }
            var suffix = ""
            for (field in qualifiers) {
                suffix += field
                val selector = checkNotNull(SelectorCache.compile(initial.matchSelector + suffix)) { "目标条件无效，请重新选点" }
                if (unique(selector)) return base.copy(targetQualifier = suffix)
            }
            // Geometry must narrow the last structural match, not reintroduce excluded nodes.
            predicate = initial.matchSelector + suffix
        }
        val region = run {
            require(!controlsOnly || small) { "未找到唯一控件，请另选目标或改用画面定格" }
            require(tree.complete) { "控件树不完整，无法核对区域，请重拍或选择有文字的控件" }
            require(bounds[0] >= 0 && bounds[1] >= 0 && bounds[2] <= w && bounds[3] <= h) { "区域超出画面，请重新选择" }
            val name = node.value("name") ?: error("缺少控件类型")
            // A stable control or its direct parent can locate the same point after a resize.
            // Keep the selected node as the action target; never substitute the parent's center.
            val relative = when {
                pointOnly && node.stable(tree.nodes.first()) && node.controlId() != null ->
                    LearnedRuleFactory.create(base.copy(strategy = LearnStrategy.VIEW_ID), requireActivity = false).matchSelector
                predicate == null && parent != null && parent.pid >= 0 && parent.controlId() != null &&
                    LearnedRuleFactory.stableVid(parent.value("vid")) != null ->
                    "[name=${JsonPrimitive(name)}][visibleToUser=true][parent.vid=${JsonPrimitive(parent.value("vid"))}][index=${base.index}]"
                else -> null
            }?.takeIf { unique(checkNotNull(SelectorCache.compile(it))) }
            val selector = relative ?: relativeRegionSelector(tree,node,predicate)
            // A splash activity and the target's own dimensions are not independent ad evidence.
            val guard = marker.orEmpty()
            fun fraction(v: Int, start: Int, size: Int) = ((v-start)*100000L/size).toInt().coerceIn(1,99999)
            if (small && !pointOnly) MarkedRegion(selector, guard, activity)
            else MarkedRegion(selector, guard, activity, fraction(x,bounds[0],a.int("width")), fraction(y,bounds[1],a.int("height")))
        }
        require(unique(checkNotNull(SelectorCache.compile(region.selector)))) {
            "多个控件的特征和区域重叠，无法区分。请在快照上重新选点或重新采集"
        }
        return base.copy(strategy = LearnStrategy.REGION, actionKind = ActionKind.CLICK_CENTER,
            region = region, conditions = emptyList())
    }
}
