package dev.jdtech.jellyfin.plugins.ui.webview

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.foundation.layout.size
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.xr.compose.platform.LocalSpatialCapabilities
import androidx.xr.compose.spatial.SpatialDialog
import dev.jdtech.jellyfin.network.SafeUrlPolicy
import dev.jdtech.jellyfin.network.UrlTargetPolicy
import dev.jdtech.jellyfin.plugins.contract.AuthCaptureRequest
import dev.jdtech.jellyfin.plugins.contract.CapturedAuthBundle
import dev.jdtech.jellyfin.plugins.contract.CapturedCookie
import dev.jdtech.jellyfin.plugins.contract.InteractionMode
import java.io.ByteArrayInputStream
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure security & capture policy helpers for [EphemeralWebViewHost], unit-tested directly.
 */
object EphemeralWebViewPolicy {
    private val BLOCKED_SCHEMES = setOf("file", "content", "javascript", "data", "intent", "blob")

    fun isTopLevelNavigationAllowed(url: String, allowLanAccess: Boolean): Boolean {
        val trimmed = url.trim()
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme in BLOCKED_SCHEMES) return false
        if (scheme != "https" && !(allowLanAccess && scheme == "http")) return false
        val policy = if (allowLanAccess) UrlTargetPolicy.PUBLIC_OR_LAN else UrlTargetPolicy.PUBLIC_INTERNET_ONLY
        return runCatching {
            SafeUrlPolicy.validateInitialUrl(trimmed, policy)
            true
        }.getOrDefault(false)
    }

    fun isDomainAllowedForCapture(host: String, allowUrls: List<String>, fallbackUrl: String): Boolean {
        val h = host.trim().lowercase().trimStart('.')
        if (h.isEmpty()) return false
        val patterns = allowUrls.ifEmpty {
            listOfNotNull(runCatching { URI(fallbackUrl).host }.getOrNull())
        }
        return patterns.any { raw ->
            val p = raw.trim().lowercase()
            if (p == "everywhere" || p == "*") return@any true
            val pHost = if (p.contains("://")) runCatching { URI(p).host?.lowercase() }.getOrNull().orEmpty() else p.substringBefore('/')
            when {
                pHost.startsWith("*.") -> {
                    val base = pHost.removePrefix("*.")
                    h == base || h.endsWith(".$base")
                }
                pHost.startsWith(".") -> {
                    val base = pHost.removePrefix(".")
                    h == base || h.endsWith(".$base")
                }
                else -> h == pHost || h.endsWith(".$pHost")
            }
        }
    }

    fun parseCookieHeader(
        rawCookieHeader: String?,
        domain: String,
        cookiesToFind: List<String>,
        excludedNames: Set<String> = emptySet(),
    ): List<CapturedCookie> {
        if (rawCookieHeader.isNullOrBlank()) return emptyList()
        val filterSet = cookiesToFind.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        return rawCookieHeader.split(';')
            .mapNotNull { token ->
                val eq = token.indexOf('=')
                if (eq <= 0) return@mapNotNull null
                val name = token.substring(0, eq).trim()
                val value = token.substring(eq + 1).trim()
                if (name.isEmpty()) return@mapNotNull null
                if (name.lowercase() in excludedNames) return@mapNotNull null
                if (filterSet.isNotEmpty() && name.lowercase() !in filterSet) return@mapNotNull null
                CapturedCookie(name = name, value = value, domain = domain)
            }
    }
}

