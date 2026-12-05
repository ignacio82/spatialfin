package dev.spatialfin.tv

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.jdtech.jellyfin.film.domain.DetailRelatedRows
import dev.jdtech.jellyfin.film.domain.SeriesBrowserState
import dev.jdtech.jellyfin.film.domain.SeriesSeasonBrowser
import dev.jdtech.jellyfin.film.domain.loadDetailRelatedRows
import dev.jdtech.jellyfin.models.CollectionType
import dev.jdtech.jellyfin.models.SpatialFinEpisode
import dev.jdtech.jellyfin.models.SpatialFinItem
import dev.jdtech.jellyfin.models.SpatialFinMovie
import dev.jdtech.jellyfin.models.SpatialFinSeason
import dev.jdtech.jellyfin.models.SpatialFinShow
import dev.jdtech.jellyfin.models.browsableItemKinds
import dev.jdtech.jellyfin.models.movieVersionGroupKey
import dev.jdtech.jellyfin.models.versionOptionsFrom
import dev.jdtech.jellyfin.repository.JellyfinRealtimeEvent
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import java.util.UUID
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class TvItemDetailState(
    val item: SpatialFinItem? = null,
    val availableVersions: List<SpatialFinMovie> = emptyList(),
    val people: List<dev.jdtech.jellyfin.models.SpatialFinItemPerson> = emptyList(),
    val related: DetailRelatedRows = DetailRelatedRows(),
    val seriesBrowser: SeriesBrowserState = SeriesBrowserState(),
    val isLoading: Boolean = false,
    val error: Throwable? = null,
)

