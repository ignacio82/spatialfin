package dev.jdtech.jellyfin.plugins.ui.install

import dev.jdtech.jellyfin.plugins.contract.PluginConfig
import dev.jdtech.jellyfin.plugins.contract.PluginInstallPreview
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginInstallReviewDialogTest {

    private fun preview(
        signatureVerified: Boolean = true,
        isWildcard: Boolean = false,
        requiresReconsent: Boolean = false,
        allowEval: Boolean = false,
    ) = PluginInstallPreview(
        manifestUrl = "https://plugins.example/m.json",
        canonicalManifestOrigin = "https://plugins.example",
        config = PluginConfig(
            id = "p1",
            name = "Demo",
            allowUrls = if (isWildcard) listOf("everywhere") else listOf("api.example"),
            allowEval = allowEval,
        ),
        rawManifestJson = "{}",
        scriptBytes = ByteArray(0),
        iconBytes = null,
        signatureVerified = signatureVerified,
        publicKeySha256 = if (signatureVerified) "pin" else null,
        securityManifestSha256 = "hash",
        isWildcardAllowUrls = isWildcard,
        isUpdate = requiresReconsent,
        requiresSecurityDiffReconsent = requiresReconsent,
        existingTrust = null,
    )

    @Test
    fun `verified non-wildcard plugin confirms without extra consent checkbox`() {
        val p = preview(signatureVerified = true)
        assertFalse(PluginInstallReviewPolicy.requiresExplicitConsent(p))
        assertTrue(PluginInstallReviewPolicy.canConfirm(p, userConsented = false))
    }

    @Test
    fun `unsigned, wildcard, eval, or security-diff update requires explicit consent`() {
        for (p in listOf(
            preview(signatureVerified = false),
            preview(isWildcard = true),
            preview(requiresReconsent = true),
            preview(allowEval = true),
        )) {
            assertTrue(PluginInstallReviewPolicy.requiresExplicitConsent(p))
            assertFalse(PluginInstallReviewPolicy.canConfirm(p, userConsented = false))
            assertTrue(PluginInstallReviewPolicy.canConfirm(p, userConsented = true))
        }
    }
}
