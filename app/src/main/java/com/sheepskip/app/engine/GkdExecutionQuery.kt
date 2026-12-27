package com.sheepskip.app.engine

import li.gkd.app.matching.ForegroundRuleSnapshot
import li.gkd.app.matching.MatchWork
import li.gkd.app.matching.query.RuleQueryNodes
import li.gkd.app.matching.query.queryRules
import li.gkd.app.model.ActionResult
import li.gkd.app.rule.ResolvedRule
import li.gkd.app.rule.RuleDelayKind
import li.gkd.app.rule.RuleStatus

/** Narrow, explicit cross-screen adaptation for the known main-subscription article entry. */
internal object WechatArticleMatchAdaptation {
    const val ORIGINAL = "@View[childCount<5][bottom<2000] > [text^=\"广告\"][text.length<4][visibleToUser=true]"
    const val STRUCTURAL = "@View[childCount<5] > [text^=\"广告\"][text.length<4][visibleToUser=true]"
    const val REASON = "sheepskip_wechat_article_entry_structure_v1"

    private val original by lazy { checkNotNull(SelectorCache.compile(ORIGINAL)).toString() }
    private val adapted by lazy {
        li.gkd.app.matching.query.RuleSelectorOverride(REASON, listOf(checkNotNull(SelectorCache.compile(STRUCTURAL))))
    }

    fun forRule(model: Rule, rule: ResolvedRule): li.gkd.app.matching.query.RuleSelectorOverride? {
        if (model.source != RuleSource.GKD || model.nativeSourceKey != null ||
            model.nativeSubscriptionId != 667L || model.pkg != "com.tencent.mm" ||
            model.groupKey != 35 || model.key != 0 || model.groupName != "分段广告-公众号文章内广告" ||
            model.matchSelector != ORIGINAL) return null
        if (rule.subsItem.id != 667L || (rule as? li.gkd.app.rule.AppRule)?.appId != model.pkg ||
            rule.g.group.key != 35 || rule.g.group.name != model.groupName || rule.key != 0 ||
            rule.matchRoot || rule.matchOptions.fastQuery || rule.anyMatches.isNotEmpty() ||
            rule.matches.size != 1 || rule.matches.single().toString() != original) return null
        return adapted
    }
}

/** Only recognized WeChat flows opt in; arbitrary feature/custom rules keep native ordering. */
internal fun usesWindowFollowUps(rule: Rule): Boolean =
    when (InAppAdActionSafety.flow(rule)) {
        InAppAdActionSafety.Flow.ARTICLE, InAppAdActionSafety.Flow.MOMENTS -> true
        else -> rule.pkg == "com.tencent.mm" && rule.source == RuleSource.GKD &&
            rule.nativeSourceKey == null && rule.nativeSubscriptionId == 667L && rule.groupKey == 5 &&
            rule.groupName == "功能类-自动领取红包"
    }

/** 专属/本地 → 全局开屏 → 品牌补充；各层复用同一原生查询与动作通道。 */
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
    isGlobalSplash: (ResolvedRule) -> Boolean = { false },
    forced: Boolean = false,
    isWindowFlowRule: (ResolvedRule) -> Boolean = { false },
) {
    val globals = primary.globalRules.filter(isGlobalSplash)
    val tiers = if (globals.isEmpty()) listOf(primary, supplements) else listOf(
        ForegroundRuleSnapshot(primary.topActivity, primary.blockMatch,
            primary.ruleSummary.copy(globalRules = primary.ruleSummary.globalRules.filterNot(isGlobalSplash))),
        ForegroundRuleSnapshot(primary.topActivity, primary.blockMatch,
            primary.ruleSummary.copy(globalRules = globals, appIdToRules = emptyMap())),
        supplements,
    ).filter { it.currentRules.isNotEmpty() }
    for ((index, tier) in tiers.withIndex()) {
        var blocked = tier.currentRules.any {
            val status = it.status
            status == RuleStatus.MatchDelay || status == RuleStatus.ActionDelay || status == RuleStatus.Cooldown
        }
        var dispatched = false
        var flowDispatched = false
        val windowFlows = tier.currentRules.filter(isWindowFlowRule).toSet()
        val followUps = windowFlows.filter { it.parameters.preKeys.isNotEmpty() }.toSet()
        fun selectRules(include: (ResolvedRule) -> Boolean) = ForegroundRuleSnapshot(
            tier.topActivity, tier.blockMatch, tier.ruleSummary.copy(
                appIdToRules = tier.ruleSummary.appIdToRules.mapValues { (_, rules) -> rules.filter(include) },
                globalRules = tier.ruleSummary.globalRules.filter(include)), tier.ruleAvailability)
        val tierNodes = object : RuleQueryNodes<N> by nodes {
            override suspend fun root(): N? = nodes.root().also { if (it == null) blocked = true }
            override fun appId(node: N): String? = nodes.appId(node).also { if (it == null) blocked = true }
            override suspend fun perform(rule: ResolvedRule, node: N): ActionResult {
                dispatched = true
                flowDispatched = rule in windowFlows
                return nodes.perform(rule, node)
            }
        }
        suspend fun queryTier(eventSource: N?, rules: ForegroundRuleSnapshot = tier): Boolean {
            var queryBlocked = false
            queryRules(work, rules, tierNodes, eventSource, forced,
                { isCurrent() && !flowDispatched && (index == 0 || !dispatched) },
                { rule, kind, delay -> queryBlocked = true; blocked = true; schedule(rule, kind, delay) }, correctApp, completed,
                observed = { rule, reason, matched, result ->
                    observed?.invoke(rule, reason, matched, result)
                    if (matched || (reason != "not_matched" && reason != "ActionLimitReached" &&
                            reason != "MatchTimeout" && reason != "PrerequisitePending" && reason != "app_scope_excluded")) {
                        queryBlocked = true
                        blocked = true
                    }
                })
            return queryBlocked
        }
        // Known flow follow-ups may be siblings of the event source. Check their native
        // prerequisites at the admitted window before repeating an entry or unrelated query.
        if (followUps.isNotEmpty()) {
            val waiting = queryTier(null, selectRules { it in followUps })
            work.ensureCurrent()
            if (waiting || dispatched || !isCurrent()) return
        }
        queryTier(if (index == 0) source else null,
            if (followUps.isEmpty()) tier else selectRules { it !in followUps })
        work.ensureCurrent()
        if (blocked || dispatched || !isCurrent()) return
        // 同一次事件有界补一次完整根核对；局部未命中不能直接跳层，也不能饿死后续全局候选。
        if (index == 0 && source != null) {
            queryTier(null, if (followUps.isEmpty()) tier else selectRules { it !in followUps })
            work.ensureCurrent()
            if (blocked || dispatched || !isCurrent()) return
        }
    }
}
