package dev.jdtech.jellyfin.plugins.runtime.bridge

import dev.jdtech.jellyfin.network.SafeUrlBlockedException
import dev.jdtech.jellyfin.plugins.contract.PluginNetworkPolicy
import dev.jdtech.jellyfin.plugins.contract.PluginRuntimeException
import dev.jdtech.jellyfin.plugins.runtime.ActiveCallTracker
import dev.jdtech.jellyfin.plugins.runtime.PluginAllowUrlDeniedException
import dev.jdtech.jellyfin.plugins.runtime.PluginNetworkClientFactory
import dev.jdtech.jellyfin.plugins.runtime.PluginSsrfBlockedException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Clean-room synchronous & parallel-batched HTTP bridge backed by [PluginNetworkClientFactory].
 *
 * - Supports all verbs (`GET`, `POST`, `PUT`, `PATCH`, `DELETE`, `HEAD`, `OPTIONS`).
 * - Executes `http.batch().execute()` in a single JNI crossing with a `6`-request concurrency semaphore.
 * - Isolates `useAuth = true` and `useAuth = false` `OkHttpClient` instances (and their `InMemoryCookieJar`s).
 * - Strips `Set-Cookie`, `Cookie`, and `Authorization` from headers returned to JS.
 * - Caps responses at `8 MiB` fail-closed.
 */
