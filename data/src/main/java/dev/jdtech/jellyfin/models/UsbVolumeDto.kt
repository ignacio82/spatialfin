package dev.jdtech.jellyfin.models

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Persisted metadata for a SpatialFin post-quantum encrypted USB-C drive (`SFUSBPQ1`)
 * initialized on this device and scoped to the owning Jellyfin `(serverId, userId)` session.
 */
@Entity(tableName = "usb_volumes")
data class UsbVolumeDto(
    @PrimaryKey val volumeId: String,
    val serverId: String,
    val userId: String,
    val label: String,
    val usbVendorId: Int,
    val usbProductId: Int,
    val usbSerialHash: String?,
    val capacityBytes: Long,
    val usableCapacityBytes: Long,
    @ColumnInfo(defaultValue = "0") val lastMetadataSeq: Long = 0L,
    val lastMountedAt: Long,
    val createdAt: Long,
    @ColumnInfo(defaultValue = "0") val isDefaultTarget: Boolean = false,
)
