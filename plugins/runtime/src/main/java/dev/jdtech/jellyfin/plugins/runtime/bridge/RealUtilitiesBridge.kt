package dev.jdtech.jellyfin.plugins.runtime.bridge

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import timber.log.Timber

/**
 * Clean-room JCA crypto/encoding and redacted logging bridge for `:plugins:runtime`.
 * Uses Android standard JCA only (no direct BouncyCastle dependency).
 */
class RealUtilitiesBridge(
    private val pluginId: String,
    private val logSink: (String) -> Unit = { line -> Timber.d("Plugin[%s]: %s", pluginId, line) },
) {
    private val secureRandom = SecureRandom()

    fun uuid(): String = UUID.randomUUID().toString()

    fun randomBytes(length: Int): IntArray {
        val bounded = length.coerceIn(0, MAX_RANDOM_BYTES)
        val raw = ByteArray(bounded).also { secureRandom.nextBytes(it) }
        return IntArray(bounded) { raw[it].toInt() and 0xFF }
    }

    fun toBase64(bytes: IntArray): String {
        val raw = ByteArray(bytes.size) { (bytes[it] and 0xFF).toByte() }
        return Base64.getEncoder().encodeToString(raw)
    }

    fun fromBase64(encoded: String): IntArray {
        val cleaned = encoded.replace(Regex("\\s+"), "")
        val decoded = Base64.getDecoder().decode(cleaned)
        return IntArray(decoded.size) { decoded[it].toInt() and 0xFF }
    }

    fun btoa(binaryString: String): String {
        val bytes = ByteArray(binaryString.length) { (binaryString[it].code and 0xFF).toByte() }
        return Base64.getEncoder().encodeToString(bytes)
    }

    fun atob(base64String: String): String {
        val cleaned = base64String.replace(Regex("\\s+"), "")
        val decoded = Base64.getDecoder().decode(cleaned)
        return String(decoded, Charsets.ISO_8859_1)
    }

    fun stringToBytes(str: String): IntArray {
        val raw = str.toByteArray(Charsets.UTF_8)
        return IntArray(raw.size) { raw[it].toInt() and 0xFF }
    }

    fun bytesToString(bytes: IntArray): String {
        val raw = ByteArray(bytes.size) { (bytes[it] and 0xFF).toByte() }
        return String(raw, Charsets.UTF_8)
    }

    fun md5String(input: String): String = digestHex("MD5", input)

    fun sha1(input: String): String = digestHex("SHA-1", input)

    fun sha256(input: String): String = digestHex("SHA-256", input)

    fun hmacSha256(key: String, data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    fun log(rawMessage: String) {
        logSink(redactLogLine(rawMessage))
    }

    private fun digestHex(algorithm: String, input: String): String =
        MessageDigest.getInstance(algorithm)
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    companion object {
        const val MAX_LOG_CHARS = 512
        const val MAX_RANDOM_BYTES = 65_536

        private val QUERY_REGEX = Regex("""\?[^\s"'<>]+""")
        private val SECRET_HEADER_REGEX = Regex("""(?i)(authorization|cookie|set-cookie|x-api-key)\s*[:=]\s*[^\s,;]+""")
        private val BEARER_REGEX = Regex("""(?i)bearer\s+[A-Za-z0-9._~+/=-]+""")

        fun redactLogLine(raw: String): String {
            var s = raw.replace('\r', ' ').replace('\n', ' ')
            s = QUERY_REGEX.replace(s, "?<redacted>")
            s = BEARER_REGEX.replace(s, "Bearer <redacted>")
            s = SECRET_HEADER_REGEX.replace(s) { m -> "${m.groupValues[1]}:<redacted>" }
            return if (s.length > MAX_LOG_CHARS) s.substring(0, MAX_LOG_CHARS) + "…" else s
        }
    }
}
