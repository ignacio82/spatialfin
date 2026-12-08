package dev.jdtech.jellyfin.repository

import androidx.paging.PagingData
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
import dev.jdtech.jellyfin.models.SortBy
import dev.jdtech.jellyfin.models.SortOrder
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.GeneralCommandMessage
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.PlaystateMessage
import org.jellyfin.sdk.model.api.PublicSystemInfo
import org.jellyfin.sdk.model.api.SyncPlayCommandMessage
import org.jellyfin.sdk.model.api.SyncPlayGroupUpdateMessage
import org.jellyfin.sdk.model.api.UserConfiguration
import org.jellyfin.sdk.api.sockets.SocketApiState

interface JellyfinRepository {
    suspend fun getPublicSystemInfo(): PublicSystemInfo

    suspend fun getUserViews(): List<BaseItemDto>

    suspend fun getEpisode(itemId: UUID): SpatialFinEpisode

    suspend fun getMovie(itemId: UUID): SpatialFinMovie

    suspend fun getShow(itemId: UUID): SpatialFinShow

    suspend fun getSeason(itemId: UUID): SpatialFinSeason

    suspend fun getLibraries(): List<SpatialFinCollection>

    suspend fun getItem(itemId: UUID): SpatialFinItem?

    suspend fun getItems(
        parentId: UUID? = null,
        includeTypes: List<BaseItemKind>? = null,
        recursive: Boolean = false,
        sortBy: SortBy = SortBy.defaultValue,
        sortOrder: SortOrder = SortOrder.ASCENDING,
        startIndex: Int? = null,
        limit: Int? = null,
    ): List<SpatialFinItem>

    suspend fun getItemsPaging(
        parentId: UUID? = null,
        includeTypes: List<BaseItemKind>? = null,
        recursive: Boolean = false,
        sortBy: SortBy = SortBy.defaultValue,
        sortOrder: SortOrder = SortOrder.ASCENDING,
    ): Flow<PagingData<SpatialFinItem>>

    suspend fun getPerson(personId: UUID): SpatialFinPerson

    suspend fun getPersonItems(
        personIds: List<UUID>,
        includeTypes: List<BaseItemKind>? = null,
        recursive: Boolean = true,
    ): List<SpatialFinItem>

    suspend fun getFavoriteItems(): List<SpatialFinItem>

    suspend fun getSearchItems(query: String): List<SpatialFinItem>

    suspend fun getAudioAlbums(parentId: UUID?, artistId: UUID? = null, limit: Int? = null): List<SpatialFinMusicAlbum>

    suspend fun getAudioAlbumTracks(albumId: UUID): List<SpatialFinAudioTrack>

    suspend fun getAudioArtists(parentId: UUID?, limit: Int? = null): List<SpatialFinMusicArtist>

    suspend fun getAudioArtistTracks(parentId: UUID?, artistId: UUID, limit: Int? = null): List<SpatialFinAudioTrack>

    suspend fun getAudioSongs(parentId: UUID?, limit: Int? = null): List<SpatialFinAudioTrack>

    suspend fun getAudioPlaylists(parentId: UUID?, limit: Int? = null): List<SpatialFinPlaylist>

    suspend fun getAudioPlaylistTracks(playlistId: UUID): List<SpatialFinAudioTrack>

    suspend fun getAudioBooks(parentId: UUID?, limit: Int? = null): List<SpatialFinAudioBook>

    suspend fun getAudioBookTracks(bookId: UUID): List<SpatialFinAudioTrack>

    suspend fun getAudioSearchItems(query: String, parentId: UUID? = null, limit: Int? = null): List<SpatialFinItem>

    suspend fun getAudioTrack(itemId: UUID): SpatialFinAudioTrack?

    suspend fun getAudioLyrics(itemId: UUID): SpatialFinLyrics?

    suspend fun getSuggestions(): List<SpatialFinItem>

    suspend fun getResumeItems(): List<SpatialFinItem>

    suspend fun getLatestMedia(parentId: UUID): List<SpatialFinItem>

