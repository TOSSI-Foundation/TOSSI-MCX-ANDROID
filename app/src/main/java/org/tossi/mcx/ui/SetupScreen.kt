// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * Which TossiCore MCX this phone uses: the setup code from the site's NMS (TOSSI Core, MCX), pasted or opened from its
 * QR code. Nothing is kept before the user confirms the server it names (a link can come from any app or page).
 */
@Composable
fun SetupScreen(
    state: SetupUi,
    onCheck: (code: String) -> Unit,
    onConnect: (code: String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var code by rememberSaveable { mutableStateOf(state.code) }
    LaunchedEffect(state.code) { if (state.code.isNotEmpty()) code = state.code } // a link opened from a QR code
    Column(
        modifier = modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("TossiCore MCX", style = MaterialTheme.typography.headlineMedium)
        Text(
            if (state.current == null) "Connect this phone to your TossiCore MCX" else "Connect this phone to another TossiCore MCX",
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.height(24.dp))
        Text(
            "In your NMS open TOSSI Core, MCX. Scan its QR code with this phone's camera, or copy its setup code and paste " +
                "it here.",
            style = MaterialTheme.typography.bodySmall,
        )
        Spacer(Modifier.height(16.dp))
        val confirm = state.confirmServer
        if (confirm == null) {
            OutlinedTextField(
                value = code,
                onValueChange = { code = it },
                label = { Text("Setup code") },
                minLines = 3,
                maxLines = 6,
                enabled = !state.busy,
                modifier = Modifier.fillMaxWidth(),
            )
            state.error?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            Spacer(Modifier.height(16.dp))
            Button(onClick = { onCheck(code) }, enabled = !state.busy && code.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
                Text("Continue")
            }
        } else {
            Text("Connect to $confirm?", style = MaterialTheme.typography.titleMedium)
            state.domain?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            Spacer(Modifier.height(8.dp))
            Text(
                "Only if this is your site's server: the app will trust it for sign-in, calls and messages.",
                style = MaterialTheme.typography.bodySmall,
            )
            state.error?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            Spacer(Modifier.height(16.dp))
            Button(onClick = { onConnect(code) }, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text("Connect") }
            TextButton(onClick = onBack, enabled = !state.busy) { Text("Not this server") }
        }
        if (state.current != null) {
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onBack, enabled = !state.busy) { Text("Keep ${state.current}") }
        }
    }
}
