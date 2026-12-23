package dev.jdtech.jellyfin.plugins.runtime

import dev.jdtech.jellyfin.network.SafeUrlBlockedException
import dev.jdtech.jellyfin.network.SafeUrlPolicy
import dev.jdtech.jellyfin.network.UrlTargetPolicy
import dev.jdtech.jellyfin.network.newBuilderWithSsrfGuard
import dev.jdtech.jellyfin.plugins.contract.CapturedAuthBundle
import dev.jdtech.jellyfin.plugins.contract.PluginErrorCode
import dev.jdtech.jellyfin.plugins.contract.PluginNetworkPolicy
import dev.jdtech.jellyfin.plugins.contract.PluginRuntimeException
import java.io.IOException
import java.net.IDN
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response

/**
 * Unified fail-closed OkHttp policy factory for all `:plugins:runtime` outbound requests.
 *
 * - Defaults to [UrlTargetPolicy.PUBLIC_INTERNET_ONLY] (per-plugin LAN opt-in upgrades to `PUBLIC_OR_LAN`).
 * - Enforces dot-boundary `allowUrls` matching on every hop (including redirects).
 * - Injects vaulted auth credentials strictly inside OkHttp interceptors when `useAuth == true`,
 *   HTTPS (or opted-in private LAN), and host matches `allowUrls` + captured cookie/header domain.
 * - Isolates `InMemoryCookieJar` between `useAuth = true` and `useAuth = false` clients.
 */
