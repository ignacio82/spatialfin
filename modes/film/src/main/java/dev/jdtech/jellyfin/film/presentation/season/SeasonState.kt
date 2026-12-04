package dev.jdtech.jellyfin.film.presentation.season

import java.util.UUID

data class SeasonState(
    val resolvedShowId: UUID? = null,
    val isLoading: Boolean = true,
    val error: Exception? = null,
)
