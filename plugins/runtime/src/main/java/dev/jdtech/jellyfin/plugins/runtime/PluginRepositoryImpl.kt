package dev.jdtech.jellyfin.plugins.runtime

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.jdtech.jellyfin.network.UrlTargetPolicy
import dev.jdtech.jellyfin.network.newBuilderWithSsrfGuard
import dev.jdtech.jellyfin.plugins.contract.CapturedAuthBundle
import dev.jdtech.jellyfin.plugins.contract.PluginAuthState
import dev.jdtech.jellyfin.plugins.contract.PluginConfig
import dev.jdtech.jellyfin.plugins.contract.PluginErrorCode
import dev.jdtech.jellyfin.plugins.contract.PluginHomeRow
import dev.jdtech.jellyfin.plugins.contract.PluginInstallPreview
import dev.jdtech.jellyfin.plugins.contract.PluginRepository
import dev.jdtech.jellyfin.plugins.contract.PluginRuntimeException
import dev.jdtech.jellyfin.plugins.contract.PluginTrustRecord
import dev.jdtech.jellyfin.plugins.contract.PluginTrustStatus
import dev.jdtech.jellyfin.session.ActiveSessionObserver
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import timber.log.Timber

@Serializable
internal data class PluginStoreMeta(
    val version: Int = 2,
)

