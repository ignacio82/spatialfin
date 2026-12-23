package dev.jdtech.jellyfin.plugins.runtime

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.jdtech.jellyfin.plugins.contract.CapturedAuthBundle
import dev.jdtech.jellyfin.plugins.contract.CapturedCookie
import dev.jdtech.jellyfin.plugins.contract.PluginConfig
import dev.jdtech.jellyfin.plugins.contract.PluginErrorCode
import dev.jdtech.jellyfin.plugins.contract.PluginRuntimeException
import dev.jdtech.jellyfin.security.ContentKeyManager
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import timber.log.Timber

/**
 * Host-only encrypted credential (`auth.enc`) and persistent runtime state (`state.enc`) vault.
 *
 * Binary envelope:
 * `[versionByte=0x01][salt: 16 bytes][iv: 12 bytes][aes256GcmCiphertext][gcmTag: 16 bytes]`
 *
 * Key derivation: `HKDF-SHA256(ContentKeyManager.dek, salt, info="spatialfin-plugin-vault:$pluginId:$fileKind", len=32)`
 * Additional Authenticated Data (AAD): UTF-8 `"$pluginId|$fileKind"` (`$fileKind` in `{"auth", "state"}`).
 *
 * Because mutable `userScope` is omitted from HKDF/AAD, `migrateUserScope()` is an atomic directory
 * move without decryption/re-encryption.
 */
