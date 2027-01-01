package com.sheepskip.app.engine

import li.gkd.app.matching.ForegroundRuleSnapshot
import li.gkd.app.matching.MatchWork
import li.gkd.app.matching.query.MatchQueryIncomplete
import li.gkd.app.matching.query.MatchQueryIncompleteReason
import li.gkd.app.matching.query.RuleQueryNodes
import li.gkd.app.matching.query.queryRules
import li.gkd.app.model.ActionResult
import li.gkd.app.rule.ResolvedRule
import li.gkd.app.rule.RuleDelayKind
import li.gkd.app.rule.RuleStatus

/** Discard descendants from the previous root even when Android reuses its logical node ID. */
internal inline fun <N : Any> requireExclusionRoot(previous: N?, cached: N?, read: () -> N?, reset: (N) -> Unit): N {
    val root = cached ?: read() ?: throw MatchQueryIncomplete(MatchQueryIncompleteReason.RootUnavailable)
    if (root !== previous) reset(root)
    return root
}

/** Identify the exact native article entry for menu handoff and query-local reuse. */
internal object WechatArticleEntry {
    const val ORIGINAL = "@View[childCount<5][bottom<2000] > [text^=\"广告\"][text.length<4][visibleToUser=true]"
    private val original by lazy { checkNotNull(SelectorCache.compile(ORIGINAL)).toString() }

    fun isArticle(model: Rule?): Boolean = model != null && model.source == RuleSource.GKD &&
        model.nativeSourceKey == null && model.nativeSubscriptionId == 667L && model.pkg == "com.tencent.mm" &&
        model.groupKey == 35 && model.groupName == "分段广告-公众号文章内广告"

    fun matches(model: Rule?, rule: ResolvedRule): Boolean = isArticle(model) && model?.key == 0 &&
        model.matchSelector == ORIGINAL && rule.subsItem.id == 667L &&
        (rule as? li.gkd.app.rule.AppRule)?.appId == model.pkg && rule.g.group.key == 35 &&
        rule.g.group.name == model.groupName && rule.key == 0 && !rule.matchRoot &&
        !rule.matchOptions.fastQuery && rule.anyMatches.isEmpty() && rule.matches.singleOrNull()?.toString() == original

    private val menuVeto by lazy {
        checkNotNull(SelectorCache.compile("""[text="不感兴趣" || text="与我无关" || text="感谢你的反馈"][visibleToUser=true]""")).toString()
    }

    fun hasOriginalMenuVeto(model: Rule?, rule: ResolvedRule) = matches(model, rule) &&
        rule.excludeAllMatches.isEmpty() && rule.excludeMatches.singleOrNull()?.toString() == menuVeto

    // Temporary first-step trial. Keep the subscription and all follow-up rules intact.
    private const val DIRECT_ENTRY = true
    fun directEntry(model: Rule?, rule: ResolvedRule) = DIRECT_ENTRY && hasOriginalMenuVeto(model, rule)

    fun forRule(model: Rule?, rule: ResolvedRule) = if (directEntry(model, rule))
        li.gkd.app.matching.query.RuleSelectorOverride("sheepskip_article_direct_v1", rule.matches, emptyList())
    else null

    inline fun yieldIncomplete(reason: String, model: Rule?, rule: ResolvedRule, eventId: Long?, replacementQueued: () -> Boolean) {
        if ((reason == MatchQueryIncompleteReason.ChildUnavailable.wireValue ||
                reason == MatchQueryIncompleteReason.RootUnavailable.wireValue) && matches(model, rule) && replacementQueued())
            throw ArticleMenuHandoff.SourceReady(eventId, "article_incomplete_handoff")
    }
}

/** Only watch physical reads while looking for the entry. Never abandon the window veto. */
internal class ArticleEntryBurst(private val page: Any, private val window: Int, private val startedAt: Long) {
    // Wait out the longest native node lifetime. One late layout event is insufficient.
    private val recent = LongArray(4)
    private var oldest = 0
    private var latest = startedAt

