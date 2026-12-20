package dev.spatialfin.beam

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.EntryPointAccessors
import dev.jdtech.jellyfin.player.beam.BeamGlassesEntryPoint
import dev.jdtech.jellyfin.player.beam.glasses.GlassesDisplayState
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.spatialfin.glasses.GlassesDisplayMode
import dev.spatialfin.glasses.GlassesHardwareState
import dev.spatialfin.unified.ExternalDisplaySelector
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * External DisplayPort glasses settings category (`"external_glasses"`).
 *
 * Hidden on native glasses devices (e.g., XREAL Beam Pro).
 * Phase 1: DisplayPort orientation, 2D virtual scale, coarse audio-route lip-sync profiles.
 * Phase 2: Opt-in XREAL Air USB HID controls, permission retry, auto cinema dimming, wear-sensor pause.
 * Phase 3: HDR->SDR tone-mapping policy, opt-in HPD mode switching, out-of-band mode probing
 *          (`GlassesModeProbePresentation` + 10 s phone confirmation dialog), and verified modes management.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun BeamExternalGlassesSettingsSection(
    appPreferences: AppPreferences,
    prefsRevision: Int,
) {
    val context = LocalContext.current
    val hostActivity = context as? ComponentActivity
    val glassesEntryPoint = remember(context) {
        runCatching {
            EntryPointAccessors.fromApplication(
                context.applicationContext,
                BeamGlassesEntryPoint::class.java,
            )
        }.getOrNull()
    }
    val bridgeManager = remember(glassesEntryPoint) { glassesEntryPoint?.glassesBridgeManager() }
    val usbCoordinator = remember(glassesEntryPoint) { glassesEntryPoint?.glassesUsbPermissionCoordinator() }
    val displayStateMachine = remember(glassesEntryPoint) { glassesEntryPoint?.glassesDisplayStateMachine() }
    val displayManager = remember(context) {
        context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    }

    var liveExternalDisplay by remember {
        mutableStateOf(ExternalDisplaySelector.selectExternalPresentationDisplay(displayManager))
    }

    DisposableEffect(usbCoordinator, bridgeManager, displayManager, displayStateMachine) {
        usbCoordinator?.acquireReceiver()
        bridgeManager?.scanAttachedDevices(requestPermissionIfMissing = false)
        fun syncDisplay() {
            val selected = ExternalDisplaySelector.selectExternalPresentationDisplay(displayManager)
            liveExternalDisplay = selected
            val pid = bridgeManager?.capabilities?.value?.productId?.takeIf { it != 0 }
            displayStateMachine?.onExternalDisplayObserved(
                selected?.let { ExternalDisplaySelector.describe(it, pid) },
            )
        }
        syncDisplay()
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = syncDisplay()
            override fun onDisplayRemoved(displayId: Int) = syncDisplay()
            override fun onDisplayChanged(displayId: Int) = syncDisplay()
        }
        displayManager.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
        onDispose {
            displayManager.unregisterDisplayListener(listener)
            usbCoordinator?.releaseReceiver()
        }
    }

    var lockLandscapeMirroring by remember(prefsRevision) {
        mutableStateOf(appPreferences.getValue(appPreferences.glassesLockLandscapeMirroring))
    }
    var virtualScale by remember(prefsRevision) {
        mutableFloatStateOf(appPreferences.getValue(appPreferences.glassesVirtualScale).coerceIn(0.75f, 1.0f))
    }
    var routeProfilesJson by remember(prefsRevision) {
        mutableStateOf(appPreferences.getValue(appPreferences.audioRouteSyncProfilesJson))
    }
    var hidEnabled by remember(prefsRevision) {
        mutableStateOf(appPreferences.getValue(appPreferences.glassesHidEnabled))
    }
    var autoDim by remember(prefsRevision) {
        mutableStateOf(appPreferences.getValue(appPreferences.glassesAutoDim))
    }
    var wearAutoPause by remember(prefsRevision) {
        mutableStateOf(appPreferences.getValue(appPreferences.glassesWearAutoPause))
    }
    var forceSdrTonemap by remember(prefsRevision) {
        mutableStateOf(appPreferences.getValue(appPreferences.glassesForceSdrTonemap))
    }
    var hpdSwitchEnabled by remember(prefsRevision) {
        mutableStateOf(appPreferences.getValue(appPreferences.glassesHpdModeSwitchEnabled))
    }
    var verifiedModesRevision by remember(prefsRevision) { mutableStateOf(0) }

    val hwState = bridgeManager?.state?.collectAsStateWithLifecycle()?.value
        ?: GlassesHardwareState.GenericDisplayPort
    val hwCaps = bridgeManager?.capabilities?.collectAsStateWithLifecycle()?.value
    val displayState = displayStateMachine?.state?.collectAsStateWithLifecycle()?.value
        ?: GlassesDisplayState.PhoneOnly
    val lastHpdNotice = displayStateMachine?.lastNotice?.collectAsStateWithLifecycle()?.value

    // Out-of-band static test card presentation while VerifyingMode is active
    val verifyingState = displayState as? GlassesDisplayState.VerifyingMode
    DisposableEffect(verifyingState?.switchTxId, liveExternalDisplay, hostActivity) {
        val display = liveExternalDisplay
        val activity = hostActivity
        if (verifyingState == null || display == null || activity == null) {
            onDispose {}
        } else {
            val actualLabel = "${verifyingState.display.width}x${verifyingState.display.height} @ ${verifyingState.display.refreshRateHz.toInt()} Hz"
            val presentation = GlassesModeProbePresentation(
                context = context,
                display = display,
                lifecycleOwner = activity,
                savedStateRegistryOwner = activity,
                targetMode = verifyingState.targetMode,
                actualModeLabel = actualLabel,
            )
            val shown = runCatching { presentation.show(); true }.getOrDefault(false)
            onDispose {
                if (shown) runCatching { presentation.dismiss() }
            }
        }
    }

    if (verifyingState != null) {
        AlertDialog(
            onDismissRequest = { displayStateMachine?.revertPendingMode("Cancelled by user") },
            title = { Text("Keep ${verifyingState.targetMode.label}?") },
            text = {
                Text(
                    "Active mode: ${verifyingState.display.width}x${verifyingState.display.height} @ ${verifyingState.display.refreshRateHz.toInt()} Hz.\n\n" +
                        "Check your glasses lenses. Reverting automatically to 1080p 60 Hz in ${verifyingState.countdownSecondsRemaining}s unless you tap Keep Mode.",
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        displayStateMachine?.confirmPendingMode()
                        verifiedModesRevision++
                    },
                ) {
                    Text("Keep Mode")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        displayStateMachine?.revertPendingMode("Reverted by user")
                        verifiedModesRevision++
                    },
                ) {
                    Text("Revert Now")
                }
            },
        )
    }

    BeamSettingsSection(title = "External display & glasses") {
        // Phase 1: Mirroring landscape lock
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Lock landscape when mirroring",
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    text = "Keep phone browsing in portrait during Extended DisplayPort mode unless mirroring is enabled.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = lockLandscapeMirroring,
                onCheckedChange = { enabled ->
                    lockLandscapeMirroring = enabled
                    appPreferences.setValue(appPreferences.glassesLockLandscapeMirroring, enabled)
                },
            )
        }

        HorizontalDivider()

        // Phase 1: Default 2D virtual screen scale (75% - 100%, zero-copy Tier 0)
        val scalePct = (virtualScale * 100f).roundToInt()
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Default 2D virtual screen scale",
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    text = "$scalePct%",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Text(
                text = "Shrinks the projected 2D frame over pure black to keep subtitles and corners inside the optical sweet spot with zero GPU overhead.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val scaleSliderState = rememberSliderState(
                value = virtualScale,
                steps = 4,
                trackRange = 0.75f..1.0f,
            )
            if (!scaleSliderState.isDragging) {
                scaleSliderState.value = virtualScale
            }
            Slider(
                state = scaleSliderState,
                onValueChange = { value ->
                    val clamped = value.coerceIn(0.75f, 1.0f)
                    scaleSliderState.value = clamped
                    virtualScale = clamped
                    appPreferences.setValue(appPreferences.glassesVirtualScale, clamped)
                },
            )
        }

        HorizontalDivider()

        // Phase 1: Per-audio-route lip-sync profiles viewer & reset
        val routeEntries = remember(routeProfilesJson) { parseSavedRouteOffsets(routeProfilesJson) }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "Per-audio-route lip-sync profiles",
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                text = if (routeEntries.isEmpty()) {
                    "No custom offsets saved yet. Audio offsets adjusted in the player are remembered per route class (USB Audio, Bluetooth, Wired Headset, Speaker) and stay separate from Split-A/V Theater Audio."
                } else {
                    routeEntries.joinToString(" · ") { (label, ms) ->
                        val signed = if (ms > 0L) "+${ms} ms" else "${ms} ms"
                        "$label: $signed"
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (routeEntries.isNotEmpty()) {
                OutlinedButton(
                    onClick = {
                        routeProfilesJson = null
                        appPreferences.setValue(appPreferences.audioRouteSyncProfilesJson, null)
                    },
                ) {
                    Text("Reset saved lip-sync profiles")
                }
            }
        }

        HorizontalDivider()

        // Phase 3: HDR -> SDR Tone-Mapping Policy (confirmed required by Gate 3a for HDR10 PQ on yogi)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "HDR to SDR tone-mapping on glasses",
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                text = "Auto applies SDR tone-mapping on known SDR glasses (such as XREAL Air 2 Pro) even when the phone reports synthetic HDR support.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                listOf("auto" to "Auto", "on" to "Always On", "off" to "Off").forEach { (key, label) ->
                    FilterChip(
                        selected = forceSdrTonemap == key,
                        onClick = {
                            forceSdrTonemap = key
                            appPreferences.setValue(appPreferences.glassesForceSdrTonemap, key)
                        },
                        label = { Text(label) },
                    )
                }
            }
        }

        HorizontalDivider()

        // Phase 2: Opt-in XREAL Air USB HID Hardware Controls
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "XREAL Air USB hardware controls",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Text(
                        text = "Opt-in USB HID control for Air, Air 2, and Air 2 Pro (electrochromic dimming, OLED brightness, wear sensor). Generic DisplayPort glasses and XREAL One never prompt.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = hidEnabled,
                    onCheckedChange = { enabled ->
                        hidEnabled = enabled
                        appPreferences.setValue(appPreferences.glassesHidEnabled, enabled)
                        bridgeManager?.onHidOptInChanged(enabled)
                    },
                )
            }

            if (hidEnabled) {
                Text(
                    text = "Status: ${hwState.label}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )

                if (hwState is GlassesHardwareState.PermissionRequired ||
                    hwState is GlassesHardwareState.PermissionDenied
                ) {
                    Button(
                        onClick = { bridgeManager?.requestOrRetryPermission() },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Grant / Retry XREAL Permission")
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Auto electrochromic cinema dimming",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            text = "Darkens Air 2 Pro lenses during playback and clears them on pause, dialogs, or exit.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = autoDim,
                        onCheckedChange = { enabled ->
                            autoDim = enabled
                            appPreferences.setValue(appPreferences.glassesAutoDim, enabled)
                        },
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Pause when glasses are removed",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            text = "Opt-in pause-only after 1.5 s off-face (disabled in SyncPlay & Split-A/V; never auto-resumes).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = wearAutoPause,
                        onCheckedChange = { enabled ->
                            wearAutoPause = enabled
                            appPreferences.setValue(appPreferences.glassesWearAutoPause, enabled)
                        },
                    )
                }

                HorizontalDivider()

                // Phase 3: Opt-in HPD Display Mode Switching & Out-of-Band Probing
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "DisplayPort mode switching (72/120 Hz & 3D)",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            text = "Opt-in HID mode switching. Only modes verified below on this phone and firmware are used during playback; rejected modes roll back to 1080p 60 Hz automatically.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = hpdSwitchEnabled,
                        onCheckedChange = { enabled ->
                            hpdSwitchEnabled = enabled
                            appPreferences.setValue(appPreferences.glassesHpdModeSwitchEnabled, enabled)
                        },
                    )
                }

                if (hpdSwitchEnabled) {
                    val isConnected = bridgeManager?.isConnectionHealthy() == true && liveExternalDisplay != null
                    val verifiedModes = remember(verifiedModesRevision, hwCaps?.productId, hwCaps?.firmwareVersion) {
                        displayStateMachine?.verifiedModesForCurrentHost(
                            productId = hwCaps?.productId ?: 0,
                            firmwareVersion = hwCaps?.firmwareVersion.orEmpty(),
                        ).orEmpty()
                    }
                    val isBusy = displayState is GlassesDisplayState.ModeSwitchPending ||
                        displayState is GlassesDisplayState.RollbackPending

                    Text(
                        text = if (verifiedModes.isEmpty()) {
                            "Verified modes on this phone: 1920x1080@60 (default)"
                        } else {
                            "Verified modes: ${(setOf("1920x1080@60") + verifiedModes).joinToString(", ")}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    if (!lastHpdNotice.isNullOrBlank()) {
                        Text(
                            text = lastHpdNotice,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(
                            GlassesDisplayMode.MODE_2D_72 to "Test 72 Hz",
                            GlassesDisplayMode.MODE_2D_120 to "Test 120 Hz",
                            GlassesDisplayMode.MODE_3D_60 to "Test 3D Full-SBS",
                        ).forEach { (mode, label) ->
                            OutlinedButton(
                                enabled = isConnected && !isBusy,
                                onClick = {
                                    val bm = bridgeManager ?: return@OutlinedButton
                                    displayStateMachine?.beginModeSwitch(
                                        targetMode = mode,
                                        bridge = bm,
                                        requiresUserConfirmation = true,
                                    )
                                },
                            ) {
                                Text(label)
                            }
                        }
                        if (verifiedModes.isNotEmpty()) {
                            TextButton(
                                onClick = {
                                    displayStateMachine?.clearVerifiedModesForCurrentHost()
                                    verifiedModesRevision++
                                },
                            ) {
                                Text("Clear verified modes")
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun parseSavedRouteOffsets(raw: String?): List<Pair<String, Long>> {
    if (raw.isNullOrBlank()) return emptyList()
    return runCatching {
        val root = JSONObject(raw)
        val routes = root.optJSONObject("routes") ?: return emptyList()
        val ordered = listOf(
            "USB_AUDIO" to "USB Audio",
            "BLUETOOTH" to "Bluetooth",
            "WIRED_HEADSET" to "Wired Headset",
            "SPEAKER" to "Speaker",
        )
        ordered.mapNotNull { (key, label) ->
            if (routes.has(key) && !routes.isNull(key)) {
                label to routes.optLong(key, 0L)
            } else {
                null
            }
        }
    }.getOrDefault(emptyList())
}
