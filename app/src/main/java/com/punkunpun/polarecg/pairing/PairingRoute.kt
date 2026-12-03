package com.punkunpun.polarecg.pairing

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.punkunpun.polarecg.PolarApp
import com.punkunpun.polarecg.annotations.AnnotationBar
import com.punkunpun.polarecg.annotations.AnnotationKind

/**
 * The main screen: shows the H10 in use (chosen on the connection screen, read again each time this screen is shown), the
 * recording panel and the annotation buttons. See [ConnectionRoute] for scanning and choosing the strap.
 */
@Composable
fun PairingRoute(app: PolarApp, onOpenConnection: () -> Unit, onOpenDiagnostics: () -> Unit, onOpenLive: () -> Unit, onOpenSummary: () -> Unit, onOpenEvents: () -> Unit, onOpenBrowse: () -> Unit, onOpenExportStrip: () -> Unit, onOpenReplay: () -> Unit, onOpenBike: () -> Unit, onAnnotate: (AnnotationKind, Long) -> Unit, modifier: Modifier = Modifier) {
    PairingScreen(
        selectedDeviceId = app.deviceStore.deviceId,
        onOpenConnection = onOpenConnection,
        onOpenDiagnostics = onOpenDiagnostics,
        onOpenLive = onOpenLive,
        onOpenSummary = onOpenSummary,
        onOpenEvents = onOpenEvents,
        onOpenBrowse = onOpenBrowse,
        onOpenExportStrip = onOpenExportStrip,
        onOpenReplay = onOpenReplay,
        onOpenBike = onOpenBike,
        annotationPanel = {
            // recording (start/stop, state, raw switch), the Drive sync button and the action/event buttons
            val deviceId = app.deviceStore.deviceId
            if (deviceId != null) ConnectionTestPanel(app, deviceId)
            // Manual Drive sync (plan Phase 8): outside the strap panel, so a phone without a strap (the second phone) has it too.
            com.punkunpun.polarecg.sync.SyncPanel(app)
            AnnotationBar(app, onAnnotate)
        },
        modifier = modifier,
    )
}
