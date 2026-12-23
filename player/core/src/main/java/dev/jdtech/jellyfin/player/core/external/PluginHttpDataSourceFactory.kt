package dev.jdtech.jellyfin.player.core.external

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import dev.jdtech.jellyfin.network.NetworkStreamProxy
import dev.jdtech.jellyfin.network.UrlTargetPolicy
import dev.jdtech.jellyfin.network.newBuilderWithSsrfGuard
import dev.jdtech.jellyfin.network.withSsrfGuard
import dev.jdtech.jellyfin.player.core.extractor.mp4.Fmp4NegativeTfdtSanitizingDataSource
import dev.jdtech.jellyfin.plugins.contract.PluginNetworkPolicy
import dev.jdtech.jellyfin.plugins.contract.PluginRequestModifier
import java.util.concurrent.TimeUnit
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response

/**
 * Guarded HTTP data source factory backed by Media3's [OkHttpDataSource.Factory]
 * and [dev.jdtech.jellyfin.network.SafeUrlPolicy].
 */
@UnstableApi
object PluginHttpDataSourceFactory {
    private val lock = Any()

    @Volatile
    private var configuredBaseClient: OkHttpClient? = null

    @Volatile
    private var unallowlistedClient: OkHttpClient? = null

    @Volatile
    private var proxyAllowlistedClient: OkHttpClient? = null

    private val FORBIDDEN_MODIFIER_HEADERS = setOf(
        "host",
        "content-length",
        "transfer-encoding",
        "connection",
        "upgrade",
    )

    fun configure(okHttpClient: OkHttpClient) {
        synchronized(lock) {
            configuredBaseClient = okHttpClient
            unallowlistedClient = null
            proxyAllowlistedClient = null
        }
    }

    internal fun resetForTests() {
        synchronized(lock) {
            configuredBaseClient = null
            unallowlistedClient = null
            proxyAllowlistedClient = null
        }
    }

