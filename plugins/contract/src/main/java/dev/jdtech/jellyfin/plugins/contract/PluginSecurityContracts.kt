package dev.jdtech.jellyfin.plugins.contract

import android.os.IBinder
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

@Serializable
enum class PluginTrustStatus {
    VERIFIED_PINNED,
    UNSIGNED_CONSENTED,
    LEGACY_UNSIGNED_GRANDFATHERED,
}

@Serializable
data class PluginTrustRecord(
    val status: PluginTrustStatus,
    val pinnedPublicKeySha256: String? = null,
    val securityManifestSha256: String = "",
    val manifestOrigin: String = "",
    val allowLanAccess: Boolean = false,
    val consentedAtMs: Long = 0L,
)

data class PluginNetworkPolicy(
    val pluginId: String,
    val userScope: String = "default",
    val allowUrls: List<String> = emptyList(),
    val allowLanAccess: Boolean = false,
    val useAuth: Boolean = false,
)

@Serializable
data class CapturedCookie(
    val name: String,
    val value: String,
    val domain: String,
    val path: String = "/",
    val secure: Boolean = true,
)

@Serializable
data class CapturedAuthBundle(
    val cookies: List<CapturedCookie> = emptyList(),
    val headers: Map<String, String> = emptyMap(),
    val domainHeaders: Map<String, Map<String, String>> = emptyMap(),
    val userAgent: String? = null,
)

@Serializable
data class PluginAuthState(
    val pluginId: String,
    val isLoggedIn: Boolean = false,
    val isLocked: Boolean = false,
    val updatedAtMs: Long = 0L,
)

data class PluginInstallPreview(
    val manifestUrl: String,
    val canonicalManifestOrigin: String,
    val config: PluginConfig,
    val rawManifestJson: String,
    val scriptBytes: ByteArray,
    val iconBytes: ByteArray?,
    val signatureVerified: Boolean,
    val publicKeySha256: String?,
    val securityManifestSha256: String,
    val isWildcardAllowUrls: Boolean,
    val isUpdate: Boolean,
    val requiresSecurityDiffReconsent: Boolean,
    val existingTrust: PluginTrustRecord?,
)

@Serializable
enum class InteractionMode {
    LOGIN,
    CAPTCHA,
}

data class AuthCaptureRequest(
    val requestId: String,
    val pluginId: String,
    val pluginName: String,
    val mode: InteractionMode,
    val url: String,
    val completionUrl: String? = null,
    val userAgent: String? = null,
    val cookiesToFind: List<String> = emptyList(),
    val headersToFind: List<String> = emptyList(),
    val domainHeadersToFind: Map<String, List<String>> = emptyMap(),
    val cookiesExclHttpOnly: Boolean = false,
    val allowUrls: List<String> = emptyList(),
    val allowLanAccess: Boolean = false,
)

sealed interface PluginUrlHandoffResult {
    data class Accepted(val manifestUrl: String) : PluginUrlHandoffResult
    data class InvalidUrl(val reason: String) : PluginUrlHandoffResult
    data object ReviewInProgress : PluginUrlHandoffResult
    data class UnsupportedScheme(val scheme: String) : PluginUrlHandoffResult
    data object RateLimited : PluginUrlHandoffResult
}

interface LanPluginHandoffHandler {
    val incomingManifestUrls: SharedFlow<String>
    fun setReviewInProgress(active: Boolean)
    suspend fun submitManifestUrl(rawUrl: String): PluginUrlHandoffResult
}

@Serializable
data class AuthHandoffSessionInfo(
    val qrPayload: String,
    val lanIp: String,
    val port: Int,
    val expiresAtMs: Long,
)

@Serializable
data class AuthHandoffSpec(
    val deviceName: String,
    val pluginId: String,
    val pluginName: String,
    val mode: InteractionMode,
    val url: String,
    val completionUrl: String? = null,
    val userAgent: String? = null,
    val cookiesToFind: List<String> = emptyList(),
    val headersToFind: List<String> = emptyList(),
    val domainHeadersToFind: Map<String, List<String>> = emptyMap(),
    val cookiesExclHttpOnly: Boolean = false,
    val allowUrls: List<String> = emptyList(),
)

