package dev.jdtech.jellyfin.plugins.runtime.handoff

import dev.jdtech.jellyfin.network.UrlTargetPolicy
import dev.jdtech.jellyfin.network.withSsrfGuard
import dev.jdtech.jellyfin.plugins.contract.AuthHandoffQrData
import dev.jdtech.jellyfin.plugins.contract.AuthHandoffSpec
import dev.jdtech.jellyfin.plugins.contract.CapturedAuthBundle
import dev.jdtech.jellyfin.plugins.contract.PluginAuthHandoffClient
import dev.jdtech.jellyfin.security.EphemeralTlsIdentity
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

@Singleton
class PluginAuthTlsHandoffClientImpl internal constructor(
    private val allowLoopbackForTests: Boolean,
) : PluginAuthHandoffClient {

    @Inject
    constructor() : this(allowLoopbackForTests = false)

    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    private fun buildPinnedClient(spkiPin: String): OkHttpClient {
        val (sslContext, trustManager, hostnameVerifier) =
            EphemeralTlsIdentity.createPinnedClientTls(spkiPin)
        return OkHttpClient.Builder()
            .withSsrfGuard(
                policy = UrlTargetPolicy.PUBLIC_OR_LAN,
                allowLoopbackForTests = allowLoopbackForTests,
                allowCrossOriginRedirects = false,
            )
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier(hostnameVerifier)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    override suspend fun fetchSpec(qr: AuthHandoffQrData): Result<AuthHandoffSpec> = withContext(Dispatchers.IO) {
        runCatching {
            val client = buildPinnedClient(qr.spkiPinSha256B64Url)
            val hostPart = if (qr.ip.contains(':')) "[${qr.ip}]" else qr.ip
            val url = "https://$hostPart:${qr.port}/handoff/spec"
            val req = Request.Builder()
                .url(url)
                .header("X-Handoff-Token", qr.tokenHex)
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("Handoff spec fetch failed (HTTP ${resp.code})")
                }
                val body = resp.body.string()
                val spec = json.decodeFromString<AuthHandoffSpec>(body)
                if (spec.pluginId != qr.pluginId) {
                    throw SecurityException("Handoff spec pluginId mismatch: expected ${qr.pluginId}, got ${spec.pluginId}")
                }
                if (!spec.url.startsWith("https://", ignoreCase = true)) {
                    throw SecurityException("Handoff spec loginUrl must use https://")
                }
                spec
            }
        }
    }

    override suspend fun submitBundle(
        qr: AuthHandoffQrData,
        bundle: CapturedAuthBundle,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val client = buildPinnedClient(qr.spkiPinSha256B64Url)
            val hostPart = if (qr.ip.contains(':')) "[${qr.ip}]" else qr.ip
            val url = "https://$hostPart:${qr.port}/handoff/complete"
            val bodyBytes = json.encodeToString(bundle).toByteArray(Charsets.UTF_8)
            val req = Request.Builder()
                .url(url)
                .header("X-Handoff-Token", qr.tokenHex)
                .post(bodyBytes.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("Handoff bundle submit failed (HTTP ${resp.code})")
                }
            }
        }
    }
}
