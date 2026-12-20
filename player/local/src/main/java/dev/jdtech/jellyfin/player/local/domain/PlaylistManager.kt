package dev.jdtech.jellyfin.player.local.domain

import androidx.core.net.toUri
import androidx.media3.common.MimeTypes
import java.net.HttpURLConnection
import java.net.URL
import dev.jdtech.jellyfin.downloads.DownloadFileAccess
import dev.jdtech.jellyfin.models.MediaStreamLanguage
import dev.jdtech.jellyfin.models.SpatialFinChapter
import dev.jdtech.jellyfin.models.SpatialFinEpisode
import dev.jdtech.jellyfin.models.SpatialFinItem
import dev.jdtech.jellyfin.models.SpatialFinItemPerson
import dev.jdtech.jellyfin.models.SpatialFinMovie
import dev.jdtech.jellyfin.models.SpatialFinShow
import dev.jdtech.jellyfin.models.SpatialFinSourceType
import dev.jdtech.jellyfin.models.SpatialFinSources
import dev.jdtech.jellyfin.models.isDownloaded
import dev.jdtech.jellyfin.models.toSpatialFinItem
import dev.jdtech.jellyfin.player.core.domain.models.ExternalSubtitle
import dev.jdtech.jellyfin.player.core.domain.models.PlayerChapter
import dev.jdtech.jellyfin.player.core.domain.models.PlayerContentSource
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import dev.jdtech.jellyfin.player.core.domain.models.PlayerPerson
import dev.jdtech.jellyfin.player.core.domain.models.TrickplayInfo
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.usb.UsbObjectReader
import dev.jdtech.jellyfin.usb.UsbVolumeUri
import dev.jdtech.jellyfin.plugins.repository.PluginContentRepository
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.MediaStreamType
import timber.log.Timber

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.jdtech.jellyfin.network.UrlTargetPolicy
import dev.jdtech.jellyfin.network.withSsrfGuard
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Thrown when a [SpatialFinItem] cannot be turned into a playable [PlayerItem]
 * (e.g. the server returned no usable media sources). Typed so direct-play
 * callers can surface a real error instead of a silent no-op, while playlist
 * next/prev navigation can still catch it and skip the offending item.
 */
class PlaylistConversionException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

