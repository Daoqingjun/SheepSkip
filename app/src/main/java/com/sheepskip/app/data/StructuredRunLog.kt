package com.sheepskip.app.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/** 只数现有调用点，不开新任务；submitted 历史字段不保证底层 Binder 已开始。 */
internal enum class DiagnosticWork(val key: String) {
    DEFER_QUEUED("deferQueued"), SCAN_QUEUED("scanQueued"), SCAN_STARTED("scanStarted"),
    ROOT_SUBMITTED("rootSubmitted"), SNAPSHOT_SUBMITTED("snapshotSubmitted"),
    LIVE_QUERY_SUBMITTED("liveQuerySubmitted"), INDEX_QUERY_SUBMITTED("indexQuerySubmitted"),
}

/** Fixed counters, not dynamic page/package keys. Root attempts are not physical Binder submissions. */
internal enum class NativeCacheReason(val key: String) {
    QUERY_STARTED("query_started"), QUERY_EVENT_STARTED("query_event_started"),
    CLEAR_OLD_APP("clear_old_app"), CLEAR_LOCAL_SOURCE("clear_local_source"),
    CLEAR_ROOT_SOURCE("clear_root_source"), CLEAR_EVENT_WITHOUT_SOURCE("clear_event_without_source"),
    CLEAR_NONE("clear_none"),
    ROOT_CALL("root_call"), ROOT_GUARD_REJECTED("root_guard_rejected"), ROOT_COALESCED("root_coalesced"),
    ROOT_STARTED("root_started"), ROOT_EVENT_STARTED("root_event_started"),
    ROOT_ACCEPTED("root_accepted"), ROOT_REJECTED("root_rejected"), ROOT_UNAVAILABLE("root_unavailable"),
    ROOT_PACKAGE_MISSING("root_package_missing"), ROOT_BLOCKED_ACCEPTED("root_blocked_accepted"),
    ROOT_BLOCKED_REJECTED("root_blocked_rejected"), ROOT_READ_UNAVAILABLE("root_read_unavailable"),
    ROOT_CANCELLED("root_cancelled"), ROOT_FAILED("root_failed"),
    ROOT_CACHE_MISSING("root_cache_missing"), ROOT_CACHE_PAGE("root_cache_page"),
    ROOT_CACHE_QUERY_PAGE("root_cache_query_page"), ROOT_CACHE_EXPIRED("root_cache_expired"),
    ROOT_CACHE_WINDOW("root_cache_window"), ROOT_CACHE_HIT("root_cache_hit"),
    INLINE_BLOCKED("inline_blocked"), INLINE_STARTED("inline_started"),
    INLINE_ACCEPTED("inline_accepted"), INLINE_REJECTED("inline_rejected"),
    INLINE_UNAVAILABLE("inline_unavailable"), INLINE_READ_UNAVAILABLE("inline_read_unavailable"),
}

