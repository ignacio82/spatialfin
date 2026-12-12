package dev.spatialfin.fcast.session

import dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase
import kotlin.math.ceil

/**
 * Tracks why local ExoPlayer video is currently paused so automatic recovery never resumes a
 * user-paused movie and Play/Pause presses cannot start silent video during an AVR outage.
 */
enum class PauseOwnership {
    NONE,
    USER_PAUSED,
    SYSTEM_HOLD_BARRIER,
    SYSTEM_HOLD_RECOVERY,
}

/**
 * Pure Phase 1 recovery policy coordinating serialized server in-place recovery (`<= 4.5 s + 0.5 s`)
 * followed by bounded client reconnect attempts (`T+1 s`, `T+3 s`, `T+6 s`, `T+10 s`, `3 s`
 * per-attempt timeout, `15 s` hard total wall-clock cap).
 */
object SplitAvRecoveryPolicy {
    val CLIENT_RECONNECT_OFFSETS_MS: LongArray = longArrayOf(1_000L, 3_000L, 6_000L, 10_000L)
    const val PER_ATTEMPT_TIMEOUT_MS: Long = 3_000L
    const val TOTAL_RECOVERY_BUDGET_MS: Long = 15_000L
    const val SERVER_WAIT_GRACE_MS: Long = 500L
    const val MAX_SERVER_RECOVERY_BUDGET_MS: Long = 4_500L

    val NON_RETRYABLE_RELEASE_REASONS: Set<String> = setOf(
        "taken_over",
        "user_stopped",
        "auth_revoked",
        "hdmi_unplugged",
        "codec_unsupported",
        "fatal_decode_error",
        "http_auth",
        "http_not_found",
        "ssrf_rejected",
        "auth_invalid",
        "tls_pin_mismatch",
    )

    sealed interface RecoverySubState {
        data object None : RecoverySubState

        data class WaitingServerRecovery(
            val outageStartedAtMs: Long,
            val serverDeadlineMs: Long,
            val stage: String,
            val code: String,
        ) : RecoverySubState

        data class ClientReconnecting(
            val outageStartedAtMs: Long,
            val attemptIndex: Int,
            val stage: String,
            val code: String,
        ) : RecoverySubState
    }

    sealed interface OutageAction {
        data class WaitForServer(val subState: RecoverySubState.WaitingServerRecovery) : OutageAction
        data class StartClientReconnect(val subState: RecoverySubState.ClientReconnecting) : OutageAction
        data class HoldInRecoveryPrompt(
            val stage: String,
            val code: String,
            val retryable: Boolean,
        ) : OutageAction
    }

    fun isReleaseReasonRetryable(reason: String, explicitRetryable: Boolean? = null): Boolean {
        val normalized = reason.lowercase()
        if (normalized in NON_RETRYABLE_RELEASE_REASONS) return false
        return explicitRetryable ?: true
    }

    /**
     * Same-owner automatic reconnects set `forceTakeover = true` so a lingering server lease is
     * replaced immediately; displaced sessions (`taken_over`) never fight another household device.
     */
    fun shouldUseForceTakeoverOnReconnect(lastFaultCode: String?): Boolean =
        lastFaultCode?.lowercase() != "taken_over"

    fun shouldAutoResumeAfterRecovery(pauseBeforeOutage: PauseOwnership): Boolean =
        pauseBeforeOutage != PauseOwnership.USER_PAUSED

    fun shouldIgnorePlaybackToggleDuring(phase: TheaterSessionPhase): Boolean =
        phase == TheaterSessionPhase.RECOVERING

    fun computeServerWaitDeadlineMs(nowMs: Long, recoveryBudgetMs: Int): Long {
        val clampedBudget = recoveryBudgetMs.toLong().coerceIn(500L, MAX_SERVER_RECOVERY_BUDGET_MS)
        return nowMs + clampedBudget + SERVER_WAIT_GRACE_MS
    }

