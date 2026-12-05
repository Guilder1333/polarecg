package com.punkunpun.polarecg

import com.punkunpun.polarecg.dsp.sync.SyncLabel
import com.punkunpun.polarecg.sync.decodeLabels
import com.punkunpun.polarecg.sync.encodeLabels
import com.punkunpun.polarecg.sync.snapToBeat
import org.junit.Assert.assertEquals
import org.junit.Test

class LabelSyncTest {
    @Test
    fun labelsSurviveTheLogFile() {
        val rows = listOf(SyncLabel("a", 1000, "V", "note, \"quoted\"", 5, 0), SyncLabel("a", 2000, "", "", 6, 4))
        assertEquals(rows, decodeLabels(encodeLabels(rows)))
    }

    @Test
    fun aLabelSnapsOnlyToACloseBeat() {
        assertEquals(1040L, snapToBeat(1000, listOf(700, 1040, 1090)))
        assertEquals(1000L, snapToBeat(1000, listOf(1101)))
        assertEquals(1000L, snapToBeat(1000, emptyList()))
    }
}
