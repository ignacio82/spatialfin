package dev.spatialfin.unified.remote

import android.os.Looper
import androidx.media3.common.DeviceInfo
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import dev.jdtech.jellyfin.remote.RemotePlaybackClock
import dev.jdtech.jellyfin.remote.RemotePlaybackClockState
import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.PlayerStateInfo
import org.jellyfin.sdk.model.api.SessionInfoDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RemoteControlMediaPlayerTest {

    private class FakeDelegate(
        initialSession: SessionInfoDto?,
        initialClock: RemotePlaybackClockState?,
        initialSessions: List<SessionInfoDto> = listOfNotNull(initialSession),
    ) : RemoteControlMediaPlayer.Delegate {
        override val ownUserRemoteSession = MutableStateFlow(initialSession)
        override val ownUserRemoteSessions = MutableStateFlow(initialSessions)
        override val ownUserPlaybackClockState = MutableStateFlow(initialClock)
        override val baseUrl: String = "http://jf.local"
        override val accessToken: String = "tok-1"

        val playWhenReadyCalls = mutableListOf<Pair<String, Boolean>>()
        val seekToCalls = mutableListOf<Triple<String, Long, Boolean>>()
        val seekByCalls = mutableListOf<Pair<String, Long>>()
        val setVolumeCalls = mutableListOf<Triple<String, Int, Boolean>>()
        val adjustVolumeCalls = mutableListOf<Pair<String, Int>>()
        val toggleMuteCalls = mutableListOf<String>()

        override fun setPlayWhenReady(sessionId: String, playWhenReady: Boolean) {
            playWhenReadyCalls.add(sessionId to playWhenReady)
        }

        override fun seekTo(sessionId: String, positionTicks: Long, immediate: Boolean) {
            seekToCalls.add(Triple(sessionId, positionTicks, immediate))
        }

        override fun seekBy(sessionId: String, deltaSeconds: Long) {
            seekByCalls.add(sessionId to deltaSeconds)
        }

        override fun setVolume(sessionId: String, volumePercent: Int, immediate: Boolean) {
            setVolumeCalls.add(Triple(sessionId, volumePercent, immediate))
        }

        override fun adjustVolumeBy(sessionId: String, deltaPercent: Int) {
            adjustVolumeCalls.add(sessionId to deltaPercent)
        }

        override fun toggleMute(sessionId: String) {
            toggleMuteCalls.add(sessionId)
        }
    }

    private fun buildSession(
        id: String = "sess-1",
        deviceName: String = "Living Room TV",
        durationMs: Long? = 600_000L,
        canSeek: Boolean = true,
        isPaused: Boolean = false,
        volumeLevel: Int = 65,
        isMuted: Boolean = false,
    ): SessionInfoDto {
        val item = mockk<BaseItemDto>(relaxed = true) {
            every { this@mockk.id } returns UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
            every { name } returns "Dune: Part Two"
            every { seriesName } returns null
            every { runTimeTicks } returns durationMs?.times(RemotePlaybackClock.TICKS_PER_MILLISECOND)
            every { imageTags } returns null
        }
        val playState = mockk<PlayerStateInfo>(relaxed = true) {
            every { this@mockk.isPaused } returns isPaused
            every { this@mockk.canSeek } returns canSeek
            every { this@mockk.positionTicks } returns 30_000L * RemotePlaybackClock.TICKS_PER_MILLISECOND
            every { this@mockk.volumeLevel } returns volumeLevel
            every { this@mockk.isMuted } returns isMuted
        }
        return mockk(relaxed = true) {
            every { this@mockk.id } returns id
            every { this@mockk.deviceName } returns deviceName
            every { client } returns "SpatialFin TV"
            every { nowPlayingItem } returns item
            every { this@mockk.playState } returns playState
        }
    }

    @Test
    fun `exposes remote device info, 10s seek increments, header artwork bytes, and maps stop strictly to local teardown`() {
        val session = buildSession(durationMs = 600_000L, canSeek = true, isPaused = false, volumeLevel = 65)
        val clock = RemotePlaybackClock.fromSession(session, nowElapsedMs = 1_000L)
        val delegate = FakeDelegate(session, clock)
        var localTeardownCount = 0
        val sampleArt = byteArrayOf(1, 2, 3, 4)

        val player = RemoteControlMediaPlayer(
            looper = Looper.getMainLooper(),
            delegate = delegate,
            onLocalStopTeardown = { localTeardownCount++ },
            artworkLoader = { _, _, _ -> sampleArt },
            elapsedRealtimeProvider = { 1_000L },
            mainDispatcher = UnconfinedTestDispatcher(),
            ioDispatcher = UnconfinedTestDispatcher(),
        )

        assertEquals(DeviceInfo.PLAYBACK_TYPE_REMOTE, player.deviceInfo.playbackType)
        assertEquals(0, player.deviceInfo.minVolume)
        assertEquals(100, player.deviceInfo.maxVolume)
        assertEquals(65, player.deviceVolume)
        assertEquals(10_000L, player.seekBackIncrement)
        assertEquals(10_000L, player.seekForwardIncrement)
        assertTrue(player.isCommandAvailable(Player.COMMAND_PLAY_PAUSE))
        assertTrue(player.isCommandAvailable(Player.COMMAND_STOP))
        assertTrue(player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM))
        assertTrue(player.isCommandAvailable(Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS))
        assertTrue(player.isCommandAvailable(Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS))
        assertEquals("Dune: Part Two", player.mediaMetadata.title?.toString())
        assertEquals("Remote · Living Room TV", player.mediaMetadata.artist?.toString())
        assertNull(player.mediaMetadata.artworkUri)
        assertTrue(player.mediaMetadata.artworkData.contentEquals(sampleArt))

        // Play/pause, seek, volume, mute
        player.pause()
        assertEquals(listOf("sess-1" to false), delegate.playWhenReadyCalls)

        player.seekBack()
        player.seekForward()
        assertEquals(listOf("sess-1" to -10L, "sess-1" to 10L), delegate.seekByCalls)

        player.seekTo(120_000L)
        assertEquals(listOf(Triple("sess-1", 120_000L * 10_000L, true)), delegate.seekToCalls)

        player.setDeviceVolume(80, 0)
        assertEquals(listOf(Triple("sess-1", 80, true)), delegate.setVolumeCalls)

        player.increaseDeviceVolume(0)
        player.decreaseDeviceVolume(0)
        assertEquals(listOf("sess-1" to 5, "sess-1" to -5), delegate.adjustVolumeCalls)

        player.setDeviceMuted(true, 0)
        assertEquals(listOf("sess-1"), delegate.toggleMuteCalls)

        // Stop triggers ONLY local teardown and never sends remote Stop
        player.stop()
        assertEquals(1, localTeardownCount)

        player.release()
    }

    @Test
    fun `live stream omits COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM`() {
        val liveSession = buildSession(durationMs = null, canSeek = false)
        val clock = RemotePlaybackClock.fromSession(liveSession, nowElapsedMs = 1_000L)
        val delegate = FakeDelegate(liveSession, clock)

        val player = RemoteControlMediaPlayer(
            looper = Looper.getMainLooper(),
            delegate = delegate,
            onLocalStopTeardown = {},
            artworkLoader = { _, _, _ -> null },
            elapsedRealtimeProvider = { 1_000L },
            mainDispatcher = UnconfinedTestDispatcher(),
            ioDispatcher = UnconfinedTestDispatcher(),
        )

        assertFalse(player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM))
        player.release()
    }

    @Test
    fun `shows device index count in artist metadata when multiple own-user devices are active`() {
        val xrSession = buildSession(id = "sess-xr", deviceName = "Galaxy XR")
        val tabletSession = buildSession(id = "sess-tab", deviceName = "Pixel Tablet")
        val clock = RemotePlaybackClock.fromSession(xrSession, nowElapsedMs = 1_000L)
        val delegate = FakeDelegate(
            initialSession = xrSession,
            initialClock = clock,
            initialSessions = listOf(xrSession, tabletSession),
        )

        val player = RemoteControlMediaPlayer(
            looper = Looper.getMainLooper(),
            delegate = delegate,
            onLocalStopTeardown = {},
            artworkLoader = { _, _, _ -> null },
            elapsedRealtimeProvider = { 1_000L },
            mainDispatcher = UnconfinedTestDispatcher(),
            ioDispatcher = UnconfinedTestDispatcher(),
        )

        assertEquals("Remote · Galaxy XR (1/2)", player.mediaMetadata.artist?.toString())

        delegate.ownUserRemoteSession.value = tabletSession
        delegate.ownUserPlaybackClockState.value =
            RemotePlaybackClock.fromSession(tabletSession, nowElapsedMs = 2_000L)
        assertEquals("Remote · Pixel Tablet (2/2)", player.mediaMetadata.artist?.toString())

        player.release()
    }
}