@HiltViewModel
class TvItemDetailViewModel
@Inject
constructor(
    private val repository: JellyfinRepository,
    /** Read by the detail screen's track chips; see LanguagePreferences. */
    val appPreferences: AppPreferences,
) : ViewModel() {
    private val _state = MutableStateFlow(TvItemDetailState())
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
            _state.value =
                TvItemDetailState(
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
                    val people =
                        when (item) {
                            is SpatialFinMovie -> item.people
                            is SpatialFinEpisode -> {
                                if (item.people.isNotEmpty()) item.people
                                else runCatching { repository.getShow(item.seriesId).people }.getOrDefault(emptyList())
                            }
                            is SpatialFinShow -> item.people
                            else -> emptyList()
                        }
                    if (item !is SpatialFinEpisode) {
                        seriesSeasonBrowser.reset()
                    }
                    _state.update { existing ->
                        existing.copy(
                            item = item,
                            availableVersions = versions,
                            people = people,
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

    /** Off the critical path: the hero renders (and takes focus) first. */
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

    private val _deletedChannel = kotlinx.coroutines.channels.Channel<Boolean>(kotlinx.coroutines.channels.Channel.BUFFERED)
    val deletedEvents = _deletedChannel.receiveAsFlow()

    fun deleteItem() {
        val current = _state.value.item ?: return
        viewModelScope.launch {
            val deleted = runCatching { repository.deleteItem(current.id) }.getOrElse { false }
            _deletedChannel.send(deleted)
        }
    }

    fun serverBaseUrl(): String = repository.getBaseUrl()

    private suspend fun loadAvailableVersions(movie: SpatialFinMovie): List<SpatialFinMovie> {
        val targetGroupKey = movie.movieVersionGroupKey() ?: return listOf(movie)
        return runCatching {
            val candidates =
                repository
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

data class TvShowState(
    val show: SpatialFinShow? = null,
    val seasons: List<SpatialFinSeason> = emptyList(),
    val people: List<dev.jdtech.jellyfin.models.SpatialFinItemPerson> = emptyList(),
    val nextUp: SpatialFinEpisode? = null,
    val seriesBrowser: SeriesBrowserState = SeriesBrowserState(),
    val isLoading: Boolean = false,
    val error: Throwable? = null,
    val selectedSeasonId: UUID? = null,
    val episodes: List<SpatialFinEpisode> = emptyList(),
    val episodesLoading: Boolean = false,
    val episodesError: String? = null,
    val related: DetailRelatedRows = DetailRelatedRows(),
)

@HiltViewModel
class TvShowViewModel
@Inject
constructor(
    private val repository: JellyfinRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(TvShowState())
    val state = _state.asStateFlow()

    private val seriesSeasonBrowser = SeriesSeasonBrowser(repository, viewModelScope)

    private var loadJob: Job? = null
    private var relatedJob: Job? = null
    private var activeShowId: UUID? = null
    private var requestedInitialSeasonId: UUID? = null

    init {
        viewModelScope.launch {
            seriesSeasonBrowser.state.collect { browserState ->
                _state.update { current ->
                    current.copy(
                        seriesBrowser = browserState,
                        seasons = browserState.seasons,
                        selectedSeasonId = browserState.selectedSeasonId,
                        episodes = browserState.activeEpisodes,
                        episodesLoading = browserState.isLoadingSeasons || browserState.isLoadingEpisodes,
                        episodesError = browserState.episodesError,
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
            _state.value = TvShowState(isLoading = true)
        } else {
            _state.update { it.copy(isLoading = true, error = null) }
        }

        loadJob =
            viewModelScope.launch {
                try {
                    val show = repository.getShow(showId)
                    val nextUp = runCatching { repository.getNextUp(showId).firstOrNull() }.getOrNull()
                    _state.update { existing ->
                        existing.copy(
                            show = show,
                            people = show.people,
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

    private fun loadRelated(show: SpatialFinShow) {
        relatedJob?.cancel()
        relatedJob =
            viewModelScope.launch {
                val related = repository.loadDetailRelatedRows(show)
                _state.update { if (it.show?.id == show.id) it.copy(related = related) else it }
            }
    }

    fun selectSeason(seasonId: UUID) {
        requestedInitialSeasonId = seasonId
        seriesSeasonBrowser.selectSeason(seasonId)
    }

    fun retryActiveSeason() {
        seriesSeasonBrowser.retryActiveSeason()
    }

    fun toggleFavorite() {
        val current = _state.value.show ?: return
        viewModelScope.launch {
            runCatching {
                if (current.favorite) repository.unmarkAsFavorite(current.id)
                else repository.markAsFavorite(current.id)
            }
            load(current.id, initialSeasonId = _state.value.selectedSeasonId)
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
            load(current.id, initialSeasonId = _state.value.selectedSeasonId)
        }
    }

    fun markActiveSeasonWatched() {
        val showId = _state.value.show?.id ?: return
        val seasonId = _state.value.selectedSeasonId ?: return
        viewModelScope.launch {
            runCatching { repository.markAsPlayed(seasonId) }
            seriesSeasonBrowser.invalidateSeason(seasonId)
            load(showId, initialSeasonId = seasonId)
        }
    }

    fun refreshMetadata() {
        val current = _state.value.show ?: return
        val seasonId = _state.value.selectedSeasonId
        viewModelScope.launch {
            runCatching { repository.refreshItemMetadata(current.id) }
            kotlinx.coroutines.delay(3_000L)
            load(current.id, initialSeasonId = seasonId)
        }
    }
}

data class TvSeasonRedirectState(
    val resolvedShowId: UUID? = null,
    val isLoading: Boolean = true,
    val error: Throwable? = null,
)

@HiltViewModel
class TvSeasonViewModel
@Inject
constructor(
    private val repository: JellyfinRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(TvSeasonRedirectState())
    val state = _state.asStateFlow()
    private var resolveJob: Job? = null

    fun resolveShowId(seasonId: UUID) {
        resolveJob?.cancel()
        _state.value = TvSeasonRedirectState(isLoading = true)
        resolveJob =
            viewModelScope.launch {
                try {
                    val season = repository.getSeason(seasonId)
                    _state.value = TvSeasonRedirectState(resolvedShowId = season.seriesId, isLoading = false)
                } catch (e: CancellationException) {
                    throw e
                } catch (error: Exception) {
                    _state.value = TvSeasonRedirectState(isLoading = false, error = error)
                }
            }
    }
}

data class TvSearchState(
    val query: String = "",
    val items: List<SpatialFinItem> = emptyList(),
    val isLoading: Boolean = false,
    val error: Throwable? = null,
    val hasSearched: Boolean = false,
)

@HiltViewModel
class TvSearchViewModel
@Inject
constructor(
    private val repository: JellyfinRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(TvSearchState())
    val state = _state.asStateFlow()

    fun setQuery(query: String) {
        _state.value = _state.value.copy(query = query)
    }

    fun search() {
        val query = state.value.query.trim()
        viewModelScope.launch {
            if (query.isBlank()) {
                _state.emit(TvSearchState())
                return@launch
            }
            _state.emit(
                _state.value.copy(
                    isLoading = true,
                    error = null,
                    hasSearched = true,
                )
            )
            runCatching { repository.getSearchItems(query) }
                .onSuccess { items ->
                    _state.emit(
                        _state.value.copy(
                            items = items,
                            isLoading = false,
                            error = null,
                            hasSearched = true,
                        )
                    )
                }
                .onFailure { error ->
                    _state.emit(
                        _state.value.copy(
                            items = emptyList(),
                            isLoading = false,
                            error = error,
                            hasSearched = true,
                        )
                    )
                }
        }
    }
}

data class TvLibraryState(
    val title: String = "",
    val items: List<SpatialFinItem> = emptyList(),
    val isLoading: Boolean = false,
    val error: Throwable? = null,
)

@HiltViewModel
class TvLibraryViewModel
@Inject
constructor(
    private val repository: JellyfinRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(TvLibraryState())
    val state = _state.asStateFlow()

    fun load(parentId: UUID, title: String, type: CollectionType) {
        viewModelScope.launch {
            _state.emit(TvLibraryState(title = title, isLoading = true))
            runCatching {
                    repository.getItems(
                        parentId = parentId,
                        includeTypes = type.browsableItemKinds(foldersFirst = true),
                        recursive = false,
                        limit = PAGE_LIMIT,
                    )
                }
                .onSuccess { items -> _state.emit(TvLibraryState(title = title, items = items)) }
                .onFailure { error -> _state.emit(TvLibraryState(title = title, error = error)) }
        }
    }

    private companion object {
        const val PAGE_LIMIT = 200
    }
}
