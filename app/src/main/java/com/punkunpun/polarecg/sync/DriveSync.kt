package com.punkunpun.polarecg.sync

import com.punkunpun.polarecg.dsp.sync.SyncMismatch
import com.punkunpun.polarecg.dsp.sync.SyncSession
import com.punkunpun.polarecg.dsp.sync.planSync
import com.punkunpun.polarecg.recorder.SessionFolders
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.coroutines.coroutineContext

/** What one sync did. [skippedLive] = files of sessions still open (they move after the owner's Stop). */
class SyncReport(
    val uploaded: Int,
    val downloaded: Int,
    val skippedLive: Int,
    val mismatches: List<SyncMismatch>,
    val bytes: Long,
)

/** The phone's `sessions/` folder as the planner wants it: a session has ended when its `session.json` has an `endUtc`. */
internal fun localListing(sessionsDir: File): Map<String, SyncSession> {
    val result = linkedMapOf<String, SyncSession>()
    for (dir in sessionsDir.listFiles { f -> f.isDirectory }.orEmpty().sortedBy { it.name }) {
        val ended = SessionFolders.readMeta(dir)?.let { !it.isNull("endUtc") } ?: false
        result[dir.name] = SyncSession(ended, dir.listFiles { f -> f.isFile }.orEmpty().associate { it.name to it.length() })
    }
    return result
}

/** Drive only ever receives `session.json` of an ended session (the planner skips it before), so its presence means "ended". */
internal fun remoteListing(remote: Map<String, RemoteSession>): Map<String, SyncSession> =
    remote.mapValues { (_, s) -> SyncSession("session.json" in s.files, s.files.mapValues { it.value.sizeBytes }) }

/**
 * One manual sync (plan Phase 8, P8.3): lists the Drive folder, asks [planSync] what to copy, uploads and downloads it. Never
 * overwrites or deletes anything. A download goes to `<name>.tmp` and is renamed when complete and of the right size, so an
 * interrupted sync leaves no half file; repeating the sync continues where it stopped. `session.json` is downloaded first, so
 * that a half-downloaded session already looks "stopped" to the recorder (see the comment in `SyncPlan.kt`).
 * [onDownload] is told the session before each of its files is fetched (its beats then need rebuilding).
 * [progress] gets a short text for the screen. Cancelling the coroutine stops between two steps.
 */
suspend fun runDriveSync(
    sessionsDir: File,
    token: String,
    onDownload: (session: String) -> Unit,
    progress: (String) -> Unit,
): SyncReport = withContext(Dispatchers.IO) {
    val drive = DriveClient(token)
    progress("Reading the Drive folder...")
    val root = drive.rootFolder()
    val remote = drive.listSessions(root)
    val plan = planSync(localListing(sessionsDir), remoteListing(remote))

    val total = plan.uploads.size + plan.downloads.size
    var done = 0
    var bytes = 0L
    val folders = remote.mapValues { it.value.id }.toMutableMap()

    for (item in plan.uploads) {
        coroutineContext.ensureActive()
        progress("Uploading ${++done}/$total: ${item.file}")
        val parent = folders.getOrPut(item.session) { drive.createSessionFolder(root, item.session) }
        drive.upload(parent, File(File(sessionsDir, item.session), item.file)) { bytes += it }
    }

    for (item in plan.downloads.sortedWith(compareBy({ it.session }, { it.file != "session.json" }, { it.file }))) {
        coroutineContext.ensureActive()
        progress("Downloading ${++done}/$total: ${item.file}")
        onDownload(item.session)
        val dir = File(sessionsDir, item.session).apply { mkdirs() }
        val temp = File(dir, item.file + ".tmp")
        val target = File(dir, item.file)
        val id = remote.getValue(item.session).files.getValue(item.file).id
        try {
            drive.download(id, temp) { bytes += it }
            if (temp.length() != item.sizeBytes) throw IOException("${item.file}: got ${temp.length()} bytes, expected ${item.sizeBytes}")
            Files.move(temp.toPath(), target.toPath()) // no REPLACE_EXISTING: never overwrite
        } finally {
            temp.delete() // after a successful move it is gone already; after a failure this removes the half file
        }
    }
    SyncReport(plan.uploads.size, plan.downloads.size, plan.skippedLive, plan.mismatches, bytes)
}
