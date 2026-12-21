package dev.spatialfin.localsync.transport

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import dev.jdtech.jellyfin.network.SafeUrlPolicy
import dev.jdtech.jellyfin.network.UrlTargetPolicy
import dev.jdtech.jellyfin.network.newBuilderWithSsrfGuard
import dev.spatialfin.localsync.hosting.EphemeralTlsContext
import dev.spatialfin.localsync.protocol.HotspotSecurityType
import dev.spatialfin.localsync.protocol.LocalSyncFormFactor
import dev.spatialfin.localsync.protocol.LocalSyncProtocol
import dev.spatialfin.localsync.protocol.PairConfirmRequest
import dev.spatialfin.localsync.protocol.PairStartRequest
import dev.spatialfin.localsync.protocol.PairStartResponse
import dev.spatialfin.localsync.protocol.PairStatus
import dev.spatialfin.localsync.protocol.PairStatusResponse
import dev.spatialfin.localsync.protocol.QrPairRequest
import dev.spatialfin.localsync.protocol.QrPairingPayload
import java.io.EOFException
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import timber.log.Timber
import kotlin.coroutines.resume

data class HotspotLease(
    val networkRef: AtomicReference<Network?>,
    val resolvedHostIp: String,
    val release: () -> Unit,
)

data class CommitRevealHandle(
    val pairId: String,
    val sessionId: String,
    val observedSpki: String,
    val sasCode: String,
    val hostIp: String,
    val httpPort: Int,
)

data class PairedGuestSession(
    val sessionId: String,
    val peerId: String,
    val sessionToken: String,
    val hostIp: String,
    val httpPort: Int,
    val wsPort: Int,
    val hostSpki: String,
    val okHttpClient: OkHttpClient,
    val hotspotLease: HotspotLease? = null,
)

/**
 * Handles Guest connection mechanics:
 * - Guest Always-On VPN pre-flight warning.
 * - Same Wi-Fi 2.5 s TCP/TLS AP/client-isolation reachability probe.
 * - `WifiNetworkSpecifier` hotspot join (`removeCapability(NET_CAPABILITY_INTERNET)`, WPA2/WPA3
 *   `secType`, optional `bssid`, `LinkProperties` gateway/DHCP fallback, dynamic
 *   `AtomicReference<Network?>` updates + `connectionPool.evictAll()`).
 * - QR pairing (`POST /v1/pair/qr`) and non-blocking LAN commit-reveal SAS pairing.
 */
