package dev.jdtech.jellyfin.models

import android.net.Uri
import dev.jdtech.jellyfin.repository.JellyfinRepository
import java.io.File
import java.util.UUID
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.ImageType

data class SpatialFinImages(
    val primary: Uri? = null,
    val backdrop: Uri? = null,
    val logo: Uri? = null,
    val showPrimary: Uri? = null,
    val showBackdrop: Uri? = null,
    val showLogo: Uri? = null,
)

fun BaseItemDto.toSpatialFinImages(jellyfinRepository: JellyfinRepository): SpatialFinImages {
    val baseUrl = Uri.parse(jellyfinRepository.getBaseUrl())
    val primary =
        imageTags?.get(ImageType.PRIMARY)?.let { tag ->
            baseUrl
                .buildUpon()
                .appendEncodedPath("items/$id/Images/${ImageType.PRIMARY}")
                .appendQueryParameter("tag", tag)
                .build()
        }
    val backdrop =
        backdropImageTags?.firstOrNull()?.let { tag ->
            baseUrl
                .buildUpon()
                .appendEncodedPath("items/$id/Images/${ImageType.BACKDROP}/0")
                .appendQueryParameter("tag", tag)
                .build()
        }
    val logo =
        imageTags?.get(ImageType.LOGO)?.let { tag ->
            baseUrl
                .buildUpon()
                .appendEncodedPath("items/$id/Images/${ImageType.LOGO}")
                .appendQueryParameter("tag", tag)
                .build()
        }
    val showPrimary =
        seriesId?.let { showId ->
            seriesPrimaryImageTag?.let { tag ->
                baseUrl
                    .buildUpon()
                    .appendEncodedPath("items/$showId/Images/${ImageType.PRIMARY}")
                    .appendQueryParameter("tag", tag)
                    .build()
            }
        }
    val showBackdrop =
        (parentBackdropItemId ?: seriesId)?.let { backdropOwnerId ->
            parentBackdropImageTags?.firstOrNull()?.let { tag ->
                baseUrl
                    .buildUpon()
                    .appendEncodedPath("items/$backdropOwnerId/Images/${ImageType.BACKDROP}/0")
                    .appendQueryParameter("tag", tag)
                    .build()
            }
        }
    val showLogo =
        (parentLogoItemId ?: seriesId)?.let { logoOwnerId ->
            parentLogoImageTag?.let { tag ->
                baseUrl
                    .buildUpon()
                    .appendEncodedPath("items/$logoOwnerId/Images/${ImageType.LOGO}")
                    .appendQueryParameter("tag", tag)
                    .build()
            }
        }

    return SpatialFinImages(
        primary = primary,
        backdrop = backdrop,
        logo = logo,
        showPrimary = showPrimary,
        showBackdrop = showBackdrop,
        showLogo = showLogo,
    )
}

fun SpatialFinMovieDto.toLocalSpatialFinImages(itemId: UUID): SpatialFinImages {
    return SpatialFinImages(
        primary = Uri.Builder().appendEncodedPath("images/$itemId/primary").build(),
        backdrop = Uri.Builder().appendEncodedPath("images/$itemId/backdrop").build(),
    )
}

fun SpatialFinShowDto.toLocalSpatialFinImages(itemId: UUID): SpatialFinImages {
    return SpatialFinImages(
        primary = Uri.Builder().appendEncodedPath("images/$itemId/primary").build(),
        backdrop = Uri.Builder().appendEncodedPath("images/$itemId/backdrop").build(),
    )
}

fun SpatialFinSeasonDto.toLocalSpatialFinImages(itemId: UUID): SpatialFinImages {
    return SpatialFinImages(
        primary = Uri.Builder().appendEncodedPath("images/$itemId/primary").build(),
        backdrop = Uri.Builder().appendEncodedPath("images/$itemId/backdrop").build(),
        showPrimary = Uri.Builder().appendEncodedPath("images/$seriesId/primary").build(),
        showBackdrop = Uri.Builder().appendEncodedPath("images/$seriesId/backdrop").build(),
    )
}

fun SpatialFinEpisodeDto.toLocalSpatialFinImages(itemId: UUID): SpatialFinImages {
    return SpatialFinImages(
        primary = Uri.Builder().appendEncodedPath("images/$itemId/primary").build(),
        backdrop = Uri.Builder().appendEncodedPath("images/$itemId/backdrop").build(),
        showPrimary = Uri.Builder().appendEncodedPath("images/$seriesId/primary").build(),
        showBackdrop = Uri.Builder().appendEncodedPath("images/$seriesId/backdrop").build(),
    )
}

