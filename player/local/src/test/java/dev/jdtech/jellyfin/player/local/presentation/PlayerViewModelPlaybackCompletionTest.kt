package dev.jdtech.jellyfin.player.local.presentation

import android.app.Application
import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import dev.jdtech.jellyfin.models.SpatialFinSegment
import dev.jdtech.jellyfin.models.SpatialFinSegmentType
import dev.jdtech.jellyfin.player.core.domain.models.PlayerContentSource
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import dev.jdtech.jellyfin.player.local.domain.PlaylistManager
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.repository.LocalMediaRepository
import dev.jdtech.jellyfin.repository.NetworkMediaRepository
import dev.jdtech.jellyfin.session.ActiveSessionObserver
import dev.jdtech.jellyfin.session.ActiveSessionSnapshot
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.settings.domain.XrProcessPreferenceBridge
import dev.spatialfin.unified.applock.AppLockManager
import dev.spatialfin.unified.applock.AppLockObserver
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlayerViewModelPlaybackCompletionTest {

    private data class RecordedStop(
        val sourceType: XrProcessPreferenceBridge.StopSourceType,
        val itemId: UUID?,
        val positionMs: Long,
        val durationMs: Long,
        val playedPercentage: Int,
        val markedPlayed: Boolean,
    )

    private class RecordingBridge : XrProcessPreferenceBridge by XrProcessPreferenceBridge.NoOp {
        val stops = mutableListOf<RecordedStop>()

        override fun reportStopAndMaybeRunHygiene(
            sourceType: XrProcessPreferenceBridge.StopSourceType,
            itemId: UUID?,
            localMediaId: Long?,
            networkVideoId: String?,
            positionMs: Long,
            durationMs: Long,
            playedPercentage: Int,
            markedPlayed: Boolean,
            runHygiene: Boolean,
            serverId: String?,
            userId: UUID?,
            expectedSessionEpoch: Long,
        ) {
            stops += RecordedStop(
                sourceType = sourceType,
                itemId = itemId,
                positionMs = positionMs,
                durationMs = durationMs,
                playedPercentage = playedPercentage,
                markedPlayed = markedPlayed,
            )
        }
    }

    private lateinit var app: Application
    private lateinit var prefs: AppPreferences
    private val testDispatcher = StandardTestDispatcher()
    private val stores = mutableListOf<ViewModelStore>()
    private val userId = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        app = RuntimeEnvironment.getApplication()
        val sp = app.getSharedPreferences("pvm_completion_test_${UUID.randomUUID()}", Context.MODE_PRIVATE)
        sp.edit().clear().commit()
        prefs = AppPreferences(sp)
    }

    @After
    fun tearDown() {
        stores.forEach { runCatching { it.clear() } }
        stores.clear()
        Dispatchers.resetMain()
    }

    private fun buildViewModel(
        playlistManager: PlaylistManager = mockk(relaxed = true),
        repository: JellyfinRepository = mockk(relaxed = true),
        bridge: RecordingBridge = RecordingBridge(),
    ): PlayerViewModel {
        val lockObserver = object : AppLockObserver {
            override val lockState = MutableStateFlow(AppLockManager.LockState.UNLOCKED)
            override val enrollmentVersion = MutableStateFlow(0L)
        }
        val sessionStateFlow = MutableStateFlow(
            ActiveSessionSnapshot(
                isLoading = false,
                isAuthenticated = true,
                serverId = "srv-1",
                userId = userId,
                sessionEpoch = 3L,
            ),
        )
        val sessionObserver = object : ActiveSessionObserver {
            override val activeSessionState = sessionStateFlow
            override suspend fun ensureInitialized() = sessionStateFlow.value
        }
        val store = ViewModelStore().also { stores.add(it) }
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return PlayerViewModel(
                    application = app,
                    playlistManager = playlistManager,
                    repository = repository,
                    localMediaRepository = mockk<LocalMediaRepository>(relaxed = true),
                    networkMediaRepository = mockk<NetworkMediaRepository>(relaxed = true),
                    appPreferences = prefs,
                    savedStateHandle = SavedStateHandle(),
                    activeSessionObserver = sessionObserver,
                    appLockObserver = lockObserver,
                    xrProcessPreferenceBridge = bridge,
                    database = null,
                ) as T
            }
        }
        return ViewModelProvider(store, factory)[PlayerViewModel::class.java]
    }

    private suspend fun kotlinx.coroutines.test.TestScope.initWithItems(
        vm: PlayerViewModel,
        playlistManager: PlaylistManager,
        fakePlayer: Player,
        queue: List<PlayerItem>,
    ) {
        val first = queue.first()
        coEvery {
            playlistManager.getInitialItem(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns first
        vm.replacePlayer(fakePlayer)
        vm.initializePlayer(first.itemId, "Episode", startFromBeginning = true)
        runCurrent()
        vm.setQueueItemsForTest(queue)
    }

    private fun mockPlayerFor(
        mediaId: String,
        positionMs: Long,
        durationMs: Long,
        playbackState: Int = Player.STATE_READY,
        hasNext: Boolean = false,
        isPlaying: Boolean = true,
    ): Player {
        val mediaItem = MediaItem.Builder().setMediaId(mediaId).build()
        return mockk(relaxed = true) {
            every { currentMediaItem } returns mediaItem
            every { currentPosition } returns positionMs
            every { duration } returns durationMs
            every { this@mockk.playbackState } returns playbackState
            every { hasNextMediaItem() } returns hasNext
            every { this@mockk.isPlaying } returns isPlaying
            every { playWhenReady } returns isPlaying
            every { mediaItemCount } returns if (hasNext) 2 else 1
            every { currentMediaItemIndex } returns 0
        }
    }

    private fun runViewModelTest(block: suspend kotlinx.coroutines.test.TestScope.() -> Unit) =
        runTest(testDispatcher) {
            try {
                block()
            } finally {
                stores.forEach { runCatching { it.clear() } }
                stores.clear()
            }
        }

    @Test
    fun `STATE_ENDED immediately reports completed stop, suppresses progress updates, and deduplicates termination`() =
        runViewModelTest {
            val bridge = RecordingBridge()
            val repo = mockk<JellyfinRepository>(relaxed = true)
            val playlist = mockk<PlaylistManager>(relaxed = true)
            val vm = buildViewModel(playlistManager = playlist, repository = repo, bridge = bridge)
            val movieId = UUID.randomUUID()
            val movieItem = PlayerItem(
                name = "Test Movie",
                itemId = movieId,
                mediaSourceId = "src-1",
                playbackPosition = 0L,
                runtimeMs = 600_000L,
                contentSource = PlayerContentSource.JELLYFIN,
            )
            // Even when ExoPlayer's final position is slightly short of runtime, STATE_ENDED means EOF.
            val fakePlayer = mockPlayerFor(
                mediaId = movieId.toString(),
                positionMs = 595_000L,
                durationMs = 600_000L,
                playbackState = Player.STATE_ENDED,
                hasNext = false,
                isPlaying = false,
            )
            initWithItems(vm, playlist, fakePlayer, listOf(movieItem))

            vm.onPlaybackStateChanged(Player.STATE_ENDED)

            assertEquals(1, bridge.stops.size)
            val stop = bridge.stops.single()
            assertEquals(movieId, stop.itemId)
            assertEquals(100, stop.playedPercentage)
            assertTrue(stop.markedPlayed)
            assertEquals(600_000L, stop.positionMs)

            // Trailing pause/exit progress updates must not race after stop.
            vm.updatePlaybackProgress()
            runCurrent()
            coVerify(exactly = 0) { repo.postPlaybackProgress(any(), any(), any(), any(), any()) }

            // Process termination must not double-report stop.
            vm.prepareForProcessTermination()
            assertEquals(1, bridge.stops.size)
        }

    @Test
    fun `onPlayWhenReadyChanged END_OF_MEDIA_ITEM reports completed stop and advances to next episode`() =
        runViewModelTest {
            val bridge = RecordingBridge()
            val playlist = mockk<PlaylistManager>(relaxed = true)
            val vm = buildViewModel(playlistManager = playlist, bridge = bridge)
            val ep1Id = UUID.randomUUID()
            val ep2Id = UUID.randomUUID()
            val ep1 = PlayerItem(
                name = "Episode 1",
                itemId = ep1Id,
                mediaSourceId = "src-1",
                playbackPosition = 0L,
                runtimeMs = 1_200_000L,
                contentSource = PlayerContentSource.JELLYFIN,
            )
            val ep2 = PlayerItem(
                name = "Episode 2",
                itemId = ep2Id,
                mediaSourceId = "src-2",
                playbackPosition = 0L,
                runtimeMs = 1_200_000L,
                contentSource = PlayerContentSource.JELLYFIN,
            )
            val fakePlayer = mockPlayerFor(
                mediaId = ep1Id.toString(),
                positionMs = 1_198_000L,
                durationMs = 1_200_000L,
                playbackState = Player.STATE_READY,
                hasNext = true,
                isPlaying = false,
            )
            initWithItems(vm, playlist, fakePlayer, listOf(ep1, ep2))

            vm.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM)
            runCurrent()

            assertEquals(1, bridge.stops.size)
            val stop = bridge.stops.single()
            assertEquals(ep1Id, stop.itemId)
            assertEquals(100, stop.playedPercentage)
            assertTrue(stop.markedPlayed)
            verify(exactly = 1) { fakePlayer.seekToNextMediaItem() }
            verify(atLeast = 1) { fakePlayer.play() }
        }

    @Test
    fun `auto onMediaItemTransition reports previous episode completed even without pauseAtEndOfMediaItems`() =
        runViewModelTest {
            val bridge = RecordingBridge()
            val playlist = mockk<PlaylistManager>(relaxed = true)
            val vm = buildViewModel(playlistManager = playlist, bridge = bridge)
            val ep1Id = UUID.randomUUID()
            val ep2Id = UUID.randomUUID()
            val ep1 = PlayerItem(
                name = "Episode 1",
                itemId = ep1Id,
                mediaSourceId = "src-1",
                playbackPosition = 0L,
                runtimeMs = 1_000_000L,
                contentSource = PlayerContentSource.JELLYFIN,
            )
            val ep2 = PlayerItem(
                name = "Episode 2",
                itemId = ep2Id,
                mediaSourceId = "src-2",
                playbackPosition = 0L,
                runtimeMs = 1_000_000L,
                contentSource = PlayerContentSource.JELLYFIN,
            )
            val ep1Media = MediaItem.Builder().setMediaId(ep1Id.toString()).build()
            val ep2Media = MediaItem.Builder().setMediaId(ep2Id.toString()).build()
            var currentMedia = ep1Media
            var currentPos = 980_000L
            val fakePlayer = mockk<Player>(relaxed = true) {
                every { currentMediaItem } answers { currentMedia }
                every { currentPosition } answers { currentPos }
                every { duration } returns 1_000_000L
                every { playbackState } returns Player.STATE_READY
                every { isPlaying } returns true
                every { mediaItemCount } returns 2
                every { currentMediaItemIndex } returns 0
            }
            initWithItems(vm, playlist, fakePlayer, listOf(ep1, ep2))

            // Snapshot ep1 while playing
            vm.capturePlaybackSnapshot()

            // ExoPlayer auto-advances directly to ep2
            currentMedia = ep2Media
            currentPos = 0L
            vm.onMediaItemTransition(ep2Media, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)

            assertEquals(1, bridge.stops.size)
            val stop = bridge.stops.single()
            assertEquals(ep1Id, stop.itemId)
            assertEquals(100, stop.playedPercentage)
            assertTrue(stop.markedPlayed)
        }

    @Test
    fun `skipSegment on OUTRO marks episode watched and reports stop when advancing to next episode`() =
        runViewModelTest {
            val bridge = RecordingBridge()
            val repo = mockk<JellyfinRepository>(relaxed = true)
            val playlist = mockk<PlaylistManager>(relaxed = true)
            coEvery { repo.markAsPlayed(any()) } returns Unit
            val vm = buildViewModel(playlistManager = playlist, repository = repo, bridge = bridge)
            val ep1Id = UUID.randomUUID()
            val ep2Id = UUID.randomUUID()
            val ep1 = PlayerItem(
                name = "Episode 1",
                itemId = ep1Id,
                mediaSourceId = "src-1",
                playbackPosition = 0L,
                runtimeMs = 1_000_000L,
                contentSource = PlayerContentSource.JELLYFIN,
            )
            val ep2 = PlayerItem(
                name = "Episode 2",
                itemId = ep2Id,
                mediaSourceId = "src-2",
                playbackPosition = 0L,
                runtimeMs = 1_000_000L,
                contentSource = PlayerContentSource.JELLYFIN,
            )
            val fakePlayer = mockPlayerFor(
                mediaId = ep1Id.toString(),
                positionMs = 840_000L, // 84% - inside outro but below 90%
                durationMs = 1_000_000L,
                playbackState = Player.STATE_READY,
                hasNext = true,
                isPlaying = true,
            )
            initWithItems(vm, playlist, fakePlayer, listOf(ep1, ep2))

            val outro = SpatialFinSegment(
                type = SpatialFinSegmentType.OUTRO,
                startTicks = 830_000L,
                endTicks = 1_000_000L,
            )
            vm.skipSegment(outro)
            runCurrent()

            assertEquals(1, bridge.stops.size)
            val stop = bridge.stops.single()
            assertEquals(ep1Id, stop.itemId)
            assertTrue("Skipping OUTRO must mark episode played", stop.markedPlayed)
            verify(exactly = 1) { fakePlayer.seekToNextMediaItem() }
        }

    @Test
    fun `prepareForProcessTermination uses preserved snapshot when player duration is TIME_UNSET after stop`() =
        runViewModelTest {
            val bridge = RecordingBridge()
            val playlist = mockk<PlaylistManager>(relaxed = true)
            val vm = buildViewModel(playlistManager = playlist, bridge = bridge)
            val movieId = UUID.randomUUID()
            val movieItem = PlayerItem(
                name = "Stopped Movie",
                itemId = movieId,
                mediaSourceId = "src-1",
                playbackPosition = 0L,
                runtimeMs = 1_000_000L,
                contentSource = PlayerContentSource.JELLYFIN,
            )
            var currentPos = 930_000L
            var currentDur = 1_000_000L
            var currentState = Player.STATE_READY
            val movieMedia = MediaItem.Builder().setMediaId(movieId.toString()).build()
            val fakePlayer = mockk<Player>(relaxed = true) {
                every { currentMediaItem } returns movieMedia
                every { currentPosition } answers { currentPos }
                every { duration } answers { currentDur }
                every { playbackState } answers { currentState }
            }
            initWithItems(vm, playlist, fakePlayer, listOf(movieItem))

            // Snapshot captured in onPause / before player.stop()
            vm.capturePlaybackSnapshot()

            // Simulate player.stop() resetting ExoPlayer state & duration to TIME_UNSET
            currentPos = 0L
            currentDur = C.TIME_UNSET
            currentState = Player.STATE_IDLE

            vm.prepareForProcessTermination()

            assertEquals(1, bridge.stops.size)
            val stop = bridge.stops.single()
            assertEquals(movieId, stop.itemId)
            assertEquals(930_000L, stop.positionMs)
            assertEquals(1_000_000L, stop.durationMs)
            assertEquals(93, stop.playedPercentage)
            assertTrue(stop.markedPlayed)
        }

    @Test
    fun `reloading same media item via clearMediaItems does not falsely report playback stop`() =
        runViewModelTest {
            val bridge = RecordingBridge()
            val playlist = mockk<PlaylistManager>(relaxed = true)
            val vm = buildViewModel(playlistManager = playlist, bridge = bridge)
            val movieId = UUID.randomUUID()
            val movieItem = PlayerItem(
                name = "Reloaded Movie",
                itemId = movieId,
                mediaSourceId = "src-1",
                playbackPosition = 0L,
                runtimeMs = 1_000_000L,
                contentSource = PlayerContentSource.JELLYFIN,
            )
            val movieMedia = MediaItem.Builder().setMediaId(movieId.toString()).build()
            val fakePlayer = mockPlayerFor(
                mediaId = movieId.toString(),
                positionMs = 300_000L,
                durationMs = 1_000_000L,
                playbackState = Player.STATE_READY,
            )
            initWithItems(vm, playlist, fakePlayer, listOf(movieItem))
            vm.capturePlaybackSnapshot()

            // clearMediaItems() -> null, then setMediaItems(same item)
            vm.onMediaItemTransition(null, Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)
            vm.onMediaItemTransition(movieMedia, Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)

            assertEquals(0, bridge.stops.size)
        }
}
