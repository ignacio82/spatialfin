package dev.jdtech.jellyfin.player.beam

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import dev.jdtech.jellyfin.player.beam.glasses.GlassesRenderTier
import dev.jdtech.jellyfin.player.beam.voice.BeamVoiceState
import dev.jdtech.jellyfin.player.core.StereoModeDetector
import dev.jdtech.jellyfin.player.core.splitav.TheaterSessionSnapshot
import dev.jdtech.jellyfin.player.core.subtitles.LibassRenderer
import dev.jdtech.jellyfin.player.core.sync.AudioSubtitleSyncController
import dev.jdtech.jellyfin.player.local.presentation.PlaybackStatsSnapshot
import dev.spatialfin.unified.SelectedExternalDisplay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import java.lang.ref.WeakReference

/**
 * Snapshot of all reactive UI/playback parameters rendered inside [BeamGlassesDisplayActivity]
 * on an external DisplayPort display (`canHostTasks = true`).
 */
data class BeamGlassesProjectionState(
    val displayProfile: SelectedExternalDisplay,
    val renderTier: GlassesRenderTier,
    val virtualScale: Float,
    val isFullSbs: Boolean,
    val stereoLayout: StereoModeDetector.StereoLayout,
    val stereoSubtitleDepthStep: Int,
    val videoWidth: Int,
    val videoHeight: Int,
    val pixelWidthHeightRatio: Float,
    val currentFrameRate: Float,
    val subtitleTextColor: Int,
    val subtitleBackgroundColor: Int,
    val subtitleSizeSp: Float,
    val xrSubtitleSizePx: Int,
    val useLibass: Boolean,
    val visualSubtitlesEnabled: Boolean,
    val subtitleOffsetMs: Long,
    val firstFrameRendered: Boolean,
    val isPlaying: Boolean,
    val isBuffering: Boolean,
    val hasPhoneModalOpen: Boolean,
    val title: String,
    val subtitle: String?,
    val logoUri: String?,
    val positionMs: Long,
    val durationMs: Long,
    val playbackErrorMessage: String?,
    val scrubToastText: String?,
    val transientNoticeText: String?,
    val voiceState: BeamVoiceState,
    val partialTranscript: String,
    val voiceFeedback: String?,
    val voiceMicLevel: Float,
    val statsSnapshot: PlaybackStatsSnapshot?,
    val theaterSnapshot: TheaterSessionSnapshot?,
)

/**
 * In-process active external-glasses session shared between [BeamPlayerActivity] (phone controls),
 * [BeamGlassesDisplayActivity] (dedicated fullscreen video Activity on the external DisplayPort
 * display), and [BeamGlassesPlaybackService] (foreground `mediaPlayback` service + `PARTIAL_WAKE_LOCK`).
 *
 * Keeping the video rendering Activity on the external display's own task (`displayGroupId != 0`)
 * lets Android's Multi-Resume keep video, audio, and subtitles playing uninterrupted on the glasses
 * both when the user switches to other apps on the phone and when the user locks the phone screen.
 */
@UnstableApi
class ActiveGlassesSession(
    val sessionId: Long,
    val targetDisplayId: Int,
    val player: Player,
    val libassRenderer: LibassRenderer?,
    val syncController: AudioSubtitleSyncController,
    val onRequestStopFromService: () -> Unit,
    val onExternalDisplayDetached: () -> Unit,
)

@UnstableApi
object BeamGlassesExternalSession {
    private val _activeSession = MutableStateFlow<ActiveGlassesSession?>(null)
    val activeSession: StateFlow<ActiveGlassesSession?> = _activeSession.asStateFlow()

    private val _projectionState = MutableStateFlow<BeamGlassesProjectionState?>(null)
    val projectionState: StateFlow<BeamGlassesProjectionState?> = _projectionState.asStateFlow()

    private val _displayActivityVisible = MutableStateFlow(false)
    val displayActivityVisible: StateFlow<Boolean> = _displayActivityVisible.asStateFlow()

    @Volatile
    private var displayActivityRef: WeakReference<BeamGlassesDisplayActivity>? = null

    @Volatile
    private var pausedByOcclusion: Boolean = false

    @Volatile
    private var nextSessionId: Long = 1L

