package dev.jdtech.jellyfin.player.beam

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import dev.jdtech.jellyfin.core.presentation.components.PlayerPauseOverlay
import dev.jdtech.jellyfin.player.beam.voice.BeamVoiceState
import dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase
import dev.jdtech.jellyfin.player.core.splitav.TheaterSessionSnapshot
import dev.jdtech.jellyfin.player.local.presentation.PlaybackStatsSnapshot
import dev.jdtech.jellyfin.player.xr.PlaybackStatsOverlay
import dev.jdtech.jellyfin.player.xr.voice.VoiceOrbOverlay
import dev.jdtech.jellyfin.player.xr.voice.VoiceState as XrVoiceState

/**
 * Optical safe-zone container for non-interactive glasses HUD overlays.
 *
 * In 2D (`isFullSbs == false`), applies [safeInsetHorizontal] (`6%`) and [safeInsetVertical] (`5%`)
 * padding so corner overlays never clip near birdbath optical edges.
 * In passive `3840x1080` Full-SBS (`isFullSbs == true`), duplicates [content] into two equal
 * clipped eye slots (`[0..50%]` and `[50%..100%]`) at `0 px` disparity so HUD elements never split
 * across eyes.
 */
@Composable
fun StereoAwareHudContainer(
    isFullSbs: Boolean,
    modifier: Modifier = Modifier,
    safeInsetHorizontal: Float = 0.06f,
    safeInsetVertical: Float = 0.05f,
    content: @Composable BoxScope.() -> Unit,
) {
    if (!isFullSbs) {
        SafeInsetHudBox(
            safeInsetHorizontal = safeInsetHorizontal,
            safeInsetVertical = safeInsetVertical,
            modifier = modifier.fillMaxSize(),
            content = content,
        )
    } else {
        Row(modifier = modifier.fillMaxSize()) {
            SafeInsetHudBox(
                safeInsetHorizontal = safeInsetHorizontal,
                safeInsetVertical = safeInsetVertical,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clipToBounds(),
                content = content,
            )
            SafeInsetHudBox(
                safeInsetHorizontal = safeInsetHorizontal,
                safeInsetVertical = safeInsetVertical,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clipToBounds(),
                content = content,
            )
        }
    }
}

@Composable
private fun SafeInsetHudBox(
    safeInsetHorizontal: Float,
    safeInsetVertical: Float,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    BoxWithConstraints(modifier = modifier) {
        val hPad = maxWidth * safeInsetHorizontal.coerceIn(0f, 0.25f)
        val vPad = maxHeight * safeInsetVertical.coerceIn(0f, 0.25f)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = hPad, vertical = vPad),
            content = content,
        )
    }
}

/**
 * Non-interactive HUD rendered natively inside `android.app.Presentation` across all render tiers.
 */
