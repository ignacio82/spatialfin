package dev.spatialfin.localsync.engine

import dev.spatialfin.localsync.protocol.HostedItemManifest
import dev.spatialfin.localsync.protocol.LocalSyncFormFactor
import dev.spatialfin.localsync.protocol.LocalSyncSessionState
import dev.spatialfin.localsync.protocol.PauseReason
import dev.spatialfin.localsync.protocol.RejectCode
import dev.spatialfin.localsync.protocol.SyncWsMessage
import dev.spatialfin.localsync.protocol.TransportAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalSyncEngineTest {

    private fun sampleItem(seq: Int = 1) = HostedItemManifest(
        itemSeq = seq,
        mediaRevision = seq.toLong(),
        opaqueId = "opaque_$seq",
        title = "Episode $seq",
        durationMs = 2_400_000L,
        byteLength = 1_500_000_000L,
        mimeType = "video/x-matroska",
    )

    private fun newEngine(): LocalSyncEngine = LocalSyncEngine(
        sessionId = "sid_1",
        hostPeerId = "host_1",
        hostDeviceName = "Pixel Host",
        hostFormFactor = LocalSyncFormFactor.BEAM,
    )

    @Test
    fun `barrier waits for both Host STATE_READY and all connected Guests READY before START_AT`() {
        val engine = newEngine()
        engine.registerGuest("g1", "Fold Guest", LocalSyncFormFactor.BEAM)
        val publishEffects = engine.publishItem(sampleItem(), startPositionMs = 5_000L, autoStart = true, nowHostMonoMs = 1_000L)
        assertEquals(LocalSyncSessionState.PREPARING_BARRIER, engine.state)
        val prepare = publishEffects.filterIsInstance<LocalSyncEngine.EngineEffect.HostPlayerPrepare>().single()

        // Guest ready alone does not release barrier until Host is also STATE_READY
        val afterGuest = engine.onGuestReady(
            SyncWsMessage.Ready(
                sessionId = "sid_1",
                peerId = "g1",
                stateEpoch = engine.stateEpoch,
                commandId = "c1",
                barrierSeq = prepare.barrierSeq,
                codecSupported = true,
            ),
            nowHostMonoMs = 1_100L,
        )
        assertTrue(afterGuest.isEmpty())
        assertEquals(LocalSyncSessionState.PREPARING_BARRIER, engine.state)

        // Host ready releases START_AT (+350 ms lead)
        val afterHost = engine.onHostPlayerReady(prepare.barrierSeq, nowHostMonoMs = 1_200L)
        assertEquals(LocalSyncSessionState.SCHEDULED_START, engine.state)
        val startAt = afterHost.filterIsInstance<LocalSyncEngine.EngineEffect.HostPlayerStartAt>().single()
        assertEquals(1_550L, startAt.startHostMonoMs)
        assertEquals(5_000L, startAt.targetPosMs)

        engine.onScheduledStartFired(prepare.barrierSeq)
        assertEquals(LocalSyncSessionState.PLAYING, engine.state)
    }

    @Test
    fun `TRANSPORT_REQ PLAY with stale stateEpoch is rejected with STALE_EPOCH`() {
        val engine = newEngine()
        engine.registerGuest("g1", "Fold Guest", LocalSyncFormFactor.BEAM)
        engine.publishItem(sampleItem(), 0L, autoStart = false, nowHostMonoMs = 1_000L)
        val staleEpoch = engine.stateEpoch - 1L

        val effects = engine.onTransportRequest(
            SyncWsMessage.TransportRequest(
                sessionId = "sid_1",
                peerId = "g1",
                stateEpoch = staleEpoch,
                commandId = "play_stale",
                action = TransportAction.PLAY,
                posMs = 0L,
            ),
            currentHostPosMs = 0L,
            nowHostMonoMs = 1_500L,
        )
        val reject = effects
            .filterIsInstance<LocalSyncEngine.EngineEffect.SendToPeer>()
            .map { it.message }
            .filterIsInstance<SyncWsMessage.CommandRejected>()
            .single()
        assertEquals(RejectCode.STALE_EPOCH, reject.code)
        assertEquals(LocalSyncSessionState.PAUSED_USER, engine.state)
    }

    @Test
    fun `COASTING_RECONNECT keeps playback running while buffered then pauses after 10s and prompts at 15s`() {
        val engine = newEngine()
        engine.registerGuest("g1", "Fold Guest", LocalSyncFormFactor.BEAM)
        engine.markGuestClockCalibrated("g1", rttMs = 6L)
        val pub = engine.publishItem(sampleItem(), 0L, autoStart = true, nowHostMonoMs = 1_000L)
        val bSeq = pub.filterIsInstance<LocalSyncEngine.EngineEffect.HostPlayerPrepare>().single().barrierSeq
        engine.onGuestReady(SyncWsMessage.Ready(sessionId = "sid_1", peerId = "g1", stateEpoch = engine.stateEpoch, commandId = "r1", barrierSeq = bSeq), 1_100L)
        engine.onHostPlayerReady(bSeq, 1_100L)
        engine.onScheduledStartFired(bSeq)

        // Guest reports 25 s RAM buffer
        engine.onGuestBufferingState(
            SyncWsMessage.BufferingState(
                sessionId = "sid_1",
                peerId = "g1",
                stateEpoch = engine.stateEpoch,
                commandId = "buf1",
                buffering = false,
                bufferedDurationMs = 25_000L,
            ),
            currentHostPosMs = 10_000L,
            nowHostMonoMs = 2_000L,
        )

        // Socket drops at t=3_000 -> coasts without pausing!
        val dropEffects = engine.onGuestSocketDisconnected("g1", nowHostMonoMs = 3_000L)
        assertEquals(LocalSyncSessionState.COASTING_RECONNECT, engine.state)
        assertTrue(dropEffects.none { it is LocalSyncEngine.EngineEffect.HostPlayerPause })

        // At t=13_100 (> 10 s coast cap) -> transitions to paused RECONNECTING
        val capEffects = engine.onTick(nowHostMonoMs = 13_100L)
        assertEquals(LocalSyncSessionState.RECONNECTING, engine.state)
        assertTrue(capEffects.any { it is LocalSyncEngine.EngineEffect.HostPlayerPause })

        // At t=18_500 (> 15 s grace) -> surfaces Continue solo prompt
        val graceEffects = engine.onTick(nowHostMonoMs = 18_500L)
        assertTrue(graceEffects.any { it is LocalSyncEngine.EngineEffect.ShowDisconnectGraceOptions })

        // Host chooses Continue solo -> drops unresponsive peer and resumes via barrier
        engine.continueWithoutUnresponsivePeers(currentHostPosMs = 20_000L, nowHostMonoMs = 19_000L)
        assertEquals(0, engine.connectedGuestCount())
        assertEquals(LocalSyncSessionState.PREPARING_BARRIER, engine.state)
    }

    @Test
    fun `hard peer cap enforces maximum 4 Guests`() {
        val engine = newEngine()
        assertTrue(engine.registerGuest("g1", "G1", LocalSyncFormFactor.BEAM))
        assertTrue(engine.registerGuest("g2", "G2", LocalSyncFormFactor.BEAM))
        assertTrue(engine.registerGuest("g3", "G3", LocalSyncFormFactor.XR))
        assertTrue(engine.registerGuest("g4", "G4", LocalSyncFormFactor.TV))
        assertFalse(engine.canAcceptNewGuest())
        assertFalse(engine.registerGuest("g5", "G5", LocalSyncFormFactor.BEAM))
    }

    @Test
    fun `late START_AT advances seek target forward and fires immediately`() {
        val (delayMs, seekPos) = LocalSyncEngine.computeGuestStartSchedule(
            targetPosMs = 10_000L,
            startHostMonoMs = 5_000L,
            playbackSpeed = 1.0f,
            guestNowMonoMs = 5_120L,
            thetaMs = 0L,
        )
        assertEquals(0L, delayMs)
        assertEquals(10_120L, seekPos)
    }

    @Test
    fun `buffering debounce ignores sub-600ms glitches and resumes sustained stall via barrier`() {
        val engine = newEngine()
        engine.registerGuest("g1", "Fold Guest", LocalSyncFormFactor.BEAM)
        val pub = engine.publishItem(sampleItem(), 0L, autoStart = true, nowHostMonoMs = 1_000L)
        val bSeq = pub.filterIsInstance<LocalSyncEngine.EngineEffect.HostPlayerPrepare>().single().barrierSeq
        engine.onGuestReady(SyncWsMessage.Ready(sessionId = "sid_1", peerId = "g1", stateEpoch = engine.stateEpoch, commandId = "r1", barrierSeq = bSeq), 1_050L)
        engine.onHostPlayerReady(bSeq, 1_050L)
        engine.onScheduledStartFired(bSeq)

        // First buffering tick starts debounce timer (does not pause yet)
        engine.onGuestBufferingState(
            SyncWsMessage.BufferingState(sessionId = "sid_1", peerId = "g1", stateEpoch = engine.stateEpoch, commandId = "b1", buffering = true, bufferedDurationMs = 500L),
            currentHostPosMs = 5_000L,
            nowHostMonoMs = 2_000L,
        )
        assertEquals(LocalSyncSessionState.PLAYING, engine.state)

        // Sustained >= 600 ms -> enters BUFFERING_WAIT and pauses Host
        val stallEffects = engine.onGuestBufferingState(
            SyncWsMessage.BufferingState(sessionId = "sid_1", peerId = "g1", stateEpoch = engine.stateEpoch, commandId = "b2", buffering = true, bufferedDurationMs = 200L),
            currentHostPosMs = 5_650L,
            nowHostMonoMs = 2_650L,
        )
        assertEquals(LocalSyncSessionState.BUFFERING_WAIT, engine.state)
        assertTrue(stallEffects.any { it is LocalSyncEngine.EngineEffect.HostPlayerPause && it.reason == PauseReason.BUFFERING })

        // Clearing buffering resumes via full PREPARE barrier
        val resumeEffects = engine.onGuestBufferingState(
            SyncWsMessage.BufferingState(sessionId = "sid_1", peerId = "g1", stateEpoch = engine.stateEpoch, commandId = "b3", buffering = false, bufferedDurationMs = 8_000L),
            currentHostPosMs = 5_650L,
            nowHostMonoMs = 3_500L,
        )
        assertEquals(LocalSyncSessionState.PREPARING_BARRIER, engine.state)
        assertTrue(resumeEffects.any { it is LocalSyncEngine.EngineEffect.HostPlayerPrepare })
    }
}
