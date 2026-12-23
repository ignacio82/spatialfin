package dev.jdtech.jellyfin.plugins.contract

import androidx.core.net.toUri
import dev.jdtech.jellyfin.models.Rating
import dev.jdtech.jellyfin.models.SpatialFinChapter
import dev.jdtech.jellyfin.models.SpatialFinImages
import dev.jdtech.jellyfin.models.SpatialFinItem
import dev.jdtech.jellyfin.models.SpatialFinSource
import dev.jdtech.jellyfin.models.SpatialFinSourceType
import java.util.UUID
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Typed Coil image model carrying per-plugin SSRF policy across `:main` and `:xrplayer`. */
@Serializable
data class PluginImageModel(
    val pluginId: String,
    val url: String,
    val allowLanAccess: Boolean = false,
)

@Serializable
data class PluginRequestModifier(
    val allowByteSkip: Boolean = false,
    val byteSkip: Int = 0,
    val headers: Map<String, String> = emptyMap(),
)

@Serializable
sealed class PluginVideoSource {
    abstract val name: String
    abstract val url: String
    abstract val width: Int?
    abstract val height: Int?
    abstract val bitrate: Int?
    abstract val duration: Long?
    abstract val container: String?
    abstract val codec: String?
    abstract val language: String?
    abstract val useAuth: Boolean
    abstract val requestModifier: PluginRequestModifier?

    @Serializable
    @SerialName("url")
    data class Url(
        override val name: String = "",
        override val url: String,
        override val width: Int? = null,
        override val height: Int? = null,
        override val bitrate: Int? = null,
        override val duration: Long? = null,
        override val container: String? = null,
        override val codec: String? = null,
        override val language: String? = null,
        override val useAuth: Boolean = false,
        override val requestModifier: PluginRequestModifier? = null,
    ) : PluginVideoSource()

    @Serializable
    @SerialName("url_range")
    data class UrlRange(
        override val name: String = "",
        override val url: String,
        val initStart: Long,
        val initEnd: Long,
        val indexStart: Long,
        val indexEnd: Long,
        override val width: Int? = null,
        override val height: Int? = null,
        override val bitrate: Int? = null,
        override val duration: Long? = null,
        override val container: String? = null,
        override val codec: String? = null,
        override val language: String? = null,
        val colorProfile: String? = null,
        override val useAuth: Boolean = false,
        override val requestModifier: PluginRequestModifier? = null,
    ) : PluginVideoSource()

    @Serializable
    @SerialName("dash_raw")
    data class DashManifestRaw(
        override val name: String = "",
        override val url: String = "",
        val manifestXml: String,
        override val width: Int? = null,
        override val height: Int? = null,
        override val bitrate: Int? = null,
        override val duration: Long? = null,
        override val container: String? = "application/dash+xml",
        override val codec: String? = null,
        override val language: String? = null,
        override val useAuth: Boolean = false,
        override val requestModifier: PluginRequestModifier? = null,
    ) : PluginVideoSource()

    @Serializable
    @SerialName("dash_url")
    data class DashManifestUrl(
        override val name: String = "",
        override val url: String,
        override val width: Int? = null,
        override val height: Int? = null,
        override val bitrate: Int? = null,
        override val duration: Long? = null,
        override val container: String? = "application/dash+xml",
        override val codec: String? = null,
        override val language: String? = null,
        override val useAuth: Boolean = false,
        override val requestModifier: PluginRequestModifier? = null,
    ) : PluginVideoSource()

    @Serializable
    @SerialName("hls_raw")
    data class HlsManifestRaw(
        override val name: String = "",
        override val url: String = "",
        val manifestText: String,
        val baseUrl: String? = null,
        override val width: Int? = null,
        override val height: Int? = null,
        override val bitrate: Int? = null,
        override val duration: Long? = null,
        override val container: String? = "application/vnd.apple.mpegurl",
        override val codec: String? = null,
        override val language: String? = null,
        override val useAuth: Boolean = false,
        override val requestModifier: PluginRequestModifier? = null,
    ) : PluginVideoSource()

    @Serializable
    @SerialName("hls_url")
    data class HlsManifestUrl(
        override val name: String = "",
        override val url: String,
        override val width: Int? = null,
        override val height: Int? = null,
        override val bitrate: Int? = null,
        override val duration: Long? = null,
        override val container: String? = "application/vnd.apple.mpegurl",
        override val codec: String? = null,
        override val language: String? = null,
        override val useAuth: Boolean = false,
        override val requestModifier: PluginRequestModifier? = null,
    ) : PluginVideoSource()

    @Serializable
    @SerialName("widevine")
    data class Widevine(
        override val name: String = "",
        override val url: String,
        val licenseUrl: String,
        val drmHeaders: Map<String, String> = emptyMap(),
        val isDash: Boolean = true,
        override val width: Int? = null,
        override val height: Int? = null,
        override val bitrate: Int? = null,
        override val duration: Long? = null,
        override val container: String? = null,
        override val codec: String? = null,
        override val language: String? = null,
        override val useAuth: Boolean = false,
        override val requestModifier: PluginRequestModifier? = null,
    ) : PluginVideoSource()
}