    /**
     * Jellyfin's "more like this" (`/Items/{id}/Similar`) — same kind as [itemId] (movies
     * for a movie, series for a series). Empty offline: similarity is computed server-side.
     */
    suspend fun getSimilarItems(itemId: UUID, limit: Int = 16): List<SpatialFinItem>

    suspend fun getSeasons(seriesId: UUID, offline: Boolean = false): List<SpatialFinSeason>

    suspend fun getNextUp(seriesId: UUID? = null): List<SpatialFinEpisode>

    suspend fun getEpisodes(
        seriesId: UUID,
        seasonId: UUID,
        fields: List<ItemFields>? = null,
        startItemId: UUID? = null,
        limit: Int? = null,
        offline: Boolean = false,
    ): List<SpatialFinEpisode>

    suspend fun getDownloadedEpisodes(showId: UUID): List<SpatialFinEpisode> = emptyList()

    /**
     * @param mediaSourceId REQUIRED for [audioStreamIndex] / [subtitleStreamIndex] to have
     *   any effect. Jellyfin only applies a requested stream index to the media source the
     *   request names — with no `MediaSourceId` it silently ignores both and builds the
     *   transcode against the container's own default track.
     */
    suspend fun getMediaSources(
        itemId: UUID,
        includePath: Boolean = false,
        maxBitrate: Long? = null,
        audioStreamIndex: Int? = null,
        subtitleStreamIndex: Int? = null,
        mediaSourceId: String? = null,
        ignoreAudioCodecRestrictions: Boolean = false,
        disableDirectPlay: Boolean = false,
    ): List<SpatialFinSource>

    suspend fun getStreamUrl(
        itemId: UUID,
        mediaSourceId: String,
        audioStreamIndex: Int? = null,
    ): String

    suspend fun getAudioStreamUrl(
        itemId: UUID,
        mediaSourceId: String? = null,
    ): String

    /**
     * An HLS stream URL whose audio is server-transcoded to one of [allowedAudioCodecs] while
     * the video is copied. Used by split-A/V when the picked receiver's chain cannot render
     * the source audio codec (e.g. TrueHD on a DD+/Atmos soundbar). Mirrors the proven
     * direct-play HLS path (`master.m3u8` + `SegmentContainer=ts`) rather than the
     * `static=false&audioCodec=` raw-`/stream` rewrite, which produced an unreadable
     * live-transcode container on some receivers. Uses an effectively-unbounded bitrate so
     * the *only* transcode reason is the audio codec — never bandwidth — preserving the best
     * possible audio. [startPositionMs] is sent in the PlaybackInfo request so Jellyfin bakes
     * the offset into the generated playlist; callers must not append `startTimeTicks` to the
     * returned HLS URL because Jellyfin rejects segment requests that inherit that query.
     * Returns "" if no URL could be produced.
     */
    suspend fun getAudioTranscodeStreamUrl(
        itemId: UUID,
        mediaSourceId: String,
        allowedAudioCodecs: List<String>,
        startPositionMs: Long = 0L,
        audioStreamIndex: Int? = null,
    ): String

    fun getUniversalAudioStreamUrl(
        itemId: UUID,
        mediaSourceId: String? = null,
        startPositionTicks: Long = 0L,
    ): String

    suspend fun getMediaAttachment(
        itemId: UUID,
        mediaSourceId: String,
        attachmentIndex: Int,
    ): ByteArray?

    suspend fun getSegments(itemId: UUID): List<SpatialFinSegment>

    suspend fun getTrickplayData(itemId: UUID, width: Int, index: Int): ByteArray?

    suspend fun getSyncPlayGroups(): List<SyncPlayGroup>

    suspend fun createSyncPlayGroup(name: String): SyncPlayGroup

    suspend fun joinSyncPlayGroup(groupId: UUID)

    suspend fun leaveSyncPlayGroup()

    suspend fun setSyncPlayQueue(itemIds: List<UUID>, playingItemIndex: Int, startPositionTicks: Long)

    suspend fun pauseSyncPlay()

    suspend fun unpauseSyncPlay()

    suspend fun seekSyncPlay(positionTicks: Long)

    suspend fun stopSyncPlay()

    suspend fun nextSyncPlayItem(playlistItemId: UUID)

