package dev.spatialfin.localsync.hosting

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import dev.jdtech.jellyfin.network.HttpRangeParser
import dev.spatialfin.localsync.protocol.LocalSyncFormFactor
import dev.spatialfin.localsync.protocol.LocalSyncProtocol
import dev.spatialfin.localsync.protocol.PairConfirmRequest
import dev.spatialfin.localsync.protocol.PairStartRequest
import dev.spatialfin.localsync.protocol.PairStartResponse
import dev.spatialfin.localsync.protocol.PairStatus
import dev.spatialfin.localsync.protocol.PairStatusResponse
import dev.spatialfin.localsync.protocol.QrPairRequest
import dev.spatialfin.localsync.protocol.SessionManifest
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlinx.serialization.encodeToString
import timber.log.Timber

data class PendingSasApproval(
    val pairId: String,
    val sourceIp: String,
    val deviceName: String,
    val formFactor: LocalSyncFormFactor,
    val sasCode: String,
    val createdMonoMs: Long,
)

data class IssuedPeerCredential(
    val peerId: String,
    val deviceName: String,
    val formFactor: LocalSyncFormFactor,
    val sessionToken: String,
)

/**
 * Compact keep-alive HTTPS Range, pairing, manifest, subtitle, and `/fonts.bundle` server bound
 * directly to the resolved SoftAP or physical LAN [InetAddress].
 *
 * Security invariants:
 * - Registers every accepted socket in [activeSockets] BEFORE checking [isAppLocked] (no TOCTOU).
 * - Immediately closes all active HTTP sockets and returns `423 Locked` while App Lock is engaged.
 * - Enforces a cumulative 5 s handshake/header deadline and 8 KiB / 32-header caps.
 * - Enforces per-IP pairing rate limiting without rotating Host QR secrets for other Guests.
 * - Authenticates media/manifest endpoints strictly via constant-time `X-SyncPlay-Token` header.
 */
