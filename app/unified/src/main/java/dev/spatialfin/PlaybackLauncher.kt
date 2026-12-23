package dev.spatialfin

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import dev.jdtech.jellyfin.models.SpatialFinItem
import dev.jdtech.jellyfin.player.xr.MultitaskPlayerActivity
import dev.jdtech.jellyfin.player.xr.XrPlayerActivity
import dev.jdtech.jellyfin.plugins.contract.PluginPlaybackSessionGateway
import dev.jdtech.jellyfin.plugins.contract.UniversalMediaItem
import dev.jdtech.jellyfin.presentation.player.PlayRequest
import dev.spatialfin.fcast.session.CastSessionManager
import dev.spatialfin.fcast.session.LocalFCastSession
import dev.spatialfin.fcast.session.launchPlayback
import dev.spatialfin.unified.EmbeddedHostMode
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface PlaybackLauncherPluginEntryPoint {
    fun pluginPlaybackSessionGateway(): PluginPlaybackSessionGateway
}

/**
 * The app-side implementation of the [PlayRequest] seam. Browse screens emit a
 * [PlayRequest]; this maps it to the right `:player:xr` Activity intent and FCast
 * routing. Keeping it here means the screens (and the feature modules they will
 * move into) never reference `XrPlayerActivity` / `MultitaskPlayerActivity` /
 * the FCast session launcher directly.
 *
 * The logic below was lifted verbatim from the per-screen play handlers
 * (Movie/Episode/Show/Season/Home + Local/Network video) so playback behavior —
 * immersive-vs-multitask, stereo/projection extras, FCast Split-A/V routing,
 * resume position — is unchanged.
 */
@Composable
fun rememberPlaybackLauncher(
    onPrepareMultitaskLaunch: (() -> Unit)? = null,
): (PlayRequest) -> Unit {
    val context = LocalContext.current
    val fcastSession = LocalFCastSession.current
    val scope = rememberCoroutineScope()
    val latestPrepareMultitask = rememberUpdatedState(onPrepareMultitaskLaunch)
    return remember(context, fcastSession, scope) {
        { request ->
            launchPlayRequest(
                context = context,
                fcastSession = fcastSession,
                scope = scope,
                request = request,
                onPrepareMultitaskLaunch = { latestPrepareMultitask.value?.invoke() },
            )
        }
    }
}

