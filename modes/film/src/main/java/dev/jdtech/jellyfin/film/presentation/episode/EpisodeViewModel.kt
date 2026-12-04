package dev.jdtech.jellyfin.film.presentation.episode

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.jdtech.jellyfin.film.domain.SeriesSeasonBrowser
import dev.jdtech.jellyfin.film.domain.VideoMetadataParser
import dev.jdtech.jellyfin.models.SpatialFinEpisode
import dev.jdtech.jellyfin.models.SpatialFinItemPerson
import dev.jdtech.jellyfin.repository.JellyfinRealtimeEvent
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import java.util.UUID
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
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
class EpisodeViewModel
@Inject
constructor(
    private val repository: JellyfinRepository,
    val appPreferences: AppPreferences,
    private val videoMetadataParser: VideoMetadataParser,
) : ViewModel() {
    private val _state = MutableStateFlow(EpisodeState())
    val state = _state.asStateFlow()

    private val seriesSeasonBrowser = SeriesSeasonBrowser(repository, viewModelScope)

    private var hasLoadedEpisode = false
    private var loadJob: Job? = null

    lateinit var episodeId: UUID

    init {
        observeSeriesBrowser()
        observeRealtimeEvents()
    }

    fun loadEpisode(episodeId: UUID) {
        hasLoadedEpisode = true
        this.episodeId = episodeId
        loadJob?.cancel()

        val isDifferentEpisode = _state.value.episode?.id != episodeId
        if (isDifferentEpisode) {
            _state.update { current ->
                current.copy(
                    selectedSourceIndex = 0,
                    videoMetadata = null,
                    actors = emptyList(),
                    error = null,
                )
            }
        }

        loadJob =
            viewModelScope.launch {
                try {
                    val episode = repository.getEpisode(episodeId)
                    val selectedIndex =
                        if (isDifferentEpisode) {
                            0
                        } else {
                            _state.value.selectedSourceIndex.coerceIn(
                                0,
                                (episode.sources.size - 1).coerceAtLeast(0),
                            )
                        }
                    val source = episode.sources.getOrNull(selectedIndex) ?: episode.sources.firstOrNull()
                    val videoMetadata = source?.let { videoMetadataParser.parse(it) }
                    val actors = getActors(episode)
                    val displayExtraInfo = appPreferences.getValue(appPreferences.displayExtraInfo)
                    val displayRatings = appPreferences.getValue(appPreferences.displayRatings)
                    _state.update { current ->
                        current.copy(
                            episode = episode,
                            selectedSourceIndex = selectedIndex,
                            videoMetadata = videoMetadata,
                            actors = actors,
                            displayExtraInfo = displayExtraInfo,
                            displayRatings = displayRatings,
                            error = null,
                        )
                    }
                    seriesSeasonBrowser.loadSeries(
                        seriesId = episode.seriesId,
                        preferredSeasonId = episode.seasonId,
                    )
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
                _state.update { current -> current.copy(seriesBrowser = browserState) }
            }
        }
    }

    private fun observeRealtimeEvents() {
        viewModelScope.launch {
            repository.observeRealtimeEvents()
                .debounce(300)
                .collect { event ->
                    if (!hasLoadedEpisode || !::episodeId.isInitialized) return@collect
                    val current = _state.value
                    val affectsSeasonStrip =
                        current.seriesBrowser.activeEpisodes.any { event.affects(it.id) } ||
                            current.seriesBrowser.selectedSeasonId?.let { event.affects(it) } == true
                    if (event.affects(episodeId) || affectsSeasonStrip || event is JellyfinRealtimeEvent.LibraryChanged) {
                        seriesSeasonBrowser.invalidateSeason(current.seriesBrowser.selectedSeasonId)
                        loadEpisode(episodeId)
                    }
                }
        }
    }

    private fun getActors(item: SpatialFinEpisode): List<SpatialFinItemPerson> =
        item.people.filter { it.type == PersonKind.ACTOR }

    fun onAction(action: EpisodeAction) {
        when (action) {
            is EpisodeAction.SelectSeason -> {
                seriesSeasonBrowser.selectSeason(action.seasonId)
            }
            is EpisodeAction.RetrySeasonEpisodes -> {
                seriesSeasonBrowser.retryActiveSeason()
            }
            is EpisodeAction.MarkAsPlayed -> {
                viewModelScope.launch {
                    repository.markAsPlayed(episodeId)
                    seriesSeasonBrowser.invalidateSeason(_state.value.episode?.seasonId)
                    loadEpisode(episodeId)
                }
            }
            is EpisodeAction.UnmarkAsPlayed -> {
                viewModelScope.launch {
                    repository.markAsUnplayed(episodeId)
                    seriesSeasonBrowser.invalidateSeason(_state.value.episode?.seasonId)
                    loadEpisode(episodeId)
                }
            }
            is EpisodeAction.MarkAsFavorite -> {
                viewModelScope.launch {
                    repository.markAsFavorite(episodeId)
                    loadEpisode(episodeId)
                }
            }
            is EpisodeAction.UnmarkAsFavorite -> {
                viewModelScope.launch {
                    repository.unmarkAsFavorite(episodeId)
                    loadEpisode(episodeId)
                }
            }
            is EpisodeAction.ReloadAfterMetadataEdit -> {
                viewModelScope.launch { loadEpisode(episodeId) }
                viewModelScope.launch {
                    kotlinx.coroutines.delay(METADATA_REFRESH_WAIT_MS)
                    loadEpisode(episodeId)
                }
            }
            is EpisodeAction.SelectSource -> {
                val episode = _state.value.episode ?: return
                if (action.index in episode.sources.indices) {
                    viewModelScope.launch {
                        val newSource = episode.sources[action.index]
                        val videoMetadata = videoMetadataParser.parse(newSource)
                        _state.update {
                            it.copy(
                                selectedSourceIndex = action.index,
                                videoMetadata = videoMetadata,
                            )
                        }
                    }
                }
            }
            else -> Unit
        }
    }

    companion object {
        private const val METADATA_REFRESH_WAIT_MS = 15_000L
    }
}
