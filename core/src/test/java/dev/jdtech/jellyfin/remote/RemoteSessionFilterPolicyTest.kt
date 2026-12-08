package dev.jdtech.jellyfin.remote

import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.PlayerStateInfo
import org.jellyfin.sdk.model.api.SessionInfoDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteSessionFilterPolicyTest {

    private val ownUser = UUID.fromString("11111111-1111-1111-1111-111111111111")
    private val otherUser = UUID.fromString("22222222-2222-2222-2222-222222222222")

    private fun session(
        id: String? = "sess-1",
        userId: UUID? = ownUser,
        deviceId: String? = "remote-device",
        deviceName: String? = "Living Room TV",
        client: String? = "SpatialFin TV",
        supportsRemoteControl: Boolean = true,
        hasNowPlaying: Boolean = true,
        itemName: String = "Interstellar",
        isPaused: Boolean = false,
    ): SessionInfoDto {
        val nowPlaying = if (hasNowPlaying) {
            mockk<BaseItemDto>(relaxed = true) {
                every { name } returns itemName
            }
        } else {
            null
        }
        val playState = mockk<PlayerStateInfo>(relaxed = true) {
            every { this@mockk.isPaused } returns isPaused
        }
        return mockk(relaxed = true) {
            every { this@mockk.id } returns id
            every { this@mockk.userId } returns (userId ?: UUID(0L, 0L))
            every { this@mockk.deviceId } returns deviceId
            every { this@mockk.deviceName } returns deviceName
            every { this@mockk.client } returns client
            every { this@mockk.supportsRemoteControl } returns supportsRemoteControl
            every { this@mockk.nowPlayingItem } returns nowPlaying
            every { this@mockk.playState } returns playState
        }
    }

    @Test
    fun `default policy filters to own user SpatialFin non-Watch remote sessions`() {
        val ownPlaying = session(id = "own-tv", userId = ownUser, deviceId = "tv-1", deviceName = "TV")
        val otherPlaying = session(id = "other-xr", userId = otherUser, deviceId = "xr-2", deviceName = "Other XR")
        val watchSession = session(id = "watch", userId = ownUser, deviceId = "w-1", client = "SpatialFin Watch")
        val webSession = session(id = "web", userId = ownUser, deviceId = "web-1", client = "Jellyfin Web")
        val selfSession = session(id = "self", userId = ownUser, deviceId = "my-phone", deviceName = "My Phone")
        val idleSession = session(id = "idle", userId = ownUser, deviceId = "tv-2", hasNowPlaying = false)
        val noRemote = session(id = "no-rc", userId = ownUser, deviceId = "tv-3", supportsRemoteControl = false)
        val nullUser = session(id = "null-u", userId = null, deviceId = "tv-4")
        val blankId = session(id = " ", userId = ownUser, deviceId = "tv-5")

        val result = RemoteSessionFilterPolicy.filterAndSort(
            sessions = listOf(
                ownPlaying,
                otherPlaying,
                watchSession,
                webSession,
                selfSession,
                idleSession,
                noRemote,
                nullUser,
                blankId,
            ),
            activeUserId = ownUser,
            ownDeviceId = "my-phone",
            allowOtherUsers = false,
            serverPolicyAllowsOtherUsers = true,
        )

        assertEquals(listOf("own-tv"), result.sessions.map { it.id })
        assertEquals(1, result.dropCounts.otherUserFiltered)
        assertEquals(2, result.dropCounts.nonSpatialFinOrWatch)
        assertEquals(1, result.dropCounts.ownDeviceOrMissingDeviceId)
        assertEquals(1, result.dropCounts.noNowPlaying)
        assertEquals(1, result.dropCounts.unsupportedRemote)
        assertEquals(1, result.dropCounts.missingUserId)
        assertEquals(1, result.dropCounts.blankId)
    }

    @Test
    fun `cross user sessions require BOTH user preference AND server policy`() {
        val other = session(id = "other-1", userId = otherUser, deviceId = "xr-2")

        val prefOffPolicyOn = RemoteSessionFilterPolicy.filterAndSort(
            sessions = listOf(other),
            activeUserId = ownUser,
            ownDeviceId = "my-phone",
            allowOtherUsers = false,
            serverPolicyAllowsOtherUsers = true,
        )
        assertTrue(prefOffPolicyOn.sessions.isEmpty())

        val prefOnPolicyOff = RemoteSessionFilterPolicy.filterAndSort(
            sessions = listOf(other),
            activeUserId = ownUser,
            ownDeviceId = "my-phone",
            allowOtherUsers = true,
            serverPolicyAllowsOtherUsers = false,
        )
        assertTrue(prefOnPolicyOff.sessions.isEmpty())

        val bothOn = RemoteSessionFilterPolicy.filterAndSort(
            sessions = listOf(other),
            activeUserId = ownUser,
            ownDeviceId = "my-phone",
            allowOtherUsers = true,
            serverPolicyAllowsOtherUsers = true,
        )
        assertEquals(listOf("other-1"), bothOn.sessions.map { it.id })
    }

    @Test
    fun `fails closed when activeUserId or ownDeviceId is missing`() {
        val own = session(id = "own-1", userId = ownUser, deviceId = "tv-1")

        assertTrue(
            RemoteSessionFilterPolicy.filterAndSort(
                sessions = listOf(own),
                activeUserId = null,
                ownDeviceId = "my-phone",
                allowOtherUsers = true,
                serverPolicyAllowsOtherUsers = true,
            ).sessions.isEmpty(),
        )
        assertTrue(
            RemoteSessionFilterPolicy.filterAndSort(
                sessions = listOf(own),
                activeUserId = ownUser,
                ownDeviceId = " ",
                allowOtherUsers = true,
                serverPolicyAllowsOtherUsers = true,
            ).sessions.isEmpty(),
        )
    }

    @Test
    fun `sorts own user before other user and playing before paused`() {
        val otherPlaying = session(id = "other-play", userId = otherUser, deviceId = "a", deviceName = "A", isPaused = false)
        val ownPaused = session(id = "own-pause", userId = ownUser, deviceId = "b", deviceName = "B", isPaused = true)
        val ownPlayingZ = session(id = "own-play-z", userId = ownUser, deviceId = "c", deviceName = "Zeta", isPaused = false)
        val ownPlayingA = session(id = "own-play-a", userId = ownUser, deviceId = "d", deviceName = "Alpha", isPaused = false)

        val result = RemoteSessionFilterPolicy.filterAndSort(
            sessions = listOf(otherPlaying, ownPaused, ownPlayingZ, ownPlayingA),
            activeUserId = ownUser,
            ownDeviceId = "my-phone",
            allowOtherUsers = true,
            serverPolicyAllowsOtherUsers = true,
        )

        assertEquals(
            listOf("own-play-a", "own-play-z", "own-pause", "other-play"),
            result.sessions.map { it.id },
        )
    }

    @Test
    fun `resolveSelectedSession never auto selects another users session`() {
        val other = session(id = "other-1", userId = otherUser, deviceId = "xr-2")
        val own = session(id = "own-1", userId = ownUser, deviceId = "tv-1")

        // No previous selection + only other user available -> stays unbound (null)
        assertNull(
            RemoteSessionFilterPolicy.resolveSelectedSession(
                filtered = listOf(other),
                previouslySelectedId = null,
                activeUserId = ownUser,
            ),
        )

        // Explicit selection of another user is honored while present
        assertEquals(
            "other-1",
            RemoteSessionFilterPolicy.resolveSelectedSession(
                filtered = listOf(own, other),
                previouslySelectedId = "other-1",
                activeUserId = ownUser,
            )?.id,
        )

        // Missing selection falls back to own user only
        assertEquals(
            "own-1",
            RemoteSessionFilterPolicy.resolveSelectedSession(
                filtered = listOf(other, own),
                previouslySelectedId = "gone",
                activeUserId = ownUser,
            )?.id,
        )
    }

    @Test
    fun `cycleNextSession advances and wraps across multiple active devices`() {
        val xr = session(id = "xr-1", deviceName = "Galaxy XR")
        val tablet = session(id = "tab-1", deviceName = "Pixel Tablet")
        val tv = session(id = "tv-1", deviceName = "Living Room TV")
        val sessions = listOf(xr, tablet, tv)

        assertNull(RemoteSessionFilterPolicy.cycleNextSession(emptyList(), null))
        assertEquals("xr-1", RemoteSessionFilterPolicy.cycleNextSession(listOf(xr), "xr-1")?.id)
        assertEquals("xr-1", RemoteSessionFilterPolicy.cycleNextSession(sessions, null)?.id)
        assertEquals("tab-1", RemoteSessionFilterPolicy.cycleNextSession(sessions, "xr-1")?.id)
        assertEquals("tv-1", RemoteSessionFilterPolicy.cycleNextSession(sessions, "tab-1")?.id)
        assertEquals("xr-1", RemoteSessionFilterPolicy.cycleNextSession(sessions, "tv-1")?.id)
    }
}
