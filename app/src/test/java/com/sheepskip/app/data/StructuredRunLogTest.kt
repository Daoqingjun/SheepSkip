package com.sheepskip.app.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.*
import org.junit.Test

class StructuredRunLogTest {
    private class Clock {
        var wall = 100_000L
        var monotonic = 1_000L
        fun log(runId: String = "test-run") = StructuredRunLog({ wall }, { monotonic }, runId)
    }

    @Test fun nativeCacheEvidenceHasExportableFixedCountersAndNoExtraNodeReads() {
        val source = java.io.File("src/main/java/com/sheepskip/app/data/StructuredRunLog.kt").readText()
        assertTrue(source.contains("enum class NativeCacheReason"))
        assertTrue(source.contains("put(\"nativeCacheCounts\""))
        val host = java.io.File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        assertTrue(host.contains("onCleared = cacheObserver"))
        assertTrue(host.contains("NativeCacheReason.ROOT_CACHE_EXPIRED"))
        assertTrue(host.contains("NativeCacheReason.ROOT_EVENT_STARTED"))
        val context = java.io.File("src/main/java/li/gkd/app/matching/query/A11yQueryContext.kt").readText()
        assertTrue(context.contains("onCleared: ((NodeCacheClearObservation) -> Unit)? = null"))
    }

    @Test fun articleVetoAndLocalReuseCountersSurviveExportWithoutNodeText() {
        val log = Clock().log()
        log.event("native.cache", arrayOf("reason" to "article_veto_reads", "engineRunId" to 233L,
            "reads" to 98, "siblingHints" to 6, "childWaitUs" to 150123L,
            "menuFound" to false, "text" to "private"))
        log.sampleEvent("article_local_reuse", 2000L, "native.cache", arrayOf(
            "reason" to "article_local_reuse", "hits" to 70, "current" to true))
        val snapshot = log.snapshot()
        val veto = Json.parseToJsonElement(snapshot.events.records.single()).jsonObject.getValue("fields").jsonObject
        assertEquals(98L, veto.getValue("reads").jsonPrimitive.long)
        assertEquals(6L, veto.getValue("siblingHints").jsonPrimitive.long)
        assertEquals(150123L, veto.getValue("childWaitUs").jsonPrimitive.long)
        assertEquals("false", veto.getValue("menuFound").toString())
        assertFalse(veto.containsKey("text"))
        val local = Json.parseToJsonElement(snapshot.diagnostics.records.single()).jsonObject.getValue("fields").jsonObject
        assertEquals(70L, local.getValue("hits").jsonPrimitive.long)
        assertEquals("true", local.getValue("current").toString())
    }

    @Test fun cacheCountsRemainExactWhenSamplesAreSuppressedAndKeysAreFixed() {
        val clock = Clock()
        val log = clock.log()
        repeat(10_000) { log.nativeCache(NativeCacheReason.CLEAR_EVENT_WITHOUT_SOURCE,
            arrayOf("taskId" to it, "pageToken" to it)) }
        log.nativeCache(NativeCacheReason.CLEAR_ROOT_SOURCE, emptyArray())
        var snapshot = log.snapshot()
        assertEquals(10_000L, snapshot.nativeCacheCounts[NativeCacheReason.CLEAR_EVENT_WITHOUT_SOURCE.ordinal])
        assertEquals(1L, snapshot.nativeCacheCounts[NativeCacheReason.CLEAR_ROOT_SOURCE.ordinal])
        assertEquals(2, snapshot.sampleKeyCount)
        assertEquals(2, snapshot.diagnostics.records.size)
        assertEquals(9_999L, snapshot.sampledOut)
        clock.monotonic += 2_000
        log.nativeCache(NativeCacheReason.CLEAR_EVENT_WITHOUT_SOURCE, emptyArray())
        snapshot = log.snapshot()
        assertEquals(10_001L, snapshot.nativeCacheCounts[NativeCacheReason.CLEAR_EVENT_WITHOUT_SOURCE.ordinal])
        assertEquals(3, snapshot.diagnostics.records.size)
        assertEquals(2, snapshot.sampleKeyCount)
    }

