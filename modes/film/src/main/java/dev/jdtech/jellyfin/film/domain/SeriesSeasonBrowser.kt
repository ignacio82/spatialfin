package dev.jdtech.jellyfin.film.domain

import androidx.compose.runtime.Immutable
import dev.jdtech.jellyfin.models.SpatialFinEpisode
import dev.jdtech.jellyfin.models.SpatialFinSeason
import dev.jdtech.jellyfin.repository.JellyfinRepository
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toPersistentMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jellyfin.sdk.model.api.ItemFields
import timber.log.Timber

@Immutable
data class SeriesBrowserState(
    val seriesId: UUID? = null,
    val seasons: ImmutableList<SpatialFinSeason> = persistentListOf(),
    val selectedSeasonId: UUID? = null,
    val episodesBySeason: ImmutableMap<UUID, ImmutableList<SpatialFinEpisode>> = persistentMapOf(),
    val isLoadingSeasons: Boolean = false,
    val isLoadingEpisodes: Boolean = false,
    val episodesError: String? = null,
) {
    val activeEpisodes: ImmutableList<SpatialFinEpisode>
        get() = selectedSeasonId?.let { episodesBySeason[it] } ?: persistentListOf()

    val selectedSeason: SpatialFinSeason?
        get() = seasons.firstOrNull { it.id == selectedSeasonId }
}

/**
 * Sorts seasons for inline tabs:
 * 1. Numbered seasons (`indexNumber > 0`) ascending.
 * 2. Unnumbered seasons (`indexNumber == null` or `< 0`) ascending by name.
 * 3. Specials (`indexNumber == 0`) last, ascending by name.
 */
fun List<SpatialFinSeason>.sortedForInlineTabs(): ImmutableList<SpatialFinSeason> =
    distinctBy { it.id }
        .sortedWith(
            compareBy<SpatialFinSeason>(
                { season ->
                    val idx = season.indexNumber
                    when {
                        idx > 0 -> 0
                        idx == 0 -> 2
                        else -> 1
                    }
                },
                { season -> if (season.indexNumber > 0) season.indexNumber else Int.MAX_VALUE },
                { season -> season.name.lowercase() },
            )
        )
        .toImmutableList()

/**
 * ViewModel-scoped headless controller for inline season tabs and per-season episode strips.
 * Shared identically by XR, Beam, and Android TV detail ViewModels.
 */
