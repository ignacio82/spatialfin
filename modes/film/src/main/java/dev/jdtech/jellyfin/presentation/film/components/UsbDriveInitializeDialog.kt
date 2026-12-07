package dev.jdtech.jellyfin.presentation.film.components

import android.text.format.Formatter
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.EnhancedEncryption
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.jdtech.jellyfin.usb.UsbVolumeState
import java.util.UUID

private val PRESET_DRIVE_LABELS = listOf(
    "SpatialFin USB",
    "Media Drive",
    "Travel USB",
    "Cinema Vault",
)

/**
 * Confirmation dialog for formatting an attached USB-C thumb drive with SpatialFin's
 * post-quantum encrypted (Hybrid ML-KEM-1024 + X25519 + AES-256-GCM) 4 MiB slab store.
 *
 * Uses a scrollable body so narrow cover screens and soft keyboards never clip controls.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UsbDriveInitializeDialog(
    deviceTitle: String,
    capacityBytes: Long,
    isForgottenDrive: Boolean,
    isInitializing: Boolean,
    errorMessage: String?,
    onConfirm: (label: String, setAsDefault: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var label by remember { mutableStateOf(PRESET_DRIVE_LABELS.first()) }
    var setAsDefault by remember { mutableStateOf(true) }
    val formattedCapacity = remember(capacityBytes) {
        if (capacityBytes > 0L) Formatter.formatShortFileSize(context, capacityBytes) else "Unknown size"
    }

    AlertDialog(
        onDismissRequest = { if (!isInitializing) onDismiss() },
        title = {
            Text(
                text = if (isForgottenDrive) {
                    "Re-initialize Forgotten USB Drive?"
                } else {
                    "Initialize Encrypted USB Drive"
                },
                style = MaterialTheme.typography.headlineSmall,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "$deviceTitle ($formattedCapacity)",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                )

                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.WarningAmber,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(20.dp),
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "All existing data on this USB drive will be permanently erased.",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                            Text(
                                text = "The drive will be encrypted with Hybrid ML-KEM-1024 + X25519 post-quantum keys bound exclusively to this device. It cannot be read on computers or other devices.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                }

                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(
                        text = "Tip: Android may show an \"Unsupported USB drive — Format\" notification after encrypting. Ignore or dismiss it — formatting in Android will erase your downloads.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                    )
                }

                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it.take(32) },
                    label = { Text("Drive label") },
                    singleLine = true,
                    enabled = !isInitializing,
                    modifier = Modifier.fillMaxWidth(),
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PRESET_DRIVE_LABELS.forEach { preset ->
                        val selected = label == preset
                        FilterChip(
                            selected = selected,
                            onClick = { if (!isInitializing) label = preset },
                            label = { Text(preset, maxLines = 1, softWrap = false) },
                            leadingIcon = if (selected) {
                                {
                                    Icon(
                                        imageVector = Icons.Rounded.Check,
                                        contentDescription = null,
                                        modifier = Modifier.size(FilterChipDefaults.IconSize),
                                    )
                                }
                            } else {
                                null
                            },
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Checkbox(
                        checked = setAsDefault,
                        onCheckedChange = { if (!isInitializing) setAsDefault = it },
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "Use as default download location when plugged in",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }

                if (!errorMessage.isNullOrBlank()) {
                    Text(
                        text = errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                if (isInitializing) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text(
                            text = "Generating ML-KEM-1024 keys & formatting drive…",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(label.trim().ifBlank { "SpatialFin USB" }, setAsDefault) },
                enabled = !isInitializing,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
            ) {
                Text(if (isInitializing) "Encrypting…" else "Erase & Encrypt", maxLines = 1, softWrap = false)
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !isInitializing,
            ) {
                Text("Cancel", maxLines = 1, softWrap = false)
            }
        },
    )
}

/**
 * Status banner for an attached USB-C encrypted drive on XR and Beam Downloads screens.
 * Renders nothing when [usbState] is [UsbVolumeState.Disconnected] unless [showWhenDisconnected] is true.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UsbStorageStatusBanner(
    usbState: UsbVolumeState,
    showWhenDisconnected: Boolean = false,
    onRequestPermission: () -> Unit = {},
    onOpenInitialize: () -> Unit = {},
    onSafeEject: () -> Unit = {},
    onForget: (UUID) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    if (usbState is UsbVolumeState.Disconnected && !showWhenDisconnected) return

    var pendingForget by remember { mutableStateOf<Pair<UUID, String>?>(null) }

    pendingForget?.let { (volId, volLabel) ->
        AlertDialog(
            onDismissRequest = { pendingForget = null },
            title = { Text("Forget \"$volLabel\"?") },
            text = {
                Text(
                    "SpatialFin will unmount this drive and remove its local download entries from this device. Re-plugging the drive will require re-initializing.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    onClick = {
                        pendingForget = null
                        onForget(volId)
                    },
                ) {
                    Text("Forget Drive", maxLines = 1, softWrap = false)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingForget = null }) {
                    Text("Cancel", maxLines = 1, softWrap = false)
                }
            },
        )
    }

    val isErrorState = usbState is UsbVolumeState.UnsupportedBridge ||
        usbState is UsbVolumeState.Error ||
        (usbState is UsbVolumeState.Mounted && usbState.rollbackWarning)

    val containerColor = when {
        isErrorState -> MaterialTheme.colorScheme.errorContainer
        usbState is UsbVolumeState.Mounted -> MaterialTheme.colorScheme.surfaceContainerHigh
        usbState is UsbVolumeState.UninitializedDrive ||
            usbState is UsbVolumeState.ForgottenDriveDetected ||
            usbState is UsbVolumeState.PermissionRequired ||
            usbState is UsbVolumeState.LockedByAppLock -> MaterialTheme.colorScheme.surfaceContainerHigh
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val contentColor = if (isErrorState) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val icon = when (usbState) {
        is UsbVolumeState.Mounted ->
            if (usbState.rollbackWarning) Icons.Rounded.WarningAmber else Icons.Rounded.EnhancedEncryption
        is UsbVolumeState.LockedByAppLock -> Icons.Rounded.Lock
        is UsbVolumeState.UnsupportedBridge, is UsbVolumeState.Error -> Icons.Rounded.WarningAmber
        else -> Icons.Rounded.Usb
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        border = BorderStroke(
            width = 1.dp,
            color = if (isErrorState) {
                MaterialTheme.colorScheme.error.copy(alpha = 0.45f)
            } else {
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
            },
        ),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (usbState) {
                is UsbVolumeState.Disconnected -> {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
                        Text(
                            text = "No encrypted USB drive connected",
                            style = MaterialTheme.typography.titleSmall,
                            color = contentColor,
                        )
                    }
                    Text(
                        text = "Plug in a USB-C thumb drive to store post-quantum encrypted offline downloads.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                is UsbVolumeState.PermissionRequired -> {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                        Text(
                            text = "USB Drive Detected: ${usbState.displayName}",
                            style = MaterialTheme.typography.titleSmall,
                            color = contentColor,
                        )
                    }
                    Text(
                        text = "Grant USB access so SpatialFin can inspect or mount this drive.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FilledTonalButton(onClick = onRequestPermission) {
                        Text("Grant USB Access", maxLines = 1, softWrap = false)
                    }
                }
                is UsbVolumeState.UninitializedDrive -> {
                    val title = listOfNotNull(usbState.descriptor.vendor, usbState.descriptor.product)
                        .filter { it.isNotBlank() }
                        .joinToString(" ")
                        .ifBlank { "USB Storage Drive" }
                    val cap = Formatter.formatShortFileSize(context, usbState.capacityBytes)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                        Text(
                            text = "New USB Drive: $title ($cap)",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = contentColor,
                        )
                    }
                    Text(
                        text = "Encrypt with Hybrid ML-KEM-1024 + X25519 to save offline downloads directly to USB.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = onOpenInitialize) {
                        Text("Initialize & Encrypt", maxLines = 1, softWrap = false)
                    }
                }
                is UsbVolumeState.ForgottenDriveDetected -> {
                    val cap = Formatter.formatShortFileSize(context, usbState.capacityBytes)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                        Text(
                            text = "Previously forgotten SpatialFin USB drive ($cap)",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = contentColor,
                        )
                    }
                    Text(
                        text = "Re-initialize to erase and start using this drive again.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = onOpenInitialize) {
                        Text("Re-initialize Drive", maxLines = 1, softWrap = false)
                    }
                }
                is UsbVolumeState.LockedByAppLock -> {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                        Text(
                            text = "Encrypted USB Locked: ${usbState.label ?: "SpatialFin USB"}",
                            style = MaterialTheme.typography.titleSmall,
                            color = contentColor,
                        )
                    }
                    Text(
                        text = "Unlock App Lock to mount and access downloads on this USB drive.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                is UsbVolumeState.Initializing -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text(
                            text = "Encrypting \"${usbState.label}\" with ML-KEM-1024…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = contentColor,
                        )
                    }
                }
                is UsbVolumeState.Mounted -> {
                    val total = usbState.usableCapacityBytes.coerceAtLeast(1L)
                    val used = (total - usbState.usableFreeBytes).coerceIn(0L, total)
                    val usedFraction = (used.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                    val freeStr = Formatter.formatShortFileSize(context, usbState.usableFreeBytes)
                    val totalStr = Formatter.formatShortFileSize(context, usbState.usableCapacityBytes)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = if (usbState.rollbackWarning) contentColor else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                        Text(
                            text = usbState.label,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = contentColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = if (usbState.rollbackWarning) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primaryContainer
                            },
                        ) {
                            Text(
                                text = if (usbState.rollbackWarning) "Rollback" else "PQ Encrypted",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (usbState.rollbackWarning) {
                                    MaterialTheme.colorScheme.onError
                                } else {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                },
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        LinearProgressIndicator(
                            progress = { usedFraction },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(999.dp)),
                        )
                        Text(
                            text = "$freeStr free of $totalStr",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isErrorState) contentColor else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    if (usbState.rollbackWarning) {
                        Text(
                            text = "Warning: Drive metadata appears older than last mount (possible offline rollback).",
                            style = MaterialTheme.typography.bodySmall,
                            color = contentColor,
                        )
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(onClick = onSafeEject) {
                            Text("Safe Eject", maxLines = 1, softWrap = false)
                        }
                        OutlinedButton(
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error,
                            ),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.55f)),
                            onClick = { pendingForget = usbState.volumeId to usbState.label },
                        ) {
                            Text("Forget Drive", maxLines = 1, softWrap = false)
                        }
                    }
                }
                is UsbVolumeState.UnsupportedBridge -> {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(icon, contentDescription = null, tint = contentColor, modifier = Modifier.size(20.dp))
                        Text(
                            text = "Unsupported USB-C Storage Bridge",
                            style = MaterialTheme.typography.titleSmall,
                            color = contentColor,
                        )
                    }
                    Text(
                        text = usbState.reason,
                        style = MaterialTheme.typography.bodySmall,
                        color = contentColor,
                    )
                }
                is UsbVolumeState.Error -> {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(icon, contentDescription = null, tint = contentColor, modifier = Modifier.size(20.dp))
                        Text(
                            text = "USB Storage Error",
                            style = MaterialTheme.typography.titleSmall,
                            color = contentColor,
                        )
                    }
                    Text(
                        text = usbState.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = contentColor,
                    )
                }
            }
        }
    }
}