internal fun launchPlayRequest(
    context: Context,
    fcastSession: CastSessionManager?,
    scope: CoroutineScope,
    request: PlayRequest,
    onPrepareMultitaskLaunch: (() -> Unit)? = null,
) {
    val embedded = EmbeddedHostMode.isActive(context)
    if (embedded && request is PlayRequest.LibraryItem && request.openSyncPlayDialogOnStart) {
        Toast.makeText(context, R.string.embedded_syncplay_unavailable, Toast.LENGTH_LONG).show()
        return
    }
    val effectivePrepareMultitask = if (embedded) null else onPrepareMultitaskLaunch
    val effectiveRequest = if (embedded) request.asNonImmersive() else request

    when (effectiveRequest) {
        is PlayRequest.LibraryItem ->
            launchLibraryItem(
                context = context,
                fcastSession = fcastSession,
                scope = scope,
                request = effectiveRequest,
                onPrepareMultitaskLaunch = effectivePrepareMultitask,
            )
        is PlayRequest.LocalMedia -> {
            val intent = if (effectiveRequest.immersive) {
                XrPlayerActivity.createIntentForLocalMedia(
                    context = context,
                    mediaStoreId = effectiveRequest.mediaStoreId,
                    startFromBeginning = effectiveRequest.startFromBeginning,
                    stereoMode = effectiveRequest.stereoMode,
                    projection = effectiveRequest.projection ?: "flat",
                )
            } else {
                effectivePrepareMultitask?.invoke()
                MultitaskPlayerActivity.createIntentForLocalMedia(
                    context = context,
                    mediaStoreId = effectiveRequest.mediaStoreId,
                    startFromBeginning = effectiveRequest.startFromBeginning,
                )
            }
            context.startActivity(intent)
        }
        is PlayRequest.NetworkMedia -> {
            val intent = if (effectiveRequest.immersive) {
                XrPlayerActivity.createIntentForNetworkMedia(
                    context = context,
                    networkVideoId = effectiveRequest.networkVideoId,
                    startFromBeginning = effectiveRequest.startFromBeginning,
                    stereoMode = effectiveRequest.stereoMode,
                    projection = effectiveRequest.projection ?: "flat",
                )
            } else {
                effectivePrepareMultitask?.invoke()
                MultitaskPlayerActivity.createIntentForNetworkMedia(
                    context = context,
                    networkVideoId = effectiveRequest.networkVideoId,
                    startFromBeginning = effectiveRequest.startFromBeginning,
                )
            }
            context.startActivity(intent)
        }
        is PlayRequest.UniversalMedia -> {
            launchUniversalMedia(
                context = context,
                scope = scope,
                pluginId = effectiveRequest.pluginId,
                itemId = effectiveRequest.id,
                videoUrl = effectiveRequest.videoUrl,
                title = effectiveRequest.name,
                stereoMode = effectiveRequest.stereoMode,
                projection = effectiveRequest.projection,
                queueItems = effectiveRequest.queueItems,
                playbackSessionId = effectiveRequest.playbackSessionId,
                isDrmProtected = effectiveRequest.isDrmProtected,
                isAudioOnly = effectiveRequest.isAudioOnly,
                onPrepareMultitaskLaunch = effectivePrepareMultitask,
            )
        }
        is PlayRequest.UriMedia -> {
            val intent = if (effectiveRequest.immersive) {
                XrPlayerActivity.createIntentForUri(
                    context = context,
                    uri = effectiveRequest.uri,
                    title = effectiveRequest.title,
                    startFromBeginning = effectiveRequest.startFromBeginning,
                    stereoMode = effectiveRequest.stereoMode,
                    projection = effectiveRequest.projection ?: "flat",
                )
            } else {
                effectivePrepareMultitask?.invoke()
                MultitaskPlayerActivity.createIntentForUri(
                    context = context,
                    uri = effectiveRequest.uri,
                    title = effectiveRequest.title,
                    startFromBeginning = effectiveRequest.startFromBeginning,
                )
            }
            context.startActivity(intent)
        }
    }
}

internal fun launchUniversalMedia(
    context: Context,
    pluginId: String,
    itemId: String,
    videoUrl: String,
    title: String,
    stereoMode: String? = null,
    projection: String? = null,
    scope: CoroutineScope? = null,
    queueItems: List<UniversalMediaItem> = emptyList(),
    playbackSessionId: String? = null,
    isDrmProtected: Boolean = false,
    isAudioOnly: Boolean = false,
    onPrepareMultitaskLaunch: (() -> Unit)? = null,
) {
    if (EmbeddedHostMode.isActive(context)) {
        onPrepareMultitaskLaunch?.invoke()
        val intent = MultitaskPlayerActivity.createIntentForUniversalMedia(
            context = context,
            pluginId = pluginId,
            itemId = itemId,
            videoUrl = videoUrl,
            title = title,
            playbackSessionId = playbackSessionId,
            isDrmProtected = isDrmProtected,
            isAudioOnly = isAudioOnly,
        )
        context.startActivity(intent)
        return
    }

    // XR Full Space: pre-resolve in :main so XrPlayerActivity receives playbackSessionId,
    // isDrmProtected (for SurfaceProtection.PROTECTED upfront), and projection/stereo before launch.
    if (playbackSessionId == null && scope != null) {
        val gateway = runCatching {
            EntryPointAccessors.fromApplication(
                context.applicationContext,
                PlaybackLauncherPluginEntryPoint::class.java,
            ).pluginPlaybackSessionGateway()
        }.getOrNull()
        if (gateway != null) {
            scope.launch {
                val prepared = gateway.preparePlayback(
                    pluginId = pluginId,
                    videoUrl = videoUrl,
                    itemId = itemId,
                    queueItems = queueItems,
                ).getOrElse { err ->
                    Toast.makeText(
                        context,
                        err.message ?: "Unable to resolve plugin stream",
                        Toast.LENGTH_LONG,
                    ).show()
                    return@launch
                }
                val intent = XrPlayerActivity.createIntentForUniversalMedia(
                    context = context,
                    pluginId = prepared.pluginId,
                    itemId = itemId,
                    videoUrl = prepared.videoUrl,
                    title = prepared.title.ifBlank { title },
                    stereoMode = prepared.stereoMode ?: stereoMode,
                    projection = prepared.projection ?: projection,
                    playbackSessionId = prepared.playbackSessionId,
                    isDrmProtected = prepared.isDrmProtected,
                    isAudioOnly = prepared.isAudioOnly,
                )
                dev.jdtech.jellyfin.core.util.XrPlayerSessionClient.notifyPendingLaunch(intent)
                context.startActivity(intent)
            }
            return
        }
    }

    val intent = XrPlayerActivity.createIntentForUniversalMedia(
        context = context,
        pluginId = pluginId,
        itemId = itemId,
        videoUrl = videoUrl,
        title = title,
        stereoMode = stereoMode,
        projection = projection,
        playbackSessionId = playbackSessionId,
        isDrmProtected = isDrmProtected,
        isAudioOnly = isAudioOnly,
    )
    dev.jdtech.jellyfin.core.util.XrPlayerSessionClient.notifyPendingLaunch(intent)
    context.startActivity(intent)
}