@Singleton
class PluginAuthVault @Inject constructor(
    @ApplicationContext private val context: Context,
    private val contentKeyManager: ContentKeyManager,
    private val appPreferences: AppPreferences,
) {
    init {
        check(appPreferences.isMainProcess) {
            "PluginAuthVault must only be instantiated in the :main process"
        }
    }

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    private val secureRandom = SecureRandom()
    private val ioLock = Any()

    // Volatile in-memory cache of decrypted auth bundles (zeroed/cleared on AppLock.LOCKED).
    private val authCache = ConcurrentHashMap<String, CapturedAuthBundle>()

    // Fallback volatile state storage for unauthenticated plugins on broken TV Keystore HALs.
    private val volatileStateFallback = ConcurrentHashMap<String, String>()

    fun rootDir(): File = File(context.filesDir, "universal_plugins")

    private fun pluginDir(userScope: String, pluginId: String): File =
        File(File(rootDir(), userScope), pluginId)

    private fun authFile(userScope: String, pluginId: String): File =
        File(pluginDir(userScope, pluginId), AUTH_FILENAME)

    private fun stateFile(userScope: String, pluginId: String): File =
        File(pluginDir(userScope, pluginId), STATE_FILENAME)

    private fun cacheKey(userScope: String, pluginId: String): String = "$userScope/$pluginId"

    fun hasAuth(userScope: String, pluginId: String): Boolean =
        authCache.containsKey(cacheKey(userScope, pluginId)) || authFile(userScope, pluginId).exists()

    fun isLocked(): Boolean = contentKeyManager.hasStoredDek() && contentKeyManager.getDekOrNull() == null

    fun saveAuth(userScope: String, pluginId: String, bundle: CapturedAuthBundle) {
        val plaintext = json.encodeToString(bundle).toByteArray(Charsets.UTF_8)
        val dek = obtainDekForWrite(pluginId)
        try {
            val envelope = encryptEnvelope(dek, pluginId, FILE_KIND_AUTH, plaintext)
            synchronized(ioLock) {
                atomicWrite(authFile(userScope, pluginId), envelope)
            }
            authCache[cacheKey(userScope, pluginId)] = bundle
        } finally {
            dek.fill(0)
            plaintext.fill(0)
        }
    }

    fun loadAuth(userScope: String, pluginId: String): CapturedAuthBundle? {
        val key = cacheKey(userScope, pluginId)
        if (isLocked()) {
            authCache.remove(key)
            throw PluginRuntimeException(
                code = PluginErrorCode.AUTH_LOCKED,
                message = "App Lock is locked; unlock to access plugin credentials",
                pluginId = pluginId,
            )
        }
        authCache[key]?.let { return it }
        val file = authFile(userScope, pluginId)
        if (!file.exists()) return null
        val dek = contentKeyManager.getDekOrNull()
            ?: throw PluginRuntimeException(
                code = PluginErrorCode.AUTH_LOCKED,
                message = "Content key unavailable; unlock App Lock",
                pluginId = pluginId,
            )
        return try {
            val bytes = synchronized(ioLock) { if (file.exists()) file.readBytes() else return null }
            val plaintext = decryptEnvelope(dek, pluginId, FILE_KIND_AUTH, bytes)
            try {
                val bundle = json.decodeFromString<CapturedAuthBundle>(String(plaintext, Charsets.UTF_8))
                authCache[key] = bundle
                bundle
            } finally {
                plaintext.fill(0)
            }
        } finally {
            dek.fill(0)
        }
    }

    fun clearAuth(userScope: String, pluginId: String) {
        authCache.remove(cacheKey(userScope, pluginId))
        synchronized(ioLock) {
            runCatching { authFile(userScope, pluginId).delete() }
        }
    }

    fun saveState(userScope: String, pluginId: String, stateJson: String) {
        val plaintext = stateJson.toByteArray(Charsets.UTF_8)
        require(plaintext.size <= MAX_STATE_BYTES) {
            "Plugin state exceeds $MAX_STATE_BYTES byte limit"
        }
        val key = cacheKey(userScope, pluginId)
        val dek = try {
            contentKeyManager.getOrCreateDek()
        } catch (e: ProviderException) {
            Timber.w(e, "PluginAuthVault: AndroidKeyStore unavailable; using volatile state for %s", pluginId)
            volatileStateFallback[key] = stateJson
            return
        } catch (e: KeyStoreException) {
            Timber.w(e, "PluginAuthVault: KeyStoreException; using volatile state for %s", pluginId)
            volatileStateFallback[key] = stateJson
            return
        } catch (e: IllegalStateException) {
            throw PluginRuntimeException(
                code = PluginErrorCode.AUTH_LOCKED,
                message = e.message ?: "Content key locked",
                pluginId = pluginId,
                cause = e,
            )
        }
        try {
            val envelope = encryptEnvelope(dek, pluginId, FILE_KIND_STATE, plaintext)
            synchronized(ioLock) {
                atomicWrite(stateFile(userScope, pluginId), envelope)
            }
            volatileStateFallback.remove(key)
        } finally {
            dek.fill(0)
            plaintext.fill(0)
        }
    }

    fun loadState(userScope: String, pluginId: String): String? {
        val key = cacheKey(userScope, pluginId)
        volatileStateFallback[key]?.let { return it }
        val file = stateFile(userScope, pluginId)
        if (!file.exists()) return null
        val dek = contentKeyManager.getDekOrNull() ?: return null
        return try {
            val bytes = synchronized(ioLock) { if (file.exists()) file.readBytes() else return null }
            val plaintext = decryptEnvelope(dek, pluginId, FILE_KIND_STATE, bytes)
            try {
                String(plaintext, Charsets.UTF_8)
            } finally {
                plaintext.fill(0)
            }
        } catch (e: Exception) {
            Timber.w(e, "PluginAuthVault: failed decrypting state.enc for %s", pluginId)
            null
        } finally {
            dek.fill(0)
        }
    }

    /**
     * Migrates legacy plaintext cookie keys out of `settings.json` into `auth.enc` atomically.
     * Returns `true` if migration succeeded or was unnecessary, `false` if deferred (App Lock locked).
     */
    fun migrateLegacySettingsCookiesIfUnlocked(
        userScope: String,
        pluginId: String,
        config: PluginConfig?,
        manifestOriginHost: String?,
        settingsFile: File,
    ): Boolean {
        if (!settingsFile.exists()) return true
        val rawMap = runCatching {
            json.decodeFromString<Map<String, String>>(settingsFile.readText())
        }.getOrNull() ?: return true

        val declaredCookieKeys = buildSet {
            config?.settings?.forEach { setting ->
                val obj = setting.options as? JsonObject ?: return@forEach
                obj["cookieSetting"]?.jsonPrimitive?.content?.let { add(it.lowercase()) }
                obj["loggedInSetting"]?.jsonPrimitive?.content?.let { add(it.lowercase()) }
            }
        }

        val cookieKeys = rawMap.keys.filter { key ->
            val lower = key.lowercase()
            lower.endsWith("cookies") || lower.endsWith("loggedIn".lowercase()) || lower in declaredCookieKeys
        }
        if (cookieKeys.isEmpty()) return true

        // If App Lock is locked, defer migration cleanly until first unlock.
        if (isLocked()) return false

        val defaultDomain = manifestOriginHost
            ?.takeIf { it.isNotBlank() }
            ?: config?.allowUrls
                ?.firstOrNull { !PluginSignatureVerifier.isWildcardAllowUrls(listOf(it)) }
                ?.let { PluginNetworkClientFactory.normalizeAllowUrlHost(it) }
            ?: "localhost"

        val parsedCookies = mutableListOf<CapturedCookie>()
        for (key in cookieKeys) {
            val lower = key.lowercase()
            val value = rawMap[key]?.trim().orEmpty()
            if (value.isEmpty() || lower.endsWith("loggedin")) continue
            value.split(';').forEach { pair ->
                val idx = pair.indexOf('=')
                if (idx > 0) {
                    val name = pair.substring(0, idx).trim()
                    val cookieVal = pair.substring(idx + 1).trim()
                    if (name.isNotEmpty()) {
                        parsedCookies += CapturedCookie(
                            name = name,
                            value = cookieVal,
                            domain = defaultDomain,
                            path = "/",
                            secure = true,
                        )
                    }
                }
            }
        }

        if (parsedCookies.isNotEmpty()) {
            val existing = runCatching { loadAuth(userScope, pluginId) }.getOrNull()
            val merged = CapturedAuthBundle(
                cookies = (existing?.cookies.orEmpty() + parsedCookies).distinctBy { "${it.domain}|${it.name}" },
                headers = existing?.headers.orEmpty(),
                domainHeaders = existing?.domainHeaders.orEmpty(),
                userAgent = existing?.userAgent,
            )
            try {
                saveAuth(userScope, pluginId, merged)
            } catch (e: PluginRuntimeException) {
                if (e.code == PluginErrorCode.AUTH_LOCKED) return false
                throw e
            }
        }

        // Remove migrated keys only after encrypted commit succeeded.
        val remaining = rawMap.filterKeys { it !in cookieKeys }
        synchronized(ioLock) {
            atomicWrite(settingsFile, json.encodeToString(remaining).toByteArray(Charsets.UTF_8))
        }
        return true
    }

    fun onAppLocked() {
        authCache.clear()
        volatileStateFallback.clear()
    }

    fun clearScopeMemory(userScope: String) {
        val prefix = "$userScope/"
        authCache.keys.removeIf { it.startsWith(prefix) }
        volatileStateFallback.keys.removeIf { it.startsWith(prefix) }
    }

    fun purgeAllEncryptedVaultFiles() {
        authCache.clear()
        volatileStateFallback.clear()
        synchronized(ioLock) {
            val root = rootDir()
            if (!root.exists()) return
            root.walkTopDown()
                .filter { it.isFile && (it.name == AUTH_FILENAME || it.name == STATE_FILENAME || it.name.endsWith(".tmp")) }
                .forEach { runCatching { it.delete() } }
        }
    }

    fun wipeAllSync() {
        authCache.clear()
        volatileStateFallback.clear()
        synchronized(ioLock) {
            runCatching { rootDir().deleteRecursively() }
        }
    }

    private fun obtainDekForWrite(pluginId: String): ByteArray =
        try {
            contentKeyManager.getOrCreateDek()
        } catch (e: Exception) {
            throw PluginRuntimeException(
                code = PluginErrorCode.AUTH_LOCKED,
                message = "Unable to access content encryption key: ${e.message}",
                pluginId = pluginId,
                cause = e,
            )
        }

    internal fun encryptEnvelope(
        dek: ByteArray,
        pluginId: String,
        fileKind: String,
        plaintext: ByteArray,
    ): ByteArray {
        val salt = ByteArray(SALT_BYTES).also { secureRandom.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { secureRandom.nextBytes(it) }
        val key = hkdfSha256(
            ikm = dek,
            salt = salt,
            info = "spatialfin-plugin-vault:$pluginId:$fileKind".toByteArray(Charsets.UTF_8),
            length = 32,
        )
        return try {
            val cipher = Cipher.getInstance(GCM_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD("$pluginId|$fileKind".toByteArray(Charsets.UTF_8))
            val ciphertextWithTag = cipher.doFinal(plaintext)
            ByteBuffer.allocate(1 + SALT_BYTES + IV_BYTES + ciphertextWithTag.size)
                .put(ENVELOPE_VERSION)
                .put(salt)
                .put(iv)
                .put(ciphertextWithTag)
                .array()
        } finally {
            key.fill(0)
        }
    }

    internal fun decryptEnvelope(
        dek: ByteArray,
        pluginId: String,
        fileKind: String,
        envelope: ByteArray,
    ): ByteArray {
        require(envelope.size > 1 + SALT_BYTES + IV_BYTES + 16) { "Truncated vault envelope" }
        require(envelope[0] == ENVELOPE_VERSION) { "Unsupported vault version: ${envelope[0]}" }
        val salt = envelope.copyOfRange(1, 1 + SALT_BYTES)
        val iv = envelope.copyOfRange(1 + SALT_BYTES, 1 + SALT_BYTES + IV_BYTES)
        val ciphertext = envelope.copyOfRange(1 + SALT_BYTES + IV_BYTES, envelope.size)
        val key = hkdfSha256(
            ikm = dek,
            salt = salt,
            info = "spatialfin-plugin-vault:$pluginId:$fileKind".toByteArray(Charsets.UTF_8),
            length = 32,
        )
        return try {
            val cipher = Cipher.getInstance(GCM_TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD("$pluginId|$fileKind".toByteArray(Charsets.UTF_8))
            cipher.doFinal(ciphertext)
        } finally {
            key.fill(0)
        }
    }

    private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val effectiveSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prk = hmacSha256(effectiveSalt, ikm)
        return try {
            val out = ByteArray(length)
            var t = ByteArray(0)
            var offset = 0
            var counter = 1
            while (offset < length) {
                val input = ByteArray(t.size + info.size + 1)
                System.arraycopy(t, 0, input, 0, t.size)
                System.arraycopy(info, 0, input, t.size, info.size)
                input[input.size - 1] = counter.toByte()
                t = hmacSha256(prk, input)
                val toCopy = minOf(t.size, length - offset)
                System.arraycopy(t, 0, out, offset, toCopy)
                offset += toCopy
                counter++
            }
            out
        } finally {
            prk.fill(0)
        }
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun atomicWrite(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        FileOutputStream(tmp).use { fos ->
            fos.write(bytes)
            fos.fd.sync()
        }
        try {
            Files.move(
                tmp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        const val AUTH_FILENAME = "auth.enc"
        const val STATE_FILENAME = "state.enc"
        const val FILE_KIND_AUTH = "auth"
        const val FILE_KIND_STATE = "state"
        const val MAX_STATE_BYTES = 512 * 1024
        private const val ENVELOPE_VERSION: Byte = 0x01
        private const val SALT_BYTES = 16
        private const val IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private const val GCM_TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
