package dev.jdtech.jellyfin.security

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

open class TlsPinMismatchException(
    val expectedSpkiSha256: String,
    val actualSpkiSha256: String?,
    message: String = "TLS SPKI pin mismatch",
) : SSLPeerUnverifiedException(message)

/**
 * Shared per-session ephemeral EC P-256 TLS identity (zero keystore writes) and SPKI pinning
 * helpers reused by both Local Watch Together (`:localsync`) and Plugin Auth Handoff (`:plugins:runtime`).
 */
class EphemeralTlsIdentity private constructor(
    val certificate: X509Certificate,
    val sslContext: SSLContext,
    val spkiSha256Base64Url: String,
) {
    val serverSocketFactory: SSLServerSocketFactory
        get() = sslContext.serverSocketFactory

    companion object {
        private const val CERT_VALIDITY_PAST_MS = 24L * 60L * 60L * 1000L
        private const val CERT_VALIDITY_FUTURE_MS = 30L * 24L * 60L * 60L * 1000L
        private val PREFERRED_TLS_PROTOCOLS = arrayOf("TLSv1.3", "TLSv1.2")

        private val bcProvider by lazy { BouncyCastleProvider() }

        fun selectEnabledTlsProtocols(supportedProtocols: Array<String>): Array<String> {
            val supportedSet = supportedProtocols.toSet()
            val selected = PREFERRED_TLS_PROTOCOLS.filter { it in supportedSet }.toTypedArray()
            return if (selected.isNotEmpty()) selected else supportedProtocols
        }

        fun generate(
            sessionId: String,
            cnPrefix: String = "spatialfin-ephemeral",
            nowEpochMs: Long = System.currentTimeMillis(),
            random: SecureRandom = SecureRandom(),
        ): EphemeralTlsIdentity {
            val keyPair = generateEcP256KeyPair(random)
            val subject = X500Name("CN=$cnPrefix-$sessionId")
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
                setKeyEntry("ephemeral", keyPair.private, password, arrayOf(cert))
            }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore, password)
            }
            val sslContext = SSLContext.getInstance("TLS").apply {
                init(kmf.keyManagers, null, random)
            }

            return EphemeralTlsIdentity(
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

        fun computeSpkiSha256Base64Url(cert: X509Certificate): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(cert.publicKey.encoded)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        }

        fun createPinnedClientTls(
            expectedSpkiSha256Base64Url: String,
            mismatchFactory: (expected: String, actual: String?, message: String) -> TlsPinMismatchException =
                { expected, actual, msg -> TlsPinMismatchException(expected, actual, msg) },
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
                            mismatchFactory(normalizedPin, null, "Server presented empty certificate chain"),
                        )
                    val actualDigest = MessageDigest.getInstance("SHA-256").digest(leaf.publicKey.encoded)
                    if (!MessageDigest.isEqual(actualDigest, expectedDigest)) {
                        val actualB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(actualDigest)
                        throw CertificateException(
                            mismatchFactory(normalizedPin, actualB64, "TLS SPKI pin mismatch"),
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

        fun generateRandomTokenHex(byteCount: Int = 16, random: SecureRandom = SecureRandom()): String {
            val bytes = ByteArray(byteCount)
            random.nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
