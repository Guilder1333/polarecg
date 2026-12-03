package com.punkunpun.polarecg.events

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import com.punkunpun.polarecg.dsp.event.STRIP_ROW_MS
import com.punkunpun.polarecg.dsp.event.stripRowCount
import com.punkunpun.polarecg.dsp.live.EcgClip
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

// Paper scale: 25 mm/s and 10 mm/mV (the usual ECG paper), drawn at 4 px per mm.
private const val PX_PER_MM = 4f
private const val PX_PER_MS = 25f * PX_PER_MM / 1000f // 0.1 px per ms, so a 15 s row is 1500 px
private const val PX_PER_UV = 10f * PX_PER_MM / 1000f // 0.04 px per microvolt
private const val ROW_HEIGHT_PX = 60 * PX_PER_MM.toInt() // 60 mm = +-1.5 mV around the baseline
private const val MARGIN_PX = 24
private const val HEADER_PX = 84
private const val ROW_LABEL_PX = 30

/** A beat to mark on the picture: its time and its class, "S" (premature, also suppressed) or "V". */
class StripMark(val utcMs: Long, val cls: String)

private val clock = DateTimeFormatter.ofPattern("HH:mm:ss")
private val dateTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

/**
 * Draws the ECG of `[fromUtcMs, toUtcMs]` as a picture on ECG paper: a title, then rows of 15 s one under the other (a 5-minute
 * strip is 20 rows). Times are written in [zone] (the owner's local time). A stretch the [clip] does not cover
 * (the recording starts later or stops earlier) is left empty. Blocking and memory-hungry (up to about 6000 x 4800 px): call it off
 * the UI thread. The caller recycles the bitmap.
 * [marks] (beats the detector or the owner called S or V) are drawn as a coloured letter, S blue and V red, above the beat.
 */
fun renderStrip(clip: EcgClip, fromUtcMs: Long, toUtcMs: Long, zone: ZoneId, marks: List<StripMark> = emptyList()): Bitmap {
    val rows = stripRowCount(toUtcMs - fromUtcMs)
    val rowMs = minOf(STRIP_ROW_MS, toUtcMs - fromUtcMs)
    // Everything below is in "layout" pixels (a 15 s row is 1500 px wide) and the canvas scales it, so lines and text stay sharp.
    // Short strips get a big scale: up to 1 min -> 4x (6000 px wide); up to 2 min -> 2x (3000 px wide); longer stay 1x so the
    // bitmap stays small (5 min = 20 rows).
    val length = toUtcMs - fromUtcMs
    val scale = when { length <= 60_000L -> 4; length <= 120_000L -> 2; else -> 1 }
    val width = MARGIN_PX * 2 + (rowMs * PX_PER_MS).toInt()
    val height = HEADER_PX + rows * (ROW_LABEL_PX + ROW_HEIGHT_PX) + MARGIN_PX
    val bitmap = Bitmap.createBitmap(width * scale, height * scale, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.scale(scale.toFloat(), scale.toFloat())
    canvas.drawColor(Color.WHITE)

    val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
    text.textSize = 32f
    val local = { ms: Long -> Instant.ofEpochMilli(ms).atZone(zone) }
    canvas.drawText("ECG  ${dateTime.format(local(fromUtcMs))} - ${clock.format(local(toUtcMs))}", MARGIN_PX.toFloat(), 40f, text)
    text.textSize = 22f
    text.color = Color.DKGRAY
    canvas.drawText("25 mm/s, 10 mm/mV, ${(toUtcMs - fromUtcMs) / 1000} s, Polar H10", MARGIN_PX.toFloat(), 70f, text)

    val minor = Paint().apply { color = Color.rgb(250, 220, 220); strokeWidth = 1f }
    val major = Paint().apply { color = Color.rgb(240, 160, 160); strokeWidth = 2f }
    val trace = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 2.2f; strokeJoin = Paint.Join.ROUND
    }
    text.textSize = 22f
    val sColor = Color.rgb(0, 90, 200)
    val vColor = Color.rgb(210, 0, 0)
    val markLine = Paint().apply { strokeWidth = 1.5f }
    val markText = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 26f; isFakeBoldText = true; textAlign = Paint.Align.CENTER }
    if (marks.isNotEmpty()) {
        val legend = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 22f; isFakeBoldText = true }
        val x0 = width - MARGIN_PX - 260f
        legend.color = sColor; canvas.drawText("S  premature", x0, 70f, legend)
        legend.color = vColor; canvas.drawText("V  ventricular", x0 + 130f, 70f, legend)
    }

    for (r in 0 until rows) {
        val rowStart = fromUtcMs + r * STRIP_ROW_MS
        val rowEnd = minOf(rowStart + STRIP_ROW_MS, toUtcMs)
        val top = (HEADER_PX + r * (ROW_LABEL_PX + ROW_HEIGHT_PX) + ROW_LABEL_PX).toFloat()
        val left = MARGIN_PX.toFloat()
        val right = left + (rowEnd - rowStart) * PX_PER_MS
        val mid = top + ROW_HEIGHT_PX / 2f

        canvas.drawText(clock.format(local(rowStart)), left, top - 8f, text)
        // millimetre grid: a line each mm, stronger each 5 mm
        var mm = 0
        while (left + mm * PX_PER_MM <= right) {
            val x = left + mm * PX_PER_MM
            canvas.drawLine(x, top, x, top + ROW_HEIGHT_PX, if (mm % 5 == 0) major else minor)
            mm++
        }
        mm = 0
        while (mm * PX_PER_MM <= ROW_HEIGHT_PX) {
            val y = top + mm * PX_PER_MM
            canvas.drawLine(left, y, right, y, if (mm % 5 == 0) major else minor)
            mm++
        }

        // the samples of this row; the baseline (the row's median) is put on the middle line, so a drifting baseline stays in the row
        val i0 = maxOf(0, clip.indexOf(rowStart))
        val i1 = minOf(clip.size - 1, clip.indexOf(rowEnd))
        if (i1 <= i0) continue
        val sorted = clip.samplesUv.copyOfRange(i0, i1 + 1).also { it.sort() }
        val median = sorted[sorted.size / 2]
        val path = Path()
        var open = false
        for (i in i0..i1) {
            val t = clip.startUtcMs + i * clip.msPerSample
            if (t < rowStart || t > rowEnd) continue
            val x = left + ((t - rowStart) * PX_PER_MS).toFloat()
            val y = (mid - (clip.samplesUv[i] - median) * PX_PER_UV).coerceIn(top, top + ROW_HEIGHT_PX)
            if (!open) { path.moveTo(x, y); open = true } else path.lineTo(x, y)
        }
        canvas.drawPath(path, trace)

        for (m in marks) {
            if (m.utcMs < rowStart || m.utcMs >= rowEnd) continue
            val x = left + (m.utcMs - rowStart) * PX_PER_MS
            val color = if (m.cls == "V") vColor else sColor
            markLine.color = color
            markText.color = color
            canvas.drawLine(x, top + 30f, x, top + 60f, markLine) // short tick under the letter, towards the beat
            canvas.drawText(m.cls, x, top + 26f, markText)
        }
    }
    return bitmap
}
