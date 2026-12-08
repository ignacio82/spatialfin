package dev.jdtech.jellyfin.remote

import java.util.UUID
import kotlin.math.abs
import org.jellyfin.sdk.model.api.SessionInfoDto

data class RemotePlaybackClockState(
    val sessionId: String,
    val itemId: UUID,
    val anchorPositionMs: Long,
    val anchorElapsedMs: Long,
    val isPaused: Boolean,
    val durationMs: Long?,
    val volumePercent: Int,
    val isMuted: Boolean,
    val lastKnownServerPositionMs: Long,
    val lastKnownServerVolumePercent: Int?,
    val lastKnownServerMuted: Boolean?,
    val pendingPlayPauseFenceUntilMs: Long = 0L,
    val pendingSeekFenceUntilMs: Long = 0L,
    val pendingSeekTargetMs: Long = 0L,
    val pendingVolumeFenceUntilMs: Long = 0L,
) {
    val isSeekable: Boolean
        get() = durationMs != null && durationMs > 0L

    fun currentPositionMs(nowElapsedMs: Long): Long {
        val raw = if (isPaused) {
            anchorPositionMs
        } else {
            anchorPositionMs + (nowElapsedMs - anchorElapsedMs).coerceAtLeast(0L)
        }
        val clampedMin = raw.coerceAtLeast(0L)
        return durationMs?.takeIf { it > 0L }?.let { clampedMin.coerceAtMost(it) } ?: clampedMin
    }
}

object RemotePlaybackClock {

    const val TICKS_PER_MILLISECOND = 10_000L
    const val REANCHOR_DRIFT_MS = 1_500L
    const val OPTIMISTIC_FENCE_MS = 2_500L
    const val SEEK_ECHO_TOLERANCE_MS = 3_000L

    fun fromSession(session: SessionInfoDto, nowElapsedMs: Long): RemotePlaybackClockState? {
        val sessionId = session.id?.takeIf { it.isNotBlank() } ?: return null
        val item = session.nowPlayingItem ?: return null
        val playState = session.playState
        val positionMs = ((playState?.positionTicks ?: 0L) / TICKS_PER_MILLISECOND).coerceAtLeast(0L)
        val durationMs = item.runTimeTicks?.takeIf { it > 0L }?.div(TICKS_PER_MILLISECOND)
        val isPaused = playState?.isPaused == true
        val volumePercent = (playState?.volumeLevel ?: 100).coerceIn(0, 100)
        val isMuted = playState?.isMuted == true

        return RemotePlaybackClockState(
            sessionId = sessionId,
            itemId = item.id,
            anchorPositionMs = positionMs,
            anchorElapsedMs = nowElapsedMs,
            isPaused = isPaused,
            durationMs = durationMs,
            volumePercent = volumePercent,
            isMuted = isMuted,
            lastKnownServerPositionMs = positionMs,
            lastKnownServerVolumePercent = playState?.volumeLevel?.coerceIn(0, 100),
            lastKnownServerMuted = playState?.isMuted,
        )
    }