    @Test fun cacheIntervalIsNotTheFiveMinuteStreamAndFreezeStaysStable() {
        val clock = Clock()
        val log = clock.log()
        log.nativeCache(NativeCacheReason.CLEAR_LOCAL_SOURCE, emptyArray())
        clock.monotonic += 400_000
        clock.wall -= 10_000
        log.setEnabled(true) // Effective true->true must not reset cumulative evidence.
        val frozen = log.snapshot()
        assertTrue(frozen.diagnostics.records.isEmpty())
        val meta = Json.parseToJsonElement(frozen.metadata(0, 0, 3_000)).jsonObject
            .getValue("nativeCacheCounts").jsonObject
        assertEquals("current_process_effective_log_enabled_interval", meta.getValue("scope").jsonPrimitive.content)
        assertEquals(100_000L, meta.getValue("startedAt").jsonPrimitive.long)
        assertEquals(400_000L, meta.getValue("intervalMs").jsonPrimitive.long)
        assertEquals(1L, meta.getValue("counts").jsonObject.getValue("clear_local_source").jsonPrimitive.long)
        log.nativeCache(NativeCacheReason.CLEAR_LOCAL_SOURCE, emptyArray())
        log.setEnabled(false)
        log.nativeCache(NativeCacheReason.CLEAR_LOCAL_SOURCE, emptyArray())
        assertTrue(log.snapshot().nativeCacheCounts.all { it == 0L })
        assertNull(log.snapshot().nativeCacheStartedAt)
        assertEquals(1L, frozen.nativeCacheCounts[NativeCacheReason.CLEAR_LOCAL_SOURCE.ordinal])
        clock.wall = 200_000
        log.setEnabled(true)
        log.nativeCache(NativeCacheReason.CLEAR_NONE, emptyArray())
        assertEquals(200_000L, log.snapshot().nativeCacheStartedAt)
        assertEquals(0L, log.snapshot().nativeCacheIntervalMs)
        assertEquals(1L, log.snapshot().nativeCacheCounts.sum())
    }

    @Test fun cacheSamplesOnlyExportScalarCountsWithoutPageContent() {
        val log = Clock().log()
        log.nativeCache(NativeCacheReason.CLEAR_ROOT_SOURCE, arrayOf(
            "taskId" to 4L, "pageToken" to 6, "byEvent" to true, "hasSource" to true,
            "childBefore" to 100, "parentBefore" to 90, "indexBefore" to 80,
            "childAfter" to 0, "parentAfter" to 0, "indexAfter" to 0, "rebuilt" to false,
            "text" to "private", "node" to object { override fun toString(): String = error("no node serialization") }))
        val fields = Json.parseToJsonElement(log.snapshot().diagnostics.records.single())
            .jsonObject.getValue("fields").jsonObject
        assertEquals(100L, fields.getValue("childBefore").jsonPrimitive.long)
        assertEquals(0L, fields.getValue("parentAfter").jsonPrimitive.long)
        assertEquals("clear_root_source", fields.getValue("reason").jsonPrimitive.content)
        assertEquals("true", fields.getValue("hasSource").jsonPrimitive.content)
        assertFalse(fields.containsKey("text") || fields.containsKey("node"))
    }

    @Test fun rootAndQueryCountsAreDistinctAndCounterStorageIsBounded() {
        val log = Clock().log()
        repeat(3) { log.nativeCache(NativeCacheReason.ROOT_CALL, emptyArray()) }
        log.nativeCache(NativeCacheReason.ROOT_COALESCED, emptyArray())
        log.nativeCache(NativeCacheReason.ROOT_STARTED, emptyArray())
        log.nativeCache(NativeCacheReason.ROOT_ACCEPTED, emptyArray())
        val before = log.snapshot()
        assertEquals(0L, before.nativeCacheCounts[NativeCacheReason.QUERY_STARTED.ordinal])
        log.nativeCache(NativeCacheReason.QUERY_STARTED, emptyArray())
        NativeCacheReason.entries.forEach { reason ->
            repeat(10) { log.nativeCache(reason, arrayOf("pageToken" to it)) }
        }
        val after = log.snapshot()
        assertEquals(NativeCacheReason.entries.size, after.nativeCacheCounts.size)
        assertEquals(NativeCacheReason.entries.size, after.sampleKeyCount)
        assertEquals(0L, before.nativeCacheCounts[NativeCacheReason.QUERY_STARTED.ordinal])
    }

