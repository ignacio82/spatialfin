package dev.jdtech.jellyfin.player.core.subtitles

import androidx.annotation.OptIn
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.text.TextRenderer
import dev.jdtech.jellyfin.player.core.FallbackTextRenderer
import java.util.UUID

/**
 * Parsed Jellyfin item/mediaSource reference extracted from an inbound FCast stream URL.
 */
data class JellyfinVideoUrlRef(
    val itemId: UUID,
    val mediaSourceId: String?,
)

/**
 * Composable subtitle renderer setup shared across XR, Beam, TV, and both FCast hosts.
 *
 * Derives one synchronous [libassEnabled] boolean before ExoPlayer construction so extraction
 * transcoding (`parseSubtitlesDuringExtraction = !libassEnabled`), [LibassTextRenderer], and
 * [FallbackTextRenderer] stay consistent even if `libass_jni.so` is absent or ABI-mismatched.
 */
@UnstableApi
object SubtitleRendererFactory {

    private val jellyfinVideoPathRegex =
        Regex("""/Videos/([0-9a-fA-F-]{32,36})/""", RegexOption.IGNORE_CASE)
    private val mediaSourceIdQueryRegex =
        Regex("""[?&]MediaSourceId=([^&]+)""", RegexOption.IGNORE_CASE)

    fun isLibassEnabled(usagePref: String): Boolean =
        usagePref != "never" && LibassRenderer.isAvailable()

    /**
     * Installs [LibassTextRenderer] (when [libassRenderer] is non-null and [usagePref] != `"never"`)
     * and wraps every default Media3 [TextRenderer] in [out] with [FallbackTextRenderer] gated by
     * `excludeLibassFormats = (libassRenderer != null && usagePref != "never")`.
     *
     * Call after `super.buildTextRenderers(...)` has added Media3's default [TextRenderer]s.
     */
    @OptIn(ExperimentalApi::class)
    fun wrapAndInstallTextRenderers(
        out: ArrayList<Renderer>,
        libassRenderer: LibassRenderer?,
        usagePref: String,
        styleConfig: SubtitleStyleConfig = SubtitleStyleConfig(),
        subtitleOffsetMsProvider: () -> Long = { 0L },
        onTrackInitialized: () -> Unit = {},
        onTrackLocaleChanged: ((defaultFamily: String, languageTag: String) -> Unit)? = null,
        activeMediaIdProvider: (() -> String?)? = null,
        onSubtitleText: ((Long, String) -> Unit)? = null,
    ): LibassTextRenderer? {
        val libassActive = libassRenderer != null && usagePref != "never"
        var createdLibassTextRenderer: LibassTextRenderer? = null
        if (libassActive && libassRenderer != null) {
            createdLibassTextRenderer =
                LibassTextRenderer(
                    libassRenderer = libassRenderer,
                    onTrackInitialized = onTrackInitialized,
                    usagePref = usagePref,
                    styleConfig = styleConfig,
                    onTrackLocaleChanged = onTrackLocaleChanged,
                    activeMediaIdProvider = activeMediaIdProvider,
                ).also { renderer ->
                    renderer.onSubtitleText = onSubtitleText
                    out.add(0, renderer)
                }
        }

        for (index in out.indices) {
            val renderer = out[index]
            if (renderer is TextRenderer) {
                renderer.experimentalSetLegacyDecodingEnabled(true)
                out[index] =
                    FallbackTextRenderer(
                        delegate = renderer,
                        subtitleOffsetMsProvider = subtitleOffsetMsProvider,
                        excludeLibassFormats = libassActive,
                    )
            }
        }
        return createdLibassTextRenderer
    }

    /** Case-insensitive parser for Jellyfin `/Videos/<uuid>/...` FCast stream URLs. */
    fun parseJellyfinVideoUrl(url: String?): JellyfinVideoUrlRef? {
        if (url.isNullOrBlank()) return null
        val match = jellyfinVideoPathRegex.find(url) ?: return null
        val rawId = match.groupValues[1]
        val uuid = parseCompactOrStandardUuid(rawId) ?: return null
        val sourceId = mediaSourceIdQueryRegex.find(url)?.groupValues?.getOrNull(1)
        return JellyfinVideoUrlRef(itemId = uuid, mediaSourceId = sourceId)
    }

    private fun parseCompactOrStandardUuid(raw: String): UUID? {
        return runCatching {
            if (raw.length == 32 && !raw.contains('-')) {
                val dashed =
                    "${raw.substring(0, 8)}-${raw.substring(8, 12)}-${raw.substring(12, 16)}-${raw.substring(16, 20)}-${raw.substring(20, 32)}"
                UUID.fromString(dashed)
            } else {
                UUID.fromString(raw)
            }
        }.getOrNull()
    }
}