class LocalSyncHttpServer(
    private val sessionId: String,
    private val hostName: String,
    private val tlsContext: EphemeralTlsContext,
    private val bindAddress: InetAddress,
    private val assetRegistry: LocalSyncAssetRegistry,
    private val wsPortProvider: () -> Int,
    private val isLobbyOpen: () -> Boolean,
    private val isAppLocked: () -> Boolean,
    private val canAcceptGuest: () -> Boolean,
    private val onPendingApprovalChanged: (List<PendingSasApproval>) -> Unit = {},
    private val onPeerPaired: (IssuedPeerCredential) -> Unit = {},
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private data class PendingPairRecord(
        val pairId: String,
        val sourceIp: String,
        val deviceName: String,
        val formFactor: LocalSyncFormFactor,
        val clientCommit: String,
        val serverNonce: String,
        val createdMonoMs: Long,
        @Volatile var sasCode: String? = null,
        @Volatile var status: PairStatus = PairStatus.PENDING,
        @Volatile var credential: IssuedPeerCredential? = null,
    )

    private data class FailureRecord(
        var failedAttempts: Int = 0,
        var lockedUntilMonoMs: Long = 0L,
    )

    private val running = AtomicBoolean(false)
    private var serverSocket: SSLServerSocket? = null
    private var acceptThread: Thread? = null
    private var workers: ExecutorService? = null
    private val connectionPermits = Semaphore(MAX_CONCURRENT_HTTP_SOCKETS)
    private val activeSockets = CopyOnWriteArraySet<Socket>()

    @Volatile
    var lobbyQrSecret: String = EphemeralTlsContext.generateRandomTokenBase64Url(16)
        private set

    private val issuedTokens = ConcurrentHashMap<String, IssuedPeerCredential>()
    private val pendingPairs = ConcurrentHashMap<String, PendingPairRecord>()
    private val ipFailures = ConcurrentHashMap<String, FailureRecord>()

    val totalBytesServed = AtomicLong(0L)
    val totalHttpErrors = AtomicLong(0L)

    val boundPort: Int
        get() = serverSocket?.localPort ?: -1

    fun rotateQrSecret(): String {
        val next = EphemeralTlsContext.generateRandomTokenBase64Url(16)
        lobbyQrSecret = next
        return next
    }

    fun start(): Int {
        if (!running.compareAndSet(false, true)) return boundPort
        val ss = (tlsContext.serverSocketFactory.createServerSocket(0, 16, bindAddress) as SSLServerSocket)
            .apply {
                reuseAddress = true
                enabledProtocols = supportedProtocols.filter {
                    it == "TLSv1.3" || it == "TLSv1.2"
                }.toTypedArray().ifEmpty { enabledProtocols }
            }
        serverSocket = ss
        workers = Executors.newCachedThreadPool()
        acceptThread = Thread(::acceptLoop, "LocalSyncHttpAccept").apply {
            isDaemon = true
            start()
        }
        return ss.localPort
    }

    fun stop() {
        if (!running.compareAndSet(false, false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        closeActiveMediaSockets()
        workers?.shutdownNow()
        workers = null
        pendingPairs.clear()
        notifyPendingApprovals()
    }

    /**
     * Immediately closes all in-flight HTTP sockets (invoked when `AppLockObserver` transitions
     * to `LOCKED` or on shutdown). The listening socket remains open during the 5-minute App Lock
     * grace window so new media requests receive `423 Locked`.
     */
    fun closeActiveMediaSockets() {
        for (socket in activeSockets) {
            runCatching { socket.close() }
        }
        activeSockets.clear()
    }

    /** Resolves a bearer token in constant time; returns the peerId if valid, null otherwise. */
    fun authenticateToken(providedToken: String?): IssuedPeerCredential? {
        if (providedToken.isNullOrBlank()) return null
        val providedBytes = providedToken.trim().toByteArray(Charsets.UTF_8)
        for ((storedToken, cred) in issuedTokens) {
            if (MessageDigest.isEqual(providedBytes, storedToken.toByteArray(Charsets.UTF_8))) {
                return cred
            }
        }
        return null
    }

    fun approvePendingPair(pairId: String): IssuedPeerCredential? {
        val record = pendingPairs[pairId] ?: return null
        if (record.sasCode == null || record.status != PairStatus.PENDING) return null
        if (!canAcceptGuest()) {
            record.status = PairStatus.REJECTED
            notifyPendingApprovals()
            return null
        }
        val cred = issueCredential(record.deviceName, record.formFactor)
        record.credential = cred
        record.status = PairStatus.APPROVED
        notifyPendingApprovals()
        onPeerPaired(cred)
        return cred
    }

    fun rejectPendingPair(pairId: String) {
        val record = pendingPairs[pairId] ?: return
        if (record.status == PairStatus.PENDING) {
            record.status = PairStatus.REJECTED
            notifyPendingApprovals()
        }
    }

    private fun issueCredential(
        deviceName: String,
        formFactor: LocalSyncFormFactor,
    ): IssuedPeerCredential {
        val peerId = "peer_${UUID.randomUUID().toString().substring(0, 8)}"
        val token = EphemeralTlsContext.generateRandomTokenBase64Url(32)
        val cred = IssuedPeerCredential(
            peerId = peerId,
            deviceName = deviceName,
            formFactor = formFactor,
            sessionToken = token,
        )
        issuedTokens[token] = cred
        return cred
    }

    private fun acceptLoop() {
        val ss = serverSocket ?: return
        while (running.get() && !ss.isClosed) {
            val client = try {
                ss.accept()
            } catch (_: SocketException) {
                break
            } catch (e: IOException) {
                if (running.get()) Timber.w(e, "LocalSyncPlay: HTTPS accept error")
                continue
            }
            if (!connectionPermits.tryAcquire()) {
                runCatching { client.close() }
                continue
            }
            workers?.execute { handleClient(client) }
        }
    }

    private fun handleClient(socket: Socket) {
        // Register socket BEFORE checking App Lock to eliminate check-then-act race.
        activeSockets.add(socket)
        try {
            socket.tcpNoDelay = true
            runCatching { socket.sendBufferSize = SOCKET_SEND_BUFFER_BYTES }
            socket.soTimeout = HEADER_DEADLINE_MS.toInt()
            if (socket is SSLSocket) {
                socket.startHandshake()
            }

            val bufferedIn = BufferedInputStream(socket.getInputStream(), 8 * 1024)
            val output = socket.getOutputStream()
            val remoteIp = socket.inetAddress?.hostAddress ?: "unknown"

            var requestsHandled = 0
            while (running.get() && !socket.isClosed && requestsHandled < MAX_KEEP_ALIVE_REQUESTS) {
                socket.soTimeout = if (requestsHandled == 0) {
                    HEADER_DEADLINE_MS.toInt()
                } else {
                    KEEP_ALIVE_IDLE_TIMEOUT_MS.toInt()
                }
                val deadline = clockMs() + HEADER_DEADLINE_MS
                val head = HttpRangeParser.readHttpRequestHead(
                    input = bufferedIn,
                    deadlineMs = deadline,
                    clockMs = clockMs,
                ) ?: break
                if (head.timedOut) {
                    if (requestsHandled == 0) {
                        sendStatus(output, 408, "Request Timeout", close = true)
                    }
                    break
                }
                if (head.tooLarge) {
                    sendStatus(output, 431, "Request Header Fields Too Large", close = true)
                    break
                }

                requestsHandled++
                val keepAlive = !head.headers["connection"].equals("close", ignoreCase = true)
                val shouldKeepOpen = dispatchRequest(
                    requestLine = head.requestLine,
                    headers = head.headers,
                    input = bufferedIn,
                    output = output,
                    remoteIp = remoteIp,
                    keepAlive = keepAlive,
                )
                if (!shouldKeepOpen) break
            }
        } catch (_: EOFException) {
            // Normal keep-alive peer close
        } catch (_: SocketException) {
            // Normal teardown or App Lock close
        } catch (e: Exception) {
            if (running.get()) {
                totalHttpErrors.incrementAndGet()
                Timber.d(e, "LocalSyncPlay: HTTPS connection closed")
            }
        } finally {
            activeSockets.remove(socket)
            runCatching { socket.close() }
            connectionPermits.release()
        }
    }

    private fun dispatchRequest(
        requestLine: String,
        headers: Map<String, String>,
        input: InputStream,
        output: OutputStream,
        remoteIp: String,
        keepAlive: Boolean,
    ): Boolean {
        val parts = requestLine.split(" ")
        if (parts.size < 2) {
            sendStatus(output, 400, "Bad Request", close = true)
            return false
        }
        val method = parts[0].uppercase()
        val rawTarget = parts[1]
        val path = rawTarget.substringBefore('?')
        val query = rawTarget.substringAfter('?', "")

        // Pairing routes (unauthenticated, lobby-gated, per-IP rate-limited)
        when {
            method == "POST" && path == "/v1/pair/qr" -> {
                handleQrPair(headers, input, output, remoteIp, keepAlive)
                return keepAlive
            }

            method == "POST" && path == "/v1/pair/start" -> {
                handlePairStart(headers, input, output, remoteIp, keepAlive)
                return keepAlive
            }

            method == "POST" && path == "/v1/pair/confirm" -> {
                handlePairConfirm(headers, input, output, remoteIp, keepAlive)
                return keepAlive
            }

            method == "GET" && path == "/v1/pair/status" -> {
                handlePairStatus(query, output, keepAlive)
                return keepAlive
            }
        }

        // All remaining routes require X-SyncPlay-Token header
        val token = headers[LocalSyncProtocol.AUTH_HEADER_NAME.lowercase()]
        val cred = authenticateToken(token)
        if (cred == null) {
            totalHttpErrors.incrementAndGet()
            sendStatus(output, 403, "Forbidden", close = true)
            return false
        }

        // App Lock fail-closed check after socket registration
        if (isAppLocked()) {
            sendStatus(output, 423, "Locked", close = true)
            return false
        }

        return when {
            method == "GET" && path == "/v1/manifest" -> {
                val manifest = SessionManifest(
                    sessionId = sessionId,
                    hostName = hostName,
                    activeItem = assetRegistry.activeAsset()?.manifest,
                )
                val body = LocalSyncProtocol.json.encodeToString(manifest).toByteArray(Charsets.UTF_8)
                sendBytes(output, 200, "OK", "application/json; charset=utf-8", body, keepAlive)
                keepAlive
            }

            (method == "GET" || method == "HEAD") && path.startsWith("/v1/media/") -> {
                handleMediaRoute(method, path, headers, output, keepAlive)
            }

            else -> {
                sendStatus(output, 404, "Not Found", close = !keepAlive)
                keepAlive
            }
        }
    }

    private fun handleQrPair(
        headers: Map<String, String>,
        input: InputStream,
        output: OutputStream,
        remoteIp: String,
        keepAlive: Boolean,
    ) {
        val now = clockMs()
        if (isIpLockedOut(remoteIp, now)) {
            sendStatus(output, 429, "Too Many Requests", close = true)
            return
        }
        if (!isLobbyOpen()) {
            sendStatus(output, 403, "Lobby Closed", close = !keepAlive)
            return
        }
        if (!canAcceptGuest()) {
            sendStatus(output, 503, "Session Full", close = !keepAlive)
            return
        }
        val bodyText = readBoundedBody(headers, input) ?: run {
            sendStatus(output, 400, "Bad Request", close = true)
            return
        }
        val req = runCatching { LocalSyncProtocol.json.decodeFromString<QrPairRequest>(bodyText) }
            .getOrNull() ?: run {
            sendStatus(output, 400, "Invalid JSON", close = true)
            return
        }
        val secretMatches = MessageDigest.isEqual(
            req.sec.trim().toByteArray(Charsets.UTF_8),
            lobbyQrSecret.toByteArray(Charsets.UTF_8),
        )
        if (!secretMatches) {
            recordPairFailure(remoteIp, now)
            sendStatus(output, 403, "Invalid Secret", close = true)
            return
        }
        clearPairFailure(remoteIp)
        val cred = issueCredential(req.deviceName.take(64), req.formFactor)
        onPeerPaired(cred)
        val resp = PairStatusResponse(
            status = PairStatus.APPROVED,
            peerId = cred.peerId,
            sessionToken = cred.sessionToken,
            wsPort = wsPortProvider(),
            sessionId = sessionId,
        )
        sendBytes(
            output = output,
            code = 200,
            reason = "OK",
            contentType = "application/json; charset=utf-8",
            body = LocalSyncProtocol.json.encodeToString(resp).toByteArray(Charsets.UTF_8),
            keepAlive = keepAlive,
        )
    }

    private fun handlePairStart(
        headers: Map<String, String>,
        input: InputStream,
        output: OutputStream,
        remoteIp: String,
        keepAlive: Boolean,
    ) {
        val now = clockMs()
        pruneExpiredPendingPairs(now)
        if (isIpLockedOut(remoteIp, now)) {
            sendStatus(output, 429, "Too Many Requests", close = true)
            return
        }
        if (!isLobbyOpen()) {
            sendStatus(output, 403, "Lobby Closed", close = !keepAlive)
            return
        }
        if (!canAcceptGuest()) {
            sendStatus(output, 503, "Session Full", close = !keepAlive)
            return
        }
        val activePending = pendingPairs.values.filter { it.status == PairStatus.PENDING }
        if (activePending.size >= MAX_TOTAL_PENDING_PAIRS || activePending.any { it.sourceIp == remoteIp }) {
            sendStatus(output, 429, "Too Many Pending Requests", close = !keepAlive)
            return
        }
        val bodyText = readBoundedBody(headers, input) ?: run {
            sendStatus(output, 400, "Bad Request", close = true)
            return
        }
        val req = runCatching { LocalSyncProtocol.json.decodeFromString<PairStartRequest>(bodyText) }
            .getOrNull() ?: run {
            sendStatus(output, 400, "Invalid JSON", close = true)
            return
        }
        if (req.clientCommit.isBlank() || req.deviceName.isBlank()) {
            sendStatus(output, 400, "Missing Fields", close = true)
            return
        }
        val pairId = EphemeralTlsContext.generateRandomTokenBase64Url(12)
        val serverNonce = EphemeralTlsContext.generateRandomTokenBase64Url(16)
        pendingPairs[pairId] = PendingPairRecord(
            pairId = pairId,
            sourceIp = remoteIp,
            deviceName = req.deviceName.trim().take(64),
            formFactor = req.formFactor,
            clientCommit = req.clientCommit.trim(),
            serverNonce = serverNonce,
            createdMonoMs = now,
        )
        val resp = PairStartResponse(
            pairId = pairId,
            serverNonce = serverNonce,
            sessionId = sessionId,
        )
        sendBytes(
            output = output,
            code = 202,
            reason = "Accepted",
            contentType = "application/json; charset=utf-8",
            body = LocalSyncProtocol.json.encodeToString(resp).toByteArray(Charsets.UTF_8),
            keepAlive = keepAlive,
        )
    }

    private fun handlePairConfirm(
        headers: Map<String, String>,
        input: InputStream,
        output: OutputStream,
        remoteIp: String,
        keepAlive: Boolean,
    ) {
        val now = clockMs()
        pruneExpiredPendingPairs(now)
        val bodyText = readBoundedBody(headers, input) ?: run {
            sendStatus(output, 400, "Bad Request", close = true)
            return
        }
        val req = runCatching { LocalSyncProtocol.json.decodeFromString<PairConfirmRequest>(bodyText) }
            .getOrNull() ?: run {
            sendStatus(output, 400, "Invalid JSON", close = true)
            return
        }
        val record = pendingPairs[req.pairId] ?: run {
            sendStatus(output, 410, "Expired", close = !keepAlive)
            return
        }
        if (record.sourceIp != remoteIp || record.status != PairStatus.PENDING) {
            recordPairFailure(remoteIp, now)
            sendStatus(output, 403, "Forbidden", close = true)
            return
        }
        if (!EphemeralTlsContext.verifyNonceCommitment(req.clientNonce, record.clientCommit)) {
            recordPairFailure(remoteIp, now)
            pendingPairs.remove(req.pairId)
            sendStatus(output, 403, "Commitment Mismatch", close = true)
            return
        }
        record.sasCode = EphemeralTlsContext.deriveCommitRevealSas(
            tlsPeerSpki = tlsContext.spkiSha256Base64Url,
            sessionId = sessionId,
            clientNonce = req.clientNonce,
            serverNonce = record.serverNonce,
        )
        notifyPendingApprovals()
        val resp = PairStatusResponse(status = PairStatus.PENDING, sessionId = sessionId)
        sendBytes(
            output = output,
            code = 202,
            reason = "Accepted",
            contentType = "application/json; charset=utf-8",
            body = LocalSyncProtocol.json.encodeToString(resp).toByteArray(Charsets.UTF_8),
            keepAlive = keepAlive,
        )
    }

    private fun handlePairStatus(
        query: String,
        output: OutputStream,
        keepAlive: Boolean,
    ) {
        val now = clockMs()
        pruneExpiredPendingPairs(now)
        val pairId = query.split('&')
            .mapNotNull { part ->
                val kv = part.split('=', limit = 2)
                if (kv.size == 2 && kv[0] == "pairId") kv[1] else null
            }
            .firstOrNull()
        val record = pairId?.let { pendingPairs[it] }
        if (record == null) {
            val resp = PairStatusResponse(status = PairStatus.EXPIRED)
            sendBytes(
                output,
                410,
                "Gone",
                "application/json; charset=utf-8",
                LocalSyncProtocol.json.encodeToString(resp).toByteArray(Charsets.UTF_8),
                keepAlive,
            )
            return
        }
        when (record.status) {
            PairStatus.PENDING -> {
                val resp = PairStatusResponse(status = PairStatus.PENDING, sessionId = sessionId)
                sendBytes(
                    output,
                    202,
                    "Accepted",
                    "application/json; charset=utf-8",
                    LocalSyncProtocol.json.encodeToString(resp).toByteArray(Charsets.UTF_8),
                    keepAlive,
                )
            }

            PairStatus.APPROVED -> {
                val cred = record.credential!!
                pendingPairs.remove(record.pairId)
                val resp = PairStatusResponse(
                    status = PairStatus.APPROVED,
                    peerId = cred.peerId,
                    sessionToken = cred.sessionToken,
                    wsPort = wsPortProvider(),
                    sessionId = sessionId,
                )
                sendBytes(
                    output,
                    200,
                    "OK",
                    "application/json; charset=utf-8",
                    LocalSyncProtocol.json.encodeToString(resp).toByteArray(Charsets.UTF_8),
                    keepAlive,
                )
            }

            PairStatus.REJECTED -> {
                pendingPairs.remove(record.pairId)
                val resp = PairStatusResponse(status = PairStatus.REJECTED)
                sendBytes(
                    output,
                    403,
                    "Forbidden",
                    "application/json; charset=utf-8",
                    LocalSyncProtocol.json.encodeToString(resp).toByteArray(Charsets.UTF_8),
                    keepAlive,
                )
            }

            PairStatus.EXPIRED -> {
                pendingPairs.remove(record.pairId)
                val resp = PairStatusResponse(status = PairStatus.EXPIRED)
                sendBytes(
                    output,
                    410,
                    "Gone",
                    "application/json; charset=utf-8",
                    LocalSyncProtocol.json.encodeToString(resp).toByteArray(Charsets.UTF_8),
                    keepAlive,
                )
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun handleMediaRoute(
        method: String,
        path: String,
        headers: Map<String, String>,
        output: OutputStream,
        keepAlive: Boolean,
    ): Boolean {
        // Expected: /v1/media/{opaqueId}/stream.{ext} | /sub/{idx}.{ext} | /fonts.bundle
        val segments = path.removePrefix("/v1/media/").split('/')
        if (segments.size < 2) {
            sendStatus(output, 404, "Not Found", close = !keepAlive)
            return keepAlive
        }
        val opaqueId = segments[0]
        val asset = assetRegistry.getAsset(opaqueId) ?: run {
            sendStatus(output, 404, "Not Found", close = !keepAlive)
            return keepAlive
        }

        // 1. Batched MKV fonts bundle
        if (segments.size == 2 && segments[1] == "fonts.bundle") {
            val bytes = asset.fontBundleBytes ?: run {
                sendStatus(output, 404, "No Fonts", close = !keepAlive)
                return keepAlive
            }
            if (method == "HEAD") {
                sendHeaders(output, 200, "OK", "application/octet-stream", bytes.size.toLong(), keepAlive)
            } else {
                sendBytes(output, 200, "OK", "application/octet-stream", bytes, keepAlive)
                totalBytesServed.addAndGet(bytes.size.toLong())
            }
            return keepAlive
        }

        // 2. External sidecar subtitle
        if (segments.size == 3 && segments[1] == "sub") {
            val idx = segments[2].substringBefore('.').toIntOrNull()
            val sub = idx?.let { asset.subtitleUris[it] } ?: run {
                sendStatus(output, 404, "Subtitle Not Found", close = !keepAlive)
                return keepAlive
            }
            val subBytes = readUriFully(sub.uri) ?: run {
                sendStatus(output, 404, "Subtitle Unreadable", close = !keepAlive)
                return keepAlive
            }
            if (method == "HEAD") {
                sendHeaders(output, 200, "OK", sub.mimeType, subBytes.size.toLong(), keepAlive)
            } else {
                sendBytes(output, 200, "OK", sub.mimeType, subBytes, keepAlive)
                totalBytesServed.addAndGet(subBytes.size.toLong())
            }
            return keepAlive
        }

        // 3. Main media stream with strict 64-bit HTTP Range + ETag/If-Range
        if (segments.size == 2 && segments[1].startsWith("stream.")) {
            val fileSize = asset.byteLength
            val etag = "\"rev-${asset.mediaRevision}\""
            val ifRange = headers["if-range"]
            val effectiveRangeHeader = if (ifRange != null && ifRange.trim() != etag) {
                null // ETag mismatch: serve full entity per RFC 9110
            } else {
                headers["range"]
            }

            val range = HttpRangeParser.parseRangeStrict(effectiveRangeHeader, fileSize)
            if (range == null) {
                sendStatus(
                    output = output,
                    code = 416,
                    reason = "Range Not Satisfiable",
                    extraHeaders = "Content-Range: bytes */$fileSize\r\nETag: $etag\r\n",
                    close = !keepAlive,
                )
                return keepAlive
            }
            val (rangeStart, rangeEnd) = range
            val contentLength = if (fileSize == 0L) 0L else (rangeEnd - rangeStart + 1L)
            val isPartial = effectiveRangeHeader != null && fileSize > 0L

            val headerBuilder = StringBuilder(256)
            if (isPartial) {
                headerBuilder.append("HTTP/1.1 206 Partial Content\r\n")
                headerBuilder.append("Content-Range: bytes $rangeStart-$rangeEnd/$fileSize\r\n")
            } else {
                headerBuilder.append("HTTP/1.1 200 OK\r\n")
            }
            headerBuilder.append("Content-Type: ${asset.mimeType}\r\n")
            headerBuilder.append("Content-Length: $contentLength\r\n")
            headerBuilder.append("Accept-Ranges: bytes\r\n")
            headerBuilder.append("ETag: $etag\r\n")
            headerBuilder.append("Connection: ${if (keepAlive) "keep-alive" else "close"}\r\n\r\n")
            output.write(headerBuilder.toString().toByteArray(Charsets.ISO_8859_1))
            output.flush()

            if (method == "HEAD" || contentLength <= 0L) {
                return keepAlive
            }

            val dataSource = assetRegistry.dataSourceProvider.createDataSourceFactory().createDataSource()
            try {
                dataSource.open(DataSpec(asset.mediaUri, rangeStart, contentLength))
                val buffer = ByteArray(STREAM_COPY_BUFFER_BYTES)
                var remaining = contentLength
                while (remaining > 0L) {
                    if (!running.get() || isAppLocked()) {
                        return false
                    }
                    val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                    val n = dataSource.read(buffer, 0, toRead)
                    if (n == C.RESULT_END_OF_INPUT || n <= 0) {
                        return false
                    }
                    output.write(buffer, 0, n)
                    remaining -= n
                    totalBytesServed.addAndGet(n.toLong())
                }
                output.flush()
                return keepAlive
            } finally {
                runCatching { dataSource.close() }
            }
        }

        sendStatus(output, 404, "Not Found", close = !keepAlive)
        return keepAlive
    }

    @OptIn(UnstableApi::class)
    private fun readUriFully(uri: Uri): ByteArray? {
        val ds = assetRegistry.dataSourceProvider.createDataSourceFactory().createDataSource()
        return try {
            ds.open(DataSpec(uri))
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (total < MAX_SUBTITLE_BYTES) {
                val n = ds.read(buf, 0, buf.size)
                if (n == C.RESULT_END_OF_INPUT || n <= 0) break
                out.write(buf, 0, n)
                total += n
            }
            out.toByteArray()
        } catch (e: Exception) {
            Timber.w(e, "LocalSyncPlay: failed reading sidecar subtitle")
            null
        } finally {
            runCatching { ds.close() }
        }
    }

    private fun readBoundedBody(headers: Map<String, String>, input: InputStream): String? {
        val contentLen = headers["content-length"]?.toIntOrNull() ?: return null
        if (contentLen < 0 || contentLen > MAX_JSON_BODY_BYTES) return null
        val bytes = ByteArray(contentLen)
        var offset = 0
        while (offset < contentLen) {
            val n = input.read(bytes, offset, contentLen - offset)
            if (n <= 0) return null
            offset += n
        }
        return String(bytes, Charsets.UTF_8)
    }

    private fun isIpLockedOut(ip: String, now: Long): Boolean {
        val record = ipFailures[ip] ?: return false
        return now < record.lockedUntilMonoMs
    }

    private fun recordPairFailure(ip: String, now: Long) {
        val record = ipFailures.computeIfAbsent(ip) { FailureRecord() }
        synchronized(record) {
            if (now >= record.lockedUntilMonoMs) {
                record.failedAttempts++
                if (record.failedAttempts >= MAX_PAIR_FAILURES_PER_IP) {
                    record.lockedUntilMonoMs = now + IP_LOCKOUT_MS
                    record.failedAttempts = 0
                }
            }
        }
    }

    private fun clearPairFailure(ip: String) {
        ipFailures.remove(ip)
    }

    private fun pruneExpiredPendingPairs(now: Long) {
        var changed = false
        for ((id, rec) in pendingPairs) {
            if (rec.status == PairStatus.PENDING && (now - rec.createdMonoMs) > PENDING_PAIR_TTL_MS) {
                rec.status = PairStatus.EXPIRED
                pendingPairs.remove(id)
                changed = true
            }
        }
        if (changed) notifyPendingApprovals()
    }

    private fun notifyPendingApprovals() {
        val list = pendingPairs.values
            .filter { it.status == PairStatus.PENDING && it.sasCode != null }
            .map {
                PendingSasApproval(
                    pairId = it.pairId,
                    sourceIp = it.sourceIp,
                    deviceName = it.deviceName,
                    formFactor = it.formFactor,
                    sasCode = it.sasCode!!,
                    createdMonoMs = it.createdMonoMs,
                )
            }
        onPendingApprovalChanged(list)
    }

    private fun sendHeaders(
        output: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        contentLength: Long,
        keepAlive: Boolean,
    ) {
        val head = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: $contentLength\r\n")
            append("Connection: ${if (keepAlive) "keep-alive" else "close"}\r\n\r\n")
        }
        output.write(head.toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }

    private fun sendBytes(
        output: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        body: ByteArray,
        keepAlive: Boolean,
    ) {
        sendHeaders(output, code, reason, contentType, body.size.toLong(), keepAlive)
        if (body.isNotEmpty()) {
            output.write(body)
            output.flush()
        }
    }

    private fun sendStatus(
        output: OutputStream,
        code: Int,
        reason: String,
        extraHeaders: String = "",
        close: Boolean = true,
    ) {
        val resp =
            "HTTP/1.1 $code $reason\r\n${extraHeaders}Content-Length: 0\r\nConnection: ${if (close) "close" else "keep-alive"}\r\n\r\n"
        output.write(resp.toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }

    companion object {
        private const val MAX_CONCURRENT_HTTP_SOCKETS = 16
        private const val MAX_KEEP_ALIVE_REQUESTS = 128
        private const val HEADER_DEADLINE_MS = 5_000L
        private const val KEEP_ALIVE_IDLE_TIMEOUT_MS = 30_000L
        private const val SOCKET_SEND_BUFFER_BYTES = 256 * 1024
        private const val STREAM_COPY_BUFFER_BYTES = 128 * 1024
        private const val MAX_JSON_BODY_BYTES = 8 * 1024
        private const val MAX_SUBTITLE_BYTES = 16 * 1024 * 1024
        private const val MAX_TOTAL_PENDING_PAIRS = 3
        private const val PENDING_PAIR_TTL_MS = 60_000L
        private const val MAX_PAIR_FAILURES_PER_IP = 5
        private const val IP_LOCKOUT_MS = 60_000L
    }
}
