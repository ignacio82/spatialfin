package dev.spatialfin.localsync.hosting

import dev.jdtech.jellyfin.security.CrockfordPairingAlphabet
import dev.jdtech.jellyfin.security.EphemeralTlsIdentity
import dev.jdtech.jellyfin.security.TlsPinMismatchException
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocketFactory
import javax.net.ssl.X509TrustManager

class LocalSyncTlsPinMismatchException(
    expectedSpkiSha256: String,
    actualSpkiSha256: String?,
    message: String = "Local Watch Together TLS SPKI pin mismatch",
) : TlsPinMismatchException(expectedSpkiSha256, actualSpkiSha256, message)

/**
 * Per-session ephemeral EC P-256 TLS identity (zero keystore writes) and commit-reveal SAS / SPKI
 * pinning helpers for Local Watch Together. Delegates TLS keypair/certificate generation and
 * SPKI pinning to `:data`'s shared [EphemeralTlsIdentity].
 */
class EphemeralTlsContext private constructor(
    private val identity: EphemeralTlsIdentity,
) {
    val certificate: X509Certificate get() = identity.certificate
    val sslContext: SSLContext get() = identity.sslContext
    val spkiSha256Base64Url: String get() = identity.spkiSha256Base64Url
    val serverSocketFactory: SSLServerSocketFactory get() = identity.serverSocketFactory

    companion object {
        private const val SAS_DOMAIN_SEPARATOR = "spatialfin-sas-v1"

        fun generate(
            sessionId: String,
            nowEpochMs: Long = System.currentTimeMillis(),
            random: SecureRandom = SecureRandom(),
        ): EphemeralTlsContext = EphemeralTlsContext(
            EphemeralTlsIdentity.generate(
                sessionId = sessionId,
                cnPrefix = "spatialfin-localsync",
                nowEpochMs = nowEpochMs,
                random = random,
            ),
        )

        fun computeSpkiSha256Base64Url(cert: X509Certificate): String =
            EphemeralTlsIdentity.computeSpkiSha256Base64Url(cert)

        fun computeNonceCommitment(clientNonce: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(clientNonce.toByteArray(Charsets.UTF_8))
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        }

        fun verifyNonceCommitment(clientNonce: String, expectedCommit: String): Boolean {
            val actual = computeNonceCommitment(clientNonce)
            return MessageDigest.isEqual(
                actual.toByteArray(Charsets.UTF_8),
                expectedCommit.trim().toByteArray(Charsets.UTF_8),
            )
        }

        fun deriveCommitRevealSas(
            tlsPeerSpki: String,
            sessionId: String,
            clientNonce: String,
            serverNonce: String,
        ): String {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(SAS_DOMAIN_SEPARATOR.toByteArray(Charsets.UTF_8))
            md.update(0.toByte())
            md.update(tlsPeerSpki.trim().toByteArray(Charsets.UTF_8))
            md.update(0.toByte())
            md.update(sessionId.trim().toByteArray(Charsets.UTF_8))
            md.update(0.toByte())
            md.update(clientNonce.trim().toByteArray(Charsets.UTF_8))
            md.update(0.toByte())
            md.update(serverNonce.trim().toByteArray(Charsets.UTF_8))
            val rawCode = CrockfordPairingAlphabet.deriveCode(md.digest(), length = 6)
            return CrockfordPairingAlphabet.formatCode(rawCode)
        }

        fun createPinnedClientTls(
            expectedSpkiSha256Base64Url: String,
        ): Triple<SSLContext, X509TrustManager, HostnameVerifier> =
            EphemeralTlsIdentity.createPinnedClientTls(
                expectedSpkiSha256Base64Url = expectedSpkiSha256Base64Url,
                mismatchFactory = { expected, actual, msg ->
                    LocalSyncTlsPinMismatchException(expected, actual, msg)
                },
            )

        fun createTofuProbeClientTls(
            onPeerSpkiObserved: (String) -> Unit,
        ): Triple<SSLContext, X509TrustManager, HostnameVerifier> =
            EphemeralTlsIdentity.createTofuProbeClientTls(onPeerSpkiObserved)

        fun generateRandomTokenBase64Url(byteCount: Int = 32, random: SecureRandom = SecureRandom()): String =
            EphemeralTlsIdentity.generateRandomTokenBase64Url(byteCount, random)
    }
}