    fun shouldYield(nextPage: Any, nextWindow: Int, queued: Boolean, time: Long, now: Long): Boolean {
        if (!queued || page !== nextPage || window < 0 || window != nextWindow ||
            time <= startedAt || time < latest || time > now) return false
        if (time > latest) {
            recent[oldest] = time
            oldest = (oldest + 1) % recent.size
            latest = time
        }
        return now - startedAt >= 2_000L && recent[oldest] > startedAt && now - recent[oldest] <= 250L
    }
}

/** The three explicit prompts share a substring. Only the Android candidate search uses it. */
internal object ShortDramaPromptQuery {
    private val prompt by lazy { checkNotNull(SelectorCache.compile(RuleRepository.SHORT_DRAMA_PROMPT)) }
    private val indexed by lazy {
        li.gkd.app.matching.query.RuleSelectorOverride("sheepskip_short_drama_prompt_text_v1",
            listOf(prompt.withAndroidTextCandidate("上滑继续")))
    }

    fun forRule(model: Rule, rule: ResolvedRule): li.gkd.app.matching.query.RuleSelectorOverride? {
        if (model.pkg != "com.phoenix.read" || model.source != RuleSource.GKD || model.nativeSourceKey != null ||
            model.nativeSubscriptionId != 667L || model.groupKey != 1 || model.key != 1 ||
            model.groupName != "功能类-[上滑]继续看短剧" || model.matchSelector != RuleRepository.SHORT_DRAMA_PROMPT) return null
        if (rule.subsItem.id != 667L || (rule as? li.gkd.app.rule.AppRule)?.appId != model.pkg ||
            rule.g.group.key != 1 || rule.g.group.name != model.groupName || rule.key != 1 ||
            !rule.matchOptions.fastQuery || rule.parameters.swipeArg == null ||
            rule.parameters.matches.singleOrNull() != RuleRepository.SHORT_DRAMA_PROMPT) return null
        return indexed
    }
}

/** Retain observed content controls through auto-hide, within one confirmed foreground window. */
internal class ShortDramaSwipeProtection {
    private var protectedWindow: Int? = null

    fun blocks(window: Int): Boolean {
        if (protectedWindow != window) protectedWindow = null
        return protectedWindow != null
    }

    fun remember(window: Int) { protectedWindow = window }

    fun reset() { protectedWindow = null }

    companion object {
        private const val PACKAGE = "com.phoenix.read"
        private const val GROUP = "功能类-[上滑]继续看短剧"
        private const val HOME = "com.dragon.read.pages.main.MainFragmentActivity"

        fun applies(model: Rule?, rule: ResolvedRule): Boolean = model?.pkg == PACKAGE &&
            model.source == RuleSource.GKD && model.nativeSourceKey == null && model.nativeSubscriptionId == 667L &&
            model.groupKey == 1 && model.groupName == GROUP && model.key == 2 &&
            rule.subsItem.id == 667L && (rule as? li.gkd.app.rule.AppRule)?.appId == PACKAGE &&
            rule.g.group.key == 1 && rule.g.group.name == GROUP && rule.key == 2 &&
            rule.matchOptions.fastQuery && rule.parameters.swipeArg != null

        fun landscapeHome(activity: String?, landscape: Boolean) = landscape && activity == HOME

        val markers by lazy {
            listOf(
                // The bare hidden label also exists on ads. A structured episode description is stronger evidence.
                "选集" to """([text="选集" || desc="选集"][visibleToUser=true]) || ([desc^="选集 · "])""",
                "全集" to """[text*="全集" || desc*="全集"][visibleToUser=true]""",
                "预" to """[text*="预告" || desc*="预告" || text*="预先" || desc*="预先"][visibleToUser=true]""",
            ).map { (candidate, expression) ->
                checkNotNull(SelectorCache.compile(expression)).withAndroidTextCandidate(candidate)
            }
        }
    }
}

