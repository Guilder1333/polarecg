package com.punkunpun.polarecg.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.punkunpun.polarecg.MainActivity
import com.punkunpun.polarecg.PolarApp
import com.punkunpun.polarecg.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch

private const val CHANNEL_ID = "sync"
private const val NOTIFICATION_ID = 2 // 1 is the recording notification
private const val EXTRA_TOKEN = "token"

/** What the Sync button's status line shows. */
data class SyncState(val busy: Boolean = false, val text: String = "", val failed: Boolean = false)

/**
 * Runs one sync and the rebuild after it as a foreground service, so that leaving the screen or locking the phone does
 * not stop it. Started only by the Sync button; it stops itself when done and is not restarted if Android kills it
 * (the next press continues).
 */
class SyncService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    @OptIn(kotlinx.coroutines.FlowPreview::class) // sample()
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, notification(_state.value.text), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        val token = intent?.getStringExtra(EXTRA_TOKEN)
        if (job?.isActive == true) return START_NOT_STICKY
        if (token == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        // keeps the CPU running with the screen off; the timeout is only a safety net
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "polarecg:sync")
            .apply { acquire(6 * 60 * 60 * 1000L) }

        // at most one notification update a second: Android drops faster ones
        val updates = scope.launch {
            state.sample(1_000L).collect { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(it.text)) }
        }
        job = scope.launch {
            val app = application as PolarApp
            val progress = { text: String -> _state.value = SyncState(busy = true, text = text) }
            try {
                val rebuildState = RebuildState(app)
                val r = runDriveSync(app.sessionsDir, token, rebuildState::markPending, progress)
                // only after a complete sync, so that a half-downloaded session is not built
                val rebuilt = rebuildMissing(app, rebuildState, progress)
                // last, so that labels can be matched to the beats just built
                val labels = syncLabels(app, token, progress)
                val text = getString(R.string.sync_done, r.uploaded, r.downloaded, r.skippedLive) +
                    "\n" + getString(R.string.sync_rebuilt, rebuilt) +
                    "\n" + getString(R.string.sync_labels, labels.imported, labels.unmarked) +
                    (if (r.mismatches.isEmpty()) "" else "\n" + getString(R.string.sync_mismatch, r.mismatches.size, r.mismatches.first().file))
                _state.value = SyncState(text = text, failed = r.mismatches.isNotEmpty())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = SyncState(text = getString(R.string.sync_failed, e.message ?: e.toString()), failed = true)
            } finally {
                updates.cancel()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    /** Android limits `dataSync` services to some hours a day and calls this when the time is up. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        _state.value = SyncState(text = getString(R.string.sync_failed, "Android's time limit; press Sync again later"), failed = true)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        if (_state.value.busy) _state.value = SyncState(text = getString(R.string.sync_failed, "stopped"), failed = true)
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private fun notification(text: String): Notification {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL_ID, getString(R.string.sync_button), NotificationManager.IMPORTANCE_LOW))
        val openApp = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.sync_button))
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        private val _state = MutableStateFlow(SyncState())
        val state: StateFlow<SyncState> = _state.asStateFlow()

        /** Call while the app is visible, with a fresh Drive access token. */
        fun start(context: Context, token: String) {
            _state.value = SyncState(busy = true, text = "Starting...")
            ContextCompat.startForegroundService(context, Intent(context, SyncService::class.java).putExtra(EXTRA_TOKEN, token))
        }
    }
}