    /**
     * Decides how to react to a server `playback.audio_interrupted` event.
     */
    fun onAudioInterrupted(
        nowMs: Long,
        stage: String,
        code: String,
        retryable: Boolean,
        recovering: Boolean,
        recoveryBudgetMs: Int,
        existingOutageStartedAtMs: Long? = null,
    ): OutageAction {
        if (!retryable || code.lowercase() in NON_RETRYABLE_RELEASE_REASONS) {
            return OutageAction.HoldInRecoveryPrompt(stage = stage, code = code, retryable = false)
        }
        val outageStart = existingOutageStartedAtMs ?: nowMs
        if (nowMs - outageStart >= TOTAL_RECOVERY_BUDGET_MS) {
            return OutageAction.HoldInRecoveryPrompt(stage = stage, code = code, retryable = true)
        }
        return if (recovering) {
            OutageAction.WaitForServer(
                RecoverySubState.WaitingServerRecovery(
                    outageStartedAtMs = outageStart,
                    serverDeadlineMs = computeServerWaitDeadlineMs(nowMs, recoveryBudgetMs),
                    stage = stage,
                    code = code,
                ),
            )
        } else {
            OutageAction.StartClientReconnect(
                RecoverySubState.ClientReconnecting(
                    outageStartedAtMs = outageStart,
                    attemptIndex = 0,
                    stage = stage,
                    code = code,
                ),
            )
        }
    }

    /**
     * Decides how to react to a `session.released` event.
     */
    fun onSessionReleased(
        nowMs: Long,
        reason: String,
        explicitRetryable: Boolean?,
        existingOutageStartedAtMs: Long? = null,
    ): OutageAction {
        val normalized = reason.lowercase()
        val stage = when (normalized) {
            "taken_over" -> "session"
            "hdmi_unplugged", "alsa_open_failed", "alsa_io", "alsa_stalled", "alsa_xrun" -> "alsa"
            "fatal_decode_error", "codec_unsupported", "decode_error" -> "decode"
            "http_auth", "http_not_found", "ssrf_rejected", "http_timeout", "http_reset", "http_5xx", "http_truncated" -> "ingest"
            "critical_speaker_offline", "speaker_offline_critical" -> "speaker"
            else -> "transport"
        }
        if (!isReleaseReasonRetryable(normalized, explicitRetryable)) {
            return OutageAction.HoldInRecoveryPrompt(stage = stage, code = normalized, retryable = false)
        }
        val outageStart = existingOutageStartedAtMs ?: nowMs
        if (nowMs - outageStart >= TOTAL_RECOVERY_BUDGET_MS) {
            return OutageAction.HoldInRecoveryPrompt(stage = stage, code = normalized, retryable = true)
        }
        return OutageAction.StartClientReconnect(
            RecoverySubState.ClientReconnecting(
                outageStartedAtMs = outageStart,
                attemptIndex = 0,
                stage = stage,
                code = normalized,
            ),
        )
    }

    /**
     * Decides how to react to a WebSocket `Disconnected` event.
     */
    fun onWebSocketDisconnected(
        nowMs: Long,
        existingOutageStartedAtMs: Long? = null,
    ): OutageAction {
        val outageStart = existingOutageStartedAtMs ?: nowMs
        if (nowMs - outageStart >= TOTAL_RECOVERY_BUDGET_MS) {
            return OutageAction.HoldInRecoveryPrompt(
                stage = "transport",
                code = "ws_disconnected",
                retryable = true,
            )
        }
        return OutageAction.StartClientReconnect(
            RecoverySubState.ClientReconnecting(
                outageStartedAtMs = outageStart,
                attemptIndex = 0,
                stage = "transport",
                code = "ws_disconnected",
            ),
        )
    }

    /**
     * Returns the delay in ms until reconnect attempt [attemptIndex] should fire, or `null` when
     * the 4-attempt schedule or the 15 s total budget is exhausted.
     */
    fun nextClientAttemptDelayMs(
        outageStartedAtMs: Long,
        nowMs: Long,
        attemptIndex: Int,
    ): Long? {
        if (attemptIndex < 0 || attemptIndex >= CLIENT_RECONNECT_OFFSETS_MS.size) return null
        val elapsed = (nowMs - outageStartedAtMs).coerceAtLeast(0L)
        if (elapsed >= TOTAL_RECOVERY_BUDGET_MS) return null
        val targetMs = outageStartedAtMs + CLIENT_RECONNECT_OFFSETS_MS[attemptIndex]
        val remainingBudgetMs = TOTAL_RECOVERY_BUDGET_MS - elapsed
        val delayMs = (targetMs - nowMs).coerceAtLeast(0L)
        return if (delayMs >= remainingBudgetMs) null else delayMs
    }

    fun remainingBudgetMs(outageStartedAtMs: Long, nowMs: Long): Long =
        (TOTAL_RECOVERY_BUDGET_MS - (nowMs - outageStartedAtMs).coerceAtLeast(0L)).coerceAtLeast(0L)

    fun remainingBudgetSeconds(outageStartedAtMs: Long, nowMs: Long): Int =
        ceil(remainingBudgetMs(outageStartedAtMs, nowMs) / 1_000.0).toInt().coerceAtLeast(0)
}
