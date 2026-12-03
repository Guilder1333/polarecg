package com.punkunpun.polarecg.dsp

import com.punkunpun.polarecg.dsp.event.MAX_STRIP_MS
import com.punkunpun.polarecg.dsp.event.StripRange
import com.punkunpun.polarecg.dsp.event.checkStripRange
import com.punkunpun.polarecg.dsp.event.stripFileName
import com.punkunpun.polarecg.dsp.event.stripRowCount
import kotlin.test.Test
import kotlin.test.assertEquals

class EcgStripTest {
    @Test
    fun rangeRules() {
        assertEquals(StripRange.OK, checkStripRange(0, 1_000))
        assertEquals(StripRange.OK, checkStripRange(10, 10 + MAX_STRIP_MS)) // exactly 5 minutes is allowed
        assertEquals(StripRange.TOO_LONG, checkStripRange(10, 11 + MAX_STRIP_MS))
        assertEquals(StripRange.END_NOT_AFTER_START, checkStripRange(5_000, 5_000))
        assertEquals(StripRange.END_NOT_AFTER_START, checkStripRange(5_000, 1_000))
    }

    @Test
    fun rows() {
        assertEquals(1, stripRowCount(1))
        assertEquals(1, stripRowCount(15_000))
        assertEquals(2, stripRowCount(15_001))
        assertEquals(20, stripRowCount(MAX_STRIP_MS))
    }

    @Test
    fun fileName() {
        assertEquals("ecg_strip_20261130T081500Z_60s.png", stripFileName(1_796_026_500_000L, 60_000L))
    }
}
