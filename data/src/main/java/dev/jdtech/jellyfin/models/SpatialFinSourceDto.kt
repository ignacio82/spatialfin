package dev.jdtech.jellyfin.models

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import java.util.UUID

@Entity(
    tableName = "sources",
    indices = [Index(value = ["storageVolumeId"])],
)
data class SpatialFinSourceDto(
    @PrimaryKey val id: String,
    val itemId: UUID,
    val name: String,
    val type: SpatialFinSourceType,
    val path: String,
    val downloadId: Long? = null,
    val storageVolumeId: String? = null,
)

fun SpatialFinSource.toSpatialFinSourceDto(
    itemId: UUID,
    path: String,
    type: SpatialFinSourceType = SpatialFinSourceType.LOCAL,
    storageVolumeId: String? = null,
): SpatialFinSourceDto {
    return SpatialFinSourceDto(
        id = id,
        itemId = itemId,
        name = name,
        type = type,
        path = path,
        storageVolumeId = storageVolumeId,
    )
}
