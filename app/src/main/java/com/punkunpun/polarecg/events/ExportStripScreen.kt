package com.punkunpun.polarecg.events

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.punkunpun.polarecg.PolarApp
import com.punkunpun.polarecg.R
import com.punkunpun.polarecg.dsp.event.StripRange
import com.punkunpun.polarecg.dsp.event.checkStripRange
import com.punkunpun.polarecg.dsp.event.stripFileName
import com.punkunpun.polarecg.dsp.annotations.OwnerLabel
import java.io.File
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val dayText = DateTimeFormatter.ofPattern("yyyy-MM-dd (EEE)")
private val timeText = DateTimeFormatter.ofPattern("HH:mm")

/** What the last "Create picture" gave. */
private sealed interface StripResult {
    object None : StripResult
    object Working : StripResult
    object NoEcg : StripResult
    class Done(val preview: Bitmap, val file: File) : StripResult
}

/**
 * Export a strip of ECG as a picture (opened from the main screen): choose the day and the times from / to (local time, at most 5
 * minutes), press Create, look at the preview, Share it (Android's share sheet: save to the gallery, send...). The ECG is cut from the
 * raw files on the phone ([loadRawWindow]), so it needs the raw recording to be on.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExportStripScreen(app: PolarApp, onBack: () -> Unit, modifier: Modifier = Modifier) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val zone = remember { ZoneId.systemDefault() }

    // Kept as plain numbers so that they survive a rotation: the day (epoch day) and the minute of the day.
    // Start: the last 2 minutes, to the full minute.
    var epochDay by rememberSaveable { mutableStateOf(LocalDate.now().toEpochDay()) }
    var fromMin by rememberSaveable { mutableStateOf((LocalTime.now().toSecondOfDay() / 60 - 2).coerceAtLeast(0)) }
    var toMin by rememberSaveable { mutableStateOf((LocalTime.now().toSecondOfDay() / 60).coerceAtLeast(1)) }
    var picking by rememberSaveable { mutableStateOf("") } // "", "day", "from", "to"
    var result by remember { mutableStateOf<StripResult>(StripResult.None) }

    val day = LocalDate.ofEpochDay(epochDay)
    fun utcMsOf(minuteOfDay: Int) = day.atTime(LocalTime.of(minuteOfDay / 60, minuteOfDay % 60)).atZone(zone).toInstant().toEpochMilli()
    val fromMs = utcMsOf(fromMin)
    val toMs = utcMsOf(toMin)
    val check = checkStripRange(fromMs, toMs)

    Column(
        modifier = modifier.padding(16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = onBack) { Text(stringResource(R.string.sum_back)) }
            Text(stringResource(R.string.strip_title), style = MaterialTheme.typography.titleLarge)
        }
        Text(stringResource(R.string.strip_hint), style = MaterialTheme.typography.bodyMedium)

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.strip_day), modifier = Modifier.padding(end = 4.dp))
            OutlinedButton(onClick = { picking = "day" }) { Text(dayText.format(day)) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.strip_from))
            OutlinedButton(onClick = { picking = "from" }) { Text(timeText.format(LocalTime.of(fromMin / 60, fromMin % 60))) }
            Text(stringResource(R.string.strip_to))
            OutlinedButton(onClick = { picking = "to" }) { Text(timeText.format(LocalTime.of(toMin / 60, toMin % 60))) }
        }
        when (check) {
            StripRange.OK -> Text(stringResource(R.string.strip_length, (toMs - fromMs) / 1000))
            StripRange.END_NOT_AFTER_START -> Text(stringResource(R.string.strip_err_order), color = MaterialTheme.colorScheme.error)
            StripRange.TOO_LONG -> Text(stringResource(R.string.strip_err_long), color = MaterialTheme.colorScheme.error)
        }

        Button(
            enabled = check == StripRange.OK && result !is StripResult.Working,
            onClick = {
                result = StripResult.Working
                scope.launch {
                    result = withContext(Dispatchers.IO) {
                        // the window is cut around the middle of the range; the heavy read is off the UI thread
                        val half = (toMs - fromMs) / 2
                        val window = runCatching { loadRawWindow(app.sessionsDir, fromMs + half, half) }.getOrNull()
                        if (window == null) StripResult.NoEcg else {
                            val marks = runCatching { loadMarks(app, fromMs, toMs) }.getOrDefault(emptyList())
                            val bitmap = renderStrip(window.ecg, fromMs, toMs, zone, marks)
                            StripResult.Done(bitmap, saveStrip(context, bitmap, fromMs, toMs - fromMs))
                        }
                    }
                }
            },
        ) { Text(stringResource(R.string.strip_create)) }

        when (val r = result) {
            StripResult.None -> {}
            StripResult.Working -> Text(stringResource(R.string.strip_working))
            StripResult.NoEcg -> Text(stringResource(R.string.strip_no_ecg), color = MaterialTheme.colorScheme.error)
            is StripResult.Done -> {
                Image(
                    bitmap = r.preview.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.FillWidth,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(onClick = { shareStrip(context, r.file) }) { Text(stringResource(R.string.strip_share)) }
            }
        }
    }

    when (picking) {
        "day" -> {
            val state = rememberDatePickerState(initialSelectedDateMillis = day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
            DatePickerDialog(
                onDismissRequest = { picking = "" },
                confirmButton = {
                    TextButton(enabled = state.selectedDateMillis != null, onClick = {
                        // the date picker speaks UTC midnight: read it back as a calendar day
                        state.selectedDateMillis?.let { epochDay = Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate().toEpochDay() }
                        picking = ""
                    }) { Text(stringResource(R.string.sum_ok)) }
                },
                dismissButton = { TextButton(onClick = { picking = "" }) { Text(stringResource(R.string.sum_cancel)) } },
            ) { DatePicker(state = state) }
        }
        "from", "to" -> {
            val current = if (picking == "from") fromMin else toMin
            val state = rememberTimePickerState(initialHour = current / 60, initialMinute = current % 60, is24Hour = true)
            AlertDialog(
                onDismissRequest = { picking = "" },
                confirmButton = {
                    TextButton(onClick = {
                        val minutes = state.hour * 60 + state.minute
                        if (picking == "from") fromMin = minutes else toMin = minutes
                        picking = ""
                    }) { Text(stringResource(R.string.sum_ok)) }
                },
                dismissButton = { TextButton(onClick = { picking = "" }) { Text(stringResource(R.string.sum_cancel)) } },
                text = { TimePicker(state = state) },
            )
        }
    }
}

/**
 * The beats to mark on the picture: S (also suppressed, SS) and V, as the summary counts them: the owner's current label wins over the
 * detector's class; a V the detector marked questionable (`vDoubt`) is left out unless the owner confirmed it. Blocking: off the UI thread.
 */