    @Test fun cacheObservationKeepsOriginalShortCircuitAndDoesNotReadNodesForLogging() {
        val host = java.io.File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
        val root = host.substringAfter("private fun queryRootNode()").substringBefore("private fun request(")
        val ordered = listOf("root == null", "root.page !== input.page", "context.queryPage != null",
            "root.node.isExpired(1000)", "input.isCurrentWindow(root.node.windowId, root.node.packageName?.toString())")
        ordered.zipWithNext().forEach { (a, b) -> assertTrue(root.indexOf(a) in 0 until root.indexOf(b)) }
        assertEquals(1, Regex("root.node.isExpired").findAll(root).count())
        assertEquals(1, Regex("root.node.windowId").findAll(root).count())
        assertEquals(1, Regex("root.node.packageName").findAll(root).count())
        assertTrue(root.contains("queryRoot = root.takeIf"))
        val observer = host.substringAfter("val cacheObserver:").substringBefore("if (!context.clearOldAppNodeCache")
        listOf("readRoot(", "takeSource(", ".packageName", ".windowId", ".text", ".snapshot(")
            .forEach { assertFalse(observer.contains(it)) }
        assertTrue(observer.contains("if (!RunLog.isEnabled()) null"))
        val context = java.io.File("src/main/java/li/gkd/app/matching/query/A11yQueryContext.kt").readText()
        assertTrue(context.contains("val before = if (onCleared != null) cacheSizes() else null"))
        val clear = context.substringAfter("fun clearNodeCache(").substringBefore("private var lastAppChangeTime")
        assertTrue(clear.indexOf("} catch (_: Exception)") < clear.lastIndexOf("onCleared(NodeCacheClearObservation("))
        assertEquals(1, Regex("parentCache\\[eventNode\\]").findAll(clear).count())
    }

    @Test fun adAdmissionEvidenceKeepsAreasAndCodesButNotNodeText() {
        val log = Clock().log()
        log.sampleEvent("ad", 2000L, "native.action", arrayOf(
            "reason" to "ad_button_unproven", "status" to "bounds_transform", "depth" to 2,
            "visibleArea" to 300_000L, "fullArea" to 500_000L,
            "width" to 80L, "height" to 40L, "visible" to true, "text" to "private"))
        val fields = Json.parseToJsonElement(log.snapshot().diagnostics.records.single())
            .jsonObject.getValue("fields").jsonObject
        assertEquals(300_000L, fields.getValue("visibleArea").jsonPrimitive.long)
        assertEquals(500_000L, fields.getValue("fullArea").jsonPrimitive.long)
        assertEquals("bounds_transform", fields.getValue("status").jsonPrimitive.content)
        assertFalse(fields.containsKey("text"))
    }

    @Test fun actionCoordinatesAndInjectionMetadataSurviveExportWithoutExtraNodeReads() {
        val log = Clock().log()
        log.event("action.position", arrayOf("ruleId" to "learned:app.demo:1", "pkg" to "app.demo",
            "x" to 954.5f, "y" to 124f, "taskId" to 7L, "success" to true))
        log.event("input.privileged", arrayOf("action" to "tap", "x" to 954.5f, "y" to 124f,
            "durationMs" to 120L, "displayId" to 0, "success" to true))
        val records = log.snapshot().events.records.map { Json.parseToJsonElement(it).jsonObject.getValue("fields").jsonObject }
        assertEquals("954.5",records[0].getValue("x").jsonPrimitive.content)
        assertEquals(7L,records[0].getValue("taskId").jsonPrimitive.long)
        assertEquals(120L,records[1].getValue("durationMs").jsonPrimitive.long)
        assertEquals(0L,records[1].getValue("displayId").jsonPrimitive.long)
        val host = java.io.File("src/main/java/com/sheepskip/app/engine/GkdExecutionHost.kt").readText()
            .substringAfter("private fun observedRule(").substringBefore("private fun info(")
        assertTrue(host.contains("\"action.position\""))
        assertTrue(host.contains("result.position.first"))
        assertFalse(host.contains("getBoundsInScreen") || host.contains("readRoot("))
    }