data class AuthHandoffQrData(
    val ip: String,
    val port: Int,
    val spkiPinSha256B64Url: String,
    val tokenHex: String,
    val pluginId: String,
    val mode: InteractionMode,
)

interface PluginAuthHandoffServer {
    suspend fun startSession(
        request: AuthCaptureRequest,
        deviceName: String,
    ): Result<Pair<AuthHandoffSessionInfo, suspend () -> Result<CapturedAuthBundle>>>

    fun cancelActiveSession()
}

interface PluginAuthHandoffClient {
    suspend fun fetchSpec(qr: AuthHandoffQrData): Result<AuthHandoffSpec>
    suspend fun submitBundle(qr: AuthHandoffQrData, bundle: CapturedAuthBundle): Result<Unit>
}

interface PluginInteractionBroker {
    val pendingRequest: StateFlow<AuthCaptureRequest?>
    suspend fun requestAuthCapture(request: AuthCaptureRequest): Result<CapturedAuthBundle>
    fun submitAuthResult(requestId: String, result: Result<CapturedAuthBundle>)
    fun cancelPending(reason: String = "Cancelled")
    fun setMainActivityResumed(resumed: Boolean)
}

interface PluginLifecycleCleanup {
    suspend fun onAppLocked()
    suspend fun onDekPurged()
    fun wipeAllPluginDataSync()
}

interface PluginRepository {
    val settingsChanges: SharedFlow<Unit>

    fun currentScope(): String
    fun notifySettingsChanged()
    suspend fun fetchInstallPreview(
        manifestUrl: String,
        allowLanInstall: Boolean = false,
    ): Result<PluginInstallPreview>

    suspend fun commitInstall(
        preview: PluginInstallPreview,
        allowLanAccess: Boolean = false,
        consentUnsignedOrEval: Boolean = false,
    ): Result<PluginConfig>

    suspend fun installPlugin(
        manifestUrl: String,
        scopeOverride: String? = null,
        requireHttps: Boolean = true,
        allowLanAccess: Boolean = false,
        consentUnsignedOrEval: Boolean = false,
    ): Result<PluginConfig>

    suspend fun checkForUpdate(pluginId: String): Result<PluginInstallPreview?>
    fun getInstalledPlugins(): List<PluginConfig>
    fun getTrustRecord(pluginId: String): PluginTrustRecord?
    fun setAllowLanAccess(pluginId: String, allow: Boolean)
    fun uninstallPlugin(pluginId: String): Boolean
    fun getPluginScript(pluginId: String?): String?
    fun getPluginSettings(pluginId: String?): Map<String, String>
    fun updatePluginSetting(pluginId: String, key: String, value: String)
    fun getAuthState(pluginId: String): PluginAuthState
    suspend fun saveAuthBundle(pluginId: String, bundle: CapturedAuthBundle): Result<Unit>
    fun clearPluginAuth(pluginId: String)
    fun installedManifestUrls(scopeOverride: String? = null): Set<String>
    fun migrateUserScope(oldUserId: String, newUserId: String)
    fun clearUserScope(userId: String)
    fun isPluginHomeRowEnabled(pluginId: String, rowId: String, defaultEnabled: Boolean = true): Boolean
    fun updatePluginHomeRowEnabled(pluginId: String, rowId: String, enabled: Boolean)
    fun homeRowEnabledKey(rowId: String): String
    fun getPluginHomeRows(plugin: PluginConfig): List<PluginHomeRow>
    fun getCustomPluginHomeRows(pluginId: String): List<PluginHomeRow>
    fun addCustomPluginHomeRow(
        pluginId: String,
        templateId: String,
        name: String,
        options: Map<String, String>,
    ): Boolean

    fun deleteCustomPluginHomeRow(pluginId: String, rowId: String)
    fun isCustomHomeRow(rowId: String): Boolean
}

data class PluginHomeRowEmission(
    val pluginId: String,
    val pluginName: String,
    val row: PluginHomeRow,
    val page: PluginPagerPage,
    val error: PluginRuntimeException? = null,
)

