package dev.jdtech.jellyfin.plugins.runtime

import android.os.IBinder
import dev.jdtech.jellyfin.plugins.contract.DrmHttpResponse
import dev.jdtech.jellyfin.plugins.contract.PluginContentRepository
import dev.jdtech.jellyfin.plugins.contract.PluginErrorCode
import dev.jdtech.jellyfin.plugins.contract.PluginNetworkPolicy
import dev.jdtech.jellyfin.plugins.contract.PluginPlaybackPlan
import dev.jdtech.jellyfin.plugins.contract.PluginPlaybackSessionGateway
import dev.jdtech.jellyfin.plugins.contract.PluginRequestModifier
import dev.jdtech.jellyfin.plugins.contract.PluginRuntimeException
import dev.jdtech.jellyfin.plugins.contract.PluginVideoSource
import dev.jdtech.jellyfin.plugins.contract.PreparedPluginSession
import dev.jdtech.jellyfin.plugins.contract.UniversalMediaItem
import dev.jdtech.jellyfin.plugins.contract.XrPluginBinderStatus
import dev.jdtech.jellyfin.plugins.contract.XrPluginSessionDelegate
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.spatialfin.unified.applock.AppLockManager
import dev.spatialfin.unified.applock.AppLockObserver
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * `:main`-process implementation of [PluginPlaybackSessionGateway] and [XrPluginSessionDelegate].
 *
 * - Compiles stream-scoped, origin-bound auth headers into [PluginPlaybackPlan] (never full vault dumps).
 * - Decouples newly resolved sessions in `PENDING_ATTACH` (`15 s` TTL) from dying `clientToken`s so
 *   `XrPlayerActivity` mixed-DRM self-relaunches never race against `DeathRecipient`.
 * - Executes Widevine DRM POSTs strictly in `:main` under `PluginNetworkPolicy` + `allowUrls`.
 */
