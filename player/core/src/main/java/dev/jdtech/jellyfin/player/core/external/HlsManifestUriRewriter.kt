package dev.jdtech.jellyfin.player.core.external

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Resolves relative URIs inside inline `HLSManifestRawSource` M3U8 playlists against `baseUrl`
 * (`#EXT-X-KEY`, `#EXT-X-MAP`, `#EXT-X-MEDIA`, `#EXT-X-I-FRAME-STREAM-INF`, and segment/variant lines)
 * so Media3 can load the playlist via its built-in `ByteArrayDataSource`.
 */
object HlsManifestUriRewriter {
    private val URI_ATTR_REGEX = Regex("""URI="([^"]+)"""")
    private val TAGS_WITH_URI = listOf(
        "#EXT-X-KEY:",
        "#EXT-X-MAP:",
        "#EXT-X-MEDIA:",
        "#EXT-X-I-FRAME-STREAM-INF:",
        "#EXT-X-SESSION-KEY:",
    )

    fun rewrite(manifestText: String, baseUrl: String?): String {
        val base = baseUrl?.trim()?.toHttpUrlOrNull() ?: return manifestText
        return manifestText.lineSequence().joinToString("\n") { rawLine ->
            val trimmed = rawLine.trim()
            when {
                trimmed.isEmpty() -> rawLine
                trimmed.startsWith("#") -> {
                    if (TAGS_WITH_URI.any { trimmed.startsWith(it, ignoreCase = true) }) {
                        URI_ATTR_REGEX.replace(rawLine) { m ->
                            val rawUri = m.groupValues[1]
                            val resolved = resolveUri(base, rawUri)
                            """URI="$resolved""""
                        }
                    } else {
                        rawLine
                    }
                }
                else -> resolveUri(base, trimmed)
            }
        }
    }

    private fun resolveUri(base: okhttp3.HttpUrl, rawUri: String): String {
        if (rawUri.startsWith("http://", ignoreCase = true) ||
            rawUri.startsWith("https://", ignoreCase = true) ||
            rawUri.startsWith("data:", ignoreCase = true)
        ) {
            return rawUri
        }
        return base.resolve(rawUri)?.toString() ?: rawUri
    }
}
