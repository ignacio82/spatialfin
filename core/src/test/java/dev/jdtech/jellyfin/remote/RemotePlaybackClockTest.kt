package dev.jdtech.jellyfin.remote

import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.PlayerStateInfo
import org.jellyfin.sdk.model.api.SessionInfoDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemotePlaybackClockTest {

    private val itemId1 = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
    private val itemId2 = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb")

    private fun session(
        id: String = "sess-1",
        itemId: UUID = itemId1,
        positionMs: Long = 10_000L,
        durationMs: Long? = 600_000L,
        isPaused: Boolean = false,
        volumeLevel: Int? = 60,
        isMuted: Boolean = false,
    ): SessionInfoDto {
        val nowPlaying = mockk<BaseItemDto>(relaxed = true) {
            every { this@mockk.id } returns itemId
            every { runTimeTicks } returns durationMs?.times(RemotePlaybackClock.TICKS_PER_MILLISECOND)
        }
        val playState = mockk<PlayerStateInfo>(relaxed = true) {
            every { positionTicks } returns positionMs * RemotePlaybackClock.TICKS_PER_MILLISECOND
            every { this@mockk.isPaused } returns isPaused
            every { this@mockk.volumeLevel } returns volumeLevel
            every { this@mockk.isMuted } returns isMuted
        }
        return mockk(relaxed = true) {
            every { this@mockk.id } returns id
            every { this@mockk.nowPlayingItem } returns nowPlaying
            every { this@mockk.playState } returns playState
        }
    }

    @Test
    fun `extrapolates smoothly while playing and avoids jitter within 1500ms deadband`() {
        val initial = RemotePlaybackClock.reconcile(
            current = null,
            session = session(positionMs = 10_000L, isPaused = false),
            nowElapsedMs = 1_000L,
        )!!
        assertEquals(15_000L, initial.currentPositionMs(6_000L))

        // Server reports 14_200ms at t=6_000 (800ms drift <= 1500ms) -> keep original anchor
        val afterSmallDrift = RemotePlaybackClock.reconcile(
            current = initial,
            session = session(positionMs = 14_200L, isPaused = false),
            nowElapsedMs = 6_000L,
        )!!
        assertEquals(1_000L, afterSmallDrift.anchorElapsedMs)
        assertEquals(15_000L, afterSmallDrift.currentPositionMs(6_000L))

        // Server reports 20_000ms at t=6_000 (5000ms drift > 1500ms) -> re-anchor
        val afterLargeDrift = RemotePlaybackClock.reconcile(
            current = afterSmallDrift,
            session = session(positionMs = 20_000L, isPaused = false),
            nowElapsedMs = 6_000L,
        )!!
        assertEquals(6_000L, afterLargeDrift.anchorElapsedMs)
        assertEquals(20_000L, afterLargeDrift.currentPositionMs(6_000L))
    }

    @Test
    fun `optimistic play pause fence resists stale echoes for 2500ms and closes early on match`() {
        val initial = RemotePlaybackClock.fromSession(session(isPaused = false), nowElapsedMs = 1_000L)!!
        val optimistic = RemotePlaybackClock.applyOptimisticPlayPause(initial, isPaused = true, nowElapsedMs = 2_000L)
        assertTrue(optimistic.isPaused)

        // Stale server frame still says playing at t=3_000 -> fence holds paused
        val duringFence = RemotePlaybackClock.reconcile(
            current = optimistic,
            session = session(isPaused = false),
            nowElapsedMs = 3_000L,
        )!!
        assertTrue(duringFence.isPaused)

        // Matching server frame arrives -> fence closes early
        val matched = RemotePlaybackClock.reconcile(
            current = duringFence,
            session = session(isPaused = true),
            nowElapsedMs = 3_200L,
        )!!
        assertTrue(matched.isPaused)
        assertEquals(0L, matched.pendingPlayPauseFenceUntilMs)

        // After fence expires without match -> reverts to authoritative server state
        val expired = RemotePlaybackClock.reconcile(
            current = optimistic,
            session = session(isPaused = false),
            nowElapsedMs = 5_000L,
        )!!
        assertFalse(expired.isPaused)
    }

    @Test
    fun `optimistic seek fence resists stale echoes and closes within 3000ms tolerance`() {
        val initial = RemotePlaybackClock.fromSession(session(positionMs = 10_000L), nowElapsedMs = 1_000L)!!
        val sought = RemotePlaybackClock.applyOptimisticSeek(initial, targetPositionMs = 120_000L, nowElapsedMs = 2_000L)
        assertEquals(120_000L, sought.currentPositionMs(2_000L))

        // Stale echo still at 12s -> ignored while fenced
        val stale = RemotePlaybackClock.reconcile(
            current = sought,
            session = session(positionMs = 12_000L),
            nowElapsedMs = 3_000L,
        )!!
        assertEquals(121_000L, stale.currentPositionMs(3_000L))

        // Server echoes 121_500ms (within 3000ms of 120_000ms) -> fence closes early
        val confirmed = RemotePlaybackClock.reconcile(
            current = stale,
            session = session(positionMs = 121_500L),
            nowElapsedMs = 3_500L,
        )!!
        assertEquals(0L, confirmed.pendingSeekFenceUntilMs)
        assertEquals(121_500L, confirmed.currentPositionMs(3_500L))
    }

    @Test
    fun `optimistic volume fence resists stale echoes and rollbackPending clears fences`() {
        val initial = RemotePlaybackClock.fromSession(session(volumeLevel = 50, isMuted = false), nowElapsedMs = 1_000L)!!
        val volChanged = RemotePlaybackClock.applyOptimisticVolume(initial, volumePercent = 80, isMuted = false, nowElapsedMs = 2_000L)

        val stale = RemotePlaybackClock.reconcile(
            current = volChanged,
            session = session(volumeLevel = 50, isMuted = false),
            nowElapsedMs = 3_000L,
        )!!
        assertEquals(80, stale.volumePercent)

        val rolledBack = RemotePlaybackClock.rollbackPending(
            lastServerSession = session(volumeLevel = 50, isMuted = false),
            nowElapsedMs = 3_100L,
        )!!
        assertEquals(50, rolledBack.volumePercent)
        assertEquals(0L, rolledBack.pendingVolumeFenceUntilMs)
    }

    @Test
    fun `live or zero runtime sets durationMs null and non-seekable`() {
        val live = RemotePlaybackClock.fromSession(session(durationMs = null), nowElapsedMs = 1_000L)!!
        assertNull(live.durationMs)
        assertFalse(live.isSeekable)

        val zero = RemotePlaybackClock.fromSession(session(durationMs = 0L), nowElapsedMs = 1_000L)!!
        assertNull(zero.durationMs)
        assertFalse(zero.isSeekable)
    }

    @Test
    fun `item transition resets clock state cleanly`() {
        val ep1 = RemotePlaybackClock.fromSession(session(itemId = itemId1, positionMs = 500_000L), nowElapsedMs = 1_000L)!!
        val ep2 = RemotePlaybackClock.reconcile(
            current = ep1,
            session = session(itemId = itemId2, positionMs = 0L),
            nowElapsedMs = 2_000L,
        )!!
        assertEquals(itemId2, ep2.itemId)
        assertEquals(0L, ep2.currentPositionMs(2_000L))
    }
}
