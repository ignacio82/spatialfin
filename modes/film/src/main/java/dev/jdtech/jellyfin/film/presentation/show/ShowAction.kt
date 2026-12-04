package dev.jdtech.jellyfin.film.presentation.show

import dev.jdtech.jellyfin.models.BulkDownloadSettings
import dev.jdtech.jellyfin.models.SpatialFinItem
import java.util.UUID

sealed interface ShowAction {
    data class Play(val startFromBeginning: Boolean = false, val multitask: Boolean = false) : ShowAction

    data class PlayTrailer(val trailer: String) : ShowAction

    data object MarkAsPlayed : ShowAction

    data object UnmarkAsPlayed : ShowAction

    data object MarkAsFavorite : ShowAction

    data object UnmarkAsFavorite : ShowAction

    data object OnBackClick : ShowAction

    data object OnHomeClick : ShowAction

    data class NavigateToItem(val item: SpatialFinItem) : ShowAction

    data class NavigateToEpisode(val episodeId: UUID) : ShowAction

    data class NavigateToPerson(val personId: UUID) : ShowAction

    data class SelectSeason(val seasonId: UUID) : ShowAction

    data object RetrySeasonEpisodes : ShowAction

    data class DownloadActiveSeason(
        val unwatchedOnly: Boolean,
        val settings: BulkDownloadSettings? = null,
    ) : ShowAction

    data object MarkActiveSeasonWatched : ShowAction

    data class ToggleSelectionMode(val enabled: Boolean) : ShowAction

    data class ToggleEpisodeSelection(val episodeId: UUID) : ShowAction

    data class DownloadSelectedEpisodes(
        val settings: BulkDownloadSettings? = null,
    ) : ShowAction

    data object ClearBulkDownloadResult : ShowAction

    /** See MovieAction.ReloadAfterMetadataEdit. */
    data object ReloadAfterMetadataEdit : ShowAction
}