class SeriesSeasonBrowser(
    private val repository: JellyfinRepository,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(SeriesBrowserState())
    val state: StateFlow<SeriesBrowserState> = _state.asStateFlow()

    private var seriesJob: Job? = null
    private var episodesJob: Job? = null
    private val requestToken = AtomicLong(0L)

    fun loadSeries(
        seriesId: UUID,
        preferredSeasonId: UUID? = null,
        fallbackNextUpSeasonId: UUID? = null,
        forceRefresh: Boolean = false,
    ) {
        val current = _state.value
        if (!forceRefresh && current.seriesId == seriesId && current.seasons.isNotEmpty()) {
            val targetSeasonId =
                resolveSeasonId(
                    seasons = current.seasons,
                    preferredSeasonId = preferredSeasonId ?: current.selectedSeasonId,
                    fallbackNextUpSeasonId = fallbackNextUpSeasonId,
                )
            if (targetSeasonId != null) {
                selectSeason(targetSeasonId, forceRefresh = false)
            }
            return
        }

        seriesJob?.cancel()
        episodesJob?.cancel()
        val seriesToken = requestToken.incrementAndGet()

        val preserveSameSeries = current.seriesId == seriesId && !forceRefresh
        _state.value =
            if (preserveSameSeries) {
                current.copy(isLoadingSeasons = true, episodesError = null)
            } else {
                SeriesBrowserState(
                    seriesId = seriesId,
                    isLoadingSeasons = true,
                )
            }

        seriesJob =
            scope.launch {
                val seasons = loadSeasonsWithOfflineFallback(seriesId)
                if (requestToken.get() != seriesToken) return@launch

                val sortedSeasons = seasons.sortedForInlineTabs()
                val initialSeasonId =
                    resolveSeasonId(
                        seasons = sortedSeasons,
                        preferredSeasonId = preferredSeasonId,
                        fallbackNextUpSeasonId = fallbackNextUpSeasonId,
                    )

                _state.update { existing ->
                    if (existing.seriesId != seriesId) return@update existing
                    existing.copy(
                        seasons = sortedSeasons,
                        selectedSeasonId = initialSeasonId,
                        isLoadingSeasons = false,
                        isLoadingEpisodes = initialSeasonId != null,
                        episodesError = null,
                    )
                }

                if (initialSeasonId != null) {
                    fetchSeasonEpisodes(seriesId = seriesId, seasonId = initialSeasonId)
                }
            }
    }

    fun selectSeason(seasonId: UUID, forceRefresh: Boolean = false) {
        val current = _state.value
        val seriesId = current.seriesId ?: return

        if (
            !forceRefresh &&
                current.selectedSeasonId == seasonId &&
                (current.isLoadingEpisodes || current.episodesBySeason.containsKey(seasonId))
        ) {
            return
        }

        if (!forceRefresh && current.episodesBySeason.containsKey(seasonId)) {
            episodesJob?.cancel()
            requestToken.incrementAndGet()
            _state.update { existing ->
                if (existing.seriesId != seriesId) return@update existing
                existing.copy(
                    selectedSeasonId = seasonId,
                    isLoadingEpisodes = false,
                    episodesError = null,
                )
            }
            return
        }

        episodesJob?.cancel()
        _state.update { existing ->
            if (existing.seriesId != seriesId) return@update existing
            existing.copy(
                selectedSeasonId = seasonId,
                isLoadingEpisodes = true,
                episodesError = null,
            )
        }
        fetchSeasonEpisodes(seriesId = seriesId, seasonId = seasonId)
    }

    fun retryActiveSeason() {
        val activeSeasonId = _state.value.selectedSeasonId ?: return
        selectSeason(seasonId = activeSeasonId, forceRefresh = true)
    }

    /**
     * Clears cached episodes for [seasonId] (or all cached seasons when `null`) and reloads the
     * currently active season if affected.
     */
    fun invalidateSeason(seasonId: UUID? = null) {
        val current = _state.value
        if (current.seriesId == null) return
        val updatedCache =
            if (seasonId == null) {
                persistentMapOf()
            } else {
                current.episodesBySeason.toMutableMap().apply { remove(seasonId) }.toPersistentMap()
            }
        _state.update { it.copy(episodesBySeason = updatedCache) }

        val activeSeasonId = current.selectedSeasonId
        if (activeSeasonId != null && (seasonId == null || seasonId == activeSeasonId)) {
            selectSeason(seasonId = activeSeasonId, forceRefresh = true)
        }
    }

    fun reset() {
        seriesJob?.cancel()
        episodesJob?.cancel()
        requestToken.incrementAndGet()
        _state.value = SeriesBrowserState()
    }

    private fun fetchSeasonEpisodes(seriesId: UUID, seasonId: UUID) {
        val token = requestToken.incrementAndGet()
        episodesJob?.cancel()
        episodesJob =
            scope.launch {
                val result =
                    try {
                        val online =
                            repository.getEpisodes(
                                seriesId = seriesId,
                                seasonId = seasonId,
                                fields = listOf(ItemFields.OVERVIEW),
                                limit = SEASON_EPISODE_LIMIT,
                            )
                        val resolved =
                            online.ifEmpty {
                                runCatching {
                                    repository.getEpisodes(
                                        seriesId = seriesId,
                                        seasonId = seasonId,
                                        offline = true,
                                    )
                                }.getOrDefault(emptyList())
                            }
                        Result.success(resolved.distinctBy { it.id }.toImmutableList())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (onlineError: Exception) {
                        val offline =
                            runCatching {
                                repository.getEpisodes(
                                    seriesId = seriesId,
                                    seasonId = seasonId,
                                    offline = true,
                                )
                            }.getOrDefault(emptyList())
                        if (offline.isNotEmpty()) {
                            Result.success(offline.distinctBy { it.id }.toImmutableList())
                        } else {
                            Timber.tag("SeriesDetail")
                                .w(
                                    onlineError,
                                    "Failed to load episodes for series=%s season=%s",
                                    seriesId,
                                    seasonId,
                                )
                            Result.failure(onlineError)
                        }
                    }

                if (requestToken.get() != token) return@launch

                _state.update { existing ->
                    if (existing.seriesId != seriesId || existing.selectedSeasonId != seasonId) {
                        return@update existing
                    }
                    result.fold(
                        onSuccess = { episodes ->
                            val nextMap =
                                existing.episodesBySeason.toMutableMap().apply {
                                    put(seasonId, episodes)
                                }.toPersistentMap()
                            existing.copy(
                                episodesBySeason = nextMap,
                                isLoadingEpisodes = false,
                                episodesError = null,
                            )
                        },
                        onFailure = { error ->
                            existing.copy(
                                isLoadingEpisodes = false,
                                episodesError = error.localizedMessage ?: "Couldn't load episodes",
                            )
                        },
                    )
                }
            }
    }

    private suspend fun loadSeasonsWithOfflineFallback(seriesId: UUID): List<SpatialFinSeason> {
        val online =
            try {
                repository.getSeasons(seriesId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag("SeriesDetail").w(e, "Failed to load online seasons for series=%s", seriesId)
                emptyList()
            }
        if (online.isNotEmpty()) return online
        return try {
            repository.getSeasons(seriesId, offline = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag("SeriesDetail").w(e, "Failed to load offline seasons for series=%s", seriesId)
            emptyList()
        }
    }

    private fun resolveSeasonId(
        seasons: List<SpatialFinSeason>,
        preferredSeasonId: UUID?,
        fallbackNextUpSeasonId: UUID?,
    ): UUID? {
        if (seasons.isEmpty()) return null
        if (preferredSeasonId != null && seasons.any { it.id == preferredSeasonId }) {
            return preferredSeasonId
        }
        if (fallbackNextUpSeasonId != null && seasons.any { it.id == fallbackNextUpSeasonId }) {
            return fallbackNextUpSeasonId
        }
        return seasons.firstOrNull { it.indexNumber > 0 }?.id ?: seasons.first().id
    }

    companion object {
        const val SEASON_EPISODE_LIMIT = 200
    }
}