interface PluginContentRepository {
    fun getHomeByPlugin(): Flow<PluginHomeRowEmission>
    suspend fun getHome(pluginId: String, row: PluginHomeRow? = null): Result<PluginPagerPage>
    suspend fun nextPage(pluginId: String, pagerId: String, runtimeEpoch: Long): Result<PluginPagerPage>
    suspend fun getSearchCapabilities(pluginId: String): Result<PluginSearchCapabilities>
    suspend fun search(
        pluginId: String,
        query: String,
        type: String? = null,
        sort: String? = null,
        filters: Map<String, List<String>> = emptyMap(),
    ): Result<PluginPagerPage>

    suspend fun getChannel(pluginId: String, channelUrl: String): Result<PluginChannel>
    suspend fun getChannelContents(pluginId: String, channelUrl: String, type: String? = null): Result<PluginPagerPage>
    suspend fun getChannelPlaylists(pluginId: String, channelUrl: String): Result<List<PluginPlaylist>>
    suspend fun getPlaylist(pluginId: String, playlistUrl: String): Result<PluginPlaylist>
    suspend fun getUserPlaylists(pluginId: String): Result<List<PluginPlaylist>>
    suspend fun matchUrl(url: String): List<PluginUrlMatch>
    suspend fun resolveContentDetails(pluginId: String, videoUrl: String): Result<PluginVideoDetails>
    suspend fun tickPlaybackTracker(pluginId: String, videoUrl: String, positionSeconds: Long)
    fun pinScreenRuntime(pluginId: String): () -> Unit
}

interface PluginPlaybackSessionGateway {
    suspend fun preparePlayback(
        pluginId: String,
        videoUrl: String,
        itemId: String,
        queueItems: List<UniversalMediaItem> = emptyList(),
    ): Result<PreparedPluginSession>

    suspend fun fetchPlan(playbackSessionId: String): Result<PluginPlaybackPlan>

    suspend fun resolveNextItem(
        pluginId: String,
        videoUrl: String,
        itemId: String,
    ): Result<PreparedPluginSession>

    suspend fun refreshStream(
        playbackSessionId: String,
        failedUrl: String,
        httpCode: Int,
    ): Result<PluginPlaybackPlan>

    suspend fun tickPlaybackTracker(playbackSessionId: String, positionSeconds: Long)

    suspend fun executeWidevineDrm(
        playbackSessionId: String,
        isProvisioning: Boolean,
        url: String,
        requestBody: ByteArray,
    ): Result<DrmHttpResponse>

    suspend fun endSession(playbackSessionId: String)
}

interface XrPluginSessionDelegate {
    fun fetchPlanForClient(clientToken: IBinder, playbackSessionId: String): Pair<Int, PluginPlaybackPlan?>
    fun resolveItemForClient(
        clientToken: IBinder,
        pluginId: String,
        videoUrl: String,
        itemId: String,
    ): Pair<Int, PreparedPluginSession?>

    fun tickTracker(clientToken: IBinder, playbackSessionId: String, positionSeconds: Long): Int
    fun refreshStreamForClient(
        clientToken: IBinder,
        playbackSessionId: String,
        failedUrl: String,
        httpCode: Int,
    ): Pair<Int, PluginPlaybackPlan?>

    fun endSession(clientToken: IBinder, playbackSessionId: String): Int
    fun executeWidevineDrm(
        clientToken: IBinder,
        playbackSessionId: String,
        isProvisioning: Boolean,
        url: String,
        requestBody: ByteArray,
    ): Triple<Int, Int, ByteArray>

    fun revokeClientSessions(clientToken: IBinder)
    fun revokeAllSessions()
}

object XrPluginBinderStatus {
    const val STATUS_OK = 0
    const val STATUS_LOCKED = 1
    const val STATUS_SESSION_NOT_FOUND = 2
    const val STATUS_INTERACTION_REQUIRED = 3
    const val STATUS_PLUGIN_ERROR = 4
    const val STATUS_HTTP_ERROR = 5
    const val STATUS_TIMEOUT = 6

    const val PAYLOAD_INLINE = 0
    const val PAYLOAD_PFD = 1
    const val INLINE_PAYLOAD_LIMIT_BYTES = 64 * 1024
    const val MAX_INLINE_METADATA_BYTES = 128 * 1024
}
