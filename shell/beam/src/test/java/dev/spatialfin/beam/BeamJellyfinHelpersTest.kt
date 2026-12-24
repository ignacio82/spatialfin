package dev.spatialfin.beam

import dev.jdtech.jellyfin.models.SpatialFinImages
import dev.jdtech.jellyfin.models.SpatialFinMovie
import java.time.LocalDateTime
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Test

class BeamJellyfinHelpersTest {

    private fun testMovie(
        name: String = "Dune: Part Two",
        originalTitle: String? = "Dune: Part Two",
        productionYear: Int? = 2024,
        premiereDate: LocalDateTime? = null,
        runtimeTicks: Long = 0L,
        playbackPositionTicks: Long = 0L,
        played: Boolean = false,
    ): SpatialFinMovie =
        SpatialFinMovie(
            id = UUID.randomUUID(),
            name = name,
            originalTitle = originalTitle,
            overview = "",
            sources = emptyList(),
            played = played,
            favorite = false,
            canPlay = true,
            canDownload = false,
            runtimeTicks = runtimeTicks,
            playbackPositionTicks = playbackPositionTicks,
            premiereDate = premiereDate,
            people = emptyList(),
            genres = emptyList(),
            communityRating = null,
            officialRating = null,
            status = "Ended",
            productionYear = productionYear,
            endDate = null,
            trailer = null,
            images = SpatialFinImages(),
            chapters = emptyList(),
            trickplayInfo = null,
        )

    @Test
    fun `movie subtitle shows production year instead of Movie`() {
        val movie = testMovie(productionYear = 2024)
        assertEquals("2024", buildServerItemSubtitle(movie))
    }

    @Test
    fun `movie subtitle falls back to premiereDate year when productionYear is null`() {
        val movie =
            testMovie(
                productionYear = null,
                premiereDate = LocalDateTime.of(1999, 3, 31, 0, 0),
            )
        assertEquals("1999", buildServerItemSubtitle(movie))
    }

    @Test
    fun `movie subtitle omits redundant Movie label when year is unavailable`() {
        val movie = testMovie(productionYear = null, premiereDate = null)
        assertEquals("", buildServerItemSubtitle(movie))
    }

    @Test
    fun `movie subtitle ignores non-positive productionYear`() {
        val movie = testMovie(productionYear = 0, premiereDate = null)
        assertEquals("", buildServerItemSubtitle(movie))
    }

    @Test
    fun `movie subtitle preserves progress alongside year`() {
        val movie =
            testMovie(
                productionYear = 2024,
                runtimeTicks = 100L * 60L * 10_000_000L,
                playbackPositionTicks = 50L * 60L * 10_000_000L,
            )
        assertEquals("2024 • 50% watched • 50m left", buildServerItemSubtitle(movie))
    }
}