    fun reconcile(
        current: RemotePlaybackClockState?,
        session: SessionInfoDto?,
        nowElapsedMs: Long,
    ): RemotePlaybackClockState? {
        if (session == null) return null
        val sessionId = session.id?.takeIf { it.isNotBlank() } ?: return null
        val item = session.nowPlayingItem ?: return null
        if (current == null || current.sessionId != sessionId || current.itemId != item.id) {
            return fromSession(session, nowElapsedMs)
        }

        val playState = session.playState
        val reportedPosMs = ((playState?.positionTicks ?: 0L) / TICKS_PER_MILLISECOND).coerceAtLeast(0L)
        val durationMs = item.runTimeTicks?.takeIf { it > 0L }?.div(TICKS_PER_MILLISECOND)
        val serverPaused = playState?.isPaused == true
        val serverVolume = playState?.volumeLevel?.coerceIn(0, 100)
        val serverMuted = playState?.isMuted

        // 1. Play/pause reconciliation with optimistic fence.
        var playPauseFenceUntil = current.pendingPlayPauseFenceUntilMs
        val effectivePaused = if (nowElapsedMs < playPauseFenceUntil) {
            if (serverPaused == current.isPaused) {
                playPauseFenceUntil = 0L
            }
            current.isPaused
        } else {
            playPauseFenceUntil = 0L
            serverPaused
        }

        // 2. Position reconciliation with optimistic seek fence + 1500ms drift deadband.
        val extrapolatedPosMs = current.currentPositionMs(nowElapsedMs)
        var seekFenceUntil = current.pendingSeekFenceUntilMs
        val anchorPosMs: Long
        val anchorElapsedMs: Long

        if (nowElapsedMs < seekFenceUntil) {
            if (abs(reportedPosMs - current.pendingSeekTargetMs) <= SEEK_ECHO_TOLERANCE_MS) {
                seekFenceUntil = 0L
                anchorPosMs = reportedPosMs
                anchorElapsedMs = nowElapsedMs
            } else {
                anchorPosMs = current.anchorPositionMs
                anchorElapsedMs = current.anchorElapsedMs
            }
        } else {
            seekFenceUntil = 0L
            val pausedChanged = effectivePaused != current.isPaused
            val shouldReanchorPlaying =
                !effectivePaused && abs(reportedPosMs - extrapolatedPosMs) > REANCHOR_DRIFT_MS
            val shouldReanchorPaused =
                effectivePaused && reportedPosMs != current.lastKnownServerPositionMs

            if (pausedChanged || shouldReanchorPlaying || shouldReanchorPaused) {
                anchorPosMs = reportedPosMs
                anchorElapsedMs = nowElapsedMs
            } else {
                anchorPosMs = current.anchorPositionMs
                anchorElapsedMs = current.anchorElapsedMs
            }
        }

        // 3. Volume & mute reconciliation with 2.5s optimistic fence.
        var volumeFenceUntil = current.pendingVolumeFenceUntilMs
        val effectiveVolume: Int
        val effectiveMuted: Boolean
        if (nowElapsedMs < volumeFenceUntil) {
            val matchesVol = serverVolume == null || serverVolume == current.volumePercent
            val matchesMute = serverMuted == null || serverMuted == current.isMuted
            if (serverVolume != null && matchesVol && matchesMute) {
                volumeFenceUntil = 0L
            }
            effectiveVolume = current.volumePercent
            effectiveMuted = current.isMuted
        } else {
            volumeFenceUntil = 0L
            effectiveVolume = serverVolume ?: current.volumePercent
            effectiveMuted = serverMuted ?: current.isMuted
        }

        return current.copy(
            anchorPositionMs = anchorPosMs,
            anchorElapsedMs = anchorElapsedMs,
            isPaused = effectivePaused,
            durationMs = durationMs,
            volumePercent = effectiveVolume,
            isMuted = effectiveMuted,
            lastKnownServerPositionMs = reportedPosMs,
            lastKnownServerVolumePercent = serverVolume,
            lastKnownServerMuted = serverMuted,
            pendingPlayPauseFenceUntilMs = playPauseFenceUntil,
            pendingSeekFenceUntilMs = seekFenceUntil,
            pendingVolumeFenceUntilMs = volumeFenceUntil,
        )
    }

    fun applyOptimisticPlayPause(
        current: RemotePlaybackClockState,
        isPaused: Boolean,
        nowElapsedMs: Long,
    ): RemotePlaybackClockState {
        val currentPos = current.currentPositionMs(nowElapsedMs)
        return current.copy(
            anchorPositionMs = currentPos,
            anchorElapsedMs = nowElapsedMs,
            isPaused = isPaused,
            pendingPlayPauseFenceUntilMs = nowElapsedMs + OPTIMISTIC_FENCE_MS,
        )
    }

    fun applyOptimisticSeek(
        current: RemotePlaybackClockState,
        targetPositionMs: Long,
        nowElapsedMs: Long,
    ): RemotePlaybackClockState {
        val clamped = targetPositionMs.coerceAtLeast(0L).let { pos ->
            current.durationMs?.takeIf { it > 0L }?.let { pos.coerceAtMost(it) } ?: pos
        }
        return current.copy(
            anchorPositionMs = clamped,
            anchorElapsedMs = nowElapsedMs,
            pendingSeekTargetMs = clamped,
            pendingSeekFenceUntilMs = nowElapsedMs + OPTIMISTIC_FENCE_MS,
        )
    }

    fun applyOptimisticVolume(
        current: RemotePlaybackClockState,
        volumePercent: Int,
        isMuted: Boolean,
        nowElapsedMs: Long,
    ): RemotePlaybackClockState =
        current.copy(
            volumePercent = volumePercent.coerceIn(0, 100),
            isMuted = isMuted,
            pendingVolumeFenceUntilMs = nowElapsedMs + OPTIMISTIC_FENCE_MS,
        )

    fun rollbackPending(
        lastServerSession: SessionInfoDto?,
        nowElapsedMs: Long,
    ): RemotePlaybackClockState? = lastServerSession?.let { fromSession(it, nowElapsedMs) }
}
