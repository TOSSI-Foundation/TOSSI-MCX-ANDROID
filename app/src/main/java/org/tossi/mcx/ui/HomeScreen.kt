// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/** Callbacks of the home screen: every one goes straight to the view model. */
class HomeActions(
    val onLeave: () -> Unit,
    val onPtt: (Boolean) -> Unit,
    val onGoOnline: () -> Unit,
    val onGoOffline: () -> Unit,
    val onSignOut: () -> Unit,
    val onRenew: () -> Unit,
    val onChangePassword: () -> Unit,
    val onBroadcastPtt: (Boolean) -> Unit = {},
    val onSos: () -> Unit = {},
    val onCallPerson: (String) -> Unit = {},
    val onListen: (String, Boolean) -> Unit = { _, _ -> },
    val onSelect: (String) -> Unit = {},
    val onSwitch: (String) -> Unit = {},
    val onLeaveGroup: (String) -> Unit = {},
    val onDismissCrash: () -> Unit = {},
    val onEndEmergency: (String) -> Unit = {},
    val onHideAlert: (String, String) -> Unit = { _, _ -> },
    val onMessages: () -> Unit = {},
    val onVideo: () -> Unit = {},
    val onPttButtons: () -> Unit = {},
    val onAllowBackground: () -> Unit = {},
    val onAllowFullScreen: () -> Unit = {},
)

/**
 * The phone as a radio. The cards scroll; the radio panel (talk group or call, PTT, SOS, Hang up) stays fixed below
 * them and is always there, so nothing the user needs in a call can scroll out of sight. A press on a button inside a
 * scrolling area is taken over by the scroll as soon as the finger moves a few pixels (seen live 2026-11-12: Floor
 * Request and Floor Release in the same millisecond): the PTT button is never inside one.
 */
@Composable
fun HomeScreen(state: HomeUi, actions: HomeActions, modifier: Modifier = Modifier) {
    Column(modifier = modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            state.lastCrash?.let { CrashCard(it, actions.onDismissCrash) }
            state.renew?.let { RenewCard(it, actions.onRenew) }
            if (state.alerts.isNotEmpty()) AlertsCard(state, actions)
            StatusCard(state, actions)
            if (state.backgroundLimited && !state.offline) BackgroundCard(actions.onAllowBackground)
            if (state.fullScreenBlocked && !state.offline) FullScreenCard(actions.onAllowFullScreen)
            if (state.elsewhere.isNotEmpty()) ElsewhereCard(state, actions)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = actions.onMessages, modifier = Modifier.weight(1f)) {
                    Text(if (state.unread > 0) "Messages (${state.unread})" else "Messages", maxLines = 1)
                }
                OutlinedButton(onClick = actions.onVideo, modifier = Modifier.weight(1f)) { Text("Video", maxLines = 1) }
                OutlinedButton(onClick = actions.onPttButtons, modifier = Modifier.weight(1f)) { Text("Buttons", maxLines = 1) }
            }
            GroupsCard(state, actions)
            if (state.contacts.isNotEmpty()) ContactsCard(state, actions)
        }
        RadioPanel(state, actions)
    }
}

/** A card in emergency red: tinted in both themes, its text readable on it. */
@Composable
private fun emergencyCardColors() =
    CardDefaults.cardColors(containerColor = EmergencyColors.container, contentColor = EmergencyColors.onContainer)

/** Why the app closed last time: a screenshot of this tells the developers where (no system log in the field). */
@Composable
private fun CrashCard(text: String, onDismiss: () -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("The app closed unexpectedly last time. A screenshot of this helps fix it:",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer)
            Text(text, style = MaterialTheme.typography.bodySmall, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onErrorContainer)
            TextButton(onClick = onDismiss) { Text("Dismiss") }
        }
    }
}

@Composable
private fun RenewCard(text: String, onRenew: () -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onErrorContainer)
            Button(onClick = onRenew) { Text("Sign in again") }
        }
    }
}

