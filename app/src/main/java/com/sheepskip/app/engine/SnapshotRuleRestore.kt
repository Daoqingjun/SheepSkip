package com.sheepskip.app.engine

import com.sheepskip.app.ai.AiSnapshotAdapter
import com.sheepskip.app.ai.int
import com.sheepskip.app.data.LearnCandidate
import kotlinx.serialization.json.*

/** Rebuild editor state from the authoritative local rule, never a second saved rule copy. */
internal object SnapshotRuleRestore {
    data class Saved(val rule: Rule, val targetId: Int, val markerId: Int?, val candidate: LearnCandidate)

    fun linked(rule: Rule, appId: String, savedAt: Long, origin: String? = null): Boolean {
        if (rule.pkg != appId || rule.source != RuleSource.LEARNED || rule.groupName.startsWith("多步录制-")) return false
        val base = "learned:$appId:snapshot:$savedAt"
        fun matches(value: String) = if (origin != null) value == origin else
            value == base || value == "$base:underlay" ||
                value.startsWith("$base:window:") && value.substringAfter(":window:").toIntOrNull() != null
        if (matches(GkdRuleDocument.snapshotOrigin(rule))) return true
        val metadata = rule.nativeRuleJson?.let { runCatching { GkdRuleDocument.parse(it) }.getOrNull() }
            ?.get("_sheepskip") as? JsonObject
        return (metadata?.get("snapshotOrigins") as? JsonArray).orEmpty().any {
            (it as? JsonPrimitive)?.contentOrNull?.let(::matches) == true
        }
    }

    fun restore(frame: LearningSnapshot, rules: List<Rule>, background: Boolean): List<Saved> {
        val suffix = frame.selectedWindow?.let { ":window:$it" } ?: if (background) ":underlay" else ""
        val origin = "learned:${frame.tree.appId}:snapshot:${frame.savedAt}$suffix"
        return rules.filter { linked(it, frame.tree.appId, frame.savedAt, origin) }
            .distinctBy { it.id }.asReversed().sortedByDescending(GkdRuleDocument::snapshotRank).mapNotNull { rule ->
                runCatching {
                    fun targets(expression: String): Set<Int> {
                        val selector = requireNotNull(SelectorCache.compile(expression))
                        val adapter = AiSnapshotAdapter(frame.tree)
                        val ids = frame.tree.nodes.mapNotNull { selector.match(it, adapter)?.id }.toSet()
                        require(!adapter.incomplete)
                        return ids
                    }
                    val targetId = targets(requireNotNull(rule.matchSelector)).single()
                    frame.verify(targetId, rule)
                    val target = frame.tree.nodes.single { it.id == targetId }
                    fun value(key: String) = (target.attr[key] as? JsonPrimitive)?.contentOrNull
                    val marker = rule.contextSelectors.singleOrNull()?.let { targets(it).singleOrNull() }
                        ?.takeUnless { it == targetId }
                    // The existing native rule supplies the editable fields. This detached
                    // candidate only carries the selected node's identity to the save callback.
                    val candidate = LearnCandidate(rule.pkg, rule.appName, frame.tree.activityId,
                        value("text"), value("id"), value("vid"), value("desc"), value("name"),
                        intArrayOf(target.attr.int("left"), target.attr.int("top"),
                            target.attr.int("right"), target.attr.int("bottom")),
                        null, target.attr.int("index"), frame.savedAt, skipType = rule.skipType,
                        actionKind = rule.actionKind, step = 1, batch = frame.savedAt)
                    Saved(rule, targetId, marker, candidate)
                }.getOrNull()
            }
    }
}
