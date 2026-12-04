// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.tossi.mcx.core.McxClient

class MessagesActions(
    val onOpen: (String) -> Unit,
    val onBack: () -> Unit,
    val onSend: (String) -> Unit,
    val onAttach: (Uri) -> Unit,
    val onDownload: (String, Uri) -> Unit,
)

/** MCData: the conversations (groups and people), or the one open, with a text box and a file button. */
@Composable
fun MessagesScreen(state: MessagesUi, actions: MessagesActions, modifier: Modifier = Modifier) {
    BackHandler { actions.onBack() }
    val open = state.open
    if (open == null) ThreadList(state, actions, modifier) else Conversation(state, open, actions, modifier)
}

@Composable
private fun ThreadList(state: MessagesUi, actions: MessagesActions, modifier: Modifier) {
    Column(modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ScreenHeader("Messages", actions.onBack)
        state.status?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        if (state.threads.isEmpty()) {
            Text("No conversations yet: your groups and people appear here once you are online.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(state.threads, key = { it.id }) { t ->
                Card(Modifier.fillMaxWidth().clickable { actions.onOpen(t.id) }) {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(if (t.group) "Group" else "Person", style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary)
                            Text(t.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                fontWeight = if (t.unread > 0) FontWeight.Bold else FontWeight.Normal)
                            t.last?.let {
                                Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        if (t.unread > 0) Badge { Text("${t.unread}") }
                    }
                }
            }
        }
    }
}

@Composable
private fun Conversation(state: MessagesUi, open: ThreadItem, actions: MessagesActions, modifier: Modifier) {
    var text by rememberSaveable(open.id) { mutableStateOf("") }
    var saving by remember { mutableStateOf<String?>(null) } // the message whose file is being saved
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(actions.onAttach) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val id = saving
        saving = null
        if (uri != null && id != null) actions.onDownload(id, uri)
    }
    val list = rememberLazyListState()
    val focus = LocalFocusManager.current
    fun send() {
        if (state.canSend && text.isNotBlank()) {
            actions.onSend(text)
            text = ""
        }
    }
    LaunchedEffect(state.items.size) { if (state.items.isNotEmpty()) list.animateScrollToItem(state.items.size - 1) }
    // imePadding: the text box and Send stay above the keyboard (the window is edge to edge)
    Column(modifier.fillMaxSize().imePadding().padding(horizontal = 12.dp)) {
        ScreenHeader(open.name, actions.onBack)
        state.status?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth().pointerInput(Unit) { detectTapGestures { focus.clearFocus() } }, // a tap closes the keyboard
            state = list,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (state.items.isEmpty()) {
                item { Text("No messages yet. Type below, or send a file.", style = MaterialTheme.typography.bodyMedium) }
            }
            items(state.items, key = { it.id }) { m ->
                Bubble(m) {
                    saving = m.id
                    save.launch(m.fileName ?: "file")
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(onClick = { pick.launch(arrayOf("*/*")) }, enabled = state.canSend) { Text("File") }
            OutlinedTextField(
                value = text,
                onValueChange = { if (it.toByteArray().size <= McxClient.MAX_SDS_BYTES) text = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text("Message") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send), // the keyboard's own Send key
                keyboardActions = KeyboardActions(onSend = { send() }),
            )
            Button(onClick = { send() }, enabled = state.canSend && text.isNotBlank()) { Text("Send") }
        }
    }
}

@Composable
private fun Bubble(m: MessageItem, onSave: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (m.outgoing) Arrangement.End else Arrangement.Start) {
        Card(
            modifier = Modifier.widthIn(max = 300.dp),
            colors = CardDefaults.cardColors(
                containerColor = if (m.outgoing) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
            ),
        ) {
            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                m.sender?.let { Text(it, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold) }
                m.text?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
                m.fileName?.let { name ->
                    Text("File: $name" + (m.fileSize?.let { " ($it)" } ?: ""), style = MaterialTheme.typography.bodyMedium)
                    if (m.canDownload) TextButton(onClick = onSave) { Text("Save") }
                }
                Text(
                    listOfNotNull(m.time, m.status).joinToString("  "),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (m.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
