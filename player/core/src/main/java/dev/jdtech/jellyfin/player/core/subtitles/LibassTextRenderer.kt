package dev.jdtech.jellyfin.player.core.subtitles

import android.graphics.Color
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.source.MediaSource
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.util.zip.Inflater
import timber.log.Timber

/**
 * Styling applied to synthetic ASS headers synthesized for plain SRT/VTT/TX3G/TTML tracks.
 */
data class SubtitleStyleConfig(
    val srtFontSize: Int = 52,
    val textColor: Int = Color.WHITE,
    val backgroundColor: Int = 0x80000000.toInt(),
) {
    companion object {
        /**
         * Converts an Android ARGB color int (`0xAARRGGBB`, `0xFF` = opaque) into ASS
         * `&HAABBGGRR` format where alpha is inverted (`0x00` = opaque, `0xFF` = transparent).
         */
        fun toAssColor(androidColor: Int): String {
            val androidAlpha = (androidColor ushr 24) and 0xFF
            val assAlpha = 255 - androidAlpha
            val r = (androidColor ushr 16) and 0xFF
            val g = (androidColor ushr 8) and 0xFF
            val b = androidColor and 0xFF
            return String.format("&H%02X%02X%02X%02X", assAlpha, b, g, r)
        }
    }
}

/**
 * Custom Media3 renderer that intercepts raw ASS/SSA/SRT/VTT/TX3G/TTML subtitle samples and
 * feeds them to [LibassRenderer] with zero blocking on `ExoPlayer:Playback`.
 *
 * Pre-buffered playlist periods (Episode N+1 while Episode N plays its outro) defer their
 * `setTrackData()` call until the stream becomes active so Episode N's `ASS_Track` is never
 * overwritten prematurely.
 */
