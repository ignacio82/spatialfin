package dev.jdtech.jellyfin.plugins.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import dev.jdtech.jellyfin.plugins.contract.PluginUrlMatch

@Composable
fun PluginUrlRouterDialog(
    onDismiss: () -> Unit,
    onMatchSelected: (PluginUrlMatch) -> Unit,
    viewModel: PluginUrlRouterViewModel = hiltViewModel(),
) {
    val matches by viewModel.matches.collectAsState()
    val isMatching by viewModel.isMatching.collectAsState()
    var urlInput by remember { mutableStateOf("") }

    PluginModalDialog(
        onDismissRequest = onDismiss,
        title = { Text("Open URL with Plugin") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = urlInput,
                    onValueChange = { urlInput = it },
                    label = { Text("Video, Channel, or Playlist URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (isMatching) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                if (matches.isNotEmpty()) {
                    Text("Matching Plugins", style = MaterialTheme.typography.labelLarge)
                    matches.forEach { match ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onMatchSelected(match)
                                    onDismiss()
                                }
                                .padding(vertical = 8.dp, horizontal = 4.dp),
                        ) {
                            Text(match.pluginName, style = MaterialTheme.typography.titleSmall)
                            Text(
                                match.type.name.replace('_', ' '),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = urlInput.isNotBlank() && !isMatching,
                onClick = { viewModel.matchUrl(urlInput) },
            ) {
                Text("Find Plugin")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}
