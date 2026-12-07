package dev.jdtech.jellyfin.downloads

import android.content.Context
import androidx.room.Room
import dev.jdtech.jellyfin.database.ServerDatabase
import dev.jdtech.jellyfin.models.SpatialFinMovieDto
import dev.jdtech.jellyfin.models.SpatialFinSourceDto
import dev.jdtech.jellyfin.models.SpatialFinSourceType
import dev.jdtech.jellyfin.usb.UsbVolumeUri
import java.util.UUID
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class DownloadStorageManagerUsbTest {

    private lateinit var context: Context
    private lateinit var db: ServerDatabase

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, ServerDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `reconcileCurrentServerDownloads preserves disconnected USB movies and mount reconciliation sweeps unreferenced drive objects`() =
        runTest {
            val dao = db.getServerDatabaseDao()
            val serverId = "srv-1"
            val userId = UUID.randomUUID()
            val volumeId = UUID.randomUUID()
            val keptMovieId = UUID.randomUUID()
            val keptObjectId = UUID.randomUUID()
            val orphanedDriveObjectId = UUID.randomUUID()
            val staleRoomMovieId = UUID.randomUUID()
            val missingOnDriveObjectId = UUID.randomUUID()

            dao.insertMovie(
                SpatialFinMovieDto(
                    id = keptMovieId,
                    serverId = serverId,
                    name = "Kept USB Movie",
                    originalTitle = null,
                    overview = "",
                    runtimeTicks = 1_000L,
                    premiereDate = null,
                    communityRating = null,
                    officialRating = null,
                    status = "Ended",
                    productionYear = 2025,
                    endDate = null,
                    chapters = null,
                ),
            )
            dao.insertSource(
                SpatialFinSourceDto(
                    id = "src-kept",
                    itemId = keptMovieId,
                    name = "4K HDR",
                    type = SpatialFinSourceType.USB,
                    path = UsbVolumeUri.build(volumeId, keptObjectId),
                    storageVolumeId = volumeId.toString(),
                ),
            )

            dao.insertMovie(
                SpatialFinMovieDto(
                    id = staleRoomMovieId,
                    serverId = serverId,
                    name = "Missing On Drive Movie",
                    originalTitle = null,
                    overview = "",
                    runtimeTicks = 1_000L,
                    premiereDate = null,
                    communityRating = null,
                    officialRating = null,
                    status = "Ended",
                    productionYear = 2025,
                    endDate = null,
                    chapters = null,
                ),
            )
            dao.insertSource(
                SpatialFinSourceDto(
                    id = "src-stale",
                    itemId = staleRoomMovieId,
                    name = "1080p",
                    type = SpatialFinSourceType.USB,
                    path = UsbVolumeUri.build(volumeId, missingOnDriveObjectId),
                    storageVolumeId = volumeId.toString(),
                ),
            )

            val deletedFromDrive = mutableListOf<UUID>()
            var mounted = false
            val usbObjects = linkedSetOf(keptObjectId, orphanedDriveObjectId)
            val delegate = object : UsbStorageDelegate {
                override fun isVolumeMounted(volumeId: UUID): Boolean = mounted
                override suspend fun listMountedObjectIds(volumeId: UUID): Set<UUID>? =
                    if (mounted) usbObjects.toSet() else null
                override suspend fun deleteObjects(volumeId: UUID, objectIds: Collection<UUID>): Int {
                    deletedFromDrive.addAll(objectIds)
                    usbObjects.removeAll(objectIds.toSet())
                    return objectIds.size
                }
            }

            val manager = DownloadStorageManager(
                context = context,
                database = dao,
                isMainProcess = true,
                usbStorageDelegate = delegate,
            )

            // While USB drive is disconnected, standard reconciliation MUST keep both USB Room rows intact
            manager.reconcileCurrentServerDownloads(serverId, userId)
            assertNotNull(dao.getMovieOrNull(keptMovieId))
            assertNotNull(dao.getMovieOrNull(staleRoomMovieId))

            // Once mounted, Room-authoritative sweep deletes orphanedDriveObjectId on USB and prunes staleRoomMovieId in Room
            mounted = true
            manager.reconcileMountedUsbVolume(volumeId, serverId, userId)

            assertEquals(listOf(orphanedDriveObjectId), deletedFromDrive)
            assertNotNull(dao.getMovieOrNull(keptMovieId))
            assertNull(dao.getMovieOrNull(staleRoomMovieId))
        }
}
