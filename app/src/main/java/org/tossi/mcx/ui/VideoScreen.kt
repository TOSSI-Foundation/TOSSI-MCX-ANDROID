// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.ui

import android.Manifest
import android.content.pm.PackageManager
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat

class VideoActions(
    val onBack: () -> Unit,
    val onJoin: (String) -> Unit,
    val onStart: (String) -> Unit,
    val onTransmit: (Boolean) -> Unit,
    val onLeave: () -> Unit,
    val onSurface: (android.view.Surface?) -> Unit,
    val onPreview: (android.view.Surface?) -> Unit = {},
    val onFlip: () -> Unit = {},
)

/** MCVideo: join or start a group's video call; in it, the transmitter's video, and the send-video button. */
@Composable
fun VideoScreen(state: VideoUi, actions: VideoActions, modifier: Modifier = Modifier) {
    BackHandler { actions.onBack() }
    Column(modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = actions.onBack) { Text("Back") }
            Text("Video", style = MaterialTheme.typography.titleLarge)
        }
        state.status?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        val call = state.call
        if (call == null) GroupPicker(state, actions) else InCall(state, call, actions)
    }
}

@Composable
private fun GroupPicker(state: VideoUi, actions: VideoActions) {
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!state.canJoin) Text("Go online to join a video call.", style = MaterialTheme.typography.bodyMedium)
        for (g in state.groups) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(g.name, style = MaterialTheme.typography.titleMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { actions.onJoin(g.uri) }, enabled = g.canJoin) { Text("Join video") }
                        OutlinedButton(onClick = { actions.onStart(g.uri) }, enabled = g.canJoin) { Text("Start video call") }
                    }
                }
            }
        }
    }
}

@Composable
private fun InCall(state: VideoUi, call: VideoCallUi, actions: VideoActions) {
    val context = LocalContext.current
    val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) actions.onTransmit(true)
    }
    Text("${call.label}: ${call.name}", style = MaterialTheme.typography.titleMedium)
    Text(
        when {
            call.sending -> "You are sending video"
            call.waiting -> "Asking to send..."
            call.transmitter != null -> "Watching ${call.transmitter}"
            else -> "Nobody is sending video"
        },
        style = MaterialTheme.typography.bodyLarge,
    )
    if (call.sending) {
        // this phone's own camera while it sends: the receivers' picture is not drawn here (it is not received back)
        androidx.compose.runtime.key("preview") {
            AndroidView(
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        // a size every camera can draw at (the encoder's): a free size may be refused by the camera
                        holder.setFixedSize(org.tossi.mcx.android.CameraVideoSource.WIDTH, org.tossi.mcx.android.CameraVideoSource.HEIGHT)
                        holder.addCallback(object : SurfaceHolder.Callback {
                            override fun surfaceCreated(h: SurfaceHolder) = actions.onPreview(h.surface)
                            override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {}
                            override fun surfaceDestroyed(h: SurfaceHolder) = actions.onPreview(null)
                        })
                    }
                },
                modifier = Modifier.fillMaxWidth().aspectRatio(4f / 3f),
            )
            DisposableEffect(Unit) { onDispose { actions.onPreview(null) } }
        }
    } else {
        androidx.compose.runtime.key("remote") {
            AndroidView(
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        holder.addCallback(object : SurfaceHolder.Callback {
                            override fun surfaceCreated(h: SurfaceHolder) = actions.onSurface(h.surface)
                            override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {}
                            override fun surfaceDestroyed(h: SurfaceHolder) = actions.onSurface(null)
                        })
                    }
                },
                modifier = Modifier.fillMaxWidth().aspectRatio(4f / 3f),
            )
            DisposableEffect(Unit) { onDispose { actions.onSurface(null) } }
        }
    }
    state.counters?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        Button(
            onClick = {
                when {
                    call.sending || call.waiting -> actions.onTransmit(false)
                    ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED ->
                        actions.onTransmit(true)
                    else -> askCamera.launch(Manifest.permission.CAMERA)
                }
            },
            colors = if (call.sending) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error) else ButtonDefaults.buttonColors(),
            modifier = Modifier.weight(1f),
        ) { Text(if (call.sending || call.waiting) "Stop sending" else "Send video") }
        OutlinedButton(onClick = actions.onLeave) { Text("Leave") }
    }
    if (call.sending && state.canFlip) {
        OutlinedButton(onClick = actions.onFlip, modifier = Modifier.fillMaxWidth()) { Text("Flip camera (front / back)") }
    }
}
