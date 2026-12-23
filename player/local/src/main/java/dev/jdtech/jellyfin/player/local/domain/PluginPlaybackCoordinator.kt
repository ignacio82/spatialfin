package dev.jdtech.jellyfin.player.local.domain

import android.media.MediaDrm
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.drm.DrmSession
import androidx.media3.exoplayer.source.MediaSource
import dev.jdtech.jellyfin.player.core.domain.models.ExternalSubtitle
import dev.jdtech.jellyfin.player.core.domain.models.PlayerChapter
import dev.jdtech.jellyfin.player.core.domain.models.PlayerContentSource
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import dev.jdtech.jellyfin.player.core.external.PluginMediaSourceFactory
import dev.jdtech.jellyfin.plugins.contract.PluginErrorCode
import dev.jdtech.jellyfin.plugins.contract.PluginPlaybackPlan
import dev.jdtech.jellyfin.plugins.contract.PluginPlaybackSessionGateway
import dev.jdtech.jellyfin.plugins.contract.PluginRuntimeException
import dev.jdtech.jellyfin.plugins.contract.PreparedPluginSession
import dev.jdtech.jellyfin.plugins.contract.UniversalMediaItem
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Owns active universal plugin playback state inside [dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel]:
 * - Fetches pre-resolved plans (XR) or prepares plans on demand (Phone/Beam/TV/Multitask).
 * - Builds Media3 [MediaSource]s via [PluginMediaSourceFactory].
 * - Supports non-range UnMux variant switching (video/audio), single-shot 403/410 stream-expiry
 *   refresh (1 per 60 s), automatic Widevine L1 -> L3 retry, queue next/prev navigation with
 *   mixed-DRM detection, and periodic `PlaybackTracker` ticks.
 */
