package dev.jdtech.jellyfin.player.core.domain.models

import android.os.Parcelable
import dev.jdtech.jellyfin.models.Rating
import dev.jdtech.jellyfin.models.SpatialFinMediaAttachment
import dev.jdtech.jellyfin.models.SpatialFinMediaStream
import java.util.UUID
import kotlinx.parcelize.Parcelize

@Parcelize
data class PlayerItem(
    val name: String,
    val itemId: UUID,
    val playlistItemId: UUID? = null,
    val mediaSourceId: String,
    val playbackPosition: Long,
    /** Expected total runtime in milliseconds from Jellyfin / local / network metadata. */
    val runtimeMs: Long = 0L,
    val mediaSourceUri: String = "",
    val parentIndexNumber: Int? = null,
    val indexNumber: Int? = null,
    val indexNumberEnd: Int? = null,
    val externalSubtitles: List<ExternalSubtitle> = emptyList(),
    val chapters: List<PlayerChapter> = emptyList(),
    val trickplayInfo: TrickplayInfo? = null,
    val people: List<PlayerPerson> = emptyList(),
    val overview: String = "",
    val genres: List<String> = emptyList(),
    val ratings: List<Rating> = emptyList(),
    val productionYear: Int? = null,
    /** Content/age rating (e.g. "PG-13", "TV-MA"). */
    val officialRating: String? = null,
    /** Episode/movie backdrop URI string for next-up cards (null for non-visual items). */
    val backdropImageUri: String? = null,
    /** Show/movie logo URI string used by the pause overlay when available. */
    val logoImageUri: String? = null,
    /** Series name for episodes, used in next-up panel display. */
    val seriesName: String? = null,
    val seriesId: UUID? = null,
    val contentSource: PlayerContentSource = PlayerContentSource.JELLYFIN,
    val localMediaId: Long? = null,
    val networkVideoId: String? = null,
    val mimeType: String? = null,
    val videoUrl: String? = null,
    val audioUrl: String? = null,
    val videoMimeType: String? = null,
    val audioMimeType: String? = null,
    val isLive: Boolean = false,
    val mediaStreams: List<SpatialFinMediaStream> = emptyList(),
    val mediaAttachments: List<SpatialFinMediaAttachment> = emptyList(),
    /**
     * Index of the audio stream this item was resolved with, as Jellyfin
     * reported it. Survives into the player so the track dialog can show which
     * of the source's streams is actually playing — while transcoding, the
     * delivered stream is the only one the player can see.
     */
    val audioStreamIndex: Int? = null,
    val subtitleStreamIndex: Int? = null,
    val video3DFormat: String? = null,
    /** Opaque per-session media ID for Local Watch Together Guest playback (`:player:core`-owned). */
    val localSyncOpaqueId: String? = null,
    /** Authenticated HTTPS `/v1/media/{opaqueId}/fonts.bundle` URL for memory-only ASS font loading. */
    val localSyncFontBundleUrl: String? = null,
    /** Universal plugin identifier & pre-resolved playback session ID for Grayjay-compatible plugins. */
    val pluginId: String? = null,
    val playbackSessionId: String? = null,
    val isDrmProtected: Boolean = false,
    val isAudioOnly: Boolean = false,
    val projection: String? = null,
    val stereoMode: String? = null,
    val pluginAuthor: String? = null,
) : Parcelable
