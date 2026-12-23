package dev.jdtech.jellyfin.core.util

import dev.jdtech.jellyfin.plugins.contract.DrmHttpResponse
import dev.jdtech.jellyfin.plugins.contract.PluginErrorCode
import dev.jdtech.jellyfin.plugins.contract.PluginPlaybackPlan
import dev.jdtech.jellyfin.plugins.contract.PluginPlaybackSessionGateway
import dev.jdtech.jellyfin.plugins.contract.PluginRuntimeException
import dev.jdtech.jellyfin.plugins.contract.PreparedPluginSession
import dev.jdtech.jellyfin.plugins.contract.UniversalMediaItem
import dev.jdtech.jellyfin.plugins.contract.XrPluginBinderStatus
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * `:xrplayer`-process implementation of [PluginPlaybackSessionGateway].
 *
 * Proxies all plugin playback resolution, stream refresh, tracker ticks, and Widevine DRM
 * license POSTs over same-UID Binder IPC to `:main`'s [XrPlayerSessionService], so QuickJS
 * runtimes and [dev.jdtech.jellyfin.plugins.runtime.PluginAuthVault] never instantiate in `:xrplayer`.
 */
@Singleton
class XrBinderPluginPlaybackSessionGateway @Inject constructor() : PluginPlaybackSessionGateway {

    override suspend fun preparePlayback(
        pluginId: String,
        videoUrl: String,
        itemId: String,
        queueItems: List<UniversalMediaItem>,
    ): Result<PreparedPluginSession> = resolveNextItem(pluginId, videoUrl, itemId)

    override suspend fun fetchPlan(playbackSessionId: String): Result<PluginPlaybackPlan> =
        withContext(Dispatchers.IO) {
            val (status, plan) = XrPlayerSessionClient.fetchPluginPlaybackPlan(playbackSessionId)
            if (status == XrPluginBinderStatus.STATUS_OK && plan != null) {
                Result.success(plan)
            } else {
                Result.failure(statusToException(status, "Failed to fetch plugin playback plan"))
            }
        }

    override suspend fun resolveNextItem(
        pluginId: String,
        videoUrl: String,
        itemId: String,
    ): Result<PreparedPluginSession> = withContext(Dispatchers.IO) {
        val (status, prepared) = XrPlayerSessionClient.resolvePluginItem(pluginId, videoUrl, itemId)
        if (status == XrPluginBinderStatus.STATUS_OK && prepared != null) {
            Result.success(prepared)
        } else {
            Result.failure(statusToException(status, "Failed to resolve next plugin item", pluginId))
        }
    }

    override suspend fun refreshStream(
        playbackSessionId: String,
        failedUrl: String,
        httpCode: Int,
    ): Result<PluginPlaybackPlan> = withContext(Dispatchers.IO) {
        val (status, plan) = XrPlayerSessionClient.refreshPluginStream(playbackSessionId, failedUrl, httpCode)
        if (status == XrPluginBinderStatus.STATUS_OK && plan != null) {
            Result.success(plan)
        } else {
            Result.failure(statusToException(status, "Failed to refresh expired stream"))
        }
    }

    override suspend fun tickPlaybackTracker(playbackSessionId: String, positionSeconds: Long) {
        withContext(Dispatchers.IO) {
            XrPlayerSessionClient.tickPluginPlaybackTracker(playbackSessionId, positionSeconds)
        }
    }

    override suspend fun executeWidevineDrm(
        playbackSessionId: String,
        isProvisioning: Boolean,
        url: String,
        requestBody: ByteArray,
    ): Result<DrmHttpResponse> = withContext(Dispatchers.IO) {
        val (status, httpCode, body) = XrPlayerSessionClient.executePluginWidevineDrm(
            playbackSessionId = playbackSessionId,
            isProvisioning = isProvisioning,
            url = url,
            requestBody = requestBody,
        )
        if (status == XrPluginBinderStatus.STATUS_OK) {
            Result.success(DrmHttpResponse(httpCode = httpCode, body = body))
        } else {
            Result.failure(statusToException(status, "Widevine DRM license request failed"))
        }
    }

    override suspend fun endSession(playbackSessionId: String) {
        withContext(Dispatchers.IO) {
            XrPlayerSessionClient.endPluginPlaybackSession(playbackSessionId)
        }
    }

    private fun statusToException(
        status: Int,
        fallbackMessage: String,
        pluginId: String? = null,
    ): PluginRuntimeException {
        val code = when (status) {
            XrPluginBinderStatus.STATUS_LOCKED -> PluginErrorCode.AUTH_LOCKED
            XrPluginBinderStatus.STATUS_INTERACTION_REQUIRED -> PluginErrorCode.LOGIN_REQUIRED
            XrPluginBinderStatus.STATUS_TIMEOUT -> PluginErrorCode.JS_TIMEOUT
            XrPluginBinderStatus.STATUS_HTTP_ERROR -> PluginErrorCode.DRM_LICENSE_FAILED
            XrPluginBinderStatus.STATUS_SESSION_NOT_FOUND -> PluginErrorCode.RESOLVE_EMPTY
            else -> PluginErrorCode.JS_EXCEPTION
        }
        val message = when (status) {
            XrPluginBinderStatus.STATUS_LOCKED -> "Unlock SpatialFin to play plugin media"
            XrPluginBinderStatus.STATUS_INTERACTION_REQUIRED -> "Sign in or verification required for this plugin"
            XrPluginBinderStatus.STATUS_TIMEOUT -> "Plugin timed out while resolving stream"
            XrPluginBinderStatus.STATUS_SESSION_NOT_FOUND -> "No playable stream available (this may be an upcoming event or no longer available)"
            else -> "$fallbackMessage (status=$status)"
        }
        return PluginRuntimeException(
            code = code,
            message = message,
            pluginId = pluginId,
        )
    }
}
