package com.punkunpun.polarecg.dsp.live

import com.punkunpun.polarecg.dsp.analysis.Beat
import com.punkunpun.polarecg.dsp.event.EventRecorder
import com.punkunpun.polarecg.dsp.event.RecordedEvent
import com.punkunpun.polarecg.dsp.raw.RawRecord
import com.punkunpun.polarecg.dsp.raw.listSegmentFiles
import com.punkunpun.polarecg.dsp.raw.readRawFile
import java.io.File

/** The records of one stream, one file in memory at a time (a `Sequence` produces its items only when asked). */
private fun lazyStream(dir: File, prefix: String): Sequence<RawRecord> =
    listSegmentFiles(dir, prefix).asSequence().flatMap { file ->
        try {
            readRawFile(file.readBytes()).records.asSequence()
        } catch (e: IllegalArgumentException) {
            emptySequence() // unreadable file (bad header): skipped, as in readStream
        }
    }

/**
 * Runs a recorded session through the live pipeline again, to get its beats and events from the raw files alone
 * (a session copied from another phone, plan P8.5). ECG and ACC are merged by phone time, i.e. arrival order.
 * [onBeats] and [onEvents] are called in time order while reading; either may be called with few items at a time.
 */
fun rebuildSession(dir: File, onBeats: (List<Beat>) -> Unit, onEvents: (List<RecordedEvent>) -> Unit) {
    val pipeline = LivePipeline()
    val recorder = EventRecorder(pipeline.history)
    fun emit(beats: List<Beat>) {
        if (beats.isNotEmpty()) onBeats(beats)
        val events = recorder.add(beats) // also with no beats: a clip may have become complete
        if (events.isNotEmpty()) onEvents(events)
    }

    val ecg = lazyStream(dir, "ecg").iterator()
    val acc = lazyStream(dir, "acc").iterator()
    var e = if (ecg.hasNext()) ecg.next() else null
    var a = if (acc.hasNext()) acc.next() else null
    while (e != null || a != null) {
        if (e != null && (a == null || e.phoneTimeMs <= a.phoneTimeMs)) {
            val r = e as RawRecord.Ecg
            emit(pipeline.addEcg(r.sensorTimeNs, r.phoneTimeMs, r.samplesUv))
            e = if (ecg.hasNext()) ecg.next() else null
        } else {
            val r = a as RawRecord.Acc
            emit(pipeline.addAcc(r.sensorTimeNs, r.phoneTimeMs, r.xMg, r.yMg, r.zMg))
            a = if (acc.hasNext()) acc.next() else null
        }
    }
    emit(pipeline.finish())
    val last = recorder.finish()
    if (last.isNotEmpty()) onEvents(last)
}
