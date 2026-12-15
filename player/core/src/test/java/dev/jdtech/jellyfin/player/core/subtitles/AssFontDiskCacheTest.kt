package dev.jdtech.jellyfin.player.core.subtitles

import java.io.File
import kotlin.io.path.createTempDirectory
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AssFontDiskCacheTest {

    private lateinit var tempRoot: File

    @Before
    fun setUp() {
        tempRoot = createTempDirectory("ass-font-cache-test").toFile()
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    private fun fakeTtf(size: Int, tag: Byte): ByteArray {
        val bytes = ByteArray(size) { tag }
        bytes[0] = 0x00
        bytes[1] = 0x01
        bytes[2] = 0x00
        bytes[3] = 0x00
        return bytes
    }

    @Test
    fun `put and get roundtrip valid fonts and reject invalid magic`() {
        var now = 1_000_000L
        val cache = AssFontDiskCache(tempRoot, maxBytes = 10_000L, clockMs = { now })
        val key = cache.cacheKey("server-1", "source-1", 0)
        val valid = fakeTtf(128, 0x2A)

        assertTrue(cache.put(key, valid))
        val loaded = cache.get(key)
        assertNotNull(loaded)
        assertArrayEquals(valid, loaded)

        val badKey = cache.cacheKey("server-1", "source-1", 1)
        assertFalse(cache.put(badKey, "<html>not a font</html>".toByteArray()))
        assertNull(cache.get(badKey))
    }

    @Test
    fun `LRU eviction deletes oldest lastModified entries first and sweeps stale tmp files`() {
        var now = 1_000_000L
        val cache = AssFontDiskCache(tempRoot, maxBytes = 250L, clockMs = { now })

        val k1 = cache.cacheKey("s", "m", 1)
        val k2 = cache.cacheKey("s", "m", 2)
        val k3 = cache.cacheKey("s", "m", 3)

        assertTrue(cache.put(k1, fakeTtf(100, 1)))
        now += 10_000L
        assertTrue(cache.put(k2, fakeTtf(100, 2)))
        now += 10_000L
        // Touch k1 so k2 becomes the oldest entry!
        assertNotNull(cache.get(k1))

        // Plant a stale .tmp file (> 5 min old) and a fresh .tmp file (< 5 min old)
        val dir = File(tempRoot, AssFontDiskCache.CACHE_DIR_NAME)
        val staleTmp = File(dir, "stale.1.1.tmp").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            setLastModified(now - AssFontDiskCache.STALE_TMP_AGE_MS - 1_000L)
        }
        val freshTmp = File(dir, "fresh.1.1.tmp").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            setLastModified(now - 1_000L)
        }

        now += 10_000L
        // Adding k3 (100 bytes) brings total to 300 > 250 -> k2 must be evicted, k1 and k3 kept
        assertTrue(cache.put(k3, fakeTtf(100, 3)))

        assertNotNull(cache.get(k1))
        assertNull(cache.get(k2))
        assertNotNull(cache.get(k3))
        assertEquals(200L, cache.currentSizeBytes())
        assertFalse(staleTmp.exists())
        assertTrue(freshTmp.exists())
    }

    @Test
    fun `clearAll deletes the entire ass_fonts directory`() {
        val cache = AssFontDiskCache(tempRoot, maxBytes = 10_000L)
        val key = cache.cacheKey("s", "m", 0)
        assertTrue(cache.put(key, fakeTtf(64, 7)))
        assertTrue(File(tempRoot, AssFontDiskCache.CACHE_DIR_NAME).exists())

        AssFontDiskCache.clearAll(tempRoot)

        assertFalse(File(tempRoot, AssFontDiskCache.CACHE_DIR_NAME).exists())
        assertNull(cache.get(key))
    }
}
