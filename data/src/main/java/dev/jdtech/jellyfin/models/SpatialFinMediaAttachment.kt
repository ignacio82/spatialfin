package dev.jdtech.jellyfin.models

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import org.jellyfin.sdk.model.api.MediaAttachment

@Parcelize
data class SpatialFinMediaAttachment(
    val index: Int,
    val fileName: String,
    val mimeType: String,
    val codec: String,
) : Parcelable

fun MediaAttachment.toSpatialFinMediaAttachment(): SpatialFinMediaAttachment {
    return SpatialFinMediaAttachment(
        index = index,
        fileName = fileName.orEmpty(),
        mimeType = mimeType.orEmpty(),
        codec = codec.orEmpty(),
    )
}
