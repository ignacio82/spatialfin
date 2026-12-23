package dev.jdtech.jellyfin.plugins.runtime.handoff

import android.content.Context
import android.net.ConnectivityManager
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.jdtech.jellyfin.network.PhysicalLanAddressResolver
import dev.jdtech.jellyfin.plugins.contract.AuthCaptureRequest
import dev.jdtech.jellyfin.plugins.contract.AuthHandoffSessionInfo
import dev.jdtech.jellyfin.plugins.contract.AuthHandoffSpec
import dev.jdtech.jellyfin.plugins.contract.CapturedAuthBundle
import dev.jdtech.jellyfin.plugins.contract.PluginAuthHandoffServer
import dev.jdtech.jellyfin.security.EphemeralTlsIdentity
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import timber.log.Timber

/**
 * Ephemeral SPKI-pinned TLS LAN server for TV / XR -> Phone plugin sign-in & CAPTCHA handoff.
 *
 * - `120 s` initial scan TTL; single-claim `GET /handoff/spec` transitions to a `180 s` completion
 *   lease (any second `GET /handoff/spec` receives `409 Conflict`).
 * - Single-use `X-Handoff-Token` checked in constant time; `5` bad attempts lock out (`429`).
 * - Bounded `64 KiB` request body; strictly TLS 1.3 / TLS 1.2 intersected with `supportedProtocols`.
 */
