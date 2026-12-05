package com.punkunpun.polarecg.sync

import android.content.Context
import androidx.room.withTransaction
import com.punkunpun.polarecg.PolarApp
import com.punkunpun.polarecg.dsp.sync.SyncLabel
import com.punkunpun.polarecg.dsp.sync.mergeLabels
import com.punkunpun.polarecg.storage.LabelEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import kotlin.math.abs

/** How far apart the two phones' times of one beat may be. Beats are at least 200 ms apart, so no neighbour can match. */
private const val SAME_BEAT_MS = 100L

class LabelSyncReport(val imported: Int, val unmarked: Int)

/** This phone's id in the label logs, made up on first use. */
private fun phoneId(context: Context): String {
    val prefs = context.getSharedPreferences("sync", Context.MODE_PRIVATE)
    return prefs.getString("phoneId", null)
        ?: UUID.randomUUID().toString().take(8).also { prefs.edit().putString("phoneId", it).apply() }
}

internal fun encodeLabels(rows: List<SyncLabel>): String = JSONArray(
    rows.map {
        JSONObject().put("device", it.deviceId).put("beat", it.beatUtcMs).put("label", it.label)
            .put("note", it.note).put("created", it.createdAtUtcMs).put("known", it.knownMs)
    },
).toString()

internal fun decodeLabels(text: String): List<SyncLabel> {
    val array = JSONArray(text)
    return List(array.length()) {
        val o = array.getJSONObject(it)
        SyncLabel(o.getString("device"), o.getLong("beat"), o.getString("label"), o.getString("note"), o.getLong("created"), o.getLong("known"))
    }
}

/** The time in [candidates] nearest to [utcMs] if it is close enough to be the same beat, else [utcMs] unchanged. */
internal fun snapToBeat(utcMs: Long, candidates: List<Long>): Long =
    candidates.minByOrNull { abs(it - utcMs) }?.takeIf { abs(it - utcMs) <= SAME_BEAT_MS } ?: utcMs

/**
 * The label half of a sync (plan P8.4b): reads the other phone's label logs from Drive, appends what is new to the table
 * (`mergeLabels` decides what wins), then uploads this phone's own rows if it has new ones. Every upload is a new file
 * holding all own rows, so nothing on Drive is ever overwritten. Safe to repeat.
 */
suspend fun syncLabels(app: PolarApp, token: String, progress: (String) -> Unit): LabelSyncReport = withContext(Dispatchers.IO) {
    progress("Syncing labels...")
    val drive = DriveClient(token)
    val root = drive.rootFolder()
    val me = phoneId(app)
    val files = drive.listFiles(root).filterKeys { it.startsWith("labels_") && it.endsWith(".json") }
    // a label file never changes once uploaded, so each one is read only once
    val prefs = app.getSharedPreferences("sync", Context.MODE_PRIVATE)
    val seen = prefs.getStringSet("labelFiles", emptySet()).orEmpty().toSet()
    val unread = files.filterKeys { !it.startsWith("labels_${me}_") && it !in seen }
    val temp = File(app.cacheDir, "labels_download.json")
    val incoming = try {
        unread.values.flatMap { remote ->
            drive.download(remote.id, temp) {}
            decodeLabels(temp.readText())
        }
    } finally {
        temp.delete()
    }

    val dao = app.database.labelDao()
    val beats = app.database.beatDao()
    // beatsBetween blocks, so the times are looked up before the transaction
    val snapped = incoming.map { row ->
        val near = beats.beatsBetween(row.beatUtcMs - SAME_BEAT_MS, row.beatUtcMs + SAME_BEAT_MS + 1).map { it.utcMs }
        row.copy(beatUtcMs = snapToBeat(row.beatUtcMs, near))
    }
    // one transaction: a label given on the screen meanwhile cannot slip in between reading and appending
    val merged = app.database.withTransaction {
        val local = dao.all().map { SyncLabel(it.deviceId.ifEmpty { me }, it.beatUtcMs, it.label, it.note, it.createdAtUtcMs, it.knownMs) }
        val result = mergeLabels(local, snapped, me, System.currentTimeMillis())
        dao.insertRows(
            result.toInsert.map {
                LabelEntity(
                    beatUtcMs = it.beatUtcMs, label = it.label, note = it.note, createdAtUtcMs = it.createdAtUtcMs,
                    deviceId = if (it.deviceId == me) "" else it.deviceId, knownMs = it.knownMs,
                )
            },
        )
        result
    }
    // remembered only now that the rows are in the table: a failed sync reads the files again
    prefs.edit().putStringSet("labelFiles", seen + unread.keys).apply()

    val own = dao.all().filter { it.deviceId.isEmpty() }
    if (own.isNotEmpty()) {
        val name = "labels_${me}_${own.last().id}.json"
        if (name !in files) {
            val out = File(app.cacheDir, name)
            try {
                out.writeText(encodeLabels(own.map { SyncLabel(me, it.beatUtcMs, it.label, it.note, it.createdAtUtcMs, it.knownMs) }))
                drive.upload(root, out) {}
            } finally {
                out.delete()
            }
        }
    }
    LabelSyncReport(merged.toInsert.count { it.deviceId != me }, merged.unmarked.size)
}
