package dev.jdtech.jellyfin.player.beam

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.jdtech.jellyfin.player.beam.glasses.GlassesVideoOutputTarget
import dev.jdtech.jellyfin.player.core.StereoModeDetector
import dev.jdtech.jellyfin.player.core.sync.AudioRouteSyncState
import dev.jdtech.jellyfin.player.core.sync.AudioSubtitleSyncController
import dev.jdtech.jellyfin.player.xr.StereoSubtitleDepthPolicy
import dev.spatialfin.glasses.GlassesCapabilities
import dev.spatialfin.glasses.GlassesDisplayMode
import dev.spatialfin.glasses.GlassesHardwareState
import dev.spatialfin.glasses.GlassesTintLevel
import dev.spatialfin.unified.SelectedExternalDisplay
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Capability-gated phone-side control dialog for external DisplayPort glasses playback
 * (`BeamPlayerDialog.GlassesControl`).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BeamGlassesControlSheet(
    attachedDisplay: SelectedExternalDisplay?,
    outputTarget: GlassesVideoOutputTarget,
    virtualScale: Float,
    isFullSbsActive: Boolean,
    audioRouteState: AudioRouteSyncState,
    onSetOutputTarget: (GlassesVideoOutputTarget) -> Unit,
    onSetVirtualScale: (Float) -> Unit,
    onEnterTouchpadBlackout: () -> Unit,
    onEnterPocketLock: () -> Unit,
    onOpenSyncDialog: () -> Unit,
    onDismiss: () -> Unit,
    extraControls: (@Composable () -> Unit)? = null,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("External Glasses") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // Connected display summary
                if (attachedDisplay != null) {
                    Text(
                        text = String.format(
                            Locale.US,
                            "Display: %dx%d @ %.0f Hz%s",
                            attachedDisplay.width,
                            attachedDisplay.height,
                            attachedDisplay.refreshRateHz,
                            if (attachedDisplay.isKnownSdrPanel) " · SDR Panel" else "",
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                } else {
                    Text(
                        text = "No external DisplayPort display attached.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                // Video output target toggle ("Video: Glasses / Phone")
                if (attachedDisplay != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "Video Output",
                            style = MaterialTheme.typography.labelLarge,
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            FilterChip(
                                selected = outputTarget == GlassesVideoOutputTarget.GLASSES,
                                onClick = { onSetOutputTarget(GlassesVideoOutputTarget.GLASSES) },
                                label = { Text("Video: Glasses") },
                            )
                            FilterChip(
                                selected = outputTarget == GlassesVideoOutputTarget.PHONE,
                                onClick = { onSetOutputTarget(GlassesVideoOutputTarget.PHONE) },
                                label = { Text("Video: Phone") },
                            )
                        }
                    }

                    // 2D Virtual Screen Scale (75% - 100%, zero-copy Tier 0)
                    val scalePct = (virtualScale.coerceIn(0.75f, 1.0f) * 100f).roundToInt()
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "Virtual Screen Scale",
                                style = MaterialTheme.typography.labelLarge,
                            )
                            Text(
                                text = if (isFullSbsActive) "Locked (3D)" else "$scalePct%",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        val clampedScale = virtualScale.coerceIn(0.75f, 1.0f)
                        val scaleSliderState = rememberSliderState(
                            value = clampedScale,
                            steps = 4, // 75%, 80%, 85%, 90%, 95%, 100%
                            trackRange = 0.75f..1.0f,
                        )
                        if (!scaleSliderState.isDragging) {
                            scaleSliderState.value = clampedScale
                        }
                        Slider(
                            state = scaleSliderState,
                            onValueChange = { raw ->
                                val clamped = raw.coerceIn(0.75f, 1.0f)
                                scaleSliderState.value = clamped
                                onSetVirtualScale(clamped)
                            },
                            enabled = !isFullSbsActive && outputTarget == GlassesVideoOutputTarget.GLASSES,
                        )
                    }

                    // Phone blackout touchpad & Pocket Lock triggers
                    if (outputTarget == GlassesVideoOutputTarget.GLASSES) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = {
                                    onDismiss()
                                    onEnterTouchpadBlackout()
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Touchpad")
                            }
                            Button(
                                onClick = {
                                    onDismiss()
                                    onEnterPocketLock()
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Pocket Lock")
                            }
                        }
                    }
                }

                HorizontalDivider()

                // Coarse audio-route lip-sync status or Split-A/V Theater Room badge
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Audio Lip-Sync Profile",
                        style = MaterialTheme.typography.labelLarge,
                    )
                    val syncSummary = if (audioRouteState.isSplitAvOwner) {
                        "Managed by Split-A/V Theater Room"
                    } else {
                        val signed = AudioSubtitleSyncController.formatSignedOffsetMs(
                            audioRouteState.currentOffsetMs,
                        )
                        "${audioRouteState.routeClass.displayLabel}: $signed"
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = syncSummary,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = {
                                onDismiss()
                                onOpenSyncDialog()
                            },
                        ) {
                            Text("Adjust")
                        }
                    }
                }

                if (extraControls != null) {
                    HorizontalDivider()
                    extraControls()
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Done")
            }
        },
    )
}

