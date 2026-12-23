package dev.jdtech.jellyfin.player.core.external

import dev.jdtech.jellyfin.plugins.contract.PluginAudioSource
import dev.jdtech.jellyfin.plugins.contract.PluginVideoSource

/**
 * Compiles `VideoUrlRangeSource` and `AudioUrlRangeSource` lists into a static in-memory
 * DASH MPD manifest for Media3 `DashMediaSource` native ABR and track switching.
 *
 * Groups `AdaptationSet`s by `(trackType, containerMimeType, codecFamily, language, colorProfile)`
 * so incompatible codecs (e.g. `avc1` + `av01` in `video/mp4`, or SDR + HDR10) are never mixed
 * in the same AdaptationSet. Returns `null` when duration <= 0, live, or ranges are malformed
 * so callers fall back cleanly to `MergingMediaSource`.
 */
object SyntheticDashMpdCompiler {

    private data class AdaptationGroupKey(
        val trackType: String,
        val mimeType: String,
        val codecFamily: String,
        val language: String,
        val colorProfile: String,
    )

    fun compileOrNull(
        durationSeconds: Long,
        isLive: Boolean,
        videoSources: List<PluginVideoSource.UrlRange>,
        audioSources: List<PluginAudioSource.UrlRange>,
    ): String? {
        if (isLive || durationSeconds <= 0L) return null
        val validVideos = videoSources.filter { isValidRange(it.url, it.initStart, it.initEnd, it.indexStart, it.indexEnd) }
        val validAudios = audioSources.filter { isValidRange(it.url, it.initStart, it.initEnd, it.indexStart, it.indexEnd) }
        if (validVideos.isEmpty() && validAudios.isEmpty()) return null

        val sb = StringBuilder(2048)
        sb.append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
        sb.append(
            """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT${durationSeconds}S" minBufferTime="PT2S" profiles="urn:mpeg:dash:profile:isoff-on-demand:2011">""",
        ).append('\n')
        sb.append("""  <Period id="0" start="PT0S">""").append('\n')

        var adaptationId = 0
        var repId = 0

        val videoGroups = validVideos.groupBy { src ->
            val mime = normalizeVideoMime(src.container)
            val codec = resolveCodec(src.codec, mime)
            AdaptationGroupKey(
                trackType = "video",
                mimeType = mime,
                codecFamily = codecFamily(codec),
                language = src.language?.trim()?.lowercase().orEmpty(),
                colorProfile = src.colorProfile?.trim()?.lowercase().orEmpty().ifEmpty { "sdr" },
            )
        }
        for ((key, reps) in videoGroups) {
            val langAttr = if (key.language.isNotEmpty()) """ lang="${escapeXml(key.language)}"""" else ""
            sb.append("""    <AdaptationSet id="${adaptationId++}" contentType="video" mimeType="${escapeXml(key.mimeType)}"$langAttr segmentAlignment="true">""").append('\n')
            for (src in reps) {
                val codec = resolveCodec(src.codec, key.mimeType)
                val bw = (src.bitrate ?: 2_000_000).coerceAtLeast(100_000)
                val wAttr = src.width?.takeIf { it > 0 }?.let { """ width="$it"""" }.orEmpty()
                val hAttr = src.height?.takeIf { it > 0 }?.let { """ height="$it"""" }.orEmpty()
                sb.append("""      <Representation id="v${repId++}" codecs="${escapeXml(codec)}" bandwidth="$bw"$wAttr$hAttr>""").append('\n')
                sb.append("""        <BaseURL>${escapeXml(src.url)}</BaseURL>""").append('\n')
                sb.append("""        <SegmentBase indexRange="${src.indexStart}-${src.indexEnd}">""").append('\n')
                sb.append("""          <Initialization range="${src.initStart}-${src.initEnd}"/>""").append('\n')
                sb.append("""        </SegmentBase>""").append('\n')
                sb.append("""      </Representation>""").append('\n')
            }
            sb.append("""    </AdaptationSet>""").append('\n')
        }

        val audioGroups = validAudios.groupBy { src ->
            val mime = normalizeAudioMime(src.container)
            val codec = resolveCodec(src.codec, mime)
            AdaptationGroupKey(
                trackType = "audio",
                mimeType = mime,
                codecFamily = codecFamily(codec),
                language = src.language?.trim()?.lowercase().orEmpty(),
                colorProfile = "",
            )
        }
        for ((key, reps) in audioGroups) {
            val langAttr = if (key.language.isNotEmpty()) """ lang="${escapeXml(key.language)}"""" else ""
            sb.append("""    <AdaptationSet id="${adaptationId++}" contentType="audio" mimeType="${escapeXml(key.mimeType)}"$langAttr segmentAlignment="true">""").append('\n')
            for (src in reps) {
                val codec = resolveCodec(src.codec, key.mimeType)
                val bw = (src.bitrate ?: 128_000).coerceAtLeast(32_000)
                sb.append("""      <Representation id="a${repId++}" codecs="${escapeXml(codec)}" bandwidth="$bw">""").append('\n')
                sb.append("""        <BaseURL>${escapeXml(src.url)}</BaseURL>""").append('\n')
                sb.append("""        <SegmentBase indexRange="${src.indexStart}-${src.indexEnd}">""").append('\n')
                sb.append("""          <Initialization range="${src.initStart}-${src.initEnd}"/>""").append('\n')
                sb.append("""        </SegmentBase>""").append('\n')
                sb.append("""      </Representation>""").append('\n')
            }
            sb.append("""    </AdaptationSet>""").append('\n')
        }

        sb.append("""  </Period>""").append('\n')
        sb.append("""</MPD>""")
        return sb.toString()
    }

    private fun isValidRange(url: String, initStart: Long, initEnd: Long, indexStart: Long, indexEnd: Long): Boolean =
        url.isNotBlank() &&
            initStart >= 0L &&
            initEnd > initStart &&
            indexStart >= 0L &&
            indexEnd > indexStart

    internal fun normalizeVideoMime(raw: String?): String {
        val m = raw?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        return when {
            m.contains("webm") -> "video/webm"
            m.startsWith("video/") -> m
            else -> "video/mp4"
        }
    }

    internal fun normalizeAudioMime(raw: String?): String {
        val m = raw?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        return when {
            m.contains("webm") -> "audio/webm"
            m.startsWith("audio/") -> m
            else -> "audio/mp4"
        }
    }

    internal fun resolveCodec(rawCodec: String?, mimeType: String): String {
        val cleaned = rawCodec?.trim()?.takeIf { it.isNotEmpty() }
        if (cleaned != null) return cleaned
        return when (mimeType) {
            "video/mp4" -> "avc1.640028"
            "audio/mp4" -> "mp4a.40.2"
            "video/webm" -> "vp9"
            "audio/webm" -> "opus"
            else -> if (mimeType.startsWith("audio/")) "mp4a.40.2" else "avc1.640028"
        }
    }

    internal fun codecFamily(codec: String): String {
        val lower = codec.trim().lowercase()
        return lower.substringBefore('.').ifEmpty { lower }
    }

    internal fun escapeXml(raw: String): String =
        buildString(raw.length) {
            for (ch in raw) {
                when (ch) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&apos;")
                    else -> append(ch)
                }
            }
        }
}
