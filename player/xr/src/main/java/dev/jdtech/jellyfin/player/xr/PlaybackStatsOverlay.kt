package dev.jdtech.jellyfin.player.xr

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.Player
import dev.jdtech.jellyfin.player.core.splitav.TheaterHudHelpers
import dev.jdtech.jellyfin.player.local.presentation.GlassesPlaybackTelemetry
import dev.jdtech.jellyfin.player.local.presentation.LocalSyncPlaybackTelemetry
import dev.jdtech.jellyfin.player.local.presentation.PlaybackStatsSnapshot
import dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel
import java.util.Locale
import kotlinx.coroutines.delay

/**
 * Polls [PlayerViewModel.statsCollector] at 1 Hz only while [enabled] is `true`.
 * Returns `null` and performs zero work when [enabled] is `false`.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
fun rememberPlaybackStatsSnapshot(
    enabled: Boolean,
    player: Player,
    viewModel: PlayerViewModel,
    displayRefreshRateHz: Float = 0f,
    audioModeSummaryOverride: String? = null,
    subtitleEngineSummaryOverride: String? = null,
    glassesTelemetryProvider: (() -> GlassesPlaybackTelemetry?)? = null,
): PlaybackStatsSnapshot? {
    var snapshot by remember { mutableStateOf<PlaybackStatsSnapshot?>(null) }

    LaunchedEffect(
        enabled,
        player,
        viewModel,
        displayRefreshRateHz,
        audioModeSummaryOverride,
        subtitleEngineSummaryOverride,
        glassesTelemetryProvider,
    ) {
        if (!enabled) {
            snapshot = null
            return@LaunchedEffect
        }
        while (true) {
            snapshot = viewModel.statsCollector.buildSnapshot(
                player = player,
                viewModel = viewModel,
                displayRefreshRateHz = displayRefreshRateHz,
                audioModeSummaryOverride = audioModeSummaryOverride,
                subtitleEngineSummaryOverride = subtitleEngineSummaryOverride,
                glassesTelemetryOverride = glassesTelemetryProvider?.invoke(),
            )
            delay(1_000L)
        }
    }

    return if (enabled) snapshot else null
}

/**
 * Shared real-time playback diagnostics ("Stats for Nerds") HUD overlay used across XR, Beam, and TV.
 */
