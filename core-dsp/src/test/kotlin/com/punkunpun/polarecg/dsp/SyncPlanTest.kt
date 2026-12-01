package com.punkunpun.polarecg.dsp

import com.punkunpun.polarecg.dsp.sync.SyncItem
import com.punkunpun.polarecg.dsp.sync.SyncSession
import com.punkunpun.polarecg.dsp.sync.planSync
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SyncPlanTest {
    private val s1 = "20261201T100000Z"
    private val hour1 = "ecg_20261201T100000Z.bin"
    private val hour2 = "ecg_20261201T110000Z.bin"

    private fun session(ended: Boolean, vararg files: Pair<String, Long>) = SyncSession(ended, mapOf(*files))
    private fun names(items: List<SyncItem>) = items.map { "${it.session}/${it.file}" }

    @Test
    fun openSessionUploadsOnlyFinishedHourFiles() {
        val local = mapOf(s1 to session(false, hour1 to 100, "ecg.bin" to 50, "session.json" to 1, "timemap.csv" to 2, "connection.log" to 3))
        val plan = planSync(local, emptyMap())
        assertEquals(listOf("$s1/$hour1"), names(plan.uploads))
        assertEquals(4, plan.skippedLive)
        assertTrue(plan.downloads.isEmpty())
    }

    @Test
    fun endedSessionMovesEverything() {
        val local = mapOf(s1 to session(true, hour1 to 100, "session.json" to 1, "timemap.csv" to 2, "annotations.jsonl" to 4))
        val plan = planSync(local, emptyMap())
        assertEquals(listOf("$s1/annotations.jsonl", "$s1/$hour1", "$s1/session.json", "$s1/timemap.csv"), names(plan.uploads))
        assertEquals(0, plan.skippedLive)
    }

    @Test
    fun filesOnBothSidesAreSkipped() {
        val side = mapOf(s1 to session(true, hour1 to 100, "session.json" to 1))
        assertTrue(planSync(side, side).isEmpty)
    }

    @Test
    fun missingFilesGoBothWays() {
        val local = mapOf(s1 to session(false, hour1 to 100, hour2 to 120))
        val remote = mapOf(s1 to session(true, hour1 to 100, "session.json" to 1), "20261130T220000Z" to session(true, "session.json" to 1))
        val plan = planSync(local, remote)
        assertEquals(listOf("$s1/$hour2"), names(plan.uploads))
        assertEquals(listOf("20261130T220000Z/session.json", "$s1/session.json"), names(plan.downloads))
    }

    @Test
    fun liveFilesOfARemoteOpenSessionAreNotDownloaded() {
        val remote = mapOf(s1 to session(false, hour1 to 100, "ecg.bin" to 5, "session.json" to 1))
        val plan = planSync(emptyMap(), remote)
        assertEquals(listOf("$s1/$hour1"), names(plan.downloads))
        assertEquals(2, plan.skippedLive)
    }

    @Test
    fun differentSizesAreReportedNeverCopied() {
        val local = mapOf(s1 to session(true, hour1 to 100))
        val remote = mapOf(s1 to session(true, hour1 to 60))
        val plan = planSync(local, remote)
        assertTrue(plan.uploads.isEmpty() && plan.downloads.isEmpty())
        val m = plan.mismatches.single()
        assertEquals(100, m.localBytes)
        assertEquals(60, m.remoteBytes)
    }

    @Test
    fun finishedNamesWithMarkersAndCountersCount() {
        val files = listOf("hr_20261201T100000Z_empty.bin", "acc_20261201T100000Z_invalid.bin", "ecg_20261201T110000Z_1.bin")
        val plan = planSync(mapOf(s1 to SyncSession(false, files.associateWith { 1L })), emptyMap())
        assertEquals(3, plan.uploads.size)
    }

    @Test
    fun temporaryFilesNeverMove() {
        val local = mapOf(s1 to session(true, "session.json.tmp" to 1, "ecg_20261201T100000Z.bin.tmp" to 1))
        assertTrue(planSync(local, emptyMap()).isEmpty)
    }
}
