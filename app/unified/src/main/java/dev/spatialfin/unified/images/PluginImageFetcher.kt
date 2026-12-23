package dev.spatialfin.unified.images

import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import dev.jdtech.jellyfin.network.SafeUrlBlockedException
import dev.jdtech.jellyfin.network.UrlTargetPolicy
import dev.jdtech.jellyfin.network.newBuilderWithSsrfGuard
import dev.jdtech.jellyfin.plugins.contract.PluginImageModel
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import timber.log.Timber

/**
 * Coil 3 fetcher for [PluginImageModel] enforcing per-plugin SSRF policy
 * (`PUBLIC_INTERNET_ONLY` by default; `PUBLIC_OR_LAN` on per-plugin LAN opt-in).
 *
 * Registered BEFORE `OkHttpNetworkFetcherFactory` in `UnifiedApplication.newImageLoader()`
 * and backed strictly by `:data`'s `SafeUrlPolicy`, so it works identically in `:main` and
 * `:xrplayer` with zero dependency on `:plugins:runtime`.
 */
class PluginImageFetcher(
    private val data: PluginImageModel,
    private val options: Options,
    private val publicClient: OkHttpClient,
    private val lanClient: OkHttpClient,
) : Fetcher {
    override suspend fun fetch(): FetchResult? = withContext(Dispatchers.IO) {
        val url = data.url.trim()
        if (url.isEmpty()) return@withContext null
        val client = if (data.allowLanAccess) lanClient else publicClient
        val request = Request.Builder().url(url).get().build()
        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("Plugin thumbnail HTTP ${response.code}")
                }
                val contentLength = response.body.contentLength()
                if (contentLength > MAX_IMAGE_BYTES) {
                    throw IOException("Plugin thumbnail exceeds $MAX_IMAGE_BYTES byte cap")
                }
                val buffer = Buffer()
                val source = response.body.source()
                var total = 0L
                while (true) {
                    val read = source.read(buffer, 8192L)
                    if (read == -1L) break
                    total += read
                    if (total > MAX_IMAGE_BYTES) {
                        throw IOException("Plugin thumbnail exceeds $MAX_IMAGE_BYTES byte cap")
                    }
                }
                SourceFetchResult(
                    source = ImageSource(source = buffer, fileSystem = options.fileSystem),
                    mimeType = response.header("Content-Type")?.substringBefore(';'),
                    dataSource = DataSource.NETWORK,
                )
            }
        } catch (e: SafeUrlBlockedException) {
            Timber.w("PluginImageFetcher: SSRF blocked for plugin=%s (%s)", data.pluginId, e.message)
            throw e
        }
    }

    class Factory(
        baseOkHttpClient: OkHttpClient,
        allowLoopbackForTests: Boolean = false,
    ) : Fetcher.Factory<PluginImageModel> {
        private val publicClient: OkHttpClient = baseOkHttpClient
            .newBuilderWithSsrfGuard(
                policy = UrlTargetPolicy.PUBLIC_INTERNET_ONLY,
                allowLoopbackForTests = false,
                allowCrossOriginRedirects = true,
            )
            .build()

        private val lanClient: OkHttpClient = baseOkHttpClient
            .newBuilderWithSsrfGuard(
                policy = UrlTargetPolicy.PUBLIC_OR_LAN,
                allowLoopbackForTests = allowLoopbackForTests,
                allowCrossOriginRedirects = true,
            )
            .build()

        override fun create(
            data: PluginImageModel,
            options: Options,
            imageLoader: ImageLoader,
        ): Fetcher = PluginImageFetcher(data, options, publicClient, lanClient)
    }

    companion object {
        const val MAX_IMAGE_BYTES = 8L * 1024L * 1024L
    }
}
