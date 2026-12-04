package dev.jdtech.jellyfin.film.presentation.episode

import dev.jdtech.jellyfin.film.domain.DetailRelatedRows
import dev.jdtech.jellyfin.film.domain.SeriesBrowserState
import dev.jdtech.jellyfin.models.SpatialFinEpisode
import dev.jdtech.jellyfin.models.SpatialFinItemPerson
import dev.jdtech.jellyfin.models.VideoMetadata

data class EpisodeState(
    val episode: SpatialFinEpisode? = null,
    val selectedSourceIndex: Int = 0,
    val videoMetadata: VideoMetadata? = null,
    val actors: List<SpatialFinItemPerson> = emptyList(),
    val related: DetailRelatedRows = DetailRelatedRows(),
    val seriesBrowser: SeriesBrowserState = SeriesBrowserState(),
    val displayExtraInfo: Boolean = false,
    val displayRatings: Boolean = true,
    val error: Exception? = null,
)