@Singleton
class PluginAuthTlsHandoffServerImpl internal constructor(
    private val addressSupplier: () -> InetAddress?,
    private val scanTtlMs: Long = SCAN_TTL_MS,
    private val completionLeaseMs: Long = COMPLETION_LEASE_MS,
) : PluginAuthHandoffServer {

    @Inject
    constructor(
        @ApplicationContext context: Context,
    ) : this(
        addressSupplier = {
            PhysicalLanAddressResolver.resolvePhysicalLanAddresses(
                context.getSystemService(ConnectivityManager::class.java),
                includeVpn = false,
            ).firstOrNull()
        },
    )

    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val lock = Any()

    @Volatile
    private var activeSession: ActiveHandoff? = null

    private class ActiveHandoff(
        val sessionId: String,
        val serverSocket: SSLServerSocket,
        val scope: CoroutineScope,
        val tokenBytes: ByteArray,
        val spec: AuthHandoffSpec,
        val resultDeferred: CompletableDeferred<Result<CapturedAuthBundle>>,
        val specClaimed: AtomicBoolean = AtomicBoolean(false),
        val completed: AtomicBoolean = AtomicBoolean(false),
        val failedAttempts: AtomicInteger = AtomicInteger(0),
        @Volatile var deadlineAtMs: Long,
    ) {
        fun closeQuietly() {
            runCatching { serverSocket.close() }
            scope.cancel()
        }
    }

    override suspend fun startSession(
        request: AuthCaptureRequest,
        deviceName: String,
    ): Result<Pair<AuthHandoffSessionInfo, suspend () -> Result<CapturedAuthBundle>>> = runCatching {
        cancelActiveSession()
        val bindAddr = addressSupplier()
            ?: throw IOException("No active physical LAN interface found for auth handoff")
        val sessionId = UUID.randomUUID().toString()
        val identity = EphemeralTlsIdentity.generate(sessionId = sessionId, cnPrefix = "spatialfin-auth-handoff")
        val tokenHex = EphemeralTlsIdentity.generateRandomTokenHex(byteCount = 24)
        val serverSocket = (identity.serverSocketFactory.createServerSocket(0, 8, bindAddr) as SSLServerSocket).apply {
            enabledProtocols = EphemeralTlsIdentity.selectEnabledTlsProtocols(supportedProtocols)
            needClientAuth = false
            reuseAddress = true
        }
        val port = serverSocket.localPort
        val hostIp = bindAddr.hostAddress ?: throw IOException("Unable to determine LAN IP")
        val now = System.currentTimeMillis()
        val expiresAt = now + scanTtlMs

        val spec = AuthHandoffSpec(
            deviceName = deviceName,
            pluginId = request.pluginId,
            pluginName = request.pluginName,
            mode = request.mode,
            url = request.url,
            completionUrl = request.completionUrl,
            userAgent = request.userAgent,
            cookiesToFind = request.cookiesToFind,
            headersToFind = request.headersToFind,
            domainHeadersToFind = request.domainHeadersToFind,
            cookiesExclHttpOnly = request.cookiesExclHttpOnly,
            allowUrls = request.allowUrls,
        )

        val deferred = CompletableDeferred<Result<CapturedAuthBundle>>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val session = ActiveHandoff(
            sessionId = sessionId,
            serverSocket = serverSocket,
            scope = scope,
            tokenBytes = tokenHex.toByteArray(Charsets.US_ASCII),
            spec = spec,
            resultDeferred = deferred,
            deadlineAtMs = expiresAt,
        )
        synchronized(lock) { activeSession = session }

        // Watchdog timer enforcing scan TTL (120 s) or completion lease (180 s after claim)
        scope.launch {
            while (!deferred.isCompleted) {
                val remaining = session.deadlineAtMs - System.currentTimeMillis()
                if (remaining <= 0L) {
                    deferred.complete(Result.failure(IOException("Auth handoff session expired")))
                    session.closeQuietly()
                    synchronized(lock) { if (activeSession === session) activeSession = null }
                    break
                }
                delay(minOf(remaining, 500L))
            }
        }

        // Accept loop
        scope.launch {
            while (!serverSocket.isClosed && !deferred.isCompleted) {
                val client = try {
                    serverSocket.accept() as SSLSocket
                } catch (_: IOException) {
                    break
                }
                scope.launch {
                    handleClient(session, client)
                }
            }
        }

        val qrPayload = buildString {
            append("sfauth://v1?ip=").append(URLEncoder.encode(hostIp, "UTF-8"))
            append("&port=").append(port)
            append("&pin=").append(URLEncoder.encode(identity.spkiSha256Base64Url, "UTF-8"))
            append("&token=").append(tokenHex)
            append("&plugin=").append(URLEncoder.encode(request.pluginId, "UTF-8"))
            append("&mode=").append(request.mode.name)
        }

        val info = AuthHandoffSessionInfo(
            qrPayload = qrPayload,
            lanIp = hostIp,
            port = port,
            expiresAtMs = expiresAt,
        )
        val awaiter: suspend () -> Result<CapturedAuthBundle> = {
            try {
                deferred.await()
            } finally {
                synchronized(lock) {
                    if (activeSession === session) activeSession = null
                }
                session.closeQuietly()
            }
        }
        info to awaiter
    }

    override fun cancelActiveSession() {
        val current = synchronized(lock) {
            val c = activeSession
            activeSession = null
            c
        } ?: return
        current.resultDeferred.complete(Result.failure(IOException("Auth handoff cancelled")))
        current.closeQuietly()
    }

    private fun handleClient(session: ActiveHandoff, socket: SSLSocket) {
        socket.use { s ->
            try {
                s.soTimeout = SOCKET_TIMEOUT_MS
                s.startHandshake()
                val input = BufferedInputStream(s.inputStream)
                val head = readHttpHead(input) ?: run {
                    writeResponse(s, 400, """{"error":"malformed_request"}""")
                    return
                }
                if (session.failedAttempts.get() >= MAX_FAILED_ATTEMPTS) {
                    writeResponse(s, 429, """{"error":"too_many_attempts"}""")
                    return
                }
                val providedToken = head.headers["x-handoff-token"]?.trim().orEmpty()
                if (!MessageDigest.isEqual(session.tokenBytes, providedToken.toByteArray(Charsets.US_ASCII))) {
                    val attempts = session.failedAttempts.incrementAndGet()
                    if (attempts >= MAX_FAILED_ATTEMPTS) {
                        session.resultDeferred.complete(Result.failure(SecurityException("Handoff locked out after $attempts failed attempts")))
                        writeResponse(s, 429, """{"error":"locked_out"}""")
                    } else {
                        writeResponse(s, 401, """{"error":"unauthorized"}""")
                    }
                    return
                }

                when {
                    head.method == "GET" && head.path == "/handoff/spec" -> {
                        if (!session.specClaimed.compareAndSet(false, true)) {
                            writeResponse(s, 409, """{"error":"already_claimed"}""")
                            return
                        }
                        session.deadlineAtMs = System.currentTimeMillis() + completionLeaseMs
                        val payload = json.encodeToString(session.spec)
                        writeResponse(s, 200, payload)
                    }
                    head.method == "POST" && head.path == "/handoff/complete" -> {
                        val contentLength = head.headers["content-length"]?.toIntOrNull() ?: -1
                        if (contentLength < 0 || contentLength > MAX_BODY_BYTES) {
                            writeResponse(s, 413, """{"error":"payload_too_large"}""")
                            return
                        }
                        val bodyBytes = readExactBytes(input, contentLength) ?: run {
                            writeResponse(s, 400, """{"error":"incomplete_body"}""")
                            return
                        }
                        if (!session.completed.compareAndSet(false, true)) {
                            writeResponse(s, 409, """{"error":"already_completed"}""")
                            return
                        }
                        val bundle = runCatching {
                            json.decodeFromString<CapturedAuthBundle>(String(bodyBytes, Charsets.UTF_8))
                        }.getOrElse {
                            session.completed.set(false)
                            writeResponse(s, 400, """{"error":"invalid_json"}""")
                            return
                        }
                        writeResponse(s, 200, """{"ok":true}""")
                        session.resultDeferred.complete(Result.success(bundle))
                    }
                    else -> writeResponse(s, 404, """{"error":"not_found"}""")
                }
            } catch (t: Throwable) {
                Timber.d(t, "PluginAuthTlsHandoffServerImpl client error")
            }
        }
    }

    private data class ParsedHttpHead(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
    )

    private fun readHttpHead(input: BufferedInputStream): ParsedHttpHead? {
        val baos = ByteArrayOutputStream()
        var matched = 0
        while (baos.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b == -1) return null
            baos.write(b)
            matched = when {
                matched == 0 && b == '\r'.code -> 1
                matched == 1 && b == '\n'.code -> 2
                matched == 2 && b == '\r'.code -> 3
                matched == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (matched == 4) break
        }
        if (matched != 4) return null
        val lines = baos.toString(Charsets.ISO_8859_1.name()).split("\r\n").filter { it.isNotEmpty() }
        val reqLine = lines.firstOrNull()?.split(' ') ?: return null
        if (reqLine.size < 2) return null
        val headers = LinkedHashMap<String, String>()
        for (i in 1 until lines.size) {
            val colon = lines[i].indexOf(':')
            if (colon > 0) {
                headers[lines[i].substring(0, colon).trim().lowercase()] = lines[i].substring(colon + 1).trim()
            }
        }
        return ParsedHttpHead(method = reqLine[0].uppercase(), path = reqLine[1].substringBefore('?'), headers = headers)
    }

    private fun readExactBytes(input: BufferedInputStream, length: Int): ByteArray? {
        val buf = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val n = input.read(buf, offset, length - offset)
            if (n == -1) return null
            offset += n
        }
        return buf
    }

    private fun writeResponse(socket: SSLSocket, status: Int, jsonBody: String) {
        val bytes = jsonBody.toByteArray(Charsets.UTF_8)
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            404 -> "Not Found"
            409 -> "Conflict"
            413 -> "Payload Too Large"
            429 -> "Too Many Requests"
            else -> "Error"
        }
        val header = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        val out = socket.outputStream
        out.write(header.toByteArray(Charsets.ISO_8859_1))
        out.write(bytes)
        out.flush()
    }

    companion object {
        const val SCAN_TTL_MS = 120_000L
        const val COMPLETION_LEASE_MS = 180_000L
        private const val SOCKET_TIMEOUT_MS = 10_000
        private const val MAX_HEADER_BYTES = 8 * 1024
        private const val MAX_BODY_BYTES = 64 * 1024
        const val MAX_FAILED_ATTEMPTS = 5
    }
}
