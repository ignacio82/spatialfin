package dev.spatialfin.localsync.ipc

import dev.spatialfin.localsync.protocol.HostedItemManifest
import dev.spatialfin.localsync.protocol.LocalSyncFormFactor
import dev.spatialfin.localsync.protocol.LocalSyncRole
import dev.spatialfin.localsync.protocol.LocalSyncSessionState
import dev.spatialfin.localsync.protocol.LocalSyncUnderlay
import dev.spatialfin.localsync.protocol.PauseReason
import dev.spatialfin.localsync.service.GuestStreamCredentials
import dev.spatialfin.localsync.service.LocalSyncPlayerCommand
import dev.spatialfin.localsync.service.LocalSyncStatsSnapshot
import dev.spatialfin.localsync.service.LocalSyncUiAction
import dev.spatialfin.localsync.service.LocalSyncUiState
import dev.spatialfin.localsync.transport.DiscoveredLocalSyncHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class LocalSyncBridgeIpcTest {

    @Test
    fun `UI snapshot round-trips Host and Guest credentials symmetrically`() {
        val creds = GuestStreamCredentials(
            sessionId = "sid_123",
            peerId = "xr_guest_1",
            hostIp = "192.168.1.42",
            httpPort = 44443,
            wsPort = 44444,
            hostSpki = "spki_b64url",
            sessionToken = "secret_token",
        )
        val item = HostedItemManifest(
            itemSeq = 1,
            mediaRevision = 1L,
            opaqueId = "item_1",
            title = "Space Odyssey",
            durationMs = 8_900_000L,
            byteLength = 4_000_000_000L,
            mimeType = "video/x-matroska",
        )
        val original = LocalSyncUiState(
            active = true,
            role = LocalSyncRole.GUEST,
            underlay = LocalSyncUnderlay.LAN,
            sessionId = "sid_123",
            localPeerId = "xr_guest_1",
            state = LocalSyncSessionState.PLAYING,
            stateEpoch = 5L,
            activeItem = item,
            btNudgeMs = -50L,
            guestCredentials = creds,
        )

        val encoded = LocalSyncBridgeIpcCodec.encodeUiState(original)
        val decoded = LocalSyncBridgeIpcCodec.decodeUiState(encoded)
        assertEquals(original, decoded)
    }

    @Test
    fun `UI actions, player commands, events, stats, and LAN hosts round-trip cleanly`() {
        val actions = listOf<LocalSyncUiAction>(
            LocalSyncUiAction.StartHost(
                underlay = LocalSyncUnderlay.LAN,
                mediaUriString = "content://com.android.externalstorage/video.mkv",
                title = "Movie",
                durationMs = 6_000_000L,
                mimeType = "video/x-matroska",
                formFactor = LocalSyncFormFactor.XR,
            ),
            LocalSyncUiAction.ApprovePeer("pair_1"),
            LocalSyncUiAction.JoinLanHost("192.168.1.10", 44443, LocalSyncFormFactor.XR),
            LocalSyncUiAction.SetBtNudge(75L),
            LocalSyncUiAction.StartLanDiscovery,
            LocalSyncUiAction.RotateQr,
            LocalSyncUiAction.Leave,
        )
        for (action in actions) {
            val decoded = LocalSyncBridgeIpcCodec.decodeUiAction(LocalSyncBridgeIpcCodec.encodeUiAction(action))
            assertEquals(action, decoded)
        }

        val cmd = LocalSyncPlayerCommand.StartAt(
            barrierSeq = 7L,
            targetPosMs = 123_456L,
            delayMs = 240L,
            playbackSpeed = 1.0f,
        )
        assertEquals(cmd, LocalSyncBridgeIpcCodec.decodeCommand(LocalSyncBridgeIpcCodec.encodeCommand(cmd)))

        val event = LocalSyncPlayerEvent.Interruption(PauseReason.BT_NOISY, 54_321L)
        assertEquals(event, LocalSyncBridgeIpcCodec.decodePlayerEvent(LocalSyncBridgeIpcCodec.encodePlayerEvent(event)))

        val stats = LocalSyncStatsSnapshot(
            active = true,
            role = LocalSyncRole.HOST,
            underlay = LocalSyncUnderlay.LAN,
            endpointLabel = "192.168.1.10:44443",
            peerCount = 2,
            httpBytesTransferred = 1_048_576L,
        )
        assertEquals(stats, LocalSyncBridgeIpcCodec.decodeStats(LocalSyncBridgeIpcCodec.encodeStats(stats)))

        val hosts = listOf(
            DiscoveredLocalSyncHost("svc1", "sid1", "Pixel 11", "192.168.1.50", 45000),
        )
        val decodedHosts = LocalSyncBridgeIpcCodec.decodeLanHosts(LocalSyncBridgeIpcCodec.encodeLanHosts(hosts))
        assertNotNull(decodedHosts)
        assertEquals(hosts, decodedHosts)
    }
}
