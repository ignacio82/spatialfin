package dev.spatialfin.localsync.hosting

import dev.jdtech.jellyfin.security.CrockfordPairingAlphabet
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.Date
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLServerSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder

class LocalSyncTlsPinMismatchException(
    val expectedSpkiSha256: String,
    val actualSpkiSha256: String?,
    message: String = "Local Watch Together TLS SPKI pin mismatch",
) : SSLPeerUnverifiedException(message)

/**
 * Per-session ephemeral EC P-256 TLS identity (zero keystore writes) and commit-reveal SAS / SPKI
 * pinning helpers for Local Watch Together.
 */
class EphemeralTlsContext private constructor(
    val certificate: X509Certificate,
    val sslContext: SSLContext,
    val spkiSha256Base64Url: String,
) {
    val serverSocketFactory: SSLServerSocketFactory
        get() = sslContext.serverSocketFactory

    companion object {
        private const val SAS_DOMAIN_SEPARATOR = "spatialfin-sas-v1"
        private const val CERT_VALIDITY_PAST_MS = 24L * 60L * 60L * 1000L
        private const val CERT_VALIDITY_FUTURE_MS = 30L * 24L * 60L * 60L * 1000L

        private val bcProvider by lazy { BouncyCastleProvider() }

        /**
         * Generates a fresh in-memory EC P-256 keypair and self-signed X.509v3 certificate via
         * `bcprov-jdk18on` + `bcpkix-jdk18on` without touching AndroidKeyStore or disk.
         */
        fun generate(
            sessionId: String,
            nowEpochMs: Long = System.currentTimeMillis(),
            random: SecureRandom = SecureRandom(),
        ): EphemeralTlsContext {
            val keyPair = generateEcP256KeyPair(random)
            val subject = X500Name("CN=spatialfin-localsync-$sessionId")
            val serial = BigInteger(128, random).abs().max(BigInteger.ONE)
            val notBefore = Date(nowEpochMs - CERT_VALIDITY_PAST_MS)
            val notAfter = Date(nowEpochMs + CERT_VALIDITY_FUTURE_MS)

            val certBuilder = JcaX509v3CertificateBuilder(
                subject,
                serial,
                notBefore,
                notAfter,
                subject,
                keyPair.public,
            )
            val signer = JcaContentSignerBuilder("SHA256withECDSA")
                .setProvider(bcProvider)
                .build(keyPair.private)
            val holder = certBuilder.build(signer)
            val cert = JcaX509CertificateConverter()
                .setProvider(bcProvider)
                .getCertificate(holder)

            val password = CharArray(0)
            val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, password)
                setKeyEntry("localsync", keyPair.private, password, arrayOf(cert))
            }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore, password)
            }
            val sslContext = SSLContext.getInstance("TLS").apply {
                init(kmf.keyManagers, null, random)
            }

            return EphemeralTlsContext(
                certificate = cert,
                sslContext = sslContext,
                spkiSha256Base64Url = computeSpkiSha256Base64Url(cert),
            )
        }

        private fun generateEcP256KeyPair(random: SecureRandom): KeyPair {
            val kpg = KeyPairGenerator.getInstance("EC")
            kpg.initialize(ECGenParameterSpec("secp256r1"), random)
            return kpg.generateKeyPair()
        }

        /** Computes `URL_SAFE_NO_PAD` base64url SHA-256 of [cert]'s ASN.1 DER SubjectPublicKeyInfo. */
        fun computeSpkiSha256Base64Url(cert: X509Certificate): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(cert.publicKey.encoded)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        }

        /** Computes SHA-256 commitment `base64url(SHA-256(clientNonce))` for LAN commit-reveal pairing. */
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

        /**
         * Derives the canonical 6-character Crockford SAS (`XXX-XXX`, `30^6 ≈ 29.4 bits`) bound
         * to the observed TLS leaf SPKI, `sessionId`, and both nonces.
         */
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

        /**
         * Builds an SPKI-pinned [SSLContext], [X509TrustManager], and [HostnameVerifier] that
         * verifies exact constant-time equality against [expectedSpkiSha256Base64Url] and
         * deliberately skips wall-clock `notBefore`/`notAfter` validity checks so offline clock
         * skew between travel devices never breaks pinned sessions.
         */
        fun createPinnedClientTls(
            expectedSpkiSha256Base64Url: String,
        ): Triple<SSLContext, X509TrustManager, HostnameVerifier> {
            val normalizedPin = expectedSpkiSha256Base64Url.trim()
            val expectedDigest = Base64.getUrlDecoder().decode(normalizedPin)
            require(expectedDigest.size == 32) { "SPKI SHA-256 pin must decode to 32 bytes" }

            val trustManager = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    throw CertificateException("Client certificates are not supported")
                }

                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    val leaf = chain?.firstOrNull()
                        ?: throw CertificateException(
                            LocalSyncTlsPinMismatchException(
                                expectedSpkiSha256 = normalizedPin,
                                actualSpkiSha256 = null,
                                message = "Server presented empty certificate chain",
                            ),
                        )
                    // Intentionally skip leaf.checkValidity() for offline clock-skew resilience.
                    val actualDigest = MessageDigest.getInstance("SHA-256").digest(leaf.publicKey.encoded)
                    if (!MessageDigest.isEqual(actualDigest, expectedDigest)) {
                        val actualB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(actualDigest)
                        throw CertificateException(
                            LocalSyncTlsPinMismatchException(
                                expectedSpkiSha256 = normalizedPin,
                                actualSpkiSha256 = actualB64,
                            ),
                        )
                    }
                }

                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }

            val sslContext = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
            }
            val hostnameVerifier = HostnameVerifier { _, session ->
                val leaf = runCatching { session.peerCertificates.firstOrNull() as? X509Certificate }
                    .getOrNull() ?: return@HostnameVerifier false
                val actualDigest = MessageDigest.getInstance("SHA-256").digest(leaf.publicKey.encoded)
                MessageDigest.isEqual(actualDigest, expectedDigest)
            }
            return Triple(sslContext, trustManager, hostnameVerifier)
        }

        /**
         * Builds a TOFU capture [SSLContext], [X509TrustManager], and [HostnameVerifier] strictly
         * for the unauthenticated commit-reveal LAN handshake (`/v1/pair/start` + `/confirm`).
         * Records the observed leaf SPKI into [onPeerSpkiObserved]; never sends bearer tokens.
         */
        fun createTofuProbeClientTls(
            onPeerSpkiObserved: (String) -> Unit,
        ): Triple<SSLContext, X509TrustManager, HostnameVerifier> {
            val trustManager = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    throw CertificateException("Client certificates are not supported")
                }

                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    val leaf = chain?.firstOrNull()
                        ?: throw CertificateException("Server presented empty certificate chain")
                    onPeerSpkiObserved(computeSpkiSha256Base64Url(leaf))
                }

                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val sslContext = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
            }
            val hostnameVerifier = HostnameVerifier { _, session ->
                val leaf = runCatching { session.peerCertificates.firstOrNull() as? X509Certificate }
                    .getOrNull() ?: return@HostnameVerifier false
                onPeerSpkiObserved(computeSpkiSha256Base64Url(leaf))
                true
            }
            return Triple(sslContext, trustManager, hostnameVerifier)
        }

        fun generateRandomTokenBase64Url(byteCount: Int = 32, random: SecureRandom = SecureRandom()): String {
            val bytes = ByteArray(byteCount)
            random.nextBytes(bytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }
    }
}