/** One committed entry can yield once, within the existing follow-up window. No node is retained. */
internal class ArticleMenuHandoff(private val page: Any, private val window: Int, private val committedAt: Long,
    private val followUpMillis: Long) {
    fun accepts(sourcePage: Any, sourceWindow: Int, eventTime: Long, queued: Boolean): Boolean =
        queued && sourcePage === page && window >= 0 && sourceWindow == window &&
            eventTime > committedAt && eventTime - committedAt < followUpMillis

    // A menu scan started inside the follow-up window can outlive it. Keep a candidate
    // observed by 20 protected through 25 and its exclusions, even after the deadline.
    private var candidateSeen = false
    fun observeText(text: CharSequence) {
        if (!candidateSeen && ("关闭此广告".contentEquals(text) || "不感兴趣".contentEquals(text) ||
                "与我无关".contentEquals(text) || "感谢你的反馈".contentEquals(text))) candidateSeen = true
    }

    fun canYieldLate(currentPage: Any, currentWindow: Int, runStart: Long, eventTime: Long,
        queued: Boolean, now: Long): Boolean = !candidateSeen && queued && page === currentPage &&
        window >= 0 && currentWindow == window && runStart - committedAt in 0 until followUpMillis &&
        now - committedAt >= followUpMillis && eventTime > runStart && eventTime <= now

    // A root-only run or a pre-click event cannot consume the next menu source.
    fun forQuery(currentPage: Any, now: Long, sourceWindow: Int?, sourceTime: Long): ArticleMenuHandoff? =
        takeIf { currentPage === page && now - committedAt in 0 until followUpMillis &&
            (sourceWindow == null || sourceWindow == window && sourceTime <= committedAt) }

    class SourceReady(val eventId: Long?, val reason: String = "article_source_handoff") :
        kotlinx.coroutines.CancellationException(reason)

    fun beforeRead(sourcePage: Any, sourceWindow: Int, eventTime: Long, queued: Boolean, eventId: Long?) {
        if (accepts(sourcePage, sourceWindow, eventTime, queued)) throw SourceReady(eventId)
    }

    companion object {
        fun isMenu(model: Rule?, preKeys: Collection<Int>): Boolean = WechatArticleEntry.isArticle(model) &&
            (model?.key == 20 || model?.key == 25) && preKeys.singleOrNull() == 0
    }
}

/** Keep the direct entry from replacing 25 as the last successful prerequisite while 50 loads. */
internal class ArticleFeedback private constructor(
    private val page: Any, private val window: Int, private val committedAt: Long, private val awaitingLast: Boolean,
) {
    fun deferredEntry(rules: ForegroundRuleSnapshot, currentPage: Any, currentWindow: Int?, sourceTime: Long,
        now: Long, followUpWindow: Long, modelOf: (ResolvedRule) -> Rule?): ResolvedRule? {
        if (page !== currentPage || window != currentWindow || now - committedAt !in 0 until followUpWindow) return null
        if (awaitingLast) {
            if (rules.currentRules.none { it.key == 50 && step(modelOf(it), it) == 50 && it.status.alive }) return null
        } else if (sourceTime <= 0 || sourceTime > committedAt) {
            // A completed menu only invalidates content events queued before its click returned.
            return null
        }
        return rules.currentRules.firstOrNull { it.key == 0 && WechatArticleEntry.directEntry(modelOf(it), it) }
    }

    companion object {
        fun step(model: Rule?, rule: ResolvedRule): Int? {
            if (!WechatArticleEntry.isArticle(model) || model?.key != rule.key || rule.subsItem.id != 667L ||
                (rule as? li.gkd.app.rule.AppRule)?.appId != "com.tencent.mm" || rule.g.group.key != 35) return null
            val text = when (rule.key) {
                20 -> "关闭此广告"
                25 -> "不感兴趣"
                50 -> "与我无关"
                else -> return null
            }
            val previous = if (rule.key == 50) 25 else 0
            return rule.key.takeIf { rule.parameters.preKeys.singleOrNull() == previous &&
                rule.parameters.matches.singleOrNull() == """[text="$text"][visibleToUser=true]""" }
        }

        fun committed(model: Rule?, rule: ResolvedRule, page: Any, window: Int, now: Long): ArticleFeedback? {
            if (window < 0) return null
            val key = step(model, rule) ?: return null
            return ArticleFeedback(page, window, now, awaitingLast = key == 25)
        }
    }
}

