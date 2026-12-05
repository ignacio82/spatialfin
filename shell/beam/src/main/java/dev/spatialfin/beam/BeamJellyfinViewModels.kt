package dev.spatialfin.beam

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.jdtech.jellyfin.api.SeerrApi
import dev.jdtech.jellyfin.api.SeerrMediaInfo
import dev.jdtech.jellyfin.api.SeerrSearchResult
import dev.jdtech.jellyfin.core.presentation.downloader.BulkDownloadState
import dev.jdtech.jellyfin.film.domain.DetailRelatedRows
import dev.jdtech.jellyfin.film.domain.SeriesBrowserState
import dev.jdtech.jellyfin.film.domain.SeriesSeasonBrowser
import dev.jdtech.jellyfin.film.domain.loadDetailRelatedRows
import dev.jdtech.jellyfin.models.BulkDownloadSettings
import dev.jdtech.jellyfin.models.CollectionType
import dev.jdtech.jellyfin.models.SpatialFinEpisode
import dev.jdtech.jellyfin.models.SpatialFinItem
import dev.jdtech.jellyfin.models.SpatialFinMovie
import dev.jdtech.jellyfin.models.SpatialFinSeason
import dev.jdtech.jellyfin.models.SpatialFinShow
import dev.jdtech.jellyfin.models.browsableItemKinds
import dev.jdtech.jellyfin.models.isDownloaded
import dev.jdtech.jellyfin.models.movieVersionGroupKey
import dev.jdtech.jellyfin.models.versionOptionsFrom
import dev.jdtech.jellyfin.repository.JellyfinRealtimeEvent
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.utils.BulkDownloadResult
import dev.jdtech.jellyfin.utils.Downloader
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Library / item-detail / show / season / search ViewModels and their UI states.
 */
data class BeamLibraryState(
    val title: String = "",
    val items: List<SpatialFinItem> = emptyList(),
    val isLoading: Boolean = false,
    val error: Throwable? = null,
)

@HiltViewModel
class BeamLibraryViewModel
@Inject
constructor(
    private val repository: JellyfinRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(BeamLibraryState())
    val state = _state.asStateFlow()
    private var loadJob: Job? = null

    fun load(parentId: UUID, title: String, type: CollectionType) {
        loadJob?.cancel()
        loadJob =
            viewModelScope.launch {
                _state.emit(_state.value.copy(isLoading = true, error = null, title = title))
                val includeTypes = type.browsableItemKinds(foldersFirst = true)
                val recursive = false

                runCatching {
                    repository.getItems(
                        parentId = parentId,
                        includeTypes = includeTypes,
                        recursive = recursive,
                        limit = 100,
                    )
                }.onSuccess { items ->
                    _state.emit(BeamLibraryState(title = title, items = items, isLoading = false))
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    _state.emit(BeamLibraryState(title = title, isLoading = false, error = error))
                }
            }
    }
}

data class BeamItemDetailState(
    val item: SpatialFinItem? = null,
    val availableVersions: List<SpatialFinMovie> = emptyList(),
    val related: DetailRelatedRows = DetailRelatedRows(),
    val seriesBrowser: SeriesBrowserState = SeriesBrowserState(),
    val isLoading: Boolean = false,
    val error: Throwable? = null,
)