@Singleton
class PluginPlaybackSessionGatewayImpl @Inject constructor(
    private val appPreferences: AppPreferences,
    private val appLockObserver: AppLockObserver,
    private val pluginRepository: PluginRepositoryImpl,
    private val contentRepository: PluginContentRepository,
    private val networkClientFactory: PluginNetworkClientFactory,
) : PluginPlaybackSessionGateway, XrPluginSessionDelegate {

    init {
        check(appPreferences.isMainProcess) {
            "PluginPlaybackSessionGatewayImpl must only be instantiated in the :main process"
        }
    }

    private data class CachedSession(
        val sessionId: String,
        val pluginId: String,
        val videoUrl: String,
        val userScope: String,
        @Volatile var plan: PluginPlaybackPlan,
        val drmHeaders: Map<String, String>,
        @Volatile var attachedClientToken: IBinder?,
        val createdAtMs: Long = System.currentTimeMillis(),
        @Volatile var lastRefreshAtMs: Long = 0L,
    )

    private val sessions = ConcurrentHashMap<String, CachedSession>()

    override suspend fun preparePlayback(
        pluginId: String,
        videoUrl: String,
        itemId: String,
        queueItems: List<UniversalMediaItem>,
    ): Result<PreparedPluginSession> = resolveAndCache(pluginId, videoUrl, queueItems)

    override suspend fun resolveNextItem(
        pluginId: String,
        videoUrl: String,
        itemId: String,
    ): Result<PreparedPluginSession> = resolveAndCache(pluginId, videoUrl, emptyList())

    private suspend fun resolveAndCache(
        pluginId: String,
        videoUrl: String,
        queueItems: List<UniversalMediaItem>,
    ): Result<PreparedPluginSession> {
        reapExpiredPendingSessions()
        if (appLockObserver.lockState.value == AppLockManager.LockState.LOCKED) {
            return Result.failure(PluginRuntimeException(PluginErrorCode.AUTH_LOCKED, "App Lock is locked", pluginId))
        }
        val details = contentRepository.resolveContentDetails(pluginId, videoUrl).getOrElse {
            return Result.failure(it)
        }
        val config = pluginRepository.getInstalledPlugins().find { it.id == pluginId }
        val trust = pluginRepository.getTrustRecord(pluginId)
        val userScope = pluginRepository.currentScope()
        val allowUrls = config?.allowUrls.orEmpty()
        val allowLan = trust?.allowLanAccess == true

        val sessionId = UUID.randomUUID().toString()
        val allAuthTargetUrls = buildList {
            details.videoSources.filter { it.useAuth }.forEach { add(it.url) }
            details.audioSources.filter { it.useAuth }.forEach { add(it.url) }
            details.subtitles.filter { it.useAuth }.forEach { add(it.url) }
        }
        val scopedAuthHeaders = if (allAuthTargetUrls.isNotEmpty()) {
            networkClientFactory.buildScopedPlaybackAuthHeaders(
                policy = PluginNetworkPolicy(
                    pluginId = pluginId,
                    userScope = userScope,
                    allowUrls = allowUrls,
                    allowLanAccess = allowLan,
                    useAuth = true,
                ),
                targetUrls = allAuthTargetUrls,
            )
        } else {
            emptyMap()
        }

        val requestModifiers = LinkedHashMap<String, PluginRequestModifier>()
        details.videoSources.forEach { src ->
            src.requestModifier?.let { mod ->
                if (src.url.isNotBlank()) requestModifiers[src.url] = mod
            }
        }
        details.audioSources.forEach { src ->
            src.requestModifier?.let { mod ->
                if (src.url.isNotBlank()) requestModifiers[src.url] = mod
            }
        }
        details.subtitles.forEach { sub ->
            sub.requestModifier?.let { mod ->
                requestModifiers[sub.url] = mod
            }
        }

        val widevineSource = details.videoSources.filterIsInstance<PluginVideoSource.Widevine>().firstOrNull()
        val isDrm = widevineSource != null
        val isAudioOnly = details.videoSources.isEmpty() && details.audioSources.isNotEmpty()

        val plan = PluginPlaybackPlan(
            playbackSessionId = sessionId,
            pluginId = pluginId,
            title = details.title,
            author = details.author,
            thumbnailUrl = details.thumbnailUrl,
            videoUrl = details.videoUrl,
            durationSeconds = details.durationSeconds,
            isLive = details.isLive,
            isAudioOnly = isAudioOnly,
            isDrmProtected = isDrm,
            allowLanAccess = allowLan,
            allowUrls = allowUrls,
            videoSources = details.videoSources,
            audioSources = details.audioSources,
            subtitles = details.subtitles,
            chapters = details.chapters,
            scopedAuthHeadersByHost = scopedAuthHeaders,
            requestModifiersByUriPrefix = requestModifiers,
            hasPlaybackTracker = details.hasPlaybackTracker,
            playbackTrackerIntervalSeconds = details.playbackTrackerIntervalSeconds,
            projection = details.projection,
            stereoMode = details.stereoMode,
            queueItems = queueItems,
        )

        sessions[sessionId] = CachedSession(
            sessionId = sessionId,
            pluginId = pluginId,
            videoUrl = videoUrl,
            userScope = userScope,
            plan = plan,
            drmHeaders = widevineSource?.drmHeaders.orEmpty(),
            attachedClientToken = null,
        )

        return Result.success(
            PreparedPluginSession(
                playbackSessionId = sessionId,
                pluginId = pluginId,
                title = details.title,
                videoUrl = details.videoUrl,
                isDrmProtected = isDrm,
                isAudioOnly = isAudioOnly,
                projection = details.projection,
                stereoMode = details.stereoMode,
                plan = plan,
            ),
        )
    }

    override suspend fun fetchPlan(playbackSessionId: String): Result<PluginPlaybackPlan> {
        if (appLockObserver.lockState.value == AppLockManager.LockState.LOCKED) {
            return Result.failure(PluginRuntimeException(PluginErrorCode.AUTH_LOCKED, "App Lock is locked"))
        }
        val cached = sessions[playbackSessionId]
            ?: return Result.failure(PluginRuntimeException(PluginErrorCode.RESOLVE_EMPTY, "Playback session expired"))
        return Result.success(cached.plan)
    }

    override suspend fun refreshStream(
        playbackSessionId: String,
        failedUrl: String,
        httpCode: Int,
    ): Result<PluginPlaybackPlan> {
        val cached = sessions[playbackSessionId]
            ?: return Result.failure(PluginRuntimeException(PluginErrorCode.RESOLVE_EMPTY, "Playback session expired"))
        val now = System.currentTimeMillis()
        if (now - cached.lastRefreshAtMs < REFRESH_COOLDOWN_MS) {
            return Result.failure(PluginRuntimeException(PluginErrorCode.RESOLVE_EMPTY, "Stream refresh rate-limited", cached.pluginId))
        }
        cached.lastRefreshAtMs = now
        val prepared = resolveAndCache(cached.pluginId, cached.videoUrl, cached.plan.queueItems).getOrElse {
            return Result.failure(it)
        }
        val newPlan = prepared.plan?.copy(playbackSessionId = playbackSessionId)
            ?: return Result.failure(PluginRuntimeException(PluginErrorCode.RESOLVE_EMPTY, "Refreshed plan missing", cached.pluginId))
        sessions.remove(prepared.playbackSessionId)
        cached.plan = newPlan
        return Result.success(newPlan)
    }

    override suspend fun tickPlaybackTracker(playbackSessionId: String, positionSeconds: Long) {
        val cached = sessions[playbackSessionId] ?: return
        if (!cached.plan.hasPlaybackTracker) return
        contentRepository.tickPlaybackTracker(cached.pluginId, cached.videoUrl, positionSeconds)
    }

    override suspend fun executeWidevineDrm(
        playbackSessionId: String,
        isProvisioning: Boolean,
        url: String,
        requestBody: ByteArray,
    ): Result<DrmHttpResponse> = withContext(Dispatchers.IO) {
        runCatching {
            if (appLockObserver.lockState.value == AppLockManager.LockState.LOCKED) {
                throw PluginRuntimeException(PluginErrorCode.AUTH_LOCKED, "App Lock is locked")
            }
            val cached = sessions[playbackSessionId]
                ?: throw PluginRuntimeException(PluginErrorCode.DRM_LICENSE_FAILED, "Playback session missing for DRM")
            val plan = cached.plan
            val client = networkClientFactory.createClient(
                policy = PluginNetworkPolicy(
                    pluginId = cached.pluginId,
                    userScope = cached.userScope,
                    allowUrls = plan.allowUrls,
                    allowLanAccess = plan.allowLanAccess,
                    useAuth = !isProvisioning,
                ),
                enforceAllowUrls = !isProvisioning,
            )
            val reqBuilder = Request.Builder().url(url)
            if (!isProvisioning) {
                for ((k, v) in cached.drmHeaders) {
                    reqBuilder.header(k, v)
                }
            }
            val body = requestBody.toRequestBody("application/octet-stream".toMediaType())
            reqBuilder.post(body)
            client.newCall(reqBuilder.build()).execute().use { resp ->
                DrmHttpResponse(httpCode = resp.code, body = resp.body.bytes())
            }
        }
    }

    override suspend fun endSession(playbackSessionId: String) {
        sessions.remove(playbackSessionId)
    }

    // --- XrPluginSessionDelegate (called synchronously from XrPlayerSessionService Binder thread) ---

    override fun fetchPlanForClient(clientToken: IBinder, playbackSessionId: String): Pair<Int, PluginPlaybackPlan?> {
        if (appLockObserver.lockState.value == AppLockManager.LockState.LOCKED) {
            return XrPluginBinderStatus.STATUS_LOCKED to null
        }
        val cached = sessions[playbackSessionId] ?: return XrPluginBinderStatus.STATUS_SESSION_NOT_FOUND to null
        cached.attachedClientToken = clientToken
        return XrPluginBinderStatus.STATUS_OK to cached.plan
    }

    override fun resolveItemForClient(
        clientToken: IBinder,
        pluginId: String,
        videoUrl: String,
        itemId: String,
    ): Pair<Int, PreparedPluginSession?> {
        if (appLockObserver.lockState.value == AppLockManager.LockState.LOCKED) {
            return XrPluginBinderStatus.STATUS_LOCKED to null
        }
        val res = runBlocking(Dispatchers.IO) { resolveNextItem(pluginId, videoUrl, itemId) }
        return res.fold(
            onSuccess = { prepared ->
                // Leave attachedClientToken = null (PENDING_ATTACH 15 s grace) so mixed-DRM self-relaunch survives DeathRecipient!
                XrPluginBinderStatus.STATUS_OK to prepared
            },
            onFailure = { err -> mapErrorToStatus(err) to null },
        )
    }

    override fun tickTracker(clientToken: IBinder, playbackSessionId: String, positionSeconds: Long): Int {
        if (appLockObserver.lockState.value == AppLockManager.LockState.LOCKED) {
            return XrPluginBinderStatus.STATUS_LOCKED
        }
        runBlocking(Dispatchers.IO) { tickPlaybackTracker(playbackSessionId, positionSeconds) }
        return XrPluginBinderStatus.STATUS_OK
    }

    override fun refreshStreamForClient(
        clientToken: IBinder,
        playbackSessionId: String,
        failedUrl: String,
        httpCode: Int,
    ): Pair<Int, PluginPlaybackPlan?> {
        if (appLockObserver.lockState.value == AppLockManager.LockState.LOCKED) {
            return XrPluginBinderStatus.STATUS_LOCKED to null
        }
        val res = runBlocking(Dispatchers.IO) { refreshStream(playbackSessionId, failedUrl, httpCode) }
        return res.fold(
            onSuccess = { plan -> XrPluginBinderStatus.STATUS_OK to plan },
            onFailure = { err -> mapErrorToStatus(err) to null },
        )
    }

    override fun endSession(clientToken: IBinder, playbackSessionId: String): Int {
        sessions.remove(playbackSessionId)
        return XrPluginBinderStatus.STATUS_OK
    }

    override fun executeWidevineDrm(
        clientToken: IBinder,
        playbackSessionId: String,
        isProvisioning: Boolean,
        url: String,
        requestBody: ByteArray,
    ): Triple<Int, Int, ByteArray> {
        val res = runBlocking(Dispatchers.IO) { executeWidevineDrm(playbackSessionId, isProvisioning, url, requestBody) }
        return res.fold(
            onSuccess = { drm -> Triple(XrPluginBinderStatus.STATUS_OK, drm.httpCode, drm.body) },
            onFailure = { err -> Triple(mapErrorToStatus(err), 0, ByteArray(0)) },
        )
    }

    override fun revokeClientSessions(clientToken: IBinder) {
        // Only revoke sessions explicitly attached to the dying clientToken — never PENDING_ATTACH relaunch sessions!
        sessions.entries.removeIf { it.value.attachedClientToken === clientToken }
    }

    override fun revokeAllSessions() {
        sessions.clear()
    }

    private fun reapExpiredPendingSessions() {
        val now = System.currentTimeMillis()
        sessions.entries.removeIf { (_, s) ->
            s.attachedClientToken == null && (now - s.createdAtMs) > PENDING_ATTACH_TTL_MS
        }
    }

    private fun mapErrorToStatus(err: Throwable): Int {
        val code = (err as? PluginRuntimeException)?.code ?: return XrPluginBinderStatus.STATUS_PLUGIN_ERROR
        return when (code) {
            PluginErrorCode.AUTH_LOCKED -> XrPluginBinderStatus.STATUS_LOCKED
            PluginErrorCode.LOGIN_REQUIRED,
            PluginErrorCode.CAPTCHA_REQUIRED -> XrPluginBinderStatus.STATUS_INTERACTION_REQUIRED
            PluginErrorCode.JS_TIMEOUT -> XrPluginBinderStatus.STATUS_TIMEOUT
            PluginErrorCode.SSRF_BLOCKED,
            PluginErrorCode.ALLOW_URL_DENIED,
            PluginErrorCode.DRM_LICENSE_FAILED -> XrPluginBinderStatus.STATUS_HTTP_ERROR
            else -> XrPluginBinderStatus.STATUS_PLUGIN_ERROR
        }
    }

    companion object {
        const val PENDING_ATTACH_TTL_MS = 15_000L
        const val REFRESH_COOLDOWN_MS = 60_000L
    }
}