/** The separately configured packet flow retains its existing window policy. */
internal fun usesWindowFollowUps(rule: Rule): Boolean =
    rule.pkg == "com.tencent.mm" && rule.source == RuleSource.GKD &&
        rule.nativeSourceKey == null && rule.nativeSubscriptionId == 667L && rule.groupKey == 5 &&
        rule.groupName == "功能类-自动领取红包"

// 在同一适用范围内，主源完整未命中后才允许辅助源参与原生排序。专属开屏仍先于全局兜底。
private enum class QueryTier {
    LOCAL_SPLASH, APP_SPLASH, AUX_APP_SPLASH, BRAND_SPLASH, GLOBAL_SPLASH, AUX_GLOBAL_SPLASH,
    NORMAL, AUX_NORMAL, SUPPLEMENT
}

private fun ForegroundRuleSnapshot.subset(include: (ResolvedRule) -> Boolean) = ForegroundRuleSnapshot(
    topActivity, blockMatch, ruleSummary.copy(
        appIdToRules = mapOf(topActivity.appId to activityRules.filter(include)),
        globalRules = globalRules.filter(include)), ruleAvailability)

/** Keep native priority, dependencies and shared counters inside each ordered query set. */
internal suspend fun <N : Any> queryGkdWithSupplements(
    work: MatchWork,
    primary: ForegroundRuleSnapshot,
    supplements: ForegroundRuleSnapshot,
    nodes: RuleQueryNodes<N>,
    source: N?,
    isCurrent: () -> Boolean,
    schedule: (ResolvedRule, RuleDelayKind, Long) -> Unit,
    correctApp: (String) -> Unit,
    completed: (ResolvedRule, N, ActionResult) -> Unit,
    observed: ((ResolvedRule, String, Boolean, ActionResult?) -> Unit)? = null,
    forced: Boolean = false,
    modelOf: (ResolvedRule) -> Rule? = { null },
    deferredArticleEntry: ResolvedRule? = null,
    onQueryRules: (ForegroundRuleSnapshot) -> Unit = {},
) {
    val main = primary.currentRules.groupBy { rule ->
        val model = modelOf(rule)
        val aux = model?.nativeSourceKey?.startsWith("aux:") == true
        when {
            model?.category != RuleCategory.SPLASH -> if (aux) QueryTier.AUX_NORMAL else QueryTier.NORMAL
            model.isUnifiedGlobalSplash -> if (aux) QueryTier.AUX_GLOBAL_SPLASH else QueryTier.GLOBAL_SPLASH
            aux -> QueryTier.AUX_APP_SPLASH
            model.nativeSubscriptionId == GkdRuleDocument.LOCAL_ID -> QueryTier.LOCAL_SPLASH
            else -> QueryTier.APP_SPLASH
        }
    }
    val extra = supplements.currentRules.groupBy {
        if (modelOf(it)?.category == RuleCategory.SPLASH) QueryTier.BRAND_SPLASH else QueryTier.SUPPLEMENT
    }
    var splashWaiting = false
    var usedSource = false
    for (kind in QueryTier.entries) {
        val ordinary = kind == QueryTier.NORMAL || kind == QueryTier.AUX_NORMAL
        val appSplash = kind == QueryTier.APP_SPLASH || kind == QueryTier.AUX_APP_SPLASH
        val globalSplash = kind == QueryTier.GLOBAL_SPLASH || kind == QueryTier.AUX_GLOBAL_SPLASH
        // A waiting splash rule owns its fallback, not unrelated features on the same page.
        if (splashWaiting && !ordinary) continue
        val members = main[kind] ?: extra[kind] ?: continue
        val owner = if (kind in main) primary else supplements
        // A deferred main entry is still pending. Do not let an auxiliary source take its place.
        val deferred = deferredArticleEntry?.takeIf { kind == QueryTier.NORMAL && it in members }
        if (deferred != null) work.trace(li.gkd.app.matching.diagnostics.MatchStage.Rule, "article_feedback_pending", deferred)
        val tier = if (deferred == null && members.size == owner.currentRules.size) owner else {
            val included = members.toSet()
            owner.subset { it !== deferred && it in included }
        }
        val useSource = ordinary || kind == QueryTier.LOCAL_SPLASH ||
            (appSplash && QueryTier.LOCAL_SPLASH !in main && (kind == QueryTier.APP_SPLASH || QueryTier.APP_SPLASH !in main)) ||
            (globalSplash && main.size == 1 && QueryTier.BRAND_SPLASH !in extra)
        val allowSteps = ordinary || kind == QueryTier.LOCAL_SPLASH || appSplash
        var blocked = deferred != null || tier.currentRules.any {
            val status = it.status
            status == RuleStatus.MatchDelay || status == RuleStatus.ActionDelay || status == RuleStatus.Cooldown
        }
        var dispatched = false
        var flowDispatched = false
        val windowFlows = tier.currentRules.filter { modelOf(it)?.let(::usesWindowFollowUps) == true }.toSet()
        val followUps = windowFlows.filter { it.parameters.preKeys.isNotEmpty() }.toSet()
        var incomplete = false
        val tierNodes = object : RuleQueryNodes<N> by nodes {
            override suspend fun root(): N? = nodes.root().also { if (it == null) incomplete = true }
            override fun appId(node: N): String? = nodes.appId(node).also { if (it == null) incomplete = true }
            override suspend fun perform(rule: ResolvedRule, node: N): ActionResult {
                dispatched = true
                flowDispatched = rule in windowFlows
                return nodes.perform(rule, node)
            }
        }
        suspend fun queryTier(eventSource: N?, rules: ForegroundRuleSnapshot): Boolean {
            var queryBlocked = false
            onQueryRules(rules)
            queryRules(work, rules, tierNodes, eventSource, forced,
                { isCurrent() && !flowDispatched && (allowSteps || !dispatched) },
                { rule, kind, delay -> queryBlocked = true; blocked = true; schedule(rule, kind, delay) }, correctApp, completed,
                observed = { rule, reason, matched, result ->
                    observed?.invoke(rule, reason, matched, result)
                    // A local ad miss is not a full-window miss. Finish native rules, but do
                    // not repeat this tier from root or authorize a lower tier on that evidence.
                    if (eventSource != null && reason == "not_matched" && tier.topActivity.appId == "com.tencent.mm") {
                        val flow = modelOf(rule)?.let { InAppAdActionSafety.flow(it) }
                        if (flow == InAppAdActionSafety.Flow.ARTICLE || flow == InAppAdActionSafety.Flow.MOMENTS)
                            blocked = true
                    }
                    if (matched || (reason != "not_matched" && reason != "ActionLimitReached" &&
                            reason != "MatchTimeout" && reason != "PrerequisitePending" && reason != "app_scope_excluded")) {
                        queryBlocked = true
                        blocked = true
                        if (!matched && reason != "MatchDelay" && reason != "ActionDelay" && reason != "Cooldown")
                            incomplete = true
                    }
                })
            return queryBlocked
        }
        // Only packet follow-ups have a separate window pass. Ad rules stay in priorityRules.
        if (followUps.isNotEmpty()) {
            val waiting = queryTier(null, tier.subset { it in followUps })
            work.ensureCurrent()
            if (waiting || incomplete || dispatched || !isCurrent()) return
        }
        val rules = if (followUps.isEmpty()) tier else tier.subset { it !in followUps }
        val eventSource = when {
            !useSource || source == null || rules.skipMatch -> null
            forced && rules.currentRules.none { it.status.ok && it.checkForced() } -> null
            usedSource -> nodes.refresh(source)
            else -> source
        }
        if (eventSource != null) usedSource = true
        queryTier(eventSource, rules)
        work.ensureCurrent()
        if (incomplete || dispatched || !isCurrent()) return
        // Never hand a subtree miss to a broader rule without confirming it from the root.
        if (!blocked && eventSource != null) {
            queryTier(null, rules)
            work.ensureCurrent()
            if (incomplete || dispatched || !isCurrent()) return
        }
        if (blocked) {
            if (ordinary) return
            splashWaiting = true
        }
    }
}
