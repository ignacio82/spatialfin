package dev.spatialfin.localsync.transport

import dev.jdtech.jellyfin.security.CrockfordPairingAlphabet
import dev.spatialfin.localsync.protocol.HotspotSecurityType
import dev.spatialfin.localsync.protocol.LocalSyncProtocol
import dev.spatialfin.localsync.protocol.LocalSyncUnderlay
import dev.spatialfin.localsync.protocol.QrPairingPayload

sealed interface QrDecodeResult {
    data class Valid(val payload: QrPairingPayload) : QrDecodeResult

    data class IncompatibleVersion(val message: String) : QrDecodeResult

    data class Invalid(val message: String) : QrDecodeResult
}

/**
 * Encodes/decodes compact [QrPairingPayload] QR strings and normalizes 6-character
 * Crockford SAS codes using `:data`'s shared 30-character [CrockfordPairingAlphabet].
 *
 * Uses a compact pipe-delimited `sfwt:` format (~60% smaller than verbose JSON, dropping QR
 * density from Version 11 down to Version 6–7 for sub-second camera scanning) while remaining
 * backwards-compatible with legacy JSON QR payloads.
 */
object PairingCodec {
    private const val COMPACT_PREFIX = "sfwt:"

    fun encodeQrPayload(payload: QrPairingPayload): String {
        val modeCode = if (payload.mode == LocalSyncUnderlay.LAN) "L" else "H"
        val base = listOf(
            "${payload.v}.${payload.minSupportedVersion}",
            modeCode,
            escapeField(payload.sid),
            escapeField(payload.ip),
            payload.port.toString(),
            escapeField(payload.spki),
            escapeField(payload.sec),
        )
        val fields = if (payload.mode == LocalSyncUnderlay.HOTSPOT) {
            base + listOf(
                escapeField(payload.ssid.orEmpty()),
                escapeField(payload.psk.orEmpty()),
                payload.secType?.name.orEmpty(),
                escapeField(payload.bssid.orEmpty()),
            )
        } else {
            base
        }
        return COMPACT_PREFIX + fields.joinToString("|")
    }

    fun decodeQrPayload(raw: String): QrDecodeResult {
        val trimmed = raw.trim()
        if (trimmed.startsWith(COMPACT_PREFIX)) {
            return decodeCompactPayload(trimmed.removePrefix(COMPACT_PREFIX))
        }
        if (trimmed.startsWith("{")) {
            val payload = runCatching {
                LocalSyncProtocol.json.decodeFromString<QrPairingPayload>(trimmed)
            }.getOrElse {
                return QrDecodeResult.Invalid("Unrecognized Watch Together QR payload")
            }
            return validatePayload(payload)
        }
        return QrDecodeResult.Invalid("Not a SpatialFin Watch Together QR code")
    }

    private fun decodeCompactPayload(body: String): QrDecodeResult {
        val parts = body.split("|")
        if (parts.size < 7) {
            return QrDecodeResult.Invalid("Incomplete Watch Together QR payload")
        }
        val versionParts = parts[0].split(".")
        val v = versionParts.getOrNull(0)?.toIntOrNull()
            ?: return QrDecodeResult.Invalid("Invalid Watch Together QR version")
        val minV = versionParts.getOrNull(1)?.toIntOrNull() ?: v
        val mode = when (parts[1]) {
            "L" -> LocalSyncUnderlay.LAN
            "H" -> LocalSyncUnderlay.HOTSPOT
            else -> return QrDecodeResult.Invalid("Invalid Watch Together QR mode")
        }
        val sid = unescapeField(parts[2])
        val ip = unescapeField(parts[3])
        val port = parts[4].toIntOrNull()
            ?: return QrDecodeResult.Invalid("Invalid Watch Together QR port")
        val spki = unescapeField(parts[5])
        val sec = unescapeField(parts[6])

        val ssid = parts.getOrNull(7)?.takeIf { it.isNotEmpty() }?.let(::unescapeField)
        val psk = parts.getOrNull(8)?.takeIf { it.isNotEmpty() }?.let(::unescapeField)
        val secType = parts.getOrNull(9)?.takeIf { it.isNotEmpty() }?.let { rawType ->
            runCatching { HotspotSecurityType.valueOf(rawType) }.getOrNull()
        }
        val bssid = parts.getOrNull(10)?.takeIf { it.isNotEmpty() }?.let(::unescapeField)

        val payload = QrPairingPayload(
            v = v,
            minSupportedVersion = minV,
            mode = mode,
            sid = sid,
            ssid = ssid,
            psk = psk,
            secType = secType,
            bssid = bssid,
            ip = ip,
            port = port,
            spki = spki,
            sec = sec,
        )
        return validatePayload(payload)
    }

    private fun validatePayload(payload: QrPairingPayload): QrDecodeResult {
        if (payload.minSupportedVersion > LocalSyncProtocol.PROTOCOL_VERSION) {
            return QrDecodeResult.IncompatibleVersion(
                "Update SpatialFin on both devices (protocol v${payload.v} required)",
            )
        }
        if (payload.sid.isBlank() || payload.ip.isBlank() || payload.port !in 1..65535 ||
            payload.spki.isBlank() || payload.sec.isBlank()
        ) {
            return QrDecodeResult.Invalid("Incomplete Watch Together QR payload")
        }
        return QrDecodeResult.Valid(payload)
    }

    private fun escapeField(value: String): String =
        value
            .replace("%", "%25")
            .replace("|", "%7C")
            .replace("\n", "%0A")
            .replace("\r", "%0D")

    private fun unescapeField(value: String): String =
        value
            .replace("%0D", "\r")
            .replace("%0A", "\n")
            .replace("%7C", "|")
            .replace("%25", "%")

    fun normalizeSasCode(raw: String?): String? =
        CrockfordPairingAlphabet.normalizeCode(raw, expectedLength = 6)

    fun formatSasCode(raw: String): String =
        CrockfordPairingAlphabet.formatCode(raw)
}
