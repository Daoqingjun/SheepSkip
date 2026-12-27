package li.gkd.app.matching.diagnostics

import java.util.IdentityHashMap
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import li.gkd.app.matching.query.matchRuleSelectorsUsing
import li.gkd.app.rule.ResolvedRule
import li.gkd.selector.Selector
import li.gkd.selector.SelectorEvaluation
import li.gkd.selector.SelectorEvaluationKind
import li.gkd.selector.SelectorObserver

fun <N : Any> matchRuleSelectorsExplained(
    rule: ResolvedRule,
    node: N,
    root: () -> N?,
    query: (N, Selector) -> N?,
    observer: RuleSelectorDiagnostics<N>,
    rootExclusions: Boolean = false,
    exclusionQuery: (N, Selector) -> N? = query,
    batchTextExclusions: Boolean = false,
    selectorOverride: li.gkd.app.matching.query.RuleSelectorOverride? = null,
    exclusionCandidateQuery: ((N, Selector) -> N?)? = null,
): N? =
    matchRuleSelectorsUsing(
        rule.matchRoot,
        rule.anyMatches,
        selectorOverride?.matches ?: rule.matches,
        li.gkd.app.matching.query.textExclusionQueries(rule.excludeMatches, batchTextExclusions && !rootExclusions && !rule.matchOptions.fastQuery),
        li.gkd.app.matching.query.textExclusionQueries(rule.excludeAllMatches, batchTextExclusions && !rootExclusions && !rule.matchOptions.fastQuery),
        node,
        root,
        { target, selector, group, index ->
            observer.begin(selector, "$group[$index]")
            var completed = false
            try {
                val result =
                    if (group == "excludeMatchesCandidates" || group == "excludeAllMatchesCandidates")
                        exclusionCandidateQuery?.invoke(target, selector)
                    else if ((rootExclusions || (batchTextExclusions && !rule.matchOptions.fastQuery)) &&
                        (group == "excludeMatches" || group == "excludeAllMatches"))
                        exclusionQuery(target, selector)
                    else query(target, selector)
                result.also { completed = true }
            } finally {
                if (!completed) observer.interrupted()
            }
        },
        observer::outcome,
        if (rootExclusions) root else null,
        precheckExclusions = rootExclusions && !rule.matchOptions.fastQuery && exclusionCandidateQuery != null,
    )

@Serializable
data class MatchObservedValue(val type: String, val value: String?, val truncated: Boolean = false)

@Serializable
data class MatchConditionTrace(
    val selectorPart: String,
    val selector: String,
    val node: Int,
    val unit: Int?,
    val property: Int?,
    @Serializable(with = SelectorEvaluationKindSerializer::class) val kind: SelectorEvaluationKind,
    val expression: String,
    val matched: Boolean?,
    val operator: String?,
    val left: MatchObservedValue?,
    val right: MatchObservedValue?,
)

/** One bounded, detailed rule evaluation. No wrapper nodes and no attribute reads for labels. */
class RuleSelectorDiagnostics<N : Any>(
    private val diagnostics: MatchDiagnostics,
    private val sessionId: String,
    private val runId: Long,
    private val rule: String,
    private val captureConditions: Boolean = true,
    private val redactNode: (N) -> Boolean = { false },
) : SelectorObserver<N> {
    private var remaining = 200
    private var selector = ""
    private var selectorPart: String? = null
    private val nodes = IdentityHashMap<N, Int>()

    override val enabled: Boolean
        get() =
            captureConditions &&
                remaining > 0 &&
                diagnostics.enabled &&
                diagnostics.state.value?.id == sessionId

    fun begin(selector: Selector, part: String) {
        selectorPart = part
        if (enabled) this.selector = selector.toString().take(2048)
    }

    override fun record(event: SelectorEvaluation<N>) {
        if (!enabled) return
        val node = nodes.getOrPut(event.node) { nodes.size + 1 }
        if (redactNode(event.node)) {
            remaining--
            diagnostics.record(runId, MatchStage.Selector, "sensitive_node_values_omitted", rule, sessionId = sessionId)
            return
        }
        val values =
            event.kind == SelectorEvaluationKind.Comparison ||
                event.kind == SelectorEvaluationKind.Name
        emit(
            MatchConditionTrace(
                checkNotNull(selectorPart),
                selector,
                node,
                event.unit,
                event.property,
                event.kind,
                event.expression.take(2048),
                event.matched,
                event.operator,
                if (values) observed(event.left) else null,
                if (values) observed(event.right) else null,
            ),
        )
        remaining--
        if (remaining == 0)
            emit(
                MatchConditionTrace(
                    checkNotNull(selectorPart),
                    selector,
                    node,
                    null,
                    null,
                    SelectorEvaluationKind.LimitReached,
                    "200 conditions; remaining evaluation is not explained",
                    null,
                    null,
                    null,
                    null,
                ),
            )
    }

    fun outcome(reason: String) {
        selectorPart = null
        if (!diagnostics.enabled || diagnostics.state.value?.id != sessionId) return
        diagnostics.record(runId, MatchStage.Selector, reason, rule, sessionId = sessionId)
    }

    fun interrupted() {
        selectorPart?.let { outcome("$it:incomplete") }
    }

    private fun emit(detail: MatchConditionTrace) {
        diagnostics.record(
            runId,
            MatchStage.Selector,
            detail.kind.key,
            rule,
            condition = detail,
            sessionId = sessionId,
        )
    }

    private fun observed(value: Any?): MatchObservedValue =
        when (value) {
            null -> MatchObservedValue("null", null)
            is CharSequence ->
                MatchObservedValue("string", value.take(256).toString(), value.length > 256)
            is Boolean -> MatchObservedValue("boolean", value.toString())
            is Number -> MatchObservedValue("number", value.toString())
            else -> MatchObservedValue("reference", null) // Never call arbitrary node.toString().
        }
}

private object SelectorEvaluationKindSerializer : KSerializer<SelectorEvaluationKind> {
    override val descriptor =
        PrimitiveSerialDescriptor("SelectorEvaluationKind", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: SelectorEvaluationKind) =
        encoder.encodeString(value.key)

    override fun deserialize(decoder: Decoder): SelectorEvaluationKind {
        val key = decoder.decodeString()
        return SelectorEvaluationKind.entries.firstOrNull { it.key == key }
            ?: throw SerializationException("Unknown selector evaluation kind: $key")
    }
}
