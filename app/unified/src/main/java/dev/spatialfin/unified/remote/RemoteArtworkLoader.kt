package dev.spatialfin.unified.remote

import android.content.Context
import android.graphics.Bitmap
import androidx.core.net.toUri
import coil3.SingletonImageLoader
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.ImageType
import timber.log.Timber

/**
 * Header-authenticated Coil 3 cover-art loader for remote-control surfaces.
 * Never appends `?api_key=` to URIs, reusing [SingletonImageLoader]'s SSRF-guarded
 * `OkHttpClient`, bounded memory/disk caches, and downscaling.
 */
object RemoteArtworkLoader {

    private const val MAX_ARTWORK_PX = 512

    data class ArtworkKey(
        val itemId: UUID,
        val tag: String?,
        val url: String,
    )

    fun resolvePrimaryArtworkKey(item: BaseItemDto, baseUrl: String): ArtworkKey? {
        if (baseUrl.isBlank()) return null
        val (targetId, tag) = resolvePrimaryRef(item)
        val uriBuilder = "${baseUrl.trimEnd('/')}/Items/$targetId/Images/Primary".toUri()
            .buildUpon()
            .appendQueryParameter("maxWidth", MAX_ARTWORK_PX.toString())
            .appendQueryParameter("quality", "90")
        tag?.takeIf { it.isNotBlank() }?.let { uriBuilder.appendQueryParameter("tag", it) }
        return ArtworkKey(
            itemId = targetId,
            tag = tag,
            url = uriBuilder.build().toString(),
        )
    }

    fun buildImageRequest(
        context: Context,
        item: BaseItemDto,
        baseUrl: String,
        accessToken: String?,
        allowHardware: Boolean = true,
    ): ImageRequest? {
        val key = resolvePrimaryArtworkKey(item, baseUrl) ?: return null
        return buildHeaderAuthRequest(
            context = context,
            url = key.url,
            accessToken = accessToken,
            allowHardware = allowHardware,
        )
    }

    fun buildHeaderAuthRequest(
        context: Context,
        url: String,
        accessToken: String?,
        allowHardware: Boolean = true,
    ): ImageRequest {
        val builder = ImageRequest.Builder(context)
            .data(url)
            .size(MAX_ARTWORK_PX)
            .allowHardware(allowHardware)
        accessToken?.takeIf { it.isNotBlank() }?.let { token ->
            val headers = NetworkHeaders.Builder()
                .set("Authorization", """MediaBrowser Token="$token"""")
                .build()
            builder.httpHeaders(headers)
        }
        return builder.build()
    }

    suspend fun loadArtworkBytes(
        context: Context,
        item: BaseItemDto,
        baseUrl: String,
        accessToken: String?,
    ): ByteArray? = withContext(Dispatchers.IO) {
        val request = buildImageRequest(
            context = context,
            item = item,
            baseUrl = baseUrl,
            accessToken = accessToken,
            allowHardware = false,
        ) ?: return@withContext null
        runCatching {
            val result = SingletonImageLoader.get(context).execute(request)
            val bitmap = (result as? SuccessResult)?.image?.toBitmap() ?: return@runCatching null
            ByteArrayOutputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
                out.toByteArray()
            }
        }.onFailure { error ->
            Timber.tag("RemoteControl").d(error, "Failed to load remote artwork bytes for item %s", item.id)
        }.getOrNull()
    }

    private fun resolvePrimaryRef(item: BaseItemDto): Pair<UUID, String?> {
        val ownPrimaryTag = item.imageTags?.get(ImageType.PRIMARY)
        if (!ownPrimaryTag.isNullOrBlank()) {
            return item.id to ownPrimaryTag
        }
        item.parentPrimaryImageItemId?.takeIf { !item.parentPrimaryImageTag.isNullOrBlank() }?.let {
            return it to item.parentPrimaryImageTag
        }
        item.seriesId?.takeIf { !item.seriesPrimaryImageTag.isNullOrBlank() }?.let {
            return it to item.seriesPrimaryImageTag
        }
        item.albumId?.takeIf { !item.albumPrimaryImageTag.isNullOrBlank() }?.let {
            return it to item.albumPrimaryImageTag
        }
        return item.id to ownPrimaryTag
    }
}
