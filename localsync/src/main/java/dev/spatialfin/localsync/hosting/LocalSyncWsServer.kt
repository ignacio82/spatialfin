package dev.spatialfin.localsync.hosting

import dev.spatialfin.localsync.protocol.LocalSyncProtocol
import dev.spatialfin.localsync.protocol.SyncWsMessage
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.serialization.encodeToString
import org.java_websocket.WebSocket
import org.java_websocket.drafts.Draft
import org.java_websocket.exceptions.InvalidDataException
import org.java_websocket.framing.CloseFrame
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.handshake.ServerHandshakeBuilder
import org.java_websocket.server.DefaultSSLWebSocketServerFactory
import org.java_websocket.server.WebSocketServer
import timber.log.Timber

/**
 * Bundled `Java-WebSocket` TLS control server bound directly to the Host's active SoftAP or LAN
 * [InetAddress] on an ephemeral port (`wsPort`, returned inside `/v1/pair` responses).
 *
 * Uses NIO non-blocking per-client queues so one slow peer never stalls heartbeats or broadcasts,
 * and validates `X-SyncPlay-Token` during the WebSocket upgrade handshake.
 */
class LocalSyncWsServer(
    bindAddress: InetAddress,
    tlsContext: EphemeralTlsContext,
    private val authenticator: (String?) -> IssuedPeerCredential?,
    private val onMessageReceived: (peerId: String, message: SyncWsMessage) -> Unit,
    private val onPeerConnected: (peerId: String) -> Unit = {},
    private val onPeerDisconnected: (peerId: String) -> Unit = {},
) : WebSocketServer(InetSocketAddress(bindAddress, 0)) {

    private val startedLatch = CountDownLatch(1)
    private val peerBySocket = ConcurrentHashMap<WebSocket, String>()
    private val socketByPeer = ConcurrentHashMap<String, WebSocket>()

    init {
        isReuseAddr = true
        isTcpNoDelay = true
        connectionLostTimeout = 15
        setWebSocketFactory(DefaultSSLWebSocketServerFactory(tlsContext.sslContext))
    }

    /** Starts the NIO server and awaits bound port assignment (up to [timeoutMs]). */
    fun startAndAwaitPort(timeoutMs: Long = 5_000L): Int {
        start()
        if (!startedLatch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            throw IllegalStateException("LocalSyncWsServer failed to start within ${timeoutMs}ms")
        }
        return port
    }

    override fun onStart() {
        startedLatch.countDown()
    }

    override fun onWebsocketHandshakeReceivedAsServer(
        conn: WebSocket,
        draft: Draft,
        request: ClientHandshake,
    ): ServerHandshakeBuilder {
        val token = request.getFieldValue(LocalSyncProtocol.AUTH_HEADER_NAME)
            .takeIf { it.isNotBlank() }
            ?: request.getFieldValue(LocalSyncProtocol.AUTH_HEADER_NAME.lowercase())
                .takeIf { it.isNotBlank() }
        val cred = authenticator(token)
            ?: throw InvalidDataException(CloseFrame.POLICY_VALIDATION, "Unauthorized")
        conn.setAttachment(cred.peerId)
        return super.onWebsocketHandshakeReceivedAsServer(conn, draft, request)
    }

    override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
        val peerId = conn.getAttachment<String>() ?: run {
            conn.close(CloseFrame.POLICY_VALIDATION, "Missing peerId")
            return
        }
        val previous = socketByPeer.put(peerId, conn)
        if (previous != null && previous !== conn) {
            peerBySocket.remove(previous)
            runCatching { previous.close(CloseFrame.NORMAL, "Replaced by newer connection") }
        }
        peerBySocket[conn] = peerId
        onPeerConnected(peerId)
    }

    override fun onMessage(conn: WebSocket, message: String) {
        val peerId = peerBySocket[conn] ?: return
        val decoded = runCatching {
            LocalSyncProtocol.json.decodeFromString(SyncWsMessage.serializer(), message)
        }.onFailure {
            Timber.w(it, "LocalSyncPlay: malformed WS frame from %s", peerId)
        }.getOrNull() ?: return
        onMessageReceived(peerId, decoded)
    }

    override fun onClose(conn: WebSocket, code: Int, reason: String?, remote: Boolean) {
        val peerId = peerBySocket.remove(conn) ?: return
        if (socketByPeer[peerId] === conn) {
            socketByPeer.remove(peerId)
            onPeerDisconnected(peerId)
        }
    }

    override fun onError(conn: WebSocket?, ex: Exception) {
        Timber.d(ex, "LocalSyncPlay: WSS server error")
    }

    fun sendToPeer(peerId: String, message: SyncWsMessage) {
        val socket = socketByPeer[peerId] ?: return
        if (!socket.isOpen) return
        val payload = LocalSyncProtocol.json.encodeToString(SyncWsMessage.serializer(), message)
        runCatching { socket.send(payload) }
    }

    fun broadcastMessage(message: SyncWsMessage) {
        val payload = LocalSyncProtocol.json.encodeToString(SyncWsMessage.serializer(), message)
        for (socket in socketByPeer.values) {
            if (socket.isOpen) {
                runCatching { socket.send(payload) }
            }
        }
    }

    fun stopGracefully(timeoutMs: Int = 1_500) {
        runCatching { stop(timeoutMs) }
        peerBySocket.clear()
        socketByPeer.clear()
    }
}
