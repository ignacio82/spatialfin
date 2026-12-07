package dev.jdtech.jellyfin.models

import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.repository.JellyfinRepository
import java.io.File
import java.util.UUID
import org.jellyfin.sdk.model.api.MediaProtocol
import org.jellyfin.sdk.model.api.MediaSourceInfo

data class SpatialFinSource(
    val id: String,
    val name: String,
    val type: SpatialFinSourceType,
    val path: String,
    val size: Long,
    val mediaStreams: List<SpatialFinMediaStream>,
    val mediaAttachments: List<SpatialFinMediaAttachment> = emptyList(),
    val downloadId: Long? = null,
    val supportsDirectPlay: Boolean = true,
    val bitrate: Int? = null,
    /**
     * Absolute HLS master playlist URL Jellyfin generated when it rejected
     * direct play (e.g. because the source bitrate exceeds the cap). Null for
     * local / direct-play sources.
     */
    val transcodingUrl: String? = null,
    /**
     * The audio stream Jellyfin resolved for this source, echoing back the
     * `AudioStreamIndex` of the PlaybackInfo request (or the container default
     * when none was asked for). While transcoding this is the *only* audio
     * track the player will receive, so it is what the UI must report as
     * playing — the delivered HLS track carries no reliable language tag of
     * its own to infer it from.
     */
    val defaultAudioStreamIndex: Int? = null,
    val defaultSubtitleStreamIndex: Int? = null,
    val storageVolumeId: String? = null,
)

suspend fun MediaSourceInfo.toSpatialFinSource(
    jellyfinRepository: JellyfinRepository,
    itemId: UUID,
    includePath: Boolean = false,
    audioStreamIndex: Int? = null,
): SpatialFinSource {
    val isAudioItem = mediaStreams?.none { it.type == org.jellyfin.sdk.model.api.MediaStreamType.VIDEO } == true && 
                      mediaStreams?.any { it.type == org.jellyfin.sdk.model.api.MediaStreamType.AUDIO } == true

    // If Jellyfin rejected direct play (e.g. source bitrate > user's cap) it
    // returns an HLS master playlist URL in `transcodingUrl`. Prefix with the
    // server base so the URL is absolute and ExoPlayer's DefaultMediaSourceFactory
    // picks up HlsMediaSource automatically from the .m3u8 path.
    val absoluteTranscodingUrl = transcodingUrl
        ?.takeIf { it.isNotBlank() }
        ?.let { rel ->
            if (rel.startsWith("http://") || rel.startsWith("https://")) rel
            else jellyfinRepository.getBaseUrl().trimEnd('/') + "/" + rel.trimStart('/')
        }

    val path =
        if (!includePath) {
            if (protocol == MediaProtocol.FILE) {
                File(this.path.orEmpty()).name
            } else {
                this.path.orEmpty()
            }
        } else if (!supportsDirectPlay && absoluteTranscodingUrl != null) {
            absoluteTranscodingUrl
        } else {
            when (protocol) {
                MediaProtocol.FILE -> {
                    try {
                        if (isAudioItem) {
                            jellyfinRepository.getAudioStreamUrl(itemId, id.orEmpty())
                        } else {
                            jellyfinRepository.getStreamUrl(itemId, id.orEmpty(), audioStreamIndex)
                        }
                    } catch (e: Exception) {
                        ""
                    }
                }
                MediaProtocol.HTTP -> this.path.orEmpty()
                else -> absoluteTranscodingUrl ?: ""
            }
        }
    return SpatialFinSource(
        id = id.orEmpty(),
        name = name.orEmpty(),
        type = SpatialFinSourceType.REMOTE,
        path = path,
        size = size ?: 0,
        mediaStreams =
            mediaStreams?.map { it.toSpatialFinMediaStream(jellyfinRepository) } ?: emptyList(),
        mediaAttachments =
            mediaAttachments?.map { it.toSpatialFinMediaAttachment() } ?: emptyList(),
        supportsDirectPlay = supportsDirectPlay,
        bitrate = bitrate,
        transcodingUrl = absoluteTranscodingUrl,
        defaultAudioStreamIndex = defaultAudioStreamIndex,
        defaultSubtitleStreamIndex = defaultSubtitleStreamIndex,
    )
}

fun SpatialFinSourceDto.toSpatialFinSource(serverDatabaseDao: ServerDatabaseDao): SpatialFinSource {
    val resolvedSize =
        if (type == SpatialFinSourceType.USB) {
            val primaryTask =
                serverDatabaseDao.getDownloadTasksBySourceId(id)
                    .firstOrNull { it.kind == DownloadTaskKind.PRIMARY }
            primaryTask?.totalBytes?.takeIf { it > 0L }
                ?: primaryTask?.bytesDownloaded?.takeIf { it > 0L }
                ?: 0L
        } else {
            File(path).length()
        }
    return toSpatialFinSource(
        preloadedStreams = serverDatabaseDao.getMediaStreamsBySourceId(id),
        overrideSize = resolvedSize,
    )
}

fun SpatialFinSourceDto.toSpatialFinSource(
    preloadedStreams: List<SpatialFinMediaStreamDto>,
    overrideSize: Long? = null,
): SpatialFinSource {
    return SpatialFinSource(
        id = id,
        name = name,
        type = type,
        path = path,
        size = overrideSize ?: if (type == SpatialFinSourceType.USB) 0L else File(path).length(),
        mediaStreams = preloadedStreams.map { it.toSpatialFinMediaStream() },
        mediaAttachments = emptyList(),
        downloadId = downloadId,
        storageVolumeId = storageVolumeId,
    )
}

enum class SpatialFinSourceType {
    REMOTE,
    LOCAL,
    NETWORK,
    UNIVERSAL,
    USB,
}