@UnstableApi
class PluginPlaybackCoordinator(
    private val gateway: PluginPlaybackSessionGateway,
) {
    private val mediaSourceFactory = PluginMediaSourceFactory(gateway)

    @Volatile
    var activePlan: PluginPlaybackPlan? = null
        private set

    @Volatile
    var activeSessionId: String? = null
        private set

    var selectedVideoIndex: Int = 0
        private set

    var selectedAudioIndex: Int = 0
        private set

    var isUnMuxSwitchable: Boolean = false
        private set

    var forceWidevineL3: Boolean = false
        private set

    private var lastStreamRefreshAtMs: Long = 0L
    private var queueItems: List<UniversalMediaItem> = emptyList()
    private var queueIndex: Int = -1
    private var trackerJob: Job? = null

    data class LoadedUniversalSession(
        val plan: PluginPlaybackPlan,
        val playerItem: PlayerItem,
        val builtSource: PluginMediaSourceFactory.BuiltMediaSource,
    )

    sealed interface ErrorRecoveryResult {
        data class RebuildAndSeek(
            val plan: PluginPlaybackPlan,
            val builtSource: PluginMediaSourceFactory.BuiltMediaSource,
            val reason: String,
        ) : ErrorRecoveryResult

        data object NotHandled : ErrorRecoveryResult
    }

    sealed interface QueueStepResult {
        data class ReadyInPlace(val loaded: LoadedUniversalSession) : QueueStepResult
        data class RequiresDrmRelaunch(val prepared: PreparedPluginSession) : QueueStepResult
        data class RequiresInteraction(
            val pluginId: String,
            val videoUrl: String,
            val itemId: String,
            val title: String,
        ) : QueueStepResult
        data object NoAdjacentItem : QueueStepResult
        data class Failed(val error: Throwable) : QueueStepResult
    }

    suspend fun load(
        pluginId: String,
        itemId: String,
        videoUrl: String,
        playbackSessionId: String?,
        queue: List<UniversalMediaItem>,
        activeLibass: Boolean,
    ): Result<LoadedUniversalSession> {
        val plan = if (!playbackSessionId.isNullOrBlank()) {
            gateway.fetchPlan(playbackSessionId).getOrElse { return Result.failure(it) }
        } else {
            val prepared = gateway.preparePlayback(
                pluginId = pluginId,
                videoUrl = videoUrl,
                itemId = itemId,
                queueItems = queue,
            ).getOrElse { return Result.failure(it) }
            prepared.plan ?: gateway.fetchPlan(prepared.playbackSessionId).getOrElse { return Result.failure(it) }
        }

        val effectiveQueue = if (queue.isNotEmpty()) queue else plan.queueItems
        val idx = effectiveQueue.indexOfFirst { it.videoUrl == plan.videoUrl || it.id == itemId }
        queueItems = effectiveQueue
        queueIndex = idx

        return activatePlan(plan, activeLibass, resetL3 = true)
    }

    private fun activatePlan(
        plan: PluginPlaybackPlan,
        activeLibass: Boolean,
        resetL3: Boolean,
    ): Result<LoadedUniversalSession> = runCatching {
        activePlan = plan
        activeSessionId = plan.playbackSessionId
        selectedVideoIndex = 0
        selectedAudioIndex = 0
        if (resetL3) {
            forceWidevineL3 = false
            lastStreamRefreshAtMs = 0L
        }
        val built = mediaSourceFactory.build(
            plan = plan,
            activeLibass = activeLibass,
            selectedVideoIndex = selectedVideoIndex,
            selectedAudioIndex = selectedAudioIndex,
            forceWidevineL3 = forceWidevineL3,
        )
        isUnMuxSwitchable = built.isUnMuxVariantSwitchable
        LoadedUniversalSession(
            plan = plan,
            playerItem = toPlayerItem(plan),
            builtSource = built,
        )
    }

    fun selectVariant(
        videoIndex: Int = selectedVideoIndex,
        audioIndex: Int = selectedAudioIndex,
        activeLibass: Boolean,
    ): Result<PluginMediaSourceFactory.BuiltMediaSource> = runCatching {
        val plan = activePlan ?: throw PluginRuntimeException(PluginErrorCode.RESOLVE_EMPTY, "No active plugin plan")
        selectedVideoIndex = videoIndex.coerceIn(0, (plan.videoSources.size - 1).coerceAtLeast(0))
        selectedAudioIndex = audioIndex.coerceIn(0, (plan.audioSources.size - 1).coerceAtLeast(0))
        val built = mediaSourceFactory.build(
            plan = plan,
            activeLibass = activeLibass,
            selectedVideoIndex = selectedVideoIndex,
            selectedAudioIndex = selectedAudioIndex,
            forceWidevineL3 = forceWidevineL3,
        )
        isUnMuxSwitchable = built.isUnMuxVariantSwitchable
        built
    }

    suspend fun maybeRecoverFromError(
        error: PlaybackException,
        activeLibass: Boolean,
    ): ErrorRecoveryResult {
        val plan = activePlan ?: return ErrorRecoveryResult.NotHandled
        val sessionId = activeSessionId ?: return ErrorRecoveryResult.NotHandled
        val causes = generateSequence<Throwable>(error) { it.cause }.toList()

        // 1. Widevine L1 -> L3 automatic retry
        val isDrmError = error.errorCode in PlaybackException.ERROR_CODE_DRM_UNSPECIFIED..PlaybackException.ERROR_CODE_DRM_LICENSE_EXPIRED ||
            causes.any { it is MediaDrm.MediaDrmStateException || it is DrmSession.DrmSessionException }
        if (isDrmError && plan.isDrmProtected && !forceWidevineL3) {
            Timber.w(error, "PluginPlaybackCoordinator: Widevine L1 failure; retrying with L3 securityLevel")
            forceWidevineL3 = true
            val rebuilt = runCatching {
                mediaSourceFactory.build(
                    plan = plan,
                    activeLibass = activeLibass,
                    selectedVideoIndex = selectedVideoIndex,
                    selectedAudioIndex = selectedAudioIndex,
                    forceWidevineL3 = true,
                )
            }.getOrNull()
            if (rebuilt != null) {
                return ErrorRecoveryResult.RebuildAndSeek(plan, rebuilt, "widevine_l3_fallback")
            }
        }

        // 2. Single-shot 403/410 stream-expiry refresh (bounded to 1 per 60 s)
        val badHttp = causes.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
        if (badHttp != null && (badHttp.responseCode == 403 || badHttp.responseCode == 410)) {
            val now = System.currentTimeMillis()
            if (now - lastStreamRefreshAtMs >= STREAM_REFRESH_COOLDOWN_MS) {
                lastStreamRefreshAtMs = now
                val failedUrl = badHttp.dataSpec.uri.toString()
                Timber.i("PluginPlaybackCoordinator: HTTP %d stream expiry; refreshing plan once", badHttp.responseCode)
                val refreshedPlan = gateway.refreshStream(sessionId, failedUrl, badHttp.responseCode).getOrNull()
                if (refreshedPlan != null) {
                    activePlan = refreshedPlan
                    val rebuilt = runCatching {
                        mediaSourceFactory.build(
                            plan = refreshedPlan,
                            activeLibass = activeLibass,
                            selectedVideoIndex = selectedVideoIndex.coerceIn(0, (refreshedPlan.videoSources.size - 1).coerceAtLeast(0)),
                            selectedAudioIndex = selectedAudioIndex.coerceIn(0, (refreshedPlan.audioSources.size - 1).coerceAtLeast(0)),
                            forceWidevineL3 = forceWidevineL3,
                        )
                    }.getOrNull()
                    if (rebuilt != null) {
                        return ErrorRecoveryResult.RebuildAndSeek(refreshedPlan, rebuilt, "stream_expiry_refresh")
                    }
                }
            }
        }

        return ErrorRecoveryResult.NotHandled
    }

    suspend fun stepQueue(
        delta: Int,
        activeLibass: Boolean,
        isXrFullSpaceProcess: Boolean,
    ): QueueStepResult {
        if (queueItems.isEmpty() || queueIndex < 0) return QueueStepResult.NoAdjacentItem
        val targetIndex = queueIndex + delta
        if (targetIndex !in queueItems.indices) return QueueStepResult.NoAdjacentItem
        val target = queueItems[targetIndex]
        val previousDrm = activePlan?.isDrmProtected == true

        val prepared = gateway.resolveNextItem(target.pluginId, target.videoUrl, target.id).getOrElse { err ->
            val code = (err as? PluginRuntimeException)?.code
            if (code == PluginErrorCode.LOGIN_REQUIRED || code == PluginErrorCode.CAPTCHA_REQUIRED) {
                return QueueStepResult.RequiresInteraction(target.pluginId, target.videoUrl, target.id, target.title)
            }
            return QueueStepResult.Failed(err)
        }

        // Mixed-DRM transition in :xrplayer requires SurfaceProtection reconfiguration via clean self-relaunch.
        if (isXrFullSpaceProcess && prepared.isDrmProtected != previousDrm) {
            return QueueStepResult.RequiresDrmRelaunch(prepared)
        }

        val nextPlan = prepared.plan
            ?: gateway.fetchPlan(prepared.playbackSessionId).getOrElse { return QueueStepResult.Failed(it) }
        val prevSessionId = activeSessionId
        queueIndex = targetIndex
        val loaded = activatePlan(nextPlan, activeLibass, resetL3 = true).getOrElse { return QueueStepResult.Failed(it) }
        if (!prevSessionId.isNullOrBlank() && prevSessionId != nextPlan.playbackSessionId) {
            runCatching { gateway.endSession(prevSessionId) }
        }
        return QueueStepResult.ReadyInPlace(loaded)
    }

    fun hasNextInQueue(): Boolean = queueItems.isNotEmpty() && queueIndex >= 0 && queueIndex + 1 < queueItems.size
    fun hasPreviousInQueue(): Boolean = queueItems.isNotEmpty() && queueIndex > 0

    fun startPlaybackTracker(
        scope: CoroutineScope,
        isPlayingProvider: () -> Boolean,
        positionMsProvider: () -> Long,
    ) {
        trackerJob?.cancel()
        val plan = activePlan ?: return
        if (!plan.hasPlaybackTracker) return
        val sessionId = plan.playbackSessionId
        val intervalMs = plan.playbackTrackerIntervalSeconds.coerceIn(5, 60) * 1_000L
        trackerJob = scope.launch {
            while (isActive) {
                delay(intervalMs)
                if (isPlayingProvider()) {
                    val posSec = (positionMsProvider() / 1_000L).coerceAtLeast(0L)
                    runCatching { gateway.tickPlaybackTracker(sessionId, posSec) }
                        .onFailure { Timber.d(it, "PlaybackTracker tick failed") }
                }
            }
        }
    }

    fun stopAndEndSession(scope: CoroutineScope) {
        trackerJob?.cancel()
        trackerJob = null
        val sid = activeSessionId
        activeSessionId = null
        activePlan = null
        if (!sid.isNullOrBlank()) {
            scope.launch {
                runCatching { gateway.endSession(sid) }
            }
        }
    }

    fun toPlayerItem(plan: PluginPlaybackPlan): PlayerItem {
        val primaryUrl = plan.videoSources.firstOrNull()?.url
            ?: plan.audioSources.firstOrNull()?.url
            ?: plan.videoUrl
        return PlayerItem(
            name = plan.title,
            itemId = UUID.nameUUIDFromBytes("universal:${plan.pluginId}:${plan.videoUrl}".toByteArray()),
            mediaSourceId = plan.playbackSessionId,
            playbackPosition = 0L,
            runtimeMs = (plan.durationSeconds * 1_000L).coerceAtLeast(0L),
            mediaSourceUri = primaryUrl,
            externalSubtitles = plan.subtitles.map { sub ->
                ExternalSubtitle(
                    title = sub.name,
                    language = sub.language ?: "und",
                    uri = android.net.Uri.parse(sub.url),
                    mimeType = PluginMediaSourceFactory.normalizeSubtitleMime(sub.format, sub.url),
                )
            },
            chapters = plan.chapters.map { ch ->
                PlayerChapter(startPosition = ch.startMs, name = ch.title)
            },
            backdropImageUri = plan.thumbnailUrl,
            contentSource = PlayerContentSource.UNIVERSAL,
            videoUrl = plan.videoUrl,
            isLive = plan.isLive,
            pluginId = plan.pluginId,
            playbackSessionId = plan.playbackSessionId,
            isDrmProtected = plan.isDrmProtected,
            isAudioOnly = plan.isAudioOnly,
            projection = plan.projection,
            stereoMode = plan.stereoMode,
            pluginAuthor = plan.author,
        )
    }

    companion object {
        private const val STREAM_REFRESH_COOLDOWN_MS = 60_000L
    }
}
