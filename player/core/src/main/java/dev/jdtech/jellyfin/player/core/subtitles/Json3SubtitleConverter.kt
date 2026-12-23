package dev.jdtech.jellyfin.player.core.subtitles

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Clean-room bounded JSON3 subtitle converter (`<= 5 MiB`, `<= 16` JSON nesting depth, `<= 20,000` cues).
 *
 * Outputs `MimeTypes.TEXT_SSA` (ASS with minimal `[Script Info]` + `[V4+ Styles]`) when `activeLibass == true`
 * and `MimeTypes.TEXT_VTT` otherwise.
 */
object Json3SubtitleConverter {
    const val MAX_INPUT_BYTES = 5 * 1024 * 1024
    const val MAX_JSON_DEPTH = 16
    const val MAX_CUES = 20_000

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    data class ConversionResult(
        val mimeType: String,
        val text: String,
        val cueCount: Int,
    )

    fun convert(rawJson3Bytes: ByteArray, activeLibass: Boolean): ConversionResult {
        if (rawJson3Bytes.size > MAX_INPUT_BYTES) {
            throw IOException("JSON3 subtitle exceeds $MAX_INPUT_BYTES byte cap")
        }
        val rawText = String(rawJson3Bytes, Charsets.UTF_8)
        checkDepth(rawText, MAX_JSON_DEPTH)
        val root = json.parseToJsonElement(rawText) as? JsonObject
            ?: throw IOException("JSON3 root must be a JSON object")
        val events = root["events"] as? JsonArray ?: JsonArray(emptyList())

        val cues = mutableListOf<Cue>()
        for (elem in events) {
            if (cues.size >= MAX_CUES) break
            val ev = elem as? JsonObject ?: continue
            val tStartMs = ev["tStartMs"]?.jsonPrimitive?.longOrNull ?: continue
            val dDurationMs = (ev["dDurationMs"]?.jsonPrimitive?.longOrNull ?: 3_000L).coerceAtLeast(100L)
            val segs = ev["segs"] as? JsonArray ?: continue
            val text = buildString {
                for (segElem in segs) {
                    val segObj = segElem as? JsonObject ?: continue
                    val utf8 = segObj["utf8"]?.jsonPrimitive?.contentOrNull ?: continue
                    append(utf8)
                }
            }.trim()
            if (text.isEmpty()) continue
            cues += Cue(
                startMs = tStartMs.coerceAtLeast(0L),
                endMs = (tStartMs + dDurationMs).coerceAtLeast(tStartMs + 100L),
                text = text,
            )
        }

        return if (activeLibass) {
            ConversionResult(
                mimeType = MimeTypes.TEXT_SSA,
                text = renderAss(cues),
                cueCount = cues.size,
            )
        } else {
            ConversionResult(
                mimeType = MimeTypes.TEXT_VTT,
                text = renderVtt(cues),
                cueCount = cues.size,
            )
        }
    }

    private data class Cue(val startMs: Long, val endMs: Long, val text: String)

    private fun renderAss(cues: List<Cue>): String = buildString {
        appendLine("[Script Info]")
        appendLine("ScriptType: v4.00+")
        appendLine("PlayResX: 1920")
        appendLine("PlayResY: 1080")
        appendLine("ScaledBorderAndShadow: yes")
        appendLine()
        appendLine("[V4+ Styles]")
        appendLine("Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding")
        appendLine("Style: Default,Roboto,54,&H00FFFFFF,&H000000FF,&H00000000,&H80000000,0,0,0,0,100,100,0,0,1,2.5,1,2,40,40,48,1")
        appendLine()
        appendLine("[Events]")
        appendLine("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text")
        for (cue in cues) {
            val escaped = cue.text
                .replace("\\", "\\\\")
                .replace("{", "\\{")
                .replace("}", "\\}")
                .replace("\r\n", "\\N")
                .replace("\n", "\\N")
            appendLine("Dialogue: 0,${formatAssTime(cue.startMs)},${formatAssTime(cue.endMs)},Default,,0,0,0,,$escaped")
        }
    }