class PlaylistManager @Inject internal constructor(
    @ApplicationContext private val context: Context,
    private val repository: JellyfinRepository,
    private val appPreferences: AppPreferences,
    private val pluginContentRepository: PluginContentRepository,
    okHttpClient: OkHttpClient,
    private val usbObjectReader: UsbObjectReader?,
) {
    internal constructor(
        context: Context,
        repository: JellyfinRepository,
        appPreferences: AppPreferences,
        pluginContentRepository: PluginContentRepository,
        usbObjectReader: UsbObjectReader? = null,
    ) : this(
        context = context,
        repository = repository,
        appPreferences = appPreferences,
        pluginContentRepository = pluginContentRepository,
        okHttpClient = OkHttpClient.Builder().withSsrfGuard(UrlTargetPolicy.PUBLIC_OR_LAN).build(),
        usbObjectReader = usbObjectReader,
    )

    private val subtitleProbeClient: OkHttpClient =
        okHttpClient
            .newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .build()
    private var startItem: SpatialFinItem? = null
    private var items: List<SpatialFinItem> = emptyList()
    private val playerItems: MutableList<PlayerItem> = mutableListOf()
    var currentItemIndex: Int = 0

    suspend fun getInitialItem(
        itemId: UUID,
        itemKind: BaseItemKind,
        mediaSourceIndex: Int? = null,
        maxBitrate: Long? = null,
        startFromBeginning: Boolean = false,
        audioStreamIndex: Int? = null,
        subtitleStreamIndex: Int? = null,
        ignoreAudioCodecRestrictions: Boolean = false,
        disableDirectPlay: Boolean = false,
    ): PlayerItem? {
        Timber.d("Retrieving initial player item")

        val initialItem =
            when (itemKind) {
                BaseItemKind.MOVIE -> {
                    val movie = repository.getMovie(itemId)

                    items = listOf(movie)
                    movie
                }
                BaseItemKind.SERIES -> {
                    val nextUpEpisode = repository.getNextUp(itemId).firstOrNull()

                    val episodes =
                        if (nextUpEpisode != null) {
                            val season = repository.getSeason(nextUpEpisode.seasonId)
                            repository
                                .getEpisodes(
                                    seriesId = itemId,
                                    seasonId = season.id,
                                    fields = listOf(ItemFields.CHAPTERS, ItemFields.TRICKPLAY),
                                )
                                .filter { !it.missing }
                        } else {
                            val seasons = repository.getSeasons(itemId)
                            if (seasons.isEmpty()) {
                                return null
                            }
                            var resolvedEpisodes: List<SpatialFinEpisode> = emptyList()
                            for (season in seasons) {
                                val seasonEpisodes =
                                    repository
                                        .getEpisodes(
                                            seriesId = itemId,
                                            seasonId = season.id,
                                            fields = listOf(ItemFields.CHAPTERS, ItemFields.TRICKPLAY),
                                        )
                                        .filter { !it.missing }
                                if (seasonEpisodes.any { it.isDownloaded() }) {
                                    resolvedEpisodes = seasonEpisodes
                                    break
                                }
                                if (resolvedEpisodes.isEmpty() && seasonEpisodes.isNotEmpty()) {
                                    resolvedEpisodes = seasonEpisodes
                                }
                            }
                            resolvedEpisodes
                        }

                    if (episodes.isEmpty()) {
                        return null
                    }

                    val episode =
                        nextUpEpisode
                            ?: episodes.firstOrNull { it.isDownloaded() && !it.played }
                            ?: episodes.firstOrNull { it.isDownloaded() }
                            ?: episodes.first()

                    items = episodes
                    episode
                }
                BaseItemKind.SEASON -> {
                    val season = repository.getSeason(itemId)
                    val episodes =
                        repository
                            .getEpisodes(
                                seriesId = season.seriesId,
                                seasonId = season.id,
                                fields = listOf(ItemFields.CHAPTERS, ItemFields.TRICKPLAY),
                            )
                            .filter { !it.missing }

                    if (episodes.isEmpty()) {
                        return null
                    }

                    val episode =
                        episodes.firstOrNull { it.isDownloaded() && !it.played }
                            ?: episodes.firstOrNull { it.isDownloaded() }
                            ?: episodes.first()

                    items = episodes
                    episode
                }
                BaseItemKind.EPISODE -> {
                    val episode = repository.getEpisode(itemId)

                    val episodes =
                        repository
                            .getEpisodes(
                                seriesId = episode.seriesId,
                                seasonId = episode.seasonId,
                                fields = listOf(ItemFields.CHAPTERS, ItemFields.TRICKPLAY),
                            )
                            .filter { !it.missing }

                    items = episodes
                    episode
                }
                BaseItemKind.AUDIO, BaseItemKind.AUDIO_BOOK -> {
                    val item = repository.getItem(itemId) ?: return null
                    items = listOf(item)
                    item
                }
                else -> null
            }

        if (initialItem == null) {
            return null
        }

        startItem = initialItem

        currentItemIndex = items.indexOfFirst { it.id == initialItem.id }

        val playbackPosition =
            if (!startFromBeginning) initialItem.playbackPositionTicks.div(10000) else 0
        val playerItem = initialItem.toPlayerItem(
            mediaSourceIndex = mediaSourceIndex,
            maxBitrate = maxBitrate,
            playbackPosition = playbackPosition,
            audioStreamIndex = audioStreamIndex,
            subtitleStreamIndex = subtitleStreamIndex,
            ignoreAudioCodecRestrictions = ignoreAudioCodecRestrictions,
            disableDirectPlay = disableDirectPlay,
        )
        playerItems.add(playerItem)

        return playerItem
    }

    suspend fun getInitialItemForUniversal(
        pluginId: String,
        itemId: String,
        videoUrl: String,
        title: String,
    ): PlayerItem {
        Timber.d(
            "Resolving universal item: %s from plugin: %s url=%s",
            itemId,
            pluginId,
            videoUrl.substringBefore('?'),
        )

        val resolved = try {
            pluginContentRepository.getVideoUrl(pluginId, videoUrl)
        } catch (e: Exception) {
            Timber.d(e, "Exception during universal URL resolution for %s", itemId)
            null
        }

        requireNotNull(resolved) {
            "Could not resolve playable stream for universal item $itemId"
        }

        val resolvedUrl = resolved.url
        val mimeType =
            if (
                resolvedUrl.startsWith("data:application/dash+xml;base64,", ignoreCase = true) ||
                resolvedUrl.substringBefore('?').endsWith(".mpd", ignoreCase = true) ||
                resolvedUrl.contains("application/dash+xml", ignoreCase = true)
            ) {
                "application/dash+xml"
            } else {
                resolved.mimeType
            }

        Timber.d(
            "Final resolved universal stream: scheme=%s mimeType=%s",
            resolvedUrl.substringBefore(':'),
            mimeType,
        )

        val playerItem =
            PlayerItem(
                name = title,
                itemId = UUID.nameUUIDFromBytes(itemId.toByteArray()),
                mediaSourceUri = resolvedUrl,
                mediaSourceId = itemId,
                contentSource = PlayerContentSource.UNIVERSAL,
                playbackPosition = 0L,
                mimeType = mimeType,
                videoUrl = resolved.videoUrl,
                audioUrl = resolved.audioUrl,
                videoMimeType = resolved.videoMimeType,
                audioMimeType = resolved.audioMimeType
            )
        playerItems.clear()
        playerItems.add(playerItem)
        currentItemIndex = 0
        return playerItem
    }

    suspend fun loadNextUniversalItems(pluginId: String, currentVideoUrl: String) {
        val newItems = pluginContentRepository.getPager(pluginId, currentVideoUrl)
        newItems.forEach { item ->
            val playerItem = PlayerItem(
                name = item.title,
                itemId = UUID.nameUUIDFromBytes(item.id.toByteArray()),
                mediaSourceUri = item.videoUrl,
                mediaSourceId = item.id,
                contentSource = PlayerContentSource.UNIVERSAL,
                playbackPosition = 0L,
                mimeType = null,
                videoUrl = item.videoUrl,
                audioUrl = null,
                videoMimeType = null,
                audioMimeType = null,
                isLive = item.isLive
            )
            playerItems.add(playerItem)
        }
    }

    suspend fun resolveUniversalItem(playerItem: PlayerItem, pluginId: String): PlayerItem {
        val resolved = try {
            pluginContentRepository.getVideoUrl(pluginId, playerItem.videoUrl ?: playerItem.mediaSourceUri, playerItem.isLive)
        } catch (e: Exception) {
            Timber.d(e, "Exception during universal item resolution for %s", playerItem.mediaSourceId)
            null
        }
        val resolvedUrl = resolved?.url ?: playerItem.mediaSourceUri
        val mimeType =
            if (
                resolvedUrl.startsWith("data:application/dash+xml;base64,", ignoreCase = true) ||
                resolvedUrl.substringBefore('?').endsWith(".mpd", ignoreCase = true) ||
                resolvedUrl.contains("application/dash+xml", ignoreCase = true)
            ) {
                "application/dash+xml"
            } else {
                resolved?.mimeType
            }

        return playerItem.copy(
            mediaSourceUri = resolvedUrl,
            mimeType = mimeType,
            videoUrl = resolved?.videoUrl,
            audioUrl = resolved?.audioUrl,
            videoMimeType = resolved?.videoMimeType,
            audioMimeType = resolved?.audioMimeType
        )
    }

    fun getStorySoFarContext(): String? {
        if (items.isEmpty() || currentItemIndex <= 0) return null

        val contextItems = items.subList(maxOf(0, currentItemIndex - 3), currentItemIndex)
        if (contextItems.isEmpty()) return null

        val sb = StringBuilder()
        contextItems.forEach { item ->
            if (item is SpatialFinEpisode) {
                sb.append("Ep ${item.indexNumber} '${item.name}': ${item.overview.take(200)}... ")
            }
        }
        return sb.toString().trim().takeIf { it.isNotBlank() }
    }

    suspend fun getPreviousPlayerItem(): PlayerItem? {

        val itemIndex = currentItemIndex - 1
        val playerItem =
            when (startItem) {
                is SpatialFinMovie -> null
                is SpatialFinEpisode -> {
                    if (currentItemIndex == 0) {
                        null
                    } else {
                        val item = items[itemIndex]
                        if (playerItems.firstOrNull { it.itemId == item.id } == null) {
                            try {
                                item.toPlayerItem(null, null, 0L)
                            } catch (e: Exception) {
                                // Skip this item in playlist nav, but keep the stacktrace
                                // (string interpolation dropped it) so the skip is diagnosable.
                                Timber.e(e, "Failed to convert previous playlist item %s to PlayerItem", item.id)
                                null
                            }
                        } else {
                            null
                        }
                    }
                }
                else -> {
                    if (itemIndex >= 0 && itemIndex < playerItems.size) {
                        playerItems[itemIndex]
                    } else {
                        null
                    }
                }
            }

        if (playerItem != null && !playerItems.contains(playerItem)) {
            playerItems.add(playerItem)
        }

        return playerItem
    }

    suspend fun getNextPlayerItem(): PlayerItem? {
        Timber.d("Retrieving next player item")

        val itemIndex = currentItemIndex + 1
        val playerItem =
            when (startItem) {
                is SpatialFinMovie -> null
                is SpatialFinEpisode -> {
                    if (currentItemIndex == items.lastIndex) {
                        null
                    } else {
                        val item = items[itemIndex]
                        if (playerItems.firstOrNull { it.itemId == item.id } == null) {
                            try {
                                item.toPlayerItem(null, null, 0L)
                            } catch (e: Exception) {
                                // Skip this item in playlist nav, but keep the stacktrace
                                // (string interpolation dropped it) so the skip is diagnosable.
                                Timber.e(e, "Failed to convert next playlist item %s to PlayerItem", item.id)
                                null
                            }
                        } else {
                            null
                        }
                    }
                }
                else -> {
                    if (itemIndex < playerItems.size) {
                        playerItems[itemIndex]
                    } else {
                        null
                    }
                }
            }

        if (playerItem != null && !playerItems.contains(playerItem)) {
            playerItems.add(playerItem)
        }

        return playerItem
    }

    fun setCurrentMediaItemIndex(itemId: UUID) {
        currentItemIndex = items.indexOfFirst { it.id == itemId }
    }

    suspend fun getPlayerItem(
        itemId: UUID,
        playbackPosition: Long = 0L,
        playlistItemId: UUID? = null,
        mediaSourceIndex: Int? = null,
        maxBitrate: Long? = null,
    ): PlayerItem? {
        val item = repository.getItem(itemId) ?: return null
        return item.toPlayerItem(mediaSourceIndex, maxBitrate, playbackPosition).copy(
            playlistItemId = playlistItemId
        )
    }

    private suspend fun SpatialFinItem.toPlayerItem(
        mediaSourceIndex: Int?,
        maxBitrate: Long?,
        playbackPosition: Long,
        audioStreamIndex: Int? = null,
        subtitleStreamIndex: Int? = null,
        ignoreAudioCodecRestrictions: Boolean = false,
        disableDirectPlay: Boolean = false,
    ): PlayerItem {
        Timber.d("Converting SpatialFinItem ${this.id} to PlayerItem")

        val resolvedGenres =
            when (this) {
                is SpatialFinMovie -> genres
                is SpatialFinShow -> genres
                is SpatialFinEpisode ->
                    runCatching { repository.getShow(seriesId).genres }
                        .getOrDefault(emptyList())
                else -> emptyList()
            }
        // Phase 1 — discover the sources. Deliberately no stream indices: Jellyfin
        // needs a MediaSourceId alongside them, and which source we want is exactly
        // what this call is here to find out.
        val discoveredSources = repository.getMediaSources(
            itemId = id,
            includePath = true,
            maxBitrate = maxBitrate,
            ignoreAudioCodecRestrictions = ignoreAudioCodecRestrictions,
            disableDirectPlay = disableDirectPlay,
        )
        val inferredAnime = isAnimeItem(this, resolvedGenres, discoveredSources)
        val preferredAudioLanguage =
            if (inferredAnime) {
                appPreferences.getValue(appPreferences.animeAudioLanguage)
            } else {
                appPreferences.getValue(appPreferences.nonAnimeAudioLanguage)
                    ?: appPreferences.getValue(appPreferences.preferredAudioLanguage)
            }
        val playableSources = filterPlayableMediaSources(
            sources = discoveredSources,
            isUsbVolumeMounted = { volId -> usbObjectReader?.isVolumeMounted(volId) == true },
        )
        val completedLocalSources =
            playableSources.filter {
                it.type == SpatialFinSourceType.LOCAL || it.type == SpatialFinSourceType.USB
            }
        val discoveredSource =
            if (mediaSourceIndex == null) {
                chooseBestMediaSource(
                    mediaSources = completedLocalSources.ifEmpty { playableSources.ifEmpty { discoveredSources } },
                    preferredAudioLanguage = preferredAudioLanguage,
                    preferStyledSubtitles = inferredAnime,
                    requestedAudioStreamIndex = audioStreamIndex,
                )
            } else {
                val indexed = discoveredSources.getOrNull(mediaSourceIndex)
                val isOfflineType = indexed?.type == SpatialFinSourceType.LOCAL ||
                    indexed?.type == SpatialFinSourceType.USB
                val indexedPlayable = indexed != null && (!isOfflineType || indexed in completedLocalSources)
                completedLocalSources.firstOrNull { it.id == indexed?.id }
                    ?: if (mediaSourceIndex == 0 && completedLocalSources.isNotEmpty()) {
                        completedLocalSources.first()
                    } else if (indexedPlayable) {
                        indexed
                    } else {
                        playableSources.firstOrNull { it.id == indexed?.id }
                            ?: playableSources.firstOrNull()
                            ?: indexed
                    }
            } ?: throw PlaylistConversionException("No media sources available for item $id")

        // When Split-A/V Theater Audio is active and we must remux an unsupported container
        // (e.g. Blu-ray .m2ts) for the muted video player, prefer an fMP4-copyable audio stream
        // (aac/eac3/ac3/opus/mp3) if present so Jellyfin copies both video and audio with zero
        // transcoding while spatialfin-avr streams the original lossless track directly.
        val remuxCopyableAudioIndex =
            if (ignoreAudioCodecRestrictions && disableDirectPlay) {
                discoveredSource.mediaStreams
                    .filter { it.type == MediaStreamType.AUDIO }
                    .firstOrNull { stream ->
                        stream.codec.lowercase() in setOf("aac", "eac3", "ac3", "opus", "mp3")
                    }
                    ?.index
            } else {
                null
            }

        // An explicit pick wins; otherwise fall back to the preferred language,
        // matched against titles too so a track with no container language tag
        // still counts.
        val effectiveAudioStreamIndex = remuxCopyableAudioIndex
            ?: audioStreamIndex
            ?: discoveredSource.mediaStreams
                .filter { it.type == MediaStreamType.AUDIO }
                .firstOrNull { streamMatchesLanguage(it, preferredAudioLanguage) }
                ?.index

        val effectiveMaxBitrate =
            when {
                maxBitrate != null -> maxBitrate
                ignoreAudioCodecRestrictions -> null
                preferredAudioLanguage.isNullOrBlank() -> null
                sourceHasPreferredLanguageInUnsupportedCodec(discoveredSource, preferredAudioLanguage) -> 8_000_000L
                else -> null
            }

        // Phase 2 — re-request the chosen source by id so the stream indices are
        // honoured. Skipped when playing a local downloaded source or when there is
        // nothing to ask for beyond phase 1.
        val needsStreamSelection =
            effectiveAudioStreamIndex != null || subtitleStreamIndex != null
        val mediaSource =
            if (
                discoveredSource.type == SpatialFinSourceType.LOCAL ||
                    discoveredSource.type == SpatialFinSourceType.USB ||
                    (!needsStreamSelection && effectiveMaxBitrate == maxBitrate)
            ) {
                discoveredSource
            } else {
                val resolvedSources = repository.getMediaSources(
                    itemId = id,
                    includePath = true,
                    maxBitrate = effectiveMaxBitrate,
                    audioStreamIndex = effectiveAudioStreamIndex,
                    subtitleStreamIndex = subtitleStreamIndex,
                    mediaSourceId = discoveredSource.id,
                    ignoreAudioCodecRestrictions = ignoreAudioCodecRestrictions,
                    disableDirectPlay = disableDirectPlay,
                )
                resolvedSources.firstOrNull { it.id == discoveredSource.id }
                    ?: chooseBestMediaSource(
                        mediaSources = resolvedSources,
                        preferredAudioLanguage = preferredAudioLanguage,
                        preferStyledSubtitles = inferredAnime,
                        requestedAudioStreamIndex = effectiveAudioStreamIndex,
                    )
                    ?: discoveredSource
            }
        Timber.i(
            "Playlist source selection itemId=%s inferredAnime=%b preferredAudio=%s selectedSource=%s selectedCodec=%s effectiveMaxBitrate=%s",
            id,
            inferredAnime,
            preferredAudioLanguage,
            mediaSource.name.ifBlank { mediaSource.id },
            mediaSource.mediaStreams.firstOrNull { it.type == MediaStreamType.AUDIO && streamMatchesLanguage(it, preferredAudioLanguage) }?.codec,
            effectiveMaxBitrate,
        )
        // Include both embedded and truly-external subtitle streams. Use Jellyfin's
        // server-provided deliveryUrl as-is: Jellyfin's index-mapping behavior varies per
        // file (server-side bugs in some Jellyfin versions produce mismatched content for
        // some tracks), but rewriting the URL client-side fixes one file while breaking
        // another. Passing the path Jellyfin itself returned is the most consistent
        // behavior.
        val subtitleStreams = mediaSource.mediaStreams.filter { mediaStream ->
            if (mediaStream.type != MediaStreamType.SUBTITLE) return@filter false
            val path = mediaStream.path
            if (path.isNullOrBlank()) return@filter false
            if (mediaSource.type == SpatialFinSourceType.LOCAL ||
                mediaSource.type == SpatialFinSourceType.USB
            ) {
                isReadableLocalMediaPath(path)
            } else {
                true
            }
        }
        subtitleStreams.take(5).forEach { s ->
            Timber.i(
                "Subtitle sideload index=%s codec=%s isExternal=%b lang=%s path=%s",
                s.index, s.codec, s.isExternal, s.language, s.path?.substringBefore('?'),
            )
        }
        // Media3's SingleSampleMediaPeriod loads the entire subtitle into a single
        // ByteBuffer via Arrays.copyOf (doubles on grow), so an N-byte track needs ~2N
        // of heap. Probe Content-Length on IO dispatchers and drop tracks above
        // MAX_SUBTITLE_BYTES so Media3 never attempts the load.
        val externalSubtitles = coroutineScope {
            // Bound concurrency so a multi-track "signs & songs" pack can't open dozens of
            // simultaneous connections to a slow server; cap each probe so one stalled
            // response can't hold up the player-open path (toPlayerItem). A null result
            // (network error OR timeout) means "unknown size" and the track is kept.
            val probeLimiter = Semaphore(MAX_CONCURRENT_SUBTITLE_PROBES)
            subtitleStreams
                .map { mediaStream ->
                    ExternalSubtitle(
                        mediaStream.title,
                        mediaStream.language,
                        mediaStream.path!!.toUri(),
                        when (mediaStream.codec.lowercase()) {
                            "subrip", "srt", "mov_text", "tx3g", "mov-text", "subviewer", "microdvd" -> MimeTypes.APPLICATION_SUBRIP
                            "webvtt", "vtt" -> MimeTypes.TEXT_VTT
                            "ass", "ssa" -> MimeTypes.TEXT_SSA
                            "ttml" -> MimeTypes.APPLICATION_TTML
                            else -> {
                                val pathExt = mediaStream.path?.substringBefore('?')
                                    ?.substringAfterLast('.', "")?.lowercase().orEmpty()
                                when (pathExt) {
                                    "srt" -> MimeTypes.APPLICATION_SUBRIP
                                    "vtt" -> MimeTypes.TEXT_VTT
                                    "ass", "ssa" -> MimeTypes.TEXT_SSA
                                    "ttml" -> MimeTypes.APPLICATION_TTML
                                    else -> MimeTypes.TEXT_UNKNOWN
                                }
                            }
                        },
                    )
                }
                .map { sub ->
                    async(Dispatchers.IO) {
                        val probed = probeLimiter.withPermit {
                            withTimeoutOrNull(SUBTITLE_PROBE_TIMEOUT_MS) {
                                probeSubtitleSize(sub.uri.toString())
                            }
                        }
                        sub to probed
                    }
                }
                .awaitAll()
                .mapNotNull { (sub, probedBytes) ->
                    if (shouldKeepSubtitle(probedBytes)) {
                        sub
                    } else {
                        Timber.w(
                            "Subtitle sideload DROPPED (too large %d bytes > cap %d): title=%s lang=%s uri=%s",
                            probedBytes, MAX_SUBTITLE_BYTES, sub.title, sub.language, sub.uri.toString().substringBefore('?'),
                        )
                        null
                    }
                }
        }
        val trickplayInfo =
            when (this) {
                is SpatialFinSources -> {
                    this.trickplayInfo?.get(mediaSource.id)?.let {
                        TrickplayInfo(
                            width = it.width,
                            height = it.height,
                            tileWidth = it.tileWidth,
                            tileHeight = it.tileHeight,
                            thumbnailCount = it.thumbnailCount,
                            interval = it.interval,
                            bandwidth = it.bandwidth,
                        )
                    }
                }
                else -> null
            }
        return PlayerItem(
            name = name,
            itemId = id,
            mediaSourceId = mediaSource.id,
            mediaSourceUri = mediaSource.path,
            playbackPosition = playbackPosition,
            runtimeMs = (runtimeTicks / 10_000L).coerceAtLeast(0L),
            parentIndexNumber = if (this is SpatialFinEpisode) parentIndexNumber else null,
            indexNumber = if (this is SpatialFinEpisode) indexNumber else null,
            indexNumberEnd = if (this is SpatialFinEpisode) indexNumberEnd else null,
            externalSubtitles = externalSubtitles,
            chapters = chapters.toPlayerChapters(),
            trickplayInfo = trickplayInfo,
            people = when (this) {
                is SpatialFinMovie -> people.toPlayerPeople()
                is SpatialFinEpisode -> people.toPlayerPeople()
                else -> emptyList()
            },
            overview = overview,
            genres = resolvedGenres,
            ratings = ratings,
            productionYear = when (this) {
                is SpatialFinMovie -> productionYear
                is SpatialFinShow -> productionYear
                else -> null
            },
            officialRating = when (this) {
                is SpatialFinMovie -> officialRating
                is SpatialFinShow -> officialRating
                else -> null
            },
            backdropImageUri = when (this) {
                is SpatialFinEpisode -> (images.backdrop ?: images.primary)?.toString()
                is SpatialFinMovie -> (images.backdrop ?: images.primary)?.toString()
                else -> null
            },
            logoImageUri = when (this) {
                is SpatialFinEpisode -> (images.showLogo ?: images.logo)?.toString()
                is SpatialFinMovie -> images.logo?.toString()
                is dev.jdtech.jellyfin.models.SpatialFinShow -> images.logo?.toString()
                else -> null
            },
            seriesName = if (this is SpatialFinEpisode) seriesName else null,
            seriesId = if (this is SpatialFinEpisode) seriesId else null,
            isLive = if (this is dev.jdtech.jellyfin.plugins.model.UniversalSpatialFinItem) this.universalMediaItem.isLive else false,
            mediaStreams = mediaSource.mediaStreams,
            mediaAttachments = mediaSource.mediaAttachments,
            // What we asked for, since that is also what the local track selector
            // will target on a direct play — where Jellyfin keeps reporting the
            // container's own default because every track is being delivered.
            audioStreamIndex = effectiveAudioStreamIndex ?: mediaSource.defaultAudioStreamIndex,
            subtitleStreamIndex = subtitleStreamIndex ?: mediaSource.defaultSubtitleStreamIndex,
            video3DFormat = (this as? SpatialFinMovie)?.video3DFormat,
        )
    }

    private fun chooseBestMediaSource(
        mediaSources: List<dev.jdtech.jellyfin.models.SpatialFinSource>,
        preferredAudioLanguage: String?,
        preferStyledSubtitles: Boolean,
        requestedAudioStreamIndex: Int? = null,
    ): dev.jdtech.jellyfin.models.SpatialFinSource? {
        return mediaSources.maxByOrNull { source ->
            var score = 0
            if (source.type == SpatialFinSourceType.LOCAL || source.type == SpatialFinSourceType.USB) {
                score += 500
            }

            if (requestedAudioStreamIndex != null && source.mediaStreams.any { it.index == requestedAudioStreamIndex }) {
                score += 1000
            }

            val preferredAudioStream =
                preferredAudioLanguage?.let { preferred ->
                    source.mediaStreams.firstOrNull { stream ->
                        stream.type == MediaStreamType.AUDIO && streamMatchesLanguage(stream, preferred)
                    }
                }
            if (preferredAudioStream != null) {
                score += 400
                if (isBeamFriendlyAudioCodec(preferredAudioStream.codec)) {
                    score += 120
                } else {
                    score -= 80
                }
            }

            if (preferStyledSubtitles && source.mediaStreams.any { stream ->
                    stream.type == MediaStreamType.SUBTITLE &&
                        (stream.codec.equals("ass", ignoreCase = true) || stream.codec.equals("ssa", ignoreCase = true))
                }
            ) {
                score += 70
            }

            score += source.mediaStreams.count { it.type == MediaStreamType.AUDIO } * 10
            score
        }
    }

    private fun isAnimeItem(
        item: SpatialFinItem,
        genres: List<String>,
        mediaSources: List<dev.jdtech.jellyfin.models.SpatialFinSource>,
    ): Boolean {
        if (genres.any { it.contains("anime", ignoreCase = true) }) return true
        val hasJapaneseAudio = mediaSources.any { source ->
            source.mediaStreams.any { stream ->
                stream.type == MediaStreamType.AUDIO && streamMatchesLanguage(stream, "jpn")
            }
        }
        val hasStyledSubtitles = mediaSources.any { source ->
            source.mediaStreams.any { stream ->
                stream.type == MediaStreamType.SUBTITLE &&
                    (stream.codec.equals("ass", ignoreCase = true) || stream.codec.equals("ssa", ignoreCase = true))
            }
        }
        if (hasJapaneseAudio && hasStyledSubtitles) return true

        val titleText = listOf(item.name, item.originalTitle.orEmpty()).joinToString(" ")
        return titleText.any { char -> char.code in 0x3040..0x30FF || char.code in 0x4E00..0x9FFF }
    }

    private fun sourceHasPreferredLanguageInUnsupportedCodec(
        source: dev.jdtech.jellyfin.models.SpatialFinSource,
        preferredAudioLanguage: String,
    ): Boolean {
        val preferredAudioStream =
            source.mediaStreams.firstOrNull { stream ->
                stream.type == MediaStreamType.AUDIO &&
                    streamMatchesLanguage(stream, preferredAudioLanguage)
            } ?: return false
        return !isBeamFriendlyAudioCodec(preferredAudioStream.codec)
    }

    private fun isBeamFriendlyAudioCodec(codec: String): Boolean {
        return when (codec.lowercase()) {
            "aac", "mp4a-latm", "opus", "vorbis", "flac", "mp3",
            "eac3", "ac3", "ac4", "dts", "dtshd", "dts-hd", "dca", "truehd", "mlp", "alac",
            "pcm", "pcm_s16le", "pcm_s24le", "pcm_s32le", "wav" -> true
            else -> false
        }
    }

    private fun streamMatchesLanguage(
        stream: dev.jdtech.jellyfin.models.SpatialFinMediaStream,
        preferred: String?,
    ): Boolean = MediaStreamLanguage.matchesLanguage(stream, preferred)

    private fun List<SpatialFinChapter>.toPlayerChapters(): List<PlayerChapter> {
        return this.map { chapter ->
            PlayerChapter(startPosition = chapter.startPosition, name = chapter.name)
        }
    }

    private fun List<SpatialFinItemPerson>.toPlayerPeople(): List<PlayerPerson> {
        return this.map { person ->
            PlayerPerson(
                id = person.id.toString(),
                name = person.name,
                role = person.role,
                // PersonKind.toString() returns the serial name: "Actor", "Director", etc.
                type = person.type.toString(),
                imageUri = person.image.uri?.toString(),
            )
        }
    }

    companion object {
        // Skip subtitle tracks above this byte count. Anime typesetting-heavy ASS tracks
        // (full vector karaoke, 34k+ Dialogue lines) can reach 200+ MB; Media3's
        // SingleSampleMediaPeriod loads them into a single grown ByteBuffer (~2× size),
        // which OOMs the player even with largeHeap=true. 50 MB comfortably covers the
        // worst real "signs & songs" tracks while excluding the pathological ones.
        private const val MAX_SUBTITLE_BYTES = 50L * 1024L * 1024L

        // Max simultaneous subtitle Content-Length probes. Typical content has ≤6 tracks
        // (no throttling); a pathological multi-track pack is capped so it can't flood a
        // slow server with connections.
        private const val MAX_CONCURRENT_SUBTITLE_PROBES = 6

        // Upper bound on a single probe before we give up and treat the size as unknown.
        // Just above the underlying socket connect/read timeouts (3 s each) so a normal
        // slow-but-alive server still answers, while a hung one can't stall player open.
        private const val SUBTITLE_PROBE_TIMEOUT_MS = 4_000L

        /**
         * Keep a sideloaded subtitle unless we *positively* know it exceeds
         * [MAX_SUBTITLE_BYTES]. Unknown size (`null` — the probe failed or timed out) is
         * treated as allowed so a flaky/slow probe never silently hides working subtitles.
         */
        internal fun shouldKeepSubtitle(probedBytes: Long?): Boolean =
            probedBytes == null || probedBytes <= MAX_SUBTITLE_BYTES

        /**
         * Filters out incomplete (`.download`) or unreadable `LOCAL` sources (such as files in
         * `Download/SpatialFin` owned by another package or prior install under Android Scoped
         * Storage where `File.exists()` succeeds on FUSE but `open()` fails with `EACCES`).
         */
        internal fun filterPlayableMediaSources(
            sources: List<dev.jdtech.jellyfin.models.SpatialFinSource>,
            isReadableFile: (java.io.File) -> Boolean = DownloadFileAccess::isReadableFile,
            isUsbVolumeMounted: (UUID) -> Boolean = { false },
        ): List<dev.jdtech.jellyfin.models.SpatialFinSource> =
            sources.filter { source ->
                when (source.type) {
                    SpatialFinSourceType.LOCAL ->
                        isReadableLocalMediaPath(source.path, isReadableFile)
                    SpatialFinSourceType.USB -> {
                        val ref = UsbVolumeUri.parse(source.path)
                        ref != null && !ref.isInProgress && isUsbVolumeMounted(ref.volumeId)
                    }
                    else -> true
                }
            }

        internal fun isReadableLocalMediaPath(
            path: String,
            isReadableFile: (java.io.File) -> Boolean = DownloadFileAccess::isReadableFile,
        ): Boolean {
            if (path.isBlank()) return false
            if (path.startsWith("content://", ignoreCase = true)) return true
            if (path.startsWith("http://", ignoreCase = true) || path.startsWith("https://", ignoreCase = true)) {
                return true
            }
            if (path.endsWith(".download")) return false
            val filePath =
                if (path.startsWith("file:", ignoreCase = true)) {
                    runCatching { java.net.URI(path).path }.getOrNull()
                        ?: path.removePrefix("file://").removePrefix("file:")
                } else {
                    path
                }
            return isReadableFile(java.io.File(filePath))
        }
    }

    /**
     * Probe the byte size of a subtitle URL without downloading the body. Jellyfin's
     * subtitle endpoint rejects HEAD with 405 but returns `Content-Length` on GET, so we
     * start the GET, read the header, and close the stream before any body is consumed.
     * Returns null on any network error — the caller treats unknown size as allowed.
     */
    private fun probeSubtitleSize(url: String): Long? {
        return runCatching {
            val request = Request.Builder()
                .url(url)
                .get()
                .header("Accept-Encoding", "identity")
                .build()
            subtitleProbeClient.newCall(request).execute().use { response ->
                val len = response.body.contentLength()
                if (len >= 0) len else null
            }
        }.onFailure {
            Timber.d(it, "probeSubtitleSize failed for %s", url.substringBefore('?'))
        }.getOrNull()
    }
}
