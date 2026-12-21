package dev.spatialfin.localsync.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchTogetherRoutingPolicyTest {

    @Test
    fun `isLocallyHostableUri identifies local, downloaded, SAF, and USB URIs`() {
        assertTrue(WatchTogetherRoutingPolicy.isLocallyHostableUri("file:///storage/emulated/0/movie.mkv"))
        assertTrue(WatchTogetherRoutingPolicy.isLocallyHostableUri("/data/user/0/dev.spatialfin/files/ep1.mkv.enc"))
        assertTrue(WatchTogetherRoutingPolicy.isLocallyHostableUri("content://media/external/video/media/42"))
        assertTrue(WatchTogetherRoutingPolicy.isLocallyHostableUri("spatialfin-usb://vol1/movies/clip.mp4"))

        assertFalse(WatchTogetherRoutingPolicy.isLocallyHostableUri("https://jellyfin.example/Videos/123/stream"))
        assertFalse(WatchTogetherRoutingPolicy.isLocallyHostableUri("http://192.168.1.50:8096/Videos/123/stream"))
        assertFalse(WatchTogetherRoutingPolicy.isLocallyHostableUri(null))
        assertFalse(WatchTogetherRoutingPolicy.isLocallyHostableUri(""))
    }

    @Test
    fun `downloaded Jellyfin movie while online offers both Host from This Device and Jellyfin SyncPlay`() {
        val options = WatchTogetherRoutingPolicy.evaluateHostOptions(
            mediaUriString = "file:///downloads/movie.mkv.enc",
            isJellyfinItem = true,
            isServerOnline = true,
            hasLanIpv4 = true,
            supportsHotspot = true,
        )
        assertTrue(options.hasBothOptions)
        assertEquals(WatchTogetherHostPlan.Start(WatchTogetherHostEngine.LOCAL_LAN), options.hostDevicePlan)
        assertEquals(WatchTogetherHostPlan.Start(WatchTogetherHostEngine.JELLYFIN_SYNCPLAY), options.jellyfinSyncPlayPlan)

        // AUTO lets the user choose when both are available; explicit choices auto-start directly.
        assertNull(WatchTogetherRoutingPolicy.resolveAutoStartEngine(options, WatchTogetherPreferredMode.AUTO))
        assertEquals(
            WatchTogetherHostEngine.LOCAL_LAN,
            WatchTogetherRoutingPolicy.resolveAutoStartEngine(options, WatchTogetherPreferredMode.HOST_DEVICE),
        )
        assertEquals(
            WatchTogetherHostEngine.JELLYFIN_SYNCPLAY,
            WatchTogetherRoutingPolicy.resolveAutoStartEngine(options, WatchTogetherPreferredMode.JELLYFIN_SYNCPLAY),
        )
    }

    @Test
    fun `downloaded video offline on phone auto-starts LOCAL_HOTSPOT and disables SyncPlay`() {
        val options = WatchTogetherRoutingPolicy.evaluateHostOptions(
            mediaUriString = "file:///downloads/movie.mkv.enc",
            isJellyfinItem = true,
            isServerOnline = false,
            hasLanIpv4 = false,
            supportsHotspot = true,
        )
        assertTrue(options.canHostFromDevice)
        assertFalse(options.canUseJellyfinSyncPlay)
        assertEquals(
            WatchTogetherHostEngine.LOCAL_HOTSPOT,
            WatchTogetherRoutingPolicy.resolveAutoStartEngine(options, WatchTogetherPreferredMode.AUTO),
        )
    }

    @Test
    fun `downloaded video offline on XR or TV reports Wi-Fi unavailable`() {
        val plan = WatchTogetherRoutingPolicy.decideHostPlan(
            mediaUriString = "file:///downloads/movie.mkv",
            isJellyfinItem = true,
            isServerOnline = false,
            hasLanIpv4 = false,
            supportsHotspot = false,
        )
        assertTrue(plan is WatchTogetherHostPlan.Unavailable)
    }

    @Test
    fun `remote Jellyfin stream while online auto-starts JELLYFIN_SYNCPLAY and explains download for host device`() {
        val options = WatchTogetherRoutingPolicy.evaluateHostOptions(
            mediaUriString = "https://jellyfin.local/Videos/abc/stream",
            isJellyfinItem = true,
            isServerOnline = true,
            hasLanIpv4 = true,
            supportsHotspot = true,
        )
        assertFalse(options.canHostFromDevice)
        assertTrue(options.canUseJellyfinSyncPlay)
        assertEquals(
            WatchTogetherHostEngine.JELLYFIN_SYNCPLAY,
            WatchTogetherRoutingPolicy.resolveAutoStartEngine(options, WatchTogetherPreferredMode.AUTO),
        )
        assertTrue(
            WatchTogetherRoutingPolicy.describeHostDeviceOption(options.hostDevicePlan)
                .contains("Download", ignoreCase = true),
        )
    }

    @Test
    fun `remote Jellyfin stream while offline explains download requirement`() {
        val plan = WatchTogetherRoutingPolicy.decideHostPlan(
            mediaUriString = "https://jellyfin.local/Videos/abc/stream",
            isJellyfinItem = true,
            isServerOnline = false,
            hasLanIpv4 = false,
            supportsHotspot = true,
        )
        assertTrue(plan is WatchTogetherHostPlan.Unavailable)
        assertTrue((plan as WatchTogetherHostPlan.Unavailable).reason.contains("Download", ignoreCase = true))
    }
}
