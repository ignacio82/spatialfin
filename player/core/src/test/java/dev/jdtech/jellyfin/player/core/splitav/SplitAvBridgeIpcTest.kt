package dev.jdtech.jellyfin.player.core.splitav

import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SplitAvBridgeIpcTest {

    @After
    fun tearDown() {
        SplitAvTheaterBridge.setOutboundEventForwarder(null)
        SplitAvTheaterBridge.updateSnapshot(null)
    }

    @Test
    fun `RoomGeometryContract and TheaterAudioTelemetry JSON round-trip preserves nullables`() {
        val geometry = RoomGeometryContract(
            roomProfileVersion = 4,
            roomName = "Living Room Theater",
            layout = "7.1.4",
            lcrScreenPlane = TheaterScreenPlaneContract(
                centerM = listOf(0.0, 0.05, -2.85),
                widthM = 2.4,
                heightM = 1.35,
                normalVec = listOf(0.0, 0.0, 1.0),
            ),
            speakers = listOf(
                TheaterSpeakerContract(
                    role = "FL",
                    clientId = "pi-front-dac",
                    channelIndex = 0,
                    transportTier = "wired_front_multich",
                    coordM = listOf(-1.25, 0.0, -2.80),
                ),
            ),
        )
        val decodedGeometry = RoomGeometryContract.fromJson(JSONObject(geometry.toJson().toString()))
        assertEquals(geometry, decodedGeometry)

        val telemetry = TheaterAudioTelemetry(
            sessionId = "sess-1",
            state = "playing",
            driftUs = -1250L,
            resamplerPpm = -18.4,
            clockUncertaintyUs = 450L,
            tPlayLaunchErrorUs = 320L,
            dspGroupDelayUs = 18500L,
            codecActive = "truehd",
            rendererMode = "truehd_vbap",
            activeDecodeChain = "truehd+vbap",
            eqBypass = true,
            degradedSpeaker = null,
            fallbackActive = false,
            fallbackReason = null,
            activeOamdObjects = 11,
        )
        val decodedTelemetry = TheaterAudioTelemetry.fromJson(JSONObject(telemetry.toJson().toString()))
        assertEquals(telemetry, decodedTelemetry)
        assertNull(decodedTelemetry.degradedSpeaker)
        assertEquals(11, decodedTelemetry.activeOamdObjects)

        val telemetryNoObjects = telemetry.copy(activeOamdObjects = null)
        val decodedNoObjects = TheaterAudioTelemetry.fromJson(JSONObject(telemetryNoObjects.toJson().toString()))
        assertNull(decodedNoObjects.activeOamdObjects)
    }

    @Test
    fun `TheaterSessionSnapshot and TheaterClientEvent JSON round-trips match across types`() {
        val snapshot = TheaterSessionSnapshot(
            active = true,
            serverId = "avr-550e8400",
            serverName = "Living Room",
            sessionId = "sess-42",
            masterVolume = 0.72,
            muted = false,
            eqBypass = true,
            upmixMode = "dts_height_upmix",
            maZoneState = "paused_for_cinema",
            lcrScreenLockEnabled = false,
            anchorUuid = "uuid-wall-1",
            anchorToMlpTransform = listOf(1f, 0f, -2.5f, 0.1f, 0f, 0f, 1f),
            roomGeometry = RoomGeometryContract(
                roomProfileVersion = 2,
                roomName = "Den",
                layout = "5.1",
            ),
            telemetry = TheaterAudioTelemetry(sessionId = "sess-42", state = "playing", driftUs = 800L),
            banner = TheaterHudBanner(
                code = "session_busy",
                message = "Take over?",
                retryable = true,
                requiresTakeoverConfirm = true,
            ),
            lastToast = "Speaker SR degraded",
            availableRooms = listOf(
                TheaterRoomSummaryContract(
                    receiverId = "SendspinAvr:avr-550e8400",
                    roomId = "room-living",
                    roomName = "Living Room",
                    layout = "7.1.4",
                    isCurrent = true,
                ),
                TheaterRoomSummaryContract(
                    receiverId = "SendspinAvr:avr-550e8400::room-bedroom",
                    roomId = "room-bedroom",
                    roomName = "Bedroom",
                    layout = "2.0",
                    isCurrent = false,
                ),
            ),
        )
        val decodedSnapshot = TheaterSessionSnapshot.fromJsonString(snapshot.toJsonString())
        assertEquals(snapshot, decodedSnapshot)

        val events = listOf(
            TheaterClientEvent.BufferingStall(barrierSeq = 3L, stalled = true),
            TheaterClientEvent.AudioTrackChanged(mediaStreamIndex = 2, codec = "truehd"),
            TheaterClientEvent.MediaItemChanged(itemId = "ep-9", mediaSourceId = "src-9", audioStreamIndex = 1),
            TheaterClientEvent.SetVolume(volume = 0.5, muted = false),
            TheaterClientEvent.SetMuted(muted = true),
            TheaterClientEvent.SetEqBypass(bypass = true),
            TheaterClientEvent.SetUpmixMode(mode = "native"),
            TheaterClientEvent.SetLcrScreenLockPref(enabled = false),
            TheaterClientEvent.CenterSnap(durationMs = 200, gainDbfs = -18.0),
            TheaterClientEvent.ConfirmTakeover(confirm = true),
            TheaterClientEvent.ReconnectRequested,
            TheaterClientEvent.SwitchRoom(receiverId = "SendspinAvr:avr-550e8400::room-bedroom"),
            TheaterClientEvent.SwitchRoom(receiverId = TheaterClientEvent.LOCAL_AUDIO_RECEIVER_ID),
        )
        events.forEach { event ->
            assertEquals(event, TheaterClientEvent.fromJsonString(event.toJsonString()))
        }
    }

    @Test
    fun `TheaterHudHelpers cycles all 4 upmix modes and formats Atmos VBAP and fallback badges`() {
        assertEquals("all_channel_stereo", TheaterHudHelpers.nextUpmixMode("native"))
        assertEquals("dts_height_upmix", TheaterHudHelpers.nextUpmixMode("all_channel_stereo"))
        assertEquals("neural_height", TheaterHudHelpers.nextUpmixMode("dts_height_upmix"))
        assertEquals("native", TheaterHudHelpers.nextUpmixMode("neural_height"))
        assertEquals("native", TheaterHudHelpers.nextUpmixMode("unknown_mode"))

        assertEquals("Upmix: Native", TheaterHudHelpers.upmixModeLabel("native"))
        assertEquals("Upmix: All-Ch", TheaterHudHelpers.upmixModeLabel("all_channel_stereo"))
        assertEquals("Upmix: Height", TheaterHudHelpers.upmixModeLabel("dts_height_upmix"))
        assertEquals("Upmix: Neural", TheaterHudHelpers.upmixModeLabel("neural_height"))

        assertEquals(
            "Atmos VBAP · 11 obj",
            TheaterHudHelpers.formatAtmosBadge(
                TheaterAudioTelemetry(rendererMode = "truehd_vbap", activeOamdObjects = 11),
            ),
        )
        assertEquals(
            "Atmos VBAP",
            TheaterHudHelpers.formatAtmosBadge(
                TheaterAudioTelemetry(rendererMode = "truehd_vbap", activeOamdObjects = 0),
            ),
        )
        assertEquals(
            "Atmos VBAP",
            TheaterHudHelpers.formatAtmosBadge(
                TheaterAudioTelemetry(rendererMode = "truehd_vbap", activeOamdObjects = null),
            ),
        )
        assertEquals(
            "Atmos JOC · 12 obj",
            TheaterHudHelpers.formatAtmosBadge(
                TheaterAudioTelemetry(rendererMode = "eac3_joc", activeOamdObjects = 12),
            ),
        )
        assertEquals(
            "Atmos JOC",
            TheaterHudHelpers.formatAtmosBadge(
                TheaterAudioTelemetry(rendererMode = "eac3_joc", activeOamdObjects = 0),
            ),
        )
        assertEquals(
            "Bed Fallback",
            TheaterHudHelpers.formatAtmosBadge(
                TheaterAudioTelemetry(rendererMode = "bed", fallbackActive = true, activeOamdObjects = 11),
            ),
        )
        assertEquals(
            "Bed Fallback (oamd_err)",
            TheaterHudHelpers.formatAtmosBadge(
                TheaterAudioTelemetry(rendererMode = "bed", fallbackActive = true, fallbackReason = "oamd_err"),
            ),
        )
        assertNull(
            TheaterHudHelpers.formatAtmosBadge(
                TheaterAudioTelemetry(rendererMode = "bed", fallbackActive = false),
            ),
        )
    }

    @Test
    fun `SplitAvVideoTiming preserves ms and us fidelity`() {
        val timing = SplitAvVideoTiming(
            mediaPositionMs = 1234L,
            releaseMonotonicMs = 5678L,
            sampledMonotonicMs = 5670L,
            mediaPositionUs = 1_234_567L,
            releaseBoottimeUs = 5_678_901L,
        )
        assertEquals(1234L, timing.mediaPositionMs)
        assertEquals(1_234_567L, timing.mediaPositionUs)
        assertEquals(5_678_901L, timing.releaseBoottimeUs)
    }

    @Test
    fun `ProxyVideoMaster dispatches T_play messages and routes inbound XR events`() = runBlocking {
        val handledMessages = mutableListOf<Message>()
        val clientMessenger = Messenger(
            Handler(Looper.getMainLooper()) { msg ->
                handledMessages += Message.obtain(msg)
                true
            },
        )
        val proxy = ProxyVideoMaster()
        proxy.attachClient(clientMessenger)

        proxy.prepareAndHoldAt(barrierSeq = 7L, targetPositionMs = 45_000L)
        proxy.startAtBoottimeUs(barrierSeq = 7L, tPlayClientUs = 9_123_456L)
        val sentSnapshot = TheaterSessionSnapshot(active = true, sessionId = "s-7", masterVolume = 0.6)
        proxy.sendTheaterSnapshot(sentSnapshot)

        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(3, handledMessages.size)
        assertEquals(SplitAvBridgeIpcMessage.MSG_PREPARE_HOLD, handledMessages[0].what)
        assertEquals(7L, handledMessages[0].data.getLong(SplitAvBridgeIpcMessage.KEY_BARRIER_SEQ))
        assertEquals(45_000L, handledMessages[0].data.getLong(SplitAvBridgeIpcMessage.KEY_POSITION_MS))

        assertEquals(SplitAvBridgeIpcMessage.MSG_START_AT_BOOTTIME_US, handledMessages[1].what)
        assertEquals(7L, handledMessages[1].data.getLong(SplitAvBridgeIpcMessage.KEY_BARRIER_SEQ))
        assertEquals(9_123_456L, handledMessages[1].data.getLong(SplitAvBridgeIpcMessage.KEY_T_PLAY_CLIENT_US))

        assertEquals(SplitAvBridgeIpcMessage.MSG_THEATER_SNAPSHOT, handledMessages[2].what)
        val payloadStr = handledMessages[2].data.getString(SplitAvBridgeIpcMessage.KEY_JSON_PAYLOAD)
        assertNotNull(payloadStr)
        assertEquals(sentSnapshot, TheaterSessionSnapshot.fromJsonString(payloadStr!!))

        val readyFuture = async(start = CoroutineStart.UNDISPATCHED) { proxy.firstFrameReady.take(1).toList() }
        proxy.applyFirstFrameReady(barrierSeq = 7L, actualPtsUs = 45_001_200L)
        val readyList = withTimeout(1_000L) { readyFuture.await() }
        assertEquals(SplitAvFirstFrameReady(7L, 45_001_200L), readyList.single())

        val trackFuture = async(start = CoroutineStart.UNDISPATCHED) { proxy.trackSwitches.take(1).toList() }
        val bridgeEventsFuture = async(start = CoroutineStart.UNDISPATCHED) {
            SplitAvTheaterBridge.clientEvents.take(2).toList()
        }
        proxy.applyTheaterEvent(TheaterClientEvent.AudioTrackChanged(mediaStreamIndex = 3, codec = "dts-hd"))
        proxy.applyTheaterEvent(TheaterClientEvent.BufferingStall(barrierSeq = 7L, stalled = true))

        assertTrue(proxy.isBufferingStalled.value)
        assertEquals(SplitAvTrackSwitchRequest(3, "dts-hd"), withTimeout(1_000L) { trackFuture.await() }.single())
        assertEquals(2, withTimeout(1_000L) { bridgeEventsFuture.await() }.size)
    }

    @Test
    fun `bitstream telemetry, hdmi_output_mode, CecVolumeStep, and HUD helpers round-trip cleanly`() {
        val bsTelemetry = TheaterAudioTelemetry(
            sessionId = "sess-bs",
            state = "playing",
            codecActive = "truehd",
            rendererMode = "hdmi_bitstream",
            activeDecodeChain = "truehd-atmos -> iec61937-spdif -> alsa-hdmi",
            bitstreamCodec = "truehd-atmos",
            volumeControl = "cec",
            hdmiRouteReason = "auto_object_audio_bitstream",
        )
        assertEquals(
            bsTelemetry,
            TheaterAudioTelemetry.fromJson(JSONObject(bsTelemetry.toJson().toString())),
        )

        val snap = TheaterSessionSnapshot(
            active = true,
            sessionId = "sess-bs",
            hdmiOutputMode = "prefer_bitstream",
            telemetry = bsTelemetry,
        )
        assertEquals(snap, TheaterSessionSnapshot.fromJsonString(snap.toJsonString()))

        val cecEvent = TheaterClientEvent.CecVolumeStep("volume_up")
        assertEquals(cecEvent, TheaterClientEvent.fromJsonString(cecEvent.toJsonString()))

        val expectedBadges = mapOf(
            "truehd-atmos" to "TrueHD Atmos · Bitstream",
            "eac3-joc" to "Dolby Atmos · Bitstream",
            "dtsx" to "DTS:X · Bitstream",
            "truehd" to "TrueHD · Bitstream",
            "eac3" to "E-AC-3 · Bitstream",
            "ac3" to "AC-3 · Bitstream",
            "dts" to "DTS · Bitstream",
            "dts-hd" to "DTS-HD · Bitstream",
        )
        expectedBadges.forEach { (wire, label) ->
            assertEquals(
                label,
                TheaterHudHelpers.formatAtmosBadge(
                    TheaterAudioTelemetry(rendererMode = "hdmi_bitstream", bitstreamCodec = wire),
                ),
            )
        }
        assertEquals(
            "Hardware Volume (Soundbar Remote)",
            TheaterHudHelpers.formatVolumeControlLabel("hardware_fixed", 0.5, false),
        )
        assertEquals(
            "HDMI-CEC Volume",
            TheaterHudHelpers.formatVolumeControlLabel("cec", 0.5, false),
        )
        assertEquals(
            "Muted",
            TheaterHudHelpers.formatVolumeControlLabel("software", 0.5, true),
        )
    }

    @Test
    fun `TheaterSessionPhase round-trips and derives active state and fault copy`() {
        val recovering = TheaterSessionSnapshot(
            phase = TheaterSessionPhase.RECOVERING,
            recoveryAttempt = 2,
            recoveryRemainingSeconds = 9,
            canRetryRoom = true,
            serverName = "Living Room",
            telemetry = TheaterAudioTelemetry(
                pipelineHealth = "recovering",
                lastFaultStage = "ingest",
                lastFaultCode = "http_timeout",
                httpRetries = 2,
                decodeSkips = 1,
                alsaXruns = 3,
                alsaReopens = 1,
            ),
        )
        val decoded = TheaterSessionSnapshot.fromJsonString(recovering.toJsonString())
        assertEquals(TheaterSessionPhase.RECOVERING, decoded.phase)
        assertTrue(decoded.active)
        assertEquals(2, decoded.recoveryAttempt)
        assertEquals(9, decoded.recoveryRemainingSeconds)
        assertTrue(decoded.canRetryRoom)
        assertEquals("recovering", decoded.telemetry.pipelineHealth)
        assertEquals("http_timeout", decoded.telemetry.lastFaultCode)
        assertEquals(2, decoded.telemetry.httpRetries)
        assertEquals(1, decoded.telemetry.alsaReopens)

        val prompt = TheaterSessionSnapshot(phase = TheaterSessionPhase.RECOVERY_PROMPT, canRetryRoom = true)
        val decodedPrompt = TheaterSessionSnapshot.fromJsonString(prompt.toJsonString())
        assertEquals(TheaterSessionPhase.RECOVERY_PROMPT, decodedPrompt.phase)
        assertEquals(false, decodedPrompt.active)

        val faultMsg = TheaterHudHelpers.formatFaultMessage(
            stage = "ingest",
            code = "http_timeout",
            roomName = "Living Room",
            deviceLabel = "Tablet",
        )
        assertTrue(faultMsg.contains("Living Room"))
        assertEquals("Retry Now", TheaterHudHelpers.retryButtonLabel(TheaterSessionPhase.RECOVERING, "Living Room"))
        assertEquals("Retry Living Room", TheaterHudHelpers.retryButtonLabel(TheaterSessionPhase.RECOVERY_PROMPT, "Living Room"))
        assertEquals("Switch to Tablet Audio", TheaterHudHelpers.switchToLocalAudioLabel("Tablet"))
    }

    @Test
    fun `Phase 2 sync delay snapshot fields and client events round-trip cleanly`() {
        val snap = TheaterSessionSnapshot(
            active = true,
            phase = TheaterSessionPhase.PLAYING,
            clientDisplayOffsetMs = 35,
            perCodecDelaysSupported = true,
            liveAutoSyncSupported = true,
            telemetry = TheaterAudioTelemetry(
                effectiveHwDelayUs = 145_000L,
                hwDelaySource = "learned",
                delayKey = "local-hdmi-0:bitstream:truehd",
                actualPrerollUs = 80_000L,
                maxAirFlightUs = 8_000L,
                totalLeadUs = 283_000L,
            ),
        )
        val decoded = TheaterSessionSnapshot.fromJsonString(snap.toJsonString())
        assertEquals(snap, decoded)

        val events = listOf(
            TheaterClientEvent.AdjustTheaterSyncDelay(delayUs = 165_000L, persist = true, source = "manual", confidence = 0.92),
            TheaterClientEvent.ResetTheaterSyncDelays(key = "local-hdmi-0:bitstream:truehd"),
            TheaterClientEvent.ResetTheaterSyncDelays(key = null),
            TheaterClientEvent.SetClientDisplayOffset(offsetMs = -40),
        )
        events.forEach { ev ->
            assertEquals(ev, TheaterClientEvent.fromJsonString(ev.toJsonString()))
        }
    }

    @Test
    fun `Phase 3 Auto-Sync IPC messages enforce 128 KiB cap and round-trip events`() {
        val handled = mutableListOf<Message>()
        val clientMessenger = Messenger(
            Handler(Looper.getMainLooper()) { msg ->
                handled += Message.obtain(msg)
                true
            },
        )
        val proxy = ProxyVideoMaster()
        proxy.attachClient(clientMessenger)

        proxy.sendAutoSyncPrepared(
            AutoSyncPreparedReply(
                syncAttemptId = "sync-ipc-1",
                thetaUs = 123_456L,
                clockUncertaintyUs = 1_500L,
                barrierSeq = 5L,
                armedAtBoottimeUs = 9_000_000L,
            ),
        )
        proxy.sendAutoSyncReference(
            AutoSyncReferenceReply(
                syncAttemptId = "sync-ipc-1",
                pcm8kLeI16Bytes = ByteArray(1_024) { 7 },
                refStartAvrUs = 10_000_000L,
                sampleRateHz = 8_000,
                barrierSeq = 5L,
                driftEditEpoch = 2L,
                appliedHwDelayUs = 145_000L,
                airFlightUs = 8_000L,
                outputMode = "hdmi_bitstream",
                codecFamily = "truehd",
            ),
        )
        // Oversized > 128 KiB reference must be converted to explicit payload_too_large error (never crash Binder)
        proxy.sendAutoSyncReference(
            AutoSyncReferenceReply(
                syncAttemptId = "sync-ipc-big",
                pcm8kLeI16Bytes = ByteArray(SplitAvBridgeIpcMessage.MAX_AUTO_SYNC_REFERENCE_IPC_BYTES + 1),
            ),
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(3, handled.size)
        assertEquals(SplitAvBridgeIpcMessage.MSG_AUTO_SYNC_PREPARED, handled[0].what)
        assertEquals(123_456L, handled[0].data.getLong(SplitAvBridgeIpcMessage.KEY_THETA_US))
        assertEquals(SplitAvBridgeIpcMessage.MSG_AUTO_SYNC_REFERENCE, handled[1].what)
        assertEquals(1_024, handled[1].data.getByteArray(SplitAvBridgeIpcMessage.KEY_REF_PCM_BYTES)?.size)
        assertEquals(SplitAvBridgeIpcMessage.MSG_AUTO_SYNC_REFERENCE, handled[2].what)
        assertEquals("payload_too_large", handled[2].data.getString(SplitAvBridgeIpcMessage.KEY_ERROR_CODE))

        val phase3Events = listOf(
            TheaterClientEvent.AutoSyncStartRequested("sync-1", 15_000),
            TheaterClientEvent.AutoSyncReferenceRequested("sync-1", 10_000_000L, 14_500_000L, 3L),
            TheaterClientEvent.AutoSyncStatusUpdate(TheaterAutoSyncStatus(TheaterAutoSyncState.CAPTURING, "Listening…", false)),
            TheaterClientEvent.UndoAutoSyncRequested,
        )
        phase3Events.forEach { ev ->
            assertEquals(ev, TheaterClientEvent.fromJsonString(ev.toJsonString()))
        }
    }
}
