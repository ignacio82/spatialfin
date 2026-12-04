package dev.jdtech.jellyfin.film.presentation.show

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.jdtech.jellyfin.core.presentation.downloader.BulkDownloadState
import dev.jdtech.jellyfin.film.domain.SeriesSeasonBrowser
import dev.jdtech.jellyfin.film.domain.loadDetailRelatedRows
import dev.jdtech.jellyfin.models.BulkDownloadSettings
import dev.jdtech.jellyfin.models.DownloadMode
import dev.jdtech.jellyfin.models.SpatialFinEpisode
import dev.jdtech.jellyfin.models.SpatialFinItemPerson
import dev.jdtech.jellyfin.models.SpatialFinShow
import dev.jdtech.jellyfin.models.isDownloaded
import dev.jdtech.jellyfin.repository.JellyfinRealtimeEvent
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.utils.BulkDownloadResult
import dev.jdtech.jellyfin.utils.Downloader
import java.util.UUID
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toPersistentSet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.model.api.PersonKind

@HiltViewModel
class ShowViewModel
@Inject
constructor(
    private val repository: JellyfinRepository,
    private val appPreferences: AppPreferences,
    private val downloader: Downloader,
) : ViewModel() {
    private val _state = MutableStateFlow(ShowState())
    val state = _state.asStateFlow()

    private val seriesSeasonBrowser = SeriesSeasonBrowser(repository, viewModelScope)

    private var hasLoadedShow = false
    private var loadJob: Job? = null
    private var relatedJob: Job? = null
    private var requestedInitialSeasonId: UUID? = null

    lateinit var showId: UUID

    init {
        observeSeriesBrowser()
        observeRealtimeEvents()
    }

    fun loadShow(showId: UUID, initialSeasonId: UUID? = null) {
        val isNewShow = !::showId.isInitialized || this.showId != showId
        hasLoadedShow = true
        this.showId = showId
        if (initialSeasonId != null) {
            this.requestedInitialSeasonId = initialSeasonId
        } else if (isNewShow) {
            this.requestedInitialSeasonId = null
        }

        loadJob?.cancel()
        if (isNewShow) {
            relatedJob?.cancel()
            seriesSeasonBrowser.reset()
            _state.value = ShowState(displayRatings = appPreferences.getValue(appPreferences.displayRatings))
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
                        runCatching { getNextUp(showId) }.getOrNull()
                            ?: downloadedEpisodes.firstOrNull { !it.played }
                            ?: downloadedEpisodes.firstOrNull()
                    val actors = getActors(show)
                    val director = getDirector(show)
                    val writers = getWriters(show)
                    val displayRatings = appPreferences.getValue(appPreferences.displayRatings)
                    _state.update { current ->
                        current.copy(
                            show = show,
                            nextUp = nextUp,
                            downloadedEpisodes = downloadedEpisodes,
                            actors = actors,
                            director = director,
                            writers = writers,
                            displayRatings = displayRatings,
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
                } catch (e: Exception) {
                    _state.update { it.copy(error = e) }
                }
            }
    }

    private fun observeSeriesBrowser() {
        viewModelScope.launch {
            seriesSeasonBrowser.state.collect { browserState ->
                _state.update { current ->
                    current.copy(
                        seriesBrowser = browserState,
                        seasons = browserState.seasons,
                    )
                }
            }
        }
    }

    /** Off the critical path: the hero renders first, the rows fill in after. */
    private fun loadRelated(show: SpatialFinShow) {
        relatedJob?.cancel()
        relatedJob =
            viewModelScope.launch {
                val related = repository.loadDetailRelatedRows(show)
                _state.update { if (it.show?.id == show.id) it.copy(related = related) else it }
            }
    }

    private fun observeRealtimeEvents() {
        viewModelScope.launch {
            repository.observeRealtimeEvents()
                .debounce(300)
                .collect { event ->
                    if (!hasLoadedShow || !::showId.isInitialized) return@collect
                    val current = _state.value
                    val relatedIds =
                        buildSet {
                            add(showId)
                            current.nextUp?.id?.let(::add)
                            current.seasons.forEach { season -> add(season.id) }
                            current.seriesBrowser.activeEpisodes.forEach { ep -> add(ep.id) }
                        }
                    if (event.itemIds.any(relatedIds::contains) || event is JellyfinRealtimeEvent.LibraryChanged) {
                        seriesSeasonBrowser.invalidateSeason(null)
                        loadShow(showId, initialSeasonId = current.seriesBrowser.selectedSeasonId)
                    }
                }
        }
    }

    private suspend fun getNextUp(showId: UUID): SpatialFinEpisode? {
        val nextUpItems = repository.getNextUp(showId)
        return nextUpItems.getOrNull(0)
    }

    private fun getActors(item: SpatialFinShow): List<SpatialFinItemPerson> =
        item.people.filter { it.type == PersonKind.ACTOR }

    private fun getDirector(item: SpatialFinShow): SpatialFinItemPerson? =
        item.people.firstOrNull { it.type == PersonKind.DIRECTOR }

    private fun getWriters(item: SpatialFinShow): List<SpatialFinItemPerson> =
        item.people.filter { it.type == PersonKind.WRITER }

    fun onAction(action: ShowAction) {
        when (action) {
            is ShowAction.SelectSeason -> {
                requestedInitialSeasonId = action.seasonId
                _state.update {
                    it.copy(
                        selectionMode = false,
                        selectedEpisodeIds = persistentSetOf(),
                    )
                }
                seriesSeasonBrowser.selectSeason(action.seasonId)
            }
            is ShowAction.RetrySeasonEpisodes -> {
                seriesSeasonBrowser.retryActiveSeason()
            }
            is ShowAction.ToggleSelectionMode -> {
                _state.update {
                    it.copy(
                        selectionMode = action.enabled,
                        selectedEpisodeIds = if (action.enabled) it.selectedEpisodeIds else persistentSetOf(),
                    )
                }
            }
            is ShowAction.ToggleEpisodeSelection -> {
                _state.update { current ->
                    val next =
                        if (action.episodeId in current.selectedEpisodeIds) {
                            current.selectedEpisodeIds.toMutableSet().apply { remove(action.episodeId) }.toPersistentSet()
                        } else {
                            current.selectedEpisodeIds.toMutableSet().apply { add(action.episodeId) }.toPersistentSet()
                        }
                    current.copy(selectedEpisodeIds = next)
                }
            }
            is ShowAction.DownloadActiveSeason -> {
                val activeEpisodes = _state.value.seriesBrowser.activeEpisodes
                val candidates =
                    activeEpisodes.filter { ep ->
                        !ep.isDownloaded() && (!action.unwatchedOnly || !ep.played)
                    }
                queueBulkDownload(candidates, action.settings)
            }
            is ShowAction.DownloadSelectedEpisodes -> {
                val selectedIds = _state.value.selectedEpisodeIds
                val candidates =
                    _state.value.seriesBrowser.activeEpisodes.filter { ep ->
                        ep.id in selectedIds && !ep.isDownloaded()
                    }
                _state.update { it.copy(selectionMode = false, selectedEpisodeIds = persistentSetOf()) }
                queueBulkDownload(candidates, action.settings)
            }
            is ShowAction.ClearBulkDownloadResult -> {
                _state.update { it.copy(bulkDownload = it.bulkDownload.copy(result = null)) }
            }
            is ShowAction.MarkActiveSeasonWatched -> {
                val seasonId = _state.value.seriesBrowser.selectedSeasonId ?: return
                viewModelScope.launch {
                    runCatching { repository.markAsPlayed(seasonId) }
                    seriesSeasonBrowser.invalidateSeason(seasonId)
                    if (::showId.isInitialized) {
                        loadShow(showId, initialSeasonId = seasonId)
                    }
                }
            }
            is ShowAction.MarkAsPlayed -> {
                viewModelScope.launch {
                    repository.markAsPlayed(showId)
                    seriesSeasonBrowser.invalidateSeason(null)
                    loadShow(showId, initialSeasonId = _state.value.seriesBrowser.selectedSeasonId)
                }
            }
            is ShowAction.UnmarkAsPlayed -> {
                viewModelScope.launch {
                    repository.markAsUnplayed(showId)
                    seriesSeasonBrowser.invalidateSeason(null)
                    loadShow(showId, initialSeasonId = _state.value.seriesBrowser.selectedSeasonId)
                }
            }
            is ShowAction.MarkAsFavorite -> {
                viewModelScope.launch {
                    repository.markAsFavorite(showId)
                    loadShow(showId, initialSeasonId = _state.value.seriesBrowser.selectedSeasonId)
                }
            }
            is ShowAction.UnmarkAsFavorite -> {
                viewModelScope.launch {
                    repository.unmarkAsFavorite(showId)
                    loadShow(showId, initialSeasonId = _state.value.seriesBrowser.selectedSeasonId)
                }
            }
            is ShowAction.ReloadAfterMetadataEdit -> {
                val seasonId = _state.value.seriesBrowser.selectedSeasonId
                viewModelScope.launch { loadShow(showId, initialSeasonId = seasonId) }
                viewModelScope.launch {
                    kotlinx.coroutines.delay(METADATA_REFRESH_WAIT_MS)
                    loadShow(showId, initialSeasonId = _state.value.seriesBrowser.selectedSeasonId)
                }
            }
            else -> Unit
        }
    }

    private fun queueBulkDownload(
        episodes: List<SpatialFinEpisode>,
        customSettings: BulkDownloadSettings?,
    ) {
        if (episodes.isEmpty()) return
        viewModelScope.launch {
            _state.update { it.copy(bulkDownload = BulkDownloadState(isQueuing = true)) }
            val settings = customSettings ?: defaultBulkDownloadSettings()
            val result =
                runCatching { downloader.downloadItems(episodes, settings) }
                    .getOrElse { BulkDownloadResult(queued = 0, skipped = 0, failed = episodes.size) }
            _state.update {
                it.copy(bulkDownload = BulkDownloadState(isQueuing = false, result = result))
            }
            seriesSeasonBrowser.invalidateSeason(_state.value.seriesBrowser.selectedSeasonId)
        }
    }

    private fun defaultBulkDownloadSettings(): BulkDownloadSettings {
        val preferTranscode = appPreferences.getValue(appPreferences.downloadPreferTranscoded)
        val mode = if (preferTranscode) DownloadMode.TRANSCODED else DownloadMode.ORIGINAL
        val bitrate =
            if (mode == DownloadMode.TRANSCODED) {
                appPreferences.getValue(appPreferences.downloadTranscodeBitrate)
            } else {
                null
            }
        return BulkDownloadSettings(mode = mode, videoBitrate = bitrate)
    }

    companion object {
        private const val METADATA_REFRESH_WAIT_MS = 15_000L
    }
}
