package com.nousresearch.hermesmobile.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.nousresearch.hermesmobile.ConnectionEditState
import com.nousresearch.hermesmobile.R
import com.nousresearch.hermesmobile.data.ConnectionEdit
import com.nousresearch.hermesmobile.data.GatewayConfig
import com.nousresearch.hermesmobile.ui.components.HermesTextField

/**
 * Edit a saved connection (Tzvi 2026-11-24): name, address and port, the port its own prefilled field. Nothing is
 * saved until the new address answers as Hermes; Cancel leaves the connection as it was.
 */
@Composable
fun ConnectionEditDialog(
    config: GatewayConfig,
    state: ConnectionEditState,
    onSave: (label: String, address: String, port: String) -> Unit,
    onCancel: () -> Unit
) {
    val parts = remember(config.id) { ConnectionEdit.split(config.baseUrl) }
    var label by remember(config.id) { mutableStateOf(config.label) }
    var address by remember(config.id) { mutableStateOf(parts.address) }
    var port by remember(config.id) { mutableStateOf(parts.port) }
    val target = remember(address, port) { runCatching { ConnectionEdit.compose(address, port) }.getOrNull() }
    val changed = target != null && ConnectionEdit.addressChanged(config.baseUrl, target)
    val save: () -> Unit = { if (!state.busy) onSave(label, address, port) }

    AlertDialog(
        onDismissRequest = onCancel,
        icon = { Icon(Icons.Default.Edit, null) },
        title = { Text(stringResource(R.string.conn_edit_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                HermesTextField(label, { label = it }, stringResource(R.string.conn_edit_name),
                    placeholder = config.displayLabel, imeAction = ImeAction.Next)
                HermesTextField(address, { address = it }, stringResource(R.string.conn_edit_address),
                    placeholder = "http://100.107.44.104", imeAction = ImeAction.Next)
                OutlinedTextField(
                    value = port,
                    onValueChange = { v -> port = v.filter { it in '0'..'9' }.take(5) },
                    label = { Text(stringResource(R.string.conn_edit_port)) },
                    placeholder = { Text(if (address.trim().startsWith("https", ignoreCase = true)) "443" else "80") },
                    supportingText = { Text(stringResource(R.string.conn_edit_port_hint)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                    modifier = Modifier.fillMaxWidth()
                )
                if (target != null && changed) {
                    Text(stringResource(R.string.conn_edit_will_connect, target), style = MaterialTheme.typography.bodySmall)
                    Text(
                        stringResource(if (ConnectionEdit.keepsSignIn(config.baseUrl, target)) R.string.conn_edit_signin_kept else R.string.conn_edit_signin_again),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(stringResource(R.string.conn_edit_keeps_chats), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                state.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button(onClick = save, enabled = !state.busy && address.isNotBlank()) {
                if (state.busy) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.conn_edit_checking))
                } else Text(stringResource(R.string.conn_edit_save))
            }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.ui_19766ed6cc)) } }
    )
}

/** Under a connection just edited: what it was, and Undo. */
@Composable
fun ConnectionUndoLine(previous: GatewayConfig, current: GatewayConfig, onUndo: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(R.string.conn_edit_was, if (previous.baseUrl != current.baseUrl) previous.baseUrl else previous.displayLabel),
            Modifier.weight(1f, fill = false),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        TextButton(onClick = onUndo) {
            Icon(Icons.AutoMirrored.Filled.Undo, null, Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.conn_edit_undo))
        }
    }
}