    @Test fun recordingEntryGatesSurviveJsonlWithoutPageContent() {
        val gates = listOf("passed", "stale_instance", "signature_rejected", "automation_selected")
        val log = Clock().log()
        gates.forEach { log.event("recording.input_received", arrayOf("entryGate" to it,
            "reason" to "received", "eventType" to 1, "text" to "private", "node" to "private")) }
        val fields = log.snapshot().events.jsonl().trimEnd().lines().map {
            Json.parseToJsonElement(it).jsonObject.getValue("fields").jsonObject
        }
        assertEquals(gates, fields.map { it.getValue("entryGate").jsonPrimitive.content })
        fields.forEach { assertEquals(setOf("entryGate", "reason", "eventType"), it.keys) }
    }

    @Test fun snapshotStagesRoundTripWithoutContent() {
        val log = Clock().log()
        val stages = listOf("request", "page", "saved", "save_failure", "nodes_failure", "timeout",
            "service_interrupt", "display_failure", "image_request", "image_failure").map { "snapshot.$it" }
        stages.forEach { log.event(it, arrayOf("windowId" to 8, "route" to "controls", "reason" to "page_changed",
            "nodeCount" to 42, "durationMs" to 71L, "text" to "private")) }
        val records = log.snapshot().events.jsonl().trimEnd().lines().map { Json.parseToJsonElement(it).jsonObject }
        assertEquals(stages, records.map { it.getValue("stage").jsonPrimitive.content })
        records.forEach { assertEquals(setOf("windowId", "route", "reason", "nodeCount", "durationMs"), it.getValue("fields").jsonObject.keys) }
    }

    @Test fun schemaUsesTypedFieldsAndEscapesJsonlWithoutSplittingRecords() {
        val clock = Clock()
        val log = clock.log()
        val ruleId = "rule:\"a\"\\path\nline\r\t中文"
        clock.monotonic += 25
        log.event("action.result", arrayOf(
            "ruleId" to ruleId, "pkg" to "com.example.app", "className" to "com.example.Main",
            "count" to 3, "success" to true, "reason" to null,
        ))
        clock.wall = 99_000
        log.sampleEvent("candidate", 1_000, "match.candidate", arrayOf("count" to 4))
        val snapshot = log.snapshot()
        val jsonl = snapshot.events.jsonl()
        assertEquals(1, jsonl.count { it == '\n' })
        val record = Json.parseToJsonElement(jsonl.trimEnd()).jsonObject
        assertEquals(setOf("schemaVersion", "runId", "seq", "timeMs", "elapsedMs", "stage", "fields"), record.keys)
        assertEquals(1L, record.getValue("schemaVersion").jsonPrimitive.long)
        assertEquals("test-run", record.getValue("runId").jsonPrimitive.content)
        assertEquals(1L, record.getValue("seq").jsonPrimitive.long)
        assertEquals(100_000L, record.getValue("timeMs").jsonPrimitive.long)
        assertEquals(25L, record.getValue("elapsedMs").jsonPrimitive.long)
        assertEquals("action.result", record.getValue("stage").jsonPrimitive.content)
        val fields = record.getValue("fields").jsonObject
        assertEquals(ruleId, fields.getValue("ruleId").jsonPrimitive.content)
        assertFalse(fields.getValue("count").jsonPrimitive.isString)
        assertFalse(fields.getValue("success").jsonPrimitive.isString)
        assertEquals(JsonNull, fields["reason"])
        val diagnostic = Json.parseToJsonElement(snapshot.diagnostics.records.single()).jsonObject
        assertEquals(2L, diagnostic.getValue("seq").jsonPrimitive.long)
        assertEquals(25L, diagnostic.getValue("elapsedMs").jsonPrimitive.long)
    }

