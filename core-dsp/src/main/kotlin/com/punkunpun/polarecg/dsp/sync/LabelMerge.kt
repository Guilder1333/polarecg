package com.punkunpun.polarecg.dsp.sync

/*
 * Merging the owner's labels of two phones (plan Phase 8, P8.4). Pure Kotlin.
 *
 * The label table is an append-only history and the app reads "the current label of a beat" as its row with the HIGHEST ID
 * (LabelEntity). A sync therefore must not change old rows; it appends the other phone's rows it does not have yet, and, where
 * that would make the wrong row the last one, it appends one more row that states the right label ("resolution row").
 *
 * Which label is right? Per beat, take each phone's own newest row. A row supersedes another phone's row if its writer had
 * already imported that row when writing it ([SyncLabel.knownMs] >= the other row's [SyncLabel.createdAtUtcMs]): then it was a
 * deliberate change ("I looked at A's label and chose differently"), and the newer one wins. If two newest rows do NOT know
 * each other and say different things, they conflict: the beat is unmarked (a resolution row with label ""), and the owner
 * labels it again. The history keeps both rows.
 */

/**
 * One label row as it travels between the phones. [deviceId] = the phone that wrote it. [knownMs] = the newest
 * [createdAtUtcMs] of another phone's rows that the writer had imported when it wrote this row (0 = none).
 * Identity of a row: ([deviceId], [beatUtcMs], [createdAtUtcMs]).
 */
data class SyncLabel(
    val deviceId: String,
    val beatUtcMs: Long,
    val label: String,
    val note: String,
    val createdAtUtcMs: Long,
    val knownMs: Long,
) {
    val key get() = Triple(deviceId, beatUtcMs, createdAtUtcMs)
}

/**
 * [toInsert]: rows to append to the phone's table, in this order (the other phone's new rows, then the resolution rows).
 * [unmarked]: beats that had conflicting labels and now are unmarked, for the sync message.
 */
class LabelMergeResult(val toInsert: List<SyncLabel>, val unmarked: List<Long>)

const val SYNC_RESOLUTION_NOTE = "sync"
const val SYNC_CONFLICT_NOTE = "sync conflict"

/** The label that is right for one beat given all its rows (see the file comment), and whether it is a conflict. */
private fun resolve(rows: List<SyncLabel>): Pair<String, Boolean> {
    val newestPerDevice = rows.groupBy { it.deviceId }.values.map { own -> own.maxWithOrNull(compareBy { it.createdAtUtcMs })!! }
    if (newestPerDevice.size == 1) return newestPerDevice.single().label to false
    fun supersedes(x: SyncLabel, y: SyncLabel) = x.deviceId != y.deviceId && x.knownMs >= y.createdAtUtcMs && x.createdAtUtcMs >= y.createdAtUtcMs
    val standing = newestPerDevice.filter { y -> newestPerDevice.none { x -> supersedes(x, y) } }.ifEmpty { newestPerDevice }
    val labels = standing.map { it.label }.distinct()
    return if (labels.size == 1) labels.single() to false else "" to true
}

/**
 * Merges [incoming] (all rows of the other phone's label log, or just the new ones: rows already in [local] are ignored, so
 * repeating a sync changes nothing) into [local] (this phone's whole table in id order, any device's rows).
 * [thisDevice] and [nowMs] describe the resolution rows this phone writes.
 */
fun mergeLabels(local: List<SyncLabel>, incoming: List<SyncLabel>, thisDevice: String, nowMs: Long): LabelMergeResult {
    val known = local.mapTo(HashSet()) { it.key }
    val fresh = incoming.filter { known.add(it.key) }.sortedWith(compareBy({ it.createdAtUtcMs }, { it.deviceId }, { it.beatUtcMs }))
    if (fresh.isEmpty()) return LabelMergeResult(emptyList(), emptyList())

    val localByBeat = local.groupBy { it.beatUtcMs }
    val freshByBeat = fresh.groupBy { it.beatUtcMs }
    val resolution = mutableListOf<SyncLabel>()
    val unmarked = mutableListOf<Long>()
    for (beat in freshByBeat.keys.sorted()) {
        val rows = localByBeat[beat].orEmpty() + freshByBeat.getValue(beat) // the order they will have in the table
        val (right, conflict) = resolve(rows)
        if (right == rows.last().label) continue // the last row already says it (the app reads the last row)
        val newest = rows.maxOf { it.createdAtUtcMs }
        resolution += SyncLabel(thisDevice, beat, right, if (conflict) SYNC_CONFLICT_NOTE else SYNC_RESOLUTION_NOTE, maxOf(nowMs, newest + 1), newest)
        if (conflict) unmarked += beat
    }
    return LabelMergeResult(fresh + resolution, unmarked)
}
