package dev.jdtech.jellyfin.player.core

import android.media.AudioDeviceInfo
import dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase
import dev.jdtech.jellyfin.player.core.splitav.TheaterSessionSnapshot
import dev.jdtech.jellyfin.player.core.sync.AudioRouteSyncProfileCoordinator
import dev.jdtech.jellyfin.player.core.sync.AudioSubtitleSyncController
import dev.jdtech.jellyfin.player.core.sync.LocalAudioRouteClass
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AudioRouteSyncProfileTest {

    @Test
    fun `resetForNewItem preserves audio offset only when retainAudioOffsetAcrossItems is enabled`() {
        val sync = AudioSubtitleSyncController()
        sync.setSubtitleOffsetMs(450L)
        sync.setAudioOffsetMs(-180L)

        // Default (XR / TV): resetForNewItem behaves identically to reset()
        sync.resetForNewItem()
        assertEquals(0L, sync.currentSubtitleOffsetMs())
        assertEquals(0L, sync.currentAudioOffsetMs())

        // Beam with route profile attached: retains audio offset, clears subtitle offset
        sync.retainAudioOffsetAcrossItems = true
        sync.setSubtitleOffsetMs(300L)
        sync.setAudioOffsetMs(-220L)
        sync.resetForNewItem()
        assertEquals(0L, sync.currentSubtitleOffsetMs())
        assertEquals(-220L, sync.currentAudioOffsetMs())

        // Bounds remain +-5,000 ms
        assertEquals(-5_000L, sync.setAudioOffsetMs(-9_000L))
        assertEquals(5_000L, sync.setAudioOffsetMs(9_000L))
    }

    @Test
    fun `classifyOutputDeviceTypes prioritizes USB over Bluetooth over Wired over Speaker`() {
        assertEquals(
            LocalAudioRouteClass.USB_AUDIO,
            AudioRouteSyncProfileCoordinator.classifyOutputDeviceTypes(
                listOf(
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    AudioDeviceInfo.TYPE_USB_HEADSET,
                ),
            ),
        )
        assertEquals(
            LocalAudioRouteClass.BLUETOOTH,
            AudioRouteSyncProfileCoordinator.classifyOutputDeviceTypes(
                listOf(
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_BLE_HEADSET,
                ),
            ),
        )
        assertEquals(
            LocalAudioRouteClass.WIRED_HEADSET,
            AudioRouteSyncProfileCoordinator.classifyOutputDeviceTypes(
                listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_WIRED_HEADSET),
            ),
        )
        assertEquals(
            LocalAudioRouteClass.SPEAKER,
            AudioRouteSyncProfileCoordinator.classifyOutputDeviceTypes(
                listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER),
            ),
        )
    }

    @Test
    fun `JSON codec round-trips cleanly and recovers from corrupt input`() {
        val raw = AudioRouteSyncProfileCoordinator.encodeProfilesJson(
            mapOf(
                LocalAudioRouteClass.USB_AUDIO to 0L,
                LocalAudioRouteClass.BLUETOOTH to -180L,
            ),
        )
        val decoded = AudioRouteSyncProfileCoordinator.decodeProfilesJson(raw)
        assertEquals(0L, decoded[LocalAudioRouteClass.USB_AUDIO])
        assertEquals(-180L, decoded[LocalAudioRouteClass.BLUETOOTH])

        assertTrue(AudioRouteSyncProfileCoordinator.decodeProfilesJson("{not valid json").isEmpty())
        assertTrue(AudioRouteSyncProfileCoordinator.decodeProfilesJson("""{"v":99,"routes":{}}""").isEmpty())
    }

    @Test
    fun `coordinator switches route offsets, suspends during Split-AV, and resumes on FOLDED_BACK_LOCAL`() =
        runTest(UnconfinedTestDispatcher()) {
            var activeRoute = LocalAudioRouteClass.BLUETOOTH
            var persistedJson: String? = AudioRouteSyncProfileCoordinator.encodeProfilesJson(
                mapOf(
                    LocalAudioRouteClass.BLUETOOTH to -180L,
                    LocalAudioRouteClass.USB_AUDIO to 0L,
                ),
            )
            val splitAvFlow = MutableStateFlow<TheaterSessionSnapshot?>(null)
            val sync = AudioSubtitleSyncController()
            val coordinator = AudioRouteSyncProfileCoordinator(
                audioManager = null,
                splitAvSnapshotFlow = splitAvFlow,
                routeResolver = { activeRoute },
            )

            coordinator.attach(
                scope = backgroundScope,
                syncController = sync,
                loadJson = { persistedJson },
                saveJson = { persistedJson = it },
            )
            assertTrue(sync.retainAudioOffsetAcrossItems)
            assertEquals(-180L, sync.currentAudioOffsetMs())
            assertFalse(coordinator.activeRouteState.value.isSplitAvOwner)

            // Switch to USB-Audio -> loads 0 ms
            activeRoute = LocalAudioRouteClass.USB_AUDIO
            coordinator.onRouteChanged()
            assertEquals(0L, sync.currentAudioOffsetMs())

            // Edit USB-Audio offset -> persists without overwriting Bluetooth
            sync.setAudioOffsetMs(40L)
            val afterUsbEdit = AudioRouteSyncProfileCoordinator.decodeProfilesJson(persistedJson)
            assertEquals(40L, afterUsbEdit[LocalAudioRouteClass.USB_AUDIO])
            assertEquals(-180L, afterUsbEdit[LocalAudioRouteClass.BLUETOOTH])

            // Enter Split-A/V PLAYING -> suspends local route writes
            splitAvFlow.value = TheaterSessionSnapshot(active = true, phase = TheaterSessionPhase.PLAYING)
            assertTrue(coordinator.activeRouteState.value.isSplitAvOwner)
            val jsonBeforeSplitAv = persistedJson
            sync.setAudioOffsetMs(500L)
            assertEquals(jsonBeforeSplitAv, persistedJson)

            // Fold back to local audio -> resumes local route sync immediately
            activeRoute = LocalAudioRouteClass.BLUETOOTH
            splitAvFlow.value = TheaterSessionSnapshot(active = false, phase = TheaterSessionPhase.FOLDED_BACK_LOCAL)
            assertFalse(coordinator.activeRouteState.value.isSplitAvOwner)
            assertEquals(-180L, sync.currentAudioOffsetMs())

            coordinator.detach()
            assertFalse(sync.retainAudioOffsetAcrossItems)
        }
}
