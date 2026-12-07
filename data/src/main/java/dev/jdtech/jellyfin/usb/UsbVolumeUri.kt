package dev.jdtech.jellyfin.usb

import android.net.Uri
import java.util.UUID

/** Parsed reference to an encrypted object inside a SpatialFin USB volume. */
data class UsbObjectRef(
    val volumeId: UUID,
    val objectId: UUID,
    val isInProgress: Boolean = false,
)

/**
 * Canonical URI builder/parser for SpatialFin USB encrypted storage objects:
 * `spatialfin-usb://<volumeId>/<objectId>[.download]`
 */
object UsbVolumeUri {
    const val SCHEME = "spatialfin-usb"
    const val IN_PROGRESS_SUFFIX = ".download"

    fun build(volumeId: UUID, objectId: UUID, inProgress: Boolean = false): String {
        val suffix = if (inProgress) IN_PROGRESS_SUFFIX else ""
        return "$SCHEME://$volumeId/$objectId$suffix"
    }

    fun isUsbUri(pathOrUri: String?): Boolean =
        !pathOrUri.isNullOrBlank() && pathOrUri.startsWith("$SCHEME://", ignoreCase = true)

    fun parse(uri: Uri): UsbObjectRef? {
        if (!SCHEME.equals(uri.scheme, ignoreCase = true)) return null
        val host = uri.host ?: return null
        val rawPath = uri.path?.trimStart('/') ?: return null
        return parseComponents(host, rawPath)
    }

    fun parse(raw: String?): UsbObjectRef? {
        if (raw.isNullOrBlank() || !isUsbUri(raw)) return null
        val remainder = raw.substring("$SCHEME://".length)
        val slash = remainder.indexOf('/')
        if (slash <= 0 || slash == remainder.lastIndex) return null
        val host = remainder.substring(0, slash)
        val objPart = remainder.substring(slash + 1)
        return parseComponents(host, objPart)
    }

    fun completedUri(raw: String): String =
        if (raw.endsWith(IN_PROGRESS_SUFFIX)) raw.removeSuffix(IN_PROGRESS_SUFFIX) else raw

    private fun parseComponents(host: String, rawObjPart: String): UsbObjectRef? {
        val inProgress = rawObjPart.endsWith(IN_PROGRESS_SUFFIX)
        val cleanObj = if (inProgress) rawObjPart.removeSuffix(IN_PROGRESS_SUFFIX) else rawObjPart
        val volumeId = runCatching { UUID.fromString(host) }.getOrNull() ?: return null
        val objectId = runCatching { UUID.fromString(cleanObj) }.getOrNull() ?: return null
        return UsbObjectRef(volumeId = volumeId, objectId = objectId, isInProgress = inProgress)
    }
}