@UnstableApi
class LibassTextRenderer(
    private val libassRenderer: LibassRenderer,
    private val onTrackInitialized: () -> Unit,
    private val usagePref: String = "auto",
    private val styleConfig: SubtitleStyleConfig = SubtitleStyleConfig(),
    private val onTrackLocaleChanged: ((defaultFamily: String, languageTag: String) -> Unit)? = null,
    private val activeMediaIdProvider: (() -> String?)? = null,
) : BaseRenderer(C.TRACK_TYPE_TEXT) {

    @Volatile var displayEnabled: Boolean = true

    /** Set true when Media3 delivers transcoded `application/x-media3-cues` instead of raw subtitles. */
    @Volatile var sawMedia3Cues: Boolean = false
        private set

    var onSubtitleText: ((Long, String) -> Unit)? = null

    private var inputFormatReceived = false
    private var dialogueFormatLine: String? = null
    private val formatHolder = FormatHolder()
    private val buffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)
    private var srtReadOrder = 0
    private var isSrtOrVtt = false

    // Deferred header for a pre-buffered next-episode period while the current episode plays.
    private var pendingTrackData: ByteArray? = null
    private var pendingMediaId: String? = null
    private var pendingLocale: Pair<String, String>? = null
    private val scratchPeriod = Timeline.Period()
    private val scratchWindow = Timeline.Window()

    override fun getName(): String = "LibassTextRenderer"

    override fun supportsFormat(format: Format): Int {
        val mimeType = format.sampleMimeType ?: return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        if (usagePref == "never") {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        }
        return if (
            mimeType == MimeTypes.TEXT_SSA || mimeType == "text/x-ssa" ||
            mimeType == MimeTypes.APPLICATION_SUBRIP || mimeType == MimeTypes.TEXT_VTT ||
            mimeType == MimeTypes.APPLICATION_TX3G || mimeType == "application/x-quicktime-tx3g" ||
            mimeType == MimeTypes.APPLICATION_TTML
        ) {
            RendererCapabilities.create(C.FORMAT_HANDLED)
        } else {
            if (mimeType == "application/x-media3-cues") {
                sawMedia3Cues = true
                Timber.e(
                    "subtitle: LibassTextRenderer got application/x-media3-cues — subtitle transcoding is active; libass cannot process transcoded cues.",
                )
            }
            RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        }
    }

    override fun onStreamChanged(
        formats: Array<Format>,
        startPositionUs: Long,
        offsetUs: Long,
        mediaPeriodId: MediaSource.MediaPeriodId,
    ) {
        super.onStreamChanged(formats, startPositionUs, offsetUs, mediaPeriodId)
        val format = formats[0]
        val mimeType = format.sampleMimeType
        val language = format.language?.takeIf { it.isNotBlank() } ?: "und"
        isSrtOrVtt =
            mimeType == MimeTypes.APPLICATION_SUBRIP || mimeType == MimeTypes.TEXT_VTT ||
            mimeType == MimeTypes.APPLICATION_TX3G || mimeType == "application/x-quicktime-tx3g" ||
            mimeType == MimeTypes.APPLICATION_TTML
        val initData = format.initializationData

        inputFormatReceived = false
        pendingTrackData = null
        pendingMediaId = null
        pendingLocale = null
        srtReadOrder = 0
        dialogueFormatLine = initData.firstOrNull()?.toString(Charsets.UTF_8)?.takeIf { it.startsWith("Format:") }

        val defaultFamily = defaultFamilyForLanguage(language)
        val periodMediaId = resolvePeriodMediaId(mediaPeriodId)
        // Invoked on ExoPlayer:Playback thread — callers MUST read thread-safe state (never ExoPlayer).
        val activeMediaId = runCatching { activeMediaIdProvider?.invoke() }.getOrNull()
        val isPreBufferedFuturePeriod =
            periodMediaId != null && activeMediaId != null && periodMediaId != activeMediaId

        Timber.i(
            "subtitle: LibassTextRenderer stream started mime=%s lang=%s initData=%d defaultFamily=%s deferred=%b",
            mimeType,
            language,
            initData.size,
            defaultFamily,
            isPreBufferedFuturePeriod,
        )

        val preparedHeader: ByteArray? =
            when {
                initData.isNotEmpty() -> buildCodecPrivate(initData)
                isSrtOrVtt -> buildSyntheticAssHeader(styleConfig)
                else -> null
            }

        if (isPreBufferedFuturePeriod) {
            pendingMediaId = periodMediaId
            pendingLocale = defaultFamily to language
            pendingTrackData = preparedHeader
            return
        }

        applyLocaleAndHeader(defaultFamily, language, preparedHeader)
    }

    override fun onPositionReset(positionUs: Long, joining: Boolean, isReset: Boolean) {
        super.onPositionReset(positionUs, joining, isReset)
        flushPendingHeaderIfNeeded()
        libassRenderer.clearCache()
        srtReadOrder = 0
    }

    private fun resolvePeriodMediaId(mediaPeriodId: MediaSource.MediaPeriodId): String? {
        return runCatching {
            val tl = timeline
            if (tl.isEmpty) return null
            val periodIndex = tl.getIndexOfPeriod(mediaPeriodId.periodUid)
            if (periodIndex == C.INDEX_UNSET) return null
            tl.getPeriod(periodIndex, scratchPeriod)
            tl.getWindow(scratchPeriod.windowIndex, scratchWindow)
            scratchWindow.mediaItem.mediaId.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun applyLocaleAndHeader(defaultFamily: String, language: String, header: ByteArray?) {
        onTrackLocaleChanged?.invoke(defaultFamily, language)
        libassRenderer.reloadFonts(defaultFamily = defaultFamily, languageTag = language)
        if (header != null) {
            libassRenderer.setTrackData(header)
            inputFormatReceived = true
            onTrackInitialized()
        }
    }

    private fun flushPendingHeaderIfNeeded() {
        val locale = pendingLocale ?: return
        val header = pendingTrackData
        pendingLocale = null
        pendingTrackData = null
        pendingMediaId = null
        applyLocaleAndHeader(locale.first, locale.second, header)
    }

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        if (pendingLocale != null) {
            val activeId = runCatching { activeMediaIdProvider?.invoke() }.getOrNull()
            if (activeId == null || pendingMediaId == null || activeId == pendingMediaId) {
                flushPendingHeaderIfNeeded()
            } else {
                // Still playing previous episode's outro; do not consume Episode N+1 samples yet.
                return
            }
        }

        while (true) {
            buffer.clear()
            val result = readSource(formatHolder, buffer, /* readFlags= */ 0)
            if (result == C.RESULT_NOTHING_READ || result == C.RESULT_FORMAT_READ) break
            if (buffer.isEndOfStream) {
                Timber.i("subtitle: render() reached end-of-stream")
                break
            }

            buffer.flip()
            val data = buffer.data ?: continue
            val size = data.remaining()
            val sampleStartMs = (buffer.timeUs - streamOffsetUs) / 1000
            val peekLen = minOf(size, 256)
            val peek = ByteArray(peekLen)
            val startPos = data.position()
            data.get(peek)
            data.position(startPos)

            if (isFullAssFile(peek)) {
                Timber.i("subtitle: streaming full-file ASS sample (%d bytes)", size)
                try {
                    processFullAssFileStreaming(data)
                } catch (e: OutOfMemoryError) {
                    Timber.e(e, "subtitle: OOM while streaming ASS sample (%d bytes)", size)
                }
            } else if (isSrtOrVtt && isFullSrtOrVttFile(peek)) {
                val bytes =
                    try {
                        ByteArray(size).also { data.get(it) }
                    } catch (e: OutOfMemoryError) {
                        Timber.e(e, "subtitle: OOM allocating %d bytes for SRT/VTT sample", size)
                        buffer.clear()
                        break
                    }
                processFullSrtOrVttFile(bytes, sampleStartMs)
            } else {
                val bytes = ByteArray(size).also { data.get(it) }
                if (!inputFormatReceived) {
                    Timber.w("subtitle: ASS track stream missing header — injecting synthetic fallback")
                    libassRenderer.setTrackData(buildSyntheticAssHeader(styleConfig))
                    inputFormatReceived = true
                    onTrackInitialized()
                }
                processSingleChunk(bytes, sampleStartMs)
            }
            buffer.clear()
        }
    }

    private class ByteBufferInputStream(private val buf: ByteBuffer) : InputStream() {
        override fun read(): Int = if (!buf.hasRemaining()) -1 else buf.get().toInt() and 0xFF

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (!buf.hasRemaining()) return -1
            val n = minOf(len, buf.remaining())
            buf.get(b, off, n)
            return n
        }

        override fun available(): Int = buf.remaining()
    }

    private fun processFullAssFileStreaming(data: ByteBuffer) {
        val reader = BufferedReader(InputStreamReader(ByteBufferInputStream(data), Charsets.UTF_8), 16 * 1024)
        val header = StringBuilder(4096)
        var sawEventsMarker = false
        var formatLineSeen = false
        var fieldOrder: List<String> = DEFAULT_ASS_EVENT_FIELDS
        var dispatched = 0

        fun flushHeader(appendFallbackFormat: Boolean) {
            if (inputFormatReceived) return
            if (appendFallbackFormat) {
                header.append("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
            }
            libassRenderer.setTrackData(header.toString().toByteArray(Charsets.UTF_8))
            inputFormatReceived = true
            onTrackInitialized()
            Timber.i("subtitle: streaming ASS header loaded (%d bytes)", header.length)
        }

        reader.useLines { lines ->
            for (line in lines) {
                if (!sawEventsMarker) {
                    header.append(line).append('\n')
                    if (line.trim().equals("[Events]", ignoreCase = true)) {
                        sawEventsMarker = true
                    }
                    continue
                }
                val trimmed = line.trimStart()
                if (!formatLineSeen && trimmed.startsWith("Format:", ignoreCase = true)) {
                    formatLineSeen = true
                    fieldOrder = parseEventFieldOrder(trimmed)
                    header.append(trimmed.trimEnd()).append('\n')
                    dialogueFormatLine = trimmed
                    flushHeader(appendFallbackFormat = false)
                    continue
                }
                if (!trimmed.startsWith("Dialogue:", ignoreCase = true)) continue
                if (!inputFormatReceived) flushHeader(appendFallbackFormat = true)

                val body = trimmed.substringAfter(':').trimStart()
                val chunk = assEventToChunk(body, fieldOrder) ?: continue
                val bodyBytes = chunk.body.toByteArray(Charsets.UTF_8)
                val plainText = extractPlainText(bodyBytes)
                if (plainText.isNotBlank()) onSubtitleText?.invoke(chunk.startMs, plainText)
                if (displayEnabled) {
                    libassRenderer.processChunk(bodyBytes, chunk.startMs, chunk.durationMs)
                }
                dispatched++
            }
        }
        if (!inputFormatReceived) flushHeader(appendFallbackFormat = true)
        Timber.i("subtitle: streaming ASS dispatched %d events", dispatched)
    }

    private fun processSingleChunk(bytes: ByteArray, startMs: Long) {
        val normalizedBytes = normalizeAssChunkForLibass(bytes)
        if (normalizedBytes.isEmpty()) return
        val parsedDuration = parseDurationFromAssChunk(bytes)
        val isKaraoke = parsedDuration == null && hasKaraokeTags(normalizedBytes)
        val durationMs = parsedDuration ?: if (isKaraoke) 300_000L else 10_000L

        val plainText = extractPlainText(normalizedBytes)
        if (plainText.isNotBlank()) {
            onSubtitleText?.invoke(startMs, plainText)
        }
        if (displayEnabled) {
            libassRenderer.processChunk(normalizedBytes, startMs, durationMs)
        }
    }

    private fun isFullAssFile(bytes: ByteArray): Boolean {
        if (bytes.size < 32) return false
        val head = String(bytes, 0, minOf(bytes.size, 256), Charsets.UTF_8)
        return head.contains("[Script Info]", ignoreCase = true) ||
            head.contains("[V4+ Styles]", ignoreCase = true) ||
            head.contains("[V4 Styles]", ignoreCase = true)
    }

    private data class AssChunk(val body: String, val startMs: Long, val durationMs: Long)

    private fun parseEventFieldOrder(formatLine: String): List<String> =
        formatLine.substringAfter(':').split(',').map { it.trim() }

    private fun assEventToChunk(eventBody: String, fieldOrder: List<String>): AssChunk? {
        val fields = eventBody.split(',', limit = fieldOrder.size)
        if (fields.size < fieldOrder.size) return null
        val get = { name: String ->
            val idx = fieldOrder.indexOfFirst { it.equals(name, ignoreCase = true) }
            if (idx < 0) null else fields[idx]
        }
        val startMs = parseAssTime(get("Start") ?: return null) ?: return null
        val endMs = parseAssTime(get("End") ?: return null) ?: return null
        val durationMs = (endMs - startMs).coerceAtLeast(0L)

        val layer = get("Layer") ?: "0"
        val style = get("Style") ?: "Default"
        val name = get("Name") ?: ""
        val marginL = get("MarginL") ?: "0"
        val marginR = get("MarginR") ?: "0"
        val marginV = get("MarginV") ?: "0"
        val effect = get("Effect") ?: ""
        val textIndex = fieldOrder.indexOfFirst { it.equals("Text", ignoreCase = true) }
        if (textIndex < 0) return null
        val textField = fields.drop(textIndex).joinToString(",")

        val readOrder = srtReadOrder++
        val body = "$readOrder,$layer,$style,$name,$marginL,$marginR,$marginV,$effect,$textField"
        return AssChunk(body, startMs, durationMs)
    }

    private fun parseAssTime(value: String): Long? {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return null
        val parts = trimmed.split(':')
        if (parts.size != 3) return null
        return try {
            val h = parts[0].toLong()
            val m = parts[1].toLong()
            val secPart = parts[2].replace(',', '.').split('.')
            val s = secPart[0].toLong()
            val cs = if (secPart.size > 1) secPart[1].padEnd(2, '0').take(2).toLong() else 0L
            ((h * 3600 + m * 60 + s) * 1000) + (cs * 10)
        } catch (_: NumberFormatException) {
            null
        }
    }

    private fun isFullSrtOrVttFile(bytes: ByteArray): Boolean = SrtOrVttSampleParser.looksLikeFile(bytes)

    private fun processFullSrtOrVttFile(bytes: ByteArray, sampleStartMs: Long) {
        var dispatched = 0
        for (cue in SrtOrVttSampleParser.parse(bytes, sampleStartMs)) {
            val readOrder = srtReadOrder++
            val chunk = "$readOrder,0,Default,,0,0,0,,${cue.text}"
            onSubtitleText?.invoke(cue.startMs, cue.text.replace("\\N", " "))
            if (displayEnabled) {
                libassRenderer.processChunk(
                    chunk.toByteArray(Charsets.UTF_8),
                    cue.startMs,
                    (cue.endMs - cue.startMs).coerceAtLeast(0L),
                )
            }
            dispatched++
        }
        Timber.i("subtitle: full-file SRT/VTT dispatched %d cues", dispatched)
    }

    private fun extractPlainText(normalized: ByteArray): String {
        val raw = String(normalized, Charsets.UTF_8)
        val parts = raw.split(",", limit = 9)
        val textField = if (parts.size >= 9) parts[8] else raw
        return textField
            .replace(Regex("\\{[^}]*\\}"), "")
            .replace("\\N", " ")
            .replace("\\n", " ")
            .trim()
    }

    private fun buildCodecPrivate(initializationData: List<ByteArray>): ByteArray {
        if (initializationData.size == 1) return initializationData[0]
        val formatLine = initializationData[0].toString(Charsets.UTF_8)
        val header = initializationData[1].toString(Charsets.UTF_8)
        if (!formatLine.startsWith("Format:")) return initializationData[1]

        val normalizedHeader = header.replace("\r\n", "\n")
        val mergedHeader =
            when {
                normalizedHeader.contains("\n$formatLine") -> normalizedHeader
                normalizedHeader.contains("[Events]") ->
                    normalizedHeader.replaceFirst("[Events]", "[Events]\n$formatLine")
                normalizedHeader.endsWith("\n") -> normalizedHeader + formatLine
                else -> "$normalizedHeader\n$formatLine"
            }
        return mergedHeader.toByteArray(Charsets.UTF_8)
    }

    private fun zlibDecompressIfNeeded(bytes: ByteArray): ByteArray {
        if (bytes.size < 2) return bytes
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        if (b0 != 0x78 || (b0 * 256 + b1) % 31 != 0) return bytes
        if ((b1 and 0x20) != 0) return bytes
        return try {
            val inflater = Inflater()
            inflater.setInput(bytes)
            val out = ByteArrayOutputStream()
            val tmp = ByteArray(8192)
            while (!inflater.finished()) {
                val n = inflater.inflate(tmp)
                if (n <= 0) break
                out.write(tmp, 0, n)
            }
            inflater.end()
            if (out.size() > 0) out.toByteArray() else bytes
        } catch (e: Exception) {
            Timber.w(e, "subtitle: zlib decompression failed")
            bytes
        }
    }

    private fun hasKaraokeTags(bytes: ByteArray): Boolean =
        Regex("""\\[kK][fo]?""").containsMatchIn(String(bytes, Charsets.UTF_8))

    private fun parseDurationFromAssChunk(bytes: ByteArray): Long? {
        val text = String(bytes, Charsets.UTF_8)
        parseDialogueDuration(text)?.let { return it }
        val pattern = Regex("""(\d+):(\d{2}):(\d{2})[:.，,](\d{2,3})""")
        val matches = pattern.findAll(text).toList()
        if (matches.size >= 2) {
            val startMs = parseAssTimestamp(matches[0].groupValues[0]) ?: return null
            val endMs = parseAssTimestamp(matches[1].groupValues[0]) ?: return null
            if (endMs > startMs) return endMs - startMs
        }
        return null
    }

    private fun parseDialogueDuration(text: String): Long? {
        if (!text.startsWith("Dialogue:")) return null
        val fields = text.removePrefix("Dialogue:").split(',', limit = 3)
        if (fields.size < 2) return null
        val startMs = parseAssTimestamp(fields[0].trim()) ?: return null
        val endMs = parseAssTimestamp(fields[1].trim()) ?: return null
        return (endMs - startMs).takeIf { it > 0 }
    }

    private fun parseAssTimestamp(value: String): Long? {
        val match = Regex("""^(\d+):(\d{2}):(\d{2})[:.，,](\d{2,3})$""").matchEntire(value) ?: return null
        val h = match.groupValues[1].toLong()
        val m = match.groupValues[2].toLong()
        val s = match.groupValues[3].toLong()
        val fractionalMs =
            match.groupValues[4].let { if (it.length == 2) it.toLong() * 10 else it.toLong() }
        return h * 3600_000 + m * 60_000 + s * 1000 + fractionalMs
    }

    private fun parseSrtOrVttText(raw: String): String {
        val textLines =
            raw.trim().lines().filter { line ->
                val trimmed = line.trim()
                if (trimmed.all { it.isDigit() } && trimmed.isNotEmpty()) return@filter false
                if (trimmed.contains(" --> ")) return@filter false
                true
            }
        return convertHtmlToAss(textLines.joinToString("\n").trim())
    }

    private fun convertHtmlToAss(text: String): String =
        text
            .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\\N")
            .replace(Regex("<i>", RegexOption.IGNORE_CASE), "{\\i1}")
            .replace(Regex("</i>", RegexOption.IGNORE_CASE), "{\\i0}")
            .replace(Regex("<b>", RegexOption.IGNORE_CASE), "{\\b1}")
            .replace(Regex("</b>", RegexOption.IGNORE_CASE), "{\\b0}")
            .replace(Regex("<u>", RegexOption.IGNORE_CASE), "{\\u1}")
            .replace(Regex("</u>", RegexOption.IGNORE_CASE), "{\\u0}")
            .replace(Regex("<[^>]+>"), "")

    private fun normalizeAssChunkForLibass(bytes: ByteArray): ByteArray {
        if (isSrtOrVtt) {
            val cleanText = parseSrtOrVttText(String(bytes, Charsets.UTF_8))
            return "${srtReadOrder++},0,Default,,0,0,0,,$cleanText".toByteArray(Charsets.UTF_8)
        }

        val payloadBytes =
            if (
                bytes.size >= 9 &&
                bytes[0] == 'D'.code.toByte() && bytes[1] == 'i'.code.toByte() &&
                bytes[2] == 'a'.code.toByte() && bytes[3] == 'l'.code.toByte() &&
                bytes[4] == 'o'.code.toByte() && bytes[5] == 'g'.code.toByte() &&
                bytes[6] == 'u'.code.toByte() && bytes[7] == 'e'.code.toByte() &&
                bytes[8] == ':'.code.toByte()
            ) {
                var commaCount = 0
                var bodyOffset = 9
                if (bodyOffset < bytes.size && bytes[bodyOffset] == ' '.code.toByte()) bodyOffset++
                while (bodyOffset < bytes.size && commaCount < 2) {
                    if (bytes[bodyOffset] == ','.code.toByte()) commaCount++
                    bodyOffset++
                }
                if (commaCount < 2) return ByteArray(0)
                zlibDecompressIfNeeded(bytes.copyOfRange(bodyOffset, bytes.size))
            } else {
                zlibDecompressIfNeeded(bytes)
            }

        val text = String(payloadBytes, Charsets.UTF_8)
        if (text.any { it == '\uFFFD' || it.code < 0x09 || it.code in 0x0E..0x1F }) {
            Timber.w("subtitle: discarding binary/corrupt chunk (%d bytes)", payloadBytes.size)
            return ByteArray(0)
        }
        return replaceReadOrder(text)
    }

    private fun replaceReadOrder(block: String): ByteArray {
        val firstComma = block.indexOf(',')
        if (firstComma < 0) return ByteArray(0)
        return "${srtReadOrder++},${block.substring(firstComma + 1)}".toByteArray(Charsets.UTF_8)
    }

    override fun isReady(): Boolean = true
    override fun isEnded(): Boolean = false

    companion object {
        private val DEFAULT_ASS_EVENT_FIELDS =
            listOf("Layer", "Start", "End", "Style", "Name", "MarginL", "MarginR", "MarginV", "Effect", "Text")

        fun defaultFamilyForLanguage(language: String): String =
            when {
                language.startsWith("ar") -> "Noto Naskh Arabic"
                language.startsWith("zh") || language.startsWith("ja") || language.startsWith("ko") -> "Noto Sans CJK JP"
                else -> "Roboto"
            }

        fun buildSyntheticAssHeader(styleConfig: SubtitleStyleConfig = SubtitleStyleConfig()): ByteArray {
            val primary = SubtitleStyleConfig.toAssColor(styleConfig.textColor)
            val back = SubtitleStyleConfig.toAssColor(styleConfig.backgroundColor)
            val borderStyle = if (((styleConfig.backgroundColor ushr 24) and 0xFF) > 0) 3 else 1
            return """
                [Script Info]
                ScriptType: v4.00+
                PlayResX: 1920
                PlayResY: 1080
                WrapStyle: 0

                [V4+ Styles]
                Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
                Style: Default,Arial,${styleConfig.srtFontSize},$primary,&H000000FF,&H00000000,$back,-1,0,0,0,100,100,0,0,$borderStyle,2.5,1.5,2,10,10,40,1

                [Events]
                Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            """.trimIndent().toByteArray(Charsets.UTF_8)
        }
    }
}