/**
 * Ephemeral interactive WebView sheet for plugin sign-in (`LOGIN`) and anti-bot (`CAPTCHA`) flows.
 *
 * - Wipes `CookieManager` + `WebStorage` asynchronously before loading and again on dispose.
 * - Allows HTTPS OAuth/CAPTCHA subresources while restricting cookie & header capture strictly
 *   to the plugin's declared domains.
 * - Supports `cookiesExclHttpOnly` via `document.cookie` JS diff when requested by the plugin.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun EphemeralWebViewHost(
    request: AuthCaptureRequest,
    onResult: (Result<CapturedAuthBundle>) -> Unit,
    onPreemptHeadless: () -> (() -> Unit) = { {} },
    onAcquireExtendedModalGrace: () -> (() -> Unit) = { {} },
) {
    val capturedHeaders = remember(request.requestId) { ConcurrentHashMap<String, String>() }
    val capturedDomainHeaders = remember(request.requestId) { ConcurrentHashMap<String, MutableMap<String, String>>() }
    var webViewRef by remember(request.requestId) { mutableStateOf<WebView?>(null) }
    var currentUrl by remember(request.requestId) { mutableStateOf(request.url) }
    var isLoading by remember(request.requestId) { mutableStateOf(true) }
    var isReadyToLoad by remember(request.requestId) { mutableStateOf(false) }
    var submitted by remember(request.requestId) { mutableStateOf(false) }

    DisposableEffect(request.requestId) {
        val releasePreempt = onPreemptHeadless()
        val releaseModalGrace = onAcquireExtendedModalGrace()
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.removeAllCookies {
            runCatching { cm.flush() }
            runCatching { WebStorage.getInstance().deleteAllData() }
            isReadyToLoad = true
        }
        onDispose {
            runCatching {
                webViewRef?.apply {
                    stopLoading()
                    loadUrl("about:blank")
                    clearHistory()
                    clearCache(true)
                    destroy()
                }
                webViewRef = null
            }
            runCatching {
                cm.removeAllCookies {
                    runCatching { cm.flush() }
                    runCatching { WebStorage.getInstance().deleteAllData() }
                }
            }
            releaseModalGrace()
            releasePreempt()
        }
    }

    fun finishCapture() {
        if (submitted) return
        submitted = true
        val wv = webViewRef
        val targetHost = runCatching { URI(currentUrl).host }.getOrNull()
            ?: runCatching { URI(request.url).host }.getOrNull().orEmpty()

        val finalizeWithJsCookies: (Set<String>) -> Unit = { jsCookieNames ->
            val cm = CookieManager.getInstance()
            val candidateUrls = buildSet {
                add(request.url)
                if (currentUrl.isNotBlank()) add(currentUrl)
                request.allowUrls.filter { !it.contains('*') && it != "everywhere" }.forEach { domain ->
                    add(if (domain.startsWith("http")) domain else "https://$domain/")
                }
            }
            val cookies = LinkedHashMap<String, CapturedCookie>()
            for (u in candidateUrls) {
                val host = runCatching { URI(u).host }.getOrNull().orEmpty()
                if (!EphemeralWebViewPolicy.isDomainAllowedForCapture(host, request.allowUrls, request.url)) continue
                val raw = runCatching { cm.getCookie(u) }.getOrNull()
                val parsed = EphemeralWebViewPolicy.parseCookieHeader(
                    rawCookieHeader = raw,
                    domain = host,
                    cookiesToFind = request.cookiesToFind,
                    excludedNames = if (request.cookiesExclHttpOnly) jsCookieNames else emptySet(),
                )
                for (c in parsed) {
                    cookies["${c.domain}:${c.name}"] = c
                }
            }
            val bundle = CapturedAuthBundle(
                cookies = cookies.values.toList(),
                headers = capturedHeaders.toMap(),
                domainHeaders = capturedDomainHeaders.mapValues { it.value.toMap() },
                userAgent = wv?.settings?.userAgentString ?: request.userAgent,
            )
            onResult(Result.success(bundle))
        }

        if (request.cookiesExclHttpOnly && wv != null && targetHost.isNotBlank()) {
            wv.evaluateJavascript("document.cookie || ''") { raw ->
                val cleaned = raw?.trim('"').orEmpty()
                val jsNames = cleaned.split(';')
                    .mapNotNull { it.substringBefore('=', "").trim().lowercase().takeIf { n -> n.isNotEmpty() } }
                    .toSet()
                // When cookiesExclHttpOnly is requested, keep only non-HttpOnly (JS-visible) cookies OR
                // exclude HttpOnly by inverting: here we pass cookies NOT in jsNames as excluded so only JS-visible remain.
                val cm = CookieManager.getInstance()
                val rawAll = runCatching { cm.getCookie(currentUrl) }.getOrNull().orEmpty()
                val allNames = rawAll.split(';')
                    .mapNotNull { it.substringBefore('=', "").trim().lowercase().takeIf { n -> n.isNotEmpty() } }
                    .toSet()
                val httpOnlyNames = allNames - jsNames
                finalizeWithJsCookies(httpOnlyNames)
            }
        } else {
            finalizeWithJsCookies(emptySet())
        }
    }

    val isSpatialUi = LocalSpatialCapabilities.current.isSpatialUiEnabled
    val dismissWebView = {
        if (!submitted) {
            submitted = true
            onResult(Result.failure(IllegalStateException("Cancelled by user")))
        }
    }

    val webViewSurface: @Composable () -> Unit = {
        Surface(
            modifier = if (isSpatialUi) {
                Modifier.size(width = 720.dp, height = 640.dp)
            } else {
                Modifier
                    .fillMaxSize()
                    .padding(16.dp)
            },
            shape = MaterialTheme.shapes.large,
            tonalElevation = 6.dp,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (request.mode == InteractionMode.CAPTCHA) {
                                "Verification Required — ${request.pluginName}"
                            } else {
                                "Sign In — ${request.pluginName}"
                            },
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = runCatching { URI(currentUrl).host }.getOrNull() ?: currentUrl,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            onClick = {
                                if (!submitted) {
                                    submitted = true
                                    onResult(Result.failure(IllegalStateException("Cancelled by user")))
                                }
                            },
                        ) {
                            Text("Cancel")
                        }
                        Button(onClick = ::finishCapture) {
                            Text("Done")
                        }
                    }
                }
                if (isLoading) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                if (isReadyToLoad) {
                    AndroidView(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.allowFileAccess = false
                                settings.allowContentAccess = false
                                settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                request.userAgent?.takeIf { it.isNotBlank() }?.let {
                                    settings.userAgentString = it
                                }
                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(
                                        view: WebView?,
                                        webReq: WebResourceRequest?,
                                    ): Boolean {
                                        val nextUrl = webReq?.url?.toString().orEmpty()
                                        if (!EphemeralWebViewPolicy.isTopLevelNavigationAllowed(nextUrl, request.allowLanAccess)) {
                                            return true
                                        }
                                        currentUrl = nextUrl
                                        val completion = request.completionUrl?.takeIf { it.isNotBlank() }
                                        if (completion != null && nextUrl.startsWith(completion, ignoreCase = true)) {
                                            finishCapture()
                                        }
                                        return false
                                    }

                                    override fun shouldInterceptRequest(
                                        view: WebView?,
                                        webReq: WebResourceRequest?,
                                    ): WebResourceResponse? {
                                        val uri = webReq?.url ?: return null
                                        val scheme = uri.scheme?.lowercase().orEmpty()
                                        if (scheme != "https" && !(request.allowLanAccess && scheme == "http")) {
                                            return WebResourceResponse(
                                                "text/plain",
                                                "utf-8",
                                                403,
                                                "Forbidden",
                                                emptyMap(),
                                                ByteArrayInputStream(ByteArray(0)),
                                            )
                                        }
                                        val host = uri.host?.lowercase().orEmpty()
                                        if (EphemeralWebViewPolicy.isDomainAllowedForCapture(host, request.allowUrls, request.url)) {
                                            val reqHeaders = webReq.requestHeaders.orEmpty()
                                            for (wanted in request.headersToFind) {
                                                reqHeaders.entries.firstOrNull { it.key.equals(wanted, ignoreCase = true) }?.let {
                                                    capturedHeaders[it.key] = it.value
                                                }
                                            }
                                            request.domainHeadersToFind.forEach { (domainPattern, wantedKeys) ->
                                                if (EphemeralWebViewPolicy.isDomainAllowedForCapture(host, listOf(domainPattern), request.url)) {
                                                    val map = capturedDomainHeaders.computeIfAbsent(host) { ConcurrentHashMap() }
                                                    for (wanted in wantedKeys) {
                                                        reqHeaders.entries.firstOrNull { it.key.equals(wanted, ignoreCase = true) }?.let {
                                                            map[it.key] = it.value
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        return null
                                    }

                                    override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                                        isLoading = true
                                        if (!url.isNullOrBlank()) currentUrl = url
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        isLoading = false
                                        if (!url.isNullOrBlank()) {
                                            currentUrl = url
                                            val completion = request.completionUrl?.takeIf { it.isNotBlank() }
                                            if (completion != null && url.startsWith(completion, ignoreCase = true)) {
                                                finishCapture()
                                            }
                                        }
                                    }
                                }
                                webViewRef = this
                                if (EphemeralWebViewPolicy.isTopLevelNavigationAllowed(request.url, request.allowLanAccess)) {
                                    loadUrl(request.url)
                                }
                            }
                        },
                    )
                }
            }
        }
    }

    if (isSpatialUi) {
        SpatialDialog(onDismissRequest = dismissWebView) {
            webViewSurface()
        }
    } else {
        Dialog(
            onDismissRequest = dismissWebView,
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            webViewSurface()
        }
    }
}