    @Test fun rejectsPrivateUnknownAndMistypedFieldsWithoutCallingToString() {
        val log = Clock().log()
        val forbidden = listOf(
            "text", "desc", "label", "selector", "target", "nodeText", "contentDescription",
            "Text", "TEXT", "targetId", "msg", "message", "url", "password", "unknown",
        )
        val objectValue = object {
            override fun toString(): String = error("不得序列化任意对象")
        }
        log.event("match", (forbidden.map { it to "不应保留的界面内容" } + listOf(
            "count" to "3", "enabled" to "true", "pkg" to objectValue,
            "reason" to objectValue, "ruleId" to objectValue,
            "durationMs" to Double.NaN, "costMs" to Double.POSITIVE_INFINITY,
            "width" to listOf(1, 2), "success" to true,
        )).toTypedArray())
        log.sampleEvent("private-fields", 0, "candidate", forbidden.map { it to 42 }.toTypedArray())
        val snapshot = log.snapshot()
        val fields = Json.parseToJsonElement(snapshot.events.records.single()).jsonObject.getValue("fields").jsonObject
        assertEquals(setOf("success"), fields.keys)
        assertTrue(Json.parseToJsonElement(snapshot.diagnostics.records.single()).jsonObject.getValue("fields").jsonObject.isEmpty())
        assertFalse(snapshot.events.jsonl().contains("不应保留"))
    }

    @Test fun verificationLatencyBreakdownAndWindowIdentitySurviveExport() {
        val log = Clock().log()
        val numbers = listOf("queueDelayMs", "windowCostMs", "rootCostMs", "snapshotCostMs",
            "postWindowCostMs", "finalRootCostMs", "freshWindowId")
        log.event("action.verify_read", (numbers.map { it to 12L } +
            listOf("foregroundPkg" to "com.example.app", "text" to "private")).toTypedArray())
        val fields = Json.parseToJsonElement(log.snapshot().events.records.single())
            .jsonObject.getValue("fields").jsonObject
        assertEquals((numbers + "foregroundPkg").toSet(), fields.keys)
        numbers.forEach { assertEquals(12L, fields.getValue(it).jsonPrimitive.long) }
        assertEquals("com.example.app", fields.getValue("foregroundPkg").jsonPrimitive.content)
    }

    @Test fun verificationRetryAndUnknownTerminalRemainDistinctWithoutClaimingSuccess() {
        val log = Clock().log()
        val reasons = listOf("no-owned-snapshot", "owned-root-unavailable", "window-changed-during-read")
        for (reason in reasons) {
            for ((attempt, result) in listOf(3 to "retry", 4 to "unknown_exhausted")) {
                log.event("action.verify", arrayOf(
                    "pkg" to "com.example.app", "ruleId" to "test-rule",
                    "reason" to reason, "result" to result, "attempt" to attempt,
                    "windowId" to 12, "durationMs" to 2_000L,
                ))
            }
        }
        val records = log.snapshot().events.records
        assertEquals(6, records.size)
        records.forEachIndexed { index, line ->
            val record = Json.parseToJsonElement(line).jsonObject
            assertEquals("action.verify", record.getValue("stage").jsonPrimitive.content)
            val fields = record.getValue("fields").jsonObject
            assertEquals(reasons[index / 2], fields.getValue("reason").jsonPrimitive.content)
            assertEquals(if (index % 2 == 0) "retry" else "unknown_exhausted",
                fields.getValue("result").jsonPrimitive.content)
            assertEquals(if (index % 2 == 0) 3L else 4L,
                fields.getValue("attempt").jsonPrimitive.long)
            assertFalse(fields.containsKey("success"))
            assertFalse(fields.containsKey("handled"))
        }
    }