fun SpatialFinImages.withRemoteFallback(
    filesDir: File,
    baseUrlString: String?,
    itemId: UUID,
    seriesId: UUID? = null,
    remoteImages: SpatialFinImages? = null,
): SpatialFinImages {
    if (baseUrlString.isNullOrBlank()) return this
    val localPrimary = File(filesDir, "images/$itemId/primary")
    val localBackdrop = File(filesDir, "images/$itemId/backdrop")
    val resolvedPrimary =
        if (localPrimary.exists() && localPrimary.length() > 0L) {
            primary
        } else {
            remoteImages?.primary?.takeIf { it.isTaggedRemoteImageUri() }
                ?: primary?.takeIf { it.isTaggedRemoteImageUri() }
        }
    val resolvedBackdrop =
        if (localBackdrop.exists() && localBackdrop.length() > 0L) {
            backdrop
        } else {
            remoteImages?.backdrop?.takeIf { it.isTaggedRemoteImageUri() }
                ?: backdrop?.takeIf { it.isTaggedRemoteImageUri() }
        }
    val resolvedLogo =
        logo?.takeIf { it.isTaggedRemoteImageUri() }
            ?: remoteImages?.logo?.takeIf { it.isTaggedRemoteImageUri() }
    val resolvedShowPrimary =
        if (seriesId == null) {
            showPrimary?.takeIf { it.isTaggedRemoteImageUri() }
                ?: remoteImages?.showPrimary?.takeIf { it.isTaggedRemoteImageUri() }
        } else {
            val localShowPrimary = File(filesDir, "images/$seriesId/primary")
            if (localShowPrimary.exists() && localShowPrimary.length() > 0L) {
                showPrimary
            } else {
                remoteImages?.showPrimary?.takeIf { it.isTaggedRemoteImageUri() }
                    ?: showPrimary?.takeIf { it.isTaggedRemoteImageUri() }
            }
        }
    val resolvedShowBackdrop =
        if (seriesId == null) {
            showBackdrop?.takeIf { it.isTaggedRemoteImageUri() }
                ?: remoteImages?.showBackdrop?.takeIf { it.isTaggedRemoteImageUri() }
        } else {
            val localShowBackdrop = File(filesDir, "images/$seriesId/backdrop")
            if (localShowBackdrop.exists() && localShowBackdrop.length() > 0L) {
                showBackdrop
            } else {
                remoteImages?.showBackdrop?.takeIf { it.isTaggedRemoteImageUri() }
                    ?: showBackdrop?.takeIf { it.isTaggedRemoteImageUri() }
            }
        }
    val resolvedShowLogo =
        showLogo?.takeIf { it.isTaggedRemoteImageUri() }
            ?: remoteImages?.showLogo?.takeIf { it.isTaggedRemoteImageUri() }
    return copy(
        primary = resolvedPrimary,
        backdrop = resolvedBackdrop,
        logo = resolvedLogo,
        showPrimary = resolvedShowPrimary,
        showBackdrop = resolvedShowBackdrop,
        showLogo = resolvedShowLogo,
    )
}

/**
 * Appends Jellyfin server-side downscale query parameters (`maxWidth`, optional `maxHeight`,
 * `quality`) strictly to HTTP(S) URIs whose path contains `/Images/`. Local `file://` URIs,
 * schemeless local relative paths, and third-party/plugin/Music Assistant URLs are returned
 * unchanged. Existing `maxWidth`/`maxHeight`/`quality` parameters are preserved.
 */
fun Uri.withJellyfinImageSize(
    maxWidth: Int,
    maxHeight: Int? = null,
    quality: Int = 85,
): Uri {
    val uriScheme = scheme?.lowercase() ?: return this
    if (uriScheme != "http" && uriScheme != "https") return this
    val uriPath = path ?: return this
    if (!uriPath.contains("/Images/", ignoreCase = true)) return this

    val builder = buildUpon()
    if (getQueryParameter("maxWidth") == null && getQueryParameter("fillWidth") == null) {
        builder.appendQueryParameter("maxWidth", maxWidth.toString())
    }
    if (
        maxHeight != null &&
            getQueryParameter("maxHeight") == null &&
            getQueryParameter("fillHeight") == null
    ) {
        builder.appendQueryParameter("maxHeight", maxHeight.toString())
    }
    if (getQueryParameter("quality") == null) {
        builder.appendQueryParameter("quality", quality.toString())
    }
    return builder.build()
}

/**
 * Resolves schemeless local `images/<id>/...` URIs against [filesDir] into a `file://` URI,
 * leaving remote (`http`/`https`) and already-schemed (`file`/`content`) URIs unchanged.
 */
fun Uri.resolveLocalOrRemote(filesDir: File): Uri {
    if (scheme != null) return this
    val relativePath = path?.trimStart('/').orEmpty()
    if (relativePath.isEmpty()) return this
    return Uri.fromFile(File(filesDir, relativePath))
}

private fun Uri.isTaggedRemoteImageUri(): Boolean {
    val uriScheme = scheme?.lowercase() ?: return false
    if (uriScheme != "http" && uriScheme != "https") return false
    return !getQueryParameter("tag").isNullOrBlank()
}
