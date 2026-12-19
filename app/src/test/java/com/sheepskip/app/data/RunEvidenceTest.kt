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