@Serializable
sealed class PluginAudioSource {
    abstract val name: String
    abstract val url: String
    abstract val bitrate: Int?
    abstract val duration: Long?
    abstract val container: String?
    abstract val codec: String?
    abstract val language: String?
    abstract val useAuth: Boolean
    abstract val requestModifier: PluginRequestModifier?

    @Serializable
    @SerialName("audio_url")
    data class Url(
        override val name: String = "",
        override val url: String,
        override val bitrate: Int? = null,
        override val duration: Long? = null,
        override val container: String? = null,
        override val codec: String? = null,
        override val language: String? = null,
        override val useAuth: Boolean = false,
        override val requestModifier: PluginRequestModifier? = null,
    ) : PluginAudioSource()

    @Serializable
    @SerialName("audio_range")
    data class UrlRange(
        override val name: String = "",
        override val url: String,
        val initStart: Long,
        val initEnd: Long,
        val indexStart: Long,
        val indexEnd: Long,
        override val bitrate: Int? = null,
        override val duration: Long? = null,
        override val container: String? = null,
        override val codec: String? = null,
        override val language: String? = null,
        override val useAuth: Boolean = false,
        override val requestModifier: PluginRequestModifier? = null,
    ) : PluginAudioSource()
}

@Serializable
data class PluginSubtitle(
    val name: String,
    val url: String,
    val format: String = "text/vtt",
    val language: String? = null,
    val isAutoGenerated: Boolean = false,
    val useAuth: Boolean = false,
    val requestModifier: PluginRequestModifier? = null,
)

@Serializable
data class PluginChapter(
    val title: String,
    val startMs: Long,
    val endMs: Long? = null,
)

@Serializable
data class PluginVideoDetails(
    val id: String,
    val pluginId: String,
    val title: String,
    val author: String? = null,
    val authorUrl: String? = null,
    val authorThumbnailUrl: String? = null,
    val description: String? = null,
    val thumbnailUrl: String? = null,
    val videoUrl: String,
    val durationSeconds: Long = 0L,
    val isLive: Boolean = false,
    val viewCount: Long? = null,
    val uploadDateEpochSeconds: Long? = null,
    val videoSources: List<PluginVideoSource> = emptyList(),
    val audioSources: List<PluginAudioSource> = emptyList(),
    val subtitles: List<PluginSubtitle> = emptyList(),
    val chapters: List<PluginChapter> = emptyList(),
    val hasPlaybackTracker: Boolean = false,
    val playbackTrackerIntervalSeconds: Int = 15,
    val projection: String? = null,
    val stereoMode: String? = null,
)

/**
 * Compiled playback plan passed from `:main` to Media3 (in-process or over same-UID Binder IPC).
 * [scopedAuthHeadersByHost] contains only pre-filtered headers for `useAuth == true` streams
 * whose hosts match `allowUrls` and captured domains — never raw auth vault dumps.
 */
@Serializable
data class PluginPlaybackPlan(
    val playbackSessionId: String,
    val pluginId: String,
    val title: String,
    val author: String? = null,
    val thumbnailUrl: String? = null,
    val videoUrl: String,
    val durationSeconds: Long = 0L,
    val isLive: Boolean = false,
    val isAudioOnly: Boolean = false,
    val isDrmProtected: Boolean = false,
    val allowLanAccess: Boolean = false,
    val allowUrls: List<String> = emptyList(),
    val videoSources: List<PluginVideoSource> = emptyList(),
    val audioSources: List<PluginAudioSource> = emptyList(),
    val subtitles: List<PluginSubtitle> = emptyList(),
    val chapters: List<PluginChapter> = emptyList(),
    val scopedAuthHeadersByHost: Map<String, Map<String, String>> = emptyMap(),
    val requestModifiersByUriPrefix: Map<String, PluginRequestModifier> = emptyMap(),
    val hasPlaybackTracker: Boolean = false,
    val playbackTrackerIntervalSeconds: Int = 15,
    val projection: String? = null,
    val stereoMode: String? = null,
    val queueItems: List<UniversalMediaItem> = emptyList(),
)

@Serializable
data class PreparedPluginSession(
    val playbackSessionId: String,
    val pluginId: String,
    val title: String,
    val videoUrl: String,
    val isDrmProtected: Boolean,
    val isAudioOnly: Boolean,
    val projection: String? = null,
    val stereoMode: String? = null,
    val plan: PluginPlaybackPlan? = null,
)

data class DrmHttpResponse(
    val httpCode: Int,
    val body: ByteArray,
)

