package dev.jdtech.jellyfin.player.xr

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.decoder.DecoderInputBuffer
import java.nio.ByteBuffer
import androidx.media3.exoplayer.source.MediaSource
import timber.log.Timber

/**
 * Custom Media3 renderer that intercepts raw ASS/SSA subtitle data
 * and forwards it to LibassRenderer instead of using the built-in parser.
 *
 * For non-ASS subtitle formats, this renderer should not be used —
 * the default TextRenderer handles SRT, VTT, PGS, etc.
 */
@UnstableApi
class LibassTextRenderer(
    private val libassRenderer: LibassRenderer,
    private val onTrackInitialized: () -> Unit,
    private val fontLoader: (() -> List<Pair<String, ByteArray>>)? = null,
    /** Preference value at the time ExoPlayer was built ("auto", "always", "never"). */
    private val usagePref: String = "auto",
    /** Font size (pt) to use in the synthetic ASS header injected for SRT/VTT tracks. */
    private val srtFontSize: Int = 52,
) : BaseRenderer(C.TRACK_TYPE_TEXT) {

    /**
     * When false, subtitle cues are decoded and fed to [onSubtitleText] for AI context but
     * are NOT forwarded to the LibASS renderer — nothing is displayed visually.
     * Defaults to true (display enabled). Set to false for silent/shadow tracks.
     */
    @Volatile var displayEnabled: Boolean = true

    /**
     * Called on each subtitle cue that is decoded, regardless of [displayEnabled].
     * Invoked from ExoPlayer's rendering thread — callers must dispatch to the main thread
     * before touching any Compose state.
     * Parameters: (timestampMs, plainText)
     */
    var onSubtitleText: ((Long, String) -> Unit)? = null

    private var inputFormatReceived = false
    private var dialogueFormatLine: String? = null
    private val formatHolder = FormatHolder()
    // DIRECT replacement mode → ByteBuffer is allocated off-heap via
    // ByteBuffer.allocateDirect. Heavy typesetting ASS tracks arrive as one 200+ MB
    // sample; a HeapByteBuffer of that size OOMs the 512 MB Java heap before the
    // renderer's render() ever runs (observed at DecoderInputBuffer.createReplacementByteBuffer).
    // Native memory for direct buffers is much larger on Android, so the same file fits.
    private val buffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)
    // Monotonically increasing ReadOrder for SRT events. libass deduplicates events that share
    // the same ReadOrder value, so every SRT chunk must get a unique counter. Reset on seek.
    private var srtReadOrder = 0
    private var fontsLoaded = false
    private var isSrtOrVtt = false

    override fun getName(): String = "LibassTextRenderer"

    override fun supportsFormat(format: Format): Int {
        val mimeType = format.sampleMimeType ?: return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        if (usagePref == "never") {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        }
        return if (mimeType == MimeTypes.TEXT_SSA || mimeType == "text/x-ssa" ||
            mimeType == MimeTypes.APPLICATION_SUBRIP || mimeType == MimeTypes.TEXT_VTT ||
            mimeType == MimeTypes.APPLICATION_TX3G || mimeType == "application/x-quicktime-tx3g" ||
            mimeType == MimeTypes.APPLICATION_TTML) {
            RendererCapabilities.create(C.FORMAT_HANDLED)
        } else {
            if (mimeType == "application/x-media3-cues") {
                // This means Media3's in-pipeline subtitle transcoding is still active.
                // Raw ASS bytes were decoded before reaching us — libass cannot process them.
                // Fix: ensure experimentalParseSubtitlesDuringExtraction(false) is set on MediaSourceFactory.
                Timber.e("subtitle: LibassTextRenderer got application/x-media3-cues — subtitle transcoding is active! libass will NOT work. Check MediaSourceFactory setup.")
            }
            RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        }
    }

    override fun onStreamChanged(
        formats: Array<Format>,
        startPositionUs: Long,
        offsetUs: Long,
        mediaPeriodId: MediaSource.MediaPeriodId
    ) {
        super.onStreamChanged(formats, startPositionUs, offsetUs, mediaPeriodId)
        val format = formats[0]
        val mimeType = format.sampleMimeType
        val language = format.language ?: "und"
        isSrtOrVtt = mimeType == MimeTypes.APPLICATION_SUBRIP || mimeType == MimeTypes.TEXT_VTT ||
            mimeType == MimeTypes.APPLICATION_TX3G || mimeType == "application/x-quicktime-tx3g" ||
            mimeType == MimeTypes.APPLICATION_TTML
        val initData = format.initializationData
        
        // Reset format state for the new stream
        inputFormatReceived = false
        srtReadOrder = 0
        dialogueFormatLine = initData.firstOrNull()?.toString(Charsets.UTF_8)?.takeIf { it.startsWith("Format:") }
        
        // Set default family based on language to avoid tofu
        val defaultFamily = when {
            language.startsWith("ar") -> "Noto Naskh Arabic"
            language.startsWith("zh") || language.startsWith("ja") || language.startsWith("ko") -> "Noto Sans CJK JP"
            else -> "Roboto"
        }

        Timber.i(
            "subtitle: LibassTextRenderer stream started mime=%s lang=%s initData=%d blocks sizes=%s defaultFamily=%s",
            format.sampleMimeType,
            format.language,
            initData.size,
            initData.map { it.size },
            defaultFamily
        )
        // Register embedded MKV fonts BEFORE setDefaultFamily() (which calls ass_set_fonts()
        // and builds libass's font selector index from library->fontdata).
        ensureFontsLoaded()
        libassRenderer.setDefaultFamily(defaultFamily)
        if (initData.isNotEmpty()) {
            val codecPrivate = buildCodecPrivate(initData)
            Timber.i(
                "subtitle: ASS codec private prepared %d bytes formatLine=%b headerBlocks=%d",
                codecPrivate.size,
                dialogueFormatLine != null,
                initData.size
            )
            libassRenderer.setTrackData(codecPrivate)
            inputFormatReceived = true
            onTrackInitialized()
        } else if (initData.isEmpty() && isSrtOrVtt) {
            // SRT/VTT tracks have no ASS header of their own. Synthesize a minimal one
            // so libass creates a valid track and processChunk() calls are not silently
            // dropped. ASS tracks fall through deliberately: sideloaded .ass files arrive
            // as a single full-file sample where initializationData is empty but the
            // first render() buffer contains [Script Info] + [V4+ Styles]. processFullAssFile
            // parses the real header and calls setTrackData() itself. Injecting a synthetic
            // header here would replace every real style (colors, fonts, PlayRes,
            // alignment, margins) with generic Arial 72 at 1920x1080 — the exact cause
            // of "anime subtitles render as plain white Arial, wrong position/size".
            if (!inputFormatReceived) {
                val syntheticHeader = buildSyntheticAssHeader()
                Timber.i("subtitle: SRT/VTT track — injecting synthetic ASS header (%d bytes, fontSize=%d)", syntheticHeader.size, srtFontSize)
                libassRenderer.setTrackData(syntheticHeader)
                inputFormatReceived = true
                onTrackInitialized()
            }
        } else if (initData.isEmpty()) {
            Timber.i("subtitle: ASS track with empty initData — deferring header; expecting full-file sample")
        }
    }

    override fun onPositionReset(positionUs: Long, joining: Boolean, isReset: Boolean) {
        super.onPositionReset(positionUs, joining, isReset)
        libassRenderer.clearCache()
        srtReadOrder = 0
    }

    private fun ensureFontsLoaded() {
        if (fontsLoaded) return
        fontsLoaded = true
        val fonts = runCatching { fontLoader?.invoke().orEmpty() }
            .onFailure { Timber.w(it, "subtitle: failed to load embedded ASS fonts") }
            .getOrDefault(emptyList())
        fonts.forEach { (name, data) ->
            libassRenderer.addFont(name, data)
        }
        Timber.i("subtitle: registered %d embedded ASS fonts", fonts.size)
    }

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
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
            // Full-typesetting anime tracks (e.g. JJK signs pass) can exceed 200 MB as a
            // single sideloaded sample. We must NOT copy that into a Java ByteArray —
            // that path OOMs the 512 MB app heap (seen at LibassTextRenderer.render:168).
            // Instead, peek 256 bytes to classify, then stream-parse the ByteBuffer
            // line-by-line. Peak heap stays around one line (tens of KB).
            val sampleStartMs = (buffer.timeUs - getStreamOffsetUs()) / 1000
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
                val bytes = try {
                    ByteArray(size).also { data.get(it) }
                } catch (e: OutOfMemoryError) {
                    Timber.e(e, "subtitle: OOM allocating %d bytes for SRT/VTT sample", size)
                    buffer.clear()
                    break
                }
                processFullSrtOrVttFile(bytes, sampleStartMs)
            } else {
                // Per-event chunk. Samples are small (a few KB at most).
                val bytes = ByteArray(size).also { data.get(it) }
                if (!inputFormatReceived) {
                    Timber.w("subtitle: ASS track stream missing header and not a full file — injecting synthetic fallback")
                    libassRenderer.setTrackData(buildSyntheticAssHeader())
                    inputFormatReceived = true
                    onTrackInitialized()
                }
                if (bytes.size <= 120) {
                    val hex = bytes.joinToString(" ") { "%02x".format(it.toInt() and 0xFF) }
                    val asc = bytes.joinToString("") { b ->
                        val v = b.toInt() and 0xFF
                        if (v in 0x20..0x7E) v.toChar().toString() else "."
                    }
                    Timber.d("subtitle: RAW chunk %d bytes hex=[%s] asc=[%s]", bytes.size, hex, asc)
                }
                processSingleChunk(bytes, sampleStartMs)
            }
            buffer.clear()
        }
    }

    /**
     * Minimal InputStream view over a ByteBuffer, so BufferedReader can stream-decode
     * UTF-8 from a huge Media3 sample without a full-file ByteArray copy.
     */
    private class ByteBufferInputStream(private val buf: java.nio.ByteBuffer) : java.io.InputStream() {
        override fun read(): Int {
            if (!buf.hasRemaining()) return -1
            return buf.get().toInt() and 0xFF
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (!buf.hasRemaining()) return -1
            val n = minOf(len, buf.remaining())
            buf.get(b, off, n)
            return n
        }
        override fun available(): Int = buf.remaining()
    }

    /**
     * Stream-parse a full-file ASS sample straight out of the Media3 DecoderInputBuffer
     * without materializing the whole file as a Java String. Dispatches each Dialogue
     * line as it is read. Works for multi-hundred-megabyte typesetting tracks that
     * the ByteArray path OOMs on.
     */
    private fun processFullAssFileStreaming(data: java.nio.ByteBuffer) {
        val reader = java.io.BufferedReader(
            java.io.InputStreamReader(ByteBufferInputStream(data), Charsets.UTF_8),
            16 * 1024,
        )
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
        val parsedDuration = parseDurationFromAssChunk(bytes)
        val isKaraoke = parsedDuration == null && hasKaraokeTags(normalizedBytes)
        val durationMs = parsedDuration
            ?: if (isKaraoke) 300_000L else 10_000L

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

    /**
     * A sideloaded ASS file arrives as one sample containing header + all Dialogue lines.
     * Split it: pass the script header to libass via setTrackData(), then dispatch each
     * Dialogue line as its own chunk with timestamps extracted from the file.
     */
    private fun processFullAssFile(bytes: ByteArray) {
        val text = String(bytes, Charsets.UTF_8)
        val eventsIdx = text.indexOf("[Events]", ignoreCase = true)
        if (eventsIdx < 0) {
            Timber.w("subtitle: full-file ASS has no [Events] section (%d bytes)", bytes.size)
            return
        }

        val eventsBlock = text.substring(eventsIdx)
        val lines = eventsBlock.lines()
        val formatLine = lines.firstOrNull { it.trimStart().startsWith("Format:", ignoreCase = true) }
        val fieldOrder = formatLine?.let(::parseEventFieldOrder) ?: DEFAULT_ASS_EVENT_FIELDS

        // Header = everything before [Events] + the Format line inside [Events].
        val headerBuilder = StringBuilder(text.substring(0, eventsIdx))
        headerBuilder.append("[Events]\n")
        if (formatLine != null) {
            headerBuilder.append(formatLine.trimEnd()).append('\n')
        } else {
            headerBuilder.append("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
        }
        if (!inputFormatReceived) {
            libassRenderer.setTrackData(headerBuilder.toString().toByteArray(Charsets.UTF_8))
            inputFormatReceived = true
            dialogueFormatLine = formatLine
            onTrackInitialized()
            Timber.i("subtitle: full-file ASS header loaded (%d bytes)", headerBuilder.length)
        }

        var dispatched = 0
        for (line in lines) {
            val trimmed = line.trimStart()
            if (!trimmed.startsWith("Dialogue:", ignoreCase = true)) continue
            val body = trimmed.substringAfter(':').trimStart()
            val chunk = assEventToChunk(body, fieldOrder) ?: continue
            val plainText = extractPlainText(chunk.body.toByteArray(Charsets.UTF_8))
            if (plainText.isNotBlank()) {
                onSubtitleText?.invoke(chunk.startMs, plainText)
            }
            if (displayEnabled) {
                libassRenderer.processChunk(
                    chunk.body.toByteArray(Charsets.UTF_8),
                    chunk.startMs,
                    chunk.durationMs,
                )
            }
            dispatched++
        }
        Timber.i("subtitle: full-file ASS dispatched %d events", dispatched)
    }

    private data class AssChunk(val body: String, val startMs: Long, val durationMs: Long)

    private fun parseEventFieldOrder(formatLine: String): List<String> {
        return formatLine.substringAfter(':').split(',').map { it.trim() }
    }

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

        // Libass chunk format: ReadOrder,Layer,Style,Name,MarginL,MarginR,MarginV,Effect,Text
        val layer = get("Layer") ?: "0"
        val style = get("Style") ?: "Default"
        val name = get("Name") ?: ""
        val marginL = get("MarginL") ?: "0"
        val marginR = get("MarginR") ?: "0"
        val marginV = get("MarginV") ?: "0"
        val effect = get("Effect") ?: ""
        val textField = fields.drop(fieldOrder.indexOfFirst { it.equals("Text", ignoreCase = true) })
            .joinToString(",")

        val readOrder = srtReadOrder++
        val body = "$readOrder,$layer,$style,$name,$marginL,$marginR,$marginV,$effect,$textField"
        return AssChunk(body, startMs, durationMs)
    }

    /** Parses `H:MM:SS.cc` (ASS timestamp) into milliseconds. */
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

    private fun isFullSrtOrVttFile(bytes: ByteArray): Boolean {
        return SrtOrVttSampleParser.looksLikeFile(bytes)
    }

    /**
     * Explode a full-file SRT or VTT sample into ASS Dialogue chunks. The synthetic ASS header
     * set in onStreamChanged() provides the styling context, so each cue is emitted as a
     * standard dialogue chunk that libass can render.
     *
     * Media3 rewrites embedded Matroska SubRip/WebVTT timestamps to be relative to each
     * sample (normally starting at zero); [sampleStartMs] carries the real presentation
     * timestamp. A side-loaded full file is delivered at sample time zero, so applying the
     * same translation preserves its absolute timestamps.
     */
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

    private companion object {
        val DEFAULT_ASS_EVENT_FIELDS = listOf(
            "Layer", "Start", "End", "Style", "Name",
            "MarginL", "MarginR", "MarginV", "Effect", "Text",
        )
    }

    /**
     * Extracts plain human-readable text from a normalised ASS event body.
     * The normalised format is: ReadOrder,Layer,Style,Name,MarginL,MarginR,MarginV,Effect,Text
     * (9 comma-delimited fields; the last field may itself contain commas).
     */
    private fun extractPlainText(normalized: ByteArray): String {
        val raw = String(normalized, Charsets.UTF_8)
        val parts = raw.split(",", limit = 9)
        val textField = if (parts.size >= 9) parts[8] else raw
        return textField
            .replace(Regex("\\{[^}]*\\}"), "") // strip ASS override codes e.g. {\i1}
            .replace("\\N", " ")               // ASS hard line-break
            .replace("\\n", " ")               // ASS soft line-break
            .trim()
    }

    /**
     * Minimal ASS script header for SRT/VTT tracks that have no codec private data.
     * Required so ass_new_track produces a valid track; without this ctx->track stays NULL
     * and every ass_process_chunk call is silently dropped.
     *
     * Alignment 2 = bottom-center (standard subtitle position).
     * PlayRes matches common 1080p so font sizes scale correctly.
     */
    private fun buildSyntheticAssHeader(): ByteArray = """
        [Script Info]
        ScriptType: v4.00+
        PlayResX: 1920
        PlayResY: 1080
        WrapStyle: 0

        [V4+ Styles]
        Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
        Style: Default,Arial,$srtFontSize,&H00FFFFFF,&H000000FF,&H00000000,&H80000000,-1,0,0,0,100,100,0,0,1,2.5,1.5,2,10,10,40,1

        [Events]
        Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
    """.trimIndent().toByteArray(Charsets.UTF_8)

    private fun buildCodecPrivate(initializationData: List<ByteArray>): ByteArray {
        if (initializationData.size == 1) {
            return initializationData[0]
        }
        val formatLine = initializationData[0].toString(Charsets.UTF_8)
        val header = initializationData[1].toString(Charsets.UTF_8)
        if (!formatLine.startsWith("Format:")) {
            return initializationData[1]
        }

        val normalizedHeader = header.replace("\r\n", "\n")
        val mergedHeader = when {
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
        // Strict zlib header check: first byte must be 0x78 AND second byte must
        // have CM=8 (deflate) and a valid compression level. The CMF/FLG checksum
        // alone is not specific enough — ASCII byte pairs like "xX" or "0 " can
        // satisfy (CMF*256+FLG)%31==0 and feed garbage into the Inflater.
        if (b0 != 0x78 || (b0 * 256 + b1) % 31 != 0) return bytes
        // b1 low-5 bits = FCHECK (already validated), bit 5 = FDICT, bits 6-7 = FLEVEL.
        // For raw ASCII text starting with '0,' etc., b0 ≠ 0x78, so those don't get here.
        // Additional sanity: if FDICT=1 we don't support external dictionaries — bail.
        if ((b1 and 0x20) != 0) return bytes
        return try {
            val inflater = java.util.zip.Inflater()
            inflater.setInput(bytes)
            val out = java.io.ByteArrayOutputStream()
            val tmp = ByteArray(8192)
            while (!inflater.finished()) {
                val n = inflater.inflate(tmp)
                if (n <= 0) break
                out.write(tmp, 0, n)
            }
            val finished = inflater.finished()
            val remaining = inflater.remaining
            inflater.end()
            // Accept output even when finished()==false: some MKV encoders omit
            // the Adler32 trailer, so Inflater reports not-finished even after
            // successfully decoding a BFINAL deflate block. The downstream
            // UTF-8 validity filter rejects garbage output, so trusting the
            // partial result here is safe.
            if (out.size() > 0) {
                if (!finished) {
                    Timber.d(
                        "subtitle: zlib decompressed %d→%d bytes (no trailer, remaining=%d)",
                        bytes.size, out.size(), remaining,
                    )
                } else {
                    Timber.d("subtitle: zlib decompressed %d→%d bytes", bytes.size, out.size())
                }
                out.toByteArray()
            } else {
                val preview = bytes.take(32).joinToString(" ") { "%02x".format(it.toInt() and 0xFF) }
                Timber.w(
                    "subtitle: zlib produced zero output %d bytes finished=%b remaining=%d head=%s",
                    bytes.size, finished, remaining, preview,
                )
                bytes
            }
        } catch (e: Exception) {
            val preview = bytes.take(32).joinToString(" ") { "%02x".format(it.toInt() and 0xFF) }
            Timber.w(e, "subtitle: zlib decompression failed head=%s", preview)
            bytes
        }
    }

    /**
     * Returns true when the chunk text contains karaoke override tags (\k, \kf, \ko, \K).
     * Karaoke lines in OP/ED intros can span 30–180 s; they need a much longer duration
     * fallback than regular dialogue to avoid expiring mid-song.
     */
    private fun hasKaraokeTags(bytes: ByteArray): Boolean {
        val text = String(bytes, Charsets.UTF_8)
        return Regex("""\\[kK][fo]?""").containsMatchIn(text)
    }

    /**
     * ASS chunks from ExoPlayer/MKV demux contain the dialogue line text, which for
     * full-format lines includes embedded Start/End timestamps. When present, the duration
     * is derived from them so ass_process_chunk receives the correct active window and
     * does not render overlapping events.
     */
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
        val match = Regex("""^(\d+):(\d{2}):(\d{2})[:.，,](\d{2,3})$""").matchEntire(value)
            ?: return null
        val h = match.groupValues[1].toLong()
        val m = match.groupValues[2].toLong()
        val s = match.groupValues[3].toLong()
        val fractionalMs = match.groupValues[4].let {
            if (it.length == 2) it.toLong() * 10 else it.toLong()
        }
        return h * 3600_000 + m * 60_000 + s * 1000 + fractionalMs
    }

    /**
     * Strips the SRT index number and timestamp arrow line from a raw SRT/VTT block,
     * converts HTML inline tags to ASS override codes, and returns only the subtitle text.
     *
     * SRT block example:
     *   "1\n00:00:01,000 --> 00:00:03,000\n* dramatic music *"
     * VTT block example (no index, dot separator):
     *   "00:00:01.000 --> 00:00:03.000\nHello world"
     */
    private fun parseSrtOrVttText(raw: String): String {
        val lines = raw.trim().lines()
        val textLines = lines.filter { line ->
            val trimmed = line.trim()
            // Drop pure-integer index line
            if (trimmed.all { it.isDigit() } && trimmed.isNotEmpty()) return@filter false
            // Drop SRT/VTT timestamp arrow line: contains " --> "
            if (trimmed.contains(" --> ")) return@filter false
            true
        }
        val joined = textLines.joinToString("\n").trim()
        return convertHtmlToAss(joined)
    }

    /** Converts common HTML inline tags to ASS override codes. */
    private fun convertHtmlToAss(text: String): String {
        return text
            .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\\N")
            .replace(Regex("<i>", RegexOption.IGNORE_CASE), "{\\i1}")
            .replace(Regex("</i>", RegexOption.IGNORE_CASE), "{\\i0}")
            .replace(Regex("<b>", RegexOption.IGNORE_CASE), "{\\b1}")
            .replace(Regex("</b>", RegexOption.IGNORE_CASE), "{\\b0}")
            .replace(Regex("<u>", RegexOption.IGNORE_CASE), "{\\u1}")
            .replace(Regex("</u>", RegexOption.IGNORE_CASE), "{\\u0}")
            // Strip any remaining unknown HTML tags
            .replace(Regex("<[^>]+>"), "")
    }

    private fun normalizeAssChunkForLibass(bytes: ByteArray): ByteArray {
        if (isSrtOrVtt) {
            val text = String(bytes, Charsets.UTF_8)
            val cleanText = parseSrtOrVttText(text)
            // Matroska block format: ReadOrder, Layer, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            return "${srtReadOrder++},0,Default,,0,0,0,,$cleanText".toByteArray(Charsets.UTF_8)
        }

        // Media3 with experimentalParseSubtitlesDuringExtraction(false) prepends
        // "Dialogue: Start,End," to the raw Matroska block. The raw Matroska ASS block
        // already contains 9 fields: ReadOrder, Layer, Style, Name, MarginL, MarginR,
        // MarginV, Effect, Text — exactly what ass_process_chunk expects.
        // We strip "Dialogue: Start,End," and pass the raw block through as-is.
        val payloadBytes: ByteArray
        if (bytes.size >= 9 &&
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
            
            val rawBlock = bytes.copyOfRange(bodyOffset, bytes.size)
            // Raw MKV block already has ReadOrder — do NOT prepend another one.
            payloadBytes = zlibDecompressIfNeeded(rawBlock)
        } else {
            // No "Dialogue:" prefix — raw MKV event block (9 fields including ReadOrder).
            // Do not prepend ReadOrder since it's already there.
            payloadBytes = zlibDecompressIfNeeded(bytes)
        }

        val text = String(payloadBytes, Charsets.UTF_8)
        
        // Debug: log the first 100 chars of the normalized SSA chunk
        if (!isSrtOrVtt) {
            val preview = text.take(100).replace("\n", "\\N")
            val commaCount = text.count { it == ',' }
            Timber.d("subtitle: SSA chunk normalized: fields=${commaCount + 1} text=[$preview]")
        }

        // Discard binary/corrupt content. UTF-8 replacement chars (U+FFFD) appear when binary
        // bytes survived intact after a failed decompression — sending them to libass produces
        // random white-text artifacts.
        if (text.any { it == '\uFFFD' || it.code < 0x09 || it.code in 0x0E..0x1F }) {
            Timber.w("subtitle: discarding binary/corrupt chunk (%d bytes)", payloadBytes.size)
            return ByteArray(0)
        }

        return replaceReadOrder(text)
    }

    private fun replaceReadOrder(block: String): ByteArray {
        val firstComma = block.indexOf(',')
        if (firstComma < 0) return ByteArray(0)
        val normalized = "${srtReadOrder++},${block.substring(firstComma + 1)}"
        return normalized.toByteArray(Charsets.UTF_8)
    }

    override fun isReady(): Boolean = true
    override fun isEnded(): Boolean = false
}

/**
 * Pure parser for both side-loaded subtitle files and Media3's sample-relative Matroska
 * SubRip/WebVTT payloads. Kept independent from the renderer so timestamp behavior can be
 * covered by local JVM tests.
 */
internal object SrtOrVttSampleParser {
    internal data class Cue(
        val startMs: Long,
        val endMs: Long,
        val text: String,
    )

    private const val TIMESTAMP_PATTERN =
        """(?:\d+:\d{2}:\d{2}|\d{1,2}:\d{2})[.,]\d{1,3}"""
    private val timingLineRegex = Regex(
        """^\s*($TIMESTAMP_PATTERN)\s*-->\s*($TIMESTAMP_PATTERN)(?:\s+.*)?\s*$""",
    )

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
                val body = lines.subList(lineIndex + 1, payloadEnd)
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

    private fun decode(bytes: ByteArray): String {
        return String(bytes, Charsets.UTF_8)
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
    }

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

        val milliseconds = clockAndFraction[1]
            .padEnd(3, '0')
            .take(3)
            .toLongOrNull()
            ?: return null
        return hours * 3_600_000 + minutes * 60_000 + seconds * 1_000 + milliseconds
    }
}