    suspend fun previousSyncPlayItem(playlistItemId: UUID)

    fun observePlayStateMessages(): Flow<PlaystateMessage>

    fun observeSyncPlayCommandMessages(): Flow<SyncPlayCommandMessage>

    fun observeSyncPlayGroupUpdates(): Flow<SyncPlayGroupUpdateMessage>

    fun observeGeneralCommandMessages(): Flow<GeneralCommandMessage>

    fun observeSessions(): Flow<List<org.jellyfin.sdk.model.api.SessionInfoDto>>

    suspend fun getSessions(controllableByUserId: UUID? = null): List<org.jellyfin.sdk.model.api.SessionInfoDto>

    suspend fun sendPlaystateCommand(sessionId: String, command: org.jellyfin.sdk.model.api.PlaystateCommand, seekPositionTicks: Long? = null)

    suspend fun sendGeneralCommand(sessionId: String, command: org.jellyfin.sdk.model.api.GeneralCommandType, arguments: Map<String, String>? = null)

    fun observeRealtimeEvents(): Flow<JellyfinRealtimeEvent>

    fun observeSocketState(): Flow<SocketApiState>

    suspend fun postCapabilities()

    suspend fun postPlaybackStart(itemId: UUID)

    suspend fun postPlaybackStop(
        itemId: UUID,
        positionTicks: Long,
        playedPercentage: Int,
        markedPlayed: Boolean = false,
    )

    suspend fun postPlaybackProgress(
        itemId: UUID,
        positionTicks: Long,
        isPaused: Boolean,
        volumeLevel: Int? = null,
        isMuted: Boolean = false,
    )

    suspend fun markAsFavorite(itemId: UUID)

    suspend fun searchRemoteSubtitles(itemId: UUID, language: String): List<org.jellyfin.sdk.model.api.RemoteSubtitleInfo>

    suspend fun downloadRemoteSubtitles(itemId: UUID, subtitleId: String)

    suspend fun unmarkAsFavorite(itemId: UUID)

    suspend fun markAsPlayed(itemId: UUID)

    suspend fun markAsUnplayed(itemId: UUID)

    /** Trigger Jellyfin's metadata refresh for an item. */
    suspend fun refreshItemMetadata(itemId: UUID)

    /**
     * Current provider IDs on the server (IMDb, TMDB, TVDB, etc). Keys are
     * capitalised Jellyfin provider names — "Imdb", "Tmdb", "Tvdb". Returns
     * an empty map when the item has no provider IDs set or when the fetch
     * failed; callers should treat the distinction as "nothing to show".
     */
    suspend fun getItemProviderIds(itemId: UUID): Map<String, String>

    /**
     * Overwrite a single provider ID on an item and kick a metadata refresh.
     * Passing [value] = null clears that key. Intended surface: an edit dialog
     * that lets the user paste an IMDb ID for a library item that matched the
     * wrong title (or had no match at all). Returns true when Jellyfin accepted
     * the write — the subsequent refresh is triggered regardless, since a
     * refresh on an already-correct item is harmless.
     */
    suspend fun setItemProviderId(itemId: UUID, providerKey: String, value: String?): Boolean

    /** Ask Jellyfin to delete an item from the library. Returns true on success. */
    suspend fun deleteItem(itemId: UUID): Boolean

    fun getBaseUrl(): String

    fun getAccessToken(): String?

    /**
     * The Jellyfin device id for this client, matching the `deviceId` of our own
     * SessionInfoDto. Used by the network remote control to exclude the controlling device
     * from the list of controllable sessions. Null when offline / not yet connected.
     */
    fun getDeviceId(): String?

    suspend fun updateDeviceName(name: String)

    suspend fun getUserConfiguration(): UserConfiguration?

    /**
     * Returns whether the signed-in Jellyfin user is permitted to remotely control other users'
     * sessions (`isAdministrator || enableRemoteControlOfOtherUsers`), or `null` when offline,
     * unauthenticated, or the policy fetch fails.
     */
    suspend fun getCurrentUserPolicy(): Boolean?

    suspend fun getDownloads(): List<SpatialFinItem>

    fun getUserId(): UUID
}
