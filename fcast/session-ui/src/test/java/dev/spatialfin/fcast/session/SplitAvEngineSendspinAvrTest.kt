package dev.spatialfin.fcast.session

import dev.jdtech.jellyfin.cast.CastCapability
import dev.jdtech.jellyfin.cast.CastProtocol
import dev.jdtech.jellyfin.cast.CastReceiver
import dev.jdtech.jellyfin.cast.adapter.sendspinavr.SendspinAvrJson
import dev.jdtech.jellyfin.cast.adapter.sendspinavr.SendspinAvrTransport
import dev.jdtech.jellyfin.cast.splitav.AudioCodecTokens
import dev.jdtech.jellyfin.player.core.splitav.SplitAvFirstFrameReady
import dev.jdtech.jellyfin.player.core.splitav.SplitAvMediaItemTransition
import dev.jdtech.jellyfin.player.core.splitav.SplitAvTrackSwitchRequest
import dev.jdtech.jellyfin.player.core.splitav.SplitAvVideoMaster
import dev.jdtech.jellyfin.player.core.splitav.SplitAvVideoTiming
import dev.jdtech.jellyfin.player.core.splitav.TheaterClientEvent
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SplitAvEngineSendspinAvrTest {

    private class FakeVideoMaster : SplitAvVideoMaster {
        private val _isPlaying = MutableStateFlow(false)
        override val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

        private val _userSeeks = MutableSharedFlow<Long>(extraBufferCapacity = 16)
        override val userSeeks: SharedFlow<Long> = _userSeeks.asSharedFlow()

        private val _firstFrameReady = MutableSharedFlow<SplitAvFirstFrameReady>(extraBufferCapacity = 16)
        override val firstFrameReady: SharedFlow<SplitAvFirstFrameReady> = _firstFrameReady.asSharedFlow()

        private val _isBufferingStalled = MutableStateFlow(false)
        override val isBufferingStalled: StateFlow<Boolean> = _isBufferingStalled.asStateFlow()

        private val _trackSwitches = MutableSharedFlow<SplitAvTrackSwitchRequest>(extraBufferCapacity = 16)
        override val trackSwitches: SharedFlow<SplitAvTrackSwitchRequest> = _trackSwitches.asSharedFlow()

        private val _mediaItemTransitions = MutableSharedFlow<SplitAvMediaItemTransition>(extraBufferCapacity = 16)
        override val mediaItemTransitions: SharedFlow<SplitAvMediaItemTransition> = _mediaItemTransitions.asSharedFlow()

        @Volatile var positionMs: Long = 5_000L
        @Volatile var mutedCalls = mutableListOf<Boolean>()
        val speedCalls = CopyOnWriteArrayList<Float>()
        val holdRequests = CopyOnWriteArrayList<Pair<Long, Long>>()
        val startRequests = CopyOnWriteArrayList<Pair<Long, Long>>()
        @Volatile var foldBackCount: Int = 0
        @Volatile var pauseCount: Int = 0
        @Volatile var stopCount: Int = 0
        @Volatile var timing: SplitAvVideoTiming? = null

        override fun currentPositionMs(): Long = positionMs
        override fun renderedVideoTiming(): SplitAvVideoTiming? = timing
        override fun setPlaybackSpeed(factor: Float) {
            speedCalls += factor
        }
        override fun seekTo(positionMs: Long) {
            this.positionMs = positionMs
        }
        override fun pauseFromMaster() {
            pauseCount++
            _isPlaying.value = false
        }
        override fun resumeFromMaster() {
            _isPlaying.value = true
        }
        override fun stopFromMaster() {
            stopCount++
            _isPlaying.value = false
        }
        override fun setAudioMuted(muted: Boolean) {
            mutedCalls += muted
        }
        override fun foldBackToLocal() {
            foldBackCount++
        }
        override fun prepareAndHoldAt(barrierSeq: Long, targetPositionMs: Long) {
            holdRequests += barrierSeq to targetPositionMs
            positionMs = targetPositionMs
            _isPlaying.value = false
        }
        override fun startAtBoottimeUs(barrierSeq: Long, tPlayClientUs: Long) {
            startRequests += barrierSeq to tPlayClientUs
            _isPlaying.value = true
        }

        fun emitFirstFrameReady(barrierSeq: Long, ptsUs: Long = positionMs * 1_000L) {
            _firstFrameReady.tryEmit(SplitAvFirstFrameReady(barrierSeq, ptsUs))
        }

        fun setPlaying(playing: Boolean) {
            _isPlaying.value = playing
        }
    }

    private lateinit var server: MockWebServer
    private lateinit var httpClient: OkHttpClient
    private val openedServerSockets = CopyOnWriteArrayList<WebSocket>()
    private val json = SendspinAvrJson.codec

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        httpClient = OkHttpClient()
    }

    @After
    fun tearDown() {
        openedServerSockets.forEach { socket ->
            runCatching { socket.close(1000, "teardown") }
        }
        openedServerSockets.clear()
        server.close()
        if (::httpClient.isInitialized) {
            httpClient.dispatcher.executorService.shutdown()
            httpClient.connectionPool.evictAll()
        }
    }

    private fun testConfig(): SendspinAvrSessionConfig = SendspinAvrSessionConfig(
        receiver = CastReceiver(
            id = "SendspinAvr:avr-550e8400e29b41d4a716446655440000",
            name = "Theater Room",
            host = server.hostName,
            port = server.port,
            protocol = CastProtocol.SendspinAvr,
            capabilities = setOf(
                CastCapability.Audio,
                CastCapability.Volume,
                CastCapability.SplitAv,
                CastCapability.TheaterAudioV1,
            ),
        ),
        bearerToken = "tok-avr-1",
        clientId = "client-1",
        clientName = "Galaxy XR",
        formFactor = "xr_full_space",
        appVersion = "2.7.74",
        sessionId = "sess-test-1",
        streamUrl = "https://jellyfin.lan:8920/Audio/item1/stream?static=true",
        streamLayout = "multi_stream_container",
        mediaSourceId = "src-1",
        audioStreamIndex = 1,
        sourceCodec = "truehd",
        jellyfinToken = "jf-tok-1",
        initialTargetPtsUs = 5_000_000L,
    )

    private fun helloOkPayload(): String {
        val codecs = (AudioCodecTokens.ALL_PASSTHROUGH_TOKENS + AudioCodecTokens.UNIVERSAL_SOFTWARE)
            .joinToString(",") { "\"$it\"" }
        return """{"protocol_version":1,"server_id":"avr-550e8400e29b41d4a716446655440000","server_name":"Theater","software_version":"0.1.0","layout":"7.1.4","bus_sample_rate_hz":48000,"sendspin_buffer_us":600000,"max_safe_volume":0.9,"heartbeat_ttl_ms":6000,"pause_idle_release_ms":600000,"video_timing_cadence_hz":2,"supported_audio_codecs":[$codecs],"capabilities":{"truehd_atmos_vbap":true,"dts_height_upmix":true}}"""
    }

    private suspend fun waitUntil(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) delay(10L)
        }
    }

    @Test
    fun `cold start heartbeats before master binds T_play launches at 1x emits beacons and USER_EXIT stops`() = runBlocking {
        val frames = CopyOnWriteArrayList<String>()
        var serverWs: WebSocket? = null
        val nowUs = 10_000_000L

        server.enqueue(
            MockResponse.Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            openedServerSockets += webSocket
                            serverWs = webSocket
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            frames += text
                            val obj = json.parseToJsonElement(text).jsonObject
                            val type = obj["type"]!!.jsonPrimitive.content
                            val id = obj["id"]?.jsonPrimitive?.content ?: return
                            val sessionId = obj["session_id"]?.jsonPrimitive?.content
                            when (type) {
                                "hello" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","payload":${helloOkPayload()}}""")
                                "clock.ping" -> {
                                    val t1 = obj["payload"]!!.jsonObject["t1_client_us"]!!.jsonPrimitive.long
                                    webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","payload":{"t1_client_us":$t1,"t2_avr_rx_us":$t1,"t3_avr_tx_us":$t1}}""")
                                }
                                "session.start" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"accepted":true,"barrier_seq":1}}""")
                                "playback.ready" -> {
                                    val seq = obj["payload"]!!.jsonObject["barrier_seq"]!!.jsonPrimitive.long
                                    val pts = obj["payload"]!!.jsonObject["actual_pts_us"]!!.jsonPrimitive.long
                                    webSocket.send(
                                        """{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"barrier_seq":$seq,"actual_pts_us":$pts,"t_play_avr_us":${nowUs + 5_000_000L},"lead_breakdown_us":{"decode_prime_us":10000,"dsp_group_delay_us":18500,"max_air_flight_us":9000,"sendspin_buffer_us":600000,"max_uncompensated_hw_us":0,"launch_margin_us":40000},"codec_active":"truehd","renderer_mode":"truehd_vbap","active_decode_chain":"truehd+vbap"}}""",
                                    )
                                }
                                "session.stop" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"stopped":true}}""")
                            }
                        }
                    },
                )
                .build(),
        )

        val masterFlow = MutableStateFlow<SplitAvVideoMaster?>(null)
        val engine = SendspinAvrSplitAvEngine(
            transportFactory = { SendspinAvrTransport(httpClient, clockUs = { nowUs }) },
            clockUs = { nowUs },
            masterFlow = masterFlow,
            heartbeatIntervalMs = 30L,
            videoTimingIntervalMs = 30L,
            barrierTimeoutMs = 2_000L,
            initialClockSamples = 2,
            pingIntervalMs = 0L,
        )
        try {
            engine.start(testConfig())
            // Before any master binds, state-independent starting heartbeats must already fire.
            waitUntil {
                frames.any {
                    val o = json.parseToJsonElement(it).jsonObject
                    o["type"]?.jsonPrimitive?.content == "session.heartbeat" &&
                        o["payload"]!!.jsonObject["state"]?.jsonPrimitive?.content == "starting"
                }
            }

            val master = FakeVideoMaster().apply {
                timing = SplitAvVideoTiming(5_000L, nowUs / 1_000L, nowUs / 1_000L, 5_001_500L, nowUs + 500L)
            }
            masterFlow.value = master
            waitUntil { master.holdRequests.isNotEmpty() }
            assertTrue(master.speedCalls.isNotEmpty() && master.speedCalls.all { it == 1.0f })
            assertEquals(true, master.mutedCalls.last())

            master.emitFirstFrameReady(barrierSeq = 1L, ptsUs = 5_001_500L)
            waitUntil { engine.state.value == SplitAvController.State.Playing }
            assertEquals(1, master.startRequests.size)
            assertTrue(master.speedCalls.all { it == 1.0f })

            // Verify 2 Hz 4-field beacons arrive with session_id strictly on envelope.
            waitUntil {
                frames.any {
                    val o = json.parseToJsonElement(it).jsonObject
                    o["type"]?.jsonPrimitive?.content == "playback.video_timing" &&
                        "session_id" !in o["payload"]!!.jsonObject
                }
            }

            // USER_EXIT tears down immediately (0 ms grace) via session.stop("activity_exit")
            engine.onMasterDisconnected(userExit = true)
            waitUntil {
                engine.state.value == SplitAvController.State.Idle &&
                    frames.any {
                        val o = json.parseToJsonElement(it).jsonObject
                        o["type"]?.jsonPrimitive?.content == "session.stop" &&
                            o["payload"]!!.jsonObject["reason"]?.jsonPrimitive?.content == "activity_exit"
                    }
            }
        } finally {
            serverWs?.close(1000, "done")
            engine.shutdown()
        }
    }

    @Test
    fun `missed T_play lead retries 3 times then folds back locally`() = runBlocking {
        var serverWs: WebSocket? = null
        val readyBarrierSeqs = CopyOnWriteArrayList<Long>()
        val nowUs = 10_000_000L

        server.enqueue(
            MockResponse.Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            openedServerSockets += webSocket
                            serverWs = webSocket
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val obj = json.parseToJsonElement(text).jsonObject
                            val type = obj["type"]!!.jsonPrimitive.content
                            val id = obj["id"]?.jsonPrimitive?.content ?: return
                            val sessionId = obj["session_id"]?.jsonPrimitive?.content
                            when (type) {
                                "hello" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","payload":${helloOkPayload()}}""")
                                "session.start" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"accepted":true,"barrier_seq":1}}""")
                                "playback.load" -> {
                                    val seq = obj["payload"]!!.jsonObject["barrier_seq"]!!.jsonPrimitive.long
                                    webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"barrier_seq":$seq}}""")
                                }
                                "playback.ready" -> {
                                    val seq = obj["payload"]!!.jsonObject["barrier_seq"]!!.jsonPrimitive.long
                                    readyBarrierSeqs += seq
                                    // Always return past timestamp (< 1_000 us lead) so client retries.
                                    webSocket.send(
                                        """{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"barrier_seq":$seq,"actual_pts_us":5000000,"t_play_avr_us":${nowUs - 5_000L},"lead_breakdown_us":{"decode_prime_us":10000,"dsp_group_delay_us":18500,"max_air_flight_us":9000,"sendspin_buffer_us":600000,"max_uncompensated_hw_us":0,"launch_margin_us":40000},"codec_active":"truehd","renderer_mode":"truehd_vbap","active_decode_chain":"truehd+vbap"}}""",
                                    )
                                }
                                "session.stop" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"stopped":true}}""")
                            }
                        }
                    },
                )
                .build(),
        )

        val master = FakeVideoMaster()
        val masterFlow = MutableStateFlow<SplitAvVideoMaster?>(master)
        val engine = SendspinAvrSplitAvEngine(
            transportFactory = { SendspinAvrTransport(httpClient, clockUs = { nowUs }) },
            clockUs = { nowUs },
            masterFlow = masterFlow,
            heartbeatIntervalMs = 5_000L,
            initialClockSamples = 0,
            pingIntervalMs = 0L,
        )
        try {
            engine.start(testConfig())
            // Feed firstFrameReady for initial barrier (1) and 3 retries (2, 3, 4).
            for (expectedSeq in 1L..4L) {
                waitUntil { master.holdRequests.any { it.first == expectedSeq } }
                master.emitFirstFrameReady(expectedSeq)
            }
            // Phase 1 holds paused in RECOVERY_PROMPT instead of silently folding back.
            waitUntil {
                engine.theaterSnapshot.value?.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERY_PROMPT
            }
            assertEquals(listOf(1L, 2L, 3L, 4L), readyBarrierSeqs.toList())
            assertEquals(0, master.foldBackCount)
            engine.handleTheaterClientEvent(TheaterClientEvent.FoldBackRequested)
            waitUntil { engine.state.value == SplitAvController.State.Idle }
            assertEquals(1, master.foldBackCount)
            assertEquals(false, master.mutedCalls.last())
        } finally {
            serverWs?.close(1000, "done")
            engine.shutdown()
        }
    }

    @Test
    fun `session_busy takeover 4th resync_required foldback and handoff grace pause behave per Spec 0`() = runBlocking {
        var serverWs: WebSocket? = null
        val stopReasons = CopyOnWriteArrayList<String>()
        val pauseCountRemote = CopyOnWriteArrayList<Long>()
        val nowUs = 20_000_000L
        var startAttempts = 0

        server.enqueue(
            MockResponse.Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            openedServerSockets += webSocket
                            serverWs = webSocket
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val obj = json.parseToJsonElement(text).jsonObject
                            val type = obj["type"]!!.jsonPrimitive.content
                            val id = obj["id"]?.jsonPrimitive?.content ?: return
                            val sessionId = obj["session_id"]?.jsonPrimitive?.content
                            when (type) {
                                "hello" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","payload":${helloOkPayload()}}""")
                                "session.start" -> {
                                    startAttempts++
                                    if (startAttempts == 1) {
                                        webSocket.send("""{"v":1,"type":"rpc.error","id":"$id","payload":{"code":"session_busy","message":"Busy","retryable":true}}""")
                                    } else {
                                        webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"accepted":true,"barrier_seq":1}}""")
                                    }
                                }
                                "playback.ready" -> {
                                    val seq = obj["payload"]!!.jsonObject["barrier_seq"]!!.jsonPrimitive.long
                                    webSocket.send(
                                        """{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"barrier_seq":$seq,"actual_pts_us":5000000,"t_play_avr_us":${nowUs + 5_000_000L},"lead_breakdown_us":{"decode_prime_us":10000,"dsp_group_delay_us":18500,"max_air_flight_us":9000,"sendspin_buffer_us":600000,"max_uncompensated_hw_us":0,"launch_margin_us":40000},"codec_active":"truehd","renderer_mode":"truehd_vbap","active_decode_chain":"truehd+vbap"}}""",
                                    )
                                }
                                "playback.pause" -> {
                                    pauseCountRemote += obj["payload"]!!.jsonObject["barrier_seq"]!!.jsonPrimitive.long
                                    webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"barrier_seq":1,"flushed":true}}""")
                                }
                                "session.stop" -> {
                                    stopReasons += obj["payload"]!!.jsonObject["reason"]!!.jsonPrimitive.content
                                    webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"stopped":true}}""")
                                }
                            }
                        }
                    },
                )
                .build(),
        )
        // Enqueue 2nd socket upgrade for ConfirmTakeover restart.
        server.enqueue(
            MockResponse.Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            openedServerSockets += webSocket
                            serverWs = webSocket
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val obj = json.parseToJsonElement(text).jsonObject
                            val type = obj["type"]!!.jsonPrimitive.content
                            val id = obj["id"]?.jsonPrimitive?.content ?: return
                            val sessionId = obj["session_id"]?.jsonPrimitive?.content
                            when (type) {
                                "hello" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","payload":${helloOkPayload()}}""")
                                "session.start" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"accepted":true,"barrier_seq":1}}""")
                                "playback.load" -> {
                                    val seq = obj["payload"]!!.jsonObject["barrier_seq"]!!.jsonPrimitive.long
                                    webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"barrier_seq":$seq}}""")
                                }
                                "playback.ready" -> {
                                    val seq = obj["payload"]!!.jsonObject["barrier_seq"]!!.jsonPrimitive.long
                                    webSocket.send(
                                        """{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"barrier_seq":$seq,"actual_pts_us":5000000,"t_play_avr_us":${nowUs + 5_000_000L},"lead_breakdown_us":{"decode_prime_us":10000,"dsp_group_delay_us":18500,"max_air_flight_us":9000,"sendspin_buffer_us":600000,"max_uncompensated_hw_us":0,"launch_margin_us":40000},"codec_active":"truehd","renderer_mode":"truehd_vbap","active_decode_chain":"truehd+vbap"}}""",
                                    )
                                }
                                "playback.pause" -> {
                                    pauseCountRemote += obj["payload"]!!.jsonObject["barrier_seq"]!!.jsonPrimitive.long
                                    webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"barrier_seq":1,"flushed":true}}""")
                                }
                                "session.stop" -> {
                                    stopReasons += obj["payload"]!!.jsonObject["reason"]!!.jsonPrimitive.content
                                    webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"stopped":true}}""")
                                }
                            }
                        }
                    },
                )
                .build(),
        )

        val master = FakeVideoMaster()
        val masterFlow = MutableStateFlow<SplitAvVideoMaster?>(master)
        val engine = SendspinAvrSplitAvEngine(
            transportFactory = { SendspinAvrTransport(httpClient, clockUs = { nowUs }) },
            clockUs = { nowUs },
            masterFlow = masterFlow,
            heartbeatIntervalMs = 5_000L,
            videoTimingIntervalMs = 5_000L,
            disconnectGraceMs = 70L,
            initialClockSamples = 0,
            pingIntervalMs = 0L,
        )
        try {
            val started = engine.start(testConfig())
            assertFalse(started)
            waitUntil { engine.theaterSnapshot.value?.banner?.requiresTakeoverConfirm == true }
            assertEquals("session_busy", engine.theaterSnapshot.value?.banner?.code)

            engine.handleTheaterClientEvent(TheaterClientEvent.ConfirmTakeover(true))
            waitUntil { master.holdRequests.any { it.first == 1L } }
            master.emitFirstFrameReady(1L)
            waitUntil { engine.state.value == SplitAvController.State.Playing }

            // 1..3 resync_required triggers re-barrier; 4th in 30s folds back & stops.
            val ws = checkNotNull(serverWs)
            for (seq in 1L..3L) {
                ws.send("""{"v":1,"type":"playback.resync_required","session_id":"sess-test-1","payload":{"barrier_seq":$seq,"drift_us":90000}}""")
                val nextSeq = seq + 1L
                waitUntil { master.holdRequests.any { it.first == nextSeq } }
                master.emitFirstFrameReady(nextSeq)
                waitUntil { engine.state.value == SplitAvController.State.Playing }
            }
            ws.send("""{"v":1,"type":"playback.resync_required","session_id":"sess-test-1","payload":{"barrier_seq":4,"drift_us":90000}}""")
            waitUntil {
                engine.theaterSnapshot.value?.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERY_PROMPT &&
                    "resync_cap" in stopReasons
            }
            engine.handleTheaterClientEvent(TheaterClientEvent.FoldBackRequested)
            waitUntil { engine.state.value == SplitAvController.State.Idle }
            assertEquals(1, master.foldBackCount)
            assertTrue("resync_cap" in stopReasons)
        } finally {
            serverWs?.close(1000, "done")
            engine.shutdown()
        }
    }

    @Test
    fun `auth_invalid triggers callback and unexpected detach pauses then stops after grace`() = runBlocking {
        var serverWs: WebSocket? = null
        val authInvalidCalls = CopyOnWriteArrayList<String>()
        val eventsLog = CopyOnWriteArrayList<String>()
        val nowUs = 30_000_000L

        server.enqueue(
            MockResponse.Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            openedServerSockets += webSocket
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val obj = json.parseToJsonElement(text).jsonObject
                            val type = obj["type"]!!.jsonPrimitive.content
                            val id = obj["id"]?.jsonPrimitive?.content ?: return
                            if (type == "hello") {
                                webSocket.send("""{"v":1,"type":"rpc.error","id":"$id","payload":{"code":"auth_invalid","message":"Revoked","retryable":false}}""")
                            }
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }
                    },
                )
                .build(),
        )
        server.enqueue(
            MockResponse.Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            openedServerSockets += webSocket
                            serverWs = webSocket
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val obj = json.parseToJsonElement(text).jsonObject
                            val type = obj["type"]!!.jsonPrimitive.content
                            val id = obj["id"]?.jsonPrimitive?.content ?: return
                            val sessionId = obj["session_id"]?.jsonPrimitive?.content
                            when (type) {
                                "hello" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","payload":${helloOkPayload()}}""")
                                "session.start" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"accepted":true,"barrier_seq":1}}""")
                                "playback.ready" -> webSocket.send(
                                    """{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"barrier_seq":1,"actual_pts_us":5000000,"t_play_avr_us":${nowUs + 5_000_000L},"lead_breakdown_us":{"decode_prime_us":10000,"dsp_group_delay_us":18500,"max_air_flight_us":9000,"sendspin_buffer_us":600000,"max_uncompensated_hw_us":0,"launch_margin_us":40000},"codec_active":"truehd","renderer_mode":"truehd_vbap","active_decode_chain":"truehd+vbap"}}""",
                                )
                                "playback.pause" -> {
                                    eventsLog += "pause"
                                    webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"barrier_seq":2,"flushed":true}}""")
                                }
                                "session.stop" -> {
                                    eventsLog += "stop:${obj["payload"]!!.jsonObject["reason"]!!.jsonPrimitive.content}"
                                    webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"stopped":true}}""")
                                }
                            }
                        }
                    },
                )
                .build(),
        )

        val masterFlow = MutableStateFlow<SplitAvVideoMaster?>(null)
        val engine = SendspinAvrSplitAvEngine(
            transportFactory = { SendspinAvrTransport(httpClient, clockUs = { nowUs }) },
            clockUs = { nowUs },
            masterFlow = masterFlow,
            onAuthInvalid = { authInvalidCalls += it },
            heartbeatIntervalMs = 5_000L,
            videoTimingIntervalMs = 5_000L,
            disconnectGraceMs = 70L,
            initialClockSamples = 0,
            pingIntervalMs = 0L,
        )
        try {
            // auth_invalid fires callback + requiresRepair banner in RECOVERY_PROMPT
            engine.start(testConfig())
            waitUntil {
                engine.theaterSnapshot.value?.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERY_PROMPT &&
                    authInvalidCalls.isNotEmpty()
            }
            assertEquals(listOf("avr-550e8400e29b41d4a716446655440000"), authInvalidCalls.toList())
            assertTrue(engine.theaterSnapshot.value?.banner?.requiresRepair == true)

            // Valid second connection + unexpected binder death pauses then stops after grace
            val master = FakeVideoMaster()
            masterFlow.value = master
            engine.start(testConfig())
            waitUntil { master.holdRequests.isNotEmpty() }
            master.emitFirstFrameReady(1L)
            waitUntil { engine.state.value == SplitAvController.State.Playing }

            masterFlow.value = null
            waitUntil { engine.state.value == SplitAvController.State.Idle }
            assertFalse(eventsLog.isEmpty())
            assertEquals("pause", eventsLog.first())
            assertTrue("stop:master_lost" in eventsLog)
        } finally {
            serverWs?.close(1000, "done")
            engine.shutdown()
        }
    }

    @Test
    fun `initial firstFrameReady timeout folds back to local playback and resumes player`() = runBlocking {
        var serverWs: WebSocket? = null
        val stopReasons = CopyOnWriteArrayList<String>()
        val nowUs = 10_000_000L

        server.enqueue(
            MockResponse.Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            openedServerSockets += webSocket
                            serverWs = webSocket
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val obj = json.parseToJsonElement(text).jsonObject
                            val type = obj["type"]!!.jsonPrimitive.content
                            val id = obj["id"]?.jsonPrimitive?.content ?: return
                            val sessionId = obj["session_id"]?.jsonPrimitive?.content
                            when (type) {
                                "hello" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","payload":${helloOkPayload()}}""")
                                "session.start" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"accepted":true,"barrier_seq":1}}""")
                                "session.stop" -> {
                                    stopReasons += obj["payload"]!!.jsonObject["reason"]!!.jsonPrimitive.content
                                    webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"stopped":true}}""")
                                }
                            }
                        }
                    },
                )
                .build(),
        )

        val masterFlow = MutableStateFlow<SplitAvVideoMaster?>(null)
        val engine = SendspinAvrSplitAvEngine(
            transportFactory = { SendspinAvrTransport(httpClient, clockUs = { nowUs }) },
            clockUs = { nowUs },
            masterFlow = masterFlow,
            heartbeatIntervalMs = 5_000L,
            videoTimingIntervalMs = 5_000L,
            barrierTimeoutMs = 120L,
            initialClockSamples = 0,
            pingIntervalMs = 0L,
        )
        try {
            val master = FakeVideoMaster()
            masterFlow.value = master
            engine.start(testConfig())
            waitUntil { master.holdRequests.isNotEmpty() }
            // Never emit firstFrameReady — barrier timeout must NOT be swallowed by CancellationException.
            waitUntil {
                engine.theaterSnapshot.value?.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERY_PROMPT &&
                    "barrier_timeout" in stopReasons
            }
            assertEquals("seek_timeout", engine.theaterSnapshot.value?.banner?.code)
            engine.handleTheaterClientEvent(TheaterClientEvent.FoldBackRequested)
            waitUntil { engine.state.value == SplitAvController.State.Idle }
            assertEquals(1, master.foldBackCount)
            assertEquals(true, master.isPlaying.value)
            assertTrue("barrier_timeout" in stopReasons)
        } finally {
            serverWs?.close(1000, "done")
            engine.shutdown()
        }
    }

    @Test
    fun `first user pause and subsequent resume-pause send playback_pause immediately`() = runBlocking {
        var serverWs: WebSocket? = null
        val pauseRequests = CopyOnWriteArrayList<Pair<Long, Boolean>>()
        val nowUs = 10_000_000L

        server.enqueue(
            MockResponse.Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            openedServerSockets += webSocket
                            serverWs = webSocket
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val obj = json.parseToJsonElement(text).jsonObject
                            val type = obj["type"]!!.jsonPrimitive.content
                            val id = obj["id"]?.jsonPrimitive?.content ?: return
                            val sessionId = obj["session_id"]?.jsonPrimitive?.content
                            when (type) {
                                "hello" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","payload":${helloOkPayload()}}""")
                                "clock.ping" -> {
                                    val t1 = obj["payload"]!!.jsonObject["t1_client_us"]!!.jsonPrimitive.long
                                    webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","payload":{"t1_client_us":$t1,"t2_avr_rx_us":$t1,"t3_avr_tx_us":$t1}}""")
                                }
                                "session.start" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"accepted":true,"barrier_seq":1}}""")
                                "playback.ready" -> {
                                    val seq = obj["payload"]!!.jsonObject["barrier_seq"]!!.jsonPrimitive.long
                                    val pts = obj["payload"]!!.jsonObject["actual_pts_us"]!!.jsonPrimitive.long
                                    webSocket.send(
                                        """{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"barrier_seq":$seq,"actual_pts_us":$pts,"t_play_avr_us":${nowUs + 5_000_000L},"lead_breakdown_us":{"decode_prime_us":10000,"dsp_group_delay_us":18500,"max_air_flight_us":9000,"sendspin_buffer_us":600000,"max_uncompensated_hw_us":0,"launch_margin_us":40000},"codec_active":"eac3","renderer_mode":"bed","active_decode_chain":"eac3->bed"}}""",
                                    )
                                }
                                "playback.pause" -> {
                                    val payload = obj["payload"]!!.jsonObject
                                    val seq = payload["barrier_seq"]!!.jsonPrimitive.long
                                    val flush = payload["flush"]!!.jsonPrimitive.content.toBoolean()
                                    pauseRequests += seq to flush
                                    webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"barrier_seq":$seq,"flushed":$flush}}""")
                                }
                                "session.stop" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"stopped":true}}""")
                            }
                        }
                    },
                )
                .build(),
        )

        val masterFlow = MutableStateFlow<SplitAvVideoMaster?>(null)
        val engine = SendspinAvrSplitAvEngine(
            transportFactory = { SendspinAvrTransport(httpClient, clockUs = { nowUs }) },
            clockUs = { nowUs },
            masterFlow = masterFlow,
            heartbeatIntervalMs = 5_000L,
            videoTimingIntervalMs = 5_000L,
            barrierTimeoutMs = 2_000L,
            initialClockSamples = 2,
            pingIntervalMs = 0L,
        )
        try {
            val master = FakeVideoMaster()
            masterFlow.value = master
            engine.start(testConfig())
            waitUntil { master.holdRequests.isNotEmpty() }
            master.emitFirstFrameReady(barrierSeq = 1L)
            waitUntil { engine.state.value == SplitAvController.State.Playing }
            delay(20L)

            // First user pause must NOT be swallowed by stale isMachinePaused flag!
            master.setPlaying(false)
            waitUntil { pauseRequests.size == 1 }
            assertEquals(true, pauseRequests[0].second)

            // User resumes -> barrier 2 -> second user pause must also forward playback.pause!
            master.setPlaying(true)
            waitUntil { master.holdRequests.size == 2 }
            val seq2 = master.holdRequests[1].first
            master.emitFirstFrameReady(barrierSeq = seq2)
            waitUntil { master.startRequests.size == 2 }
            delay(20L)

            master.setPlaying(false)
            waitUntil { pauseRequests.size == 2 }
            assertEquals(true, pauseRequests[1].second)
        } finally {
            serverWs?.close(1000, "done")
            engine.shutdown()
        }
    }

    @Test
    fun `activeOamdObjects propagates from telemetry and clears on decoder fallback`() = runBlocking {
        var serverWs: WebSocket? = null
        val nowUs = 30_000_000L

        server.enqueue(
            MockResponse.Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            openedServerSockets += webSocket
                            serverWs = webSocket
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val obj = json.parseToJsonElement(text).jsonObject
                            val type = obj["type"]!!.jsonPrimitive.content
                            val id = obj["id"]?.jsonPrimitive?.content ?: return
                            val sessionId = obj["session_id"]?.jsonPrimitive?.content
                            when (type) {
                                "hello" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","payload":${helloOkPayload()}}""")
                                "session.start" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"accepted":true,"barrier_seq":1}}""")
                                "playback.load" -> {
                                    val seq = obj["payload"]!!.jsonObject["barrier_seq"]!!.jsonPrimitive.long
                                    webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"barrier_seq":$seq}}""")
                                }
                                "playback.ready" -> {
                                    val seq = obj["payload"]!!.jsonObject["barrier_seq"]!!.jsonPrimitive.long
                                    webSocket.send(
                                        """{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"barrier_seq":$seq,"actual_pts_us":5000000,"t_play_avr_us":${nowUs + 5_000_000L},"lead_breakdown_us":{"decode_prime_us":10000,"dsp_group_delay_us":18500,"max_air_flight_us":9000,"sendspin_buffer_us":600000,"max_uncompensated_hw_us":0,"launch_margin_us":40000},"codec_active":"truehd","renderer_mode":"truehd_vbap","active_decode_chain":"truehd+vbap"}}""",
                                    )
                                }
                                "session.stop" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"stopped":true}}""")
                            }
                        }
                    },
                )
                .build(),
        )

        val master = FakeVideoMaster()
        val masterFlow = MutableStateFlow<SplitAvVideoMaster?>(master)
        val engine = SendspinAvrSplitAvEngine(
            transportFactory = { SendspinAvrTransport(httpClient, clockUs = { nowUs }) },
            clockUs = { nowUs },
            masterFlow = masterFlow,
            heartbeatIntervalMs = 5_000L,
            videoTimingIntervalMs = 5_000L,
            initialClockSamples = 0,
            pingIntervalMs = 0L,
        )
        try {
            engine.start(testConfig())
            waitUntil { master.holdRequests.isNotEmpty() }
            master.emitFirstFrameReady(barrierSeq = 1L)
            waitUntil { engine.state.value == SplitAvController.State.Playing }

            val ws = requireNotNull(serverWs)
            ws.send(
                """{"v":1,"type":"telemetry.session","session_id":"sess-test-1","payload":{"state":"playing","codec_active":"truehd","renderer_mode":"truehd_vbap","active_decode_chain":"truehd+vbap","active_oamd_objects":11,"fallback_active":false,"drift_us":120,"resampler_ppm":0.5,"dsp_group_delay_us":18500,"master_volume":0.8,"muted":false,"eq_bypass":false,"upmix_mode":"native","ma_zone_state":"paused_for_cinema","speakers":[]}}""",
            )
            waitUntil { engine.theaterSnapshot.value?.telemetry?.activeOamdObjects == 11 }
            assertEquals("truehd_vbap", engine.theaterSnapshot.value?.telemetry?.rendererMode)

            ws.send(
                """{"v":1,"type":"decoder.fallback","session_id":"sess-test-1","payload":{"from_chain":"truehd+vbap","to_chain":"truehd->bed","codec_active":"truehd","renderer_mode":"bed","reason":"oamd_parse_err"}}""",
            )
            waitUntil { engine.theaterSnapshot.value?.telemetry?.fallbackActive == true }
            assertEquals(null, engine.theaterSnapshot.value?.telemetry?.activeOamdObjects)
        } finally {
            serverWs?.close(1000, "done")
            engine.shutdown()
        }
    }

    @Test
    fun `startPaused keeps room switch paused until user resumes`() = runBlocking {
        var serverWs: WebSocket? = null
        val readyCount = java.util.concurrent.atomic.AtomicInteger(0)
        val nowUs = 40_000_000L

        server.enqueue(
            MockResponse.Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            openedServerSockets += webSocket
                            serverWs = webSocket
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val obj = json.parseToJsonElement(text).jsonObject
                            val type = obj["type"]!!.jsonPrimitive.content
                            val id = obj["id"]?.jsonPrimitive?.content ?: return
                            val sessionId = obj["session_id"]?.jsonPrimitive?.content
                            when (type) {
                                "hello" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","payload":${helloOkPayload()}}""")
                                "session.start" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"accepted":true,"barrier_seq":1}}""")
                                "playback.load" -> {
                                    val seq = obj["payload"]!!.jsonObject["barrier_seq"]!!.jsonPrimitive.long
                                    webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"barrier_seq":$seq}}""")
                                }
                                "playback.ready" -> {
                                    readyCount.incrementAndGet()
                                    val seq = obj["payload"]!!.jsonObject["barrier_seq"]!!.jsonPrimitive.long
                                    webSocket.send(
                                        """{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"barrier_seq":$seq,"actual_pts_us":5000000,"t_play_avr_us":${nowUs + 5_000_000L},"lead_breakdown_us":{"decode_prime_us":10000,"dsp_group_delay_us":18500,"max_air_flight_us":9000,"sendspin_buffer_us":600000,"max_uncompensated_hw_us":0,"launch_margin_us":40000},"codec_active":"eac3","renderer_mode":"bed","active_decode_chain":"eac3->bed"}}""",
                                    )
                                }
                                "session.stop" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"stopped":true}}""")
                            }
                        }
                    },
                )
                .build(),
        )

        val master = FakeVideoMaster()
        val masterFlow = MutableStateFlow<SplitAvVideoMaster?>(master)
        val engine = SendspinAvrSplitAvEngine(
            transportFactory = { SendspinAvrTransport(httpClient, clockUs = { nowUs }) },
            clockUs = { nowUs },
            masterFlow = masterFlow,
            heartbeatIntervalMs = 5_000L,
            videoTimingIntervalMs = 5_000L,
            initialClockSamples = 0,
            pingIntervalMs = 0L,
        )
        try {
            engine.start(testConfig().copy(startPaused = true))
            waitUntil { engine.state.value == SplitAvController.State.Playing }
            delay(50L)
            assertEquals(0, master.startRequests.size)
            assertEquals(0, readyCount.get())
            assertFalse(master.isPlaying.value)
        } finally {
            serverWs?.close(1000, "done")
            engine.shutdown()
        }
    }

    @Test
    fun `hdmi bitstream telemetry emits one-shot loudness toast, syncs hdmiOutputMode, and sends cec_step`() = runBlocking {
        var serverWs: WebSocket? = null
        var sawBitstreamAwareHello = false
        val receivedCecSteps = CopyOnWriteArrayList<String>()
        val nowUs = 50_000_000L

        server.enqueue(
            MockResponse.Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            openedServerSockets += webSocket
                            serverWs = webSocket
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val obj = json.parseToJsonElement(text).jsonObject
                            val type = obj["type"]!!.jsonPrimitive.content
                            val id = obj["id"]?.jsonPrimitive?.content ?: return
                            val sessionId = obj["session_id"]?.jsonPrimitive?.content
                            val payload = obj["payload"]?.jsonObject
                            when (type) {
                                "hello" -> {
                                    sawBitstreamAwareHello =
                                        payload?.get("hdmi_bitstream_aware")?.jsonPrimitive?.content == "true"
                                    webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","payload":${helloOkPayload()}}""")
                                }
                                "session.start" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"accepted":true,"barrier_seq":1}}""")
                                "room.set_volume" -> {
                                    payload?.get("cec_step")?.jsonPrimitive?.content?.let {
                                        receivedCecSteps += it
                                    }
                                    webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"master_volume":0.45,"muted":false}}""")
                                }
                                "session.stop" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"stopped":true}}""")
                            }
                        }
                    },
                )
                .build(),
        )

        val master = FakeVideoMaster()
        val masterFlow = MutableStateFlow<SplitAvVideoMaster?>(master)
        val engine = SendspinAvrSplitAvEngine(
            transportFactory = { SendspinAvrTransport(httpClient, clockUs = { nowUs }) },
            clockUs = { nowUs },
            masterFlow = masterFlow,
            heartbeatIntervalMs = 5_000L,
            videoTimingIntervalMs = 5_000L,
            initialClockSamples = 0,
            pingIntervalMs = 0L,
        )
        try {
            engine.start(testConfig().copy(startPaused = true))
            waitUntil { serverWs != null }
            assertTrue(sawBitstreamAwareHello)
            val ws = checkNotNull(serverWs)

            // Legacy telemetry.session & room.state_changed omitting HDMI fields default safely (backward compat)
            ws.send(
                """{"v":1,"type":"telemetry.session","session_id":"sess-test-1","payload":{"state":"playing","codec_active":"eac3","renderer_mode":"bed","active_decode_chain":"eac3->bed","active_oamd_objects":null,"fallback_active":false,"drift_us":0,"resampler_ppm":0.0,"dsp_group_delay_us":18500,"master_volume":0.85,"muted":false,"eq_bypass":false,"upmix_mode":"native","ma_zone_state":"paused_for_cinema","speakers":[]}}""",
            )
            waitUntil { engine.theaterSnapshot.value?.telemetry?.rendererMode == "bed" }
            assertEquals("software", engine.theaterSnapshot.value?.telemetry?.volumeControl)
            assertEquals(null, engine.theaterSnapshot.value?.telemetry?.bitstreamCodec)
            assertEquals(null, engine.theaterSnapshot.value?.telemetry?.hdmiRouteReason)
            assertEquals("auto", engine.theaterSnapshot.value?.hdmiOutputMode)
            assertEquals(null, engine.theaterSnapshot.value?.lastToast)

            ws.send(
                """{"v":1,"type":"room.state_changed","payload":{"master_volume":0.85,"muted":false,"eq_bypass":false,"upmix_mode":"native"}}""",
            )
            waitUntil { engine.theaterSnapshot.value?.masterVolume == 0.85 }
            assertEquals("auto", engine.theaterSnapshot.value?.hdmiOutputMode)

            // Transition into hdmi_bitstream at master_volume >= 0.70 must NOT fire loudness toast,
            // and a consecutive hdmi_bitstream push (not an edge transition) must not fire it either.
            ws.send(
                """{"v":1,"type":"telemetry.session","session_id":"sess-test-1","payload":{"state":"playing","codec_active":"truehd","renderer_mode":"hdmi_bitstream","active_decode_chain":"truehd-atmos -> iec61937-spdif -> alsa-hdmi","active_oamd_objects":null,"fallback_active":false,"bitstream_codec":"truehd-atmos","volume_control":"hardware_fixed","hdmi_route_reason":"auto_object_audio_bitstream","drift_us":0,"resampler_ppm":0.0,"dsp_group_delay_us":0,"master_volume":0.80,"muted":false,"eq_bypass":false,"upmix_mode":"native","ma_zone_state":"paused_for_cinema","speakers":[]}}""",
            )
            waitUntil { engine.theaterSnapshot.value?.telemetry?.rendererMode == "hdmi_bitstream" }
            assertEquals(null, engine.theaterSnapshot.value?.lastToast)
            ws.send(
                """{"v":1,"type":"telemetry.session","session_id":"sess-test-1","payload":{"state":"playing","codec_active":"truehd","renderer_mode":"hdmi_bitstream","active_decode_chain":"truehd-atmos -> iec61937-spdif -> alsa-hdmi","active_oamd_objects":null,"fallback_active":false,"bitstream_codec":"truehd-atmos","volume_control":"hardware_fixed","hdmi_route_reason":"auto_object_audio_bitstream","drift_us":5,"resampler_ppm":0.0,"dsp_group_delay_us":0,"master_volume":0.40,"muted":false,"eq_bypass":false,"upmix_mode":"native","ma_zone_state":"paused_for_cinema","speakers":[]}}""",
            )
            waitUntil { engine.theaterSnapshot.value?.telemetry?.driftUs == 5L }
            assertEquals(null, engine.theaterSnapshot.value?.lastToast)

            // Transition back to LPCM bed, then edge-transition into hdmi_bitstream with master_volume < 0.70 -> fires one-shot toast
            ws.send(
                """{"v":1,"type":"telemetry.session","session_id":"sess-test-1","payload":{"state":"playing","codec_active":"ac3","renderer_mode":"bed","active_decode_chain":"ac3->bed","active_oamd_objects":null,"fallback_active":false,"volume_control":"software","drift_us":0,"resampler_ppm":0.0,"dsp_group_delay_us":18500,"master_volume":0.45,"muted":false,"eq_bypass":false,"upmix_mode":"native","ma_zone_state":"paused_for_cinema","speakers":[]}}""",
            )
            waitUntil { engine.theaterSnapshot.value?.telemetry?.rendererMode == "bed" }
            ws.send(
                """{"v":1,"type":"telemetry.session","session_id":"sess-test-1","payload":{"state":"playing","codec_active":"truehd","renderer_mode":"hdmi_bitstream","active_decode_chain":"truehd-atmos -> iec61937-spdif -> alsa-hdmi","active_oamd_objects":null,"fallback_active":false,"bitstream_codec":"truehd-atmos","volume_control":"hardware_fixed","hdmi_route_reason":"auto_object_audio_bitstream","drift_us":0,"resampler_ppm":0.0,"dsp_group_delay_us":0,"master_volume":0.45,"muted":false,"eq_bypass":false,"upmix_mode":"native","ma_zone_state":"paused_for_cinema","speakers":[]}}""",
            )
            waitUntil { engine.theaterSnapshot.value?.telemetry?.rendererMode == "hdmi_bitstream" }
            assertEquals("Soundbar controls volume in Bitstream mode", engine.theaterSnapshot.value?.lastToast)
            assertEquals("truehd-atmos", engine.theaterSnapshot.value?.telemetry?.bitstreamCodec)
            assertEquals("hardware_fixed", engine.theaterSnapshot.value?.telemetry?.volumeControl)
            assertEquals("auto_object_audio_bitstream", engine.theaterSnapshot.value?.telemetry?.hdmiRouteReason)

            // RoomStateChanged propagates hdmi_output_mode
            ws.send(
                """{"v":1,"type":"room.state_changed","payload":{"master_volume":0.45,"muted":false,"eq_bypass":false,"upmix_mode":"native","hdmi_output_mode":"pcm_only"}}""",
            )
            waitUntil { engine.theaterSnapshot.value?.hdmiOutputMode == "pcm_only" }

            // CecVolumeStep dispatches room.set_volume { cec_step }
            engine.handleTheaterClientEvent(TheaterClientEvent.CecVolumeStep("volume_up"))
            waitUntil { receivedCecSteps.contains("volume_up") }
        } finally {
            serverWs?.close(1000, "done")
            engine.shutdown()
        }
    }

    @Test
    fun `audio interrupted pauses video and resumes on recovered without losing user pause`() = runBlocking {
        var serverWs: WebSocket? = null
        val nowUs = 10_000_000L
        server.enqueue(
            MockResponse.Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            openedServerSockets += webSocket
                            serverWs = webSocket
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val obj = json.parseToJsonElement(text).jsonObject
                            val type = obj["type"]!!.jsonPrimitive.content
                            val id = obj["id"]?.jsonPrimitive?.content ?: return
                            val sessionId = obj["session_id"]?.jsonPrimitive?.content
                            when (type) {
                                "hello" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","payload":${helloOkPayload()}}""")
                                "session.start" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"accepted":true,"barrier_seq":1}}""")
                                "playback.load" -> {
                                    val seq = obj["payload"]!!.jsonObject["barrier_seq"]!!.jsonPrimitive.long
                                    webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"barrier_seq":$seq}}""")
                                }
                                "playback.ready" -> {
                                    val seq = obj["payload"]!!.jsonObject["barrier_seq"]!!.jsonPrimitive.long
                                    val pts = obj["payload"]!!.jsonObject["actual_pts_us"]!!.jsonPrimitive.long
                                    webSocket.send(
                                        """{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"barrier_seq":$seq,"actual_pts_us":$pts,"t_play_avr_us":${nowUs + 5_000_000L},"lead_breakdown_us":{"decode_prime_us":10000,"dsp_group_delay_us":18500,"max_air_flight_us":9000,"sendspin_buffer_us":600000,"max_uncompensated_hw_us":0,"launch_margin_us":40000},"codec_active":"truehd","renderer_mode":"truehd_vbap","active_decode_chain":"truehd+vbap"}}""",
                                    )
                                }
                                "session.stop" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"stopped":true}}""")
                            }
                        }
                    },
                )
                .build(),
        )

        val master = FakeVideoMaster()
        val masterFlow = MutableStateFlow<SplitAvVideoMaster?>(master)
        val engine = SendspinAvrSplitAvEngine(
            transportFactory = { SendspinAvrTransport(httpClient, clockUs = { nowUs }) },
            clockUs = { nowUs },
            masterFlow = masterFlow,
            heartbeatIntervalMs = 5_000L,
            videoTimingIntervalMs = 5_000L,
            initialClockSamples = 0,
            pingIntervalMs = 0L,
        )
        try {
            engine.start(testConfig())
            waitUntil { master.holdRequests.isNotEmpty() }
            master.emitFirstFrameReady(barrierSeq = 1L, ptsUs = 5_000_000L)
            waitUntil { engine.state.value == SplitAvController.State.Playing }
            assertEquals(dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.PLAYING, engine.theaterSnapshot.value?.phase)

            val ws = checkNotNull(serverWs)
            ws.send(
                """{"v":1,"type":"playback.audio_interrupted","session_id":"sess-test-1","payload":{"barrier_seq":1,"stage":"ingest","code":"http_timeout","retryable":true,"recovering":true,"recovery_budget_ms":4500}}""",
            )
            waitUntil { engine.theaterSnapshot.value?.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERING }
            assertTrue(master.pauseCount >= 1)

            ws.send(
                """{"v":1,"type":"playback.audio_recovered","session_id":"sess-test-1","payload":{"barrier_seq":1,"stage":"ingest","elapsed_ms":420}}""",
            )
            waitUntil { master.holdRequests.size >= 2 }
            val nextSeq = master.holdRequests.last().first
            master.emitFirstFrameReady(barrierSeq = nextSeq, ptsUs = 5_000_000L)
            waitUntil { engine.theaterSnapshot.value?.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.PLAYING }
            assertTrue(master.isPlaying.value)
        } finally {
            serverWs?.close(1000, "done")
            engine.shutdown()
        }
    }

    @Test
    fun `taken_over release enters non-retryable prompt and manual foldback supports later reconnect`() = runBlocking {
        var serverWs1: WebSocket? = null
        var serverWs2: WebSocket? = null
        val nowUs = 10_000_000L

        fun makeListener(onOpenWs: (WebSocket) -> Unit) = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                openedServerSockets += webSocket
                onOpenWs(webSocket)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val obj = json.parseToJsonElement(text).jsonObject
                val type = obj["type"]!!.jsonPrimitive.content
                val id = obj["id"]?.jsonPrimitive?.content ?: return
                val sessionId = obj["session_id"]?.jsonPrimitive?.content
                when (type) {
                    "hello" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","payload":${helloOkPayload()}}""")
                    "session.start" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"accepted":true,"barrier_seq":1}}""")
                    "playback.ready" -> {
                        val seq = obj["payload"]!!.jsonObject["barrier_seq"]!!.jsonPrimitive.long
                        val pts = obj["payload"]!!.jsonObject["actual_pts_us"]!!.jsonPrimitive.long
                        webSocket.send(
                            """{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"barrier_seq":$seq,"actual_pts_us":$pts,"t_play_avr_us":${nowUs + 5_000_000L},"lead_breakdown_us":{"decode_prime_us":10000,"dsp_group_delay_us":18500,"max_air_flight_us":9000,"sendspin_buffer_us":600000,"max_uncompensated_hw_us":0,"launch_margin_us":40000},"codec_active":"truehd","renderer_mode":"truehd_vbap","active_decode_chain":"truehd+vbap"}}""",
                        )
                    }
                    "session.stop" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"stopped":true}}""")
                }
            }
        }

        server.enqueue(MockResponse.Builder().webSocketUpgrade(makeListener { serverWs1 = it }).build())
        server.enqueue(MockResponse.Builder().webSocketUpgrade(makeListener { serverWs2 = it }).build())

        val master = FakeVideoMaster()
        val masterFlow = MutableStateFlow<SplitAvVideoMaster?>(master)
        val engine = SendspinAvrSplitAvEngine(
            transportFactory = { SendspinAvrTransport(httpClient, clockUs = { nowUs }) },
            clockUs = { nowUs },
            masterFlow = masterFlow,
            heartbeatIntervalMs = 5_000L,
            videoTimingIntervalMs = 5_000L,
            initialClockSamples = 0,
            pingIntervalMs = 0L,
        )
        try {
            engine.start(testConfig())
            waitUntil { master.holdRequests.isNotEmpty() }
            master.emitFirstFrameReady(barrierSeq = 1L, ptsUs = 5_000_000L)
            waitUntil { engine.state.value == SplitAvController.State.Playing }

            // Non-retryable taken_over jumps straight to RECOVERY_PROMPT without retrying
            checkNotNull(serverWs1).send(
                """{"v":1,"type":"session.released","session_id":"sess-test-1","payload":{"reason":"taken_over","retryable":false}}""",
            )
            waitUntil {
                engine.theaterSnapshot.value?.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.RECOVERY_PROMPT
            }
            assertFalse(engine.theaterSnapshot.value?.canRetryRoom ?: true)

            // User clicks Switch to Local Audio
            engine.handleTheaterClientEvent(TheaterClientEvent.FoldBackRequested)
            waitUntil {
                engine.theaterSnapshot.value?.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.FOLDED_BACK_LOCAL
            }
            assertTrue(master.foldBackCount >= 1)
            assertTrue(engine.hasRecoverableSession())

            // Manual ReconnectRequested re-mutes local audio symmetrically and reconnects
            engine.handleTheaterClientEvent(TheaterClientEvent.ReconnectRequested)
            waitUntil { serverWs2 != null && master.holdRequests.size >= 2 }
            assertEquals(true, master.mutedCalls.last())
            master.emitFirstFrameReady(barrierSeq = 1L, ptsUs = 5_000_000L)
            waitUntil { engine.theaterSnapshot.value?.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.PLAYING }
        } finally {
            serverWs1?.close(1000, "done")
            serverWs2?.close(1000, "done")
            engine.shutdown()
        }
    }

    @Test
    fun `sync delay nudges coalesce via debounce, persist immediately, and SetClientDisplayOffset persists`() = runBlocking {
        var serverWs: WebSocket? = null
        val nowUs = 10_000_000L
        val receivedSetSyncDelays = mutableListOf<Pair<Long, Boolean>>()
        val readyBarrierSeqs = mutableListOf<Long>()

        server.enqueue(
            MockResponse.Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            openedServerSockets += webSocket
                            serverWs = webSocket
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val obj = json.parseToJsonElement(text).jsonObject
                            val type = obj["type"]!!.jsonPrimitive.content
                            val id = obj["id"]?.jsonPrimitive?.content ?: return
                            val sessionId = obj["session_id"]?.jsonPrimitive?.content
                            val payload = obj["payload"]?.jsonObject
                            when (type) {
                                "hello" -> {
                                    val helloJson = helloOkPayload().replace(
                                        """"dts_height_upmix":true""",
                                        """"dts_height_upmix":true,"per_codec_delays":true,"live_auto_sync":true,"pipeline_health_events":true""",
                                    )
                                    webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","payload":$helloJson}""")
                                }
                                "session.start" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"accepted":true,"barrier_seq":1}}""")
                                "playback.ready" -> {
                                    val seq = payload!!["barrier_seq"]!!.jsonPrimitive.long
                                    val pts = payload["actual_pts_us"]!!.jsonPrimitive.long
                                    readyBarrierSeqs += seq
                                    webSocket.send(
                                        """{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"barrier_seq":$seq,"actual_pts_us":$pts,"t_play_avr_us":${nowUs + 5_000_000L},"lead_breakdown_us":{"decode_prime_us":10000,"dsp_group_delay_us":18500,"max_air_flight_us":9000,"sendspin_buffer_us":80000,"max_uncompensated_hw_us":0,"launch_margin_us":40000},"delay_budget_us":{"decode_prime_us":10000,"sendspin_buffer_us":80000,"actual_preroll_us":80000,"dsp_group_delay_us":18500,"effective_hw_delay_us":145000,"max_air_flight_us":9000,"launch_margin_us":40000,"total_lead_us":302500},"hw_delay_source":"learned","delay_key":"local-hdmi-0:bitstream:truehd","codec_active":"truehd","renderer_mode":"hdmi_bitstream","active_decode_chain":"truehd-atmos -> iec61937-spdif -> alsa-hdmi"}}""",
                                    )
                                }
                                "room.set_sync_delay" -> {
                                    val d = payload!!["delay_us"]!!.jsonPrimitive.long
                                    val p = payload["persist"]!!.jsonPrimitive.content.toBoolean()
                                    receivedSetSyncDelays += d to p
                                    webSocket.send(
                                        """{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"applied_delay_us":$d,"delay_key":"local-hdmi-0:bitstream:truehd","persisted":$p}}""",
                                    )
                                }
                                "session.stop" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"stopped":true}}""")
                            }
                        }
                    },
                )
                .build(),
        )

        val persistedOffsets = mutableListOf<Int>()
        val master = FakeVideoMaster()
        val masterFlow = MutableStateFlow<SplitAvVideoMaster?>(master)
        val engine = SendspinAvrSplitAvEngine(
            transportFactory = { SendspinAvrTransport(httpClient, clockUs = { nowUs }) },
            httpClient = dev.jdtech.jellyfin.cast.adapter.sendspinavr.SendspinAvrHttpClient(httpClient),
            clockUs = { nowUs },
            masterFlow = masterFlow,
            onClientDisplayOffsetChanged = { persistedOffsets += it },
            heartbeatIntervalMs = 5_000L,
            videoTimingIntervalMs = 5_000L,
            syncDelayDebounceMs = 80L,
            initialClockSamples = 0,
            pingIntervalMs = 0L,
        )
        try {
            engine.start(testConfig())
            waitUntil { master.holdRequests.isNotEmpty() }
            master.emitFirstFrameReady(barrierSeq = 1L, ptsUs = 5_000_000L)
            waitUntil { engine.state.value == SplitAvController.State.Playing }

            assertTrue(engine.theaterSnapshot.value?.perCodecDelaysSupported == true)
            assertTrue(engine.theaterSnapshot.value?.liveAutoSyncSupported == true)
            assertEquals(145_000L, engine.theaterSnapshot.value?.telemetry?.effectiveHwDelayUs)
            assertEquals("learned", engine.theaterSnapshot.value?.telemetry?.hwDelaySource)

            // Three rapid non-persisted nudges coalesce into a single room.set_sync_delay
            engine.handleTheaterClientEvent(TheaterClientEvent.AdjustTheaterSyncDelay(170_000L, persist = false))
            engine.handleTheaterClientEvent(TheaterClientEvent.AdjustTheaterSyncDelay(195_000L, persist = false))
            engine.handleTheaterClientEvent(TheaterClientEvent.AdjustTheaterSyncDelay(220_000L, persist = false))
            waitUntil { receivedSetSyncDelays.size == 1 }
            assertEquals(220_000L to false, receivedSetSyncDelays.single())
            waitUntil { master.holdRequests.size >= 2 }
            master.emitFirstFrameReady(barrierSeq = master.holdRequests.last().first, ptsUs = 5_000_000L)
            waitUntil { readyBarrierSeqs.size >= 2 }

            // Persisted save fires immediately without waiting for debounce
            engine.handleTheaterClientEvent(TheaterClientEvent.AdjustTheaterSyncDelay(220_000L, persist = true))
            waitUntil { receivedSetSyncDelays.size == 2 }
            assertEquals(220_000L to true, receivedSetSyncDelays.last())
            waitUntil { master.holdRequests.size >= 3 }
            master.emitFirstFrameReady(barrierSeq = master.holdRequests.last().first, ptsUs = 5_000_000L)
            waitUntil { readyBarrierSeqs.size >= 3 }

            // SetClientDisplayOffset invokes :main persistence callback and updates snapshot + triggers calibration barrier
            engine.handleTheaterClientEvent(TheaterClientEvent.SetClientDisplayOffset(40))
            assertEquals(listOf(40), persistedOffsets)
            assertEquals(40, engine.theaterSnapshot.value?.clientDisplayOffsetMs)
            waitUntil { master.holdRequests.size >= 4 }
            master.emitFirstFrameReady(barrierSeq = master.holdRequests.last().first, ptsUs = 5_000_000L)
            waitUntil { readyBarrierSeqs.size >= 4 }
            // Calibration barriers must never trigger fold-back even after 4+ barriers
            assertEquals(dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.PLAYING, engine.theaterSnapshot.value?.phase)
        } finally {
            serverWs?.close(1000, "done")
            engine.shutdown()
        }
    }

    @Test
    fun `auto sync persists learned delay and undo deletes first-time entry via DELETE`() = runBlocking {
        var serverWs: WebSocket? = null
        val nowUs = 10_000_000L
        val setSyncCalls = CopyOnWriteArrayList<Triple<Long, Boolean, String>>()

        server.enqueue(
            MockResponse.Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            openedServerSockets += webSocket
                            serverWs = webSocket
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val obj = json.parseToJsonElement(text).jsonObject
                            val type = obj["type"]!!.jsonPrimitive.content
                            val id = obj["id"]?.jsonPrimitive?.content ?: return
                            val sessionId = obj["session_id"]?.jsonPrimitive?.content
                            val payload = obj["payload"]?.jsonObject
                            when (type) {
                                "hello" -> {
                                    val helloJson = helloOkPayload().replace(
                                        """"dts_height_upmix":true""",
                                        """"dts_height_upmix":true,"per_codec_delays":true,"live_auto_sync":true,"pipeline_health_events":true""",
                                    )
                                    webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","payload":$helloJson}""")
                                }
                                "session.start" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"accepted":true,"barrier_seq":1}}""")
                                "playback.ready" -> {
                                    val seq = payload!!["barrier_seq"]!!.jsonPrimitive.long
                                    val pts = payload["actual_pts_us"]!!.jsonPrimitive.long
                                    webSocket.send(
                                        """{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"barrier_seq":$seq,"actual_pts_us":$pts,"t_play_avr_us":${nowUs + 5_000_000L},"lead_breakdown_us":{"decode_prime_us":10000,"dsp_group_delay_us":0,"max_air_flight_us":8000,"sendspin_buffer_us":80000,"max_uncompensated_hw_us":0,"launch_margin_us":40000},"delay_budget_us":{"decode_prime_us":10000,"sendspin_buffer_us":80000,"actual_preroll_us":80000,"dsp_group_delay_us":0,"effective_hw_delay_us":20000,"max_air_flight_us":8000,"launch_margin_us":40000,"total_lead_us":158000},"hw_delay_source":"default","delay_key":"local-hdmi-0:bitstream:truehd","codec_active":"truehd","renderer_mode":"hdmi_bitstream","active_decode_chain":"truehd-atmos -> iec61937-spdif -> alsa-hdmi"}}""",
                                    )
                                }
                                "room.set_sync_delay" -> {
                                    val d = payload!!["delay_us"]!!.jsonPrimitive.long
                                    val p = payload["persist"]!!.jsonPrimitive.content.toBoolean()
                                    val src = payload["source"]!!.jsonPrimitive.content
                                    setSyncCalls += Triple(d, p, src)
                                    webSocket.send(
                                        """{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"applied_delay_us":$d,"delay_key":"local-hdmi-0:bitstream:truehd","persisted":$p}}""",
                                    )
                                }
                                "session.stop" -> webSocket.send("""{"v":1,"type":"rpc.ok","id":"$id","session_id":"$sessionId","payload":{"stopped":true}}""")
                            }
                        }
                    },
                )
                .build(),
        )
        // Enqueue HTTP DELETE response for Undo (since prior source was "default", priorEntry == null)
        server.enqueue(MockResponse(code = 200, body = """{"deleted_count":1}"""))

        val master = FakeVideoMaster()
        val masterFlow = MutableStateFlow<SplitAvVideoMaster?>(master)
        val engine = SendspinAvrSplitAvEngine(
            transportFactory = { SendspinAvrTransport(httpClient, clockUs = { nowUs }) },
            httpClient = dev.jdtech.jellyfin.cast.adapter.sendspinavr.SendspinAvrHttpClient(httpClient),
            clockUs = { nowUs },
            masterFlow = masterFlow,
            heartbeatIntervalMs = 5_000L,
            videoTimingIntervalMs = 5_000L,
            initialClockSamples = 0,
            pingIntervalMs = 0L,
        )
        try {
            engine.start(testConfig())
            waitUntil { master.holdRequests.isNotEmpty() }
            master.emitFirstFrameReady(barrierSeq = 1L, ptsUs = 5_000_000L)
            waitUntil { engine.state.value == SplitAvController.State.Playing }

            engine.handleTheaterClientEvent(
                TheaterClientEvent.AutoSyncResult(
                    syncAttemptId = "sync-1",
                    accepted = true,
                    withinDeadband = false,
                    rejectReason = null,
                    measuredLagUs = 145_000L,
                    recommendedHwDelayUs = 165_000L,
                    appliedHwDelayUs = 20_000L,
                    clockUncertaintyUs = 1_200L,
                    refRmsDbfs = -18.0,
                    micRmsDbfs = -26.0,
                    psr = 14.5,
                    subwindowSpreadUs = 1_500L,
                    confidence = 0.85,
                    micSource = "UNPROCESSED",
                    routedDeviceType = 15,
                    outputMode = "hdmi_bitstream",
                    codecFamily = "truehd",
                ),
            )
            waitUntil { setSyncCalls.size == 1 }
            assertEquals(Triple(165_000L, true, "auto_sync"), setSyncCalls[0])
            assertTrue(engine.theaterSnapshot.value?.autoSync?.canUndo == true)

            // Complete calibration barrier before Undo
            waitUntil { master.holdRequests.size >= 2 }
            master.emitFirstFrameReady(barrierSeq = master.holdRequests.last().first, ptsUs = 5_000_000L)
            waitUntil { engine.theaterSnapshot.value?.phase == dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase.PLAYING }

            // Undo must DELETE the newly created learned entry and reapply 20_000 us non-persisted
            engine.handleTheaterClientEvent(TheaterClientEvent.UndoAutoSyncRequested)
            waitUntil { setSyncCalls.size == 2 }
            assertEquals(Triple(20_000L, false, "manual"), setSyncCalls[1])
            // First request on MockWebServer was WS upgrade; second was HTTP DELETE /api/v1/room/sync-delays?key=...
            server.takeRequest() // WS upgrade
            val deleteReq = server.takeRequest()
            assertEquals("DELETE", deleteReq.method)
            assertTrue(deleteReq.target.contains("/api/v1/room/sync-delays"))
            assertTrue(deleteReq.target.contains("local-hdmi-0%3Abitstream%3Atruehd"))
        } finally {
            serverWs?.close(1000, "done")
            engine.shutdown()
        }
    }
}
