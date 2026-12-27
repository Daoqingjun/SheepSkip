package com.sheepskip.app.data

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class RunEvidenceTest {
    @Before fun reset() {
        RunEvidence.clock = { System.nanoTime() / 1_000_000 }
        RunEvidence.setEnabled(false); RunEvidence.setEnabled(true)
    }

    @Test fun explicitDiagnosticsRecordsWhenRunLoggingIsOffThenRestoresTheSwitch() {
        RunLog.setEnabled(false)
        RunLog.setDiagnosticEnabled(true)
        try {
            assertTrue(RunLog.isEnabled())
            RunEvidence.record("app.bank",1,2,"operation","text","关闭")
            assertEquals("关闭",RunLog.freeze().evidence.entries.single().value)
            RunLog.setEnabled(false) // A user toggle cannot silently terminate active diagnostics.
            assertTrue(RunLog.isEnabled())
        } finally { RunLog.setDiagnosticEnabled(false) }
        assertFalse(RunLog.isEnabled())
        RunLog.setEnabled(true)
        RunLog.setDiagnosticEnabled(true)
        RunLog.setDiagnosticEnabled(false)
        assertTrue(RunLog.isEnabled())
    }

    @Test fun expiresDuringInactivityAndSnapshotIsDetached() {
        var now = 1L
        RunEvidence.clock = { now }
        RunEvidence.record("app", 1, 2, "attribute", "text", "skip")
        val saved = RunEvidence.snapshot()
        now += 300_001
        assertTrue(RunEvidence.snapshot().entries.isEmpty())
        assertEquals("skip", saved.entries.single().value)
    }

    @Test fun storesDetachedScalarsAndNeverSerializesAnArbitraryObject() {
        val objectValue = object { override fun toString(): String = error("must not stringify") }
        RunEvidence.record("app", 1, 2, "attribute", "text", objectValue)
        RunEvidence.record("app", 1, 2, "attribute", "text", "跳过")
        RunEvidence.record("app", 1, 2, "attribute", "text", "跳过")
        val result = RunEvidence.snapshot()
        assertEquals("跳过", result.entries.single().value)
        assertEquals(1L, result.suppressed)
    }

    @Test fun repeatedWidePageAttributesDoNotChurnTheDeduplicationWindow() {
        var now = 1000L
        RunEvidence.clock = { now }
        repeat(300) { RunEvidence.record("com.tencent.mm",7,it,"attribute","text",null) }
        now += 15
        repeat(300) { RunEvidence.record("com.tencent.mm",7,it,"attribute","text",null) }
        assertEquals(300,RunEvidence.snapshot().entries.size)
        assertEquals(300L,RunEvidence.snapshot().suppressed)
        RunEvidence.record("com.tencent.mm",7,0,"attribute","text","")
        RunEvidence.record("com.tencent.mm",7,0,"attribute","text","广告")
        assertEquals(listOf("","广告"),RunEvidence.snapshot().entries.takeLast(2).map { it.value })
        now = 2015
        RunEvidence.record("com.tencent.mm",7,0,"attribute","text","广告")
        assertEquals(303,RunEvidence.snapshot().entries.size)
    }

    @Test fun widePageDeduplicationRetainsABoundedFifoAndNeverSuppressesOperations() {
        RunEvidence.clock = { 1000L }
        repeat(513) { RunEvidence.record("app",1,it,"attribute","text",null) }
        RunEvidence.record("app",1,0,"attribute","text",null) // the oldest key has been evicted
        assertEquals(514,RunEvidence.snapshot().entries.size)
        repeat(2) { RunEvidence.record("app",1,0,"operation","text","tap") }
        assertEquals(516,RunEvidence.snapshot().entries.size)
        assertEquals(0L,RunEvidence.snapshot().suppressed)
    }

    @Test fun suppliedWechatEvidenceReplaysWithBoundedDeduplicationAndUnchangedValues() {
        val base = java.io.File("../dist/backup")
        for ((name,expected) in listOf("113028" to 1322,"113118" to 6121)) {
            val file = base.resolve("wechat-diag-$name-20261225/节点与操作.jsonl")
            org.junit.Assume.assumeTrue("Optional user log replay",file.isFile)
            val rows = file.readLines().filter { it.isNotBlank() }.map {
                kotlinx.serialization.json.Json.decodeFromString(RunEvidenceEntry.serializer(),it)
            }
            RunEvidence.setEnabled(false); RunEvidence.setEnabled(true)
            var now = rows.first().elapsedMs
            RunEvidence.clock = { now }
            for (row in rows) {
                now = row.elapsedMs
                RunEvidence.record(row.pkg,row.windowId,row.node,row.kind,row.attribute,row.value,row.rule,row.source)
            }
            val result = RunEvidence.snapshot()
            assertEquals(expected,result.entries.size)
            assertEquals((rows.size-expected).toLong(),result.suppressed)
            assertEquals(0L,result.dropped)
            assertTrue(result.entries.all { saved -> rows.any { it.copy(timeMs=saved.timeMs) == saved } })
        }
    }

    @Test fun sensitiveOrDisabledContentIsExcludedAndLongStringsAreBounded() {
        RunEvidence.record("app", 1, 2, "attribute", "text", "password", sensitive = true)
        assertTrue(RunEvidence.snapshot().entries.isEmpty())
        RunEvidence.record("app", 1, 2, "attribute", "text", "x".repeat(1_000))
        assertEquals(512, RunEvidence.snapshot().entries.single().value!!.length)
        assertEquals(1L, RunEvidence.snapshot().truncated)
        RunEvidence.setEnabled(false)
        RunEvidence.record("app", 1, 2, "attribute", "text", "disabled")
        assertTrue(RunEvidence.snapshot().entries.isEmpty())
    }
}
