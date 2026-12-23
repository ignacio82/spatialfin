package dev.jdtech.jellyfin.plugins.runtime.browser

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.jdtech.jellyfin.network.SafeUrlPolicy
import dev.jdtech.jellyfin.network.UrlTargetPolicy
import dev.jdtech.jellyfin.plugins.contract.PluginErrorCode
import dev.jdtech.jellyfin.plugins.runtime.PluginNetworkClientFactory
import dev.jdtech.jellyfin.plugins.runtime.bridge.HeadlessBrowserBridgeDelegate
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import timber.log.Timber

/**
 * Shared process-wide serialization lock for Android's singleton [CookieManager] so headless
 * browser sessions never interleave with interactive `AuthCapture` WebViews (and interactive
 * auth immediately preempts any active headless WebView).
 */
object PluginWebViewCookieCoordinator {
    private val lock = Any()
    private val interactivePreempt = AtomicBoolean(false)

    @Volatile
    private var activeHeadlessCloser: (() -> Unit)? = null

    fun enterInteractiveAuth(): () -> Unit {
        interactivePreempt.set(true)
        val toClose = synchronized(lock) { activeHeadlessCloser }
        runCatching { toClose?.invoke() }
        return {
            interactivePreempt.set(false)
        }
    }

    fun isInteractivePreempted(): Boolean = interactivePreempt.get()

    internal fun registerHeadlessSession(closer: () -> Unit) {
        synchronized(lock) {
            activeHeadlessCloser = closer
        }
    }

    internal fun clearHeadlessSession(closer: () -> Unit) {
        synchronized(lock) {
            if (activeHeadlessCloser === closer) {
                activeHeadlessCloser = null
            }
        }
    }