    @Test fun boundedStreamsDropOldestIndependentlyAndKeepEarlierSnapshotStable() {
        val log = Clock().log()
        log.event("action", arrayOf("ruleId" to "first"))
        val before = log.snapshot()
        repeat(StructuredRunLog.DIAGNOSTIC_CAPACITY + 7) {
            log.sampleEvent("fq", 0, "fq", arrayOf("count" to it))
        }
        var snapshot = log.snapshot()
        assertEquals(1, snapshot.events.records.size)
        assertEquals(0L, snapshot.events.dropped)
        assertEquals(StructuredRunLog.DIAGNOSTIC_CAPACITY, snapshot.diagnostics.records.size)
        assertEquals(7L, snapshot.diagnostics.dropped)
        val firstDiagnostic = Json.parseToJsonElement(snapshot.diagnostics.records.first()).jsonObject
        assertEquals(7L, firstDiagnostic.getValue("fields").jsonObject.getValue("count").jsonPrimitive.long)
        repeat(StructuredRunLog.EVENT_CAPACITY + 2) { log.event("action", arrayOf("count" to it)) }
        snapshot = log.snapshot()
        assertEquals(StructuredRunLog.EVENT_CAPACITY, snapshot.events.records.size)
        assertEquals(3L, snapshot.events.dropped)
        assertEquals(7L, snapshot.diagnostics.dropped)
        assertEquals(1, before.events.records.size)
        assertTrue(before.diagnostics.records.isEmpty())
    }

    @Test fun samplingUsesMonotonicTimeAndDiscriminatingKeysForChangedContent() {
        val clock = Clock()
        val log = clock.log()
        log.sampleEvent("candidate:r1:miss", 100, "candidate", arrayOf("reason" to "miss"))
        clock.monotonic += 99
        clock.wall += 100_000
        log.sampleEvent("candidate:r1:miss", 100, "candidate", arrayOf("count" to 2))
        // 相同采样键不会因字段变化绕过间隔；重要变化由调用者显式区分 key。
        log.sampleEvent("candidate:r1:hit", 100, "candidate", arrayOf("reason" to "hit"))
        clock.monotonic++
        log.sampleEvent("candidate:r1:miss", 100, "candidate", emptyArray())
        val snapshot = log.snapshot()
        assertEquals(3, snapshot.diagnostics.records.size)
        assertEquals(1L, snapshot.sampledOut)
        assertEquals(2, snapshot.sampleKeyCount)
        assertEquals(3L, snapshot.lastSeq)
    }

    @Test fun samplingKeyStateIsBoundedAndEvictionAllowsAnOldKeyAgain() {
        val log = Clock().log()
        repeat(StructuredRunLog.SAMPLE_KEY_CAPACITY + 1) {
            log.sampleEvent("key:$it", 10_000, "candidate", emptyArray())
        }
        var snapshot = log.snapshot()
        assertEquals(StructuredRunLog.SAMPLE_KEY_CAPACITY, snapshot.sampleKeyCount)
        assertEquals(1L, snapshot.sampleKeysEvicted)
        log.sampleEvent("key:0", 10_000, "candidate", emptyArray())
        snapshot = log.snapshot()
        assertEquals(StructuredRunLog.SAMPLE_KEY_CAPACITY + 2, snapshot.diagnostics.records.size)
        assertEquals(2L, snapshot.sampleKeysEvicted)
    }

