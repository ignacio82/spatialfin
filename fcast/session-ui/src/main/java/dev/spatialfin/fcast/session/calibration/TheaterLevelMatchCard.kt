package dev.spatialfin.fcast.session.calibration

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.util.Locale

/**
 * Modular Compose card for Guided Auto Speaker Level-Matching (`trim_db` calibration) inside
 * [TheaterCalibrationScreen].
 */
@Composable
fun TheaterLevelMatchCard(
    state: TheaterCalibrationViewModel.UiState,
    onStart: () -> Unit,
    onCancel: () -> Unit,
    onApplyTrims: () -> Unit,
    onRevertTrims: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val nonLfeCount = state.roomProfile?.speakers
        ?.map { it.role.trim().uppercase(Locale.US) }
        ?.filter { it.isNotEmpty() && !it.startsWith("LFE") }
        ?.distinct()
        ?.size
        ?: 0

    Surface(
        shape = RoundedCornerShape(20.dp),
        tonalElevation = 1.dp,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "Auto Speaker Level-Matching",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "Hold this device at your main listening position (MLP). Plays 500 Hz – 2 kHz band-limited pink noise across each non-LFE speaker and computes cut-only trim_db corrections ([-12.0, 0.0] dB).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (!state.levelMatchSupported) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "Upgrade spatialfin-avr to enable band-limited Auto Speaker Level-Matching (server did not advertise level_match_bandlimited).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            } else if (nonLfeCount < 2) {
                Text(
                    text = "Assign at least 2 non-LFE speakers to run Auto Level-Matching.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    enabled = state.levelMatchSupported &&
                        nonLfeCount >= 2 &&
                        !state.levelMatchRunning &&
                        !state.lipSyncRunning &&
                        !state.sweepInProgress,
                    onClick = onStart,
                    modifier = Modifier.weight(1f),
                ) {
                    if (state.levelMatchRunning) {
                        CircularProgressIndicator(
                            modifier = Modifier.height(18.dp).width(18.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(
                        if (state.levelMatchRunning) {
                            val roleLabel = state.levelMatchProgressRole
                            if (roleLabel != null) "Measuring $roleLabel…" else "Measuring Ambient…"
                        } else {
                            "Start Auto Level-Match"
                        },
                    )
                }
                if (state.levelMatchRunning) {
                    OutlinedButton(onClick = onCancel) {
                        Text("Cancel")
                    }
                }
            }

            state.levelMatchResult?.let { result ->
                HorizontalDivider()

                if (result.agcFallbackWarning) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "Device microphone does not support UNPROCESSED capture; automatic gain control (AGC) may slightly compress relative level differences.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }

                if (result.agcDriftDetected) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "AGC gain drift (> 2.0 dB) was detected during burst capture; verify proposed trims carefully.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }

                result.duplicateRoleWarning?.let { dup ->
                    Text(
                        text = dup,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }

                Text(
                    text = String.format(
                        Locale.US,
                        "Ambient: %.1f dBFS · Reference: %s · Measured spread: %.1f dB",
                        result.ambientDbfs,
                        result.referenceRole ?: "None",
                        result.measuredSpreadDb,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                result.channels.forEach { ch ->
                    val statusSuffix = when (ch.status) {
                        TheaterLevelMatcher.ChannelStatus.OK -> {
                            val proposed = ch.proposedTrimDb ?: 0.0
                            String.format(
                                Locale.US,
                                "Trim: %+.1f -> %+.1f dB",
                                ch.previousTrimDb,
                                proposed,
                            )
                        }
                        TheaterLevelMatcher.ChannelStatus.LOW_SNR ->
                            "LOW SNR (raise physical amp/soundbar volume or reduce room noise)"
                        TheaterLevelMatcher.ChannelStatus.CLIPPED ->
                            "CLIPPED (lower test gain preset and re-measure)"
                    }
                    Text(
                        text = String.format(
                            Locale.US,
                            "%s · %.1f dBFS (SNR %.1f dB) · %s",
                            ch.role,
                            ch.measuredDbfs,
                            ch.snrDb,
                            statusSuffix,
                        ),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = if (ch.status == TheaterLevelMatcher.ChannelStatus.OK) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                    )
                }

                if (result.skippedChannels.isNotEmpty()) {
                    Text(
                        text = "Skipped: " + result.skippedChannels.joinToString("; ") { "${it.role} (${it.reason})" },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        enabled = !state.levelMatchRunning &&
                            !result.hasBlockingIssue &&
                            result.proposedTrimsByRole.isNotEmpty(),
                        onClick = onApplyTrims,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Apply Trims")
                    }
                    if (state.previousTrimsBackup.isNotEmpty()) {
                        OutlinedButton(
                            enabled = !state.levelMatchRunning,
                            onClick = onRevertTrims,
                        ) {
                            Text("Revert")
                        }
                    }
                }
            }
        }
    }
}
