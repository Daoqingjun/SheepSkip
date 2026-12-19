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
data class MarkedRegion(val selector: String, val evidence: String, val activity: String,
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
    fun allowsTextRefresh(id: Int, pkg: String?): Boolean {
        val source = readingWindow ?: return false
        return id >= 0 && source.id == id && source.pkg == pkg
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

internal object SnapshotLearning {
    private fun AiSnapshotNode.value(key: String) = attr[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() && it.length <= 200 }
    private fun AiSnapshotNode.usable() = value("visibleToUser") == "true" && value("enabled") == "true" &&
        value("editable") != "true" && attr.int("width") > 0 && attr.int("height") > 0
    private fun AiSnapshotNode.small(w: Int, h: Int) = attr.int("width") <= w * .42 && attr.int("height") <= h * .18
    private fun AiSnapshotNode.stable() = LearnedRuleFactory.stableVid(value("vid")) != null ||
        value("id")?.let { LearnedRuleFactory.stableVid(it.substringAfterLast('/')) } != null ||
        value("text") != null || value("desc") != null
    private val adId = Regex("(?i)(?:^|_)(?:ad|ads|advert|splash|interstitial|promotion)(?:_|$)|splashad|adcontainer|adlayout")
    private val clues = listOf("扭一扭", "扭动手机", "摇一摇", "点击或上滑", "第三方应用", "跳过广告", "滑动查看详情", "广告剩余", "Shake")
    private val prompts = listOf(
        SkipType.UPDATE to Regex("发现新版本|有新版本|版本更新|更新提示|版本升级|立即更新|立即升级|检查到更新|升级提示"),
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
                node to ("[$key=${JsonPrimitive(value)}][visibleToUser=true]" to type)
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

    fun pick(tree: AiSnapshot, x: Int, y: Int, w: Int, h: Int, pointOnly: Boolean): AiSnapshotNode? {
        if (x !in 0 until w || y !in 0 until h) return null
        fun contains(n: AiSnapshotNode) = x in n.attr.int("left") until n.attr.int("right") &&
            y in n.attr.int("top") until n.attr.int("bottom")
        if (tree.nodes.any { it.value("editable") == "true" && contains(it) }) return null
        val hits = tree.nodes.filter { n -> n.usable() && contains(n) }
        return hits.minWithOrNull(compareBy<AiSnapshotNode> {
            when {
                !pointOnly && it.small(w,h) && it.stable() -> 0
                it.small(w,h) -> 1
                else -> 2
            }
        }.thenBy { it.attr.int("width").toLong() * it.attr.int("height") }.thenByDescending { it.attr.int("depth") })
    }

    fun anchor(tree: AiSnapshot, x: Int, y: Int, w: Int, h: Int, targetId: Int? = null): String {
        val node = pick(tree,x,y,w,h,false) ?: error("请选择弹窗或页面内可辨认的标题或标识")
        require(node.id != targetId) { "标识须独立于操作目标，请另选标题或控件" }
        val key = listOf("text", "desc", "vid").firstOrNull { key ->
            val value = node.value(key) ?: return@firstOrNull false
            value.length in 2..60 && value !in setOf("关闭", "确定", "取消", "返回", "首页", "搜索", "content") &&
                !value.all(Char::isDigit) && tree.nodes.count { it.value(key) == value } == 1
        } ?: error("标识为空、太常见或有重复，请另选独有标题或控件")
        return "[$key=${JsonPrimitive(node.value(key))}][visibleToUser=true]"
    }

    /** Replay the generated native document against detached nodes, never the live application. */
    fun verify(tree: AiSnapshot, targetId: Int, candidate: LearnCandidate) {
        require(tree.appId == candidate.pkg && tree.activityId == candidate.activity) { "快照页面与草稿不一致" }
        verify(tree, targetId, LearnedRuleFactory.create(candidate))
    }

    fun verify(tree: AiSnapshot, targetId: Int, rule: Rule) {
        require(tree.appId == rule.pkg && rule.activityIds == listOf(tree.activityId)) { "请保留快照限定页面" }
        require(tree.complete) { "控件树不完整，请重新采集" }
        if (rule.contextSelectors.isEmpty()) {
            val target = tree.nodes.singleOrNull { it.id == targetId }
                ?: error("目标控件不存在")
            val adapter = com.sheepskip.app.ai.AiSnapshotAdapter(tree)
            require(!rule.learnedRegion && rule.position == null && target.stable() &&
                (LearnedRuleFactory.stableVid(target.value("vid")) != null ||
                    target.value("id")?.let { LearnedRuleFactory.stableVid(it.substringAfterLast('/')) } != null ||
                    listOfNotNull(target.value("text"), target.value("desc")).any(GlobalSplashPolicy::isDefaultLabel) ||
                    SkipType.of(rule.skipType) != SkipType.SPLASH &&
                        listOfNotNull(target.value("text"), target.value("desc")).isNotEmpty()) &&
                target.usable() && target.attr.int("width") * 100L <= tree.nodes.first().attr.int("width") * 42L &&
                target.attr.int("height") * 100L <= tree.nodes.first().attr.int("height") * 18L &&
                rule.actionKind in setOf(ActionKind.CLICK, ActionKind.CLICK_NODE, ActionKind.CLICK_CENTER) &&
                listOf("vid", "id", "text", "desc").any { key ->
                    val value = target.value(key) ?: return@any false
                    val selector = SelectorCache.compile("[$key=${JsonPrimitive(value)}]") ?: return@any false
                    // A target identity must actually be part of the saved selector, not just the captured node.
                    rule.matchSelector.orEmpty().contains("[$key=${JsonPrimitive(value)}]") &&
                        selector.match(target, adapter) != null
                }) { "区域、通用目标或非点击动作仍须独立页面标识" }
        }
        val document = GkdRuleDocument.fromModels(listOf(rule))
        val hit = com.sheepskip.app.ai.reviewAiCandidate(tree, setOf(targetId), document.toString(),
            requireUniqueLearningTarget = true).single()
        require(hit.selected && !hit.incomplete) { "规则没有完整且唯一地命中选定目标，请重选或重拍" }
    }

    fun draft(tree: AiSnapshot, x: Int, y: Int, w: Int, h: Int, pointOnly: Boolean, now: Long,
        controlsOnly: Boolean = false): LearnCandidate {
        val node = pick(tree,x,y,w,h,pointOnly) ?: error("这里没有可定位的页面区域，请重新选择")
        val a = node.attr
        val activity = tree.activityId?.takeIf { com.sheepskip.app.SkipService.learningPageAllowed(tree.appId, it, "com.sheepskip.app") }
            ?: error("页面受保护或缺少页面身份，请重新录制")
        val bounds = intArrayOf(a.int("left"), a.int("top"), a.int("right"), a.int("bottom"))
        val small = node.small(w,h)
        require(!controlsOnly || (small && !pointOnly)) { "这里没有独立小控件，请另选目标或改用画面定格" }
        val panel = panelNodes(tree, node)
        val prompt = prompt(tree, node, panel)
        val ad = if (prompt == null) evidence(tree, node.id, panel) else null
        val marker = prompt?.first ?: ad?.first
        val fallback = when {
            activity.contains("splash",true) || ad?.second == true || (y < h/5 && x > w/2 && ad != null) -> SkipType.SPLASH.key
            ad != null -> SkipType.FULL_AD.key
            else -> SkipType.OTHER.key
        }
        val id = node.value("id").takeIf { small }
        val text = node.value("text").takeIf { small }
        val desc = node.value("desc").takeIf { small }
        val parent = tree.nodes.find { it.id == node.pid }
        // Bare “跳过” is also used by onboarding. A genuine countdown still needs the
        // variable-digit selector so two simultaneous timers cannot look artificially unique.
        val countdown = listOfNotNull(text, desc).any { it.any(Char::isDigit) && GlobalSplashPolicy.isDefaultLabel(it) }
        val base = LearnCandidate(tree.appId, tree.appId, activity, text, id, node.value("vid").takeIf { small }, desc,
            node.value("name"), bounds, parent?.value("id"), a.int("index"), now,
            skipType = prompt?.second?.key ?: LearnedRuleFactory.guessType(text,id,desc,fallback).let {
                if (it == SkipType.SPLASH.key && fallback == SkipType.OTHER.key && !countdown) fallback else it
            },
            actionKind = if (node.value("clickable") == "true") ActionKind.CLICK else ActionKind.CLICK_CENTER,
            step = 1, batch = now, conditions = listOfNotNull(marker))

        // Replay only detached nodes. Even disabled duplicates count because GKD does not filter enabled.
        val adapter = com.sheepskip.app.ai.AiSnapshotAdapter(tree)
        fun unique(selector: Selector): Boolean = selector.match(node,adapter)?.id == node.id &&
            tree.nodes.none { it.id != node.id && selector.match(it,adapter) != null }
        var predicate: String? = null
        if (!pointOnly && small && node.stable()) {
            val vid = LearnedRuleFactory.stableVid(base.vid)
            // Preserve explicit skip labels: an ID can be reused for a different action later.
            if (vid != null && tree.nodes.count { it.value("vid") == vid } == 1 &&
                listOfNotNull(text,desc).none(GlobalSplashPolicy::isDefaultLabel)) {
                val byId = base.copy(strategy = LearnStrategy.VIEW_ID)
                if (unique(checkNotNull(LearnedRuleFactory.create(byId).compiled))) return byId
            }
            val initial = LearnedRuleFactory.create(base)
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
            require(tree.complete) { "控件树不完整，无法核对区域，请重拍或选择有文字的控件" }
            require(bounds[0] >= 0 && bounds[1] >= 0 && bounds[2] <= w && bounds[3] <= h) { "区域超出画面，请重新选择" }
            val name = node.value("name") ?: error("缺少控件类型")
            val selector = buildString {
                // enabled is available during capture, not in GKD's native selector schema.
                append(predicate ?: "[name=${JsonPrimitive(name)}][visibleToUser=true]")
                if (predicate == null) LearnedRuleFactory.stableVid(node.value("vid"))?.let { append("[vid=${JsonPrimitive(it)}]") }
                for (key in listOf("left", "top", "width", "height", "childCount")) append("[$key=${a.int(key)}]")
                if (predicate == null) append("[index=${base.index}]")
            }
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