/**
 * Capability-gated XREAL Air USB HID controls embedded inside [BeamGlassesControlSheet].
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun BeamXrealHidControlsSection(
    hwState: GlassesHardwareState,
    capabilities: GlassesCapabilities,
    currentBrightness: Int?,
    currentTint: GlassesTintLevel?,
    manualTintOverride: GlassesTintLevel?,
    wearAutoPauseEnabled: Boolean,
    onSetBrightness: (Int) -> Unit,
    onSelectTint: (GlassesTintLevel?) -> Unit,
    onToggleWearAutoPause: (Boolean) -> Unit,
    onRetryPermission: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = "XREAL Air Hardware",
            style = MaterialTheme.typography.labelLarge,
        )
        Text(
            text = hwState.label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (hwState is GlassesHardwareState.PermissionRequired ||
            hwState is GlassesHardwareState.PermissionDenied
        ) {
            Button(
                onClick = onRetryPermission,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Grant / Retry XREAL Permission")
            }
        }

        if (capabilities.supportsBrightness && capabilities.maxBrightnessSteps > 0) {
            val maxStep = capabilities.maxBrightnessSteps
            val currentStep = (currentBrightness ?: (maxStep / 2)).coerceIn(0, maxStep)
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("OLED Brightness", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "${(currentStep * 100) / maxStep}%",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                key(maxStep) {
                    val brightnessSliderState = rememberSliderState(
                        value = currentStep.toFloat(),
                        steps = (maxStep - 1).coerceAtLeast(0),
                        trackRange = 0f..maxStep.toFloat(),
                    )
                    if (!brightnessSliderState.isDragging) {
                        brightnessSliderState.value = currentStep.toFloat()
                    }
                    Slider(
                        state = brightnessSliderState,
                        onValueChange = { raw ->
                            val step = raw.roundToInt().coerceIn(0, maxStep)
                            brightnessSliderState.value = step.toFloat()
                            onSetBrightness(step)
                        },
                    )
                }
            }
        }

        if (capabilities.supportsElectrochromicTint) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val activeLabel = manualTintOverride?.label ?: "Auto (${currentTint?.label ?: "Clear"})"
                Text(
                    text = "Lens Tint: $activeLabel",
                    style = MaterialTheme.typography.bodyMedium,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    FilterChip(
                        selected = manualTintOverride == null,
                        onClick = { onSelectTint(null) },
                        label = { Text("Auto") },
                    )
                    GlassesTintLevel.entries.forEach { level ->
                        FilterChip(
                            selected = manualTintOverride == level,
                            onClick = { onSelectTint(level) },
                            label = { Text(level.label) },
                        )
                    }
                }
            }
        }

        if (capabilities.supportsWearSensor) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Pause when glasses removed",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = "Pause-only after 1.5 s (never auto-resumes).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = wearAutoPauseEnabled,
                    onCheckedChange = onToggleWearAutoPause,
                )
            }
        }
    }
}

/**
 * Phase 3 stereo 3D layout override, session-ephemeral stereo subtitle depth slider (`0..5`),
 * and verified HPD display mode picker embedded inside [BeamGlassesControlSheet].
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun BeamGlassesStereoAndModeSection(
    detectedLayout: StereoModeDetector.StereoLayout,
    manualLayoutOverride: StereoModeDetector.StereoLayout?,
    isFullSbsActive: Boolean,
    stereoSubtitleDepthStep: Int,
    hpdModeSwitchEnabled: Boolean,
    verifiedModeKeys: Set<String>,
    isSplitAvActive: Boolean,
    onSelectLayoutOverride: (StereoModeDetector.StereoLayout?) -> Unit,
    onSetStereoSubtitleDepthStep: (Int) -> Unit,
    onRequestVerifiedMode: (GlassesDisplayMode) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = "3D Stereo Layout (${manualLayoutOverride?.label ?: "Auto: ${detectedLayout.label}"})",
            style = MaterialTheme.typography.labelLarge,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            FilterChip(
                selected = manualLayoutOverride == null,
                onClick = { onSelectLayoutOverride(null) },
                label = { Text("Auto") },
            )
            listOf(
                StereoModeDetector.StereoLayout.MONO,
                StereoModeDetector.StereoLayout.HALF_SBS,
                StereoModeDetector.StereoLayout.FULL_SBS,
                StereoModeDetector.StereoLayout.HALF_OU,
                StereoModeDetector.StereoLayout.FULL_OU,
            ).forEach { layout ->
                FilterChip(
                    selected = manualLayoutOverride == layout,
                    onClick = { onSelectLayoutOverride(layout) },
                    label = { Text(layout.label) },
                )
            }
        }

        if (isFullSbsActive) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("3D Subtitle Depth", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "${StereoSubtitleDepthPolicy.stepLabel(stereoSubtitleDepthStep)} ($stereoSubtitleDepthStep)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                val clampedStep = stereoSubtitleDepthStep.coerceIn(0, 5)
                val depthSliderState = rememberSliderState(
                    value = clampedStep.toFloat(),
                    steps = 4,
                    trackRange = 0f..5f,
                )
                if (!depthSliderState.isDragging) {
                    depthSliderState.value = clampedStep.toFloat()
                }
                Slider(
                    state = depthSliderState,
                    onValueChange = { raw ->
                        val step = raw.roundToInt().coerceIn(0, 5)
                        depthSliderState.value = step.toFloat()
                        onSetStereoSubtitleDepthStep(step)
                    },
                )
            }
        }

        if (hpdModeSwitchEnabled && verifiedModeKeys.isNotEmpty() && !isSplitAvActive) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "Verified Display Modes",
                    style = MaterialTheme.typography.labelLarge,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    val modes = buildList {
                        add(GlassesDisplayMode.MODE_2D_60)
                        verifiedModeKeys.mapNotNull(GlassesDisplayMode::fromKey)
                            .filterNot { it == GlassesDisplayMode.MODE_2D_60 }
                            .forEach(::add)
                    }
                    modes.forEach { mode ->
                        OutlinedButton(onClick = { onRequestVerifiedMode(mode) }) {
                            Text(mode.label)
                        }
                    }
                }
            }
        }
    }
}
