// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.tossi.mcx.android.PttMode

class PttButtonsActions(
    val onBack: () -> Unit,
    val onTeach: () -> Unit,
    val onRemove: (Int) -> Unit,
    val onMode: (PttMode) -> Unit,
    val onMediaButton: (Boolean) -> Unit,
    val onCancelTeach: () -> Unit = {},
)

/** This phone's PTT button: teach a key (the next one pressed), choose how it acts, and the headset button. */
@Composable
fun PttButtonsScreen(state: PttButtonsUi, actions: PttButtonsActions, modifier: Modifier = Modifier) {
    BackHandler { actions.onBack() }
    Column(
        modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = actions.onBack) { Text("Back") }
            Text("PTT button", style = MaterialTheme.typography.titleLarge)
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("A button on the phone", style = MaterialTheme.typography.titleMedium)
                Text("For phones with a real PTT side button (rugged phones), or a small Bluetooth button. " +
                    "Tap \"Teach a button\", then press that button once: from then on it talks for you while this app is open.",
                    style = MaterialTheme.typography.bodySmall)
                Text("Needs a real button press: it cannot be done from a remote screen.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (state.keys.isEmpty()) Text("No button taught yet.", style = MaterialTheme.typography.bodyMedium)
                for ((code, name) in state.keys) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                        TextButton(onClick = { actions.onRemove(code) }) { Text("Remove") }
                    }
                }
                if (state.teaching) {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("Waiting: press the phone's button now", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                            TextButton(onClick = actions.onCancelTeach) { Text("Cancel") }
                        }
                    }
                } else {
                    Button(onClick = actions.onTeach) { Text("Teach a button") }
                }
                Text("How the button works", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = state.mode == PttMode.Hold, onClick = { actions.onMode(PttMode.Hold) },
                        label = { Text("Hold to talk") })
                    FilterChip(selected = state.mode == PttMode.Toggle, onClick = { actions.onMode(PttMode.Toggle) },
                        label = { Text("Tap to start, tap to stop") })
                }
                Text(
                    if (state.mode == PttMode.Hold) "Talk while you hold the button; let go to stop (like a radio)."
                    else "One press starts talking, the next press stops.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        Card(Modifier.fillMaxWidth()) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Bluetooth headset button", style = MaterialTheme.typography.titleMedium)
                    Text("The play/pause or call button of a headset or speaker-mic: press to start talking, press again to stop. Works with the screen off. The voice goes through the headset.",
                        style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = state.mediaButton, onCheckedChange = actions.onMediaButton)
            }
        }
        if (state.vendorIntents > 0) {
            Text("This phone's own PTT key is also on (set by your organisation, ${state.vendorIntents} key events).",
                style = MaterialTheme.typography.bodySmall)
        }
    }
}
