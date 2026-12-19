package com.sheepskip.app.engine

import li.gkd.app.subscription.RawSubscription
import li.gkd.app.subscription.RawSubscription.RawAppGroup
import li.gkd.app.subscription.RawSubscription.RawAppRule

/** 一次装载共用一个索引。先放主库、品牌与功能，再依次放已接纳的辅助差异。 */
internal class AuxCoverage {
    private class Coverage {
        val names = hashMapOf<String, MutableSet<String>>()
        val targets = hashMapOf<String, MutableSet<String>>()
    }
    private val packages = hashMapOf<String, Coverage>()
    private data class GlobalScope(
        val anyApp: Boolean, val system: Boolean, val launcher: Boolean,
        val apps: Map<String, RawSubscription.RawGlobalApp>,
        val overrides: Map<String, RawSubscription.RawGlobalRuleApp>,
        val excluded: Set<String>,
        val conditions: List<String>, val alternatives: List<String>,
        val excludeMatches: List<String>, val excludeAllMatches: List<String>,
    )
    private val globalTargets = hashMapOf<String, MutableSet<GlobalScope>>()

    private fun scope(sub: RawSubscription, group: RawSubscription.RawGlobalGroup, rule: RawSubscription.RawGlobalRule) =
        GlobalScope(group.matchAnyApp ?: true, group.matchSystemApp ?: false, group.matchLauncher ?: false,
            group.apps.orEmpty().associateBy { it.id }, rule.apps.orEmpty().associateBy { it.id },
            sub.globalGroupAppGroupNameDisableMap[group.key].orEmpty(), rule.matches.orEmpty().dropLast(1),
            if (rule.matches.isNullOrEmpty()) emptyList() else rule.anyMatches.orEmpty(),
            rule.excludeMatches.orEmpty(), rule.excludeAllMatches.orEmpty())

    /** 历史主库只补未覆盖的目标，不能因为同名而整组删除。全局组保留原始排除范围。 */
    fun history(raw: RawSubscription): GkdNativeLoader.Loaded {
        // 按对象身份关联差集规则，依赖清理再次压缩位置也不影响原始编号。
        val origins = java.util.IdentityHashMap<RawSubscription.RawRuleProps, GkdNativeLoader.Origin>()
        val diff = differences(raw, matchGroupNames = false, origins = origins)
        val globals = raw.globalGroups.distinctBy { it.key }.mapNotNull { group ->
            val groupId = originalGroupId(raw.globalGroups, group)
            val alias = if (groupId < 0) raw.globalGroups.indexOfFirst { it === group } else null
            val rules = retainTargets(group.rules, groupId, alias, origins, { rule ->
                val scope = scope(raw, group, rule)
                val keep: (String) -> Boolean = { scope !in globalTargets[it.trim()].orEmpty() }
                keep
            }) { rule, hits -> rule.copy(anyMatches = hits) }
            if (rules.isEmpty()) null else group.copy(rules = rules)
        }
        val safe = withoutBrokenLinks(globals) { g, r ->
            g.copy(rules = r.filterIsInstance<RawSubscription.RawGlobalRule>())
        }
        return GkdNativeLoader.adapt(diff.copy(globalGroups = safe,
            originalGlobalExclusions = raw.globalGroupAppGroupNameDisableMap), "gkd", origins)
    }

    // 方括号仅是组标题里的强调标记，绝不能从选择器中剥离。
    private fun nameKey(name: String) = name.filterNot { it.isWhitespace() || it in "[]【】" }
    private fun pages(pkg: String, group: RawAppGroup, rule: RawAppRule): List<String> =
        (rule.activityIds ?: group.activityIds).orEmpty().map { if (it.startsWith('.')) pkg + it else it }
            .ifEmpty { listOf("") }

    // Activity 按前缀匹配。无范围或有交集时主源优先，明确不相交的页面可复用通用目标。
    private fun Set<String>?.overlaps(pages: List<String>) = this?.any { a ->
        pages.any { b -> a.startsWith(b) || b.startsWith(a) }
    } == true

    // matches 前面的选择器只是条件；仅在没有 matches 时才把 anyMatches 当备选目标。
    private fun targets(rule: RawSubscription.RawRuleProps): List<String> =
        rule.matches?.lastOrNull()?.let { listOf(it) } ?: rule.anyMatches.orEmpty()

    fun add(subscription: RawSubscription) {
        for (group in subscription.globalGroups.distinctBy { it.key }) {
            val keys = hashSetOf<Int>()
            for (rule in group.rules) {
                val targets = targets(rule)
                if (targets.isEmpty() || rule.key?.let { !keys.add(it) } == true) continue
                val scope = scope(subscription, group, rule)
                for (target in targets) globalTargets.getOrPut(target.trim()) { hashSetOf() }.add(scope)
            }
        }
        for (app in subscription.apps) {
            val covered = packages.getOrPut(app.id) { Coverage() }
            for (group in app.groups.distinctBy { it.key }) {
                val name = nameKey(group.name)
                val keys = hashSetOf<Int>()
                for (rule in group.rules) {
                    val original = targets(rule)
                    if (original.isEmpty() || rule.key?.let { !keys.add(it) } == true) continue
                    val scope = pages(app.id, group, rule)
                    if (name.isNotEmpty()) covered.names.getOrPut(name) { hashSetOf() }.addAll(scope)
                    for (target in original) covered.targets.getOrPut(target.trim()) { hashSetOf() }.addAll(scope)
                }
            }
        }
    }

