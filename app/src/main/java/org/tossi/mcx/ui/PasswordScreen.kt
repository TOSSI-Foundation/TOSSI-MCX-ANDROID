// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp

data class PasswordUi(val busy: Boolean = false, val error: String? = null)

/** Change password: the current one, the new one twice. Passwords live only in this screen's memory. */
@Composable
fun PasswordScreen(
    state: PasswordUi,
    onChange: (current: String, new: String, repeat: String) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var current by remember { mutableStateOf("") }
    var new by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    LaunchedEffect(state.error) {
        if (state.error != null) current = "" // a wrong current password is typed again; the new one stays
    }
    val canSubmit = !state.busy && current.isNotEmpty() && new.isNotEmpty() && repeat.isNotEmpty()
    Column(
        modifier = modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Change password", style = MaterialTheme.typography.headlineSmall)
        Text(
            "At least 8 characters. Your other phones will have to sign in with the new password.",
            style = MaterialTheme.typography.bodyMedium,
        )
        PasswordField("Current password", current, !state.busy, ImeAction.Next) { current = it }
        PasswordField("New password", new, !state.busy, ImeAction.Next) { new = it }
        PasswordField("Repeat new password", repeat, !state.busy, ImeAction.Done) { repeat = it }
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onChange(current, new, repeat) }, enabled = canSubmit) {
                if (state.busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) else Text("Change")
            }
            TextButton(onClick = onCancel, enabled = !state.busy) { Text("Cancel") }
        }
    }
}

/** A password field with its own Show / Hide button. */
@Composable
internal fun PasswordField(label: String, value: String, enabled: Boolean, ime: ImeAction, onValue: (String) -> Unit) {
    var show by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onValue,
        label = { Text(label) },
        singleLine = true,
        enabled = enabled,
        visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = { TextButton(onClick = { show = !show }, enabled = enabled) { Text(if (show) "Hide" else "Show") } },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ime),
        modifier = Modifier.fillMaxWidth(),
    )
}
