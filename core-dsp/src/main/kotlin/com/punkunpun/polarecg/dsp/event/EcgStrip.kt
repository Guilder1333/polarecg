package com.punkunpun.polarecg.dsp.event

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/*
 * "Export ECG strip as a picture": the rules that do not need Android (how long a strip may be, how it is cut into rows,
 * what the file is called). The drawing itself is in the app (`events/StripImage.kt`).
 */

/** Longest strip that can be exported: 5 minutes (decided with the owner: more is not a sensible picture). */
const val MAX_STRIP_MS = 5 * 60_000L

/** One row of the picture holds this much time (at 25 mm/s that is 75 cm of "paper", about the width of a phone's long edge in 4 px/mm). */
const val STRIP_ROW_MS = 15_000L

/** The result of checking a requested time range. */
enum class StripRange { OK, END_NOT_AFTER_START, TOO_LONG }

/** Checks `[fromUtcMs, toUtcMs]`: the end must be after the start, and the length at most [MAX_STRIP_MS]. */
fun checkStripRange(fromUtcMs: Long, toUtcMs: Long): StripRange = when {
    toUtcMs <= fromUtcMs -> StripRange.END_NOT_AFTER_START
    toUtcMs - fromUtcMs > MAX_STRIP_MS -> StripRange.TOO_LONG
    else -> StripRange.OK
}

/** How many rows of [STRIP_ROW_MS] a strip of [lengthMs] needs (the last one may be shorter). At least 1. */
fun stripRowCount(lengthMs: Long): Int = maxOf(1L, (lengthMs + STRIP_ROW_MS - 1) / STRIP_ROW_MS).toInt()

private val NAME_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

/**
 * File name of a strip that starts at [fromUtcMs] and is [lengthMs] long: `ecg_strip_20261130T081500Z_60s.png` (start in UTC,
 * like the raw files; length in whole seconds).
 */
fun stripFileName(fromUtcMs: Long, lengthMs: Long): String =
    "ecg_strip_${NAME_STAMP.format(Instant.ofEpochMilli(fromUtcMs))}_${lengthMs / 1000}s.png"
