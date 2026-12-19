package com.sheepskip.app.data

import li.gkd.app.matching.diagnostics.*
import li.gkd.selector.NodeAdapter
import org.junit.Assert.*
import org.junit.Test

class DiagnosticRedactionTest {
    @Test fun redactionChangesOnlyRecordedValueNotSelectorResultOrReadCount() {
        var reads = 0
        val adapter = object : NodeAdapter<Int>() {
            override fun getAttr(target: Any, name: String): Any? { reads++; return "private-input" }
            override fun getName(node: Int) = "EditText"
            override fun getChildCount(node: Int) = 0
            override fun getChild(node: Int, index: Int): Int? = null
            override fun getParent(node: Int): Int? = null
            override fun getNodeKey(node: Int): Any = node
        }
        val recording = RecordingNodeAdapter(adapter, redactAttribute = { _, _ -> true })
        recording.begin(1, "rule", MatchSelectorPlan(listOf("[text]")), recording.value(1))
        assertEquals("private-input", recording.getAttr(1, "text"))
        recording.finish(null, null, false)
        val data = recording.evidence.snapshot()
        assertEquals(1, reads)
        assertEquals("<sensitive>", data.calls.single().result!!.value)
        assertFalse(data.toString().contains("private-input"))
    }
}
