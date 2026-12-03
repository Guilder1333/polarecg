package com.punkunpun.polarecg.sync

import android.content.Context
import com.punkunpun.polarecg.PolarApp
import com.punkunpun.polarecg.dsp.event.RecordedEvent
import com.punkunpun.polarecg.dsp.live.rebuildSession
import com.punkunpun.polarecg.dsp.summary.Closed
import com.punkunpun.polarecg.dsp.summary.SummaryBuilder
import com.punkunpun.polarecg.recorder.SessionFolders
import com.punkunpun.polarecg.storage.BeatEntity
import com.punkunpun.polarecg.storage.EventWriter
import com.punkunpun.polarecg.storage.clipsDir
import com.punkunpun.polarecg.storage.toEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import kotlin.coroutines.coroutineContext

private const val BATCH = 2_000

/**
 * Which sessions still need their beats built. Kept in SharedPreferences (a small key-value file of the app), not in the
 * session folder, so that it is never synced. `pending` = got new files and not rebuilt since; `done` = rebuilt here.
 */
class RebuildState(context: Context) {
    private val prefs = context.getSharedPreferences("rebuild", Context.MODE_PRIVATE)

    private fun get(key: String): Set<String> = prefs.getStringSet(key, emptySet()).orEmpty().toSet()

    fun isPending(session: String) = session in get("pending")
    fun isDone(session: String) = session in get("done")

    fun markPending(session: String) {
        prefs.edit().putStringSet("pending", get("pending") + session).apply()
    }

    fun markDone(session: String) {
        prefs.edit().putStringSet("pending", get("pending") - session).putStringSet("done", get("done") + session).apply()
    }
}

/**
 * Ended sessions whose beats are not in the database: those that got new files, and those never rebuilt that have no
 * minute rows at all (downloaded by an earlier version). A session recorded on this phone has rows, so it is left alone.
 */
private suspend fun sessionsToRebuild(app: PolarApp, state: RebuildState): List<File> {
    val folders = app.sessionsDir.listFiles { f -> f.isDirectory }.orEmpty().sortedBy { it.name }
    return folders.filter { dir ->
        val meta = SessionFolders.readMeta(dir) ?: return@filter false
        val start = runCatching { Instant.parse(meta.getString("startUtc")).toEpochMilli() }.getOrNull()
        val end = runCatching { Instant.parse(meta.getString("endUtc")).toEpochMilli() }.getOrNull()
        if (start == null || end == null) return@filter false // still open, or unreadable
        state.isPending(dir.name) ||
            (!state.isDone(dir.name) && app.database.summaryDao().minutesBetween(start - 60_000L, end).isEmpty())
    }
}

/**
 * Builds beats, minute and HRV rows and events from the raw files (plan P8.5). Safe to repeat: beats and summaries
 * replace rows of the same time, an event already there is not added again. Returns the number of sessions rebuilt.
 */
suspend fun rebuildMissing(app: PolarApp, state: RebuildState, progress: (String) -> Unit): Int = withContext(Dispatchers.IO) {
    val todo = sessionsToRebuild(app, state)
    val events = EventWriter(app.database.eventDao(), clipsDir(app))
    for ((index, dir) in todo.withIndex()) {
        state.markPending(dir.name) // an interrupted rebuild leaves some rows behind: remember to do it again
        progress("Building beats ${index + 1}/${todo.size}: ${dir.name}")
        val job = coroutineContext
        // for the percentage: where in the session's time (start to end) the last beat is
        val meta = SessionFolders.readMeta(dir)!!
        val startMs = Instant.parse(meta.getString("startUtc")).toEpochMilli()
        val spanMs = (Instant.parse(meta.getString("endUtc")).toEpochMilli() - startMs).coerceAtLeast(1L)
        var count = 0
        val summaries = SummaryBuilder()
        val batch = ArrayList<BeatEntity>(BATCH)

        // The callbacks below are plain functions, so the suspending database calls go through runBlocking
        // (fine here: this already runs on a background IO thread).
        fun save(closed: Closed) = runBlocking {
            val dao = app.database.summaryDao()
            // as in BeatWriter: where a row for that time exists, the fuller one wins
            dao.insertMinutes(closed.minutes.map { it.toEntity() }.filter { m -> dao.minuteAt(m.minuteUtcMs)?.let { it.beats > m.beats } != true })
            dao.insertHrv(closed.hrv.map { it.toEntity() }.filter { h -> dao.hrvAt(h.startUtcMs)?.let { it.coverage > h.coverage } != true })
        }

        fun saveEvents(found: List<RecordedEvent>) = runBlocking {
            for (e in found) {
                val near = app.database.eventDao().between(e.event.utcMs - 1_000L, e.event.utcMs + 1_000L)
                if (near.none { it.type == e.event.type }) events.save(e)
            }
        }

        rebuildSession(
            dir,
            onBeats = { beats ->
                job.ensureActive() // lets a cancel stop in the middle of a long session
                count += beats.size
                val percent = ((beats.last().utcMs - startMs) * 100 / spanMs).coerceIn(0L, 100L)
                progress("Building beats ${index + 1}/${todo.size}: $percent %, $count beats")
                for (b in beats) {
                    batch += b.toEntity()
                    val closed = summaries.add(b)
                    if (!closed.isEmpty) save(closed)
                }
                if (batch.size >= BATCH) {
                    app.database.beatDao().insertAllBlocking(batch)
                    batch.clear()
                }
            },
            onEvents = ::saveEvents,
        )
        if (batch.isNotEmpty()) app.database.beatDao().insertAllBlocking(batch)
        save(summaries.finish())
        state.markDone(dir.name)
    }
    todo.size
}