    @Test fun disablingClearsBuffersCountersAndSamplingWithoutReusingSequence() {
        val clock = Clock()
        val log = clock.log()
        repeat(StructuredRunLog.EVENT_CAPACITY + 1) { log.event("action", emptyArray()) }
        log.sampleEvent("key", 1_000, "candidate", emptyArray())
        log.sampleEvent("key", 1_000, "candidate", emptyArray())
        val lastSeq = log.snapshot().lastSeq
        log.setEnabled(false)
        log.event("action", emptyArray())
        log.sampleEvent("other", 0, "candidate", emptyArray())
        var snapshot = log.snapshot()
        assertFalse(snapshot.enabled)
        assertTrue(snapshot.events.records.isEmpty())
        assertTrue(snapshot.diagnostics.records.isEmpty())
        assertEquals(0L, snapshot.events.dropped)
        assertEquals(0L, snapshot.diagnostics.dropped)
        assertEquals(0, snapshot.sampleKeyCount)
        assertEquals(0L, snapshot.sampledOut)
        assertEquals(0L, snapshot.sampleKeysEvicted)
        assertEquals(lastSeq, snapshot.lastSeq)
        log.setEnabled(true)
        log.sampleEvent("key", 1_000, "candidate", emptyArray())
        snapshot = log.snapshot()
        assertEquals(1, snapshot.diagnostics.records.size)
        assertEquals(lastSeq + 1, snapshot.lastSeq)
        assertEquals("test-run", snapshot.runId)
    }

    @Test fun metadataDescribesSchemaAndEachStreamFromTheSameSnapshot() {
        val log = Clock().log()
        log.event("action", emptyArray())
        log.sampleEvent("candidate", 100, "candidate", emptyArray())
        log.sampleEvent("candidate", 100, "candidate", emptyArray())
        val snapshot = log.snapshot()
        log.event("later", emptyArray())
        val metadata = Json.parseToJsonElement(snapshot.metadata(5, 9, 3_000)).jsonObject
        assertEquals(1L, metadata.getValue("schemaVersion").jsonPrimitive.long)
        assertEquals("test-run", metadata.getValue("runId").jsonPrimitive.content)
        assertEquals(2L, metadata.getValue("lastSeq").jsonPrimitive.long)
        val streams = metadata.getValue("streams").jsonObject
        for (name in listOf("运行日志.txt", "关键事件.jsonl", "匹配诊断.jsonl")) {
            assertEquals("test-run", streams.getValue(name).jsonObject.getValue("runId").jsonPrimitive.content)
        }
        val text = streams.getValue("运行日志.txt").jsonObject
        assertEquals(5L, text.getValue("retained").jsonPrimitive.long)
        assertEquals(9L, text.getValue("dropped").jsonPrimitive.long)
        val events = streams.getValue("关键事件.jsonl").jsonObject
        assertEquals(1L, events.getValue("retained").jsonPrimitive.long)
        assertEquals(1_024L, events.getValue("capacity").jsonPrimitive.long)
        val diagnostics = streams.getValue("匹配诊断.jsonl").jsonObject
        assertEquals(2_048L, diagnostics.getValue("capacity").jsonPrimitive.long)
        assertEquals(0L, diagnostics.getValue("dropped").jsonPrimitive.long)
        val schema = metadata.getValue("schema").jsonObject
        assertEquals(1L, schema.getValue("version").jsonPrimitive.long)
        assertTrue(schema.containsKey("stringFields"))
        assertTrue(schema.containsKey("numberFields"))
        assertTrue(schema.containsKey("booleanFields"))
        assertEquals(1L, metadata.getValue("sampling").jsonObject.getValue("sampledOut").jsonPrimitive.long)
    }

    @Test fun repeatedRejectionsAggregateWithinSessionWithoutHidingNewReasonsOrOtherEvents() {
        val log = Clock().log()
        fun reject(reason: Int, session: Long = 1L) = log.ruleRejected(
            "test.app", session, "r1", reason, "reason_$reason", "test.Page", true, 0, 1, 0,
        )
        reject(6)
        repeat(1_578) { reject(6) }
        reject(8)
        reject(6)
        log.sampleEvent("query:root", 100, "query.timeout", emptyArray())
        var snapshot = log.snapshot()
        assertEquals(1_579L, snapshot.repeatedRejections)
        assertEquals("test.app", snapshot.rejectionPkg)
        assertEquals(3, snapshot.diagnostics.records.size)
        assertEquals(1, snapshot.sampleKeyCount)
        reject(6, 2L)
        snapshot = log.snapshot()
        assertEquals(5, snapshot.diagnostics.records.size)
        assertEquals(0L, snapshot.repeatedRejections)
        val row = Json.parseToJsonElement(snapshot.diagnostics.records[3]).jsonObject
        assertEquals("rule.rejection_summary", row.getValue("stage").jsonPrimitive.content)
        assertEquals(1_579L, row.getValue("fields").jsonObject.getValue("count").jsonPrimitive.long)
    }

