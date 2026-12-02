package dev.jdtech.jellyfin.player.local.domain

import dev.jdtech.jellyfin.models.SpatialFinSource
import dev.jdtech.jellyfin.models.SpatialFinSourceType
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlaylistLocalSourceFallbackTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `filterPlayableMediaSources drops unreadable and in-progress local files while keeping remote`() {
        val readableFile = tempFolder.newFile("readable.mkv").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val unreadablePath = File(tempFolder.root, "foreign_owned.mkv").absolutePath
        val inProgressPath = File(tempFolder.root, "active.mkv.download").absolutePath

        val remote = source("id-1", SpatialFinSourceType.REMOTE, "http://192.168.1.90:8096/Videos/1/stream")
        val unreadableLocal = source("id-1", SpatialFinSourceType.LOCAL, unreadablePath)
        val inProgressLocal = source("id-2", SpatialFinSourceType.LOCAL, inProgressPath)
        val readableLocal = source("id-3", SpatialFinSourceType.LOCAL, readableFile.absolutePath)
        val contentUriLocal = source("id-4", SpatialFinSourceType.LOCAL, "content://media/external/video/media/42")

        val filtered = PlaylistManager.filterPlayableMediaSources(
            sources = listOf(remote, unreadableLocal, inProgressLocal, readableLocal, contentUriLocal),
            isReadableFile = { it.absolutePath == readableFile.absolutePath },
        )

        assertEquals(listOf(remote, readableLocal, contentUriLocal), filtered)
    }

    @Test
    fun `isReadableLocalMediaPath handles file URIs, content URIs, and temp files`() {
        val file = tempFolder.newFile("episode.mkv").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        assertTrue(PlaylistManager.isReadableLocalMediaPath(file.absolutePath))
        assertTrue(PlaylistManager.isReadableLocalMediaPath(file.toURI().toString()))
        assertTrue(PlaylistManager.isReadableLocalMediaPath("content://media/external/video/media/9"))
        assertFalse(PlaylistManager.isReadableLocalMediaPath("${file.absolutePath}.download"))
        assertFalse(PlaylistManager.isReadableLocalMediaPath(File(tempFolder.root, "missing.mkv").absolutePath))
    }

    private fun source(id: String, type: SpatialFinSourceType, path: String) =
        SpatialFinSource(
            id = id,
            name = "1080p",
            type = type,
            path = path,
            size = 1024L,
            mediaStreams = emptyList(),
        )
}