@Composable
private fun StatusCard(state: HomeUi, actions: HomeActions) {
    val light = when {
        state.registered -> TossiColors.Online
        state.offline -> TossiColors.Offline
        else -> TossiColors.Connecting // connecting, or retrying after a lost connection
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TossiLogo(size = 40.dp)
                Column(Modifier.weight(1f)) {
                    Text(PRODUCT_NAME, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatusDot(light)
                        Text(state.connection, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    }
                    Text("Signed in as ${state.identity}", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (state.offline) {
                    Button(onClick = actions.onGoOnline) { Text("Go online") }
                } else {
                    OutlinedButton(onClick = actions.onGoOffline) { Text("Go offline") }
                }
            }
            state.status?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
            state.notice?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary) }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = actions.onChangePassword) { Text("Password") }
                TextButton(onClick = actions.onSignOut) { Text("Sign out") }
            }
        }
    }
}

/** Android 14 shows the emergency screen over the lock screen only once the user allows it for this app. */
@Composable
private fun FullScreenCard(onAllow: () -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = emergencyCardColors()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Emergencies cannot take the whole screen yet: Android asks you to allow it.",
                style = MaterialTheme.typography.bodyMedium, color = EmergencyColors.onContainer)
            Button(onClick = onAllow, colors = ButtonDefaults.buttonColors(containerColor = EmergencyColors.Red, contentColor = Color.White)) {
                Text("Allow full-screen emergencies")
            }
        }
    }
}

/**
 * Broadcast, held like PTT (live 2026-11-12: a tap started a broadcast and let go of it in the same instant, so the
 * server ended it in 15 ms): held, a broadcast on the talk group, only this user talks; let go, it is over. Tap mode:
 * tap to start, tap to stop.
 */
@Composable
private fun BroadcastButton(enabled: Boolean, tapMode: Boolean, onPress: (Boolean) -> Unit) {
    val press by rememberUpdatedState(onPress)
    var held by remember { mutableStateOf(false) }
    DisposableEffect(Unit) { onDispose { if (held) press(false) } }
    Box(
        Modifier
            .fillMaxWidth()
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(20.dp))
            .background(
                when {
                    !enabled -> MaterialTheme.colorScheme.surfaceVariant
                    held -> PttColors.Talking
                    else -> MaterialTheme.colorScheme.secondaryContainer
                },
            )
            .semantics {
                role = Role.Button
                contentDescription = "Broadcast to the talk group, press and hold"
            }
            .pointerInput(enabled, tapMode) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false).consume()
                    if (tapMode) {
                        do {
                            val event = awaitPointerEvent()
                            event.changes.forEach { it.consume() }
                        } while (event.changes.any { it.pressed })
                        held = !held
                        press(held)
                        return@awaitEachGesture
                    }
                    held = true
                    press(true)
                    try {
                        do {
                            val event = awaitPointerEvent()
                            event.changes.forEach { it.consume() }
                        } while (event.changes.any { it.pressed })
                    } finally {
                        held = false
                        press(false)
                    }
                }
            }
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            if (held) "BROADCASTING" else if (tapMode) "Broadcast\n(tap)" else "Broadcast\n(hold)",
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            color = if (held) Color.White else MaterialTheme.colorScheme.onSecondaryContainer,
        )
    }
}

/** Android's battery saving may hold the app back with the screen off: calls would then not reach the phone. */
@Composable
private fun BackgroundCard(onAllow: () -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Calls may not reach this phone with the screen off: Android limits the app in the background.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onTertiaryContainer)
            Button(onClick = onAllow) { Text("Allow in the background") }
        }
    }
}

/**
 * Emergency alerts, the latest first. This user's own emergency: End emergency (asks first). Someone else's: Join its
 * call, or Hide it from this phone. An ended one goes by itself after two minutes.
 */
