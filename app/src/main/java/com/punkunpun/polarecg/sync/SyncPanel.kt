package com.punkunpun.polarecg.sync

import android.app.PendingIntent
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.punkunpun.polarecg.PolarApp
import com.punkunpun.polarecg.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private const val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"

/**
 * Asks Google for an access token for the app's own Drive files. One of three things happens: [onToken] (already allowed),
 * [onResolution] (Google needs to show its consent screen: launch this `PendingIntent`, then read the token with
 * `getAuthorizationResultFromIntent`) or [onError].
 */
private fun requestDriveToken(context: Context, onToken: (String) -> Unit, onResolution: (PendingIntent) -> Unit, onError: (String) -> Unit) {
    val request = AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(DRIVE_FILE_SCOPE))).build()
    Identity.getAuthorizationClient(context).authorize(request)
        .addOnSuccessListener { result ->
            val pending = result.pendingIntent
            val token = result.accessToken
            when {
                result.hasResolution() && pending != null -> onResolution(pending)
                token != null -> onToken(token)
                else -> onError("Google gave no access token")
            }
        }
        .addOnFailureListener { onError(it.message ?: it.toString()) }
}

/**
 * The **Sync** button of the connection panel (plan Phase 8): one manual sync with Google Drive per press, with a status line.
 * The screen stays on while it runs (`keepScreenOn`); leaving the app mid-way is safe, the next press continues.
 */
@Composable
fun SyncPanel(app: PolarApp, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var failed by remember { mutableStateOf(false) }

    val view = LocalView.current
    DisposableEffect(busy) {
        view.keepScreenOn = busy
        onDispose { view.keepScreenOn = false }
    }

    val finishWithError = { message: String -> busy = false; failed = true; status = message }
    val sync = { token: String ->
        scope.launch {
            try {
                val r = runDriveSync(app.sessionsDir, token) { status = it }
                failed = r.mismatches.isNotEmpty()
                status = context.getString(R.string.sync_done, r.uploaded, r.downloaded, r.skippedLive) +
                    (if (r.mismatches.isEmpty()) "" else "\n" + context.getString(R.string.sync_mismatch, r.mismatches.size, r.mismatches.first().file))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed = true
                status = context.getString(R.string.sync_failed, e.message ?: e.toString())
            } finally {
                busy = false
            }
        }
        Unit
    }
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val token = runCatching { Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(result.data!!).accessToken }.getOrNull()
        if (token != null) sync(token) else finishWithError(context.getString(R.string.sync_cancelled))
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp), modifier = modifier) {
        OutlinedButton(
            enabled = !busy,
            onClick = {
                busy = true
                failed = false
                status = context.getString(R.string.sync_signing_in)
                requestDriveToken(
                    context,
                    onToken = { sync(it) },
                    onResolution = { consent.launch(IntentSenderRequest.Builder(it).build()) },
                    onError = { finishWithError(context.getString(R.string.sync_failed, it)) },
                )
            },
        ) { Text(stringResource(R.string.sync_button)) }
        if (status.isNotEmpty()) {
            Text(status, color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
        }
    }
}
