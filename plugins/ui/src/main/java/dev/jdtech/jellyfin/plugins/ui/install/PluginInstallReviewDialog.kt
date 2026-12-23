package dev.jdtech.jellyfin.plugins.ui.install

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.jdtech.jellyfin.plugins.contract.PluginInstallPreview
import dev.jdtech.jellyfin.plugins.ui.PluginModalDialog

/**
 * Pure gating helper so unit tests can verify unsigned/security-diff consent rules
 * without depending on Compose hierarchy traversal.
 */
object PluginInstallReviewPolicy {
    fun requiresExplicitConsent(preview: PluginInstallPreview): Boolean =
        !preview.signatureVerified ||
            preview.requiresSecurityDiffReconsent ||
            preview.isWildcardAllowUrls ||
            preview.config.allowEval

    fun canConfirm(
        preview: PluginInstallPreview,
        userConsented: Boolean,
    ): Boolean = !requiresExplicitConsent(preview) || userConsented
}

@Composable
fun PluginInstallReviewDialog(
    preview: PluginInstallPreview,
    isCommitting: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (allowLanAccess: Boolean, consentUnsignedOrEval: Boolean) -> Unit,
) {
    var allowLanAccess by remember(preview.manifestUrl) {
        mutableStateOf(preview.existingTrust?.allowLanAccess ?: false)
    }
    var userConsented by remember(preview.manifestUrl) { mutableStateOf(false) }
    val needsConsent = PluginInstallReviewPolicy.requiresExplicitConsent(preview)
    val confirmEnabled = !isCommitting && PluginInstallReviewPolicy.canConfirm(preview, userConsented)

    PluginModalDialog(
        onDismissRequest = { if (!isCommitting) onDismiss() },
        title = {
            Text(
                text = if (preview.isUpdate) "Review Plugin Update" else "Review Third-Party Plugin",
                style = MaterialTheme.typography.headlineSmall,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = preview.config.name ?: preview.config.id ?: "Unnamed Plugin",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = buildString {
                        append("Version ${preview.config.version}")
                        preview.config.author?.takeIf { it.isNotBlank() }?.let { append(" • By $it") }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "Source: ${preview.canonicalManifestOrigin}",
                    style = MaterialTheme.typography.bodySmall,
                )

                val trustLabel = when {
                    preview.signatureVerified -> "Signature verified & public key pinned"
                    else -> "Unsigned plugin (no cryptographic signature)"
                }
                Surface(
                    color = if (preview.signatureVerified) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.errorContainer
                    },
                    shape = MaterialTheme.shapes.small,
                ) {
                    Text(
                        text = trustLabel,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (preview.signatureVerified) {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        } else {
                            MaterialTheme.colorScheme.onErrorContainer
                        },
                    )
                }

                if (preview.requiresSecurityDiffReconsent) {
                    Text(
                        text = "This update changes requested network domains, permissions, or signature metadata.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                if (preview.config.allowUrls.isNotEmpty()) {
                    Text(
                        text = "Allowed Domains",
                        style = MaterialTheme.typography.labelLarge,
                    )
                    val displayUrls = preview.config.allowUrls.take(8).joinToString(", ")
                    val suffix = if (preview.config.allowUrls.size > 8) " (+${preview.config.allowUrls.size - 8} more)" else ""
                    Text(
                        text = displayUrls + suffix,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (preview.isWildcardAllowUrls) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }

                if (preview.config.allowEval) {
                    Text(
                        text = "Notice: Manifest declares allowEval=true. Dynamic code execution remains disabled in SpatialFin's sandbox.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Spacer(Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(
                            text = "Allow local network (LAN) access",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = "Off by default. Enable only for self-hosted LAN instances.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = allowLanAccess,
                        onCheckedChange = { allowLanAccess = it },
                        enabled = !isCommitting,
                    )
                }

                if (needsConsent) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = userConsented,
                            onCheckedChange = { userConsented = it },
                            enabled = !isCommitting,
                        )
                        Text(
                            text = "I trust this third-party plugin and accept its declared permissions.",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(start = 6.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = confirmEnabled,
                onClick = { onConfirm(allowLanAccess, userConsented) },
            ) {
                Text(if (isCommitting) "Installing…" else if (preview.isUpdate) "Update" else "Install")
            }
        },
        dismissButton = {
            TextButton(enabled = !isCommitting, onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}
