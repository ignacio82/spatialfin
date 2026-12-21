package dev.spatialfin.localsync.hosting

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import dev.spatialfin.localsync.protocol.LocalSyncFormFactor
import dev.spatialfin.localsync.protocol.LocalSyncProtocol
import dev.spatialfin.localsync.protocol.PairConfirmRequest
import dev.spatialfin.localsync.protocol.PairStartRequest
import dev.spatialfin.localsync.protocol.PairStartResponse
import dev.spatialfin.localsync.protocol.PairStatus
import dev.spatialfin.localsync.protocol.PairStatusResponse
import dev.spatialfin.localsync.protocol.QrPairRequest
import dev.spatialfin.localsync.protocol.SyncWsMessage
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.encodeToString
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LocalSyncServerTest {

    @OptIn(UnstableApi::class)
    @Test
    fun `end-to-end TLS SPKI pinning, commit-reveal SAS, keep-alive Range, fonts bundle, WSS, and App Lock 423`() {
        val samplePayload = ByteArray(256 * 1024) { (it % 251).toByte() }
        val sampleFont = byteArrayOf(0x00, 0x01, 0x00, 0x00, 1, 2, 3, 4)

        val registry = LocalSyncAssetRegistry(
            context = null,
            dataSourceProvider = HostMediaDataSourceProvider {
                DataSource.Factory { ByteArrayDataSource(samplePayload) }
            },
            fontExtractor = MkvFontExtractor { listOf("TestFont.ttf" to sampleFont) },
        )
        val asset = registry.publishMedia(
            mediaUri = Uri.parse("file:///virtual/movie.mkv"),
            title = "Movie",
            durationMs = 600_000L,
            mimeType = "video/x-matroska",
            explicitByteLength = samplePayload.size.toLong(),
        )

        // Generate ephemeral TLS cert skewed by -40 days to verify SPKI pinning ignores wall-clock skew.
        val skewedPastEpoch = System.currentTimeMillis() - (40L * 24L * 60L * 60L * 1000L)
        val tlsContext = EphemeralTlsContext.generate("sid_test", nowEpochMs = skewedPastEpoch)
        val appLocked = AtomicBoolean(false)
        val pendingSasRef = AtomicReference<PendingSasApproval?>(null)
        val wsReceivedLatch = CountDownLatch(1)
        val wsReceivedMsg = AtomicReference<SyncWsMessage?>(null)

        lateinit var httpServer: LocalSyncHttpServer
        lateinit var wsServer: LocalSyncWsServer

        httpServer = LocalSyncHttpServer(
            sessionId = "sid_test",
            hostName = "HostPhone",
            tlsContext = tlsContext,
            bindAddress = InetAddress.getLoopbackAddress(),
            assetRegistry = registry,
            wsPortProvider = { wsServer.port },
            isLobbyOpen = { true },
            isAppLocked = { appLocked.get() },
            canAcceptGuest = { true },
            onPendingApprovalChanged = { list -> pendingSasRef.set(list.firstOrNull()) },
        )
        wsServer = LocalSyncWsServer(
            bindAddress = InetAddress.getLoopbackAddress(),
            tlsContext = tlsContext,
            authenticator = { token -> httpServer.authenticateToken(token) },
            onMessageReceived = { _, msg ->
                wsReceivedMsg.set(msg)
                wsReceivedLatch.countDown()
            },
        )

        val httpPort = httpServer.start()
        val wsPort = wsServer.startAndAwaitPort()
        try {
            val (sslCtx, tm, hv) = EphemeralTlsContext.createPinnedClientTls(tlsContext.spkiSha256Base64Url)
            val client = OkHttpClient.Builder()
                .sslSocketFactory(sslCtx.socketFactory, tm)
                .hostnameVerifier(hv)
                .build()
            val jsonType = "application/json; charset=utf-8".toMediaType()

            // 1. Commit-reveal LAN SAS handshake + Host approval
            val clientNonce = EphemeralTlsContext.generateRandomTokenBase64Url(16)
            val commit = EphemeralTlsContext.computeNonceCommitment(clientNonce)
            val startResp = client.newCall(
                Request.Builder()
                    .url("https://127.0.0.1:$httpPort/v1/pair/start")
                    .post(
                        LocalSyncProtocol.json
                            .encodeToString(PairStartRequest(deviceName = "TV Guest", formFactor = LocalSyncFormFactor.TV, clientCommit = commit))
                            .toRequestBody(jsonType),
                    )
                    .build(),
            ).execute().use { resp ->
                assertEquals(202, resp.code)
                LocalSyncProtocol.json.decodeFromString<PairStartResponse>(resp.body.string())
            }

            client.newCall(
                Request.Builder()
                    .url("https://127.0.0.1:$httpPort/v1/pair/confirm")
                    .post(
                        LocalSyncProtocol.json
                            .encodeToString(PairConfirmRequest(pairId = startResp.pairId, clientNonce = clientNonce))
                            .toRequestBody(jsonType),
                    )
                    .build(),
            ).execute().use { resp -> assertEquals(202, resp.code) }

            val expectedSas = EphemeralTlsContext.deriveCommitRevealSas(
                tlsPeerSpki = tlsContext.spkiSha256Base64Url,
                sessionId = "sid_test",
                clientNonce = clientNonce,
                serverNonce = startResp.serverNonce,
            )
            val hostPending = pendingSasRef.get()
            assertNotNull(hostPending)
            assertEquals(expectedSas, hostPending!!.sasCode)

            // Approve on Host and poll status
            assertNotNull(httpServer.approvePendingPair(startResp.pairId))
            val statusResp = client.newCall(
                Request.Builder()
                    .url("https://127.0.0.1:$httpPort/v1/pair/status?pairId=${startResp.pairId}")
                    .get()
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                LocalSyncProtocol.json.decodeFromString<PairStatusResponse>(resp.body.string())
            }
            assertEquals(PairStatus.APPROVED, statusResp.status)
            assertEquals(wsPort, statusResp.wsPort)
            val token = statusResp.sessionToken!!

            // 2. Unauthenticated media request rejected with 403
            client.newCall(
                Request.Builder()
                    .url("https://127.0.0.1:$httpPort/v1/media/${asset.opaqueId}/stream.mkv")
                    .get()
                    .build(),
            ).execute().use { resp -> assertEquals(403, resp.code) }

            // 3. Keep-alive Range 206 + ETag + /fonts.bundle
            client.newCall(
                Request.Builder()
                    .url("https://127.0.0.1:$httpPort/v1/media/${asset.opaqueId}/stream.mkv")
                    .header(LocalSyncProtocol.AUTH_HEADER_NAME, token)
                    .header("Range", "bytes=1024-2047")
                    .get()
                    .build(),
            ).execute().use { resp ->
                assertEquals(206, resp.code)
                assertEquals("bytes 1024-2047/${samplePayload.size}", resp.header("Content-Range"))
                assertArrayEquals(samplePayload.copyOfRange(1024, 2048), resp.body.bytes())
            }

            client.newCall(
                Request.Builder()
                    .url("https://127.0.0.1:$httpPort/v1/media/${asset.opaqueId}/fonts.bundle")
                    .header(LocalSyncProtocol.AUTH_HEADER_NAME, token)
                    .get()
                    .build(),
            ).execute().use { resp ->
                assertEquals(200, resp.code)
                val decodedFonts = LocalSyncAssetRegistry.decodeFontBundle(resp.body.bytes())
                assertEquals(1, decodedFonts.size)
                assertEquals("TestFont.ttf", decodedFonts[0].first)
                assertArrayEquals(sampleFont, decodedFonts[0].second)
            }

            // 4. Bundled Java-WebSocket WSS auth & frame round-trip
            val openLatch = CountDownLatch(1)
            val ws = client.newWebSocket(
                Request.Builder()
                    .url("wss://127.0.0.1:$wsPort/")
                    .header(LocalSyncProtocol.AUTH_HEADER_NAME, token)
                    .build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        openLatch.countDown()
                        val ping = SyncWsMessage.ClockPing(
                            sessionId = "sid_test",
                            peerId = statusResp.peerId!!,
                            commandId = "ping_1",
                            t1 = 12_345L,
                        )
                        webSocket.send(LocalSyncProtocol.json.encodeToString(SyncWsMessage.serializer(), ping))
                    }
                },
            )
            assertTrue("WSS did not open", openLatch.await(5, TimeUnit.SECONDS))
            assertTrue("WSS frame not received", wsReceivedLatch.await(5, TimeUnit.SECONDS))
            assertTrue(wsReceivedMsg.get() is SyncWsMessage.ClockPing)
            ws.close(1000, "done")

            // 5. App Lock returns 423 Locked immediately
            appLocked.set(true)
            httpServer.closeActiveMediaSockets()
            client.newCall(
                Request.Builder()
                    .url("https://127.0.0.1:$httpPort/v1/media/${asset.opaqueId}/stream.mkv")
                    .header(LocalSyncProtocol.AUTH_HEADER_NAME, token)
                    .get()
                    .build(),
            ).execute().use { resp -> assertEquals(423, resp.code) }

            // 6. Wrong QR secret locks out offending IP after 5 failures without rotating Host secret
            val originalSecret = httpServer.lobbyQrSecret
            repeat(5) {
                client.newCall(
                    Request.Builder()
                        .url("https://127.0.0.1:$httpPort/v1/pair/qr")
                        .post(
                            LocalSyncProtocol.json
                                .encodeToString(QrPairRequest(deviceName = "Bad", sec = "wrong"))
                                .toRequestBody(jsonType),
                        )
                        .build(),
                ).execute().use { resp -> assertEquals(403, resp.code) }
            }
            assertEquals(originalSecret, httpServer.lobbyQrSecret)
            client.newCall(
                Request.Builder()
                    .url("https://127.0.0.1:$httpPort/v1/pair/qr")
                    .post(
                        LocalSyncProtocol.json
                            .encodeToString(QrPairRequest(deviceName = "Bad", sec = "wrong"))
                            .toRequestBody(jsonType),
                    )
                    .build(),
            ).execute().use { resp -> assertEquals(429, resp.code) }
        } finally {
            wsServer.stopGracefully()
            httpServer.stop()
        }
    }
}
