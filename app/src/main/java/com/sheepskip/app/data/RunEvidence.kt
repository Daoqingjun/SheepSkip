package com.sheepskip.app.data

import kotlinx.serialization.Serializable

/** Detached scalars only; never retains AccessibilityNodeInfo or calls a platform getter. */
@Serializable
internal data class RunEvidenceEntry(
    val timeMs: Long,
    val elapsedMs: Long,
    val pkg: String,
    val windowId: Int,
    val node: Int,
    val kind: String,
    val attribute: String,
    val value: String?,
    val rule: String? = null,
    val source: String = "unknown",
)

internal object RunEvidence {
    private val lock = Any()
    @Volatile internal var clock: () -> Long = { System.nanoTime() / 1_000_000 }
    fun useElapsedClock() { clock = ::logElapsedMs }
    private val ring = RollingLogBuffer<RunEvidenceEntry>(8_000, 2 * 1024 * 1024, { clock() })
    private val recent = LinkedHashMap<String, Pair<Long, String?>>()
    @Volatile private var enabled = true
    private var suppressed = 0L
    private var truncated = 0L

    fun setEnabled(value: Boolean) = synchronized(lock) {
        enabled = value
        if (!value) { ring.clear(); recent.clear(); suppressed = 0; truncated = 0 }
    }

    fun record(pkg: String, windowId: Int, node: Int, kind: String, attribute: String,
        value: Any?, rule: String? = null, source: String = "unknown", sensitive: Boolean = false) {
        if (!enabled || pkg.isBlank() || sensitive) return
        if (value != null && value !is CharSequence && value !is Number && value !is Boolean) return
        val text = when (value) {
            is CharSequence -> value.take(512).toString()
            else -> value?.toString()
        }
        val wasTruncated = value is CharSequence && value.length > 512
        val now = clock()
        synchronized(lock) {
            if (!enabled) return
            val key = "$pkg:$windowId:$node:$kind:$attribute:$rule"
            val previous = recent[key]
            if (kind == "attribute" && previous != null && previous.second == text && now - previous.first < 1_000) {
                suppressed++; return
            }
            // A typical article exposes more than 256 distinct attributes per pass.
            // Keep one bounded page-sized set without extending the 1s suppression window.
            if (recent.size >= 512 && key !in recent) recent.remove(recent.keys.first())
            recent[key] = now to text
            if (wasTruncated) truncated++
            val entry = RunEvidenceEntry(System.currentTimeMillis(), now, pkg.take(256), windowId, node,
                kind, attribute.take(64), text, rule?.take(256), source)
            ring.add(entry, 256 + (pkg.length + attribute.length + (text?.length ?: 0) + (rule?.length ?: 0)) * 2)
        }
    }

    data class Snapshot(val entries: List<RunEvidenceEntry>, val dropped: Long, val suppressed: Long,
        val truncated: Long, val ageMs: Long)
    fun snapshot() = synchronized(lock) { Snapshot(ring.values(), ring.dropped, suppressed, truncated, ring.ageMs()) }
}