    private fun originalGroupId(groups: List<RawSubscription.RawGroupProps>, group: RawSubscription.RawGroupProps): Int {
        if (group.key >= 0) return group.key
        val index = groups.indexOfFirst { it === group }
        return if (groups.any { it.key == index }) group.key else index
    }

    private inline fun <R : RawSubscription.RawRuleProps> retainTargets(
        rules: List<R>, groupId: Int, alias: Int?,
        origins: MutableMap<RawSubscription.RawRuleProps, GkdNativeLoader.Origin>?,
        predicate: (R) -> (String) -> Boolean, rebuild: (R, List<String>) -> R,
    ): List<R> {
        val keys = hashSetOf<Int>()
        var index = 0
        return rules.mapNotNull { rule ->
            val original = targets(rule)
            if (original.isEmpty()) return@mapNotNull null
            // 与原生加载器一致：有目标的重复 key 占原编号，但不会进入执行层。
            val ruleIndex = index++
            if (rule.key?.let { !keys.add(it) } == true) return@mapNotNull null
            val keep = predicate(rule)
            if (origins == null) {
                if (original.size == 1) return@mapNotNull rule.takeIf { keep(original[0]) }
                val hits = original.filter(keep)
                return@mapNotNull when (hits.size) {
                    0 -> null
                    original.size -> rule
                    else -> rebuild(rule, hits)
                }
            }
            val branches = original.indices.filter { keep(original[it]) }
            if (branches.isEmpty()) return@mapNotNull null
            val result = if (branches.size == original.size) rule else rebuild(rule, branches.map { original[it] })
            origins[result] = GkdNativeLoader.Origin(groupId, ruleIndex, branches, alias)
            result
        }
    }

    fun differences(subscription: RawSubscription, matchGroupNames: Boolean = true,
                    origins: MutableMap<RawSubscription.RawRuleProps, GkdNativeLoader.Origin>? = null): RawSubscription {
        val apps = subscription.apps.mapNotNull { app ->
            val covered = packages[app.id]
            // 先确定同编号的首条定义，避免首条被主库过滤后，后面的重复项反而复活。
            val groups = app.groups.distinctBy { it.key }.mapNotNull { group ->
                val existing = covered?.names?.get(nameKey(group.name))
                val groupId = if (origins == null) group.key else originalGroupId(app.groups, group)
                val alias = if (origins != null && groupId < 0) app.groups.indexOfFirst { it === group } else null
                val rules = retainTargets(group.rules, groupId, alias, origins, { rule ->
                    val scope = pages(app.id, group, rule)
                    val sameName = matchGroupNames && existing.overlaps(scope)
                    val keep: (String) -> Boolean = { !sameName && !covered?.targets?.get(it.trim()).overlaps(scope) }
                    keep
                }) { rule, hits -> rule.copy(anyMatches = hits) }
                if (rules.isEmpty()) null else group.copy(rules = rules)
            }
            val safe = withoutBrokenLinks(groups) { g, r -> g.copy(rules = r.filterIsInstance<RawAppRule>()) }
            if (safe.isEmpty()) null else app.copy(groups = safe)
        }
        return subscription.copy(apps = apps, globalGroups = emptyList())
    }

    /** 只认本组和显式 scope。依赖被截断时连同后继撤下，绝不清空 preKeys 使它无条件执行。 */
    private fun <G : RawSubscription.RawGroupProps> withoutBrokenLinks(
        input: List<G>, rebuild: (G, List<RawSubscription.RawRuleProps>) -> G
    ): List<G> {
        var groups = input
        while (groups.isNotEmpty()) {
            val byKey = groups.associateBy { it.key }
            var changed = false
            groups = groups.mapNotNull { group ->
                val scope = group.scopeKeys.orEmpty()
                if (scope.any { it !in byKey }) {
                    changed = true
                    return@mapNotNull null
                }
                val keys = group.rules.mapNotNullTo(hashSetOf()) { it.key }
                for (key in scope) byKey.getValue(key).rules.mapNotNullTo(keys) { it.key }
                val kept = group.rules.filter { rule ->
                    rule.preKeys.orEmpty().all { it in keys } &&
                        (rule.actionMaximumKey ?: group.actionMaximumKey)?.let { it in keys } != false &&
                        (rule.actionCdKey ?: group.actionCdKey)?.let { it in keys } != false
                }
                if (kept.size == group.rules.size) group else {
                    changed = true
                    if (kept.isEmpty()) null else rebuild(group, kept)
                }
            }
            if (!changed) break
        }
        return groups
    }
}
