package dev.jdtech.jellyfin.plugins.ui.handoff

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.jdtech.jellyfin.plugins.contract.AuthHandoffQrData
import dev.jdtech.jellyfin.plugins.contract.AuthHandoffSpec
import dev.jdtech.jellyfin.plugins.contract.InteractionMode
import dev.jdtech.jellyfin.plugins.ui.PluginModalDialog
import java.net.URI

/**
 * Explicit Phone consent dialog shown after fetching `/handoff/spec` over SPKI-pinned TLS
 * from a TV or XR headset before opening the ephemeral WebView.
 */
@Composable
fun PluginAuthHandoffConsentDialog(
    qrData: AuthHandoffQrData,
    spec: AuthHandoffSpec,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val origin = runCatching {
        val u = URI(spec.url)
        "${u.scheme}://${u.host}"
    }.getOrDefault(spec.url)
    val domainsText = spec.allowUrls.take(6).joinToString(", ").ifBlank { origin }

    PluginModalDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = if (spec.mode == InteractionMode.CAPTCHA) {
                    "Complete Verification for ${spec.deviceName}"
                } else {
                    "Sign In for ${spec.deviceName}"
                },
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "A SpatialFin device on your local network is requesting ${spec.mode.name.lowercase()} assistance.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text("Device: ${spec.deviceName} (${qrData.ip})", fontWeight = FontWeight.Medium)
                Text("Plugin: ${spec.pluginName} (${spec.pluginId})")
                Text("Login Origin: $origin")
                Text(
                    text = "Captured Cookie Domains: $domainsText",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "Credentials are encrypted with an ephemeral TLS pin and transferred directly to ${spec.deviceName} without being stored on this phone.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            Button(onClick = onConfirm) { Text("Continue") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