    fun isActive(): Boolean = _activeSession.value != null

    fun isActiveForDisplay(displayId: Int): Boolean =
        _activeSession.value?.targetDisplayId == displayId

    fun isDisplayActivityVisible(): Boolean = _displayActivityVisible.value

    fun wasPausedByOcclusion(): Boolean = pausedByOcclusion

    fun setPausedByOcclusion(paused: Boolean) {
        pausedByOcclusion = paused
    }

    fun startOrUpdateSession(
        targetDisplayId: Int,
        player: Player,
        libassRenderer: LibassRenderer?,
        syncController: AudioSubtitleSyncController,
        onRequestStopFromService: () -> Unit,
        onExternalDisplayDetached: () -> Unit,
    ): ActiveGlassesSession {
        val existing = _activeSession.value
        if (existing != null &&
            existing.targetDisplayId == targetDisplayId &&
            existing.player === player &&
            existing.libassRenderer === libassRenderer
        ) {
            return existing
        }
        val created = ActiveGlassesSession(
            sessionId = nextSessionId++,
            targetDisplayId = targetDisplayId,
            player = player,
            libassRenderer = libassRenderer,
            syncController = syncController,
            onRequestStopFromService = onRequestStopFromService,
            onExternalDisplayDetached = onExternalDisplayDetached,
        )
        _activeSession.value = created
        return created
    }

    fun updateProjectionState(state: BeamGlassesProjectionState) {
        _projectionState.value = state
    }

    fun registerDisplayActivity(activity: BeamGlassesDisplayActivity) {
        displayActivityRef = WeakReference(activity)
    }

    fun setDisplayActivityVisible(activity: BeamGlassesDisplayActivity, visible: Boolean) {
        val current = displayActivityRef?.get()
        if (visible) {
            displayActivityRef = WeakReference(activity)
            _displayActivityVisible.value = true
        } else if (current == null || current === activity) {
            _displayActivityVisible.value = false
        }
    }

    fun unregisterDisplayActivity(activity: BeamGlassesDisplayActivity) {
        if (displayActivityRef?.get() === activity) {
            displayActivityRef = null
            _displayActivityVisible.value = false
        }
    }

    fun bringDisplayActivityToFront(context: Context): Boolean {
        val session = _activeSession.value ?: return false
        return runCatching {
            val launchIntent = BeamGlassesDisplayActivity.createLaunchIntent(context)
            val options = android.app.ActivityOptions.makeBasic()
                .setLaunchDisplayId(session.targetDisplayId)
            context.startActivity(launchIntent, options.toBundle())
            true
        }.onFailure { err ->
            Timber.w(
                err,
                "GLASSES_DISPLAY failed to bring BeamGlassesDisplayActivity to front on displayId=%d",
                session.targetDisplayId,
            )
        }.getOrDefault(false)
    }

    fun clearSession(sessionId: Long? = null, closeDisplayActivity: Boolean = true) {
        val current = _activeSession.value
        if (sessionId != null && current != null && current.sessionId != sessionId) {
            return
        }
        _activeSession.value = null
        _projectionState.value = null
        _displayActivityVisible.value = false
        pausedByOcclusion = false
        if (closeDisplayActivity) {
            val activity = displayActivityRef?.get()
            displayActivityRef = null
            if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
                runCatching { activity.finishAndRemoveTask() }
                    .onFailure { runCatching { activity.finish() } }
            }
        }
    }

    /**
     * Checks public Android API [ActivityManager.isActivityStartAllowedOnDisplay] to decide whether
     * [displayId] can host a real multi-display Activity ([BeamGlassesDisplayActivity]) so playback
     * survives app switching and screen locking on the phone.
     */
    fun canHostExternalDisplayActivity(context: Context, displayId: Int): Boolean {
        val am = context.getSystemService(ActivityManager::class.java) ?: return false
        val probeIntent = Intent(context, BeamGlassesDisplayActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            am.isActivityStartAllowedOnDisplay(context, displayId, probeIntent)
        }.onFailure { err ->
            Timber.w(err, "GLASSES_DISPLAY isActivityStartAllowedOnDisplay failed displayId=%d", displayId)
        }.getOrDefault(false)
    }
}
