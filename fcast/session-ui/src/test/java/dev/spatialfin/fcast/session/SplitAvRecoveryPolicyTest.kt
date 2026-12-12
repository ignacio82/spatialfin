package dev.spatialfin.fcast.session

import dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SplitAvRecoveryPolicyTest {

    @Test
    fun `client reconnect schedule and total budget match spec constants`() {
        assertEquals(listOf(1_000L, 3_000L, 6_000L, 10_000L), SplitAvRecoveryPolicy.CLIENT_RECONNECT_OFFSETS_MS.toList())
        assertEquals(3_000L, SplitAvRecoveryPolicy.PER_ATTEMPT_TIMEOUT_MS)
        assertEquals(15_000L, SplitAvRecoveryPolicy.TOTAL_RECOVERY_BUDGET_MS)
        assertEquals(500L, SplitAvRecoveryPolicy.SERVER_WAIT_GRACE_MS)
        assertEquals(4_500L, SplitAvRecoveryPolicy.MAX_SERVER_RECOVERY_BUDGET_MS)
    }

    @Test
    fun `force takeover on reconnect is suppressed only after taken_over`() {
        assertTrue(SplitAvRecoveryPolicy.shouldUseForceTakeoverOnReconnect("ws_disconnected"))
        assertTrue(SplitAvRecoveryPolicy.shouldUseForceTakeoverOnReconnect(null))
        assertFalse(SplitAvRecoveryPolicy.shouldUseForceTakeoverOnReconnect("taken_over"))
        assertFalse(SplitAvRecoveryPolicy.shouldUseForceTakeoverOnReconnect("TAKEN_OVER"))
    }

    @Test
    fun `auto resume after recovery respects user pause ownership`() {
        assertTrue(SplitAvRecoveryPolicy.shouldAutoResumeAfterRecovery(PauseOwnership.SYSTEM_HOLD_RECOVERY))
        assertTrue(SplitAvRecoveryPolicy.shouldAutoResumeAfterRecovery(PauseOwnership.NONE))
        assertFalse(SplitAvRecoveryPolicy.shouldAutoResumeAfterRecovery(PauseOwnership.USER_PAUSED))
    }

    @Test
    fun `non-retryable release reasons never retry and retryable flag overrides`() {
        val takenOver = SplitAvRecoveryPolicy.onSessionReleased(
            nowMs = 1_000L,
            reason = "taken_over",
            explicitRetryable = false,
        )
        assertTrue(takenOver is SplitAvRecoveryPolicy.OutageAction.HoldInRecoveryPrompt)
        assertFalse((takenOver as SplitAvRecoveryPolicy.OutageAction.HoldInRecoveryPrompt).retryable)

        val authRevoked = SplitAvRecoveryPolicy.onSessionReleased(
            nowMs = 1_000L,
            reason = "auth_revoked",
            explicitRetryable = null,
        )
        assertTrue(authRevoked is SplitAvRecoveryPolicy.OutageAction.HoldInRecoveryPrompt)
        assertFalse((authRevoked as SplitAvRecoveryPolicy.OutageAction.HoldInRecoveryPrompt).retryable)

        val retryable = SplitAvRecoveryPolicy.onSessionReleased(
            nowMs = 1_000L,
            reason = "http_timeout",
            explicitRetryable = true,
        )
        assertTrue(retryable is SplitAvRecoveryPolicy.OutageAction.StartClientReconnect)

        val nonRetryableExplicit = SplitAvRecoveryPolicy.onSessionReleased(
            nowMs = 1_000L,
            reason = "http_timeout",
            explicitRetryable = false,
        )
        assertTrue(nonRetryableExplicit is SplitAvRecoveryPolicy.OutageAction.HoldInRecoveryPrompt)
    }

    @Test
    fun `audio interrupted waits for server recovery when recovering and respects budget`() {
        val wait = SplitAvRecoveryPolicy.onAudioInterrupted(
            nowMs = 10_000L,
            stage = "ingest",
            code = "http_timeout",
            retryable = true,
            recovering = true,
            recoveryBudgetMs = 4_500,
        )
        assertTrue(wait is SplitAvRecoveryPolicy.OutageAction.WaitForServer)
        assertEquals(
            15_000L,
            (wait as SplitAvRecoveryPolicy.OutageAction.WaitForServer).subState.serverDeadlineMs,
        )

        val exhausted = SplitAvRecoveryPolicy.onAudioInterrupted(
            nowMs = 26_000L,
            stage = "ingest",
            code = "http_timeout",
            retryable = true,
            recovering = true,
            recoveryBudgetMs = 4_500,
            existingOutageStartedAtMs = 10_000L,
        )
        assertTrue(exhausted is SplitAvRecoveryPolicy.OutageAction.HoldInRecoveryPrompt)
    }

    @Test
    fun `user playback toggle is ignored during RECOVERING phase only`() {
        assertTrue(SplitAvRecoveryPolicy.shouldIgnorePlaybackToggleDuring(TheaterSessionPhase.RECOVERING))
        assertFalse(SplitAvRecoveryPolicy.shouldIgnorePlaybackToggleDuring(TheaterSessionPhase.PLAYING))
        assertFalse(SplitAvRecoveryPolicy.shouldIgnorePlaybackToggleDuring(TheaterSessionPhase.RECOVERY_PROMPT))
        assertFalse(SplitAvRecoveryPolicy.shouldIgnorePlaybackToggleDuring(TheaterSessionPhase.FOLDED_BACK_LOCAL))
    }
}