    private fun renderVtt(cues: List<Cue>): String = buildString {
        appendLine("WEBVTT")
        appendLine()
        for (cue in cues) {
            appendLine("${formatVttTime(cue.startMs)} --> ${formatVttTime(cue.endMs)}")
            appendLine(cue.text.replace("\r\n", "\n"))
            appendLine()
        }
    }

    private fun formatAssTime(ms: Long): String {
        val totalCs = (ms / 10L).coerceAtLeast(0L)
        val cs = totalCs % 100
        val totalSec = totalCs / 100
        val sec = totalSec % 60
        val totalMin = totalSec / 60
        val min = totalMin % 60
        val hr = totalMin / 60
        return "%d:%02d:%02d.%02d".format(hr, min, sec, cs)
    }

    private fun formatVttTime(ms: Long): String {
        val clamped = ms.coerceAtLeast(0L)
        val millis = clamped % 1000
        val totalSec = clamped / 1000
        val sec = totalSec % 60
        val totalMin = totalSec / 60
        val min = totalMin % 60
        val hr = totalMin / 60
        return "%02d:%02d:%02d.%03d".format(hr, min, sec, millis)
    }

    private fun checkDepth(raw: String, maxDepth: Int) {
        var depth = 0
        var inString = false
        var escaped = false
        for (ch in raw) {
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{', '[' -> {
                    depth++
                    if (depth > maxDepth) {
                        throw IOException("JSON3 nesting depth exceeds $maxDepth")
                    }
                }
                '}', ']' -> depth = (depth - 1).coerceAtLeast(0)
            }
        }
    }

    /**
     * Lazy Media3 [DataSource] decorator that downloads and converts a JSON3 subtitle URL
     * on-demand only when Media3 actually opens that subtitle track.
     */
    @UnstableApi
    class LazyJson3DataSource(
        private val upstream: DataSource,
        private val activeLibass: Boolean,
    ) : BaseDataSource(/* isNetwork = */ true) {
        private var convertedBytes: ByteArray? = null
        private var readPosition = 0
        private var openedUri: Uri? = null

        override fun open(dataSpec: DataSpec): Long {
            transferInitializing(dataSpec)
            openedUri = dataSpec.uri
            val rawOut = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            try {
                upstream.open(dataSpec)
                var total = 0
                while (true) {
                    val n = upstream.read(buf, 0, buf.size)
                    if (n == C.RESULT_END_OF_INPUT) break
                    total += n
                    if (total > MAX_INPUT_BYTES) {
                        throw IOException("JSON3 subtitle exceeds $MAX_INPUT_BYTES byte cap")
                    }
                    rawOut.write(buf, 0, n)
                }
            } finally {
                runCatching { upstream.close() }
            }
            val result = convert(rawOut.toByteArray(), activeLibass)
            val bytes = result.text.toByteArray(Charsets.UTF_8)
            convertedBytes = bytes
            readPosition = dataSpec.position.toInt().coerceIn(0, bytes.size)
            transferStarted(dataSpec)
            return (bytes.size - readPosition).toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val data = convertedBytes ?: return C.RESULT_END_OF_INPUT
            val remaining = data.size - readPosition
            if (remaining <= 0) return C.RESULT_END_OF_INPUT
            val toRead = minOf(length, remaining)
            System.arraycopy(data, readPosition, buffer, offset, toRead)
            readPosition += toRead
            bytesTransferred(toRead)
            return toRead
        }

        override fun getUri(): Uri? = openedUri

        override fun close() {
            if (convertedBytes != null) {
                convertedBytes = null
                transferEnded()
            }
            openedUri = null
        }

        class Factory(
            private val upstreamFactory: DataSource.Factory,
            private val activeLibass: Boolean,
        ) : DataSource.Factory {
            override fun createDataSource(): DataSource =
                LazyJson3DataSource(upstreamFactory.createDataSource(), activeLibass)
        }
    }
}
