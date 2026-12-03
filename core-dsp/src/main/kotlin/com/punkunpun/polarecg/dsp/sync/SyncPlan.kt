package com.punkunpun.polarecg.dsp.sync

/*
 * What a Drive sync has to copy (plan Phase 8, P8.2). Pure Kotlin: the phone lists its `sessions/` folder and the Drive folder,
 * turns each into a `Map<session name, SyncSession>` and asks [planSync] what to upload and download. It never touches files.
 *
 * Rules (decided with the owner 2026-12-01):
 *  - Only FINISHED files move. In a session that has not been stopped by the user (no `endUtc` in `session.json`) the files
 *    still being written (`ecg.bin`, `acc.bin`, `hr.bin`, `session.json`, `timemap.csv`, `connection.log`, ...) are skipped; the
 *    timestamped hourly files (`ecg_20261012T221530Z.bin`) are finished and are copied. Once the session has ended every file
 *    in it is final.
 *  - Downloads only come from sessions that have ENDED on the other side. A half-copied open session on this phone would look
 *    abandoned to the recorder (it writes a "recovered" session.json into a folder without one), which later clashes with the real one.
 *  - A file that is already on the other side is skipped. If the two copies differ in size nothing is copied either: the sync
 *    never overwrites, it only reports a [SyncMismatch] (the Drive client must make uploads/downloads all-or-nothing, so a
 *    half-copied file never shows up under its final name).
 *  - Nothing is ever deleted.
 */

/** One session folder as listed on one side: [ended] = its `session.json` has an `endUtc`; [files] = file name to size in bytes. */
class SyncSession(val ended: Boolean, val files: Map<String, Long>)

class SyncItem(val session: String, val file: String, val sizeBytes: Long)

/** The same file exists on both sides with different sizes: left alone, shown to the owner. */
class SyncMismatch(val session: String, val file: String, val localBytes: Long, val remoteBytes: Long)

/** [skippedLive] = files left out because their session is still open (they move after the user's Stop). */
class SyncPlan(
    val uploads: List<SyncItem>,
    val downloads: List<SyncItem>,
    val mismatches: List<SyncMismatch>,
    val skippedLive: Int,
) {
    val isEmpty get() = uploads.isEmpty() && downloads.isEmpty() && mismatches.isEmpty()
}

/** `ecg_20261012T221530Z.bin`, `hr_..._empty.bin`, `ecg_..._1.bin`: a finished raw file (see RawNames / archiveSegment). */
private val FINISHED_RAW = Regex("""(ecg|acc|hr)_\d{8}T\d{6}Z(_empty|_invalid)?(_\d+)?\.bin""")

/** Never synced, whatever the session state: temporary files of atomic writes (`session.json.tmp`) and the like. */
private fun isTemporary(name: String) = name.endsWith(".tmp")

/** Can this file be copied from the side that has it? Finished raw files always, everything else once the session ended. */
internal fun isFinished(name: String, sessionEnded: Boolean): Boolean {
    if (isTemporary(name)) return false
    return sessionEnded || FINISHED_RAW.matches(name)
}

/** Plans a sync of [local] against [remote] (both: session name to its listing). Results are sorted by session, then file. */
fun planSync(local: Map<String, SyncSession>, remote: Map<String, SyncSession>): SyncPlan {
    val uploads = mutableListOf<SyncItem>()
    val downloads = mutableListOf<SyncItem>()
    val mismatches = mutableListOf<SyncMismatch>()
    var skippedLive = 0

    for (name in (local.keys + remote.keys).toSortedSet()) {
        val mine = local[name]
        val theirs = remote[name]
        val files = (mine?.files.orEmpty().keys + theirs?.files.orEmpty().keys).toSortedSet()
        for (file in files) {
            if (isTemporary(file)) continue
            val myBytes = mine?.files?.get(file)
            val theirBytes = theirs?.files?.get(file)
            if (myBytes != null && theirBytes != null) {
                if (myBytes != theirBytes) mismatches += SyncMismatch(name, file, myBytes, theirBytes)
            } else if (myBytes != null) {
                if (isFinished(file, mine!!.ended)) uploads += SyncItem(name, file, myBytes) else skippedLive++
            } else if (theirBytes != null) {
                if (theirs!!.ended) downloads += SyncItem(name, file, theirBytes) else skippedLive++
            }
        }
    }
    return SyncPlan(uploads, downloads, mismatches, skippedLive)
}
