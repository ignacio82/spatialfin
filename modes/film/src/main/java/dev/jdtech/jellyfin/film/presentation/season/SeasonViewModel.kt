package dev.jdtech.jellyfin.film.presentation.season

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.jdtech.jellyfin.repository.JellyfinRepository
import java.util.UUID
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Compatibility redirect resolver for legacy `SeasonRoute(seasonId)` deep links.
 * Resolves the owning `seriesId` so callers replace the route with `ShowRoute(showId, initialSeasonId)`.
 */
@HiltViewModel
class SeasonViewModel
@Inject
constructor(
    private val repository: JellyfinRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(SeasonState())
    val state = _state.asStateFlow()

    private var resolveJob: Job? = null

    fun resolveShowId(seasonId: UUID) {
        resolveJob?.cancel()
        _state.value = SeasonState(isLoading = true)
        resolveJob =
            viewModelScope.launch {
                try {
                    val season = repository.getSeason(seasonId)
                    _state.value = SeasonState(resolvedShowId = season.seriesId, isLoading = false)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _state.value = SeasonState(isLoading = false, error = e)
                }
            }
    }
}
