package dev.jdtech.jellyfin.presentation.film.components

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import coil3.Extras
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.size.Size
import dev.jdtech.jellyfin.models.resolveLocalOrRemote
import dev.jdtech.jellyfin.models.withJellyfinImageSize
import dev.spatialfin.unified.deviceCapabilities

/**
 * Semantic image slots used across XR, Beam (Phone), and Android TV so Jellyfin server-side
 * scaling (`maxWidth`/`maxHeight`/`quality`) and Coil decode targets stay bounded to what
 * each form factor actually renders on screen.
 */
enum class ImageSlotSize {
    HERO_BACKDROP,
    CAROUSEL_CARD,
    CARD_LANDSCAPE,
    CARD_PORTRAIT,
    CARD_SQUARE,
    CLEAR_LOGO,
}

object ImageRequestExtras {
    /**
     * Opt-out flag for [coil3.intercept.Interceptor] size clamping on TV (used by
     * `PhotoViewerScreen` so full-resolution zoomable photos are not downscaled to 960x540).
     */
    val BypassTvSizeClampKey: Extras.Key<Boolean> = Extras.Key(default = false)
}

fun resolveSlotDimensions(
    slot: ImageSlotSize,
    isTv: Boolean,
    isXr: Boolean,
): Pair<Int, Int> =
    when (slot) {
        ImageSlotSize.HERO_BACKDROP ->
            when {
                isTv -> 960 to 540
                isXr -> 1920 to 1080
                else -> 1280 to 720
            }
        ImageSlotSize.CAROUSEL_CARD -> 960 to 540
        ImageSlotSize.CARD_LANDSCAPE ->
            if (isXr) 640 to 360 else 480 to 270
        ImageSlotSize.CARD_PORTRAIT ->
            when {
                isTv -> 320 to 480
                isXr -> 480 to 720
                else -> 360 to 540
            }
        ImageSlotSize.CARD_SQUARE ->
            if (isXr) 480 to 480 else 360 to 360
        ImageSlotSize.CLEAR_LOGO -> 600 to 240
    }

fun buildSizedImageRequest(
    context: Context,
    uri: Uri?,
    slot: ImageSlotSize,
    isTv: Boolean = false,
    isXr: Boolean = false,
): ImageRequest? {
    if (uri == null) return null
    val resolvedUri = uri.resolveLocalOrRemote(context.filesDir)
    val (maxWidth, maxHeight) = resolveSlotDimensions(slot = slot, isTv = isTv, isXr = isXr)
    val sizedUri =
        resolvedUri.withJellyfinImageSize(
            maxWidth = maxWidth,
            maxHeight = if (slot == ImageSlotSize.CLEAR_LOGO) null else maxHeight,
        )
    return ImageRequest.Builder(context)
        .data(sizedUri)
        .size(Size(maxWidth, maxHeight))
        .crossfade(!isTv)
        .build()
}

@Composable
fun rememberSizedImageRequest(
    uri: Uri?,
    slot: ImageSlotSize,
    isTv: Boolean? = null,
    isXr: Boolean? = null,
): ImageRequest? {
    val context = LocalContext.current
    val resolvedIsTv =
        isTv ?: remember(context) { context.deviceCapabilities().isTv }
    val resolvedIsXr =
        isXr ?: remember(context) { context.deviceCapabilities().isXr }
    return remember(context, uri, slot, resolvedIsTv, resolvedIsXr) {
        buildSizedImageRequest(
            context = context,
            uri = uri,
            slot = slot,
            isTv = resolvedIsTv,
            isXr = resolvedIsXr,
        )
    }
}