internal fun launchVoiceItem(
    context: Context,
    fcastSession: CastSessionManager,
    scope: CoroutineScope,
    item: SpatialFinItem,
): Boolean {
    val embedded = EmbeddedHostMode.isActive(context)
    return launchPlayback(
        context = context,
        sessionManager = fcastSession,
        scope = scope,
        item = item,
        allowSplitAv = !embedded,
        splitAvIntentBuilder = {
            if (embedded) {
                null
            } else {
                XrPlayerActivity.createIntentForItem(
                    context,
                    item,
                    splitAvVideoRole = true,
                )
            }
        },
        intentBuilder = {
            if (embedded) {
                MultitaskPlayerActivity.createIntentForItem(context, item)
            } else {
                XrPlayerActivity.createIntentForItem(context, item)
            }
        },
    )
}

internal fun PlayRequest.asNonImmersive(): PlayRequest = when (this) {
    is PlayRequest.LibraryItem -> copy(immersive = false)
    is PlayRequest.LocalMedia -> copy(immersive = false)
    is PlayRequest.NetworkMedia -> copy(immersive = false)
    is PlayRequest.UriMedia -> copy(immersive = false)
    is PlayRequest.UniversalMedia -> this
}

private fun launchLibraryItem(
    context: Context,
    fcastSession: CastSessionManager?,
    scope: CoroutineScope,
    request: PlayRequest.LibraryItem,
    onPrepareMultitaskLaunch: (() -> Unit)? = null,
) {
    val targetActivity = if (request.immersive) {
        XrPlayerActivity::class.java
    } else {
        MultitaskPlayerActivity::class.java
    }

    val buildLocalIntent: () -> Intent = {
        val intent = if (request.openSyncPlayDialogOnStart) {
            // Watch-party path: always immersive, no FCast routing.
            XrPlayerActivity.createIntent(
                context = context,
                itemId = request.itemId,
                itemKind = request.itemKind,
                startFromBeginning = request.startFromBeginning,
                stereoMode = request.stereoMode,
                projection = request.projection ?: "flat",
                openSyncPlayDialogOnStart = true,
            )
        } else {
            if (!request.immersive) {
                onPrepareMultitaskLaunch?.invoke()
            }
            Intent(context, targetActivity).apply {
                putExtra("itemId", request.itemId.toString())
                putExtra("itemKind", request.itemKind)
                putExtra("startFromBeginning", request.startFromBeginning)
                request.mediaSourceIndex?.let { putExtra("mediaSourceIndex", it) }
                request.maxBitrate?.let { putExtra("maxBitrate", it) }
                request.audioStreamIndex?.let { putExtra("audioStreamIndex", it) }
                request.subtitleStreamIndex?.let { putExtra("subtitleStreamIndex", it) }
                if (request.subtitlesDisabled) putExtra("subtitlesDisabled", true)
                if (request.immersive) {
                    putExtra("stereoMode", request.stereoMode)
                    request.projection?.let { putExtra("projection", it) }
                }
            }
        }
        dev.jdtech.jellyfin.core.util.XrPlayerSessionClient.notifyPendingLaunch(intent)
        intent
    }

    val item = request.item
    if (request.allowFcastRouting && fcastSession != null && item != null) {
        val resumeMs = request.resumePositionMs
        // Spec 1: XR Home Space (MultitaskPlayerActivity, !request.immersive) is excluded from
        // Split A/V v1; only immersive XR Full Space launches route through Split A/V.
        val allowSplitAv = request.immersive
        launchPlayback(
            context = context,
            sessionManager = fcastSession,
            scope = scope,
            item = item,
            startPositionMs = resumeMs?.takeIf { it > 0 },
            mediaSourceIndex = request.mediaSourceIndex,
            audioStreamIndex = request.audioStreamIndex,
            formFactor = "xr_full_space",
            allowSplitAv = allowSplitAv,
            splitAvIntentBuilder = {
                if (!allowSplitAv) {
                    null
                } else {
                    XrPlayerActivity.createIntent(
                        context = context,
                        itemId = request.itemId,
                        itemKind = request.itemKind,
                        startFromBeginning = request.startFromBeginning,
                        stereoMode = request.stereoMode,
                        projection = request.projection ?: "flat",
                        mediaSourceIndex = request.mediaSourceIndex,
                        audioStreamIndex = request.audioStreamIndex,
                        subtitleStreamIndex = request.subtitleStreamIndex,
                        subtitlesDisabled = request.subtitlesDisabled,
                        maxBitrate = request.maxBitrate,
                        splitAvVideoRole = true,
                    )
                }
            },
            splitAvIntentBuilderForPlan = if (!allowSplitAv) {
                null
            } else {
                { plan ->
                    XrPlayerActivity.createIntent(
                        context = context,
                        itemId = request.itemId,
                        itemKind = request.itemKind,
                        startFromBeginning = request.startFromBeginning,
                        stereoMode = request.stereoMode,
                        projection = request.projection ?: "flat",
                        mediaSourceIndex = plan.mediaSourceIndex ?: request.mediaSourceIndex,
                        audioStreamIndex = plan.audioStreamIndex ?: request.audioStreamIndex,
                        subtitleStreamIndex = request.subtitleStreamIndex,
                        subtitlesDisabled = request.subtitlesDisabled,
                        maxBitrate = request.maxBitrate,
                        splitAvVideoRole = true,
                        holdAtStart = plan.holdAtStart,
                    )
                }
            },
            intentBuilder = buildLocalIntent,
        )
    } else {
        val localIntent = buildLocalIntent()
        context.startActivity(localIntent)
    }
}