@Singleton
class PluginNetworkClientFactory @Inject constructor(
    private val baseOkHttpClient: OkHttpClient,
    private val authVault: PluginAuthVault,
) {
    internal var allowLoopbackForTests: Boolean = false

    fun createClient(
        policy: PluginNetworkPolicy,
        enforceAllowUrls: Boolean = true,
        allowCrossOriginRedirects: Boolean = true,
        cookieJar: CookieJar = IsolatedInMemoryCookieJar(),
    ): OkHttpClient {
        val targetPolicy =
            if (policy.allowLanAccess) UrlTargetPolicy.PUBLIC_OR_LAN
            else UrlTargetPolicy.PUBLIC_INTERNET_ONLY

        val builder = baseOkHttpClient.newBuilderWithSsrfGuard(
            policy = targetPolicy,
            allowLoopbackForTests = allowLoopbackForTests && targetPolicy != UrlTargetPolicy.PUBLIC_INTERNET_ONLY,
            allowCrossOriginRedirects = allowCrossOriginRedirects,
        )
        builder.cookieJar(cookieJar)
        builder.interceptors().add(
            0,
            PluginPolicyInterceptor(
                policy = policy,
                enforceAllowUrls = enforceAllowUrls,
                authVault = authVault,
            ),
        )
        return builder.build()
    }

    /**
     * Compiles stream-scoped, origin-bound auth headers for a single `PluginPlaybackPlan`.
     * Only includes hosts matching both `allowUrls` and the vaulted credential domains.
     */
    fun buildScopedPlaybackAuthHeaders(
        policy: PluginNetworkPolicy,
        targetUrls: Collection<String>,
    ): Map<String, Map<String, String>> {
        if (!policy.useAuth) return emptyMap()
        val bundle = runCatching { authVault.loadAuth(policy.userScope, policy.pluginId) }.getOrNull()
            ?: return emptyMap()
        val result = LinkedHashMap<String, Map<String, String>>()
        for (rawUrl in targetUrls) {
            val url = rawUrl.toHttpUrlOrNull() ?: continue
            if (!isHttpsOrOptedInLan(url, policy.allowLanAccess)) continue
            if (!matchesAllowUrls(url.host, policy.allowUrls)) continue
            val headers = buildHeadersForUrl(url, bundle)
            if (headers.isNotEmpty()) {
                result[normalizeHost(url.host)] = headers
            }
        }
        return result
    }

    private class PluginPolicyInterceptor(
        private val policy: PluginNetworkPolicy,
        private val enforceAllowUrls: Boolean,
        private val authVault: PluginAuthVault,
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val original = chain.request()
            val url = original.url
            val host = url.host

            if (enforceAllowUrls && !matchesAllowUrls(host, policy.allowUrls)) {
                throw PluginAllowUrlDeniedException(
                    pluginId = policy.pluginId,
                    host = host,
                    message = "Host '$host' is not in allowUrls for plugin '${policy.pluginId}'",
                )
            }

            if (policy.useAuth && !isHttpsOrOptedInLan(url, policy.allowLanAccess)) {
                throw PluginAllowUrlDeniedException(
                    pluginId = policy.pluginId,
                    host = host,
                    message = "Authenticated plugin request to '$host' requires HTTPS",
                )
            }

            val reqBuilder = original.newBuilder()
            if (policy.useAuth) {
                val bundle = authVault.loadAuth(policy.userScope, policy.pluginId)
                if (bundle != null) {
                    val injected = buildHeadersForUrl(url, bundle)
                    for ((k, v) in injected) {
                        if (original.header(k) == null) {
                            reqBuilder.header(k, v)
                        }
                    }
                    val ua = bundle.userAgent
                    if (!ua.isNullOrBlank() && original.header("User-Agent") == null) {
                        reqBuilder.header("User-Agent", ua)
                    }
                }
            }

            val response = try {
                chain.proceed(reqBuilder.build())
            } catch (e: SafeUrlBlockedException) {
                throw PluginSsrfBlockedException(
                    pluginId = policy.pluginId,
                    host = host,
                    message = e.message ?: "Blocked by SSRF policy",
                    cause = e,
                )
            }

            // Re-validate redirect Location against allowUrls before SafeRedirectInterceptor follows it
            if (response.isRedirect) {
                val loc = response.header("Location")
                val nextUrl = loc?.let { url.resolve(it) }
                if (nextUrl != null) {
                    if (enforceAllowUrls && !matchesAllowUrls(nextUrl.host, policy.allowUrls)) {
                        response.close()
                        throw PluginAllowUrlDeniedException(
                            pluginId = policy.pluginId,
                            host = nextUrl.host,
                            message = "Redirect target '${nextUrl.host}' is not in allowUrls for plugin '${policy.pluginId}'",
                        )
                    }
                }
            }
            return response
        }
    }

    class IsolatedInMemoryCookieJar : CookieJar {
        private val store = ConcurrentHashMap<String, MutableList<Cookie>>()

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val host = normalizeHost(url.host)
            val list = store.computeIfAbsent(host) { mutableListOf() }
            synchronized(list) {
                for (c in cookies) {
                    list.removeAll { it.name == c.name && it.domain == c.domain && it.path == c.path }
                    if (c.expiresAt > System.currentTimeMillis()) {
                        list.add(c)
                    }
                }
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val now = System.currentTimeMillis()
            val matched = mutableListOf<Cookie>()
            for ((_, cookies) in store) {
                synchronized(cookies) {
                    cookies.removeAll { it.expiresAt <= now }
                    for (c in cookies) {
                        if (c.secure && !url.isHttps) continue
                        if (c.matches(url)) {
                            matched += c
                        }
                    }
                }
            }
            return matched
        }

        fun clear() = store.clear()
    }

    companion object {
        fun normalizeHost(rawHost: String): String {
            val trimmed = rawHost.trim().trimEnd('.').lowercase()
            return runCatching { IDN.toASCII(trimmed).lowercase() }.getOrDefault(trimmed)
        }

        /**
         * Extracts the normalized hostname from a Grayjay `allowUrls` entry, stripping
         * optional schemes, ports, paths, and leading `*.` / `.` prefixes.
         */
        fun normalizeAllowUrlHost(entry: String): String {
            var s = entry.trim().lowercase()
            if (s == "*" || s == "everywhere") return s
            if (s.contains("://")) {
                s = s.substringAfter("://")
            }
            s = s.substringBefore('/').substringBefore('?').substringBefore('#')
            // Strip port for non-IPv6 hosts
            if (!s.startsWith("[")) {
                s = s.substringBefore(':')
            }
            s = s.removePrefix("*.").removePrefix(".")
            return normalizeHost(s)
        }

        /**
         * Dot-boundary hostname match: `example.com` matches `example.com` and `api.example.com`,
         * never `evil-example.com`.
         */
        fun matchesAllowUrls(host: String, allowUrls: List<String>): Boolean {
            if (allowUrls.isEmpty()) return false
            val target = normalizeHost(host)
            if (target.isEmpty()) return false
            for (raw in allowUrls) {
                val pattern = normalizeAllowUrlHost(raw)
                if (pattern == "*" || pattern == "everywhere") return true
                if (pattern.isEmpty()) continue
                if (target == pattern || target.endsWith(".$pattern")) return true
            }
            return false
        }

        fun isHttpsOrOptedInLan(url: HttpUrl, allowLanAccess: Boolean): Boolean {
            if (url.isHttps) return true
            if (!allowLanAccess) return false
            val addr = runCatching {
                val host = url.host
                if (host.endsWith(".local") || !host.contains('.')) true
                else SafeUrlPolicy.isStrictPrivateLanOrUlaAddress(java.net.InetAddress.getByName(host))
            }.getOrDefault(false)
            return addr
        }

        fun buildHeadersForUrl(url: HttpUrl, bundle: CapturedAuthBundle): Map<String, String> {
            val host = normalizeHost(url.host)
            val headers = LinkedHashMap<String, String>()

            val matchingCookies = bundle.cookies.filter { cookie ->
                if (cookie.secure && !url.isHttps) return@filter false
                val cDomain = normalizeAllowUrlHost(cookie.domain)
                val domainOk = cDomain.isNotEmpty() && (host == cDomain || host.endsWith(".$cDomain"))
                val pathOk = url.encodedPath.startsWith(cookie.path.ifBlank { "/" })
                domainOk && pathOk
            }
            if (matchingCookies.isNotEmpty()) {
                headers["Cookie"] = matchingCookies.joinToString("; ") { "${it.name}=${it.value}" }
            }

            // Global captured headers apply only when at least one cookie/domain header matches or host is in domainHeaders
            for ((domain, domainMap) in bundle.domainHeaders) {
                val normDomain = normalizeAllowUrlHost(domain)
                if (normDomain.isNotEmpty() && (host == normDomain || host.endsWith(".$normDomain"))) {
                    headers.putAll(domainMap)
                }
            }
            if (headers.isNotEmpty() || bundle.domainHeaders.isEmpty()) {
                for ((k, v) in bundle.headers) {
                    headers.putIfAbsent(k, v)
                }
            }
            return headers
        }
    }
}

class PluginAllowUrlDeniedException(
    val pluginId: String,
    val host: String,
    message: String,
) : IOException(message) {
    fun toPluginException(): PluginRuntimeException =
        PluginRuntimeException(
            code = PluginErrorCode.ALLOW_URL_DENIED,
            message = message ?: "Host denied by allowUrls",
            pluginId = pluginId,
            blockedHost = host,
            cause = this,
        )
}

class PluginSsrfBlockedException(
    val pluginId: String,
    val host: String,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause) {
    fun toPluginException(): PluginRuntimeException =
        PluginRuntimeException(
            code = PluginErrorCode.SSRF_BLOCKED,
            message = message ?: "Blocked by SSRF policy",
            pluginId = pluginId,
            blockedHost = host,
            cause = this,
        )
}