internal object SrtOrVttSampleParser {
    internal data class Cue(
        val startMs: Long,
        val endMs: Long,
        val text: String,
    )

    private const val TIMESTAMP_PATTERN = """(?:\d+:\d{2}:\d{2}|\d{1,2}:\d{2})[.,]\d{1,3}"""
    private val timingLineRegex =
        Regex("""^\s*($TIMESTAMP_PATTERN)\s*-->\s*($TIMESTAMP_PATTERN)(?:\s+.*)?\s*$""")

    fun looksLikeFile(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        val head = decode(bytes.copyOfRange(0, minOf(bytes.size, 256)))
        return head.trimStart().startsWith("WEBVTT", ignoreCase = true) ||
            head.lineSequence().any(timingLineRegex::matches)
    }

    fun parse(bytes: ByteArray, sampleStartMs: Long): List<Cue> {
        val lines = decode(bytes).split('\n')
        val cues = mutableListOf<Cue>()
        var lineIndex = 0

        while (lineIndex < lines.size) {
            val match = timingLineRegex.matchEntire(lines[lineIndex])
            if (match == null) {
                lineIndex++
                continue
            }

            val relativeStartMs = parseTimestamp(match.groupValues[1])
            val relativeEndMs = parseTimestamp(match.groupValues[2])
            var payloadEnd = lineIndex + 1
            while (payloadEnd < lines.size && lines[payloadEnd].isNotBlank()) {
                payloadEnd++
            }

            if (relativeStartMs != null && relativeEndMs != null) {
                val body =
                    lines.subList(lineIndex + 1, payloadEnd)
                        .joinToString("\n")
                        .trim()
                        .replace("\n", "\\N")
                        .replace(Regex("<[^>]+>"), "")
                if (body.isNotEmpty()) {
                    cues += Cue(
                        startMs = sampleStartMs + relativeStartMs,
                        endMs = sampleStartMs + relativeEndMs,
                        text = body,
                    )
                }
            }

            lineIndex = payloadEnd + 1
        }

        return cues
    }

    private fun decode(bytes: ByteArray): String =
        String(bytes, Charsets.UTF_8)
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace('\r', '\n')

    private fun parseTimestamp(value: String): Long? {
        val normalized = value.replace(',', '.')
        val clockAndFraction = normalized.split('.', limit = 2)
        if (clockAndFraction.size != 2) return null
        val clock = clockAndFraction[0].split(':')
        if (clock.size !in 2..3) return null

        val hours: Long
        val minutes: Long
        val seconds: Long
        if (clock.size == 3) {
            hours = clock[0].toLongOrNull() ?: return null
            minutes = clock[1].toLongOrNull() ?: return null
            seconds = clock[2].toLongOrNull() ?: return null
        } else {
            hours = 0
            minutes = clock[0].toLongOrNull() ?: return null
            seconds = clock[1].toLongOrNull() ?: return null
        }
        if (minutes !in 0..59 || seconds !in 0..59) return null

        val milliseconds = clockAndFraction[1].padEnd(3, '0').take(3).toLongOrNull() ?: return null
        return hours * 3_600_000 + minutes * 60_000 + seconds * 1_000 + milliseconds
    }
}