class RealHttpBridge(
    private val policy: PluginNetworkPolicy,
    private val clientFactory: PluginNetworkClientFactory,
    private val activeCallTracker: ActiveCallTracker,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }

    private val noAuthCookieJar = PluginNetworkClientFactory.IsolatedInMemoryCookieJar()
    private val authCookieJar = PluginNetworkClientFactory.IsolatedInMemoryCookieJar()

    private val noAuthClient: OkHttpClient by lazy {
        clientFactory.createClient(policy.copy(useAuth = false), enforceAllowUrls = true, cookieJar = noAuthCookieJar)
    }

    private val authClient: OkHttpClient by lazy {
        clientFactory.createClient(policy.copy(useAuth = true), enforceAllowUrls = true, cookieJar = authCookieJar)
    }

    @Serializable
    internal data class BatchRequestItem(
        val method: String = "GET",
        val url: String = "",
        val body: String? = null,
        val headers: Map<String, String> = emptyMap(),
        val useAuth: Boolean = false,
    )

    @Serializable
    internal data class BridgeHttpResponse(
        val isOk: Boolean,
        val code: Int,
        val url: String = "",
        val body: String = "",
        val headers: Map<String, JsonElement> = emptyMap(),
        val base64: Boolean = false,
        val errorCode: String? = null,
        val errorMessage: String? = null,
    )

    fun request(
        method: String,
        url: String,
        headersJson: String,
        body: String?,
        useAuth: Boolean,
    ): String {
        val headersMap = runCatching {
            json.decodeFromString<Map<String, String>>(headersJson)
        }.getOrElse { emptyMap() }
        val response = executeSingle(method, url, headersMap, body, useAuth)
        return json.encodeToString(response)
    }

    fun batchExecute(requestsJson: String): String {
        val items = runCatching {
            json.decodeFromString<List<BatchRequestItem>>(requestsJson)
        }.getOrElse { emptyList() }
        if (items.isEmpty()) return "[]"

        val responses = runBlocking(Dispatchers.IO) {
            val sem = Semaphore(BATCH_CONCURRENCY)
            items.map { item ->
                async {
                    if (item.method.equals("DUMMY", ignoreCase = true)) {
                        BridgeHttpResponse(isOk = true, code = 200)
                    } else {
                        sem.withPermit {
                            executeSingle(item.method, item.url, item.headers, item.body, item.useAuth)
                        }
                    }
                }
            }.awaitAll()
        }
        return json.encodeToString(responses)
    }

    fun clearCookies() {
        noAuthCookieJar.clear()
        authCookieJar.clear()
    }

    private fun executeSingle(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?,
        useAuth: Boolean,
    ): BridgeHttpResponse {
        val upperMethod = method.trim().uppercase().ifEmpty { "GET" }
        val client = if (useAuth) authClient else noAuthClient

        val reqBuilder = try {
            Request.Builder().url(url.trim())
        } catch (e: Exception) {
            return BridgeHttpResponse(
                isOk = false,
                code = 0,
                errorCode = "ALLOW_URL_DENIED",
                errorMessage = "Invalid URL: ${e.message}",
            )
        }

        var contentTypeHeader: String? = null
        for ((k, v) in headers) {
            if (k.equals("content-type", ignoreCase = true)) contentTypeHeader = v
            reqBuilder.header(k, v)
        }

        val requestBody = when (upperMethod) {
            "GET", "HEAD", "OPTIONS" -> null
            "DELETE" -> body?.let { buildBody(it, contentTypeHeader) }
            else -> buildBody(body.orEmpty(), contentTypeHeader)
        }

        reqBuilder.method(upperMethod, requestBody)
        val call = client.newCall(reqBuilder.build())
        activeCallTracker.register(call)
        return try {
            call.execute().use { resp ->
                val rawBytes = readBoundedBytes(resp.body.byteStream(), MAX_RESPONSE_BYTES)
                val mime = resp.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase().orEmpty()
                val isText = isTextMime(mime, rawBytes)
                val bodyStr = if (isText) {
                    String(rawBytes, Charsets.UTF_8)
                } else {
                    Base64.getEncoder().encodeToString(rawBytes)
                }
                val safeHeaders = LinkedHashMap<String, JsonElement>()
                for ((name, values) in resp.headers.toMultimap()) {
                    if (name.lowercase() in SCRUBBED_RESPONSE_HEADERS) continue
                    safeHeaders[name.lowercase()] = if (values.size == 1) {
                        JsonPrimitive(values[0])
                    } else {
                        JsonArray(values.map { JsonPrimitive(it) })
                    }
                }
                BridgeHttpResponse(
                    isOk = resp.isSuccessful,
                    code = resp.code,
                    url = resp.request.url.toString(),
                    body = bodyStr,
                    headers = safeHeaders,
                    base64 = !isText,
                )
            }
        } catch (e: PluginAllowUrlDeniedException) {
            BridgeHttpResponse(isOk = false, code = 0, errorCode = "ALLOW_URL_DENIED", errorMessage = e.message)
        } catch (e: PluginSsrfBlockedException) {
            BridgeHttpResponse(isOk = false, code = 0, errorCode = "SSRF_BLOCKED", errorMessage = e.message)
        } catch (e: SafeUrlBlockedException) {
            BridgeHttpResponse(isOk = false, code = 0, errorCode = "SSRF_BLOCKED", errorMessage = e.message)
        } catch (e: PluginRuntimeException) {
            BridgeHttpResponse(isOk = false, code = 0, errorCode = e.code.name, errorMessage = e.message)
        } catch (e: Exception) {
            BridgeHttpResponse(isOk = false, code = 0, errorMessage = e.message ?: e.javaClass.simpleName)
        } finally {
            activeCallTracker.unregister(call)
        }
    }

    private fun buildBody(raw: String, contentType: String?): okhttp3.RequestBody {
        val mediaType = (contentType ?: "application/json; charset=utf-8").toMediaTypeOrNull()
        return if (raw.startsWith("BASE64:")) {
            val decoded = Base64.getDecoder().decode(raw.removePrefix("BASE64:"))
            decoded.toRequestBody(mediaType)
        } else {
            raw.toByteArray(Charsets.UTF_8).toRequestBody(mediaType)
        }
    }

    private fun readBoundedBytes(stream: java.io.InputStream, maxBytes: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0L
        stream.use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) {
                    throw IOException("HTTP response exceeds $maxBytes byte cap")
                }
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    companion object {
        const val MAX_RESPONSE_BYTES: Long = 8L * 1024L * 1024L
        const val BATCH_CONCURRENCY: Int = 6

        private val SCRUBBED_RESPONSE_HEADERS = setOf("set-cookie", "cookie", "authorization")

        private val TEXT_EXACT_MIMES = setOf(
            "application/json",
            "application/xml",
            "application/javascript",
            "application/x-javascript",
            "application/ecmascript",
            "application/vnd.apple.mpegurl",
            "application/x-mpegurl",
            "application/x-www-form-urlencoded",
        )

        fun isTextMime(mime: String, sampleBytes: ByteArray): Boolean {
            if (mime.isEmpty()) {
                // Heuristic fallback when server omits Content-Type
                val limit = minOf(sampleBytes.size, 512)
                for (i in 0 until limit) {
                    if (sampleBytes[i] == 0.toByte()) return false
                }
                return true
            }
            if (mime.startsWith("text/")) return true
            if (mime.endsWith("+json") || mime.endsWith("+xml")) return true
            return mime in TEXT_EXACT_MIMES
        }
    }
}