/** Watch/remote launch while the browse activity is visible; no player must already be running. */
internal suspend fun launchWearLibraryItem(
    context: Context,
    repository: dev.jdtech.jellyfin.repository.JellyfinRepository,
    deviceClass: dev.spatialfin.unified.DeviceClass,
    itemId: String,
    positionMs: Long,
    canLaunch: () -> Boolean,
): String {
    check(canLaunch()) { "Open and unlock SpatialFin on the target device" }
    val item = repository.getItem(java.util.UUID.fromString(itemId)) ?: error("Item not found")
    check(canLaunch()) { "Open and unlock SpatialFin on the target device" }
    val intent = when (deviceClass) {
        dev.spatialfin.unified.DeviceClass.XR ->
            if (EmbeddedHostMode.isActive(context)) {
                MultitaskPlayerActivity.createIntentForItem(context, item)
            } else {
                XrPlayerActivity.createIntentForItem(context, item)
            }
        dev.spatialfin.unified.DeviceClass.TV -> dev.jdtech.jellyfin.player.tv.TvPlayerActivity.createIntentForSpatialItem(context, item, startPositionMs = positionMs.takeIf { it > 0 })
        dev.spatialfin.unified.DeviceClass.PHONE -> dev.jdtech.jellyfin.player.beam.BeamPlayerActivity.createIntentForSpatialItem(
            context, item, startPositionMs = positionMs.takeIf { it > 0 })
    } ?: error("This item cannot be played on the target")
    dev.jdtech.jellyfin.core.util.XrPlayerSessionClient.notifyPendingLaunch(intent)
    context.startActivity(intent)
    return "Opening ${item.name}"
}