@Composable
fun BeamGlassesHud(
    isFullSbs: Boolean,
    firstFrameRendered: Boolean,
    isPlaying: Boolean,
    isBuffering: Boolean,
    hasPhoneModalOpen: Boolean,
    title: String,
    subtitle: String?,
    logoUri: String?,
    positionMs: Long,
    durationMs: Long,
    playbackErrorMessage: String?,
    scrubToastText: String?,
    transientNoticeText: String?,
    voiceState: BeamVoiceState,
    partialTranscript: String,
    voiceFeedback: String?,
    voiceMicLevel: Float,
    statsSnapshot: PlaybackStatsSnapshot?,
    theaterSnapshot: TheaterSessionSnapshot?,
    modifier: Modifier = Modifier,
) {
    StereoAwareHudContainer(
        isFullSbs = isFullSbs,
        modifier = modifier,
    ) {
        // Buffering / initial frame spinner
        if ((!firstFrameRendered || isBuffering) && playbackErrorMessage == null) {
            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.Center),
                color = Color.White,
            )
        }

        // Pause metadata overlay (independent of phone controlsVisible)
        PlayerPauseOverlay(
            visible = firstFrameRendered && !isPlaying && !hasPhoneModalOpen && playbackErrorMessage == null,
            title = title,
            subtitle = subtitle,
            positionMs = positionMs,
            durationMs = durationMs,
            logoSlot = logoUri?.let { uri ->
                {
                    AsyncImage(
                        model = uri,
                        contentDescription = null,
                        modifier = Modifier
                            .heightIn(max = 64.dp)
                            .widthIn(max = 280.dp),
                        contentScale = ContentScale.Fit,
                    )
                }
            },
        )

        // Non-interactive Stats for Nerds card
        if (statsSnapshot != null) {
            PlaybackStatsOverlay(
                snapshot = statsSnapshot,
                onClose = {},
                showCloseButton = false,
                modifier = Modifier.align(Alignment.TopStart),
            )
        }

        // Top-center banner stack: Split-A/V recovery, Voice orb, phone modal prompt, transient notices
        Column(
            modifier = Modifier.align(Alignment.TopCenter),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (theaterSnapshot != null && (
                    theaterSnapshot.phase == TheaterSessionPhase.RECOVERING ||
                        theaterSnapshot.phase == TheaterSessionPhase.RECOVERY_PROMPT
                    )
            ) {
                val roomName = theaterSnapshot.availableRooms.firstOrNull { it.isCurrent }?.roomName
                    ?: theaterSnapshot.serverName?.takeIf { it.isNotBlank() }
                    ?: "Theater"
                val text = if (theaterSnapshot.phase == TheaterSessionPhase.RECOVERING) {
                    "Reconnecting to $roomName audio\u2026"
                } else {
                    "$roomName audio disconnected — check phone"
                }
                GlassesHudPill(
                    text = text,
                    background = if (theaterSnapshot.phase == TheaterSessionPhase.RECOVERING) {
                        Color(0xD91E293B)
                    } else {
                        Color(0xD97F1D1D)
                    },
                    showSpinner = theaterSnapshot.phase == TheaterSessionPhase.RECOVERING,
                )
            }

            if (hasPhoneModalOpen && playbackErrorMessage == null) {
                GlassesHudPill(
                    text = "Check phone for options",
                    background = Color(0xD91E293B),
                )
            }

            if (!transientNoticeText.isNullOrBlank()) {
                GlassesHudPill(
                    text = transientNoticeText,
                    background = Color(0xCC111827),
                )
            }

            VoiceOrbOverlay(
                state = when (voiceState) {
                    BeamVoiceState.IDLE -> XrVoiceState.IDLE
                    BeamVoiceState.LISTENING -> XrVoiceState.LISTENING
                    BeamVoiceState.PROCESSING -> XrVoiceState.PROCESSING
                    BeamVoiceState.ERROR -> XrVoiceState.ERROR
                },
                partialTranscript = partialTranscript,
                feedbackText = voiceFeedback,
                micLevel = voiceMicLevel,
            )
        }

        // Bottom-center seek/scrub toast
        if (!scrubToastText.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = Color(0xD90B1120),
                modifier = Modifier.align(Alignment.BottomCenter),
            ) {
                Text(
                    text = scrubToastText,
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                )
            }
        }

        // Non-interactive playback error card
        if (!playbackErrorMessage.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = Color(0xE67F1D1D),
                modifier = Modifier
                    .align(Alignment.Center)
                    .widthIn(max = 520.dp),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 22.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = "Playback Error",
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = playbackErrorMessage,
                        color = Color.White.copy(alpha = 0.92f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = "Check phone for options",
                        color = Color(0xFF93C5FD),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }
}

@Composable
private fun GlassesHudPill(
    text: String,
    background: Color,
    showSpinner: Boolean = false,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = background,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (showSpinner) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                    color = Color(0xFF4FC3F7),
                )
            }
            Text(
                text = text,
                color = Color.White,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}
