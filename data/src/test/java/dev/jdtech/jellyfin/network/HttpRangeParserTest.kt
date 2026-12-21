package dev.jdtech.jellyfin.network

import java.io.ByteArrayInputStream
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpRangeParserTest {

    @Test
    fun `parseRangeStrict supports 64-bit files larger than 4 GiB`() {
        val fileSize = 6_000_000_000L // ~5.59 GiB
        assertEquals(0L to (fileSize - 1L), HttpRangeParser.parseRangeStrict(null, fileSize))
        assertEquals(5_000_000_000L to 5_000_131_071L, HttpRangeParser.parseRangeStrict("bytes=5000000000-5000131071", fileSize))
        assertEquals(5_500_000_000L to (fileSize - 1L), HttpRangeParser.parseRangeStrict("bytes=5500000000-", fileSize))
        assertEquals((fileSize - 1024L) to (fileSize - 1L), HttpRangeParser.parseRangeStrict("bytes=-1024", fileSize))
        // End past EOF clamps to fileSize - 1
        assertEquals(5_999_999_000L to (fileSize - 1L), HttpRangeParser.parseRangeStrict("bytes=5999999000-9999999999", fileSize))
    }

    @Test
    fun `parseRangeStrict rejects malformed, multi-range, and out-of-bounds headers`() {
        val fileSize = 1_000L
        assertNull(HttpRangeParser.parseRangeStrict("items=0-10", fileSize))
        assertNull(HttpRangeParser.parseRangeStrict("bytes=0-10, 20-30", fileSize))
        assertNull(HttpRangeParser.parseRangeStrict("bytes=500-100", fileSize))
        assertNull(HttpRangeParser.parseRangeStrict("bytes=1000-1001", fileSize))
        assertNull(HttpRangeParser.parseRangeStrict("bytes=-0", fileSize))
        assertNull(HttpRangeParser.parseRangeStrict("bytes=abc-def", fileSize))
        assertNull(HttpRangeParser.parseRangeStrict("bytes=0-10", 0L))
    }

    @Test
    fun `readHttpRequestHead parses headers and enforces byte, header-count, and deadline limits`() {
        val raw = "GET /v1/manifest HTTP/1.1\r\nHost: 192.168.43.1\r\nX-SyncPlay-Token: secret123\r\n\r\n"
        val parsed = HttpRangeParser.readHttpRequestHead(ByteArrayInputStream(raw.toByteArray()))
        assertNotNull(parsed)
        assertEquals("GET /v1/manifest HTTP/1.1", parsed!!.requestLine)
        assertEquals("secret123", parsed.headers["x-syncplay-token"])

        // Exceed header byte limit
        val huge = "GET / HTTP/1.1\r\nX-Pad: ${"A".repeat(9_000)}\r\n\r\n"
        val tooLarge = HttpRangeParser.readHttpRequestHead(ByteArrayInputStream(huge.toByteArray()))
        assertTrue(tooLarge!!.tooLarge)

        // Exceed header count limit
        val manyHeaders = buildString {
            append("GET / HTTP/1.1\r\n")
            repeat(40) { i -> append("X-H$i: val\r\n") }
            append("\r\n")
        }
        val tooMany = HttpRangeParser.readHttpRequestHead(ByteArrayInputStream(manyHeaders.toByteArray()))
        assertTrue(tooMany!!.tooLarge)

        // Enforce cumulative deadline (slowloris defense)
        var fakeClock = 0L
        val slowStream = object : InputStream() {
            private val data = "GET / HTTP/1.1\r\n".toByteArray()
            private var idx = 0
            override fun read(): Int {
                fakeClock += 2_000L
                return if (idx < data.size) data[idx++].toInt() else -1
            }
        }
        val timedOut = HttpRangeParser.readHttpRequestHead(
            input = slowStream,
            deadlineMs = 5_000L,
            clockMs = { fakeClock },
        )
        assertTrue(timedOut!!.timedOut)
    }
}