    fun wipeWebViewStorageSync(timeoutMs: Long = 2_000L) {
        val mainHandler = Handler(Looper.getMainLooper())
        val latch = CountDownLatch(1)
        val wipeTask = Runnable {
            runCatching {
                val cm = CookieManager.getInstance()
                cm.removeAllCookies {
                    runCatching { cm.flush() }
                    runCatching { WebStorage.getInstance().deleteAllData() }
                    latch.countDown()
                }
            }.onFailure {
                latch.countDown()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            wipeTask.run()
        } else {
            mainHandler.post(wipeTask)
            runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
        }
    }
}

/**
 * ApplicationContext-backed headless WebView runner for plugins requesting `Browser` package.
 *
 * - Never binds to an Activity; enforces a `30 s` hard cap per operation.
 * - Preempted immediately whenever interactive `AuthCapture` starts.
 * - Enforces [SafeUrlPolicy] (`PUBLIC_INTERNET_ONLY` unless `allowLanAccess`) and `allowUrls`
 *   on top-level navigations, blocking `file://`, `content://`, `javascript:`, and `data:`.
 */
@Singleton
class HeadlessBrowserRunner @Inject constructor(
    @ApplicationContext private val appContext: Context,
) : HeadlessBrowserBridgeDelegate {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val activeViews = ConcurrentHashMap<String, WebView>()

    @SuppressLint("SetJavaScriptEnabled")
    override fun loadUrl(
        pluginId: String,
        allowUrls: List<String>,
        allowLanAccess: Boolean,
        url: String,
        optionsJson: String,
    ): String {
        if (PluginWebViewCookieCoordinator.isInteractivePreempted()) {
            return errorJson(PluginErrorCode.INTERACTION_BUSY, "Interactive sign-in in progress")
        }
        val policy = if (allowLanAccess) UrlTargetPolicy.PUBLIC_OR_LAN else UrlTargetPolicy.PUBLIC_INTERNET_ONLY
        val validated = runCatching { SafeUrlPolicy.validateInitialUrl(url, policy) }
            .getOrElse { return errorJson(PluginErrorCode.SSRF_BLOCKED, "Blocked headless browser URL: ${it.message}") }
        if (!PluginNetworkClientFactory.matchesAllowUrls(validated.host, allowUrls)) {
            return errorJson(PluginErrorCode.ALLOW_URL_DENIED, "Host ${validated.host} not in allowUrls")
        }

        val closer: () -> Unit = { close(pluginId) }
        PluginWebViewCookieCoordinator.registerHeadlessSession(closer)
        PluginWebViewCookieCoordinator.wipeWebViewStorageSync()

        val latch = CountDownLatch(1)
        val resultHtml = AtomicReference<String?>(null)
        val resultError = AtomicReference<Pair<PluginErrorCode, String>?>(null)

        mainHandler.post {
            try {
                if (PluginWebViewCookieCoordinator.isInteractivePreempted()) {
                    resultError.set(PluginErrorCode.INTERACTION_BUSY to "Preempted by interactive sign-in")
                    latch.countDown()
                    return@post
                }
                closeOnMainThread(pluginId)
                val wv = WebView(appContext).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                            val reqUrl = request?.url?.toString().orEmpty()
                            val ok = runCatching {
                                val parsed = SafeUrlPolicy.validateInitialUrl(reqUrl, policy)
                                PluginNetworkClientFactory.matchesAllowUrls(parsed.host, allowUrls)
                            }.getOrDefault(false)
                            return !ok
                        }

                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): WebResourceResponse? {
                            val reqUri = request?.url ?: return null
                            val scheme = reqUri.scheme?.lowercase().orEmpty()
                            if (scheme != "http" && scheme != "https") {
                                return blockedResponse()
                            }
                            val ok = runCatching {
                                SafeUrlPolicy.validateInitialUrl(reqUri.toString(), policy)
                                true
                            }.getOrDefault(false)
                            return if (ok) null else blockedResponse()
                        }

                        override fun onPageFinished(view: WebView?, finishedUrl: String?) {
                            view?.evaluateJavascript("document.documentElement ? document.documentElement.outerHTML : ''") { raw ->
                                resultHtml.set(unescapeJsString(raw))
                                latch.countDown()
                            }
                        }
                    }
                }
                activeViews[pluginId] = wv
                wv.loadUrl(validated.toString())
            } catch (t: Throwable) {
                Timber.w(t, "HeadlessBrowserRunner.loadUrl failed for plugin=%s", pluginId)
                resultError.set(PluginErrorCode.JS_EXCEPTION to (t.message ?: "WebView load failed"))
                latch.countDown()
            }
        }

        val completed = runCatching { latch.await(OPERATION_TIMEOUT_SECONDS, TimeUnit.SECONDS) }.getOrDefault(false)
        if (!completed) {
            close(pluginId)
            return errorJson(PluginErrorCode.JS_TIMEOUT, "Headless browser load timed out after ${OPERATION_TIMEOUT_SECONDS}s")
        }
        resultError.get()?.let { (code, msg) ->
            close(pluginId)
            return errorJson(code, msg)
        }
        val html = resultHtml.get().orEmpty()
        return json.encodeToString(
            JsonObject(
                mapOf(
                    "ok" to JsonPrimitive(true),
                    "url" to JsonPrimitive(validated.toString()),
                    "body" to JsonPrimitive(html),
                ),
            ),
        )
    }

    override fun evaluateJs(pluginId: String, script: String): String {
        if (PluginWebViewCookieCoordinator.isInteractivePreempted()) {
            return errorJson(PluginErrorCode.INTERACTION_BUSY, "Interactive sign-in in progress")
        }
        val wv = activeViews[pluginId]
            ?: return errorJson(PluginErrorCode.JS_EXCEPTION, "No active headless browser page for plugin")
        val latch = CountDownLatch(1)
        val valueRef = AtomicReference<String?>(null)
        mainHandler.post {
            runCatching {
                wv.evaluateJavascript(script) { raw ->
                    valueRef.set(unescapeJsString(raw))
                    latch.countDown()
                }
            }.onFailure {
                latch.countDown()
            }
        }
        val ok = runCatching { latch.await(OPERATION_TIMEOUT_SECONDS, TimeUnit.SECONDS) }.getOrDefault(false)
        if (!ok) {
            close(pluginId)
            return errorJson(PluginErrorCode.JS_TIMEOUT, "Headless browser script evaluation timed out")
        }
        return json.encodeToString(
            JsonObject(
                mapOf(
                    "ok" to JsonPrimitive(true),
                    "result" to JsonPrimitive(valueRef.get().orEmpty()),
                ),
            ),
        )
    }

    override fun close(pluginId: String) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            closeOnMainThread(pluginId)
        } else {
            mainHandler.post { closeOnMainThread(pluginId) }
        }
        PluginWebViewCookieCoordinator.wipeWebViewStorageSync(timeoutMs = 1_000L)
    }

    private fun closeOnMainThread(pluginId: String) {
        val wv = activeViews.remove(pluginId) ?: return
        runCatching {
            wv.stopLoading()
            wv.loadUrl("about:blank")
            wv.clearHistory()
            wv.clearCache(true)
            wv.destroy()
        }
    }

    private fun blockedResponse(): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))

    private fun errorJson(code: PluginErrorCode, message: String): String =
        json.encodeToString(
            JsonObject(
                mapOf(
                    "errorCode" to JsonPrimitive(code.name),
                    "errorMessage" to JsonPrimitive(message),
                ),
            ),
        )

    private fun unescapeJsString(raw: String?): String {
        if (raw == null || raw == "null") return ""
        return runCatching {
            json.decodeFromString<String>(raw)
        }.getOrElse { raw.trim('"') }
    }

    companion object {
        private const val OPERATION_TIMEOUT_SECONDS = 30L
    }
}