@Composable
fun PlaybackStatsOverlay(
    snapshot: PlaybackStatsSnapshot,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    showCloseButton: Boolean = true,
) {
    val hasBothAuxSections = snapshot.theaterAudioTelemetry != null && snapshot.glassesTelemetry != null
    Column(
        modifier = modifier
            .widthIn(min = 320.dp, max = if (hasBothAuxSections) 680.dp else 460.dp)
            .background(Color(0xD90E131F), RoundedCornerShape(16.dp))
            .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(16.dp))
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Stats for Nerds",
                style = MaterialTheme.typography.titleSmall,
                color = Color.White,
                fontWeight = FontWeight.SemiBold,
            )
            if (showCloseButton) {
                TextButton(onClick = onClose) {
                    Text(
                        text = "Close",
                        color = Color(0xFF90CAF9),
                        fontSize = 12.sp,
                    )
                }
            }
        }

        val deliveryReasons = if (snapshot.transcodeReasons.isNotEmpty()) {
            " (${snapshot.transcodeReasons.joinToString(", ")})"
        } else {
            ""
        }
        StatsRow(
            label = "Delivery",
            value = "${snapshot.deliveryMethod}$deliveryReasons · ${snapshot.containerFormat}",
        )

        val fpsStr = if (snapshot.videoFrameRate > 0f) {
            String.format(Locale.US, "%.3f fps", snapshot.videoFrameRate)
        } else {
            "Unknown fps"
        }
        val hzStr = if (snapshot.displayRefreshRateHz > 0f) {
            String.format(Locale.US, " @ %.0f Hz", snapshot.displayRefreshRateHz)
        } else {
            ""
        }
        StatsRow(
            label = "Video",
            value = "${snapshot.videoCodec} · ${snapshot.videoResolution} · $fpsStr$hzStr",
        )

        val hwBadge = if (snapshot.isHardwareVideoDecoder) "[HW]" else "[SW]"
        StatsRow(
            label = "V-Decoder",
            value = "${snapshot.videoDecoderName} $hwBadge",
        )
        StatsRow(
            label = "Color/HDR",
            value = snapshot.colorTransferSummary,
        )
        StatsRow(
            label = "Audio",
            value = "${snapshot.audioCodec} · ${snapshot.audioDecoderName}",
        )
        StatsRow(
            label = "Audio Mode",
            value = snapshot.audioModeSummary,
        )
        StatsRow(
            label = "Subtitles",
            value = snapshot.subtitleEngineSummary,
        )
        StatsRow(
            label = "Frames",
            value = "Rendered ${snapshot.renderedVideoFrames} · Dropped ${snapshot.droppedVideoFrames} · Underruns ${snapshot.audioUnderruns}",
        )
        val bufferSec = String.format(Locale.US, "%.1fs", snapshot.bufferedDurationMs / 1_000f)
        val bwStr = if (snapshot.estimatedBandwidthMbps > 0f) {
            String.format(Locale.US, " · %.1f Mbps", snapshot.estimatedBandwidthMbps)
        } else {
            ""
        }
        StatsRow(
            label = "Buffer/BW",
            value = "$bufferSec$bwStr",
        )
        StatsRow(
            label = "A/V Sync",
            value = "Sub ${formatSignedMs(snapshot.subtitleOffsetMs)} · Audio ${formatSignedMs(snapshot.audioOffsetMs)}",
        )
        val theater = snapshot.theaterAudioTelemetry
        val glasses = snapshot.glassesTelemetry
        val localSync = snapshot.localSyncTelemetry
        if (theater != null && glasses != null) {
            Spacer(modifier = Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    TheaterAudioStatsSection(theater = theater)
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    GlassesStatsSection(glasses = glasses)
                }
            }
        } else if (theater != null) {
            Spacer(modifier = Modifier.height(4.dp))
            TheaterAudioStatsSection(theater = theater)
        } else if (glasses != null) {
            Spacer(modifier = Modifier.height(4.dp))
            GlassesStatsSection(glasses = glasses)
        }
        if (localSync != null) {
            Spacer(modifier = Modifier.height(4.dp))
            LocalSyncStatsSection(localSync = localSync)
        }
        Spacer(modifier = Modifier.height(2.dp))
    }
}

@Composable
private fun LocalSyncStatsSection(
    localSync: LocalSyncPlaybackTelemetry,
) {
    Text(
        text = "Watch Together",
        style = MaterialTheme.typography.labelMedium,
        color = Color(0xFFFFB74D),
        fontWeight = FontWeight.SemiBold,
    )
    StatsRow(
        label = "Role/Link",
        value = "${localSync.role} · ${localSync.underlay} · ${localSync.peerCount} peers",
    )
    localSync.endpointLabel.takeIf { it.isNotBlank() }?.let { endpoint ->
        StatsRow(
            label = "Endpoint",
            value = endpoint,
        )
    }
    StatsRow(
        label = "Clock/Drift",
        value = String.format(
            Locale.US,
            "RTT %d ms · θ %+d ms · Drift %+d ms",
            localSync.rttMs,
            localSync.clockOffsetMs,
            localSync.smoothedDriftMs,
        ),
    )
    StatsRow(
        label = "Correction",
        value = String.format(
            Locale.US,
            "Speed %.3fx · Hard seeks(30s) %d",
            localSync.playbackSpeed,
            localSync.hardSeekCount30s,
        ),
    )
    val transferredMb = localSync.httpBytesTransferred / (1024.0 * 1024.0)
    val ramBufSec = localSync.guestRamBufferMs / 1_000.0
    StatsRow(
        label = "HTTP/RAM",
        value = String.format(
            Locale.US,
            "%.1f MiB · Err %d · Buf %.1fs",
            transferredMb,
            localSync.httpErrorCount,
            ramBufSec,
        ),
    )
    localSync.lastPauseCause?.takeIf { it.isNotBlank() }?.let { cause ->
        StatsRow(
            label = "Last Pause",
            value = cause,
        )
    }
}

@Composable
private fun GlassesStatsSection(
    glasses: GlassesPlaybackTelemetry,
) {
    Text(
        text = "Glasses",
        style = MaterialTheme.typography.labelMedium,
        color = Color(0xFF81C784),
        fontWeight = FontWeight.SemiBold,
    )
    StatsRow(
        label = "Display",
        value = "${glasses.displaySummary} · ${glasses.renderTier}",
    )
    StatsRow(
        label = "Color/HID",
        value = buildString {
            append(glasses.colorPipeline)
            append(" · ")
            append(glasses.hidStatus)
            glasses.tintAndBrightness?.takeIf { it.isNotBlank() }?.let { append(" ($it)") }
        },
    )
    StatsRow(
        label = "Route Sync",
        value = glasses.audioRouteSync,
    )
}

