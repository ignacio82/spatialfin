package dev.jdtech.jellyfin.plugins.runtime

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.jdtech.jellyfin.plugins.contract.CapturedAuthBundle
import dev.jdtech.jellyfin.plugins.contract.CapturedCookie
import dev.jdtech.jellyfin.plugins.contract.PluginConfig
import dev.jdtech.jellyfin.security.ContentKeyManager
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.security.ProviderException
import javax.crypto.AEADBadTagException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PluginAuthVaultTest {
    private lateinit var context: Context
    private lateinit var keyManager: ContentKeyManager
    private lateinit var appPreferences: AppPreferences
    private lateinit var vault: PluginAuthVault
    private val testDek = ByteArray(32) { (it + 1).toByte() }
    private var locked = false

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "universal_plugins").deleteRecursively()
        keyManager = mockk(relaxed = true)
        appPreferences = mockk(relaxed = true)
        every { appPreferences.isMainProcess } returns true
        every { keyManager.hasStoredDek() } returns true
        every { keyManager.getDekOrNull() } answers { if (locked) null else testDek.copyOf() }
        every { keyManager.getOrCreateDek() } answers {
            if (locked) throw IllegalStateException("Locked") else testDek.copyOf()
        }
        vault = PluginAuthVault(context, keyManager, appPreferences)
    }

    @Test
    fun `encrypts auth and state with per-file salt so directory move across userScope succeeds`() {
        val bundle = CapturedAuthBundle(
            cookies = listOf(CapturedCookie("sid", "secret123", "example.com", "/", true)),
            headers = mapOf("X-Token" to "tok"),
            userAgent = "SpatialFinTest/1.0",
        )
        vault.saveAuth("default", "p1", bundle)
        vault.saveState("default", "p1", """{"visitor":"v42"}""")
        vault.onAppLocked() // drop memory cache

        // Move files directly from default/ to user-uuid-1/ without re-encryption
        val oldDir = File(context.filesDir, "universal_plugins/default/p1")
        val newDir = File(context.filesDir, "universal_plugins/user-uuid-1/p1")
        newDir.parentFile?.mkdirs()
        assertTrue(oldDir.renameTo(newDir))

        val loadedAuth = vault.loadAuth("user-uuid-1", "p1")
        assertNotNull(loadedAuth)
        assertEquals("secret123", loadedAuth?.cookies?.first()?.value)
        assertEquals("""{"visitor":"v42"}""", vault.loadState("user-uuid-1", "p1"))
    }

    @Test
    fun `AAD prevents cross-plugin or cross-fileKind ciphertext substitution`() {
        val envelope = vault.encryptEnvelope(testDek, "plugin-a", PluginAuthVault.FILE_KIND_AUTH, "secret".toByteArray())
        var failed = false
        try {
            vault.decryptEnvelope(testDek, "plugin-b", PluginAuthVault.FILE_KIND_AUTH, envelope)
        } catch (_: AEADBadTagException) {
            failed = true
        }
        assertTrue("Cross-plugin substitution must fail AEAD tag verification", failed)
    }

    @Test
    fun `legacy settings cookie migration defers when locked and commits cleanly once unlocked`() {
        val dir = File(context.filesDir, "universal_plugins/default/legacy")
        dir.mkdirs()
        val settingsFile = File(dir, "settings.json")
        settingsFile.writeText("""{"instanceUrl":"https://tube.example.org","authCookies":"session=abc; theme=dark","userLoggedIn":"true"}""")
        val cfg = PluginConfig(id = "legacy", allowUrls = listOf("tube.example.org"))

        locked = true
        assertFalse(vault.migrateLegacySettingsCookiesIfUnlocked("default", "legacy", cfg, "tube.example.org", settingsFile))
        assertTrue(settingsFile.readText().contains("session=abc"))

        locked = false
        assertTrue(vault.migrateLegacySettingsCookiesIfUnlocked("default", "legacy", cfg, "tube.example.org", settingsFile))
        val cleaned = settingsFile.readText()
        assertFalse(cleaned.contains("session=abc"))
        assertFalse(cleaned.contains("userLoggedIn"))
        assertTrue(cleaned.contains("instanceUrl"))

        val auth = vault.loadAuth("default", "legacy")
        assertEquals(2, auth?.cookies?.size)
        assertEquals("tube.example.org", auth?.cookies?.first()?.domain)
    }

    @Test
    fun `broken TV keystore falls back to volatile state for unauthenticated plugins`() {
        every { keyManager.getOrCreateDek() } throws ProviderException("Broken TV Keystore HAL")
        vault.saveState("default", "tv-plugin", """{"cursor":9}""")
        assertEquals("""{"cursor":9}""", vault.loadState("default", "tv-plugin"))
        vault.onAppLocked()
        assertNull(vault.loadState("default", "tv-plugin"))
    }
}