@Composable
private fun AlertsCard(state: HomeUi, actions: HomeActions) {
    var ending by remember { mutableStateOf<AlertUi?>(null) }
    Card(Modifier.fillMaxWidth(), colors = emergencyCardColors()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            state.alerts.take(3).forEach {
                Text(it.text, color = if (it.active) EmergencyColors.onContainer else EmergencyColors.muted,
                    fontWeight = if (it.active) FontWeight.Bold else FontWeight.Normal, style = MaterialTheme.typography.bodyMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (it.mine && it.active) {
                        Button(
                            onClick = { ending = it },
                            colors = ButtonDefaults.buttonColors(containerColor = EmergencyColors.Red, contentColor = Color.White),
                        ) { Text("End emergency") }
                    }
                    if (it.canJoin) {
                        Button(
                            onClick = { actions.onSwitch(it.groupUri) },
                            colors = ButtonDefaults.buttonColors(containerColor = EmergencyColors.Red, contentColor = Color.White),
                        ) { Text("Join") }
                    }
                    if (!(it.mine && it.active)) {
                        TextButton(onClick = { actions.onHideAlert(it.groupUri, it.from) }) { Text("Hide") }
                    }
                }
            }
        }
    }
    ending?.let { a ->
        AlertDialog(
            onDismissRequest = { ending = null },
            title = { Text("End your emergency?") },
            text = { Text("Everyone in the group sees it ended, and the emergency call becomes a normal call.") },
            confirmButton = {
                Button(onClick = { ending = null; actions.onEndEmergency(a.groupUri) }) { Text("End emergency") }
            },
            dismissButton = { TextButton(onClick = { ending = null }) { Text("Keep it") } },
        )
    }
}

/** Calls going on in other groups while this phone is in one: the user may switch (the one left is offered again). */
@Composable
private fun ElsewhereCard(state: HomeUi, actions: HomeActions) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text("Also going on", style = MaterialTheme.typography.titleSmall)
            state.elsewhere.forEach { e ->
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(e.text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                        color = if (e.emergency) EmergencyColors.onContainer else MaterialTheme.colorScheme.onSecondaryContainer,
                        fontWeight = if (e.emergency) FontWeight.Bold else FontWeight.Normal)
                    Button(onClick = { actions.onSwitch(e.groupUri) }) { Text("Switch") }
                }
            }
        }
    }
}

/**
 * The groups: a tap on a row makes it the talk group (where an idle PTT press talks, like a radio's channel knob; the
 * round button shows which). Leave stops this phone hearing the group (its calls do not ring here; in its call, it
 * hangs up); Rejoin listens again. Who is a member of which group stays the administrator's.
 */
@Composable
private fun GroupsCard(state: HomeUi, actions: HomeActions) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text("Groups", style = MaterialTheme.typography.titleMedium)
            Text("Tap a group to talk on it. You hear every group you have not left, even with the app closed.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (state.groups.isEmpty()) Text("No groups yet: your administrator adds you to groups.", style = MaterialTheme.typography.bodyMedium)
            state.groups.forEachIndexed { i, g ->
                if (i > 0) HorizontalDivider()
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { actions.onSelect(g.uri) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = g.selected, onClick = { actions.onSelect(g.uri) })
                    Column(Modifier.weight(1f)) {
                        Text(g.name, style = MaterialTheme.typography.bodyLarge,
                            fontWeight = if (g.selected) FontWeight.Bold else FontWeight.Normal)
                        Text(
                            listOfNotNull(
                                "Talk group".takeIf { g.selected },
                                "In this call".takeIf { g.joined },
                                if (g.listening) "Listening" else "Left: you do not hear its calls",
                            ).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (g.listening) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (g.listening) {
                        OutlinedButton(onClick = { actions.onLeaveGroup(g.uri) }) { Text("Leave") }
                    } else {
                        Button(onClick = { actions.onListen(g.uri, true) }) { Text("Rejoin") }
                    }
                }
            }
        }
    }
}

