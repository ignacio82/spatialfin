package dev.jdtech.jellyfin.film.presentation.home

import dev.jdtech.jellyfin.models.SpatialFinEpisode
import dev.jdtech.jellyfin.models.SpatialFinItem
import dev.jdtech.jellyfin.models.deduplicateMovieVersions
import dev.jdtech.jellyfin.models.movieVersionGroupKey
import java.util.UUID
import kotlinx.collections.immutable.toImmutableList

private val ZERO_UUID = UUID(0L, 0L)

private fun SpatialFinEpisode.effectiveSeriesId(): UUID? =
    seriesId.takeUnless { it == ZERO_UUID }

/**
 * Merges Jellyfin's in-progress `resumeItems` and unwatched `nextUpEpisodes` into one
 * unified "Up Next" feed:
 * - Emits all [resumeItems] first (in server order, deduplicated by item ID).
 * - Appends [nextUpEpisodes] whose `id` is not already in `resumeItems`, whose non-zero
 *   `seriesId` is not already represented by an in-progress [SpatialFinEpisode] in
 *   `resumeItems`, and deduplicating duplicate series within `nextUpEpisodes`.
 */
fun mergeUpNextItems(
    resumeItems: List<SpatialFinItem>,
    nextUpEpisodes: List<SpatialFinEpisode>,
): List<SpatialFinItem> {
    val result = ArrayList<SpatialFinItem>(resumeItems.size + nextUpEpisodes.size)
    val seenIds = LinkedHashSet<UUID>(resumeItems.size + nextUpEpisodes.size)
    val seenSeriesIds = HashSet<UUID>()

    for (item in resumeItems) {
        if (!seenIds.add(item.id)) continue
        result.add(item)
        if (item is SpatialFinEpisode) {
            item.effectiveSeriesId()?.let(seenSeriesIds::add)
        }
    }

    for (episode in nextUpEpisodes) {
        if (episode.id in seenIds) continue
        val seriesId = episode.effectiveSeriesId()
        if (seriesId != null && seriesId in seenSeriesIds) continue
        seenIds.add(episode.id)
        if (seriesId != null) {
            seenSeriesIds.add(seriesId)
        }
        result.add(episode)
    }

    return result
}

/**
 * Applies multi-version movie deduplication and cross-row item deduplication across
 * `upNextSection -> suggestionsSection -> views (Latest) -> offlineLibrarySections`,
 * pruning any rows that become empty.
 */
fun HomeState.deduplicatedForDisplay(): HomeState {
    val seenKeys = LinkedHashSet<String>()

    fun List<SpatialFinItem>.filterUnique(): List<SpatialFinItem> =
        deduplicateMovieVersions().filter { item ->
            val key = item.movieVersionGroupKey() ?: item.id.toString()
            seenKeys.add(key)
        }

    val dedupUpNext =
        upNextSection?.let { section ->
            section.homeSection.items
                .filterUnique()
                .takeIf { it.isNotEmpty() }
                ?.let { items -> section.copy(homeSection = section.homeSection.copy(items = items)) }
        }

    val dedupSuggestions =
        suggestionsSection?.let { section ->
            section.items
                .filterUnique()
                .takeIf { it.isNotEmpty() }
                ?.let { items -> section.copy(items = items) }
        }

    val dedupViews =
        views
            .mapNotNull { viewItem ->
                viewItem.view.items
                    .filterUnique()
                    .takeIf { it.isNotEmpty() }
                    ?.let { items -> viewItem.copy(view = viewItem.view.copy(items = items)) }
            }
            .toImmutableList()

    val dedupOffline =
        offlineLibrarySections
            .mapNotNull { section ->
                section.homeSection.items
                    .filterUnique()
                    .takeIf { it.isNotEmpty() }
                    ?.let { items ->
                        section.copy(homeSection = section.homeSection.copy(items = items))
                    }
            }
            .toImmutableList()

    val prunedPlugins =
        universalPluginSections
            .filter { it.homeSection.items.isNotEmpty() }
            .toImmutableList()

    val prunedMa =
        musicAssistantSections
            .filter { it.homeSection.items.isNotEmpty() }
            .toImmutableList()

    return copy(
        upNextSection = dedupUpNext,
        suggestionsSection = dedupSuggestions,
        views = dedupViews,
        offlineLibrarySections = dedupOffline,
        universalPluginSections = prunedPlugins,
        musicAssistantSections = prunedMa,
    )
}