@Serializable
data class PluginChannel(
    val id: String,
    val pluginId: String,
    val name: String,
    val url: String,
    val thumbnailUrl: String? = null,
    val bannerUrl: String? = null,
    val subscribers: Long? = null,
    val description: String? = null,
)

@Serializable
data class PluginPlaylist(
    val id: String,
    val pluginId: String,
    val name: String,
    val url: String,
    val authorName: String? = null,
    val thumbnailUrl: String? = null,
    val videoCount: Int? = null,
    val items: List<UniversalMediaItem> = emptyList(),
    val hasMore: Boolean = false,
    val pagerId: String? = null,
)

@Serializable
data class PluginSearchFilter(
    val id: String,
    val name: String,
    val values: List<String> = emptyList(),
    val multiSelect: Boolean = false,
)

@Serializable
data class PluginSearchCapabilities(
    val types: List<String> = emptyList(),
    val sorts: List<String> = emptyList(),
    val filters: List<PluginSearchFilter> = emptyList(),
)

@Serializable
data class PluginPagerPage(
    val items: List<UniversalMediaItem>,
    val hasMore: Boolean,
    val pagerId: String? = null,
    val runtimeEpoch: Long = 0L,
)

@Serializable
enum class PluginUrlMatchType {
    CONTENT_DETAILS,
    CHANNEL,
    PLAYLIST,
}

@Serializable
data class PluginUrlMatch(
    val pluginId: String,
    val pluginName: String,
    val url: String,
    val type: PluginUrlMatchType,
)

@Serializable
enum class PluginErrorCode {
    SIGNATURE_INVALID,
    KEY_PIN_MISMATCH,
    UNSIGNED_NOT_CONSENTED,
    EVAL_DENIED,
    ALLOW_URL_DENIED,
    SSRF_BLOCKED,
    UNSUPPORTED_PACKAGE,
    BROWSER_UNSUPPORTED_ON_TV,
    JS_TIMEOUT,
    JS_EXCEPTION,
    INTERACTION_BUSY,
    INTERACTION_IN_PROGRESS,
    AUTH_LOCKED,
    LOGIN_REQUIRED,
    CAPTCHA_REQUIRED,
    RESOLVE_EMPTY,
    DRM_LICENSE_FAILED,
    SOURCE_UNSUPPORTED,
}

class PluginRuntimeException(
    val code: PluginErrorCode,
    override val message: String,
    val pluginId: String? = null,
    val blockedHost: String? = null,
    cause: Throwable? = null,
) : Exception(message, cause)

@Serializable
data class UniversalMediaItem(
    val id: String,
    val pluginId: String,
    val title: String,
    val author: String? = null,
    val authorUrl: String? = null,
    val description: String? = null,
    val thumbnailUrl: String? = null,
    val videoUrl: String,
    val durationMs: Long? = null,
    val viewCount: Long? = null,
    val uploadDate: String? = null,
    val isLive: Boolean = false,
    val homeRowId: String? = null,
    val presentation: String? = null,
    val projection: String? = null,
    val stereoMode: String? = null,
    val allowLanAccess: Boolean = false,
) {
    fun thumbnailImageModel(): PluginImageModel? =
        thumbnailUrl?.takeIf { it.isNotBlank() }?.let {
            PluginImageModel(pluginId = pluginId, url = it, allowLanAccess = allowLanAccess)
        }
}

data class UniversalSpatialFinItem(
    override val id: UUID,
    override val name: String,
    override val originalTitle: String? = null,
    override val overview: String = "",
    override val played: Boolean = false,
    override val favorite: Boolean = false,
    override val canPlay: Boolean = true,
    override val canDownload: Boolean = false,
    override val sources: List<SpatialFinSource> = emptyList(),
    override val runtimeTicks: Long = 0,
    override val playbackPositionTicks: Long = 0,
    override val unplayedItemCount: Int? = null,
    override val images: SpatialFinImages = SpatialFinImages(),
    override val chapters: List<SpatialFinChapter> = emptyList(),
    override val ratings: List<Rating> = emptyList(),
    val universalMediaItem: UniversalMediaItem,
) : SpatialFinItem

fun UniversalMediaItem.toSpatialFinItem(): UniversalSpatialFinItem =
    UniversalSpatialFinItem(
        id = UUID.nameUUIDFromBytes("universal:$pluginId:${homeRowId ?: "home"}:$id".toByteArray()),
        name = title,
        overview = description ?: "",
        canDownload = false,
        images = SpatialFinImages(
            primary = thumbnailUrl?.toUri(),
            backdrop = thumbnailUrl?.toUri(),
        ),
        sources = listOf(
            SpatialFinSource(
                id = id,
                name = title,
                type = SpatialFinSourceType.UNIVERSAL,
                path = videoUrl,
                size = 0,
                mediaStreams = emptyList(),
            ),
        ),
        runtimeTicks = (durationMs ?: 0L) * 10_000L,
        universalMediaItem = this,
    )
