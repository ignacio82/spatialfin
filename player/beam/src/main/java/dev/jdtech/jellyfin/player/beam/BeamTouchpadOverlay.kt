package dev.jdtech.jellyfin.player.beam

import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import dev.jdtech.jellyfin.player.beam.glasses.PhoneSurfaceMode
import dev.jdtech.jellyfin.player.core.splitav.SplitAvTheaterBridge
import dev.jdtech.jellyfin.player.core.splitav.TheaterClientEvent
import dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase
import dev.jdtech.jellyfin.player.core.splitav.TheaterSessionSnapshot
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Renders the phone-side `OLED_BLACKOUT_TOUCHPAD` and `POCKET_LOCK` surfaces while projecting
 * video onto external DisplayPort glasses.
 */
@Composable
fun BeamTouchpadOverlay(
    mode: PhoneSurfaceMode,
    seekBackIncrementMs: Long,
    seekForwardIncrementMs: Long,
    currentPositionMs: Long,
    durationMs: Long,
    theaterSnapshot: TheaterSessionSnapshot?,
    onWakeControls: () -> Unit,
    onUnlockPocketLock: () -> Unit,
    onSeekPreviewChanged: (isScrubbing: Boolean, previewPositionMs: Long?) -> Unit,
    onSeekCommit: (targetPositionMs: Long) -> Unit,
    onSkipByDelta: (deltaMs: Long) -> Unit,
    onTransientGlassesNotice: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (mode == PhoneSurfaceMode.ACTIVE_CONTROLS) return

    val context = LocalContext.current
    val density = LocalDensity.current
    val edgeDeadZonePx = with(density) { 32.dp.toPx() }
    val exclusionBandHalfHeightPx = with(density) { 100.dp.toPx() }
    val exclusionStripWidthPx = with(density) { 48.dp.toPx() }
    val touchSlopPx = with(density) { 16.dp.toPx() }
    val doubleTapMaxDistancePx = with(density) { 64.dp.toPx() }

    val latestPositionMs by rememberUpdatedState(currentPositionMs)
    val latestDurationMs by rememberUpdatedState(durationMs)
    val latestTheaterSnapshot by rememberUpdatedState(theaterSnapshot)

    // Absorb system Back in Pocket Lock so accidental side/back gestures cannot exit playback.
    BackHandler(enabled = mode == PhoneSurfaceMode.POCKET_LOCK) {
        // Intentionally absorbed while Pocket Lock is active.
    }

    // Transient 2 s hint on entering OLED_BLACKOUT_TOUCHPAD, then pure #000000 for zero burn-in.
    var showTouchpadHint by remember(mode) { mutableStateOf(mode == PhoneSurfaceMode.OLED_BLACKOUT_TOUCHPAD) }
    LaunchedEffect(mode) {
        if (mode == PhoneSurfaceMode.OLED_BLACKOUT_TOUCHPAD) {
            delay(2_000L)
            showTouchpadHint = false
        }
    }

    // Pocket Lock localized unlock target state (dim, jittered, fades out after 1.5 s).
    var pocketHintVisible by remember(mode) { mutableStateOf(false) }
    var pocketJitterIndex by remember { mutableIntStateOf(0) }
    var pocketHoldProgress by remember(mode) { mutableFloatStateOf(0f) }
    var pocketHoldingTarget by remember(mode) { mutableStateOf(false) }
    var pocketHintNonce by remember { mutableIntStateOf(0) }

    LaunchedEffect(pocketHintNonce, pocketHoldingTarget, mode) {
        if (mode != PhoneSurfaceMode.POCKET_LOCK) return@LaunchedEffect
        if (pocketHintVisible && !pocketHoldingTarget) {
            delay(1_500L)
            if (!pocketHoldingTarget) {
                pocketHintVisible = false
            }
        }
    }

    LaunchedEffect(pocketHoldingTarget, mode) {
        if (mode != PhoneSurfaceMode.POCKET_LOCK || !pocketHoldingTarget) {
            pocketHoldProgress = 0f
            return@LaunchedEffect
        }
        val holdDurationMs = 1_200L
        val startMs = SystemClock.elapsedRealtime()
        while (pocketHoldingTarget) {
            val elapsed = SystemClock.elapsedRealtime() - startMs
            val progress = (elapsed.toFloat() / holdDurationMs.toFloat()).coerceIn(0f, 1f)
            pocketHoldProgress = progress
            if (progress >= 1f) {
                pocketHoldingTarget = false
                pocketHintVisible = false
                onUnlockPocketLock()
                break
            }
            delay(16L)
        }
    }

    // Single-tap / double-tap tracking for OLED_BLACKOUT_TOUCHPAD.
    var pendingSingleTapAtMs by remember { mutableLongStateOf(0L) }
    var lastTapTimeMs by remember { mutableLongStateOf(0L) }
    var lastTapPosition by remember { mutableStateOf(Offset.Zero) }
    var lastCecStepAtMs by remember { mutableLongStateOf(0L) }
    var lastFixedVolNoticeAtMs by remember { mutableLongStateOf(0L) }

    LaunchedEffect(pendingSingleTapAtMs, mode) {
        if (mode != PhoneSurfaceMode.OLED_BLACKOUT_TOUCHPAD || pendingSingleTapAtMs == 0L) {
            return@LaunchedEffect
        }
        val scheduled = pendingSingleTapAtMs
        delay(260L)
        if (pendingSingleTapAtMs == scheduled) {
            pendingSingleTapAtMs = 0L
            onWakeControls()
        }
    }

    val exclusionModifier = Modifier.systemGestureExclusion { coords ->
        val w = coords.size.width.toFloat()
        val h = coords.size.height.toFloat()
        val centerY = h / 2f
        val top = (centerY - exclusionBandHalfHeightPx).coerceAtLeast(0f)
        val bottom = (centerY + exclusionBandHalfHeightPx).coerceAtMost(h)
        // Exclude a 200 dp vertical mid-edge strip on the left edge (framework caps per-edge at 200 dp).
        Rect(0f, top, exclusionStripWidthPx.coerceAtMost(w), bottom)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .then(exclusionModifier)
            .pointerInput(mode, seekBackIncrementMs, seekForwardIncrementMs) {
                if (mode == PhoneSurfaceMode.OLED_BLACKOUT_TOUCHPAD) {
                    val widthPx = size.width.toFloat().coerceAtLeast(1f)
                    val heightPx = size.height.toFloat().coerceAtLeast(1f)
                    awaitEachGesture {
                        val firstDown = awaitFirstDown(requireUnconsumed = false)
                        val startPos = firstDown.position
                        val downTimeMs = SystemClock.elapsedRealtime()
                        var maxPointerCount = 1
                        var dragMode = TouchpadDragAxis.NONE
                        var totalDx = 0f
                        var totalDy = 0f
                        var scrubTargetMs = latestPositionMs
                        var volumeAccumPx = 0f

                        // Reject touches starting inside the 32 dp side-edge dead zones.
                        val inEdgeDeadZone =
                            startPos.x < edgeDeadZonePx || startPos.x > (widthPx - edgeDeadZonePx)

                        var lastPos = startPos
                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.size > maxPointerCount) {
                                maxPointerCount = pressed.size
                            }
                            if (pressed.isEmpty()) break

                            if (!inEdgeDeadZone && maxPointerCount == 1) {
                                val primary = pressed.first()
                                val delta = primary.position - lastPos
                                lastPos = primary.position
                                totalDx += delta.x
                                totalDy += delta.y

                                if (dragMode == TouchpadDragAxis.NONE &&
                                    hypot(totalDx.toDouble(), totalDy.toDouble()) > touchSlopPx
                                ) {
                                    dragMode = if (abs(totalDx) >= abs(totalDy)) {
                                        pendingSingleTapAtMs = 0L
                                        TouchpadDragAxis.HORIZONTAL_SEEK
                                    } else if (startPos.x >= widthPx * 0.5f) {
                                        pendingSingleTapAtMs = 0L
                                        TouchpadDragAxis.RIGHT_VERTICAL_VOLUME
                                    } else {
                                        TouchpadDragAxis.LEFT_VERTICAL_NOOP
                                    }
                                }

                                when (dragMode) {
                                    TouchpadDragAxis.HORIZONTAL_SEEK -> {
                                        val spanMs = 90_000f
                                        val deltaMs = ((totalDx / widthPx) * spanMs).toLong()
                                        val maxDur = latestDurationMs.coerceAtLeast(0L)
                                        scrubTargetMs = if (maxDur > 0L) {
                                            (latestPositionMs + deltaMs).coerceIn(0L, maxDur)
                                        } else {
                                            (latestPositionMs + deltaMs).coerceAtLeast(0L)
                                        }
                                        onSeekPreviewChanged(true, scrubTargetMs)
                                        primary.consume()
                                    }
                                    TouchpadDragAxis.RIGHT_VERTICAL_VOLUME -> {
                                        volumeAccumPx += -delta.y
                                        val stepThresholdPx = (heightPx * 0.045f).coerceAtLeast(24f)
                                        while (abs(volumeAccumPx) >= stepThresholdPx) {
                                            val up = volumeAccumPx > 0f
                                            volumeAccumPx -= if (up) stepThresholdPx else -stepThresholdPx
                                            dispatchTouchpadVolumeStep(
                                                context = context,
                                                up = up,
                                                theaterSnapshot = latestTheaterSnapshot,
                                                lastCecStepAtMs = lastCecStepAtMs,
                                                onUpdateCecStepAtMs = { lastCecStepAtMs = it },
                                                lastFixedVolNoticeAtMs = lastFixedVolNoticeAtMs,
                                                onUpdateFixedVolNoticeAtMs = { lastFixedVolNoticeAtMs = it },
                                                onTransientNotice = onTransientGlassesNotice,
                                            )
                                        }
                                        primary.consume()
                                    }
                                    TouchpadDragAxis.LEFT_VERTICAL_NOOP -> {
                                        primary.consume()
                                    }
                                    TouchpadDragAxis.NONE -> Unit
                                }
                            } else if (maxPointerCount >= 2) {
                                pendingSingleTapAtMs = 0L
                                if (dragMode == TouchpadDragAxis.HORIZONTAL_SEEK) {
                                    onSeekPreviewChanged(false, null)
                                    dragMode = TouchpadDragAxis.NONE
                                }
                                pressed.forEach { it.consume() }
                            }
                        }

                        if (inEdgeDeadZone) return@awaitEachGesture

                        val gestureDurationMs = SystemClock.elapsedRealtime() - downTimeMs
                        if (dragMode == TouchpadDragAxis.HORIZONTAL_SEEK) {
                            onSeekPreviewChanged(false, null)
                            onSeekCommit(scrubTargetMs)
                            return@awaitEachGesture
                        }

                        if (maxPointerCount == 1 && dragMode == TouchpadDragAxis.NONE && gestureDurationMs <= 320L) {
                            val now = SystemClock.elapsedRealtime()
                            val isDoubleTap =
                                (now - lastTapTimeMs) <= 260L &&
                                    hypot(
                                        (startPos.x - lastTapPosition.x).toDouble(),
                                        (startPos.y - lastTapPosition.y).toDouble(),
                                    ) <= doubleTapMaxDistancePx
                            if (isDoubleTap) {
                                pendingSingleTapAtMs = 0L
                                lastTapTimeMs = 0L
                                val deltaMs = if (startPos.x < widthPx * 0.5f) {
                                    -seekBackIncrementMs.coerceAtLeast(1_000L)
                                } else {
                                    seekForwardIncrementMs.coerceAtLeast(1_000L)
                                }
                                onSkipByDelta(deltaMs)
                            } else {
                                lastTapTimeMs = now
                                lastTapPosition = startPos
                                pendingSingleTapAtMs = now
                            }
                        }
                    }
                } else if (mode == PhoneSurfaceMode.POCKET_LOCK) {
                    val widthPx = size.width.toFloat().coerceAtLeast(1f)
                    val heightPx = size.height.toFloat().coerceAtLeast(1f)
                    val targetRadiusPx = with(density) { 56.dp.toPx() }
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        val jitterOffset = POCKET_JITTER_OFFSETS_DP[pocketJitterIndex % POCKET_JITTER_OFFSETS_DP.size]
                        val centerX = widthPx * 0.5f + with(density) { jitterOffset.first.dp.toPx() }
                        val centerY = heightPx * 0.5f + with(density) { jitterOffset.second.dp.toPx() }

                        val insideTarget =
                            pocketHintVisible &&
                                hypot(
                                    (down.position.x - centerX).toDouble(),
                                    (down.position.y - centerY).toDouble(),
                                ) <= targetRadiusPx

                        if (!insideTarget) {
                            pocketJitterIndex = (pocketJitterIndex + 1) % POCKET_JITTER_OFFSETS_DP.size
                            pocketHintVisible = true
                            pocketHintNonce++
                            while (true) {
                                val event = awaitPointerEvent()
                                event.changes.forEach { it.consume() }
                                if (event.changes.none { it.pressed }) break
                            }
                        } else {
                            pocketHoldingTarget = true
                            while (true) {
                                val event = awaitPointerEvent()
                                val pressed = event.changes.filter { it.pressed }
                                event.changes.forEach { it.consume() }
                                // Require single localized finger inside target (reject palm / multi-touch).
                                if (pressed.size != 1) {
                                    pocketHoldingTarget = false
                                    break
                                }
                                val p = pressed.first().position
                                val stillInside = hypot(
                                    (p.x - centerX).toDouble(),
                                    (p.y - centerY).toDouble(),
                                ) <= targetRadiusPx * 1.25f
                                if (!stillInside) {
                                    pocketHoldingTarget = false
                                    break
                                }
                            }
                            pocketHoldingTarget = false
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        AnimatedVisibility(
            visible = mode == PhoneSurfaceMode.OLED_BLACKOUT_TOUCHPAD && showTouchpadHint,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "Touchpad Active",
                    color = Color.White.copy(alpha = 0.55f),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = "Tap to show controls · Drag to seek · Right edge volume",
                    color = Color.White.copy(alpha = 0.35f),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        AnimatedVisibility(
            visible = mode == PhoneSurfaceMode.POCKET_LOCK && pocketHintVisible,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            val jitter = POCKET_JITTER_OFFSETS_DP[pocketJitterIndex % POCKET_JITTER_OFFSETS_DP.size]
            val jitterX = with(density) { jitter.first.dp.roundToPx() }
            val jitterY = with(density) { jitter.second.dp.roundToPx() }
            Box(
                modifier = Modifier
                    .offset { IntOffset(jitterX, jitterY) }
                    .size(112.dp)
                    .border(
                        width = 1.5.dp,
                        color = Color.White.copy(alpha = if (pocketHoldingTarget) 0.55f else 0.28f),
                        shape = CircleShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (pocketHoldingTarget) {
                    CircularProgressIndicator(
                        progress = { pocketHoldProgress },
                        modifier = Modifier.size(96.dp),
                        strokeWidth = 3.dp,
                        color = Color.White.copy(alpha = 0.65f),
                        trackColor = Color.White.copy(alpha = 0.12f),
                    )
                }
                Text(
                    text = if (pocketHoldingTarget) "Unlocking…" else "Hold to\nUnlock",
                    color = Color.White.copy(alpha = 0.45f),
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(8.dp),
                )
            }
        }
    }
}

private enum class TouchpadDragAxis {
    NONE,
    HORIZONTAL_SEEK,
    RIGHT_VERTICAL_VOLUME,
    LEFT_VERTICAL_NOOP,
}

private val POCKET_JITTER_OFFSETS_DP = listOf(
    0 to 0,
    -12 to -10,
    12 to -8,
    -10 to 12,
    10 to 10,
)

private fun dispatchTouchpadVolumeStep(
    context: Context,
    up: Boolean,
    theaterSnapshot: TheaterSessionSnapshot?,
    lastCecStepAtMs: Long,
    onUpdateCecStepAtMs: (Long) -> Unit,
    lastFixedVolNoticeAtMs: Long,
    onUpdateFixedVolNoticeAtMs: (Long) -> Unit,
    onTransientNotice: (String) -> Unit,
) {
    val isRecovering = theaterSnapshot?.phase == TheaterSessionPhase.RECOVERING ||
        theaterSnapshot?.phase == TheaterSessionPhase.RECOVERY_PROMPT
    if (theaterSnapshot != null && theaterSnapshot.active && !isRecovering) {
        val now = SystemClock.elapsedRealtime()
        when (theaterSnapshot.telemetry.volumeControl) {
            "hardware_fixed" -> {
                if (now - lastFixedVolNoticeAtMs >= 2_500L) {
                    onUpdateFixedVolNoticeAtMs(now)
                    onTransientNotice("Soundbar controls volume in Bitstream mode")
                }
            }
            "cec" -> {
                // Throttle CEC steps so smooth touchpad drags do not flood /dev/cec0.
                if (now - lastCecStepAtMs >= 250L) {
                    onUpdateCecStepAtMs(now)
                    SplitAvTheaterBridge.emitClientEvent(
                        TheaterClientEvent.CecVolumeStep(if (up) "volume_up" else "volume_down"),
                    )
                }
            }
            else -> {
                val delta = if (up) 0.03 else -0.03
                val next = (theaterSnapshot.masterVolume + delta).coerceIn(0.0, 1.0)
                SplitAvTheaterBridge.emitClientEvent(
                    TheaterClientEvent.SetVolume(next, muted = false),
                )
            }
        }
        return
    }

    val audioManager = context.getSystemService(AudioManager::class.java) ?: return
    val direction = if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
    audioManager.adjustStreamVolume(
        AudioManager.STREAM_MUSIC,
        direction,
        AudioManager.FLAG_SHOW_UI,
    )
}
