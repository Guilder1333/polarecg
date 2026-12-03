package com.punkunpun.polarecg.dsp

import com.punkunpun.polarecg.dsp.sync.SYNC_CONFLICT_NOTE
import com.punkunpun.polarecg.dsp.sync.SyncLabel
import com.punkunpun.polarecg.dsp.sync.mergeLabels
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LabelMergeTest {
    private val beat = 1_000_000L

    private fun row(device: String, label: String, at: Long, known: Long = 0, b: Long = beat) = SyncLabel(device, b, label, "", at, known)

    /** The label the app would show: the last row of the beat in table order. */
    private fun current(table: List<SyncLabel>, b: Long = beat) = table.last { it.beatUtcMs == b }.label

    private fun merged(local: List<SyncLabel>, incoming: List<SyncLabel>, now: Long = 9_000) =
        mergeLabels(local, incoming, "B", now).let { it to local + it.toInsert }

    @Test
    fun newBeatsOfTheOtherPhoneAreAppended() {
        val (r, table) = merged(emptyList(), listOf(row("A", "V", 100), row("A", "S", 110, b = beat + 1)))
        assertEquals(2, r.toInsert.size)
        assertTrue(r.unmarked.isEmpty())
        assertEquals("V", current(table))
    }

    @Test
    fun repeatingTheSyncChangesNothing() {
        val incoming = listOf(row("A", "V", 100))
        val (_, table) = merged(emptyList(), incoming)
        val again = mergeLabels(table, incoming, "B", 9_000)
        assertTrue(again.toInsert.isEmpty() && again.unmarked.isEmpty())
    }

    @Test
    fun aLabelOnlyOnePhoneHasIsTaken() {
        val local = listOf(row("B", "N", 50, b = beat + 5)) // another beat, untouched
        val (r, table) = merged(local, listOf(row("A", "V", 100)))
        assertTrue(r.unmarked.isEmpty())
        assertEquals("V", current(table))
        assertEquals("N", current(table, beat + 5))
    }

    @Test
    fun aLaterChangeThatKnewTheOtherLabelWins() {
        // A said V at 100; B imported it (known = 100) and changed its mind to S at 200; now B imports A's old row again from scratch
        val local = listOf(row("B", "S", 200, known = 100))
        val (r, table) = merged(local, listOf(row("A", "V", 100)))
        assertTrue(r.unmarked.isEmpty())
        // the old A row is appended after B's, so a resolution row restores S as the last row
        assertEquals("S", current(table))
        assertEquals(1, r.toInsert.count { it.deviceId == "B" })
    }

    @Test
    fun aChangeByTheOtherPhoneThatKnewOursWins() {
        // B said S at 100; A imported it (known = 100) and relabelled V at 200
        val local = listOf(row("B", "S", 100))
        val (r, table) = merged(local, listOf(row("A", "V", 200, known = 100)))
        assertTrue(r.unmarked.isEmpty())
        assertEquals("V", current(table))
        assertEquals(1, r.toInsert.size) // no resolution row needed: A's row is already last
    }

    @Test
    fun differentLabelsWrittenWithoutKnowingEachOtherAreUnmarked() {
        val local = listOf(row("B", "S", 200))
        val (r, table) = merged(local, listOf(row("A", "V", 100)))
        assertEquals(listOf(beat), r.unmarked)
        assertEquals("", current(table))
        val resolution = r.toInsert.last()
        assertEquals(SYNC_CONFLICT_NOTE, resolution.note)
        assertEquals("B", resolution.deviceId)
        assertTrue(resolution.createdAtUtcMs > 200 && resolution.knownMs >= 200)
    }

    @Test
    fun theSameLabelOnBothPhonesIsNoConflict() {
        val (r, table) = merged(listOf(row("B", "V", 200)), listOf(row("A", "V", 100)))
        assertTrue(r.unmarked.isEmpty())
        assertEquals("V", current(table))
    }

    @Test
    fun theOtherPhoneSeesTheUnmarkingAndDoesNotConflictAgain() {
        // A's side: A has its own V (100); B's rows arrive: S (200) and B's resolution row
        val bRows = listOf(row("B", "S", 200), SyncLabel("B", beat, "", SYNC_CONFLICT_NOTE, 9_000, 200))
        val (r, table) = merged(listOf(row("A", "V", 100)), bRows)
        assertTrue(r.unmarked.isEmpty())
        assertEquals("", current(table))
    }

    @Test
    fun relabellingAfterAConflictWorks() {
        // after the unmarking, A looks at the beat again (knows everything up to 9000) and labels it V
        val table = listOf(row("A", "V", 100), row("B", "S", 200), SyncLabel("B", beat, "", SYNC_CONFLICT_NOTE, 9_000, 200), row("A", "V", 9_500, known = 9_000))
        val r = mergeLabels(table.take(3), listOf(table[3]), "B", 10_000)
        assertTrue(r.unmarked.isEmpty())
        assertEquals("V", (table.take(3) + r.toInsert).last().label)
    }
}