@HiltViewModel
class BeamItemDetailViewModel
@Inject
constructor(
    private val repository: JellyfinRepository,
    val appPreferences: AppPreferences,
) : ViewModel() {
    /** Exposed for UI callers that need to build share URLs etc. */
    fun serverBaseUrl(): String = repository.getBaseUrl()

    private val _state = MutableStateFlow(BeamItemDetailState())
    val state = _state.asStateFlow()

    private val seriesSeasonBrowser = SeriesSeasonBrowser(repository, viewModelScope)

    private var loadJob: Job? = null
    private var relatedJob: Job? = null

    init {
        viewModelScope.launch {
            seriesSeasonBrowser.state.collect { browserState ->
                _state.update { it.copy(seriesBrowser = browserState) }
            }
        }
        observeRealtimeEvents()
    }

    @OptIn(FlowPreview::class)
    private fun observeRealtimeEvents() {
        viewModelScope.launch {
            repository.observeRealtimeEvents()
                .debounce(300)
                .collect { event ->
                    val current = _state.value
                    val currentItem = current.item ?: return@collect
                    val affectsSeasonStrip =
                        current.seriesBrowser.activeEpisodes.any { event.affects(it.id) } ||
                            current.seriesBrowser.selectedSeasonId?.let { event.affects(it) } == true
                    if (
                        event.affects(currentItem.id) ||
                            affectsSeasonStrip ||
                            event is JellyfinRealtimeEvent.LibraryChanged
                    ) {
                        if (currentItem is SpatialFinEpisode) {
                            seriesSeasonBrowser.invalidateSeason(current.seriesBrowser.selectedSeasonId)
                        }
                        load(currentItem.id)
                    }
                }
        }
    }

    fun load(itemId: UUID) {
        loadJob?.cancel()
        relatedJob?.cancel()

        val current = _state.value
        val isNewItem = current.item?.id != itemId
        if (isNewItem) {
            // Preserve the season browser state synchronously when swapping to another episode;
            // non-episodes clear it once loaded.
            _state.value =
                BeamItemDetailState(
                    seriesBrowser = current.seriesBrowser,
                    isLoading = true,
                )
        } else {
            _state.update { it.copy(error = null) }
        }

        loadJob =
            viewModelScope.launch {
                try {
                    val item = repository.getItem(itemId)
                    val versions = if (item is SpatialFinMovie) loadAvailableVersions(item) else emptyList()
                    if (item !is SpatialFinEpisode) {
                        seriesSeasonBrowser.reset()
                    }
                    _state.update { existing ->
                        existing.copy(
                            item = item,
                            availableVersions = versions,
                            related = if (isNewItem) DetailRelatedRows() else existing.related,
                            isLoading = false,
                            error = null,
                        )
                    }
                    when (item) {
                        is SpatialFinEpisode -> {
                            seriesSeasonBrowser.loadSeries(
                                seriesId = item.seriesId,
                                preferredSeasonId = item.seasonId,
                            )
                        }
                        null -> Unit
                        else -> loadRelated(item)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (error: Exception) {
                    _state.update { it.copy(isLoading = false, error = error) }
                }
            }
    }

    fun selectSeason(seasonId: UUID) {
        seriesSeasonBrowser.selectSeason(seasonId)
    }

    fun retryActiveSeason() {
        seriesSeasonBrowser.retryActiveSeason()
    }

    /** Off the critical path: the hero renders first, the rows fill in after. */
    private fun loadRelated(item: SpatialFinItem) {
        relatedJob?.cancel()
        relatedJob =
            viewModelScope.launch {
                val related = repository.loadDetailRelatedRows(item)
                _state.update { if (it.item?.id == item.id) it.copy(related = related) else it }
            }
    }

    fun toggleFavorite() {
        val current = _state.value.item ?: return
        viewModelScope.launch {
            runCatching {
                if (current.favorite) repository.unmarkAsFavorite(current.id)
                else repository.markAsFavorite(current.id)
            }
            load(current.id)
        }
    }

    fun togglePlayed() {
        val current = _state.value.item ?: return
        viewModelScope.launch {
            runCatching {
                if (current.played) repository.markAsUnplayed(current.id)
                else repository.markAsPlayed(current.id)
            }
            if (current is SpatialFinEpisode) {
                seriesSeasonBrowser.invalidateSeason(current.seasonId)
            }
            load(current.id)
        }
    }

    fun refreshMetadata() {
        val current = _state.value.item ?: return
        viewModelScope.launch {
            runCatching { repository.refreshItemMetadata(current.id) }
            kotlinx.coroutines.delay(3_000L)
            load(current.id)
        }
    }

    /** Emits true via [_deletedChannel] on success so the screen can pop back. */
    private val _deletedChannel = kotlinx.coroutines.channels.Channel<Boolean>(kotlinx.coroutines.channels.Channel.BUFFERED)
    val deletedEvents = _deletedChannel.receiveAsFlow()

    fun deleteItem() {
        val current = _state.value.item ?: return
        viewModelScope.launch {
            val deleted = runCatching { repository.deleteItem(current.id) }.getOrElse { false }
            _deletedChannel.send(deleted)
        }
    }

    private suspend fun loadAvailableVersions(movie: SpatialFinMovie): List<SpatialFinMovie> {
        val targetGroupKey = movie.movieVersionGroupKey() ?: return listOf(movie)
        return runCatching {
            val candidates = repository
                .getSearchItems(movie.name)
                .filterIsInstance<SpatialFinMovie>()
                .filter { it.movieVersionGroupKey() == targetGroupKey }
                .mapNotNull { candidate ->
                    runCatching { repository.getMovie(candidate.id) }.getOrElse { candidate }
                }
            movie.versionOptionsFrom(candidates)
        }.getOrDefault(listOf(movie))
    }
}

data class BeamShowState(
    val show: SpatialFinShow? = null,
    val seasons: List<SpatialFinSeason> = emptyList(),
    val downloadedEpisodes: List<SpatialFinEpisode> = emptyList(),
    val nextUp: SpatialFinEpisode? = null,
    val seriesBrowser: SeriesBrowserState = SeriesBrowserState(),
    val related: DetailRelatedRows = DetailRelatedRows(),
    val isLoading: Boolean = false,
    val error: Throwable? = null,
    val bulkDownload: BulkDownloadState = BulkDownloadState(),
)

@HiltViewModel
class BeamShowViewModel
@Inject
constructor(
    private val repository: JellyfinRepository,
    private val downloader: Downloader,
) : ViewModel() {
    private val _state = MutableStateFlow(BeamShowState())
    val state = _state.asStateFlow()

    private val seriesSeasonBrowser = SeriesSeasonBrowser(repository, viewModelScope)

    private var loadJob: Job? = null
    private var relatedJob: Job? = null
    private var activeShowId: UUID? = null
    private var requestedInitialSeasonId: UUID? = null

    init {
        viewModelScope.launch {
            seriesSeasonBrowser.state.collect { browserState ->
                _state.update {
                    it.copy(
                        seriesBrowser = browserState,
                        seasons = browserState.seasons,
                    )
                }
            }
        }
    }

    fun load(showId: UUID, initialSeasonId: UUID? = null) {
        val isNewShow = activeShowId != showId
        activeShowId = showId
        if (initialSeasonId != null) {
            requestedInitialSeasonId = initialSeasonId
        } else if (isNewShow) {
            requestedInitialSeasonId = null
        }

        loadJob?.cancel()
        if (isNewShow) {
            relatedJob?.cancel()
            seriesSeasonBrowser.reset()
            _state.value = BeamShowState(isLoading = true)
        } else {
            _state.update { it.copy(isLoading = true, error = null) }
        }

        loadJob =
            viewModelScope.launch {
                try {
                    val show = repository.getShow(showId)
                    val downloadedEpisodes =
                        runCatching { repository.getDownloadedEpisodes(showId) }
                            .getOrDefault(emptyList())
                            .distinctBy { it.id }
                    val nextUp =
                        runCatching { repository.getNextUp(showId).firstOrNull() }.getOrNull()
                            ?: downloadedEpisodes.firstOrNull { !it.played }
                            ?: downloadedEpisodes.firstOrNull()
                    _state.update { existing ->
                        existing.copy(
                            show = show,
                            downloadedEpisodes = downloadedEpisodes,
                            nextUp = nextUp,
                            isLoading = false,
                            error = null,
                        )
                    }
                    seriesSeasonBrowser.loadSeries(
                        seriesId = showId,
                        preferredSeasonId = requestedInitialSeasonId,
                        fallbackNextUpSeasonId = nextUp?.seasonId,
                        forceRefresh = !isNewShow,
                    )
                    loadRelated(show)
                } catch (e: CancellationException) {
                    throw e
                } catch (error: Exception) {
                    _state.update { it.copy(isLoading = false, error = error) }
                }
            }
    }

    fun selectSeason(seasonId: UUID) {
        requestedInitialSeasonId = seasonId
        seriesSeasonBrowser.selectSeason(seasonId)
    }

    fun retryActiveSeason() {
        seriesSeasonBrowser.retryActiveSeason()
    }

    private fun loadRelated(show: SpatialFinShow) {
        relatedJob?.cancel()
        relatedJob =
            viewModelScope.launch {
                val related = repository.loadDetailRelatedRows(show)
                _state.update { if (it.show?.id == show.id) it.copy(related = related) else it }
            }
    }

    fun toggleFavorite() {
        val current = _state.value.show ?: return
        viewModelScope.launch {
            runCatching {
                if (current.favorite) repository.unmarkAsFavorite(current.id)
                else repository.markAsFavorite(current.id)
            }
            load(current.id, initialSeasonId = _state.value.seriesBrowser.selectedSeasonId)
        }
    }

    fun togglePlayed() {
        val current = _state.value.show ?: return
        viewModelScope.launch {
            runCatching {
                if (current.played) repository.markAsUnplayed(current.id)
                else repository.markAsPlayed(current.id)
            }
            seriesSeasonBrowser.invalidateSeason(null)
            load(current.id, initialSeasonId = _state.value.seriesBrowser.selectedSeasonId)
        }
    }

    fun markActiveSeasonWatched() {
        val currentShowId = _state.value.show?.id ?: return
        val seasonId = _state.value.seriesBrowser.selectedSeasonId ?: return
        viewModelScope.launch {
            runCatching { repository.markAsPlayed(seasonId) }
            seriesSeasonBrowser.invalidateSeason(seasonId)
            load(currentShowId, initialSeasonId = seasonId)
        }
    }

    fun downloadActiveSeason(unwatchedOnly: Boolean, settings: BulkDownloadSettings) {
        val candidates =
            _state.value.seriesBrowser.activeEpisodes.filter { ep ->
                !ep.isDownloaded() && (!unwatchedOnly || !ep.played)
            }
        if (candidates.isEmpty()) return
        viewModelScope.launch {
            _state.update { it.copy(bulkDownload = BulkDownloadState(isQueuing = true)) }
            val result =
                runCatching { downloader.downloadItems(candidates, settings) }
                    .getOrElse { BulkDownloadResult(0, 0, candidates.size) }
            _state.update {
                it.copy(bulkDownload = BulkDownloadState(isQueuing = false, result = result))
            }
            seriesSeasonBrowser.invalidateSeason(_state.value.seriesBrowser.selectedSeasonId)
        }
    }

    fun downloadShow(showId: UUID, settings: BulkDownloadSettings) {
        viewModelScope.launch {
            _state.update { it.copy(bulkDownload = BulkDownloadState(isQueuing = true)) }
            runCatching {
                val seasons = repository.getSeasons(showId)
                val episodes = seasons.flatMap { season ->
                    repository.getEpisodes(seriesId = season.seriesId, seasonId = season.id, limit = 200)
                }
                downloader.downloadItems(episodes, settings)
            }.onSuccess { result ->
                _state.update { it.copy(bulkDownload = BulkDownloadState(isQueuing = false, result = result)) }
            }.onFailure {
                _state.update { it.copy(bulkDownload = BulkDownloadState(isQueuing = false, result = BulkDownloadResult(0, 0, 1))) }
            }
        }
    }

    fun clearBulkDownloadResult() {
        _state.update { it.copy(bulkDownload = it.bulkDownload.copy(result = null)) }
    }
}

data class BeamSeasonRedirectState(
    val resolvedShowId: UUID? = null,
    val isLoading: Boolean = true,
    val error: Throwable? = null,
)

@HiltViewModel
class BeamSeasonViewModel
@Inject
constructor(
    private val repository: JellyfinRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(BeamSeasonRedirectState())
    val state = _state.asStateFlow()
    private var resolveJob: Job? = null

    fun resolveShowId(seasonId: UUID) {
        resolveJob?.cancel()
        _state.value = BeamSeasonRedirectState(isLoading = true)
        resolveJob =
            viewModelScope.launch {
                try {
                    val season = repository.getSeason(seasonId)
                    _state.value = BeamSeasonRedirectState(resolvedShowId = season.seriesId, isLoading = false)
                } catch (e: CancellationException) {
                    throw e
                } catch (error: Exception) {
                    _state.value = BeamSeasonRedirectState(isLoading = false, error = error)
                }
            }
    }
}

data class BeamSearchState(
    val query: String = "",
    val items: List<SpatialFinItem> = emptyList(),
    val seerrItems: List<SeerrSearchResult> = emptyList(),
    val seerrError: String? = null,
    val isLoading: Boolean = false,
    val error: Throwable? = null,
    val hasSearched: Boolean = false,
)

@HiltViewModel
class BeamSearchViewModel
@Inject
constructor(
    private val repository: JellyfinRepository,
    private val seerrApi: SeerrApi,
) : ViewModel() {
    private val _state = MutableStateFlow(BeamSearchState())
    val state = _state.asStateFlow()

    fun setQuery(query: String) {
        _state.value = _state.value.copy(query = query)
    }

    fun search() {
        val query = state.value.query.trim()
        viewModelScope.launch {
            if (query.isBlank()) {
                _state.emit(BeamSearchState())
                return@launch
            }
            _state.emit(
                _state.value.copy(
                    isLoading = true,
                    error = null,
                    seerrError = null,
                    hasSearched = true,
                )
            )
            try {
                val jellyfinSearch = async { repository.getSearchItems(query) }
                val seerrSearch = async { seerrApi.searchDetailed(query) }
                val items = jellyfinSearch.await()
                val seerrOutcome = seerrSearch.await()
                val seerrItems =
                    seerrOutcome.response?.results?.filter {
                        it.mediaId != null && it.mediaType != "person" && it.mediaType != "collection"
                    } ?: emptyList()
                _state.emit(
                    _state.value.copy(
                        items = items,
                        seerrItems = seerrItems,
                        seerrError = seerrOutcome.errorMessage,
                        isLoading = false,
                        error = null,
                        hasSearched = true,
                    )
                )
            } catch (_: CancellationException) {
            } catch (error: Exception) {
                _state.emit(
                    _state.value.copy(
                        items = emptyList(),
                        seerrItems = emptyList(),
                        seerrError = null,
                        isLoading = false,
                        error = error,
                        hasSearched = true,
                    )
                )
            }
        }
    }

    fun requestSeerrItem(item: SeerrSearchResult, is4k: Boolean) {
        val mediaId = item.mediaId ?: return
        viewModelScope.launch {
            val success =
                runCatching {
                    seerrApi.createRequest(
                        mediaType = item.mediaType,
                        tmdbId = mediaId,
                        is4k = is4k,
                        tvdbId = item.tvdbId,
                    )
                }.getOrDefault(false)
            if (success) {
                _state.update { current ->
                    current.copy(
                        seerrItems = current.seerrItems.map { existing ->
                            if (existing.mediaId == mediaId && existing.mediaType == item.mediaType) {
                                existing.copy(
                                    mediaInfo = (existing.mediaInfo ?: SeerrMediaInfo(status = 2)).copy(status = 2)
                                )
                            } else {
                                existing
                            }
                        }
                    )
                }
            }
        }
    }
}