@Composable
private fun TheaterAudioStatsSection(
    theater: dev.jdtech.jellyfin.player.core.splitav.TheaterAudioTelemetry,
) {
    Text(
        text = "Theater Audio",
        style = MaterialTheme.typography.labelMedium,
        color = Color(0xFF4FC3F7),
        fontWeight = FontWeight.SemiBold,
    )
    StatsRow(
        label = "Session",
        value = "${theater.sessionId?.ifBlank { null } ?: "—"} · ${theater.activeDecodeChain?.ifBlank { null } ?: "—"}",
    )
    StatsRow(
        label = "Renderer",
        value = TheaterHudHelpers.formatAtmosBadge(theater)
            ?: theater.rendererMode?.ifBlank { null }
            ?: "—",
    )
    StatsRow(
        label = "HDMI / Vol",
        value = buildString {
            append(theater.volumeControl)
            theater.bitstreamCodec?.takeIf { it.isNotBlank() }?.let { append(" · BS $it") }
            theater.hdmiRouteReason?.takeIf { it.isNotBlank() }?.let { append(" · $it") }
        },
    )
    StatsRow(
        label = "Sync",
        value = String.format(
            Locale.US,
            "Drift %+d µs · %.1f ppm · Unc %d µs",
            theater.driftUs,
            theater.resamplerPpm,
            theater.clockUncertaintyUs,
        ),
    )
    StatsRow(
        label = "Launch",
        value = String.format(
            Locale.US,
            "T_play err %+d µs · EQ %s",
            theater.tPlayLaunchErrorUs,
            if (theater.eqBypass) "Bypass" else "Active",
        ),
    )
    if (theater.effectiveHwDelayUs != null || theater.totalLeadUs > 0L) {
        val hwMs = (theater.effectiveHwDelayUs ?: 0L) / 1_000L
        val src = theater.hwDelaySource?.ifBlank { null } ?: "default"
        val prerollPart = if (theater.actualPrerollUs > 0L) " · Pre ${theater.actualPrerollUs / 1_000L}ms" else ""
        val airPart = if (theater.maxAirFlightUs > 0L) " · Air ${theater.maxAirFlightUs / 1_000L}ms" else ""
        val leadPart = if (theater.totalLeadUs > 0L) " · Lead ${theater.totalLeadUs / 1_000L}ms" else ""
        StatsRow(
            label = "Delay",
            value = "HW ${hwMs}ms ($src)$prerollPart$airPart$leadPart",
        )
    }
    theater.delayKey?.takeIf { it.isNotBlank() }?.let { key ->
        StatsRow(
            label = "Delay Key",
            value = key,
        )
    }
    val totalRecoveryEvents = theater.httpRetries + theater.decodeSkips + theater.alsaXruns + theater.alsaReopens
    if (theater.pipelineHealth != "streaming" || theater.lastFaultCode != null || totalRecoveryEvents > 0L) {
        val faultSuffix = theater.lastFaultCode?.let { code ->
            val stg = theater.lastFaultStage?.let { "$it:" } ?: ""
            " · $stg$code"
        } ?: ""
        val countersSuffix = if (totalRecoveryEvents > 0L) {
            " · R:${theater.httpRetries} S:${theater.decodeSkips} X:${theater.alsaXruns} O:${theater.alsaReopens}"
        } else {
            ""
        }
        StatsRow(
            label = "Health",
            value = "${theater.pipelineHealth}$faultSuffix$countersSuffix",
        )
    }
    theater.degradedSpeaker?.takeIf { it.isNotBlank() }?.let { degraded ->
        StatsRow(
            label = "Degraded",
            value = degraded,
        )
    }
}

@Composable
private fun StatsRow(
    label: String,
    value: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = "$label:",
            color = Color.White.copy(alpha = 0.65f),
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.widthIn(min = 82.dp),
        )
        Text(
            text = value,
            color = Color.White,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
        )
    }
}

internal fun formatSignedMs(offsetMs: Long): String =
    when {
        offsetMs > 0L -> "+${offsetMs}ms"
        else -> "${offsetMs}ms"
    }
