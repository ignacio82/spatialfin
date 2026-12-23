package dev.jdtech.jellyfin.plugins.runtime

import dev.jdtech.jellyfin.plugins.contract.PluginConfig
import dev.jdtech.jellyfin.plugins.contract.PluginErrorCode
import dev.jdtech.jellyfin.plugins.contract.PluginRuntimeException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Clean-room JCA RSA signature verification (>= 2048-bit), public-key SPKI SHA-256 pinning,
 * and canonical security-sensitive manifest digest calculation.
 *
 * Uses Android standard JCA only (no direct BouncyCastle dependency).
 */
object PluginSignatureVerifier {
    private const val MIN_RSA_KEY_BITS = 2048

    data class VerificationOutcome(
        val signatureVerified: Boolean,
        val publicKeySha256: String?,
        val securityManifestSha256: String,
        val isWildcardAllowUrls: Boolean,
    )

    fun verify(config: PluginConfig, scriptBytes: ByteArray): VerificationOutcome {
        val rawPub = config.scriptPublicKey?.trim()?.takeIf { it.isNotEmpty() }
        val rawSig = config.scriptSignature?.trim()?.takeIf { it.isNotEmpty() }
        val securityDigest = computeSecurityManifestSha256(config)
        val wildcard = isWildcardAllowUrls(config.allowUrls)

        if (rawPub == null && rawSig == null) {
            return VerificationOutcome(
                signatureVerified = false,
                publicKeySha256 = null,
                securityManifestSha256 = securityDigest,
                isWildcardAllowUrls = wildcard,
            )
        }
        if (rawPub == null || rawSig == null) {
            throw PluginRuntimeException(
                code = PluginErrorCode.SIGNATURE_INVALID,
                message = "Manifest declares only one of scriptPublicKey or scriptSignature",
                pluginId = config.id,
            )
        }

        val keyBytes = decodeBase64Key(rawPub, config.id)
        val publicKey = try {
            KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(keyBytes)) as? RSAPublicKey
                ?: throw PluginRuntimeException(
                    code = PluginErrorCode.SIGNATURE_INVALID,
                    message = "scriptPublicKey is not an RSA public key",
                    pluginId = config.id,
                )
        } catch (e: PluginRuntimeException) {
            throw e
        } catch (e: Exception) {
            throw PluginRuntimeException(
                code = PluginErrorCode.SIGNATURE_INVALID,
                message = "Invalid RSA scriptPublicKey: ${e.message}",
                pluginId = config.id,
                cause = e,
            )
        }

        val bitLength = publicKey.modulus.bitLength()
        if (bitLength < MIN_RSA_KEY_BITS) {
            throw PluginRuntimeException(
                code = PluginErrorCode.SIGNATURE_INVALID,
                message = "RSA scriptPublicKey is too weak ($bitLength bits; minimum $MIN_RSA_KEY_BITS)",
                pluginId = config.id,
            )
        }

        val sigBytes = decodeBase64Signature(rawSig, config.id)
        val valid = verifyRsaSignature(publicKey, scriptBytes, sigBytes, "SHA512withRSA") ||
            verifyRsaSignature(publicKey, scriptBytes, sigBytes, "SHA256withRSA")

        if (!valid) {
            throw PluginRuntimeException(
                code = PluginErrorCode.SIGNATURE_INVALID,
                message = "RSA scriptSignature verification failed for plugin ${config.id ?: "unknown"}",
                pluginId = config.id,
            )
        }

