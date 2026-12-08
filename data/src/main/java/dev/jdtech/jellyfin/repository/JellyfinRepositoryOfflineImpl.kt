package dev.jdtech.jellyfin.repository

import android.content.Context
import androidx.paging.PagingData
import dev.jdtech.jellyfin.api.JellyfinApi
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.downloads.DownloadStorageManager
import dev.jdtech.jellyfin.models.SpatialFinCollection
import dev.jdtech.jellyfin.models.SpatialFinAudioBook
import dev.jdtech.jellyfin.models.SpatialFinAudioTrack
import dev.jdtech.jellyfin.models.SpatialFinLyrics
import dev.jdtech.jellyfin.models.SpatialFinMusicAlbum
import dev.jdtech.jellyfin.models.SpatialFinMusicArtist
import dev.jdtech.jellyfin.models.SpatialFinEpisode
import dev.jdtech.jellyfin.models.SpatialFinItem
import dev.jdtech.jellyfin.models.SpatialFinMovie
import dev.jdtech.jellyfin.models.SpatialFinPerson
import dev.jdtech.jellyfin.models.SpatialFinPlaylist
import dev.jdtech.jellyfin.models.SpatialFinSeason
import dev.jdtech.jellyfin.models.SpatialFinSegment
import dev.jdtech.jellyfin.models.SpatialFinShow
import dev.jdtech.jellyfin.models.SpatialFinSource
import dev.jdtech.jellyfin.models.SyncPlayGroup
import dev.jdtech.jellyfin.models.isDownloaded
import dev.jdtech.jellyfin.models.SortBy
import dev.jdtech.jellyfin.models.SortOrder
import dev.jdtech.jellyfin.models.toSpatialFinEpisode
import dev.jdtech.jellyfin.models.toSpatialFinEpisodes
import dev.jdtech.jellyfin.models.toSpatialFinMovie
import dev.jdtech.jellyfin.models.toSpatialFinSeason
import dev.jdtech.jellyfin.models.toSpatialFinSegment
import dev.jdtech.jellyfin.models.toSpatialFinShow
import dev.jdtech.jellyfin.models.toSpatialFinSource
import dev.jdtech.jellyfin.models.withRemoteFallback
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import java.io.File
import java.util.UUID
import dev.jdtech.jellyfin.models.SpatialFinImages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.api.sockets.SocketApiState
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.GeneralCommandMessage
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.PlaystateMessage
import org.jellyfin.sdk.model.api.PublicSystemInfo
import org.jellyfin.sdk.model.api.SyncPlayCommandMessage
import org.jellyfin.sdk.model.api.SyncPlayGroupUpdateMessage
import org.jellyfin.sdk.model.api.UserConfiguration

