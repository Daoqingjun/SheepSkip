package com.sheepskip.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RollingLogBufferTest {
    @Test fun trimsByAgeAndKeepsNewestValues() {
        var now = 0L
        val buffer = RollingLogBuffer<Int>(4, 1_000, { now }, 300_000)
        buffer.add(1, 100); now += 299_999; buffer.add(2, 100)
        now += 2; assertEquals(listOf(2), buffer.values()); assertEquals(1L, buffer.expired)
    }

    @Test fun byteAndCountLimitsDropOldestAndReportLoss() {
        var now = 0L
        val buffer = RollingLogBuffer<Int>(2, 10, { now })
        buffer.add(1, 5); buffer.add(2, 5); buffer.add(3, 5)
        assertEquals(listOf(2, 3), buffer.values()); assertEquals(1L, buffer.dropped)
        buffer.add(4, 11); assertEquals(2L, buffer.dropped)
        assertTrue(buffer.bytes <= 10)
    }
}
