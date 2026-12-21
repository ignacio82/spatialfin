package dev.jdtech.jellyfin.network

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.SocketTimeoutException

/**
 * Result of reading a bounded HTTP/1.x request head (`\r\n\r\n` terminated).
 */
data class ParsedHttpHead(
    val requestLine: String,
    val headers: Map<String, String>,
    val tooLarge: Boolean = false,
    val timedOut: Boolean = false,
)

/**
 * Shared, strict 64-bit HTTP/1.1 Range parser and bounded HTTP request-head reader used by
 * [NetworkStreamProxy] and `:localsync`'s `LocalSyncHttpServer`.
 */
object HttpRangeParser {
    const val DEFAULT_MAX_HEADER_BYTES: Int = 8 * 1024
    const val DEFAULT_MAX_HEADER_COUNT: Int = 32

    /**
     * Reads an HTTP request head terminated by `\r\n\r\n`, enforcing [maxHeaderBytes],
     * [maxHeaderCount], and an optional cumulative [deadlineMs] (slowloris defense).
     *
     * Pass a buffered [InputStream] when reading from TLS sockets so callers can continue reading
     * an HTTP request body or subsequent keep-alive request from the exact same stream.
     */
    fun readHttpRequestHead(
        input: InputStream,
        maxHeaderBytes: Int = DEFAULT_MAX_HEADER_BYTES,
        maxHeaderCount: Int = DEFAULT_MAX_HEADER_COUNT,
        deadlineMs: Long? = null,
        clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    ): ParsedHttpHead? {
        val raw = ByteArrayOutputStream(256)
        var totalBytes = 0
        var last0 = -1
        var last1 = -1
        var last2 = -1
        var last3 = -1
        while (true) {
            if (deadlineMs != null && clockMs() > deadlineMs) {
                return ParsedHttpHead("", emptyMap(), timedOut = true)
            }
            val b = try {
                input.read()
            } catch (_: SocketTimeoutException) {
                return ParsedHttpHead("", emptyMap(), timedOut = true)
            }
            if (b == -1) break
            totalBytes++
            if (totalBytes > maxHeaderBytes) {
                return ParsedHttpHead("", emptyMap(), tooLarge = true)
            }
            raw.write(b)
            last0 = last1
            last1 = last2
            last2 = last3
            last3 = b
            if (last0 == '\r'.code && last1 == '\n'.code && last2 == '\r'.code && last3 == '\n'.code) {
                break
            }
        }
        if (totalBytes == 0) return null
        val text = raw.toString(Charsets.ISO_8859_1.name())
        val lines = text.split("\r\n")
        val requestLine = lines.firstOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        val headers = LinkedHashMap<String, String>()
        var headerCount = 0
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isEmpty()) break
            headerCount++
            if (headerCount > maxHeaderCount) {
                return ParsedHttpHead("", emptyMap(), tooLarge = true)
            }
            val colonIndex = line.indexOf(':')
            if (colonIndex > 0) {
                headers[line.substring(0, colonIndex).trim().lowercase()] =
                    line.substring(colonIndex + 1).trim()
            }
        }
        return ParsedHttpHead(requestLine, headers)
    }

    /**
     * Parses a single HTTP `Range` header against a 64-bit [fileSize] (supporting `> 4 GiB` files).
     *
     * Supports `bytes=N-M`, `bytes=N-`, and suffix `bytes=-N`. Rejects multi-ranges, negative
     * starts, inverted bounds, and out-of-range offsets with `null` (caller returns `416`).
     */
    fun parseRangeStrict(rangeHeader: String?, fileSize: Long): Pair<Long, Long>? {
        if (fileSize < 0L) return null
        if (rangeHeader == null) {
            return if (fileSize == 0L) 0L to -1L else 0L to (fileSize - 1L)
        }
        if (fileSize == 0L) return null
        if (!rangeHeader.startsWith("bytes=", ignoreCase = true)) return null

        val spec = rangeHeader.substring(6).trim()
        if (spec.isEmpty() || ',' in spec) return null

        val dashIdx = spec.indexOf('-')
        if (dashIdx == -1) return null

        val startPart = spec.substring(0, dashIdx).trim()
        val endPart = spec.substring(dashIdx + 1).trim()

        val start: Long
        val end: Long
        if (startPart.isEmpty()) {
            val suffix = endPart.toLongOrNull() ?: return null
            if (suffix <= 0L) return null
            start = maxOf(fileSize - suffix, 0L)
            end = fileSize - 1L
        } else {
            start = startPart.toLongOrNull() ?: return null
            end = if (endPart.isEmpty()) {
                fileSize - 1L
            } else {
                val parsedEnd = endPart.toLongOrNull() ?: return null
                minOf(parsedEnd, fileSize - 1L)
            }
        }

        if (start < 0L || end < start || start >= fileSize || end >= fileSize) {
            return null
        }
        return start to end
    }
}
