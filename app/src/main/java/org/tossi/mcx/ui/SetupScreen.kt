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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Which TOSSI Core MCX this phone uses: the setup code from the site's NMS (TOSSI Core, MCX), pasted or opened from its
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
        Column(Modifier.widthIn(max = 460.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            BrandHeader(
                if (state.current == null) "Connect this phone to your $PRODUCT_NAME"
                else "Connect this phone to another $PRODUCT_NAME",
            )
            Spacer(Modifier.height(28.dp))
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLowest),
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
            ) {
                Column(Modifier.padding(20.dp)) {
                    val confirm = state.confirmServer
                    if (confirm == null) {
                        Text("Setup code", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "In your NMS open TOSSI Core, MCX. Scan its QR code with this phone's camera, or copy its " +
                                "setup code and paste it here.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(12.dp))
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
                            Spacer(Modifier.height(12.dp))
                            ErrorBanner(it)
                        }
                        Spacer(Modifier.height(16.dp))
                        Button(
                            onClick = { onCheck(code) },
                            enabled = !state.busy && code.isNotBlank(),
                            modifier = Modifier.fillMaxWidth().height(52.dp),
                        ) { Text("Continue") }
                    } else {
                        Text("Connect to this server?", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(12.dp))
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            shape = MaterialTheme.shapes.small,
                        ) {
                            Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                                Text(confirm, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                                state.domain?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        Text(
                            "Only if this is your site's server: the app will trust it for sign-in, calls and messages.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        state.error?.let {
                            Spacer(Modifier.height(12.dp))
                            ErrorBanner(it)
                        }
                        Spacer(Modifier.height(16.dp))
                        Button(
                            onClick = { onConnect(code) },
                            enabled = !state.busy,
                            modifier = Modifier.fillMaxWidth().height(52.dp),
                        ) { Text("Connect") }
                        TextButton(onClick = onBack, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) {
                            Text("Not this server")
                        }
                    }
                }
            }
            if (state.current != null) {
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = onBack, enabled = !state.busy) { Text("Keep ${state.current}") }
            }
        }
    }
}