class JellyfinRepositoryOfflineImpl(
    private val context: Context,
    private val jellyfinApi: JellyfinApi,
    private val database: ServerDatabaseDao,
    private val appPreferences: AppPreferences,
    private val downloadStorageManager: DownloadStorageManager,
) : JellyfinRepository {

    private fun resolveServerId(): String? =
        appPreferences.getValue(appPreferences.currentServer)

    private fun resolveUserId(): UUID? =
        jellyfinApi.userId
            ?: resolveServerId()?.let { serverId ->
                database.getServerCurrentUser(serverId)
                    ?.takeIf { !it.accessToken.isNullOrBlank() }
                    ?.id
            }

    override suspend fun getPublicSystemInfo(): PublicSystemInfo {
        throw Exception("System info not available in offline mode")
    }

    override suspend fun getUserViews(): List<BaseItemDto> {
        return emptyList()
    }

    override suspend fun getMovie(itemId: UUID): SpatialFinMovie =
        withContext(Dispatchers.IO) {
            val userId = resolveUserId()
            downloadStorageManager.reconcileItem(itemId, userId)
            database.getMovie(itemId).toSpatialFinMovie(database, userId)
        }

    override suspend fun getShow(itemId: UUID): SpatialFinShow =
        withContext(Dispatchers.IO) {
            val userId = resolveUserId()
            downloadStorageManager.reconcileCurrentServerDownloads(resolveServerId(), userId)
            database.getShow(itemId).toSpatialFinShow(database, userId)
        }

    override suspend fun getSeason(itemId: UUID): SpatialFinSeason =
        withContext(Dispatchers.IO) {
            val userId = resolveUserId()
            downloadStorageManager.reconcileCurrentServerDownloads(resolveServerId(), userId)
            database.getSeason(itemId).toSpatialFinSeason(database, userId)
        }

    override suspend fun getEpisode(itemId: UUID): SpatialFinEpisode =
        withContext(Dispatchers.IO) {
            val userId = resolveUserId()
            downloadStorageManager.reconcileItem(itemId, userId)
            database.getEpisode(itemId).toSpatialFinEpisode(database, userId)
        }

    override suspend fun getLibraries(): List<SpatialFinCollection> {
        return emptyList()
    }

    override suspend fun getItem(itemId: UUID): SpatialFinItem? =
        withContext(Dispatchers.IO) {
            val userId = resolveUserId()
            downloadStorageManager.reconcileCurrentServerDownloads(resolveServerId(), userId)
            downloadStorageManager.reconcileItem(itemId, userId)
            database.getMovieOrNull(itemId)?.toSpatialFinMovie(database, userId)
                ?: database.getEpisodeOrNull(itemId)?.toSpatialFinEpisode(database, userId)
                ?: database.getShowOrNull(itemId)?.toSpatialFinShow(database, userId)
                ?: database.getSeasonOrNull(itemId)?.toSpatialFinSeason(database, userId)
        }

    override suspend fun getItems(
        parentId: UUID?,
        includeTypes: List<BaseItemKind>?,
        recursive: Boolean,
        sortBy: SortBy,
        sortOrder: SortOrder,
        startIndex: Int?,
        limit: Int?,
    ): List<SpatialFinItem> {
        return emptyList()
    }

    override suspend fun getItemsPaging(
        parentId: UUID?,
        includeTypes: List<BaseItemKind>?,
        recursive: Boolean,
        sortBy: SortBy,
        sortOrder: SortOrder,
    ): Flow<PagingData<SpatialFinItem>> = withContext(Dispatchers.IO) {
        // Collection structure (libraries / parent folders) isn't cached locally,
        // so `parentId` is ignored. We surface every downloaded item the user
        // could conceivably play, filtered by `includeTypes` so callers asking
        // for only movies don't get episodes back.
        val serverId = resolveServerId()
            ?: return@withContext flowOf(PagingData.empty())
        val userId = resolveUserId()
        val wantsAll = includeTypes.isNullOrEmpty()
        val items = buildList<SpatialFinItem> {
            if (wantsAll || includeTypes.contains(BaseItemKind.MOVIE)) {
                addAll(
                    database.getMoviesByServerId(serverId)
                        .map { it.toSpatialFinMovie(database, userId) }
                        .filter { it.isDownloaded() }
                )
            }
            if (wantsAll || includeTypes.contains(BaseItemKind.SERIES)) {
                addAll(
                    database.getShowsByServerId(serverId)
                        .map { it.toSpatialFinShow(database, userId) }
                )
            }
            if (wantsAll || includeTypes.contains(BaseItemKind.EPISODE)) {
                addAll(
                    database.getEpisodesByServerId(serverId)
                        .map { it.toSpatialFinEpisode(database, userId) }
                        .filter { it.isDownloaded() }
                )
            }
        }
        flowOf(PagingData.from(items))
    }

    override suspend fun getPerson(personId: UUID): SpatialFinPerson {
        // The local DB does not store People metadata. Return a placeholder so
        // detail screens can render without crashing; they will simply show no
        // biography or filmography until reconnect.
        return SpatialFinPerson(
            id = personId,
            name = "",
            overview = "",
            images = SpatialFinImages(),
        )
    }

    override suspend fun getPersonItems(
        personIds: List<UUID>,
        includeTypes: List<BaseItemKind>?,
        recursive: Boolean,
    ): List<SpatialFinItem> {
        // Person→items mapping isn't cached locally. Empty result is the
        // honest answer offline.
        return emptyList()
    }

    override suspend fun getFavoriteItems(): List<SpatialFinItem> {
        return withContext(Dispatchers.IO) {
            val serverId = resolveServerId() ?: return@withContext emptyList()
            val userId = resolveUserId() ?: return@withContext emptyList()
            val movies =
                database
                    .getMoviesByServerId(serverId)
                    .map { it.toSpatialFinMovie(database, userId) }
                    .filter { it.favorite && it.isDownloaded() }
            val shows =
                database
                    .getShowsByServerId(serverId)
                    .map { it.toSpatialFinShow(database, userId) }
                    .filter { it.favorite }
            val episodes =
                database
                    .getEpisodesByServerId(serverId)
                    .map { it.toSpatialFinEpisode(database, userId) }
                    .filter { it.favorite && it.isDownloaded() }
            movies + shows + episodes
        }
    }

    override suspend fun getSearchItems(query: String): List<SpatialFinItem> {
        return withContext(Dispatchers.IO) {
            val serverId = resolveServerId() ?: return@withContext emptyList()
            val userId = resolveUserId()
            val movies =
                database
                    .searchMovies(serverId, query)
                    .map { it.toSpatialFinMovie(database, userId) }
            val shows =
                database
                    .searchShows(serverId, query)
                    .map { it.toSpatialFinShow(database, userId) }
            val episodes =
                database
                    .searchEpisodes(serverId, query)
                    .map { it.toSpatialFinEpisode(database, userId) }
            movies + shows + episodes
        }
    }

    override suspend fun getAudioAlbums(
        parentId: UUID?,
        artistId: UUID?,
        limit: Int?,
    ): List<SpatialFinMusicAlbum> = emptyList()

    override suspend fun getAudioAlbumTracks(albumId: UUID): List<SpatialFinAudioTrack> = emptyList()

    override suspend fun getAudioArtists(
        parentId: UUID?,
        limit: Int?,
    ): List<SpatialFinMusicArtist> = emptyList()

    override suspend fun getAudioArtistTracks(
        parentId: UUID?,
        artistId: UUID,
        limit: Int?,
    ): List<SpatialFinAudioTrack> = emptyList()

    override suspend fun getAudioSongs(parentId: UUID?, limit: Int?): List<SpatialFinAudioTrack> = emptyList()

    override suspend fun getAudioPlaylists(parentId: UUID?, limit: Int?): List<SpatialFinPlaylist> = emptyList()

    override suspend fun getAudioPlaylistTracks(playlistId: UUID): List<SpatialFinAudioTrack> = emptyList()

    override suspend fun getAudioBooks(parentId: UUID?, limit: Int?): List<SpatialFinAudioBook> = emptyList()

    override suspend fun getAudioBookTracks(bookId: UUID): List<SpatialFinAudioTrack> = emptyList()

    override suspend fun getAudioSearchItems(
        query: String,
        parentId: UUID?,
        limit: Int?,
    ): List<SpatialFinItem> = emptyList()

    override suspend fun getAudioTrack(itemId: UUID): SpatialFinAudioTrack? = null

    override suspend fun getAudioLyrics(itemId: UUID): SpatialFinLyrics? = null

    override suspend fun getSuggestions(): List<SpatialFinItem> {
        return emptyList()
    }

    override suspend fun getResumeItems(): List<SpatialFinItem> {
        return withContext(Dispatchers.IO) {
            val serverId = resolveServerId() ?: return@withContext emptyList()
            val userId = resolveUserId() ?: return@withContext emptyList()
            val movies =
                database
                    .getMoviesByServerId(serverId)
                    .map { it.toSpatialFinMovie(database, userId) }
                    .filter { it.playbackPositionTicks > 0 && it.isDownloaded() }
            val episodes =
                database
                    .getEpisodesByServerId(serverId)
                    .toSpatialFinEpisodes(database, userId)
                    .filter { it.playbackPositionTicks > 0 && it.isDownloaded() }
            ResumeFilter.keepResumable(movies + episodes)
        }
    }

    override suspend fun getLatestMedia(parentId: UUID): List<SpatialFinItem> {
        return emptyList()
    }

    override suspend fun getSimilarItems(itemId: UUID, limit: Int): List<SpatialFinItem> {
        return emptyList()
    }

    override suspend fun getSeasons(seriesId: UUID, offline: Boolean): List<SpatialFinSeason> =
        withContext(Dispatchers.IO) {
            val userId = resolveUserId()
            database.getSeasonsByShowId(seriesId).map {
                it.toSpatialFinSeason(database, userId)
            }
        }

    override suspend fun getNextUp(seriesId: UUID?): List<SpatialFinEpisode> {
        return withContext(Dispatchers.IO) {
            val serverId = resolveServerId() ?: return@withContext emptyList()
            val userId = resolveUserId() ?: return@withContext emptyList()
            val result = mutableListOf<SpatialFinEpisode>()
            val shows =
                database
                    .getShowsByServerId(serverId)
                    .filter { if (seriesId != null) it.id == seriesId else true }
            for (show in shows) {
                val episodes =
                    database
                        .getEpisodesByShowId(show.id)
                        .toSpatialFinEpisodes(database, userId)
                        .filter { it.isDownloaded() }
                if (episodes.isEmpty()) continue
                if (seriesId != null) {
                    val inProgress = episodes.firstOrNull { !it.played && it.playbackPositionTicks > 0L }
                    val indexOfLastPlayed = episodes.indexOfLast { it.played }
                    val nextUnplayed =
                        if (indexOfLastPlayed == -1) episodes.firstOrNull { !it.played }
                        else episodes.getOrNull(indexOfLastPlayed + 1)
                    val chosen = inProgress ?: nextUnplayed ?: episodes.first()
                    result.add(chosen)
                } else {
                    val indexOfLastPlayed = episodes.indexOfLast { it.played }
                    if (indexOfLastPlayed == -1) {
                        episodes.firstOrNull()?.let(result::add)
                    } else {
                        episodes.getOrNull(indexOfLastPlayed + 1)?.let { result.add(it) }
                    }
                }
            }
            if (seriesId != null) result else result.filter { it.playbackPositionTicks == 0L }
        }
    }

    override suspend fun getEpisodes(
        seriesId: UUID,
        seasonId: UUID,
        fields: List<ItemFields>?,
        startItemId: UUID?,
        limit: Int?,
        offline: Boolean,
    ): List<SpatialFinEpisode> =
        withContext(Dispatchers.IO) {
            val userId = resolveUserId()
            val items = database.getEpisodesBySeasonId(seasonId).toSpatialFinEpisodes(database, userId)
            if (startItemId != null) return@withContext items.dropWhile { it.id != startItemId }
            items
        }

    override suspend fun getDownloadedEpisodes(showId: UUID): List<SpatialFinEpisode> =
        withContext(Dispatchers.IO) {
            val userId = resolveUserId()
            database
                .getEpisodesByShowId(showId)
                .toSpatialFinEpisodes(database, userId)
                .filter { it.isDownloaded() }
        }

    override suspend fun getMediaSources(
        itemId: UUID,
        includePath: Boolean,
        maxBitrate: Long?,
        audioStreamIndex: Int?,
        subtitleStreamIndex: Int?,
        mediaSourceId: String?,
        ignoreAudioCodecRestrictions: Boolean,
        disableDirectPlay: Boolean,
    ): List<SpatialFinSource> =
        withContext(Dispatchers.IO) {
            downloadStorageManager.reconcileItem(itemId, resolveUserId())
            database.getSources(itemId).map { it.toSpatialFinSource(database) }
        }

    override suspend fun getStreamUrl(
        itemId: UUID,
        mediaSourceId: String,
        audioStreamIndex: Int?,
    ): String {
        // Downloaded items play from local file URIs through DownloadStorageManager,
        // so this should never be reached offline. If it is, the caller is trying
        // to stream from a server we can't reach — fail loudly instead of returning
        // a misleading URL.
        error("getStreamUrl is not available in offline mode (item=$itemId)")
    }

    override suspend fun getAudioStreamUrl(
        itemId: UUID,
        mediaSourceId: String?,
    ): String {
        error("getAudioStreamUrl is not available in offline mode (item=$itemId)")
    }

    override suspend fun getAudioTranscodeStreamUrl(
        itemId: UUID,
        mediaSourceId: String,
        allowedAudioCodecs: List<String>,
        startPositionMs: Long,
        audioStreamIndex: Int?,
    ): String {
        // Split-A/V casts a server stream; it is never initiated for an offline download.
        error("getAudioTranscodeStreamUrl is not available in offline mode (item=$itemId)")
    }

    override fun getUniversalAudioStreamUrl(
        itemId: UUID,
        mediaSourceId: String?,
        startPositionTicks: Long,
    ): String {
        error("getUniversalAudioStreamUrl is not available in offline mode (item=$itemId)")
    }

    override suspend fun getMediaAttachment(
        itemId: UUID,
        mediaSourceId: String,
        attachmentIndex: Int,
    ): ByteArray? = null

    override suspend fun getSegments(itemId: UUID): List<SpatialFinSegment> =
        withContext(Dispatchers.IO) { database.getSegments(itemId).map { it.toSpatialFinSegment() } }

    override suspend fun getTrickplayData(itemId: UUID, width: Int, index: Int): ByteArray? =
        withContext(Dispatchers.IO) {
            try {
                val sources =
                    File(context.filesDir, "trickplay/$itemId").listFiles()
                        ?: return@withContext null
                File(sources.first(), index.toString()).readBytes()
            } catch (_: Exception) {
                null
            }
        }

    override suspend fun getSyncPlayGroups(): List<SyncPlayGroup> = emptyList()

    override suspend fun createSyncPlayGroup(name: String): SyncPlayGroup {
        throw UnsupportedOperationException("SyncPlay is not available in offline mode")
    }

    override suspend fun joinSyncPlayGroup(groupId: UUID) {
        throw UnsupportedOperationException("SyncPlay is not available in offline mode")
    }

    override suspend fun leaveSyncPlayGroup() = Unit

    override suspend fun setSyncPlayQueue(
        itemIds: List<UUID>,
        playingItemIndex: Int,
        startPositionTicks: Long,
    ) {
        throw UnsupportedOperationException("SyncPlay is not available in offline mode")
    }

    override suspend fun pauseSyncPlay() = Unit

    override suspend fun unpauseSyncPlay() = Unit

    override suspend fun seekSyncPlay(positionTicks: Long) = Unit

    override suspend fun stopSyncPlay() = Unit

    override suspend fun nextSyncPlayItem(playlistItemId: UUID) = Unit

    override suspend fun previousSyncPlayItem(playlistItemId: UUID) = Unit

    override fun observePlayStateMessages(): Flow<PlaystateMessage> = emptyFlow()

    override fun observeSyncPlayCommandMessages(): Flow<SyncPlayCommandMessage> = emptyFlow()

    override fun observeSyncPlayGroupUpdates(): Flow<SyncPlayGroupUpdateMessage> = emptyFlow()

    override fun observeGeneralCommandMessages(): Flow<GeneralCommandMessage> = emptyFlow()

    override fun observeSessions(): Flow<List<org.jellyfin.sdk.model.api.SessionInfoDto>> = flowOf(emptyList())

    override suspend fun getSessions(controllableByUserId: UUID?): List<org.jellyfin.sdk.model.api.SessionInfoDto> = emptyList()

    override suspend fun sendPlaystateCommand(sessionId: String, command: org.jellyfin.sdk.model.api.PlaystateCommand, seekPositionTicks: Long?) = Unit

    override suspend fun sendGeneralCommand(sessionId: String, command: org.jellyfin.sdk.model.api.GeneralCommandType, arguments: Map<String, String>?) = Unit

    override fun observeRealtimeEvents(): Flow<JellyfinRealtimeEvent> = emptyFlow()

    override fun observeSocketState(): Flow<SocketApiState> = flowOf(SocketApiState.Disconnected())

    override suspend fun postCapabilities() {}

    override suspend fun postPlaybackStart(itemId: UUID) {}

    override suspend fun postPlaybackStop(
        itemId: UUID,
        positionTicks: Long,
        playedPercentage: Int,
        markedPlayed: Boolean,
    ) {
        withContext(Dispatchers.IO) {
            val activeUserId = jellyfinApi.userId ?: return@withContext
            val shouldMarkPlayed = markedPlayed || playedPercentage >= 90
            when {
                shouldMarkPlayed -> {
                    database.setPlaybackPositionTicks(itemId, activeUserId, 0)
                    database.setPlayed(activeUserId, itemId, true)
                }
                playedPercentage < 10 -> {
                    database.setPlaybackPositionTicks(itemId, activeUserId, 0)
                    database.setPlayed(activeUserId, itemId, false)
                }
                else -> {
                    database.setPlaybackPositionTicks(itemId, activeUserId, positionTicks)
                    database.setPlayed(activeUserId, itemId, false)
                }
            }
            database.setUserDataToBeSynced(activeUserId, itemId, true)
        }
    }

    override suspend fun postPlaybackProgress(
        itemId: UUID,
        positionTicks: Long,
        isPaused: Boolean,
        volumeLevel: Int?,
        isMuted: Boolean,
    ) {
        withContext(Dispatchers.IO) {
            val activeUserId = jellyfinApi.userId ?: return@withContext
            database.setPlaybackPositionTicks(itemId, activeUserId, positionTicks)
            database.setUserDataToBeSynced(activeUserId, itemId, true)
        }
    }

    override suspend fun markAsFavorite(itemId: UUID) {
        withContext(Dispatchers.IO) {
            val activeUserId = jellyfinApi.userId ?: return@withContext
            database.setFavorite(activeUserId, itemId, true)
            database.setUserDataToBeSynced(activeUserId, itemId, true)
        }
    }

    override suspend fun unmarkAsFavorite(itemId: UUID) {
        withContext(Dispatchers.IO) {
            val activeUserId = jellyfinApi.userId ?: return@withContext
            database.setFavorite(activeUserId, itemId, false)
            database.setUserDataToBeSynced(activeUserId, itemId, true)
        }
    }

    override suspend fun markAsPlayed(itemId: UUID) {
        withContext(Dispatchers.IO) {
            val activeUserId = jellyfinApi.userId ?: return@withContext
            database.setPlayed(activeUserId, itemId, true)
            database.setPlaybackPositionTicks(itemId, activeUserId, 0)
            database.setUserDataToBeSynced(activeUserId, itemId, true)
        }
    }

    override suspend fun markAsUnplayed(itemId: UUID) {
        withContext(Dispatchers.IO) {
            val activeUserId = jellyfinApi.userId ?: return@withContext
            database.setPlayed(activeUserId, itemId, false)
            database.setUserDataToBeSynced(activeUserId, itemId, true)
        }
    }

    override suspend fun refreshItemMetadata(itemId: UUID) {
        // No-op offline — metadata refresh requires server access.
    }

    override suspend fun getItemProviderIds(itemId: UUID): Map<String, String> = emptyMap()

    override suspend fun setItemProviderId(
        itemId: UUID,
        providerKey: String,
        value: String?,
    ): Boolean {
        // No-op offline — provider ID edits require a round trip to Jellyfin.
        // UI surfaces the feature behind a connection check, so this path
        // shouldn't fire in practice; returning false makes it a defensive stub.
        return false
    }

    override suspend fun deleteItem(itemId: UUID): Boolean {
        // Offline deletion isn't supported; downloads are managed via Downloader.
        return false
    }

    override fun getBaseUrl(): String {
        return ""
    }

    override suspend fun updateDeviceName(name: String) = Unit

    override suspend fun getUserConfiguration(): UserConfiguration? {
        return null
    }

    override suspend fun getCurrentUserPolicy(): Boolean? = null

    override suspend fun getDownloads(): List<SpatialFinItem> =
        withContext(Dispatchers.IO) {
            val serverId = resolveServerId() ?: return@withContext emptyList()
            val userId = resolveUserId()
            downloadStorageManager.reconcileCurrentServerDownloads(serverId, userId)
            val baseUrl = getBaseUrl()
            val downloadedMovies =
                database
                    .getMoviesByServerId(serverId)
                    .map { it.toSpatialFinMovie(database, userId) }
                    .filter { it.isDownloaded() }
                    .map { movie ->
                        movie.copy(
                            images = movie.images.withRemoteFallback(
                                filesDir = context.filesDir,
                                baseUrlString = baseUrl,
                                itemId = movie.id,
                            )
                        )
                    }
            val downloadedMovieIds = downloadedMovies.map { it.id }.toSet()
            val downloadedEpisodes =
                database
                    .getEpisodesByServerId(serverId)
                    .filter { it.id !in downloadedMovieIds }
                    .map { it.toSpatialFinEpisode(database, userId) }
                    .filter { it.isDownloaded() }
                    .map { episode ->
                        episode.copy(
                            images = episode.images.withRemoteFallback(
                                filesDir = context.filesDir,
                                baseUrlString = baseUrl,
                                itemId = episode.id,
                                seriesId = episode.seriesId,
                            )
                        )
                    }
            val downloadedShowIds = downloadedEpisodes.map { it.seriesId }.toSet()
            val downloadedShows =
                database
                    .getShowsByServerId(serverId)
                    .filter { it.id in downloadedShowIds }
                    .map { it.toSpatialFinShow(database, userId) }
                    .map { show ->
                        show.copy(
                            images = show.images.withRemoteFallback(
                                filesDir = context.filesDir,
                                baseUrlString = baseUrl,
                                itemId = show.id,
                            )
                        )
                    }
            val items = mutableListOf<SpatialFinItem>()
            items.addAll(downloadedMovies)
            items.addAll(downloadedShows)
            items.addAll(downloadedEpisodes)
            items
        }

    override fun getUserId(): UUID {
        return resolveUserId() ?: throw IllegalStateException("No offline user available")
    }

    override suspend fun searchRemoteSubtitles(
        itemId: UUID,
        language: String
    ): List<org.jellyfin.sdk.model.api.RemoteSubtitleInfo> {
        return emptyList()
    }

    override suspend fun downloadRemoteSubtitles(itemId: UUID, subtitleId: String) {
        // Offline mode, do nothing
    }

    override fun getAccessToken(): String? = null

    override fun getDeviceId(): String? = null
}