class LocalSyncGuestConnector(
    private val context: Context,
    private val baseOkHttpClient: OkHttpClient,
) {
    private val connectivityManager: ConnectivityManager? =
        context.applicationContext.getSystemService(ConnectivityManager::class.java)

    fun isAlwaysOnVpnActive(): Boolean {
        val cm = connectivityManager ?: return false
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    /**
     * Runs a 2.5 s direct TCP reachability probe to detect cruise/hotel AP/client isolation
     * before committing to Same Wi-Fi pairing.
     */
    fun probeLanReachability(
        hostIp: String,
        port: Int,
        timeoutMs: Int = ISOLATION_PROBE_TIMEOUT_MS,
        allowLoopbackForTests: Boolean = false,
    ): Boolean {
        val addr = runCatching {
            SafeUrlPolicy.validateStrictPrivateLanHostIp(hostIp, allowLoopbackForTests)
        }.getOrNull() ?: return false
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(addr, port), timeoutMs)
            }
            true
        } catch (_: IOException) {
            false
        }
    }

    /**
     * Requests a `WifiNetworkSpecifier` connection to the Host's `LocalOnlyHotspot` with
     * `NET_CAPABILITY_INTERNET` removed so Android matches an internet-less hotspot, updating
     * [HotspotLease.networkRef] dynamically across reconnects (`new netId`).
     */
    suspend fun joinHotspot(
        payload: QrPairingPayload,
        onNetworkRebound: (Network?) -> Unit = {},
    ): Result<HotspotLease> {
        val cm = connectivityManager
            ?: return Result.failure(IllegalStateException("ConnectivityManager unavailable"))
        val ssid = payload.ssid
            ?: return Result.failure(IllegalArgumentException("QR payload missing hotspot SSID"))
        val psk = payload.psk
            ?: return Result.failure(IllegalArgumentException("QR payload missing hotspot passphrase"))

        val specBuilder = WifiNetworkSpecifier.Builder().setSsid(ssid)
        when (payload.secType) {
            HotspotSecurityType.WPA3_SAE -> specBuilder.setWpa3Passphrase(psk)
            HotspotSecurityType.WPA2, null -> specBuilder.setWpa2Passphrase(psk)
        }
        payload.bssid?.let { rawBssid ->
            runCatching { MacAddress.fromString(rawBssid) }.getOrNull()?.let { mac ->
                specBuilder.setBssid(mac)
            }
        }

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specBuilder.build())
            .build()

        val networkRef = AtomicReference<Network?>(null)
        val resolvedIpRef = AtomicReference(payload.ip)

        val leaseResult = withTimeoutOrNull(HOTSPOT_CONNECT_TIMEOUT_MS) {
            suspendCancellableCoroutine<Result<HotspotLease>> { cont ->
                val callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        networkRef.set(network)
                        onNetworkRebound(network)
                        if (cont.isActive) {
                            val lease = HotspotLease(
                                networkRef = networkRef,
                                resolvedHostIp = resolvedIpRef.get(),
                                release = {
                                    networkRef.set(null)
                                    runCatching { cm.unregisterNetworkCallback(this) }
                                },
                            )
                            cont.resume(Result.success(lease))
                        }
                    }

                    override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                        networkRef.set(network)
                        resolveAuthoritativeHostIp(payload.ip, linkProperties)?.let {
                            resolvedIpRef.set(it)
                        }
                    }

                    override fun onLost(network: Network) {
                        if (networkRef.compareAndSet(network, null)) {
                            onNetworkRebound(null)
                        }
                    }

                    override fun onUnavailable() {
                        if (cont.isActive) {
                            cont.resume(
                                Result.failure(
                                    IOException("Could not connect to Host offline hotspot (cancelled or timed out)"),
                                ),
                            )
                        }
                    }
                }
                cm.requestNetwork(request, callback, HOTSPOT_CONNECT_TIMEOUT_MS.toInt())
                cont.invokeOnCancellation {
                    runCatching { cm.unregisterNetworkCallback(callback) }
                }
            }
        }

        return leaseResult ?: Result.failure(IOException("Timed out waiting for hotspot confirmation"))
    }

    /**
     * Builds a per-session SPKI-pinned, `Network`-bound, SSRF-hardened [OkHttpClient] with
     * `PRIVATE_LAN_ONLY`, `maxRedirects = 0`, `X-SyncPlay-Token` auth header, and automatic
     * keep-alive retry on idle `EOFException`/`ProtocolException`.
     */
    fun buildPinnedSessionClient(
        hostSpkiSha256: String,
        sessionToken: String?,
        networkRef: AtomicReference<Network?>? = null,
        allowLoopbackForTests: Boolean = false,
    ): OkHttpClient {
        val (sslContext, trustManager, hostnameVerifier) =
            EphemeralTlsContext.createPinnedClientTls(hostSpkiSha256)
        val binder: ((Socket) -> Unit)? = networkRef?.let { ref ->
            { socket ->
                val net = ref.get()
                    ?: throw IOException("Hotspot Wi-Fi network is currently unavailable")
                net.bindSocket(socket)
            }
        }
        val builder = baseOkHttpClient
            .newBuilderWithSsrfGuard(
                policy = UrlTargetPolicy.PRIVATE_LAN_ONLY,
                allowLoopbackForTests = allowLoopbackForTests,
                allowCrossOriginRedirects = false,
                maxRedirects = 0,
                networkBinder = binder,
            )
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier(hostnameVerifier)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .addInterceptor(IdleKeepAliveRetryInterceptor())

        if (!sessionToken.isNullOrBlank()) {
            builder.addInterceptor { chain ->
                val authed = chain.request().newBuilder()
                    .header(LocalSyncProtocol.AUTH_HEADER_NAME, sessionToken)
                    .build()
                chain.proceed(authed)
            }
        }
        return builder.build()
    }

    /** Executes `POST /v1/pair/qr` over an SPKI-pinned TLS client and returns a ready session. */
    fun pairWithQr(
        payload: QrPairingPayload,
        hostIp: String,
        deviceName: String,
        formFactor: LocalSyncFormFactor,
        hotspotLease: HotspotLease? = null,
        allowLoopbackForTests: Boolean = false,
    ): Result<PairedGuestSession> = runCatching {
        SafeUrlPolicy.validateStrictPrivateLanHostIp(hostIp, allowLoopbackForTests)
        val pairClient = buildPinnedSessionClient(
            hostSpkiSha256 = payload.spki,
            sessionToken = null,
            networkRef = hotspotLease?.networkRef,
            allowLoopbackForTests = allowLoopbackForTests,
        )
        val reqBody = LocalSyncProtocol.json
            .encodeToString(QrPairRequest(deviceName = deviceName, formFactor = formFactor, sec = payload.sec))
            .toRequestBody(JSON_MEDIA_TYPE)
        val request = Request.Builder()
            .url("https://$hostIp:${payload.port}/v1/pair/qr")
            .post(reqBody)
            .build()
        val statusResp = pairClient.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("QR pairing failed (HTTP ${resp.code})")
            }
            val body = resp.body.string()
            LocalSyncProtocol.json.decodeFromString<PairStatusResponse>(body)
        }
        val peerId = statusResp.peerId ?: throw IOException("Missing peerId")
        val token = statusResp.sessionToken ?: throw IOException("Missing sessionToken")
        val wsPort = statusResp.wsPort ?: throw IOException("Missing wsPort")
        val sessionId = statusResp.sessionId ?: payload.sid

        val authedClient = buildPinnedSessionClient(
            hostSpkiSha256 = payload.spki,
            sessionToken = token,
            networkRef = hotspotLease?.networkRef,
            allowLoopbackForTests = allowLoopbackForTests,
        )
        PairedGuestSession(
            sessionId = sessionId,
            peerId = peerId,
            sessionToken = token,
            hostIp = hostIp,
            httpPort = payload.port,
            wsPort = wsPort,
            hostSpki = payload.spki,
            okHttpClient = authedClient,
            hotspotLease = hotspotLease,
        )
    }

    /**
     * Runs steps 1–4 of the LAN commit-reveal SAS handshake (`/v1/pair/start` -> `/v1/pair/confirm`),
     * returning a [CommitRevealHandle] containing the derived 6-character Crockford SAS code
     * (`XXX-XXX`) to display alongside the Host's approval prompt.
     */
    fun startCommitRevealPairing(
        hostIp: String,
        httpPort: Int,
        deviceName: String,
        formFactor: LocalSyncFormFactor,
        allowLoopbackForTests: Boolean = false,
    ): Result<CommitRevealHandle> = runCatching {
        SafeUrlPolicy.validateStrictPrivateLanHostIp(hostIp, allowLoopbackForTests)
        val observedSpkiRef = AtomicReference<String?>(null)
        val (sslContext, trustManager, hostnameVerifier) =
            EphemeralTlsContext.createTofuProbeClientTls { spki -> observedSpkiRef.compareAndSet(null, spki) }
        val tofuClient = baseOkHttpClient
            .newBuilderWithSsrfGuard(
                policy = UrlTargetPolicy.PRIVATE_LAN_ONLY,
                allowLoopbackForTests = allowLoopbackForTests,
                allowCrossOriginRedirects = false,
                maxRedirects = 0,
            )
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier(hostnameVerifier)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

        val clientNonce = EphemeralTlsContext.generateRandomTokenBase64Url(16)
        val clientCommit = EphemeralTlsContext.computeNonceCommitment(clientNonce)

        val startReq = Request.Builder()
            .url("https://$hostIp:$httpPort/v1/pair/start")
            .post(
                LocalSyncProtocol.json
                    .encodeToString(
                        PairStartRequest(
                            deviceName = deviceName,
                            formFactor = formFactor,
                            clientCommit = clientCommit,
                        ),
                    )
                    .toRequestBody(JSON_MEDIA_TYPE),
            )
            .build()

        val startResp = tofuClient.newCall(startReq).execute().use { resp ->
            if (resp.code != 202 && !resp.isSuccessful) {
                throw IOException("Pairing start rejected (HTTP ${resp.code})")
            }
            LocalSyncProtocol.json.decodeFromString<PairStartResponse>(resp.body.string())
        }
        val observedSpki = observedSpkiRef.get()
            ?: throw IOException("Failed to capture Host TLS SPKI fingerprint")

        // Pin subsequent confirm request to the exact SPKI observed during /start.
        val pinnedClient = buildPinnedSessionClient(
            hostSpkiSha256 = observedSpki,
            sessionToken = null,
            allowLoopbackForTests = allowLoopbackForTests,
        )
        val confirmReq = Request.Builder()
            .url("https://$hostIp:$httpPort/v1/pair/confirm")
            .post(
                LocalSyncProtocol.json
                    .encodeToString(PairConfirmRequest(pairId = startResp.pairId, clientNonce = clientNonce))
                    .toRequestBody(JSON_MEDIA_TYPE),
            )
            .build()
        pinnedClient.newCall(confirmReq).execute().use { resp ->
            if (resp.code != 202 && !resp.isSuccessful) {
                throw IOException("Pairing confirm rejected (HTTP ${resp.code})")
            }
        }

        val sasCode = EphemeralTlsContext.deriveCommitRevealSas(
            tlsPeerSpki = observedSpki,
            sessionId = startResp.sessionId,
            clientNonce = clientNonce,
            serverNonce = startResp.serverNonce,
        )
        CommitRevealHandle(
            pairId = startResp.pairId,
            sessionId = startResp.sessionId,
            observedSpki = observedSpki,
            sasCode = sasCode,
            hostIp = hostIp,
            httpPort = httpPort,
        )
    }

    /** Polls `GET /v1/pair/status?pairId=...` over the pinned TLS channel until Host approves/rejects. */
    suspend fun awaitCommitRevealApproval(
        handle: CommitRevealHandle,
        pollIntervalMs: Long = 500L,
        timeoutMs: Long = 60_000L,
        allowLoopbackForTests: Boolean = false,
    ): Result<PairedGuestSession> = runCatching {
        val pinnedClient = buildPinnedSessionClient(
            hostSpkiSha256 = handle.observedSpki,
            sessionToken = null,
            allowLoopbackForTests = allowLoopbackForTests,
        )
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            val req = Request.Builder()
                .url("https://${handle.hostIp}:${handle.httpPort}/v1/pair/status?pairId=${handle.pairId}")
                .get()
                .build()
            val statusResp = pinnedClient.newCall(req).execute().use { resp ->
                LocalSyncProtocol.json.decodeFromString<PairStatusResponse>(resp.body.string())
            }
            when (statusResp.status) {
                PairStatus.PENDING -> delay(pollIntervalMs)
                PairStatus.APPROVED -> {
                    val peerId = statusResp.peerId ?: throw IOException("Missing peerId")
                    val token = statusResp.sessionToken ?: throw IOException("Missing sessionToken")
                    val wsPort = statusResp.wsPort ?: throw IOException("Missing wsPort")
                    val authedClient = buildPinnedSessionClient(
                        hostSpkiSha256 = handle.observedSpki,
                        sessionToken = token,
                        allowLoopbackForTests = allowLoopbackForTests,
                    )
                    return@runCatching PairedGuestSession(
                        sessionId = handle.sessionId,
                        peerId = peerId,
                        sessionToken = token,
                        hostIp = handle.hostIp,
                        httpPort = handle.httpPort,
                        wsPort = wsPort,
                        hostSpki = handle.observedSpki,
                        okHttpClient = authedClient,
                    )
                }

                PairStatus.REJECTED -> throw IOException("Host declined the join request")
                PairStatus.EXPIRED -> throw IOException("Pairing request expired")
            }
        }
        throw IOException("Timed out waiting for Host approval")
    }

    private fun resolveAuthoritativeHostIp(qrIp: String, linkProperties: LinkProperties): String? {
        if (runCatching { SafeUrlPolicy.validateStrictPrivateLanHostIp(qrIp) }.isSuccess) {
            return qrIp
        }
        val gateway = linkProperties.routes
            .firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }
            ?.gateway?.hostAddress
        if (gateway != null && runCatching { SafeUrlPolicy.validateStrictPrivateLanHostIp(gateway) }.isSuccess) {
            return gateway
        }
        val dhcp = linkProperties.dhcpServerAddress?.hostAddress
        if (dhcp != null && runCatching { SafeUrlPolicy.validateStrictPrivateLanHostIp(dhcp) }.isSuccess) {
            return dhcp
        }
        return null
    }

    /** Retries idempotent GET/HEAD once when an idle keep-alive socket was closed by Host. */
    private class IdleKeepAliveRetryInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            return try {
                chain.proceed(request)
            } catch (e: IOException) {
                val isIdempotent = request.method == "GET" || request.method == "HEAD"
                val isIdleClose = e is EOFException || e is ProtocolException
                if (isIdempotent && isIdleClose) {
                    Timber.d("LocalSyncPlay: retrying idempotent %s after idle keep-alive close", request.method)
                    chain.proceed(request)
                } else {
                    throw e
                }
            }
        }
    }

    companion object {
        const val ISOLATION_PROBE_TIMEOUT_MS: Int = 2_500
        const val HOTSPOT_CONNECT_TIMEOUT_MS: Long = 45_000L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
