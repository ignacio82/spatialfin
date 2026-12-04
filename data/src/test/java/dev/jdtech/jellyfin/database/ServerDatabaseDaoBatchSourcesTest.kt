package dev.jdtech.jellyfin.database

import android.content.Context
import androidx.room.Room
import dev.jdtech.jellyfin.models.SpatialFinEpisodeDto
import dev.jdtech.jellyfin.models.SpatialFinMediaStreamDto
import dev.jdtech.jellyfin.models.SpatialFinSeasonDto
import dev.jdtech.jellyfin.models.SpatialFinShowDto
import dev.jdtech.jellyfin.models.SpatialFinSourceDto
import dev.jdtech.jellyfin.models.SpatialFinSourceType
import dev.jdtech.jellyfin.models.SpatialFinTrickplayInfoDto
import dev.jdtech.jellyfin.models.SpatialFinUserDataDto
import dev.jdtech.jellyfin.models.toSpatialFinEpisodes
import java.util.UUID
import org.jellyfin.sdk.model.api.MediaStreamType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ServerDatabaseDaoBatchSourcesTest {
    private lateinit var db: ServerDatabase
    private lateinit var dao: ServerDatabaseDao

    @Before
    fun setUp() {
        val context: Context = RuntimeEnvironment.getApplication()
        db =
            Room.inMemoryDatabaseBuilder(context, ServerDatabase::class.java)
                .allowMainThreadQueries()
                .build()
        dao = db.getServerDatabaseDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `empty inputs return empty maps without querying SQLite`() {
        val userId = UUID.randomUUID()
        assertTrue(dao.getSourcesGroupedByItemIds(emptyList()).isEmpty())
        assertTrue(dao.getMediaStreamsGroupedBySourceIds(emptyList()).isEmpty())
        assertTrue(dao.getUserDataByItemIdsGrouped(emptyList(), userId).isEmpty())
        assertTrue(dao.getTrickplayInfoGroupedBySourceIds(emptyList()).isEmpty())
    }

    @Test
    fun `chunked batch lookups handle over 1000 ids without hitting SQLite 999 bind limit`() {
        val userId = UUID.randomUUID()
        val itemIds = (1..1200).map { UUID.randomUUID() }
        val firstId = itemIds.first()
        val lastId = itemIds.last()

        dao.insertSource(
            SpatialFinSourceDto(
                id = "src-first",
                itemId = firstId,
                name = "First",
                type = SpatialFinSourceType.LOCAL,
                path = "/tmp/first.mkv",
            )
        )
        dao.insertSource(
            SpatialFinSourceDto(
                id = "src-last",
                itemId = lastId,
                name = "Last",
                type = SpatialFinSourceType.LOCAL,
                path = "/tmp/last.mkv",
            )
        )
        dao.insertUserData(
            SpatialFinUserDataDto(
                userId = userId,
                itemId = lastId,
                played = true,
                favorite = true,
                playbackPositionTicks = 42_000L,
            )
        )

        val groupedSources = dao.getSourcesGroupedByItemIds(itemIds)
        assertEquals(2, groupedSources.size)
        assertEquals("src-first", groupedSources[firstId]?.single()?.id)
        assertEquals("src-last", groupedSources[lastId]?.single()?.id)

        val groupedUserData = dao.getUserDataByItemIdsGrouped(itemIds, userId)
        assertEquals(1, groupedUserData.size)
        assertEquals(42_000L, groupedUserData[lastId]?.playbackPositionTicks)

        val sourceIds = (1..1100).map { "src-$it" } + listOf("src-first", "src-last")
        dao.insertMediaStream(
            SpatialFinMediaStreamDto(
                id = UUID.randomUUID(),
                sourceId = "src-first",
                index = 0,
                title = "English",
                displayTitle = "English",
                language = "eng",
                type = MediaStreamType.AUDIO,
                codec = "aac",
                isExternal = false,
                path = "",
                channelLayout = "stereo",
                videoRangeType = null,
                height = null,
                width = null,
                videoDoViTitle = null,
            )
        )
        dao.insertTrickplayInfo(
            SpatialFinTrickplayInfoDto(
                sourceId = "src-last",
                width = 320,
                height = 180,
                tileWidth = 10,
                tileHeight = 10,
                thumbnailCount = 100,
                interval = 10_000,
                bandwidth = 1000,
            )
        )

        val groupedStreams = dao.getMediaStreamsGroupedBySourceIds(sourceIds)
        assertEquals(1, groupedStreams["src-first"]?.size)
        val groupedTrickplay = dao.getTrickplayInfoGroupedBySourceIds(sourceIds)
        assertEquals(320, groupedTrickplay["src-last"]?.width)
    }

    @Test
    fun `toSpatialFinEpisodes batches sources streams trickplay and userdata for a full season`() {
        val serverId = "srv-batch"
        val userId = UUID.randomUUID()
        val showId = UUID.randomUUID()
        val seasonId = UUID.randomUUID()
        dao.insertServer(
            dev.jdtech.jellyfin.models.Server(
                id = serverId,
                name = "Test",
                currentServerAddressId = null,
                currentUserId = userId,
            )
        )
        dao.upsertShow(
            SpatialFinShowDto(
                id = showId,
                serverId = serverId,
                name = "Show",
                originalTitle = null,
                overview = "",
                runtimeTicks = 0L,
                communityRating = null,
                officialRating = null,
                status = "Ended",
                productionYear = 2024,
                endDate = null,
            )
        )
        dao.upsertSeason(
            SpatialFinSeasonDto(
                id = seasonId,
                seriesId = showId,
                name = "Season 1",
                seriesName = "Show",
                overview = "",
                indexNumber = 1,
            )
        )

        val ep1Id = UUID.randomUUID()
        val ep2Id = UUID.randomUUID()
        listOf(ep1Id to 1, ep2Id to 2).forEach { (epId, idx) ->
            dao.upsertEpisode(
                SpatialFinEpisodeDto(
                    id = epId,
                    serverId = serverId,
                    seasonId = seasonId,
                    seriesId = showId,
                    name = "Episode $idx",
                    seriesName = "Show",
                    overview = "Overview $idx",
                    indexNumber = idx,
                    indexNumberEnd = null,
                    parentIndexNumber = 1,
                    runtimeTicks = 1_000_000L,
                    premiereDate = null,
                    communityRating = null,
                    chapters = null,
                )
            )
            dao.insertSource(
                SpatialFinSourceDto(
                    id = "src-$idx",
                    itemId = epId,
                    name = "Local $idx",
                    type = SpatialFinSourceType.LOCAL,
                    path = "/tmp/ep$idx.mkv",
                )
            )
        }
        dao.insertUserData(
            SpatialFinUserDataDto(
                userId = userId,
                itemId = ep1Id,
                played = true,
                favorite = false,
                playbackPositionTicks = 500L,
            )
        )

        val episodes = dao.getEpisodesBySeasonId(seasonId).toSpatialFinEpisodes(dao, userId)
        assertEquals(2, episodes.size)
        assertTrue(episodes[0].played)
        assertEquals(500L, episodes[0].playbackPositionTicks)
        assertEquals("src-1", episodes[0].sources.single().id)
        assertEquals(false, episodes[1].played)
        assertEquals("src-2", episodes[1].sources.single().id)
    }
}
