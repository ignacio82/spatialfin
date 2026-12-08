package dev.jdtech.jellyfin.player.local.presentation

import android.app.Application
import androidx.media3.common.Player
import dev.jdtech.jellyfin.player.local.domain.PlaylistManager
import dev.jdtech.jellyfin.repository.JellyfinRepository
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.jellyfin.sdk.model.api.PlaystateCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SyncPlayCoordinatorRemoteTest {

    @Test
    fun `parseRemoteVolumeValue treats 1 as 1 percent rather than 100 percent`() {
        assertEquals(0.01f, SyncPlayCoordinator.parseRemoteVolumeValue("1")!!, 0.0001f)
        assertEquals(0.0f, SyncPlayCoordinator.parseRemoteVolumeValue("0")!!, 0.0001f)
        assertEquals(1.0f, SyncPlayCoordinator.parseRemoteVolumeValue("100")!!, 0.0001f)
        assertEquals(0.5f, SyncPlayCoordinator.parseRemoteVolumeValue("50")!!, 0.0001f)
        assertEquals(0.5f, SyncPlayCoordinator.parseRemoteVolumeValue("0.5")!!, 0.0001f)
        assertEquals(0.75f, SyncPlayCoordinator.parseRemoteVolumeValue("0.75")!!, 0.0001f)
        assertNull(SyncPlayCoordinator.parseRemoteVolumeValue("not-a-number"))
    }

    @Test
    fun `handlePlayStateMessage dispatches NEXT_TRACK and PREVIOUS_TRACK to host`() = runTest {
        val application = mockk<Application>(relaxed = true)
        val repository = mockk<JellyfinRepository>(relaxed = true)
        val playlistManager = mockk<PlaylistManager>(relaxed = true)
        val player = mockk<Player>(relaxed = true)
        val host = mockk<SyncPlayCoordinator.Host>(relaxed = true)
        io.mockk.every { host.player } returns player

        val coordinator = SyncPlayCoordinator(
            application = application,
            repository = repository,
            playlistManager = playlistManager,
            scope = backgroundScope,
            host = host,
        )

        coordinator.handlePlayStateMessage(PlaystateCommand.NEXT_TRACK, null)
        coordinator.handlePlayStateMessage(PlaystateCommand.PREVIOUS_TRACK, null)

        verify(exactly = 1) { host.skipToNextItem() }
        verify(exactly = 1) { host.skipToPreviousItem() }
    }
}
