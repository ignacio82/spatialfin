package dev.jdtech.jellyfin.plugins.runtime

import dev.jdtech.jellyfin.plugins.contract.PluginAuthConfig
import dev.jdtech.jellyfin.plugins.contract.PluginCaptchaConfig
import dev.jdtech.jellyfin.plugins.contract.PluginConfig
import dev.jdtech.jellyfin.plugins.contract.PluginErrorCode
import dev.jdtech.jellyfin.plugins.contract.PluginRuntimeException
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginSignatureVerifierTest {

    private fun generateRsaKeyPair(bits: Int) =
        KeyPairGenerator.getInstance("RSA").apply { initialize(bits) }.generateKeyPair()

    private fun sign(algorithm: String, privateKey: java.security.PrivateKey, data: ByteArray): String {
        val sig = Signature.getInstance(algorithm)
        sig.initSign(privateKey)
        sig.update(data)
        return Base64.getEncoder().encodeToString(sig.sign())
    }

    @Test
    fun `valid 2048-bit RSA SHA512 and SHA256 signatures verify cleanly`() {
        val kp = generateRsaKeyPair(2048)
        val script = "source.getHome = function() { return new ContentPager([], false); };".toByteArray()
        val pubPem = "-----BEGIN PUBLIC KEY-----\n${Base64.getEncoder().encodeToString(kp.public.encoded)}\n-----END PUBLIC KEY-----"

        for (alg in listOf("SHA512withRSA", "SHA256withRSA")) {
            val cfg = PluginConfig(
                id = "signed-plugin",
                scriptPublicKey = pubPem,
                scriptSignature = sign(alg, kp.private, script),
                allowUrls = listOf("api.example.com"),
            )
            val outcome = PluginSignatureVerifier.verify(cfg, script)
            assertTrue(outcome.signatureVerified)
            assertNotNull(outcome.publicKeySha256)
            assertFalse(outcome.isWildcardAllowUrls)
        }
    }

    @Test
    fun `tampered script and weak 1024-bit key fail with SIGNATURE_INVALID`() {
        val kp2048 = generateRsaKeyPair(2048)
        val script = "const x = 1;".toByteArray()
        val pubB64 = Base64.getEncoder().encodeToString(kp2048.public.encoded)
        val cfg = PluginConfig(
            id = "tampered",
            scriptPublicKey = pubB64,
            scriptSignature = sign("SHA512withRSA", kp2048.private, script),
        )
        var tamperedErr: PluginErrorCode? = null
        try {
            PluginSignatureVerifier.verify(cfg, "const x = 2;".toByteArray())
        } catch (e: PluginRuntimeException) {
            tamperedErr = e.code
        }
        assertEquals(PluginErrorCode.SIGNATURE_INVALID, tamperedErr)

        val kp1024 = generateRsaKeyPair(1024)
        val weakCfg = PluginConfig(
            id = "weak",
            scriptPublicKey = Base64.getEncoder().encodeToString(kp1024.public.encoded),
            scriptSignature = sign("SHA512withRSA", kp1024.private, script),
        )
        var weakErr: PluginErrorCode? = null
        try {
            PluginSignatureVerifier.verify(weakCfg, script)
        } catch (e: PluginRuntimeException) {
            weakErr = e.code
        }
        assertEquals(PluginErrorCode.SIGNATURE_INVALID, weakErr)
    }

    @Test
    fun `securityManifestSha256 changes whenever security-sensitive fields change`() {
        val base = PluginConfig(
            id = "p1",
            allowUrls = listOf("example.com"),
            allowEval = false,
            packages = listOf("Http"),
            sourceUrl = "https://plugins.example.com/p1/manifest.json",
            authentication = PluginAuthConfig(loginUrl = "https://example.com/login"),
            captcha = PluginCaptchaConfig(url = "https://example.com/captcha"),
        )
        val dBase = PluginSignatureVerifier.computeSecurityManifestSha256(base)
        assertNotEquals(dBase, PluginSignatureVerifier.computeSecurityManifestSha256(base.copy(allowUrls = listOf("example.com", "evil.com"))))
        assertNotEquals(dBase, PluginSignatureVerifier.computeSecurityManifestSha256(base.copy(allowEval = true)))
        assertNotEquals(dBase, PluginSignatureVerifier.computeSecurityManifestSha256(base.copy(packages = listOf("Http", "Browser"))))
        assertNotEquals(dBase, PluginSignatureVerifier.computeSecurityManifestSha256(base.copy(sourceUrl = "https://other.example.net/p1/manifest.json")))
        assertNotEquals(dBase, PluginSignatureVerifier.computeSecurityManifestSha256(base.copy(captcha = PluginCaptchaConfig(url = "https://evil.com/captcha"))))
        assertTrue(PluginSignatureVerifier.isWildcardAllowUrls(listOf("everywhere")))
        assertTrue(PluginSignatureVerifier.isWildcardAllowUrls(listOf("*")))
    }
}
