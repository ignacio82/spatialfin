package dev.jdtech.jellyfin.models

import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.repository.JellyfinRepository
import java.util.UUID
import org.jellyfin.sdk.model.DateTime
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.LocationType
import org.jellyfin.sdk.model.api.PlayAccess

data class SpatialFinEpisode(
    override val id: UUID,
    override val name: String,
    override val originalTitle: String?,
    override val overview: String,
    val indexNumber: Int,
    val indexNumberEnd: Int?,
    val parentIndexNumber: Int,
    override val sources: List<SpatialFinSource>,
    override val played: Boolean,
    override val favorite: Boolean,
    override val canPlay: Boolean,
    override val canDownload: Boolean,
    override val runtimeTicks: Long,
    override val playbackPositionTicks: Long,
    val premiereDate: DateTime?,
    val seriesId: UUID,
    val seriesName: String,
    val seasonId: UUID,
    val seasonName: String?,
    val communityRating: Float?,
    val people: List<SpatialFinItemPerson>,
    override val unplayedItemCount: Int? = null,
    val missing: Boolean = false,
    override val images: SpatialFinImages,
    override val chapters: List<SpatialFinChapter>,
    override val ratings: List<Rating> = emptyList(),
    override val trickplayInfo: Map<String, SpatialFinTrickplayInfo>?,
) : SpatialFinItem, SpatialFinSources

suspend fun BaseItemDto.toSpatialFinEpisode(
    jellyfinRepository: JellyfinRepository,
    database: ServerDatabaseDao? = null,
): SpatialFinEpisode? {
    val localSources =
        database?.getSources(id)?.map { it.toSpatialFinSource(database) }.orEmpty()
    return toSpatialFinEpisode(
        jellyfinRepository = jellyfinRepository,
        preloadedLocalSources = localSources,
    )
}

suspend fun BaseItemDto.toSpatialFinEpisode(
    jellyfinRepository: JellyfinRepository,
    preloadedLocalSources: List<SpatialFinSource>,
): SpatialFinEpisode? {
    val sources = mutableListOf<SpatialFinSource>()
    sources.addAll(mediaSources?.map { it.toSpatialFinSource(jellyfinRepository, id) } ?: emptyList())
    sources.addAll(preloadedLocalSources)
    return try {
        SpatialFinEpisode(
            id = id,
            name = name.orEmpty(),
            originalTitle = originalTitle,
            overview = overview.orEmpty(),
            indexNumber = indexNumber ?: 0,
            indexNumberEnd = indexNumberEnd,
            parentIndexNumber = parentIndexNumber ?: 0,
            sources = sources,
            played = userData?.played == true,
            favorite = userData?.isFavorite == true,
            canPlay = playAccess != PlayAccess.NONE,
            canDownload = canDownload == true,
            runtimeTicks = runTimeTicks ?: 0,
            playbackPositionTicks = userData?.playbackPositionTicks ?: 0L,
            premiereDate = premiereDate,
            seriesId = seriesId!!,
            seriesName = seriesName.orEmpty(),
            seasonId = seasonId!!,
            seasonName = seasonName,
            communityRating = communityRating,
            people = people?.map { it.toSpatialFinPerson(jellyfinRepository) } ?: emptyList(),
            missing = locationType == LocationType.VIRTUAL,
            images = toSpatialFinImages(jellyfinRepository),
            chapters = toSpatialFinChapters(jellyfinRepository, id),
            ratings = toSpatialFinRatings(),
            trickplayInfo = trickplay?.toSpatialFinTrickplayInfoMap(),
        )
    } catch (_: NullPointerException) {
        null
    }
}

fun SpatialFinEpisodeDto.toSpatialFinEpisode(
    database: ServerDatabaseDao,
    userId: UUID?,
): SpatialFinEpisode {
    val userData = userId?.let { database.getUserDataOrCreateNew(id, it) }
    val sources = database.getSources(id).map { it.toSpatialFinSource(database) }
    val trickplayInfos = mutableMapOf<String, SpatialFinTrickplayInfo>()
    for (source in sources) {
        database.getTrickplayInfo(source.id)?.toSpatialFinTrickplayInfo()?.let {
            trickplayInfos[source.id] = it
        }
    }
    return toSpatialFinEpisode(
        userData = userData,
        sources = sources,
        trickplayInfos = trickplayInfos,
    )
}

fun List<SpatialFinEpisodeDto>.toSpatialFinEpisodes(
    database: ServerDatabaseDao,
    userId: UUID?,
): List<SpatialFinEpisode> {
    if (isEmpty()) return emptyList()
    val itemIds = map { it.id }
    val sourcesByItemId = database.getSourcesGroupedByItemIds(itemIds)
    val allSourceIds = sourcesByItemId.values.flatten().map { it.id }
    val streamsBySourceId = database.getMediaStreamsGroupedBySourceIds(allSourceIds)
    val trickplayBySourceId = database.getTrickplayInfoGroupedBySourceIds(allSourceIds)
    val userDataByItemId =
        if (userId != null) database.getUserDataByItemIdsGrouped(itemIds, userId) else emptyMap()

    return map { dto ->
        val itemSources =
            sourcesByItemId[dto.id].orEmpty().map { sourceDto ->
                sourceDto.toSpatialFinSource(streamsBySourceId[sourceDto.id].orEmpty())
            }
        val trickplayInfos = buildMap {
            for (source in itemSources) {
                trickplayBySourceId[source.id]?.toSpatialFinTrickplayInfo()?.let { info ->
                    put(source.id, info)
                }
            }
        }
        dto.toSpatialFinEpisode(
            userData = userDataByItemId[dto.id],
            sources = itemSources,
            trickplayInfos = trickplayInfos,
        )
    }
}

private fun SpatialFinEpisodeDto.toSpatialFinEpisode(
    userData: SpatialFinUserDataDto?,
    sources: List<SpatialFinSource>,
    trickplayInfos: Map<String, SpatialFinTrickplayInfo>,
): SpatialFinEpisode {
    return SpatialFinEpisode(
        id = id,
        name = name,
        originalTitle = "",
        overview = overview,
        indexNumber = indexNumber,
        indexNumberEnd = indexNumberEnd,
        parentIndexNumber = parentIndexNumber,
        sources = sources,
        played = userData?.played ?: false,
        favorite = userData?.favorite ?: false,
        canPlay = true,
        canDownload = false,
        runtimeTicks = runtimeTicks,
        playbackPositionTicks = userData?.playbackPositionTicks ?: 0L,
        premiereDate = premiereDate,
        seriesId = seriesId,
        seriesName = seriesName,
        seasonId = seasonId,
        seasonName = null,
        communityRating = communityRating,
        people = emptyList(),
        images = toLocalSpatialFinImages(itemId = id),
        chapters = chapters ?: emptyList(),
        trickplayInfo = trickplayInfos,
    )
}
