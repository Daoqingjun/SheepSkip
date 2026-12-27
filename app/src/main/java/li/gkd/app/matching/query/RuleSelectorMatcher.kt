package li.gkd.app.matching.query

import li.gkd.app.rule.ResolvedRule
import li.gkd.selector.MatchOptions
import li.gkd.selector.NodeAdapter
import li.gkd.selector.Selector
import li.gkd.selector.SelectorObserver

/** Explicit host-owned execution selectors; the native source definition is never mutated. */
data class RuleSelectorOverride(val reason: String, val matches: List<Selector>)

/** Root-only Android selectors skip descendants; other queries try self before descendants. */
inline fun <N : Any> querySingleSelector(
    node: N,
    selector: Selector,
    root: () -> N?,
    adapter: NodeAdapter<N>,
    options: MatchOptions,
    rootOnlySelectors: Boolean,
    observer: SelectorObserver<N>? = null,
    existenceOnly: Boolean = false,
): N? {
    val rootOnly = rootOnlySelectors && selector.isMatchRoot
    val target = if (rootOnly) root() ?: return null else node
    val result = selector.match(target, adapter, options, observer)
    if (result != null || rootOnly) return result
    if (existenceOnly) {
        selector.existenceTextQueries?.let { queries ->
            val seen = mutableSetOf(adapter.getNodeKey(target))
            for (candidate in adapter.getFastQueryDescendants(target, queries)) {
                if (!seen.add(adapter.getNodeKey(candidate))) continue
                selector.match(candidate, adapter, options, observer)?.let { return it }
            }
        }
    }
    // An empty or fully rejected native candidate list cannot prove an exclusion absent.
    return adapter.querySelector(target, selector, options, observer)
}

/** Positive veto evidence only: no DFS, no absence proof, and never an action target. */
fun <N : Any> queryTextExclusionCandidate(
    node: N,
    selector: Selector,
    adapter: NodeAdapter<N>,
    options: MatchOptions,
    observer: SelectorObserver<N>? = null,
): N? {
    val queries = selector.existenceTextQueries ?: return null
    selector.match(node, adapter, options, observer)?.let { return it }
    val seen = mutableSetOf(adapter.getNodeKey(node))
    for (candidate in adapter.getFastQueryDescendants(node, queries)) {
        if (!seen.add(adapter.getNodeKey(candidate))) continue
        selector.match(candidate, adapter, options, observer)?.let { return it }
    }
    return null
}

/** Merge only node-local literal-text vetoes. Never used to select an action target.
 * Keep the adapter's original eager DFS/limits; absence still requires a complete traversal.
 */
fun textExclusionQueries(selectors: List<Selector>, enabled: Boolean): List<Selector> {
    if (!enabled || selectors.size !in 2..8 || selectors.any { it.existenceTextQueries == null }) return selectors
    val union = selectors.joinToString(" || ") { "($it)" }
    if (union.length > 8192) return selectors
    return when (val compiled = Selector.compile(union)) {
        is li.gkd.selector.SelectorCompileResult.Success -> listOf(compiled.value)
        else -> selectors
    }
}

/** Native scope by default; hosts may keep exclusions at the window root for local candidate reads. */
fun <N : Any> matchRuleSelectors(
    rule: ResolvedRule,
    node: N,
    root: () -> N?,
    query: (N, Selector) -> N?,
    explain: ((String) -> Unit)? = null,
    rootExclusions: Boolean = false,
    exclusionQuery: (N, Selector) -> N? = query,
    batchTextExclusions: Boolean = false,
    selectorOverride: RuleSelectorOverride? = null,
    exclusionCandidateQuery: ((N, Selector) -> N?)? = null,
): N? =
    matchRuleSelectorsUsing(
        rule.matchRoot,
        rule.anyMatches,
        selectorOverride?.matches ?: rule.matches,
        textExclusionQueries(rule.excludeMatches, batchTextExclusions && !rootExclusions && !rule.matchOptions.fastQuery),
        textExclusionQueries(rule.excludeAllMatches, batchTextExclusions && !rootExclusions && !rule.matchOptions.fastQuery),
        node,
        root,
        { target, selector, group, _ ->
            if (group == "excludeMatchesCandidates" || group == "excludeAllMatchesCandidates")
                exclusionCandidateQuery?.invoke(target, selector)
            else if ((rootExclusions || (batchTextExclusions && !rule.matchOptions.fastQuery)) &&
                (group == "excludeMatches" || group == "excludeAllMatches"))
                exclusionQuery(target, selector)
            else query(target, selector)
        },
        explain,
        if (rootExclusions) root else null,
        precheckExclusions = rootExclusions && !rule.matchOptions.fastQuery && exclusionCandidateQuery != null,
    )

/** Selector grouping semantics shared by ordinary queries and diagnostics. */
inline fun <N : Any> matchRuleSelectorsUsing(
    matchRoot: Boolean,
    anyMatches: List<Selector>,
    matches: List<Selector>,
    excludeMatches: List<Selector>,
    excludeAllMatches: List<Selector>,
    node: N,
    root: () -> N?,
    query: (N, Selector, String, Int) -> N?,
    noinline explain: ((String) -> Unit)?,
    noinline exclusionRoot: (() -> N?)? = null,
    precheckExclusions: Boolean = false,
): N? {
    if (precheckExclusions && exclusionRoot != null) {
        val groups = listOf("excludeMatches" to excludeMatches, "excludeAllMatches" to excludeAllMatches)
        if (groups.any { (_, selectors) -> selectors.any { it.existenceTextQueries != null } }) {
            val candidateRoot = exclusionRoot() ?: return null
            for ((group, selectors) in groups) {
                for ((index, selector) in selectors.withIndex()) {
                    if (selector.existenceTextQueries == null) continue
                    val excluded = query(candidateRoot, selector, "${group}Candidates", index) != null
                    // A candidate miss is not evidence of absence; all original passes follow.
                    if (explain != null) explain("${group}Candidates[$index]:${if (excluded) "hit" else "no_veto"}")
                    if (excluded) return null
                }
            }
        }
    }
    val targetRoot = if (matchRoot) root() ?: return null else node
    var result: N? = null
    if (anyMatches.isNotEmpty()) {
        for ((index, selector) in anyMatches.withIndex()) {
            result = query(targetRoot, selector, "anyMatches", index)
            if (explain != null)
                explain("anyMatches[$index]:${if (result == null) "miss" else "hit"}")
            if (result != null) break
        }
        if (result == null) return null
    }
    for ((index, selector) in matches.withIndex()) {
        result = query(targetRoot, selector, "matches", index)
        if (explain != null) explain("matches[$index]:${if (result == null) "miss" else "hit"}")
        if (result == null) return null
    }
    val excludeRoot = if (exclusionRoot != null && (excludeMatches.isNotEmpty() || excludeAllMatches.isNotEmpty()))
        exclusionRoot() ?: return null else targetRoot
    for ((index, selector) in excludeMatches.withIndex()) {
        val excluded = query(excludeRoot, selector, "excludeMatches", index) != null
        if (explain != null) explain("excludeMatches[$index]:${if (excluded) "hit" else "miss"}")
        if (excluded) return null
    }
    // Preserve the existing production semantics: any hit in excludeAllMatches rejects.
    for ((index, selector) in excludeAllMatches.withIndex()) {
        val excluded = query(excludeRoot, selector, "excludeAllMatches", index) != null
        if (explain != null) explain("excludeAllMatches[$index]:${if (excluded) "hit" else "miss"}")
        if (excluded) return null
    }
    return result
}