        return VerificationOutcome(
            signatureVerified = true,
            publicKeySha256 = sha256Hex(publicKey.encoded),
            securityManifestSha256 = securityDigest,
            isWildcardAllowUrls = wildcard,
        )
    }

    /**
     * Computes a canonical SHA-256 over all security-sensitive manifest fields:
     * `allowUrls`, `allowEval`, `authentication.*`, `captcha.*`, `packages`, and `sourceUrl` origin.
     */
    fun computeSecurityManifestSha256(config: PluginConfig): String {
        val canonical = buildString {
            append("allowUrls=")
            append(config.allowUrls.map { it.trim().lowercase() }.sorted().joinToString(","))
            append("\nallowEval=").append(config.allowEval)
            append("\npackages=")
            append(config.packages.map { it.trim() }.sorted().joinToString(","))
            append("\npackagesOptional=")
            append(config.packagesOptional.map { it.trim() }.sorted().joinToString(","))
            append("\nsourceUrlOrigin=").append(extractOrigin(config.sourceUrl))
            append("\nauth=")
            val auth = config.authentication
            if (auth != null) {
                append(auth.loginUrl.trim()).append("|")
                append(auth.completionUrl?.trim().orEmpty()).append("|")
                append(auth.userAgent?.trim().orEmpty()).append("|")
                append(auth.cookiesExclHttpOnly).append("|")
                append(auth.cookiesToFind.sorted().joinToString(",")).append("|")
                append(auth.headersToFind.sorted().joinToString(",")).append("|")
                append(auth.allowedDomains.map { it.trim().lowercase() }.sorted().joinToString(",")).append("|")
                append(
                    auth.domainHeadersToFind.entries
                        .sortedBy { it.key.lowercase() }
                        .joinToString(";") { (k, v) -> "${k.lowercase()}:${v.sorted().joinToString(",")}" },
                )
            }
            append("\ncaptcha=")
            val cap = config.captcha
            if (cap != null) {
                append(cap.url.trim()).append("|")
                append(cap.completionUrl?.trim().orEmpty()).append("|")
                append(cap.userAgent?.trim().orEmpty()).append("|")
                append(cap.cookiesExclHttpOnly).append("|")
                append(cap.cookiesToFind.sorted().joinToString(",")).append("|")
                append(cap.headersToFind.sorted().joinToString(",")).append("|")
                append(
                    cap.domainHeadersToFind.entries
                        .sortedBy { it.key.lowercase() }
                        .joinToString(";") { (k, v) -> "${k.lowercase()}:${v.sorted().joinToString(",")}" },
                )
            }
        }
        return sha256Hex(canonical.toByteArray(Charsets.UTF_8))
    }

    fun isWildcardAllowUrls(allowUrls: List<String>): Boolean =
        allowUrls.any { entry ->
            val norm = entry.trim().lowercase()
            norm == "*" || norm == "everywhere"
        }

    fun extractOrigin(rawUrl: String?): String {
        val parsed = rawUrl?.trim()?.toHttpUrlOrNull() ?: return ""
        return "${parsed.scheme.lowercase()}://${parsed.host.lowercase()}:${parsed.port}"
    }

    private fun verifyRsaSignature(
        publicKey: RSAPublicKey,
        payload: ByteArray,
        signatureBytes: ByteArray,
        algorithm: String,
    ): Boolean =
        runCatching {
            val sig = Signature.getInstance(algorithm)
            sig.initVerify(publicKey)
            sig.update(payload)
            sig.verify(signatureBytes)
        }.getOrDefault(false)

    private fun decodeBase64Key(rawPemOrBase64: String, pluginId: String?): ByteArray {
        val stripped = rawPemOrBase64
            .replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("-----END PUBLIC KEY-----", "")
            .replace("-----BEGIN RSA PUBLIC KEY-----", "")
            .replace("-----END RSA PUBLIC KEY-----", "")
            .replace(Regex("\\s+"), "")
        return try {
            Base64.getDecoder().decode(stripped)
        } catch (e: IllegalArgumentException) {
            throw PluginRuntimeException(
                code = PluginErrorCode.SIGNATURE_INVALID,
                message = "Malformed Base64 scriptPublicKey",
                pluginId = pluginId,
                cause = e,
            )
        }
    }

    private fun decodeBase64Signature(rawSig: String, pluginId: String?): ByteArray {
        val cleaned = rawSig.replace(Regex("\\s+"), "")
        return try {
            Base64.getDecoder().decode(cleaned)
        } catch (e: IllegalArgumentException) {
            throw PluginRuntimeException(
                code = PluginErrorCode.SIGNATURE_INVALID,
                message = "Malformed Base64 scriptSignature",
                pluginId = pluginId,
                cause = e,
            )
        }
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
}
