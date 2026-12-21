package dev.jdtech.jellyfin.security

import java.math.BigInteger
import java.security.SecureRandom

/**
 * Shared 30-character unambiguous Crockford alphabet (`23456789ABCDEFGHJKMNPQRSTVWXYZ`, omitting
 * `0`/`O`, `1`/`I`/`L`, and `U`) used for human-verifiable pairing and SAS codes across `:setup`
 * and `:localsync`.
 *
 * A 6-character code carries `30^6 = 729,000,000` (`~29.44` bits) of entropy.
 */
object CrockfordPairingAlphabet {
    const val ALPHABET: String = "23456789ABCDEFGHJKMNPQRSTVWXYZ"
    const val DEFAULT_CODE_LENGTH: Int = 6
    private val RADIX = BigInteger.valueOf(ALPHABET.length.toLong())

    fun generateCode(
        length: Int = DEFAULT_CODE_LENGTH,
        random: SecureRandom = SecureRandom(),
    ): String {
        require(length > 0) { "length must be positive" }
        val chars = CharArray(length)
        for (i in 0 until length) {
            chars[i] = ALPHABET[random.nextInt(ALPHABET.length)]
        }
        return String(chars)
    }

    /**
     * Deterministically maps a cryptographic digest (e.g., 32-byte SHA-256) to an unbiased
     * [length]-character Crockford code using full-width modular base-30 conversion.
     */
    fun deriveCode(digestBytes: ByteArray, length: Int = DEFAULT_CODE_LENGTH): String {
        require(digestBytes.isNotEmpty()) { "digestBytes must not be empty" }
        require(length > 0) { "length must be positive" }
        var acc = BigInteger(1, digestBytes)
        val chars = CharArray(length)
        for (i in length - 1 downTo 0) {
            val qr = acc.divideAndRemainder(RADIX)
            chars[i] = ALPHABET[qr[1].toInt()]
            acc = qr[0]
        }
        return String(chars)
    }

    fun formatCode(raw: String): String =
        if (raw.length == 6) {
            "${raw.substring(0, 3)}-${raw.substring(3, 6)}"
        } else {
            raw
        }

    fun normalizeCode(raw: String?, expectedLength: Int = DEFAULT_CODE_LENGTH): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned =
            buildString(raw.length) {
                for (ch in raw) {
                    if (ch == '-' || ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n') continue
                    append(ch.uppercaseChar())
                }
            }
        if (cleaned.length != expectedLength) return null
        for (ch in cleaned) {
            if (ch !in ALPHABET) return null
        }
        return cleaned
    }
}
