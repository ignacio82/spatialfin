package dev.jdtech.jellyfin.downloads

import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DownloadFileAccessTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `isReadableFile returns true for readable file and false for missing or unreadable file`() {
        val missing = File(tempFolder.root, "missing.mkv")
        assertFalse(DownloadFileAccess.isReadableFile(missing))

        val dir = tempFolder.newFolder("subdir")
        assertFalse(DownloadFileAccess.isReadableFile(dir))

        val readable = tempFolder.newFile("readable.mkv").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        assertTrue(DownloadFileAccess.isReadableFile(readable))

        val unreadable = tempFolder.newFile("unreadable.mkv").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            setReadable(false, false)
        }
        try {
            if (!unreadable.canRead()) {
                assertFalse(DownloadFileAccess.isReadableFile(unreadable))
            }
        } finally {
            unreadable.setReadable(true, false)
        }
    }

    @Test
    fun `isWritableOrAvailable returns true for free slot and writable file, false for read-only file`() {
        val freeSlot = File(tempFolder.root, "free.mkv")
        assertTrue(DownloadFileAccess.isWritableOrAvailable(freeSlot))

        val writable = tempFolder.newFile("writable.mkv").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        assertTrue(DownloadFileAccess.isWritableOrAvailable(writable))

        val readOnly = tempFolder.newFile("readonly.mkv").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            setWritable(false, false)
        }
        try {
            if (!readOnly.canWrite()) {
                assertFalse(DownloadFileAccess.isWritableOrAvailable(readOnly))
            }
        } finally {
            readOnly.setWritable(true, false)
        }
    }

    @Test
    fun `resolveAvailableFinalFile preserves mode suffix and avoids blocked final or temp paths`() {
        val itemId = UUID.fromString("4942d087-c54c-4e36-e63f-86877788e21f")
        val preferred = File(
            tempFolder.root,
            "Venom of the Red Lotus_${itemId}_The Legend of Korra - S03E13_original.mkv",
        )
        val second = File(
            tempFolder.root,
            "Venom of the Red Lotus_${itemId}_The Legend of Korra - S03E13_2_original.mkv",
        )
        val blockedPaths = setOf(
            preferred.absolutePath,
            "${second.absolutePath}.download",
        )

        val resolved = DownloadFileAccess.resolveAvailableFinalFile(preferred) { candidate ->
            candidate.absolutePath !in blockedPaths
        }

        assertEquals(
            "Venom of the Red Lotus_${itemId}_The Legend of Korra - S03E13_3_original.mkv",
            resolved.name,
        )
    }

    @Test
    fun `disambiguateFileName preserves transcoded and subtitle suffixes without nesting`() {
        val itemId = UUID.fromString("4942d087-c54c-4e36-e63f-86877788e21f")
        assertEquals(
            "Episode_${itemId}_1080p_2_transcoded.mp4",
            DownloadFileAccess.disambiguateFileName("Episode_${itemId}_1080p_transcoded.mp4", "2"),
        )
        assertEquals(
            "Episode_${itemId}_1080p_3_transcoded.mp4",
            DownloadFileAccess.disambiguateFileName("Episode_${itemId}_1080p_2_transcoded.mp4", "3"),
        )
        assertEquals(
            "Episode_${itemId}_1080p_2_subtitle_abc123.srt",
            DownloadFileAccess.disambiguateFileName("Episode_${itemId}_1080p_subtitle_abc123.srt", "2"),
        )
    }
}