private fun loadMarks(app: PolarApp, fromMs: Long, toMs: Long): List<StripMark> {
    val labels = runBlocking { app.database.labelDao().currentBetween(fromMs, toMs) }.associate { it.beatUtcMs to it.label }
    return app.database.beatDao().beatsBetween(fromMs, toMs).mapNotNull { b ->
        val owner = labels[b.utcMs]?.takeIf { it in OwnerLabel.CLASSES } // "?" and undone ("") leave the detector's class
        val cls = owner ?: b.cls
        when {
            cls == OwnerLabel.PREMATURE || cls == OwnerLabel.SUPPRESSED -> StripMark(b.utcMs, "S")
            cls == OwnerLabel.VENTRICULAR && (owner != null || !b.vDoubt) -> StripMark(b.utcMs, "V")
            else -> null
        }
    }
}

/** Writes the picture into the cache folder the file provider shares (`exports/`), replacing the earlier strip picture. */
private fun saveStrip(context: Context, bitmap: Bitmap, fromMs: Long, lengthMs: Long): File {
    val dir = File(context.cacheDir, "exports").apply { mkdirs() }
    dir.listFiles { f -> f.name.startsWith("ecg_strip_") }?.forEach { it.delete() }
    val file = File(dir, stripFileName(fromMs, lengthMs))
    file.outputStream().buffered().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    return file
}

/** Opens Android's share sheet for the picture; the receiving app gets temporary read access. */
private fun shareStrip(context: Context, file: File) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    val send = Intent(Intent.ACTION_SEND)
        .setType("image/png")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}
