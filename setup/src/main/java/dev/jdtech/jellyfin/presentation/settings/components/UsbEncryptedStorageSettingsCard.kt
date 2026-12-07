package dev.jdtech.jellyfin.presentation.settings.components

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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.jdtech.jellyfin.usb.UsbVolumeState
import dev.jdtech.jellyfin.usb.getUsbStorageEntryPoint
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private val USB_SETTINGS_LABEL_PRESETS = listOf(
    "SpatialFin USB",
    "Media Drive",
    "Travel USB",
    "Cinema Vault",
)

/**
 * Live USB-C Post-Quantum Encrypted Storage management card shared by XR Settings
 * and Beam (phone / foldable) Settings. Android TV uses its own Leanback-native card
 * in `TvSettingsPreferences.kt`.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UsbEncryptedStorageSettingsCard(
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val entryPoint = remember(context) {
        runCatching { getUsbStorageEntryPoint(context) }.getOrNull()
    } ?: return
    val usbVolumeManager = remember(entryPoint) { entryPoint.usbVolumeManager() }
    val usbCoordinator = remember(entryPoint) { entryPoint.usbVolumeLifecycleCoordinator() }
    val sessionCoordinator = remember(entryPoint) { entryPoint.sessionActivationCoordinator() }
    val usbState by usbVolumeManager.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    var showInitDialog by remember { mutableStateOf(false) }
    var initLabel by remember { mutableStateOf(USB_SETTINGS_LABEL_PRESETS.first()) }
    var initSetDefault by remember { mutableStateOf(true) }
    var initError by remember { mutableStateOf<String?>(null) }
    var pendingForgetVolumeId by remember { mutableStateOf<Pair<UUID, String>?>(null) }

    pendingForgetVolumeId?.let { (volId, volLabel) ->
        AlertDialog(
            onDismissRequest = { pendingForgetVolumeId = null },
            title = { Text("Forget \"$volLabel\"?") },
            text = {
                Text(
                    "SpatialFin will unmount this drive and clear its local download index from this device. Encrypted data already on the drive will no longer be auto-mounted unless re-initialized.",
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
                        pendingForgetVolumeId = null
                        scope.launch(Dispatchers.IO) { usbVolumeManager.forgetVolume(volId) }
                    },
                ) {
                    Text("Forget Drive", maxLines = 1, softWrap = false)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingForgetVolumeId = null }) {
                    Text("Cancel", maxLines = 1, softWrap = false)
                }
            },
        )
    }

    if (showInitDialog) {
        val isInitializing = usbState is UsbVolumeState.Initializing
        val isForgotten = usbState is UsbVolumeState.ForgottenDriveDetected
        val capacityBytes = when (val s = usbState) {
            is UsbVolumeState.UninitializedDrive -> s.capacityBytes
            is UsbVolumeState.ForgottenDriveDetected -> s.capacityBytes
            else -> 0L
        }
        val capLabel = if (capacityBytes > 0L) Formatter.formatShortFileSize(context, capacityBytes) else ""

        AlertDialog(
            onDismissRequest = { if (!isInitializing) showInitDialog = false },
            title = {
                Text(
                    if (isForgotten) "Re-initialize Forgotten USB Drive?"
                    else "Initialize Encrypted USB Drive",
                )
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (capLabel.isNotBlank()) {
                        Text(
                            text = "Capacity: $capLabel",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.WarningAmber,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.size(20.dp),
                            )
                            Text(
                                text = "All existing data on this USB drive will be permanently erased. The drive will be encrypted with Hybrid ML-KEM-1024 + X25519 keys bound exclusively to this device.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(
                            text = "Tip: Ignore any Android \"Unsupported USB drive — Format\" notification after encrypting. Formatting in Android erases your vault.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                    OutlinedTextField(
                        value = initLabel,
                        onValueChange = { initLabel = it.take(32) },
                        label = { Text("Drive label") },
                        singleLine = true,
                        enabled = !isInitializing,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        USB_SETTINGS_LABEL_PRESETS.forEach { preset ->
                            val selected = initLabel == preset
                            FilterChip(
                                selected = selected,
                                onClick = { if (!isInitializing) initLabel = preset },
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
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = initSetDefault,
                            onCheckedChange = { if (!isInitializing) initSetDefault = it },
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = "Default download target when plugged in",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    initError?.let { err ->
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (isInitializing) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            Text("Generating ML-KEM-1024 keys & formatting…", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = !isInitializing,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    onClick = {
                        val snap = sessionCoordinator.sessionState.value
                        val srvId = snap.activeServerId
                        val usrId = snap.activeUserId
                        if (srvId == null || usrId == null) {
                            initError = "Sign in to a Jellyfin server first."
                            return@Button
                        }
                        initError = null
                        scope.launch(Dispatchers.IO) {
                            runCatching {
                                usbVolumeManager.initializeAttachedDrive(
                                    label = initLabel.trim().ifBlank { "SpatialFin USB" },
                                    setAsDefault = initSetDefault,
                                    serverId = srvId,
                                    userId = usrId,
                                )
                            }.onSuccess {
                                showInitDialog = false
                            }.onFailure { t ->
                                initError = t.message ?: "USB initialization failed"
                            }
                        }
                    },
                ) {
                    Text(if (isInitializing) "Encrypting…" else "Erase & Encrypt", maxLines = 1, softWrap = false)
                }
            },
            dismissButton = {
                TextButton(enabled = !isInitializing, onClick = { showInitDialog = false }) {
                    Text("Cancel", maxLines = 1, softWrap = false)
                }
            },
        )
    }

    val (badgeLabel, badgeContainer, badgeContent, headerIcon) = when (val cur = usbState) {
        is UsbVolumeState.Mounted ->
            if (cur.rollbackWarning) {
                Quad("Rollback Warning", MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer, Icons.Rounded.WarningAmber)
            } else {
                Quad("Mounted · PQ", MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer, Icons.Rounded.EnhancedEncryption)
            }
        is UsbVolumeState.UninitializedDrive ->
            Quad("Ready to Encrypt", MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer, Icons.Rounded.Usb)
        is UsbVolumeState.ForgottenDriveDetected ->
            Quad("Forgotten Drive", MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer, Icons.Rounded.Usb)
        is UsbVolumeState.PermissionRequired ->
            Quad("Permission Needed", MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer, Icons.Rounded.Usb)
        is UsbVolumeState.LockedByAppLock ->
            Quad("Locked", MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer, Icons.Rounded.Lock)
        is UsbVolumeState.Initializing ->
            Quad("Encrypting…", MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer, Icons.Rounded.EnhancedEncryption)
        is UsbVolumeState.UnsupportedBridge,
        is UsbVolumeState.Error,
        -> Quad("Error", MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer, Icons.Rounded.WarningAmber)
        is UsbVolumeState.Disconnected ->
            Quad("Not Connected", MaterialTheme.colorScheme.surfaceContainerHighest, MaterialTheme.colorScheme.onSurfaceVariant, Icons.Rounded.Usb)
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = headerIcon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
                Text(
                    text = "USB-C Encrypted Drive",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = badgeContainer,
                ) {
                    Text(
                        text = badgeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = badgeContent,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }

            when (val cur = usbState) {
                is UsbVolumeState.Disconnected -> {
                    Text(
                        text = "Plug in a USB-C Mass Storage (BOT) thumb drive to encrypt and store offline Jellyfin downloads directly on USB.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FilledTonalButton(onClick = { usbCoordinator.scanConnectedDevices() }) {
                        Text("Scan USB Drives", maxLines = 1, softWrap = false)
                    }
                }
                is UsbVolumeState.PermissionRequired -> {
                    Text(
                        text = "USB drive detected (${cur.displayName}). Grant permission so SpatialFin can inspect or mount the drive.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = { usbCoordinator.scanConnectedDevices() }) {
                        Text("Grant USB Access", maxLines = 1, softWrap = false)
                    }
                }
                is UsbVolumeState.UninitializedDrive -> {
                    val cap = Formatter.formatShortFileSize(context, cur.capacityBytes)
                    Text(
                        text = "Uninitialized USB drive detected ($cap). Encrypt with Hybrid ML-KEM-1024 + X25519 to use it as your offline vault.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = { showInitDialog = true }) {
                        Text("Initialize & Encrypt", maxLines = 1, softWrap = false)
                    }
                }
                is UsbVolumeState.ForgottenDriveDetected -> {
                    val cap = Formatter.formatShortFileSize(context, cur.capacityBytes)
                    Text(
                        text = "Previously forgotten SpatialFin USB drive detected ($cap). Re-initialize to erase and start fresh.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = { showInitDialog = true }) {
                        Text("Re-initialize Drive", maxLines = 1, softWrap = false)
                    }
                }
                is UsbVolumeState.LockedByAppLock -> {
                    Text(
                        text = "Drive \"${cur.label ?: "SpatialFin USB"}\" stays locked while App Lock is active.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                is UsbVolumeState.Initializing -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text("Formatting \"${cur.label}\"…", style = MaterialTheme.typography.bodySmall)
                    }
                }
                is UsbVolumeState.Mounted -> {
                    val total = cur.usableCapacityBytes.coerceAtLeast(1L)
                    val used = (total - cur.usableFreeBytes).coerceIn(0L, total)
                    val usedFraction = (used.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                    val freeStr = Formatter.formatShortFileSize(context, cur.usableFreeBytes)
                    val totalStr = Formatter.formatShortFileSize(context, cur.usableCapacityBytes)

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = cur.label,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "$freeStr free of $totalStr",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                        LinearProgressIndicator(
                            progress = { usedFraction },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(999.dp)),
                        )
                        Text(
                            text = "ML-KEM-1024 + X25519 · AES-256-GCM",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (cur.rollbackWarning) {
                        Text(
                            text = "Warning: Metadata sequence is older than last mount (possible offline rollback).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilledTonalButton(
                            onClick = {
                                scope.launch(Dispatchers.IO) {
                                    usbVolumeManager.setDefaultTargetVolume(cur.volumeId)
                                }
                            },
                        ) {
                            Text("Set as Default", maxLines = 1, softWrap = false)
                        }
                        OutlinedButton(
                            onClick = {
                                scope.launch(Dispatchers.IO) { usbVolumeManager.safeEject() }
                            },
                        ) {
                            Text("Safe Eject", maxLines = 1, softWrap = false)
                        }
                        OutlinedButton(
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error,
                            ),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.55f)),
                            onClick = { pendingForgetVolumeId = cur.volumeId to cur.label },
                        ) {
                            Text("Forget Drive", maxLines = 1, softWrap = false)
                        }
                    }
                }
                is UsbVolumeState.UnsupportedBridge -> {
                    Text(
                        text = cur.reason,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                is UsbVolumeState.Error -> {
                    Text(
                        text = cur.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

private data class Quad<A, B, C, D>(
    val first: A,
    val second: B,
    val third: C,
    val fourth: D,
)