/** 纯内存状态；调用方用同一把锁保护写入、开关和快照。 */
internal class StructuredRunLog(
    private val timeMs: () -> Long = System::currentTimeMillis,
    private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000 },
    initialRunId: String = UUID.randomUUID().toString(),
) {
    companion object {
        const val SCHEMA_VERSION = 1
        const val EVENT_CAPACITY = 1024
        const val DIAGNOSTIC_CAPACITY = 2048
        const val SAMPLE_KEY_CAPACITY = 256
        private const val MAX_STRING_LENGTH = 256
        private const val MAX_SAMPLE_KEY_LENGTH = 256
        private val stagePattern = Regex("[A-Za-z][A-Za-z0-9_.:-]{0,63}")
        private val runIdPattern = Regex("[A-Za-z0-9_-]{1,64}")

        // 只接受明确列出的标量。reason/result 等必须传程序定义的代码，不能传界面文字。
        private val stringFields = setOf(
            "pkg", "packageName", "className", "activity", "activityClass", "eventClass",
            "processName", "source", "reason", "action", "result", "route", "method",
            "strategy", "type", "skipType", "engine", "mode", "status", "state",
            "errorCode", "exceptionClass", "versionName", "foregroundPkg", "entryGate",
        )
        private val numberFields = setOf(
            "eventType", "windowId", "freshWindowId", "displayId", "rotation", "taskId", "engineRunId", "eventId", "pid", "uid", "ruleIndex",
            "groupId", "groupKey", "ruleKey", "ruleVersion", "versionCode", "revision",
            "count", "total", "size", "index", "depth", "nodeCount", "candidateCount",
            "matchedCount", "ruleCount", "attempt", "retry", "durationMs", "costMs",
            "elapsedMs", "delayMs", "queueDelayMs", "windowCostMs", "rootCostMs",
            "snapshotCostMs", "postWindowCostMs", "finalRootCostMs", "intervalMs",
            "timeoutMs", "remainingMs", "sinceMs", "focusProtocol", "pageToken",
            "childBefore", "parentBefore", "indexBefore", "childAfter", "parentAfter", "indexAfter",
            "reads", "siblingHints", "childWaitUs", "hits",
            "x", "y", "left", "top", "right", "bottom", "width", "height", "visibleArea", "fullArea",
        )
        private val booleanFields = setOf(
            "enabled", "allowed", "matched", "success", "handled", "consumed", "valid",
            "visible", "clickable", "checked", "checkable", "selected", "fallback",
            "cached", "loaded", "cancelled", "timedOut", "native", "foreground", "menuFound", "current",
            "posted", "liveUpdateApi", "xiaomiSystem", "supportsIsland", "canShowFocus",
            "focusTemplate", "islandTemplate", "byEvent", "hasSource", "rebuilt",
        )
        private val scalarFields = setOf("ruleId")

        private fun safeFields(fields: Array<out Pair<String, Any?>>): JsonObject = buildJsonObject {
            for ((name, value) in fields) {
                if (name !in stringFields && name !in numberFields &&
                    name !in booleanFields && name !in scalarFields
                ) continue
                val primitive: JsonElement = when {
                    value == null -> JsonNull
                    value is String && (name in stringFields || name in scalarFields) ->
                        JsonPrimitive(value.take(MAX_STRING_LENGTH))
                    value is Boolean && name in booleanFields -> JsonPrimitive(value)
                    (name in numberFields || name in scalarFields) &&
                        (value is Byte || value is Short || value is Int || value is Long) ->
                        JsonPrimitive(value as Number)
                    (name in numberFields || name in scalarFields) &&
                        value is Float && value.isFinite() -> JsonPrimitive(value)
                    (name in numberFields || name in scalarFields) &&
                        value is Double && value.isFinite() -> JsonPrimitive(value)
                    else -> continue
                }
                put(name, primitive)
            }
        }

        private fun names(values: Collection<String>) = JsonArray(values.map { JsonPrimitive(it) })

        private fun schema() = buildJsonObject {
            put("version", SCHEMA_VERSION)
            put("recordFields", names(listOf(
                "schemaVersion", "runId", "seq", "timeMs", "elapsedMs", "stage", "fields",
            )))
            put("stringFields", names(stringFields))
            put("numberFields", names(numberFields))
            put("booleanFields", names(booleanFields))
            put("stringOrNumberFields", names(scalarFields))
            put("nullableFields", true)
            put("stagePattern", stagePattern.pattern)
            put("maxStringLength", MAX_STRING_LENGTH)
            put("seqScope", "process")
            put("elapsedMsClock", "monotonicSinceLoggerCreation")
            put("unknownFields", "rejected")
        }
    }

    private inner class Buffer(val capacity: Int) {
        private val ring = RollingLogBuffer<String>(capacity, 2_097_152, monotonicMs)
        fun add(record: String) = ring.add(record, record.length * 2 + 96)
        fun clear() = ring.clear()
        fun snapshot() = StreamSnapshot(ring.values(), ring.dropped, capacity, ring.ageMs(), ring.bytes)
    }

    internal data class StreamSnapshot(val records: List<String>, val dropped: Long, val capacity: Int, val ageMs: Long = 0, val estimatedBytes: Int = 0) {
        fun jsonl(): String = if (records.isEmpty()) "" else records.joinToString("\n", postfix = "\n")
        fun metadata() = buildJsonObject {
            put("capacity", capacity)
            put("windowMs", 300_000)
            put("retainedAgeMs", ageMs)
            put("byteBudget", 2_097_152)
            put("estimatedBytes", estimatedBytes)
            put("retained", records.size)
            put("dropped", dropped)
        }
    }

    internal data class Snapshot(
        val runId: String,
        val enabled: Boolean,
        val lastSeq: Long,
        val events: StreamSnapshot,
        val diagnostics: StreamSnapshot,
        val sampleKeyCount: Int,
        val sampledOut: Long,
        val sampleKeysEvicted: Long,
        val workCounts: LongArray,
        val rejectionPkg: String?,
        val repeatedRejections: Long,
        val untrackedRejections: Long,
        val nativeCacheCounts: LongArray,
        val nativeCacheStartedAt: Long?,
        val nativeCacheIntervalMs: Long,
    ) {
        fun metadata(textRetained: Int, textDropped: Long, textCapacity: Int): String = buildJsonObject {
            put("schemaVersion", SCHEMA_VERSION)
            put("schema", schema())
            put("runId", runId)
            put("enabled", enabled)
            put("lastSeq", lastSeq)
            put("streams", buildJsonObject {
                put("运行日志.txt", buildJsonObject {
                    put("runId", runId)
                    put("capacity", textCapacity)
                    put("retained", textRetained)
                    put("dropped", textDropped)
                })
                put("关键事件.jsonl", JsonObject(events.metadata() + ("runId" to JsonPrimitive(runId))))
                put("匹配诊断.jsonl", JsonObject(diagnostics.metadata() + ("runId" to JsonPrimitive(runId))))
            })
            put("sampling", buildJsonObject {
                put("keyCapacity", SAMPLE_KEY_CAPACITY)
                put("retainedKeys", sampleKeyCount)
                put("sampledOut", sampledOut)
                put("evictedKeys", sampleKeysEvicted)
            })
            put("workCounts", buildJsonObject {
                for (work in DiagnosticWork.entries) put(work.key, workCounts[work.ordinal])
            })
            put("nativeCacheCounts", buildJsonObject {
                put("scope", "current_process_effective_log_enabled_interval")
                put("startedAt", nativeCacheStartedAt?.let(::JsonPrimitive) ?: JsonNull)
                put("intervalMs", nativeCacheIntervalMs)
                put("sampleIntervalMs", 2_000)
                put("counts", buildJsonObject {
                    for (reason in NativeCacheReason.entries) put(reason.key, nativeCacheCounts[reason.ordinal])
                })
            })
            put("openRejectionSummary", buildJsonObject {
                put("pkg", rejectionPkg)
                put("repeated", repeatedRejections)
                put("untracked", untrackedRejections)
            })
        }.toString()
    }

    var runId: String = initialRunId
        private set
    private val startedElapsedMs = monotonicMs()
    private var enabled = true
    private var seq = 0L
    private val events = Buffer(EVENT_CAPACITY)
    private val diagnostics = Buffer(DIAGNOSTIC_CAPACITY)
    private val samples = LinkedHashMap<String, Long>()
    private var sampledOut = 0L
    private var sampleKeysEvicted = 0L
    private val workCounts = LongArray(DiagnosticWork.entries.size)
    private val nativeCacheCounts = LongArray(NativeCacheReason.entries.size)
    private var nativeCacheStartedAt: Long? = timeMs()
    private var nativeCacheStartedElapsed = monotonicMs()
    private var rejectionSession = 0L
    private var rejectionPkg: String? = null
    private val rejectionReasons = HashMap<String, Int>()
    private var repeatedRejections = 0L
    private var untrackedRejections = 0L

    init {
        require(runIdPattern.matches(initialRunId))
    }

    /** 各进程在首条结构化日志之前绑定启动方传来的同一个运行 ID。 */
    fun bindRunId(value: String): Boolean {
        if (!runIdPattern.matches(value)) return false
        if (value == runId) return true
        if (seq != 0L) return false
        runId = value
        return true
    }

    fun setEnabled(value: Boolean) {
        if (value && !enabled) {
            nativeCacheStartedAt = timeMs()
            nativeCacheStartedElapsed = monotonicMs()
        }
        enabled = value
        if (!value) {
            events.clear()
            diagnostics.clear()
            samples.clear()
            sampledOut = 0
            sampleKeysEvicted = 0
            workCounts.fill(0)
            nativeCacheCounts.fill(0)
            nativeCacheStartedAt = null
            rejectionReasons.clear()
            rejectionPkg = null
            repeatedRejections = 0
            untrackedRejections = 0
        }
    }

    fun countWork(work: DiagnosticWork) {
        if (enabled) workCounts[work.ordinal]++
    }

    /** Count every observation; only its scalar context is sampled. Never key by page/package/task. */
    fun nativeCache(reason: NativeCacheReason, fields: Array<out Pair<String, Any?>>) {
        if (!enabled) return
        if (nativeCacheCounts[reason.ordinal] != Long.MAX_VALUE) nativeCacheCounts[reason.ordinal]++
        sampleEvent("native-cache:${reason.key}", 2_000, "native.cache",
            arrayOf(*fields, "reason" to reason.key))
    }

    fun endRejectionSession() {
        if (enabled && (repeatedRejections > 0 || untrackedRejections > 0)) {
            diagnostics.add(record("rule.rejection_summary", safeFields(arrayOf(
                "pkg" to rejectionPkg, "count" to repeatedRejections,
                "total" to (repeatedRejections + untrackedRejections),
            ))))
        }
        rejectionPkg = null
        repeatedRejections = 0
        untrackedRejections = 0
        rejectionReasons.clear()
    }

    /** 每个会话记录规则/拒因首条，后续只累加，不占用其他阶段的采样键。 */
    fun ruleRejected(pkg: String, session: Long, ruleId: String, code: Int, reason: String,
        activity: String?, native: Boolean, count: Int, total: Int?, remainingMs: Long) {
        if (!enabled) return
        if (rejectionPkg != pkg || rejectionSession != session) {
            endRejectionSession()
            rejectionPkg = pkg
            rejectionSession = session
        }
        val previous = rejectionReasons[ruleId]
        val bit = 1 shl code // RuleEngine 的拒绝原因编号均小于 32。
        if (((previous ?: 0) and bit) != 0) {
            repeatedRejections++
            return
        }
        if (previous == null && rejectionReasons.size >= SAMPLE_KEY_CAPACITY) {
            if (code == 1) {
                sampleEvent("invalid:$pkg:$ruleId", 5_000L, "rule.rejected", arrayOf(
                    "pkg" to pkg, "ruleId" to ruleId, "reason" to reason, "activity" to activity,
                ))
            } else untrackedRejections++
            return
        }
        rejectionReasons[ruleId] = (previous ?: 0) or bit
        diagnostics.add(record("rule.rejected", safeFields(arrayOf(
            "pkg" to pkg, "ruleId" to ruleId, "reason" to reason, "activity" to activity,
            "native" to native, "count" to count, "total" to total, "remainingMs" to remainingMs,
        ))))
    }

    fun event(stage: String, fields: Array<out Pair<String, Any?>>) {
        if (!enabled || !stagePattern.matches(stage)) return
        events.add(record(stage, safeFields(fields)))
    }

    /** 同键按单调时间采样；需要立即记录的 reason/ruleId 等变化应包含在 key 中。key 不导出。 */
    fun sampleEvent(key: String, intervalMs: Long, stage: String, fields: Array<out Pair<String, Any?>>) {
        if (!enabled || !stagePattern.matches(stage) || key.isEmpty() ||
            key.length > MAX_SAMPLE_KEY_LENGTH || intervalMs < 0
        ) return
        val now = monotonicMs()
        val previous = samples[key]
        if (previous != null && now - previous < intervalMs) {
            sampledOut++
            return
        }
        if (previous == null && samples.size == SAMPLE_KEY_CAPACITY) {
            samples.remove(samples.keys.first())
            sampleKeysEvicted++
        }
        samples[key] = now
        diagnostics.add(record(stage, safeFields(fields)))
    }

    private fun record(stage: String, fields: JsonObject): String = buildJsonObject {
        put("schemaVersion", SCHEMA_VERSION)
        put("runId", runId)
        put("seq", ++seq)
        put("timeMs", timeMs())
        put("elapsedMs", (monotonicMs() - startedElapsedMs).coerceAtLeast(0))
        put("stage", stage)
        put("fields", fields)
    }.toString()

    fun snapshot() = Snapshot(
        runId, enabled, seq, events.snapshot(), diagnostics.snapshot(),
        samples.size, sampledOut, sampleKeysEvicted, workCounts.copyOf(), rejectionPkg,
        repeatedRejections, untrackedRejections, nativeCacheCounts.copyOf(), nativeCacheStartedAt,
        if (enabled) (monotonicMs() - nativeCacheStartedElapsed).coerceAtLeast(0) else 0,
    )
}
