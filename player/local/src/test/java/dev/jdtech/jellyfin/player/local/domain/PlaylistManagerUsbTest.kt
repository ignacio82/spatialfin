package dev.jdtech.jellyfin.player.local.domain

import dev.jdtech.jellyfin.models.SpatialFinSource
import dev.jdtech.jellyfin.models.SpatialFinSourceType
import dev.jdtech.jellyfin.usb.UsbVolumeUri
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaylistManagerUsbTest {

    private fun makeSource(
        id: String,
        type: SpatialFinSourceType,
        path: String,
        storageVolumeId: String? = null,
    ) = SpatialFinSource(
        id = id,
        name = id,
        type = type,
        path = path,
        size = 1024L,
        mediaStreams = emptyList(),
        storageVolumeId = storageVolumeId,
    )

    @Test
    fun filterPlayableMediaSources_keepsMountedCompletedUsbAndDropsUnmountedOrInProgress() {
        val mountedVol = UUID.randomUUID()
        val unmountedVol = UUID.randomUUID()
        val obj1 = UUID.randomUUID()
        val obj2 = UUID.randomUUID()
        val obj3 = UUID.randomUUID()

        val usbMountedDone = makeSource(
            id = "usb-ok",
            type = SpatialFinSourceType.USB,
            path = UsbVolumeUri.build(mountedVol, obj1, inProgress = false),
            storageVolumeId = mountedVol.toString(),
        )
        val usbMountedInProgress = makeSource(
            id = "usb-wip",
            type = SpatialFinSourceType.USB,
            path = UsbVolumeUri.build(mountedVol, obj2, inProgress = true),
            storageVolumeId = mountedVol.toString(),
        )
        val usbUnmounted = makeSource(
            id = "usb-offline",
            type = SpatialFinSourceType.USB,
            path = UsbVolumeUri.build(unmountedVol, obj3, inProgress = false),
            storageVolumeId = unmountedVol.toString(),
        )
        val remoteSource = makeSource(
            id = "remote",
            type = SpatialFinSourceType.REMOTE,
            path = "https://jellyfin.example/Videos/1/stream",
        )

        val playable = PlaylistManager.filterPlayableMediaSources(
            sources = listOf(usbMountedDone, usbMountedInProgress, usbUnmounted, remoteSource),
            isReadableFile = { true },
            isUsbVolumeMounted = { it == mountedVol },
        )

        assertEquals(listOf("usb-ok", "remote"), playable.map { it.id })
    }
}
