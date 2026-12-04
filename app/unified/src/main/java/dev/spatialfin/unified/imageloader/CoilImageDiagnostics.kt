package dev.spatialfin.unified.imageloader

import android.net.Uri
import coil3.EventListener
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.ImageResult
import coil3.size.Dimension
import coil3.size.Size
import dev.jdtech.jellyfin.models.withJellyfinImageSize
import dev.jdtech.jellyfin.presentation.film.components.ImageRequestExtras
import timber.log.Timber

/**
 * TV-only Coil [Interceptor] that clamps unbounded (`Size.ORIGINAL`) or oversized decode
 * targets to `<= 960x540` and applies Jellyfin `/Images/` server-side sizing uniformly so
 * low-RAM Android TV devices cannot accidentally allocate full 4K bitmaps.
 *
 * Requests carrying [ImageRequestExtras.BypassTvSizeClampKey] (such as `PhotoViewerScreen`)
 * pass through untouched.
 */
internal class TvImageSizeClampInterceptor(
    private val maxWidthPx: Int = MAX_TV_IMAGE_WIDTH_PX,
    private val maxHeightPx: Int = MAX_TV_IMAGE_HEIGHT_PX,
) : Interceptor {
    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        if (request.extras[ImageRequestExtras.BypassTvSizeClampKey] == true) {
            return chain.proceed()
        }

        val currentSize = chain.size
        val rawWidth = (currentSize.width as? Dimension.Pixels)?.px
        val rawHeight = (currentSize.height as? Dimension.Pixels)?.px
        val clampedWidth = (rawWidth ?: maxWidthPx).coerceAtMost(maxWidthPx)
        val clampedHeight = (rawHeight ?: maxHeightPx).coerceAtMost(maxHeightPx)
        val targetSize = Size(clampedWidth, clampedHeight)

        val currentData = request.data
        val updatedData: Any? =
            when (currentData) {
                is Uri -> currentData.withJellyfinImageSize(maxWidth = clampedWidth, maxHeight = clampedHeight)
                is String -> {
                    val parsed = runCatching { Uri.parse(currentData) }.getOrNull()
                    if (parsed != null && (parsed.scheme == "http" || parsed.scheme == "https")) {
                        parsed.withJellyfinImageSize(maxWidth = clampedWidth, maxHeight = clampedHeight)
                    } else {
                        currentData
                    }
                }
                else -> currentData
            }

        var nextChain = chain
        if (targetSize != currentSize) {
            nextChain = nextChain.withSize(targetSize)
        }
        if (updatedData != null && updatedData != currentData) {
            nextChain = nextChain.withRequest(request.newBuilder().data(updatedData).build())
        }
        return nextChain.proceed()
    }

    companion object {
        const val MAX_TV_IMAGE_WIDTH_PX = 960
        const val MAX_TV_IMAGE_HEIGHT_PX = 540
    }
}

/**
 * Opt-in Coil [EventListener] (active only when `loggingEnabled || BuildConfig.DEBUG`) that
 * logs artwork HTTP/decode failures under tag `"Artwork"` after stripping query parameters
 * (tokens/API keys) and URI userinfo (`user:pass@`).
 */
internal class CoilImageDiagnosticsListener(
    private val isEnabled: () -> Boolean,
) : EventListener() {
    override fun onError(request: ImageRequest, result: ErrorResult) {
        if (!isEnabled()) return
        val sanitizedTarget = sanitizeArtworkDataForLog(request.data)
        Timber.tag("Artwork").w(
            result.throwable,
            "Image load failed target=%s size=%s",
            sanitizedTarget,
            request.sizeResolver,
        )
    }

    companion object {
        fun sanitizeArtworkDataForLog(data: Any?): String {
            val uri =
                when (data) {
                    is Uri -> data
                    is String -> runCatching { Uri.parse(data) }.getOrNull()
                    else -> null
                } ?: return data?.javaClass?.simpleName ?: "null"

            val scheme = uri.scheme
            if (scheme.isNullOrBlank()) {
                return uri.path?.substringBefore('?').orEmpty().ifBlank { "<local>" }
            }
            if (scheme.equals("file", ignoreCase = true) || scheme.equals("content", ignoreCase = true)) {
                return "$scheme://<local>"
            }
            val host = uri.host.orEmpty()
            val portSuffix = if (uri.port != -1) ":${uri.port}" else ""
            val path = uri.encodedPath.orEmpty()
            return "$scheme://$host$portSuffix$path"
        }
    }
}
