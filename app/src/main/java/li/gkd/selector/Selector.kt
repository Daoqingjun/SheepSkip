package li.gkd.selector

import li.gkd.selector.engine.LogicalSelectorExpression
import li.gkd.selector.engine.SelectorExpression
import li.gkd.selector.engine.SelectorProgram
import li.gkd.selector.engine.UnitSelectorExpression
import li.gkd.selector.property.CompareOperator
import li.gkd.selector.property.ComparisonExpression
import li.gkd.selector.property.ValueExpression
import li.gkd.selector.property.collectOrFastQueryExpressions
import li.gkd.selector.syntax.PositionRecorder
import li.gkd.selector.syntax.SelectorParser
import li.gkd.selector.syntax.SelectorPrinter
import li.gkd.selector.syntax.SelectorTokenizer

public class Selector
internal constructor(
    private val expression: SelectorExpression,
    private val sourceMap: SelectorSourceMap?,
    private val androidCandidates: List<FastQuery>? = null,
) {
    private val program = SelectorProgram.compile(expression, sourceMap)

    override fun toString(): String {
        return SelectorPrinter.render(expression)
    }

    /**
     * Returns the target and successful path together for convenient JS calls via JsNodeAdapter.
     * This result-oriented API avoids requiring an observer to collect matching diagnostics.
     */
    public fun <T : Any> matchWithTrace(
        node: T,
        adapter: NodeAdapter<T>,
        options: MatchOptions = MatchOptions.default,
    ): SelectorMatch<T>? {
        return program.matchWithTrace(
            context = MatchContext(node),
            adapter = adapter,
            options = options,
        )
    }

    public fun <T : Any> match(
        node: T,
        adapter: NodeAdapter<T>,
        options: MatchOptions = MatchOptions.default,
        observer: SelectorObserver<T>? = null,
    ): T? {
        return if (observer == null) program.match(MatchContext(node), adapter, options)
        else program.matchExplained(MatchContext(node), adapter, options, observer)
    }

    internal val fastQueries: List<FastQuery>
        get() = androidCandidates ?: program.fastQueryList

    /** Android's text lookup includes standard content descriptions. Keep the exact predicate
     * on a separate instance so cached selectors and non-Android adapters remain unchanged. */
    internal fun withAndroidTextCandidate(value: String): Selector {
        require(value.isNotBlank())
        return Selector(expression, sourceMap, listOf(FastQuery.Text(value, CompareOperator.Include)))
    }

    /** Only node-local, literal text vetoes may share a traversal. */
    internal fun isLocalTextExclusion(): Boolean {
        val pending = ArrayDeque<SelectorExpression>()
        pending.addLast(expression)
        while (pending.isNotEmpty()) {
            when (val branch = pending.removeLast()) {
                is LogicalSelectorExpression -> {
                    if (branch.operator != LogicalOperator.Or) return false
                    pending.addLast(branch.right)
                    pending.addLast(branch.left)
                }
                is UnitSelectorExpression -> {
                    if (branch.relations.isNotEmpty() || branch.propertySelectors.size != 1) return false
                    var hasText = false
                    for (filter in branch.propertySelectors.single().filters) {
                        if (filter is ComparisonExpression && filter.operator == CompareOperator.Equal &&
                            (filter.left as? ValueExpression.Identifier)?.name == "visibleToUser" &&
                            (filter.right as? ValueExpression.BooleanLiteral)?.value == true) continue
                        if (hasText) return false
                        val terms = filter.collectOrFastQueryExpressions() ?: return false
                        hasText = terms.isNotEmpty() && terms.all {
                            it.operator == CompareOperator.Equal &&
                                (it.left as? ValueExpression.Identifier)?.name == "text" &&
                                !(it.right as? ValueExpression.StringLiteral)?.value.isNullOrEmpty()
                        }
                        if (!hasText) return false
                    }
                    if (!hasText) return false
                }
                else -> return false
            }
        }
        return true
    }

    /** Candidate filters extracted by the engine; an empty list means none are available. */
    public val fastQueryList: Array<FastQuery>
        get() = fastQueries.toTypedArray()

    public val isMatchRoot: Boolean
        get() = program.isMatchRoot

    public fun validateType(typeModel: SelectorTypeModel): SelectorTypeResult {
        val failure =
            program.validateType(typeModel.globalType) ?: return SelectorTypeResult.Success(this)
        return SelectorTypeResult.Failure(
            failure.toException(sourceMap?.rangeOf(failure.positionValue)),
        )
    }

    /** Collects every independent type error, retaining ranges when this selector was parsed. */
    public fun getTypeErrors(typeModel: SelectorTypeModel): Array<out SelectorTypeException> =
        program
            .collectTypeFailures(typeModel.globalType)
            .mapIndexed { order, failure ->
                order to failure.toException(sourceMap?.rangeOf(failure.positionValue))
            }
            .sortedWith(
                compareBy<Pair<Int, SelectorTypeException>> { (_, error) ->
                        error.index ?: Int.MAX_VALUE
                    }
                    .thenBy { (order) -> order },
            )
            .map { (_, error) -> error }
            .toTypedArray()

    public companion object {
        /** Strict semantic compilation for matching-only callers. */
        public fun compile(source: String): SelectorCompileResult =
            try {
                SelectorCompileResult.Success(Selector(SelectorParser(source).readSelector(), null))
            } catch (error: SelectorSyntaxException) {
                SelectorCompileResult.Failure(error)
            }

        /** Strict semantic parsing with source positions and highlight tokens. */
        public fun parse(source: String): SelectorParseResult {
            val tokens = SelectorTokenizer.tokenize(source)
            val recorder = PositionRecorder()
            return try {
                val parsed = SelectorParser(source, recorder).readSelector()
                val recordedPositions = recorder.freeze()
                val selector = Selector(parsed, recordedPositions.sourceMap)
                SelectorParseResult.Success(
                    value = selector,
                    tokens = tokens,
                    positions = recordedPositions.positions,
                )
            } catch (error: SelectorSyntaxException) {
                SelectorParseResult.Failure(error, tokens, recorder.freezePositions())
            }
        }

        /** Tolerant lexical scanning for editors and syntax highlighters. */
        public fun tokenize(source: String): Array<out SelectorToken> =
            SelectorTokenizer.tokenize(source)
    }
}