    @Test fun rejectionKeyCapCountsUntrackedSeparatelyAndKeepsInvalidSelectorsVisible() {
        val log = Clock().log()
        fun reject(id: String, code: Int) = log.ruleRejected(
            "test.app", 1, id, code, if (code == 1) "invalid_selector" else "activity_mismatch",
            null, true, 0, 1, 0,
        )
        repeat(StructuredRunLog.SAMPLE_KEY_CAPACITY) { reject("r$it", 6) }
        reject("extra", 6)
        reject("r0", 6)
        reject("invalid", 1)
        val snapshot = log.snapshot()
        assertEquals(1L, snapshot.repeatedRejections)
        assertEquals(1L, snapshot.untrackedRejections)
        assertTrue(snapshot.diagnostics.records.last().contains("invalid_selector"))
    }

    @Test fun workCountersAreIndependentAndSnapshotDoesNotChangeAfterDisable() {
        val log = Clock().log()
        log.countWork(DiagnosticWork.DEFER_QUEUED)
        log.countWork(DiagnosticWork.SCAN_QUEUED)
        repeat(2) { log.countWork(DiagnosticWork.ROOT_SUBMITTED) }
        val before = log.snapshot()
        log.setEnabled(false)
        log.countWork(DiagnosticWork.ROOT_SUBMITTED)
        assertTrue(log.snapshot().workCounts.all { it == 0L })
        val counts = Json.parseToJsonElement(before.metadata(0, 0, 3_000)).jsonObject.getValue("workCounts").jsonObject
        assertEquals(1L, counts.getValue("deferQueued").jsonPrimitive.long)
        assertEquals(1L, counts.getValue("scanQueued").jsonPrimitive.long)
        assertEquals(0L, counts.getValue("scanStarted").jsonPrimitive.long)
        assertEquals(2L, counts.getValue("rootSubmitted").jsonPrimitive.long)
    }

    @Test fun separateProcessesCanBindTheSameRunIdBeforeTheirFirstEvent() {
        val first = Clock().log("process-a")
        val second = Clock().log("process-b")
        val sharedId = first.runId
        assertTrue(second.bindRunId(sharedId))
        first.event("start", emptyArray())
        second.event("start", emptyArray())
        val a = Json.parseToJsonElement(first.snapshot().events.records.single()).jsonObject
        val b = Json.parseToJsonElement(second.snapshot().events.records.single()).jsonObject
        assertEquals(a["runId"], b["runId"])
        assertTrue(second.bindRunId(sharedId))
        assertFalse(second.bindRunId("another-run"))
        second.setEnabled(false)
        assertFalse(second.bindRunId("another-run"))
        assertFalse(Clock().log().bindRunId("invalid run id"))
    }

    @Test fun invalidStagesAndSamplingInputsAreRejectedAndStringsAreBounded() {
        val log = Clock().log()
        for (stage in listOf("", "UI\ncontent", "界面文字", "s".repeat(65))) {
            log.event(stage, emptyArray())
            log.sampleEvent("key", 0, stage, emptyArray())
        }
        log.sampleEvent("", 0, "candidate", emptyArray())
        log.sampleEvent("k".repeat(257), 0, "candidate", emptyArray())
        log.sampleEvent("key", -1, "candidate", emptyArray())
        assertEquals(0L, log.snapshot().lastSeq)
        assertEquals(0, log.snapshot().sampleKeyCount)
        log.event("action", arrayOf("reason" to "r".repeat(1_000)))
        val record = Json.parseToJsonElement(log.snapshot().events.records.single()).jsonObject
        assertEquals(256, record.getValue("fields").jsonObject.getValue("reason").jsonPrimitive.content.length)
    }
}
