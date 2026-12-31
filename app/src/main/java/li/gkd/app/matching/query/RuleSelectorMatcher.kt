package li.gkd.app.matching.query

import li.gkd.app.rule.ResolvedRule
import li.gkd.selector.MatchOptions
import li.gkd.selector.NodeAdapter
import li.gkd.selector.Selector
import li.gkd.selector.SelectorObserver

/** Explicit host-owned execution selectors; the native source definition is never mutated. */
data class RuleSelectorOverride(
    val reason: String,
    val matches: List<Selector>,
    val excludeMatches: List<Selector>? = null,
)

/** Root-only Android selectors skip descendants; other queries try self before descendants. */
inline fun <N : Any> querySingleSelector(
    node: N,
    selector: Selector,
    root: () -> N?,
    adapter: NodeAdapter<N>,
    options: MatchOptions,
    rootOnlySelectors: Boolean,
    observer: SelectorObserver<N>? = null,
): N? {
    val rootOnly = rootOnlySelectors && selector.isMatchRoot
    val target = if (rootOnly) root() ?: return null else node
    val result = selector.match(target, adapter, options, observer)
    if (result != null || rootOnly) return result
    return adapter.querySelector(target, selector, options, observer)
}

/** Merge only node-local literal-text vetoes. Absence requires a complete traversal. */
fun textExclusionQueries(selectors: List<Selector>, enabled: Boolean): List<Selector> {
    if (!enabled || selectors.size !in 2..8 || selectors.any { !it.isLocalTextExclusion() }) return selectors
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
    batchTextExclusions: Boolean = false,
    selectorOverride: RuleSelectorOverride? = null,
): N? =
    matchRuleSelectorsUsing(
        rule.matchRoot,
        rule.anyMatches,
        selectorOverride?.matches ?: rule.matches,
        textExclusionQueries(selectorOverride?.excludeMatches ?: rule.excludeMatches, batchTextExclusions && !rule.matchOptions.fastQuery),
        textExclusionQueries(rule.excludeAllMatches, batchTextExclusions && !rule.matchOptions.fastQuery),
        node,
        root,
        { target, selector, _, _ -> query(target, selector) },
        explain,
        if (rootExclusions) root else null,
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
): N? {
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