@Composable
private fun ContactsCard(state: HomeUi, actions: HomeActions) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text("People", style = MaterialTheme.typography.titleMedium)
            state.contacts.forEachIndexed { i, c ->
                if (i > 0) HorizontalDivider()
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(c.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    OutlinedButton(onClick = { actions.onCallPerson(c.uri) }, enabled = c.canCall) { Text("Private call") }
                }
            }
        }
    }
}

/** What the PTT button shows and does: pressable or not, this user talking, waiting for the floor. */
private data class PttVisual(val enabled: Boolean, val talking: Boolean, val waiting: Boolean, val listenOnly: Boolean = false)

/**
 * The radio: the call this phone is in (its group, who talks, the floor) or, with none, the talk group an idle press
 * talks on; the PTT button; SOS, always; Hang up while in a call. The PTT button keeps its place in both cases, so a
 * press that starts a call is not cut when the call comes up.
 */
@Composable
private fun RadioPanel(state: HomeUi, actions: HomeActions) {
    // a remote screen (a browser on a phone farm) or a gloved hand cannot always hold: tap mode latches instead
    var tapMode by rememberSaveable { mutableStateOf(false) }
    val call = state.call
    val ptt = if (call != null) PttVisual(call.pttEnabled, call.talking, call.waiting, call.listenOnly)
    else PttVisual(state.idlePttEnabled, talking = false, waiting = false)
    Card(
        Modifier.fillMaxWidth(),
        colors = if (call?.emergency == true) emergencyCardColors() else CardDefaults.cardColors(),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (call != null) {
                Text(call.kindLabel, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold,
                    color = if (call.emergency) EmergencyColors.onContainer else MaterialTheme.colorScheme.primary)
                Text(call.groupName, style = MaterialTheme.typography.titleLarge)
                call.caller?.let { Text("Started by $it", style = MaterialTheme.typography.bodySmall) }
                Text(
                    when {
                        call.listenOnly -> call.talker?.let { "Broadcast from $it" } ?: "Listening to a broadcast"
                        call.talker != null && call.talker != "You" -> "Talking: ${call.talker}"
                        else -> call.floor
                    },
                    style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold,
                )
                call.queue?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            } else {
                Text("Talk group (tap another group above to talk on it)", style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary, textAlign = TextAlign.Center)
                Text(state.talkGroup ?: "No group", style = MaterialTheme.typography.titleLarge)
                Text(
                    when {
                        state.idlePttEnabled -> "Press to talk: everyone listening to it hears you"
                        !state.registered -> "Not connected"
                        state.talkGroup == null -> "No group to talk on"
                        else -> "Allow the microphone to talk"
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                PttButton(ptt, tapMode, actions.onPtt)
                Column(Modifier.width(112.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SosButton(enabled = state.canSos, inCall = call != null, group = call?.groupName ?: state.talkGroup, onSos = actions.onSos)
                    if (call != null) {
                        OutlinedButton(onClick = actions.onLeave, modifier = Modifier.fillMaxWidth()) { Text("Hang up") }
                    } else {
                        BroadcastButton(state.idlePttEnabled, tapMode, actions.onBroadcastPtt)
                    }
                }
            }
            PttModeSwitch(tapMode, enabled = !ptt.talking && !ptt.waiting) { tapMode = it }
        }
    }
}

/**
 * SOS: a tap asks to confirm, and only the confirmation sends it (a pocket or a slip does not raise an emergency, and
 * a gloved hand or a remote screen that cannot hold a button still can). In a call it raises that call; else it
 * starts an emergency call on the talk group. Either way the group gets an emergency alert.
 */
@Composable
private fun SosButton(enabled: Boolean, inCall: Boolean, group: String?, onSos: () -> Unit) {
    var asking by remember { mutableStateOf(false) }
    Button(
        onClick = { asking = true },
        enabled = enabled,
        colors = ButtonDefaults.buttonColors(containerColor = EmergencyColors.Red, contentColor = Color.White),
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentDescription = "Emergency: asks to confirm" },
    ) { Text("SOS", fontWeight = FontWeight.Bold) }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text("Send an emergency?") },
            text = {
                Text(
                    if (inCall) "This call becomes an emergency call: your PTT goes before everyone else's, and ${group ?: "the group"} gets an emergency alert."
                    else "${group ?: "Your group"} gets an emergency alert and an emergency call starts: your PTT goes before everyone else's.",
                )
            },
            confirmButton = {
                Button(
                    onClick = { asking = false; onSos() },
                    colors = ButtonDefaults.buttonColors(containerColor = EmergencyColors.Red, contentColor = Color.White),
                ) { Text("Send emergency") }
            },
            dismissButton = { TextButton(onClick = { asking = false }) { Text("Cancel") } },
        )
    }
}