@Singleton
class PluginRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val okHttpClient: OkHttpClient,
    private val activeSessionObserver: ActiveSessionObserver,
    private val appPreferences: AppPreferences,
    private val authVault: PluginAuthVault,
) : PluginRepository {
    init {
        check(appPreferences.isMainProcess) {
            "PluginRepositoryImpl must only be instantiated in the :main process"
        }
    }

    internal var allowLoopbackForTests: Boolean = false

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        explicitNulls = false
        coerceInputValues = true
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val fsLock = Any()

    private val _settingsChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    override val settingsChanges: SharedFlow<Unit> = _settingsChanges.asSharedFlow()

    init {
        activeSessionObserver.activeSessionState
            .onEach { _settingsChanges.tryEmit(Unit) }
            .launchIn(scope)
    }

    override fun notifySettingsChanged() {
        _settingsChanges.tryEmit(Unit)
    }

    private fun rootDir(): File = File(context.filesDir, "universal_plugins")

    private fun storeMetaFile(): File = File(rootDir(), STORE_META_FILE)

    override fun currentScope(): String {
        val userId = activeSessionObserver.activeSessionState.value.userId?.toString()
        if (userId != null && SAFE_ID_REGEX.matches(userId)) {
            return userId
        }
        return DEFAULT_SCOPE
    }

    private fun validateScope(scope: String): String {
        val trimmed = scope.trim()
        require(SAFE_ID_REGEX.matches(trimmed) && !trimmed.contains("..")) {
            "Invalid plugin scope: $scope"
        }
        return trimmed
    }

    internal fun validatePluginId(pluginId: String?): String {
        val trimmed = pluginId?.trim().orEmpty()
        require(trimmed.isNotEmpty() && SAFE_ID_REGEX.matches(trimmed) && !trimmed.contains("..")) {
            "Invalid plugin ID: $pluginId"
        }
        return trimmed
    }

    internal fun resolvePluginDir(scopeDir: File, pluginId: String): File {
        val validId = validatePluginId(pluginId)
        val canonicalScope = scopeDir.canonicalFile
        val pluginDir = File(canonicalScope, validId).canonicalFile
        require(pluginDir.parentFile == canonicalScope) {
            "Plugin path escapes scope directory: $validId"
        }
        return pluginDir
    }

    internal fun pluginsDir(scopeOverride: String = currentScope()): File {
        val validScope = validateScope(scopeOverride)
        val root = rootDir().canonicalFile
        val scoped = File(root, validScope).canonicalFile
        require(scoped.parentFile == root) { "Scope directory escapes plugin root" }
        synchronized(fsLock) {
            if (!scoped.exists()) scoped.mkdirs()
            migrateStoreToV2Locked(root, scoped, validScope)
        }
        return scoped
    }

    private fun migrateStoreToV2Locked(root: File, scoped: File, userScope: String) {
        // Legacy flat layout migration (files directly in universal_plugins/<pluginId>/)
        val legacyMarker = File(root, ".migrated")
        if (!legacyMarker.exists()) {
            val legacyPluginDirs = root.listFiles()
                ?.filter { it.isDirectory && File(it, "manifest.json").exists() }
                .orEmpty()
            legacyPluginDirs.forEach { legacy ->
                val dest = File(scoped, legacy.name)
                if (!dest.exists()) {
                    runCatching {
                        legacy.copyRecursively(dest, overwrite = false)
                        legacy.deleteRecursively()
                    }.onFailure { Timber.w(it, "Failed migrating legacy plugin %s", legacy.name) }
                }
            }
            runCatching { legacyMarker.createNewFile() }
        }

        // Per-plugin v1 -> v2 trust grandfathering & deferred cookie migration
        scoped.listFiles()?.filter { it.isDirectory && File(it, "manifest.json").exists() }?.forEach { pluginDir ->
            val manifestFile = File(pluginDir, "manifest.json")
            val config = runCatching {
                json.decodeFromString<PluginConfig>(manifestFile.readText())
            }.getOrNull()
            val pluginId = config?.id?.takeIf { SAFE_ID_REGEX.matches(it) } ?: pluginDir.name
            val trustFile = File(pluginDir, TRUST_FILE)
            val originFile = File(pluginDir, MANIFEST_ORIGIN_FILE)
            val existingOrigin = if (originFile.exists()) {
                runCatching { originFile.readText().trim() }.getOrNull().orEmpty()
            } else {
                ""
            }

            if (!trustFile.exists()) {
                val trust = PluginTrustRecord(
                    status = PluginTrustStatus.LEGACY_UNSIGNED_GRANDFATHERED,
                    pinnedPublicKeySha256 = null,
                    securityManifestSha256 = config?.let { PluginSignatureVerifier.computeSecurityManifestSha256(it) }.orEmpty(),
                    manifestOrigin = existingOrigin,
                    allowLanAccess = false,
                    consentedAtMs = System.currentTimeMillis(),
                )
                runCatching { trustFile.writeText(json.encodeToString(trust)) }
            }

            val settingsFile = File(pluginDir, SETTINGS_FILE)
            if (settingsFile.exists()) {
                val originHost = existingOrigin.toHttpUrlOrNull()?.host
                runCatching {
                    authVault.migrateLegacySettingsCookiesIfUnlocked(
                        userScope = userScope,
                        pluginId = pluginId,
                        config = config,
                        manifestOriginHost = originHost,
                        settingsFile = settingsFile,
                    )
                }.onFailure { Timber.w(it, "Legacy cookie migration failed for %s", pluginId) }
            }
        }

        val metaFile = storeMetaFile()
        if (!metaFile.exists()) {
            runCatching { metaFile.writeText(json.encodeToString(PluginStoreMeta(version = 2))) }
        }
    }

    private fun buildInstallClient(allowLanInstall: Boolean): OkHttpClient {
        val policy = if (allowLanInstall) UrlTargetPolicy.PUBLIC_OR_LAN else UrlTargetPolicy.PUBLIC_INTERNET_ONLY
        return okHttpClient.newBuilderWithSsrfGuard(
            policy = policy,
            allowLoopbackForTests = allowLoopbackForTests && policy != UrlTargetPolicy.PUBLIC_INTERNET_ONLY,
            // Allow HTTPS -> HTTPS CDN redirects (e.g. GitHub Releases) while stripping credentials
            allowCrossOriginRedirects = true,
        ).build()
    }

    override suspend fun fetchInstallPreview(
        manifestUrl: String,
        allowLanInstall: Boolean,
    ): Result<PluginInstallPreview> = withContext(Dispatchers.IO) {
        runCatching {
            val trimmed = manifestUrl.trim()
            val parsedManifestUrl = trimmed.toHttpUrlOrNull()
                ?: throw PluginRuntimeException(PluginErrorCode.ALLOW_URL_DENIED, "Invalid plugin manifest URL")
            val requireHttps = !allowLanInstall
            if (requireHttps && !parsedManifestUrl.isHttps) {
                throw PluginRuntimeException(
                    PluginErrorCode.ALLOW_URL_DENIED,
                    "Plugin manifest URL must use HTTPS",
                    blockedHost = parsedManifestUrl.host,
                )
            }

            val canonicalOrigin = "${parsedManifestUrl.scheme.lowercase()}://${parsedManifestUrl.host.lowercase()}:${parsedManifestUrl.port}"
            val client = buildInstallClient(allowLanInstall)

            val (manifestBytes, finalManifestUrl) = downloadBytes(
                client = client,
                url = parsedManifestUrl,
                maxBytes = MAX_MANIFEST_BYTES,
                forbidHttpsDowngrade = parsedManifestUrl.isHttps,
            )
            val manifestJson = String(manifestBytes, Charsets.UTF_8)
            val config = json.decodeFromString<PluginConfig>(manifestJson)
            val pluginId = validatePluginId(config.id)

            // Validate required packages (accepting "Browser" even on TV so TV degrades at call time)
            val unsupportedPackages = config.packages.filter { pkg ->
                pkg.trim() !in SUPPORTED_V1_PACKAGES
            }
            if (unsupportedPackages.isNotEmpty()) {
                throw PluginRuntimeException(
                    code = PluginErrorCode.UNSUPPORTED_PACKAGE,
                    message = "Plugin requires unsupported packages: ${unsupportedPackages.joinToString()}",
                    pluginId = pluginId,
                )
            }

            val scriptUrlStr = config.scriptUrl?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw PluginRuntimeException(PluginErrorCode.JS_EXCEPTION, "Missing scriptUrl in manifest", pluginId)
            val resolvedScriptUrl = finalManifestUrl.resolve(scriptUrlStr)
                ?: scriptUrlStr.toHttpUrlOrNull()
                ?: throw PluginRuntimeException(PluginErrorCode.ALLOW_URL_DENIED, "Invalid scriptUrl in manifest", pluginId)
            if (requireHttps && !resolvedScriptUrl.isHttps) {
                throw PluginRuntimeException(
                    PluginErrorCode.ALLOW_URL_DENIED,
                    "Plugin scriptUrl must use HTTPS",
                    pluginId = pluginId,
                    blockedHost = resolvedScriptUrl.host,
                )
            }

            val (scriptBytes, _) = downloadBytes(
                client = client,
                url = resolvedScriptUrl,
                maxBytes = MAX_SCRIPT_BYTES,
                forbidHttpsDowngrade = resolvedScriptUrl.isHttps,
            )

            val iconBytes = config.iconUrl?.trim()?.takeIf { it.isNotEmpty() }?.let { rawIcon ->
                val resolvedIconUrl = finalManifestUrl.resolve(rawIcon) ?: rawIcon.toHttpUrlOrNull()
                if (resolvedIconUrl != null && (!requireHttps || resolvedIconUrl.isHttps)) {
                    runCatching {
                        downloadBytes(
                            client = client,
                            url = resolvedIconUrl,
                            maxBytes = MAX_ICON_BYTES,
                            forbidHttpsDowngrade = resolvedIconUrl.isHttps,
                        ).first
                    }.getOrNull()
                } else {
                    null
                }
            }

            val verification = PluginSignatureVerifier.verify(config, scriptBytes)
            val existingTrust = getTrustRecord(pluginId)
            val existingInstalled = getInstalledPlugins().any { it.id == pluginId }

            // Enforce update integrity checks
            if (existingInstalled && existingTrust != null) {
                when (existingTrust.status) {
                    PluginTrustStatus.VERIFIED_PINNED -> {
                        if (!verification.signatureVerified) {
                            throw PluginRuntimeException(
                                code = PluginErrorCode.KEY_PIN_MISMATCH,
                                message = "Cannot downgrade verified plugin '$pluginId' to an unsigned script",
                                pluginId = pluginId,
                            )
                        }
                        if (existingTrust.pinnedPublicKeySha256 != null &&
                            existingTrust.pinnedPublicKeySha256 != verification.publicKeySha256
                        ) {
                            throw PluginRuntimeException(
                                code = PluginErrorCode.KEY_PIN_MISMATCH,
                                message = "Public key changed for plugin '$pluginId'; uninstall and reinstall to change trust",
                                pluginId = pluginId,
                            )
                        }
                    }
                    PluginTrustStatus.UNSIGNED_CONSENTED,
                    PluginTrustStatus.LEGACY_UNSIGNED_GRANDFATHERED -> {
                        // Upgrading unsigned -> signed or unsigned -> unsigned is allowed with re-consent
                    }
                }
            }

            val securityDiffChanged = existingTrust != null &&
                existingTrust.securityManifestSha256.isNotEmpty() &&
                existingTrust.securityManifestSha256 != verification.securityManifestSha256

            PluginInstallPreview(
                manifestUrl = trimmed,
                canonicalManifestOrigin = canonicalOrigin,
                config = config,
                rawManifestJson = manifestJson,
                scriptBytes = scriptBytes,
                iconBytes = iconBytes,
                signatureVerified = verification.signatureVerified,
                publicKeySha256 = verification.publicKeySha256,
                securityManifestSha256 = verification.securityManifestSha256,
                isWildcardAllowUrls = verification.isWildcardAllowUrls,
                isUpdate = existingInstalled,
                requiresSecurityDiffReconsent = securityDiffChanged ||
                    (existingTrust?.status == PluginTrustStatus.LEGACY_UNSIGNED_GRANDFATHERED),
                existingTrust = existingTrust,
            )
        }
    }

    override suspend fun commitInstall(
        preview: PluginInstallPreview,
        allowLanAccess: Boolean,
        consentUnsignedOrEval: Boolean,
    ): Result<PluginConfig> = withContext(Dispatchers.IO) {
        runCatching {
            val pluginId = validatePluginId(preview.config.id)
            if ((!preview.signatureVerified || preview.config.allowEval || preview.requiresSecurityDiffReconsent) &&
                !consentUnsignedOrEval
            ) {
                throw PluginRuntimeException(
                    code = PluginErrorCode.UNSIGNED_NOT_CONSENTED,
                    message = "Explicit user consent is required to install or update '$pluginId'",
                    pluginId = pluginId,
                )
            }

            val targetDir = pluginsDir()
            val trust = PluginTrustRecord(
                status = if (preview.signatureVerified) {
                    PluginTrustStatus.VERIFIED_PINNED
                } else {
                    PluginTrustStatus.UNSIGNED_CONSENTED
                },
                pinnedPublicKeySha256 = preview.publicKeySha256,
                securityManifestSha256 = preview.securityManifestSha256,
                manifestOrigin = preview.canonicalManifestOrigin,
                allowLanAccess = allowLanAccess,
                consentedAtMs = System.currentTimeMillis(),
            )

            synchronized(fsLock) {
                val pluginDir = resolvePluginDir(targetDir, pluginId)
                pluginDir.mkdirs()
                File(pluginDir, "manifest.json").writeText(preview.rawManifestJson)
                File(pluginDir, "script.js").writeBytes(preview.scriptBytes)
                preview.iconBytes?.let { File(pluginDir, "icon.bin").writeBytes(it) }
                File(pluginDir, TRUST_FILE).writeText(json.encodeToString(trust))
                File(pluginDir, MANIFEST_ORIGIN_FILE).writeText(preview.canonicalManifestOrigin)
                recordInstalledManifestUrlLocked(targetDir, preview.manifestUrl)
            }
            notifySettingsChanged()
            preview.config
        }
    }

    override suspend fun installPlugin(
        manifestUrl: String,
        scopeOverride: String?,
        requireHttps: Boolean,
        allowLanAccess: Boolean,
        consentUnsignedOrEval: Boolean,
    ): Result<PluginConfig> {
        val previewResult = fetchInstallPreview(manifestUrl, allowLanInstall = !requireHttps)
        val preview = previewResult.getOrElse { return Result.failure(it) }
        return if (scopeOverride == null) {
            commitInstall(preview, allowLanAccess = allowLanAccess, consentUnsignedOrEval = consentUnsignedOrEval)
        } else {
            withContext(Dispatchers.IO) {
                runCatching {
                    val pluginId = validatePluginId(preview.config.id)
                    if ((!preview.signatureVerified || preview.config.allowEval) && !consentUnsignedOrEval) {
                        throw PluginRuntimeException(
                            code = PluginErrorCode.UNSIGNED_NOT_CONSENTED,
                            message = "Explicit user consent required for '$pluginId'",
                            pluginId = pluginId,
                        )
                    }
                    val targetDir = pluginsDir(scopeOverride)
                    val trust = PluginTrustRecord(
                        status = if (preview.signatureVerified) PluginTrustStatus.VERIFIED_PINNED else PluginTrustStatus.UNSIGNED_CONSENTED,
                        pinnedPublicKeySha256 = preview.publicKeySha256,
                        securityManifestSha256 = preview.securityManifestSha256,
                        manifestOrigin = preview.canonicalManifestOrigin,
                        allowLanAccess = allowLanAccess,
                        consentedAtMs = System.currentTimeMillis(),
                    )
                    synchronized(fsLock) {
                        val pluginDir = resolvePluginDir(targetDir, pluginId)
                        pluginDir.mkdirs()
                        File(pluginDir, "manifest.json").writeText(preview.rawManifestJson)
                        File(pluginDir, "script.js").writeBytes(preview.scriptBytes)
                        File(pluginDir, TRUST_FILE).writeText(json.encodeToString(trust))
                        File(pluginDir, MANIFEST_ORIGIN_FILE).writeText(preview.canonicalManifestOrigin)
                        recordInstalledManifestUrlLocked(targetDir, preview.manifestUrl)
                    }
                    notifySettingsChanged()
                    preview.config
                }
            }
        }
    }

    override suspend fun checkForUpdate(pluginId: String): Result<PluginInstallPreview?> = withContext(Dispatchers.IO) {
        runCatching {
            val installed = getInstalledPlugins().find { it.id == pluginId } ?: return@runCatching null
            val sourceUrl = installed.sourceUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return@runCatching null
            val trust = getTrustRecord(pluginId)
            val preview = fetchInstallPreview(
                manifestUrl = sourceUrl,
                allowLanInstall = trust?.allowLanAccess == true,
            ).getOrThrow()
            if (preview.config.id != pluginId) {
                throw PluginRuntimeException(
                    code = PluginErrorCode.KEY_PIN_MISMATCH,
                    message = "Update manifest id '${preview.config.id}' does not match installed plugin '$pluginId'",
                    pluginId = pluginId,
                )
            }
            if (preview.config.version <= installed.version &&
                preview.securityManifestSha256 == trust?.securityManifestSha256
            ) {
                null
            } else {
                preview
            }
        }
    }

    override fun getInstalledPlugins(): List<PluginConfig> {
        return pluginsDir().listFiles()?.mapNotNull { dir ->
            val manifestFile = File(dir, "manifest.json")
            if (manifestFile.exists()) {
                runCatching { json.decodeFromString<PluginConfig>(manifestFile.readText()) }
                    .onFailure { Timber.d(it, "Failed to parse manifest in %s", dir.name) }
                    .getOrNull()
            } else {
                null
            }
        } ?: emptyList()
    }

    override fun getTrustRecord(pluginId: String): PluginTrustRecord? {
        val pluginDir = runCatching { resolvePluginDir(pluginsDir(), pluginId) }.getOrNull() ?: return null
        val trustFile = File(pluginDir, TRUST_FILE)
        if (!trustFile.exists()) return null
        return runCatching { json.decodeFromString<PluginTrustRecord>(trustFile.readText()) }.getOrNull()
    }

    override fun setAllowLanAccess(pluginId: String, allow: Boolean) {
        synchronized(fsLock) {
            val pluginDir = resolvePluginDir(pluginsDir(), pluginId)
            val trustFile = File(pluginDir, TRUST_FILE)
            val current = getTrustRecord(pluginId) ?: PluginTrustRecord(
                status = PluginTrustStatus.LEGACY_UNSIGNED_GRANDFATHERED,
                consentedAtMs = System.currentTimeMillis(),
            )
            trustFile.writeText(json.encodeToString(current.copy(allowLanAccess = allow)))
        }
        notifySettingsChanged()
    }

    override fun uninstallPlugin(pluginId: String): Boolean {
        val scope = currentScope()
        authVault.clearAuth(scope, pluginId)
        val deleted = synchronized(fsLock) {
            val pluginDir = runCatching { resolvePluginDir(pluginsDir(scope), pluginId) }.getOrNull()
                ?: return false
            if (pluginDir.exists()) pluginDir.deleteRecursively() else false
        }
        if (deleted) notifySettingsChanged()
        return deleted
    }

    override fun getPluginScript(pluginId: String?): String? {
        if (pluginId == null) return null
        val pluginDir = runCatching { resolvePluginDir(pluginsDir(), pluginId) }.getOrNull() ?: return null
        val scriptFile = File(pluginDir, "script.js")
        return if (scriptFile.exists()) scriptFile.readText() else null
    }

    override fun getPluginSettings(pluginId: String?): Map<String, String> {
        if (pluginId == null) return emptyMap()
        val pluginDir = runCatching { resolvePluginDir(pluginsDir(), pluginId) }.getOrNull() ?: return emptyMap()
        val manifest = getInstalledPlugins().find { it.id == pluginId }
        val defaults = manifest?.settings
            ?.mapNotNull { s -> s.variable?.let { it to (s.default ?: "") } }
            ?.toMap()
            ?: emptyMap()
        val settingsFile = File(pluginDir, SETTINGS_FILE)
        if (!settingsFile.exists()) return defaults
        val saved = runCatching {
            json.decodeFromString<Map<String, String>>(settingsFile.readText())
        }.getOrElse { emptyMap() }
        return defaults + saved
    }

    override fun updatePluginSetting(pluginId: String, key: String, value: String) {
        synchronized(fsLock) {
            val pluginDir = resolvePluginDir(pluginsDir(), pluginId)
            pluginDir.mkdirs()
            val settings = getPluginSettings(pluginId).toMutableMap()
            settings[key] = value
            File(pluginDir, SETTINGS_FILE).writeText(json.encodeToString(settings))
        }
        notifySettingsChanged()
    }

    override fun getAuthState(pluginId: String): PluginAuthState {
        val scope = currentScope()
        return PluginAuthState(
            pluginId = pluginId,
            isLoggedIn = authVault.hasAuth(scope, pluginId),
            isLocked = authVault.isLocked(),
        )
    }

    override suspend fun saveAuthBundle(pluginId: String, bundle: CapturedAuthBundle): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val scope = currentScope()
                authVault.saveAuth(scope, pluginId, bundle)
                notifySettingsChanged()
            }
        }

    override fun clearPluginAuth(pluginId: String) {
        authVault.clearAuth(currentScope(), pluginId)
        notifySettingsChanged()
    }

    override fun installedManifestUrls(scopeOverride: String?): Set<String> {
        val file = File(pluginsDir(scopeOverride ?: currentScope()), INSTALLED_MANIFESTS_FILE)
        if (!file.exists()) return emptySet()
        return runCatching { json.decodeFromString<Set<String>>(file.readText()) }.getOrElse { emptySet() }
    }

    override fun migrateUserScope(oldUserId: String, newUserId: String) {
        val validOld = runCatching { validateScope(oldUserId) }.getOrNull() ?: return
        val validNew = runCatching { validateScope(newUserId) }.getOrNull() ?: return
        if (validOld == validNew) return
        val changed = synchronized(fsLock) {
            val root = rootDir().canonicalFile
            val oldDir = File(root, validOld).canonicalFile
            val newDir = File(root, validNew).canonicalFile
            if (oldDir.parentFile != root || newDir.parentFile != root) return@synchronized false
            if (!oldDir.exists() || !oldDir.isDirectory) return@synchronized false
            if (!newDir.exists()) newDir.mkdirs()
            oldDir.listFiles()?.forEach { child ->
                val target = File(newDir, child.name)
                if (!target.exists()) {
                    runCatching {
                        if (!child.renameTo(target)) {
                            child.copyRecursively(target, overwrite = false)
                        }
                    }.onFailure { Timber.w(it, "PluginRepositoryImpl: failed migrating %s", child.name) }
                }
            }
            oldDir.deleteRecursively()
            true
        }
        if (changed) {
            authVault.clearScopeMemory(validOld)
            notifySettingsChanged()
        }
    }

    override fun clearUserScope(userId: String) {
        val validScope = runCatching { validateScope(userId) }.getOrNull() ?: return
        authVault.clearScopeMemory(validScope)
        val deleted = synchronized(fsLock) {
            val root = rootDir().canonicalFile
            val scopeDir = File(root, validScope).canonicalFile
            if (scopeDir.parentFile != root) return@synchronized false
            if (scopeDir.exists()) scopeDir.deleteRecursively() else false
        }
        if (deleted) notifySettingsChanged()
    }

    override fun isPluginHomeRowEnabled(pluginId: String, rowId: String, defaultEnabled: Boolean): Boolean =
        getPluginSettings(pluginId)[homeRowEnabledKey(rowId)]?.toBooleanStrictOrNull() ?: defaultEnabled

    override fun updatePluginHomeRowEnabled(pluginId: String, rowId: String, enabled: Boolean) =
        updatePluginSetting(pluginId, homeRowEnabledKey(rowId), enabled.toString())

    override fun homeRowEnabledKey(rowId: String): String = "homeRow.$rowId.enabled"

    override fun getPluginHomeRows(plugin: PluginConfig): List<PluginHomeRow> {
        val pluginId = plugin.id
        val builtIn = plugin.homeRows.ifEmpty {
            listOf(PluginHomeRow(id = "home", name = plugin.name ?: "Home", type = "home"))
        }
        if (pluginId == null) return builtIn
        return builtIn + getCustomPluginHomeRows(pluginId)
    }

    override fun getCustomPluginHomeRows(pluginId: String): List<PluginHomeRow> {
        val raw = getPluginSettings(pluginId)[CUSTOM_HOME_ROWS_KEY].orEmpty()
        if (raw.isBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<PluginHomeRow>>(raw) }.getOrElse { emptyList() }
    }

    override fun addCustomPluginHomeRow(
        pluginId: String,
        templateId: String,
        name: String,
        options: Map<String, String>,
    ): Boolean {
        val plugin = getInstalledPlugins().find { it.id == pluginId } ?: return false
        val template = plugin.homeRowTemplates.find { it.id == templateId } ?: return false
        val trimmedName = name.trim().ifBlank {
            val primaryValue = template.fields.firstOrNull()?.id?.let { options[it] }.orEmpty()
            listOfNotNull(template.namePrefix, primaryValue.ifBlank { template.name }).joinToString("").trim()
        }
        val row = PluginHomeRow(
            id = "custom_${templateId}_${System.currentTimeMillis()}",
            name = trimmedName.ifBlank { template.name },
            type = template.type,
            defaultEnabled = true,
            options = JsonObject(options.mapValues { JsonPrimitive(it.value) }),
        )
        updatePluginSetting(pluginId, CUSTOM_HOME_ROWS_KEY, json.encodeToString(getCustomPluginHomeRows(pluginId) + row))
        return true
    }

    override fun deleteCustomPluginHomeRow(pluginId: String, rowId: String) {
        val remaining = getCustomPluginHomeRows(pluginId).filterNot { it.id == rowId }
        updatePluginSetting(pluginId, CUSTOM_HOME_ROWS_KEY, json.encodeToString(remaining))
    }

    override fun isCustomHomeRow(rowId: String): Boolean = rowId.startsWith("custom_")

    private fun recordInstalledManifestUrlLocked(scopeDir: File, manifestUrl: String) {
        val file = File(scopeDir, INSTALLED_MANIFESTS_FILE)
        val current = runCatching {
            if (file.exists()) json.decodeFromString<Set<String>>(file.readText()) else emptySet()
        }.getOrElse { emptySet() }
        if (manifestUrl !in current) {
            runCatching { file.writeText(json.encodeToString(current + manifestUrl)) }
        }
    }

    private fun downloadBytes(
        client: OkHttpClient,
        url: HttpUrl,
        maxBytes: Long,
        forbidHttpsDowngrade: Boolean,
    ): Pair<ByteArray, HttpUrl> {
        val request = Request.Builder().url(url).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Unexpected HTTP ${response.code}")
            }
            val finalUrl = response.request.url
            if (forbidHttpsDowngrade && !finalUrl.isHttps) {
                throw PluginRuntimeException(
                    code = PluginErrorCode.ALLOW_URL_DENIED,
                    message = "Blocked HTTPS to HTTP downgrade redirect",
                    blockedHost = finalUrl.host,
                )
            }
            val contentLength = response.body.contentLength()
            if (contentLength > maxBytes) {
                throw IOException("Plugin download exceeds $maxBytes byte cap")
            }
            val bytes = response.body.byteStream().use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) {
                        throw IOException("Plugin download exceeds $maxBytes byte cap")
                    }
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            return bytes to finalUrl
        }
    }

    companion object {
        const val DEFAULT_SCOPE = "default"
        const val MAX_MANIFEST_BYTES: Long = 512L * 1024L
        const val MAX_ICON_BYTES: Long = 1024L * 1024L
        const val MAX_SCRIPT_BYTES: Long = 8L * 1024L * 1024L

        private const val STORE_META_FILE = "store_meta.json"
        private const val TRUST_FILE = "trust.json"
        private const val SETTINGS_FILE = "settings.json"
        private const val INSTALLED_MANIFESTS_FILE = ".installed_manifests.json"
        private const val MANIFEST_ORIGIN_FILE = ".manifest_origin"
        private const val CUSTOM_HOME_ROWS_KEY = "custom_home_rows"

        private val SAFE_ID_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
        val SUPPORTED_V1_PACKAGES = setOf("Http", "DOMParser", "Utilities", "Browser")
    }
}
