package dev.jdtech.jellyfin.player.local.presentation

import androidx.media3.common.Player
import dev.jdtech.jellyfin.player.core.domain.models.PlayerContentSource
import dev.jdtech.jellyfin.player.core.subtitles.AssFontCoordinator
import dev.jdtech.jellyfin.player.core.subtitles.AssFontSourceSpec
import dev.spatialfin.localsync.protocol.HostedChapterRef
import dev.spatialfin.localsync.protocol.HostedItemManifest
import dev.spatialfin.localsync.protocol.HostedStreamLabel
import dev.spatialfin.localsync.protocol.HostedSubtitleRef
import dev.spatialfin.localsync.protocol.LocalSyncRole
import dev.spatialfin.localsync.protocol.LocalSyncSessionState
import dev.spatialfin.localsync.protocol.LocalSyncUnderlay
import dev.spatialfin.localsync.protocol.PauseReason
import dev.spatialfin.localsync.service.GuestStreamCredentials
import dev.spatialfin.localsync.service.LocalSyncPlayerBridge
import dev.spatialfin.localsync.service.LocalSyncPlayerCommand
import dev.spatialfin.localsync.service.LocalSyncStatsSnapshot
import dev.spatialfin.localsync.service.LocalSyncUiAction
import dev.spatialfin.localsync.service.LocalSyncUiState
import dev.spatialfin.unified.sync.ActiveSyncMode
import dev.spatialfin.unified.sync.PlaybackSyncArbiter
import dev.spatialfin.unified.sync.SyncModeAcquireResult
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class LocalSyncPlayerCoordinatorTest {

    @Test
    fun `LOCAL_SYNC_GUEST content source capability flags enforce isolation`() {
        val src = PlayerContentSource.LOCAL_SYNC_GUEST
        assertFalse(src.persistsWatchProgress)
        assertFalse(src.exitsOnMediaEnd)
        assertFalse(src.allowsJellyfinRemoteControl)
        assertFalse(src.persistsLanguageOverrides)

        assertTrue(PlayerContentSource.JELLYFIN.persistsWatchProgress)
        assertTrue(PlayerContentSource.JELLYFIN.allowsJellyfinRemoteControl)
        assertTrue(PlayerContentSource.JELLYFIN.persistsLanguageOverrides)
    }

    @Test
    fun `buildGuestPlayerItem populates opaque stream url, sidecars, chapters, and font bundle`() {
        val manifest = HostedItemManifest(
            itemSeq = 2,
            mediaRevision = 1L,
            opaqueId = "item_2_abc",
            title = "Episode 2",
            durationMs = 2_400_000L,
            byteLength = 500_000_000L,
            mimeType = "video/x-matroska",
            fileExtension = "mkv",
            seriesName = "Cruise Show",
            seasonNumber = 1,
            episodeNumber = 2,
            fontBundlePath = "/v1/media/item_2_abc/fonts.bundle",
            mediaStreams = listOf(
                HostedStreamLabel(0, "audio", "aac", "jpn", "Japanese", "Japanese 5.1"),
            ),
            externalSubtitles = listOf(
                HostedSubtitleRef(0, "/v1/media/item_2_abc/sub/0", "application/x-subrip", "eng", "English"),
            ),
            chapters = listOf(HostedChapterRef("Intro", 30_000L)),
        )
        val creds = GuestStreamCredentials(
            sessionId = "sid",
            peerId = "peer1",
            hostIp = "192.168.49.1",
            httpPort = 44443,
            wsPort = 44444,
            hostSpki = "spki",
            sessionToken = "tok",
        )

        val item = LocalSyncPlayerCoordinator.buildGuestPlayerItem(manifest, creds)
        assertEquals(PlayerContentSource.LOCAL_SYNC_GUEST, item.contentSource)
        assertEquals("https://192.168.49.1:44443/v1/media/item_2_abc/stream.mkv", item.mediaSourceUri)
        assertEquals("https://192.168.49.1:44443/v1/media/item_2_abc/fonts.bundle", item.localSyncFontBundleUrl)
        assertEquals(1, item.externalSubtitles.size)
        assertEquals("https://192.168.49.1:44443/v1/media/item_2_abc/sub/0", item.externalSubtitles.first().uri.toString())
        assertEquals(1, item.chapters.size)
        assertEquals(1, item.mediaStreams.size)

        val fontSpec = AssFontCoordinator.specForPlayerItem(
            item = item,
            serverId = null,
            fetchAttachment = { _, _, _ -> null },
            localSyncFontBundleFetcher = { emptyList() },
        )
        assertTrue(fontSpec is AssFontSourceSpec.LocalMatroska)
        assertEquals(item.localSyncFontBundleUrl, (fontSpec as AssFontSourceSpec.LocalMatroska).uriString)

        val noFetcherSpec = AssFontCoordinator.specForPlayerItem(
            item = item,
            serverId = null,
            fetchAttachment = { _, _, _ -> null },
            localExtractor = { error("Must never fall back to localExtractor for LOCAL_SYNC_GUEST") },
            localSyncFontBundleFetcher = null,
        )
        assertEquals(AssFontSourceSpec.None, noFetcherSpec)
    }

    @Test
    fun `LocalSyncForwardingPlayer blocks MEDIA_PLAY during partner interruption pause`() {
        val bridge = FakeBridge()
        bridge.uiState.value = LocalSyncUiState(
            active = true,
            role = LocalSyncRole.GUEST,
            state = LocalSyncSessionState.PAUSED_INTERRUPTION,
            pauseReason = PauseReason.BT_NOISY,
            actorName = "Partner",
        )
        val delegate = mockk<Player>(relaxed = true)
        val coordinator = LocalSyncPlayerCoordinator(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            bridge = bridge,
            playerProvider = { delegate },
            isPassthroughAudioProvider = { false },
            guestOkHttpClientProvider = { null },
            onGuestLoadItem = { _, _, _ -> },
            mainHandler = mockk(relaxed = true),
        )

        val wrapped = coordinator.wrapMediaSessionPlayer(delegate)
        wrapped.play()

        assertEquals(0, bridge.userPlayCount)
        verify(exactly = 0) { delegate.play() }

        // User pause works when playing.
        bridge.uiState.value = bridge.uiState.value.copy(state = LocalSyncSessionState.PLAYING)
        wrapped.pause()
        assertEquals(1, bridge.userPauseCount)
        verify(exactly = 0) { delegate.pause() }
    }

    @Test
    fun `PlaybackSyncArbiter enforces mutual exclusion across sync modes`() {
        val arbiter = PlaybackSyncArbiter()
        assertEquals(SyncModeAcquireResult.Acquired, arbiter.tryAcquire(ActiveSyncMode.LOCAL_WATCH_TOGETHER))
        val conflict = arbiter.tryAcquire(ActiveSyncMode.SPLIT_AV)
        assertTrue(conflict is SyncModeAcquireResult.Conflict)
        assertEquals(ActiveSyncMode.LOCAL_WATCH_TOGETHER, (conflict as SyncModeAcquireResult.Conflict).activeMode)

        arbiter.release(ActiveSyncMode.LOCAL_WATCH_TOGETHER)
        assertEquals(SyncModeAcquireResult.Acquired, arbiter.tryAcquire(ActiveSyncMode.SPLIT_AV))
    }

    @Test
    fun `currentTelemetryOrNull maps LocalSyncStatsSnapshot cleanly`() {
        val bridge = FakeBridge()
        bridge.statsSnapshot.value = LocalSyncStatsSnapshot(
            active = true,
            role = LocalSyncRole.GUEST,
            underlay = LocalSyncUnderlay.HOTSPOT,
            endpointLabel = "192.168.49.1:44443",
            peerCount = 2,
            rttMs = 6L,
            clockOffsetMs = -12L,
            smoothedDriftMs = 14L,
            playbackSpeed = 1.005f,
            hardSeekCount30s = 0,
            httpBytesTransferred = 4_194_304L,
            httpErrorCount = 0L,
            guestRamBufferMs = 45_000L,
            lastPauseCause = "USER",
        )
        val coordinator = LocalSyncPlayerCoordinator(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            bridge = bridge,
            playerProvider = { mockk(relaxed = true) },
            isPassthroughAudioProvider = { false },
            guestOkHttpClientProvider = { null },
            onGuestLoadItem = { _, _, _ -> },
            mainHandler = mockk(relaxed = true),
        )
        val telemetry = coordinator.currentTelemetryOrNull()
        assertNotNull(telemetry)
        assertEquals("GUEST", telemetry!!.role)
        assertEquals("HOTSPOT", telemetry.underlay)
        assertEquals(6L, telemetry.rttMs)
        assertEquals(45_000L, telemetry.guestRamBufferMs)
    }

    private class FakeBridge : LocalSyncPlayerBridge {
        override val uiState = MutableStateFlow(LocalSyncUiState())
        override val statsSnapshot = MutableStateFlow<LocalSyncStatsSnapshot?>(null)
        override val commands = MutableSharedFlow<LocalSyncPlayerCommand>()
        var userPlayCount = 0
        var userPauseCount = 0

        override fun dispatchUiAction(action: LocalSyncUiAction) = Unit
        override fun onUserPlay(currentPositionMs: Long) { userPlayCount++ }
        override fun onUserPause(currentPositionMs: Long) { userPauseCount++ }
        override fun onUserSeek(targetPositionMs: Long) = Unit
        override fun onUserSkipIntro(targetPositionMs: Long) = Unit
        override fun onUserSelectItem(itemSeq: Int) = Unit
        override fun onInterruption(reason: PauseReason, currentPositionMs: Long) = Unit
        override fun onBufferingChanged(buffering: Boolean, bufferedDurationMs: Long, currentPositionMs: Long) = Unit
        override fun onBarrierPlayerReady(barrierSeq: Long) = Unit
        override fun onScheduledStartExecuted(barrierSeq: Long) = Unit
        override fun onItemEnded() = Unit
        override fun onDecoderUnsupported(reason: String) = Unit
        override fun onPositionSample(currentPositionMs: Long, bufferedDurationMs: Long, isPlaying: Boolean, isPassthroughAudio: Boolean) = Unit
    }
}
