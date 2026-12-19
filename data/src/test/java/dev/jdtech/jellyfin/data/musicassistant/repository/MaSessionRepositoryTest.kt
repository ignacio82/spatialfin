package dev.jdtech.jellyfin.data.musicassistant.repository

import dev.jdtech.jellyfin.data.musicassistant.api.Answer
import dev.jdtech.jellyfin.data.musicassistant.api.ConnectionInfo
import dev.jdtech.jellyfin.data.musicassistant.api.Request
import dev.jdtech.jellyfin.data.musicassistant.api.ScopedServiceEvent
import dev.jdtech.jellyfin.data.musicassistant.api.ServiceClient
import dev.jdtech.jellyfin.data.musicassistant.data.model.server.EventType
import dev.jdtech.jellyfin.data.musicassistant.data.model.server.PlayerSource
import dev.jdtech.jellyfin.data.musicassistant.data.model.server.PlayerState
import dev.jdtech.jellyfin.data.musicassistant.data.model.server.ServerPlayer
import dev.jdtech.jellyfin.data.musicassistant.data.model.server.ServerPlayerMedia
import dev.jdtech.jellyfin.data.musicassistant.data.model.server.events.PlayerAddedEvent
import dev.jdtech.jellyfin.data.musicassistant.data.model.server.events.PlayerUpdatedEvent
import dev.jdtech.jellyfin.data.musicassistant.utils.SessionState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MaSessionRepositoryTest {
    private class FakeServiceClient : ServiceClient {
        override val sessionState = MutableStateFlow<SessionState>(SessionState.Disconnected.Initial)
        override val activeSocketGeneration = MutableStateFlow(1L)
        override val isReadyForCommands = MutableStateFlow(false)
        override val serverBaseUrl = MutableStateFlow<String?>("http://192.168.1.50:8095")
        val mutableEvents = MutableSharedFlow<ScopedServiceEvent>(extraBufferCapacity = 16)
        override val events: Flow<ScopedServiceEvent> = mutableEvents
        override val foregroundEvents: Flow<Unit> = MutableSharedFlow()

        override suspend fun sendRequest(request: Request): Result<Answer> =
            Result.success(Answer(buildJsonObject { put("result", JsonArray(emptyList())) }))
        override suspend fun login(username: String, password: String) = Unit
        override suspend fun authorize(token: String, isAutoLogin: Boolean) = Unit
        override fun logout() = Unit
        override fun resolveImageUrl(path: String, provider: String, isRemotelyAccessible: Boolean): String? = null
        override fun rebaseServerImageUrl(rawUrl: String): String? = rawUrl
        override fun onAppForeground() = Unit
        override fun onAppBackground() = Unit
        override fun disconnectByUser() {
            activeSocketGeneration.value += 1L
            isReadyForCommands.value = false
            sessionState.value = SessionState.Disconnected.ByUser
        }
        override fun disconnectForRebind() {
            activeSocketGeneration.value += 1L
            isReadyForCommands.value = false
            sessionState.value = SessionState.Disconnected.Initial
        }
        override fun connect(connection: ConnectionInfo) = Unit
        override fun onExternalConsumerActive() = Unit
        override fun onPlaybackActive() = Unit
        override fun onExternalConsumerInactive() = Unit
        override fun onPlaybackInactive() = Unit
    }

    @Test
    fun `stale socket generation events are ignored and resetSession clears state`() = runBlocking {
        val client = FakeServiceClient()
        val repo = MaSessionRepository(client)

        client.isReadyForCommands.value = true
        repo.session.first { it.hydrationState == HydrationState.Loaded }

        val player = ServerPlayer(
            playerId = "p-1",
            provider = "sendspin",
            type = "player",
            displayName = "Bedroom",
            available = true,
            enabled = true,
            state = PlayerState.PLAYING,
        )

        // Emit event from stale generation (0 != 1) -> must be dropped
        client.mutableEvents.emit(
            ScopedServiceEvent(
                socketGeneration = 0L,
                event = PlayerAddedEvent(event = EventType.PLAYER_ADDED, data = player),
            )
        )
        delay(100)
        assertTrue(repo.session.value.visiblePlayers.isEmpty())

        // Emit event from current generation (1 == 1) -> accepted
        client.mutableEvents.emit(
            ScopedServiceEvent(
                socketGeneration = 1L,
                event = PlayerAddedEvent(event = EventType.PLAYER_ADDED, data = player),
            )
        )
        val withPlayer = repo.session.first { it.visiblePlayers.any { p -> p.id == "p-1" } }
        assertEquals(1, withPlayer.visiblePlayers.size)

        // resetSession clears players and resets hydration to Idle
        repo.resetSession()
        val cleared = repo.session.first { it.visiblePlayers.isEmpty() && it.hydrationState == HydrationState.Idle }
        assertTrue(cleared.visiblePlayers.isEmpty())
        assertEquals(HydrationState.Idle, cleared.hydrationState)
    }

    @Test
    fun `passive external Chromecast source like SpatialFin is not surfaced as MA playback`() = runBlocking {
        val client = FakeServiceClient()
        val repo = MaSessionRepository(client)

        client.isReadyForCommands.value = true
        repo.session.first { it.hydrationState == HydrationState.Loaded }

        val streamerId = "5fcdcb73-1135-742d-207a-8f3822f2204d"
        val googleTvStreamer = ServerPlayer(
            playerId = streamerId,
            provider = "chromecast",
            type = "player",
            displayName = "Google TV Streamer",
            available = true,
            enabled = true,
            state = PlayerState.PLAYING,
            activeSource = "spatialfin",
            sourceList = listOf(
                PlayerSource(id = "spatialfin", name = "SpatialFin", passive = true, canPlayPause = true),
                PlayerSource(id = streamerId, name = "Music Assistant Queue", passive = false),
            ),
            currentMedia = ServerPlayerMedia(
                uri = "ddbe5ab3-00e4-b76b-a833-2cebbc77fb6e",
                mediaType = "track",
                title = "Home Alone",
                duration = 6170.0,
                sourceId = "spatialfin",
            ),
        )

        client.mutableEvents.emit(
            ScopedServiceEvent(
                socketGeneration = 1L,
                event = PlayerAddedEvent(event = EventType.PLAYER_ADDED, data = googleTvStreamer),
            )
        )

        val state = repo.session.first { it.visiblePlayers.any { p -> p.id == streamerId } }
        assertNull("Passive external source must not produce MA nowPlaying", state.nowPlaying)
        assertNull("Passive external source must not expose a bogus activeQueueId", state.activeQueueId)
        assertEquals(PlaybackPhase.Stopped, state.playbackPhase)
        assertFalse(state.visiblePlayers.single { it.id == streamerId }.isPlaying)
    }

    @Test
    fun `auto-selection skips passive external Chromecast player and picks real MA player`() = runBlocking {
        val client = FakeServiceClient()
        val repo = MaSessionRepository(client)

        client.isReadyForCommands.value = true
        repo.session.first { it.hydrationState == HydrationState.Loaded }

        val streamerId = "5fcdcb73-1135-742d-207a-8f3822f2204d"
        val speakerId = "38c3d37d-9113-95bc-9984-5d44e95fe7dc"

        // Alphabetically "Google TV Streamer" sorts before "Living Room speaker".
        val googleTvStreamer = ServerPlayer(
            playerId = streamerId,
            provider = "chromecast",
            type = "player",
            displayName = "Google TV Streamer",
            available = true,
            enabled = true,
            state = PlayerState.PLAYING,
            activeSource = "spatialfin",
            sourceList = listOf(
                PlayerSource(id = "spatialfin", name = "SpatialFin", passive = true),
                PlayerSource(id = streamerId, name = "Music Assistant Queue", passive = false),
            ),
            currentMedia = ServerPlayerMedia(
                uri = "ddbe5ab3-00e4-b76b-a833-2cebbc77fb6e",
                mediaType = "track",
                title = "Home Alone",
                sourceId = "spatialfin",
            ),
        )
        val livingRoomSpeaker = ServerPlayer(
            playerId = speakerId,
            provider = "chromecast",
            type = "player",
            displayName = "Living Room speaker",
            available = true,
            enabled = true,
            state = PlayerState.PLAYING,
            activeSource = speakerId,
            sourceList = listOf(
                PlayerSource(id = speakerId, name = "Music Assistant Queue", passive = false),
            ),
            currentMedia = ServerPlayerMedia(
                uri = "library://track/42",
                mediaType = "track",
                title = "Real Song",
                artist = "Real Artist",
                sourceId = speakerId,
                queueItemId = "q-item-1",
            ),
        )

        client.mutableEvents.emit(
            ScopedServiceEvent(1L, PlayerAddedEvent(event = EventType.PLAYER_ADDED, data = googleTvStreamer))
        )
        client.mutableEvents.emit(
            ScopedServiceEvent(1L, PlayerAddedEvent(event = EventType.PLAYER_ADDED, data = livingRoomSpeaker))
        )

        val state = repo.session.first { it.visiblePlayers.size == 2 && it.nowPlaying != null }
        assertEquals(speakerId, state.selectedPlayer?.id)
        assertEquals("Real Song", state.nowPlaying?.title)
        assertEquals(speakerId, state.activeQueueId)
        assertEquals(PlaybackPhase.Playing, state.playbackPhase)
    }

    @Test
    fun `switching from MA queue to passive external source and pausing does not resurrect stale track`() = runBlocking {
        val client = FakeServiceClient()
        val repo = MaSessionRepository(client)

        client.isReadyForCommands.value = true
        repo.session.first { it.hydrationState == HydrationState.Loaded }

        val streamerId = "streamer-1"
        val playingMa = ServerPlayer(
            playerId = streamerId,
            provider = "chromecast",
            type = "player",
            displayName = "Google TV Streamer",
            available = true,
            enabled = true,
            state = PlayerState.PLAYING,
            activeSource = streamerId,
            sourceList = listOf(
                PlayerSource(id = streamerId, name = "Music Assistant Queue", passive = false),
            ),
            currentMedia = ServerPlayerMedia(
                uri = "library://track/7",
                mediaType = "track",
                title = "Earlier Song",
                sourceId = streamerId,
                queueItemId = "q-7",
            ),
        )
        client.mutableEvents.emit(
            ScopedServiceEvent(1L, PlayerAddedEvent(event = EventType.PLAYER_ADDED, data = playingMa))
        )
        val playingState = repo.session.first { it.nowPlaying?.title == "Earlier Song" }
        assertEquals(PlaybackPhase.Playing, playingState.playbackPhase)

        // User starts SpatialFin on the streamer and pauses the movie.
        val pausedExternal = playingMa.copy(
            state = PlayerState.PAUSED,
            activeSource = "spatialfin",
            sourceList = listOf(
                PlayerSource(id = "spatialfin", name = "SpatialFin", passive = true),
                PlayerSource(id = streamerId, name = "Music Assistant Queue", passive = false),
            ),
            currentMedia = ServerPlayerMedia(
                uri = "movie-uuid",
                mediaType = "track",
                title = "Home Alone",
                sourceId = "spatialfin",
            ),
        )
        client.mutableEvents.emit(
            ScopedServiceEvent(1L, PlayerUpdatedEvent(event = EventType.PLAYER_UPDATED, data = pausedExternal))
        )

        val externalState = repo.session.first { it.nowPlaying == null && it.playbackPhase == PlaybackPhase.Stopped }
        assertNull(externalState.nowPlaying)
        assertNull(externalState.activeQueueId)
        assertEquals(PlaybackPhase.Stopped, externalState.playbackPhase)
    }

    @Test
    fun `physical input sources are ignored while active MA plugin sources like Party still surface`() = runBlocking {
        val client = FakeServiceClient()
        val repo = MaSessionRepository(client)

        client.isReadyForCommands.value = true
        repo.session.first { it.hydrationState == HydrationState.Loaded }

        val soundbarId = "soundbar-1"
        val hdmiInput = ServerPlayer(
            playerId = soundbarId,
            provider = "sonos",
            type = "player",
            displayName = "Living Room Soundbar",
            available = true,
            enabled = true,
            state = PlayerState.PLAYING,
            activeSource = "tv_hdmi",
            sourceList = listOf(
                PlayerSource(id = "tv_hdmi", name = "TV", passive = false, isInput = true),
                PlayerSource(id = soundbarId, name = "Music Assistant Queue", passive = false),
            ),
            currentMedia = ServerPlayerMedia(
                uri = "tv://hdmi",
                mediaType = "unknown",
                title = "TV",
                sourceId = "tv_hdmi",
            ),
        )
        client.mutableEvents.emit(
            ScopedServiceEvent(1L, PlayerAddedEvent(event = EventType.PLAYER_ADDED, data = hdmiInput))
        )
        val hdmiState = repo.session.first { it.visiblePlayers.any { p -> p.id == soundbarId } }
        assertNull(hdmiState.nowPlaying)
        assertEquals(PlaybackPhase.Stopped, hdmiState.playbackPhase)

        // Switching to the non-passive MA Party source must still surface now playing.
        val partyPlayback = hdmiInput.copy(
            activeSource = "party",
            sourceList = listOf(
                PlayerSource(id = "party", name = "Party", passive = false, isInput = false),
                PlayerSource(id = soundbarId, name = "Music Assistant Queue", passive = false),
            ),
            currentMedia = ServerPlayerMedia(
                uri = "library://track/99",
                mediaType = "track",
                title = "Party Anthem",
                sourceId = "party",
            ),
        )
        client.mutableEvents.emit(
            ScopedServiceEvent(1L, PlayerUpdatedEvent(event = EventType.PLAYER_UPDATED, data = partyPlayback))
        )
        val partyState = repo.session.first { it.nowPlaying?.title == "Party Anthem" }
        assertEquals(PlaybackPhase.Playing, partyState.playbackPhase)
        assertEquals("party", partyState.activeQueueId)
        assertTrue(partyState.partySource?.active == true)
    }

    @Test
    fun `optimistic play targeting a player on an external source still shows Preparing until MA takes over`() = runBlocking {
        val client = FakeServiceClient()
        val repo = MaSessionRepository(client)

        client.isReadyForCommands.value = true
        repo.session.first { it.hydrationState == HydrationState.Loaded }

        val streamerId = "streamer-1"
        val externalPlayer = ServerPlayer(
            playerId = streamerId,
            provider = "chromecast",
            type = "player",
            displayName = "Google TV Streamer",
            available = true,
            enabled = true,
            state = PlayerState.PLAYING,
            activeSource = "spatialfin",
            sourceList = listOf(
                PlayerSource(id = "spatialfin", name = "SpatialFin", passive = true),
                PlayerSource(id = streamerId, name = "Music Assistant Queue", passive = false),
            ),
            currentMedia = ServerPlayerMedia(
                uri = "movie-uuid",
                mediaType = "track",
                title = "Home Alone",
                sourceId = "spatialfin",
            ),
        )
        client.mutableEvents.emit(
            ScopedServiceEvent(1L, PlayerAddedEvent(event = EventType.PLAYER_ADDED, data = externalPlayer))
        )
        repo.session.first { it.visiblePlayers.any { p -> p.id == streamerId } }

        repo.reportOptimisticPlay(
            uri = "library://track/123",
            title = "Requested Track",
            artist = "Artist",
            artworkUrl = null,
            targetPlayerId = streamerId,
        )

        val preparing = repo.session.first { it.playbackPhase == PlaybackPhase.Preparing }
        assertEquals("Requested Track", preparing.nowPlaying?.title)
        assertEquals(streamerId, preparing.selectedPlayer?.id)
    }

    @Test
    fun `external source omitted from sourceList is still suppressed when unlinked to any MA queue`() = runBlocking {
        val client = FakeServiceClient()
        val repo = MaSessionRepository(client)

        client.isReadyForCommands.value = true
        repo.session.first { it.hydrationState == HydrationState.Loaded }

        val streamerId = "streamer-fallback"
        val externalWithoutSourceList = ServerPlayer(
            playerId = streamerId,
            provider = "chromecast",
            type = "player",
            displayName = "Google TV Streamer",
            available = true,
            enabled = true,
            state = PlayerState.PLAYING,
            activeSource = "spatialfin",
            sourceList = emptyList(),
            currentMedia = ServerPlayerMedia(
                uri = "movie-uuid",
                mediaType = "track",
                title = "Home Alone",
                sourceId = "spatialfin",
            ),
        )
        client.mutableEvents.emit(
            ScopedServiceEvent(1L, PlayerAddedEvent(event = EventType.PLAYER_ADDED, data = externalWithoutSourceList))
        )
        val state = repo.session.first { it.visiblePlayers.any { p -> p.id == streamerId } }
        assertNull(state.nowPlaying)
        assertEquals(PlaybackPhase.Stopped, state.playbackPhase)
    }
}