/** Hold to talk (the default) or tap to talk: tap once to take the floor, again to give it back. */
@Composable
private fun PttModeSwitch(tapMode: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Hold to talk", style = MaterialTheme.typography.bodySmall)
        Switch(checked = tapMode, onCheckedChange = onChange, enabled = enabled)
        Text("Tap to talk", style = MaterialTheme.typography.bodySmall)
    }
}

/**
 * Hold mode: press asks for the floor, release (or the button going away) lets go of it.
 * Tap mode: a tap asks for the floor, the next tap lets go; the latch drops by itself when the floor ends from the
 * server's side (denied, revoked, the stop-talking timer), so the next tap asks again.
 * With no call, a press starts one on the talk group (the service does), and the press holds on as it comes up.
 */
@Composable
private fun PttButton(ptt: PttVisual, tapMode: Boolean, onPtt: (Boolean) -> Unit) {
    val press by rememberUpdatedState(onPtt)
    val haptics = LocalHapticFeedback.current
    val usable = ptt.enabled && !ptt.listenOnly
    var latched by remember { mutableStateOf(false) }
    LaunchedEffect(ptt.talking, ptt.waiting) { // runs on a change only: not between the tap and Pending Request
        if (!ptt.talking && !ptt.waiting) latched = false
    }
    DisposableEffect(Unit) {
        onDispose { if (latched) press(false) } // the screen went away while latched
    }
    val color = when {
        !usable -> MaterialTheme.colorScheme.surfaceVariant
        ptt.talking -> PttColors.Talking
        ptt.waiting -> PttColors.Waiting
        else -> PttColors.Idle
    }
    Box(
        modifier = Modifier
            .size(150.dp)
            .clip(CircleShape)
            .background(color)
            .semantics {
                role = Role.Button
                contentDescription = "Push to talk, press and hold"
            }
            .pointerInput(usable, tapMode) {
                if (!usable) return@pointerInput
                // Held = talking, for as long as any finger stays down, wherever it slides. Every event of the gesture
                // is consumed here, so no other gesture (a scroll, a drawer) can take the touch and end the press.
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false).consume()
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    if (tapMode) {
                        do {
                            val event = awaitPointerEvent()
                            event.changes.forEach { it.consume() }
                        } while (event.changes.any { it.pressed })
                        latched = !latched // the finger is up: one tap, one toggle
                        press(latched)
                        return@awaitEachGesture
                    }
                    press(true)
                    try {
                        do {
                            val event = awaitPointerEvent()
                            event.changes.forEach { it.consume() }
                        } while (event.changes.any { it.pressed })
                    } finally {
                        press(false) // released, or the button went away (screen left)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = when {
                ptt.listenOnly -> "LISTEN\nONLY"
                !ptt.enabled -> "PTT\nunavailable"
                ptt.talking -> if (tapMode) "TALKING\ntap to stop" else "TALKING"
                ptt.waiting -> "WAIT"
                tapMode -> "TAP\nTO TALK"
                else -> "PUSH\nTO TALK"
            },
            color = if (usable) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
    }
}