    private fun resolveClient(allowNetworkProxyLoopback: Boolean): OkHttpClient {
        if (!allowNetworkProxyLoopback) {
            unallowlistedClient?.let { return it }
        } else {
            proxyAllowlistedClient?.let { return it }
        }
        return synchronized(lock) {
            val base = configuredBaseClient ?: OkHttpClient.Builder()
                .withSsrfGuard(UrlTargetPolicy.PUBLIC_OR_LAN)
                .build()
                .also { configuredBaseClient = it }
            if (!allowNetworkProxyLoopback) {
                unallowlistedClient ?: base
                    .newBuilderWithSsrfGuard(UrlTargetPolicy.PUBLIC_OR_LAN)
                    .readTimeout(MEDIA_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .build()
                    .also { unallowlistedClient = it }
            } else {
                proxyAllowlistedClient ?: base
                    .newBuilderWithSsrfGuard(
                        policy = UrlTargetPolicy.PUBLIC_OR_LAN,
                        loopbackAllowlistProvider = NetworkStreamProxy::activeLoopbackTargets,
                    )
                    .readTimeout(MEDIA_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .build()
                    .also { proxyAllowlistedClient = it }
            }
        }
    }

    /**
     * Existing Jellyfin / LAN / SMB Media3 HTTP factory (preserved untouched).
     */
    fun create(
        defaultRequestProperties: Map<String, String> = emptyMap(),
        allowNetworkProxyLoopback: Boolean = false,
    ): DataSource.Factory {
        val client = resolveClient(allowNetworkProxyLoopback)
        val okHttpFactory = OkHttpDataSource.Factory(client)
            .setUserAgent(SPATIALFIN_DEFAULT_USER_AGENT)
            .setDefaultRequestProperties(defaultRequestProperties.filterValues { it.isNotBlank() })
        return Fmp4NegativeTfdtSanitizingDataSource.Factory(okHttpFactory)
    }

    /**
     * Immutable per-plan factory for universal plugin playback.
     *
     * - Enforces [UrlTargetPolicy.PUBLIC_INTERNET_ONLY] unless [policy.allowLanAccess] is explicitly enabled.
     * - Attaches URI-keyed [PluginRequestModifier.headers] (exact URI or longest prefix match).
     * - Attaches origin-bound [scopedAuthHeadersByHost] only for matching request hosts (never leaking
     *   across origins on redirects, as `SafeRedirectInterceptor` strips sensitive headers on cross-origin hops).
     */
    fun createForPlugin(
        policy: PluginNetworkPolicy,
        requestModifiersByUriPrefix: Map<String, PluginRequestModifier> = emptyMap(),
        scopedAuthHeadersByHost: Map<String, Map<String, String>> = emptyMap(),
        allowLoopbackForTests: Boolean = false,
    ): DataSource.Factory {
        val targetPolicy = if (policy.allowLanAccess) {
            UrlTargetPolicy.PUBLIC_OR_LAN
        } else {
            UrlTargetPolicy.PUBLIC_INTERNET_ONLY
        }
        val base = synchronized(lock) {
            configuredBaseClient ?: OkHttpClient.Builder().build()
        }
        val normalizedAuthByHost = scopedAuthHeadersByHost.entries.associate { (host, headers) ->
            host.trim().lowercase().trimStart('.') to headers.filterValues { it.isNotBlank() }
        }
        val sortedModifiers = requestModifiersByUriPrefix.entries
            .filter { it.key.isNotBlank() && it.value.headers.isNotEmpty() }
            .sortedByDescending { it.key.length }

        val builder = base.newBuilderWithSsrfGuard(
            policy = targetPolicy,
            allowLoopbackForTests = allowLoopbackForTests,
            allowCrossOriginRedirects = true,
        ).readTimeout(MEDIA_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)

        // Insert before SafeRedirectInterceptor so initial requests get their origin-bound headers
        // and SafeRedirectInterceptor strips them automatically if a redirect crosses origins.
        val interceptor = PluginStreamRequestInterceptor(
            sortedModifiers = sortedModifiers,
            normalizedAuthByHost = normalizedAuthByHost,
        )
        builder.interceptors().add(0, interceptor)

        val client = builder.build()
        val okHttpFactory = OkHttpDataSource.Factory(client)
            .setUserAgent(SPATIALFIN_DEFAULT_USER_AGENT)
        return Fmp4NegativeTfdtSanitizingDataSource.Factory(okHttpFactory)
    }

    private class PluginStreamRequestInterceptor(
        private val sortedModifiers: List<Map.Entry<String, PluginRequestModifier>>,
        private val normalizedAuthByHost: Map<String, Map<String, String>>,
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val orig = chain.request()
            val urlStr = orig.url.toString()
            val host = orig.url.host.lowercase()

            val builder = orig.newBuilder()
            var modified = false

            // 1. URI-keyed RequestModifier headers (exact match or longest prefix)
            val modifier = sortedModifiers.firstOrNull { (prefix, _) ->
                urlStr == prefix || urlStr.startsWith(prefix)
            }?.value
            if (modifier != null) {
                for ((k, v) in modifier.headers) {
                    val lower = k.trim().lowercase()
                    if (lower.isEmpty() || lower in FORBIDDEN_MODIFIER_HEADERS) continue
                    builder.header(k.trim(), v)
                    modified = true
                }
            }

            // 2. Origin-bound scoped auth headers (exact host or subdomain match)
            if (normalizedAuthByHost.isNotEmpty()) {
                val matchedAuth = normalizedAuthByHost[host]
                    ?: normalizedAuthByHost.entries.firstOrNull { (domain, _) ->
                        host.endsWith(".$domain")
                    }?.value
                if (matchedAuth != null) {
                    for ((k, v) in matchedAuth) {
                        val lower = k.trim().lowercase()
                        if (lower.isEmpty() || lower in FORBIDDEN_MODIFIER_HEADERS) continue
                        builder.header(k.trim(), v)
                        modified = true
                    }
                }
            }

            val finalReq = if (modified) builder.build() else orig
            return chain.proceed(finalReq)
        }
    }

    private const val MEDIA_READ_TIMEOUT_SECONDS = 30L
    private const val SPATIALFIN_DEFAULT_USER_AGENT =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
}
