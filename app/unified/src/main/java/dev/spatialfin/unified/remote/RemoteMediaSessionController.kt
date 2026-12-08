package dev.spatialfin.unified.remote

import android.content.ComponentName
import android.content.Context
import androidx.annotation.OptIn as AndroidxOptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.jdtech.jellyfin.cast.CastMediaState
import dev.jdtech.jellyfin.data.musicassistant.repository.MaSessionRepository
import dev.jdtech.jellyfin.data.musicassistant.repository.PlaybackPhase
import dev.jdtech.jellyfin.fcast.receiver.FCastInboundSession
import dev.jdtech.jellyfin.player.session.voice.ActivePlayerSessionHolder
import dev.jdtech.jellyfin.remote.RemoteControlSessionCoordinator
import dev.jdtech.jellyfin.sendspin.receiver.SendspinReceiverPlaybackState
import dev.jdtech.jellyfin.sendspin.receiver.SendspinReceiverSession
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.spatialfin.fcast.session.CastSessionManager
import dev.spatialfin.unified.DeviceClass
import dev.spatialfin.unified.applock.AppLockManager
import dev.spatialfin.unified.applock.AppLockObserver
import dev.spatialfin.unified.audio.AudioPlaybackPhase
import dev.spatialfin.unified.audio.Media3JellyfinAudioOutputEngine
import dev.spatialfin.unified.detectDeviceClass
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Pure, testable arbitration policy combining all 6 local active-playing signals.
 *
 * Notice that paused local audio queues do NOT count as active local playback so
 * a paused local queue does not permanently suppress the remote notification card.
 * `true` (local playback started) emits immediately; `false` (local playback stopped)
 * is debounced by [releaseDebounceMs] so inter-track gaps do not flash the remote card.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun isLocalPlaybackActiveFlow(
    activeVideoFlow: Flow<Boolean>,
    maPlayingFlow: Flow<Boolean>,
    jellyfinAudioPlayingFlow: Flow<Boolean>,
    castActiveFlow: Flow<Boolean>,
    fcastInboundActiveFlow: Flow<Boolean>,
    sendspinPlayingFlow: Flow<Boolean>,
    releaseDebounceMs: Long = 1_500L,
): Flow<Boolean> =
    combine(
        combine(activeVideoFlow, maPlayingFlow, jellyfinAudioPlayingFlow) { v, ma, jf -> v || ma || jf },
        combine(castActiveFlow, fcastInboundActiveFlow, sendspinPlayingFlow) { c, fc, ss -> c || fc || ss },
    ) { firstThree, secondThree -> firstThree || secondThree }
        .distinctUntilChanged()
        .transformLatest { active ->
            if (active) {
                emit(true)
            } else {
                if (releaseDebounceMs > 0L) delay(releaseDebounceMs)
                emit(false)
            }
        }
        .distinctUntilChanged()

internal data class RemoteMediaBindingInput(
    val isCurrentlyBound: Boolean,
    val isAppInForeground: Boolean,
    val hasOwnUserSession: Boolean,
    val isRemotePaused: Boolean,
    val wasBackgroundedWhilePaused: Boolean,
    val isBackgroundPausedIdleExpired: Boolean,
    val isLocalPlaybackActive: Boolean,
    val isAppLocked: Boolean,
    val isNotificationEnabled: Boolean,
    val isSuppressedForCurrentSession: Boolean,
)

/**
 * Decides whether [RemoteMediaSessionController] should hold a [MediaController]
 * bound to [RemoteControlMediaSessionService].
 *
 * - Never binds when locked, disabled, local playback is active, or no own-user session exists.
 * - Initial binding (`false -> true`) is strictly foreground-gated (prevents Android 12+
 *   `ForegroundServiceStartNotAllowedException` from background starts).
 * - Transitioning `foreground -> background` while *already* paused (`wasBackgroundedWhilePaused`)
 *   immediately unbinds.
 * - Pausing from the notification shade while already in the background keeps the session
 *   alive in `PAUSED` state (so the user can tap Play to resume without hitting a destroyed
 *   session) until resumed, dismissed, or the background-paused idle timeout expires.
 */
internal fun decideRemoteMediaSessionBinding(input: RemoteMediaBindingInput): Boolean {
    if (!input.hasOwnUserSession ||
        input.isLocalPlaybackActive ||
        input.isAppLocked ||
        !input.isNotificationEnabled ||
        input.isSuppressedForCurrentSession
    ) {
        return false
    }
    if (!input.isCurrentlyBound) {
        return input.isAppInForeground
    }
    if (input.isAppInForeground) return true
    if (input.isRemotePaused && (input.wasBackgroundedWhilePaused || input.isBackgroundPausedIdleExpired)) {
        return false
    }
    return true
}

/**
 * Phone-only lifecycle controller that binds/unbinds a [MediaController] to
 * [RemoteControlMediaSessionService] based on foreground state, own-user remote
 * session availability, App Lock, notification preference, and local playback arbitration.
 */
@Singleton
class RemoteMediaSessionController @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val coordinator: RemoteControlSessionCoordinator,
    private val appLockObserver: AppLockObserver,
    private val appPreferences: AppPreferences,
    private val maSession: MaSessionRepository,
    private val jellyfinAudioEngine: Media3JellyfinAudioOutputEngine,
    private val castSessionManager: CastSessionManager,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val started = AtomicBoolean(false)

    private var controller: MediaController? = null
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private val isBound = MutableStateFlow(false)
    private val suppressedSessionKey = MutableStateFlow<Pair<String?, String?>?>(null)
    private val wasBackgroundedWhilePaused = MutableStateFlow(false)
    private val isBackgroundPausedIdleExpired = MutableStateFlow(false)
    private var lastForegroundState: Boolean = false

    @OptIn(ExperimentalCoroutinesApi::class)
    fun startObserving(isAppInForeground: StateFlow<Boolean>) {
        if (context.detectDeviceClass() != DeviceClass.PHONE) return
        if (!started.compareAndSet(false, true)) return

        val localPlaybackActiveFlow = isLocalPlaybackActiveFlow(
            activeVideoFlow = ActivePlayerSessionHolder.activeSession.map { it != null },
            maPlayingFlow = maSession.session.map {
                it.playbackPhase == PlaybackPhase.Playing || it.playbackPhase == PlaybackPhase.Preparing
            },
            jellyfinAudioPlayingFlow = jellyfinAudioEngine.state.map {
                it.phase == AudioPlaybackPhase.Playing || it.phase == AudioPlaybackPhase.Buffering
            },
            castActiveFlow = castSessionManager.activeMediaState.map {
                it != CastMediaState.Idle && it != CastMediaState.Ended
            },
            fcastInboundActiveFlow = FCastInboundSession.isActive,
            sendspinPlayingFlow = SendspinReceiverSession.state.map {
                it.serviceRunning && it.playbackState == SendspinReceiverPlaybackState.PLAYING
            },
        )

        val notifEnabledFlow = appPreferences.observe(appPreferences.remoteControlNotificationEnabled)

        val sessionSignalFlow = combine(
            coordinator.ownUserRemoteSession,
            coordinator.ownUserPlaybackClockState,
        ) { session, clock ->
            val sessionKey = session?.id to session?.nowPlayingItem?.id?.toString()
            val paused = clock?.takeIf { it.sessionId == session?.id }?.isPaused
                ?: (session?.playState?.isPaused == true)
            Triple(session != null, paused, sessionKey)
        }.distinctUntilChanged()

        scope.launch {
            // Track foreground -> background while already paused, and clear when foregrounded or playing.
            combine(
                isAppInForeground,
                sessionSignalFlow.map { it.second }.distinctUntilChanged(),
            ) { fg, paused -> fg to paused }
                .distinctUntilChanged()
                .collect { (fg, paused) ->
                    val movedToBackground = lastForegroundState && !fg
                    lastForegroundState = fg
                    if (fg || !paused) {
                        wasBackgroundedWhilePaused.value = false
                    } else if (movedToBackground) {
                        wasBackgroundedWhilePaused.value = true
                    }
                }
        }

        scope.launch {
            // Bounded idle timeout if paused in the background from the notification shade.
            combine(
                isAppInForeground,
                sessionSignalFlow.map { it.first && it.second }.distinctUntilChanged(),
                isBound,
            ) { fg, hasPausedSession, bound -> !fg && hasPausedSession && bound }
                .distinctUntilChanged()
                .transformLatest { bgPaused ->
                    emit(false)
                    if (bgPaused) {
                        delay(BACKGROUND_PAUSED_IDLE_TIMEOUT_MS)
                        emit(true)
                    }
                }
                .collect { expired -> isBackgroundPausedIdleExpired.value = expired }
        }

        scope.launch {
            // Clear suppression whenever user returns to foreground or the active remote session changes.
            combine(
                isAppInForeground,
                coordinator.ownUserRemoteSession.map { it?.id to it?.nowPlayingItem?.id?.toString() },
            ) { fg, key -> fg to key }
                .distinctUntilChanged()
                .collect { (fg, key) ->
                    val suppressed = suppressedSessionKey.value
                    if (suppressed != null && (fg || key != suppressed)) {
                        suppressedSessionKey.value = null
                    }
                }
        }

        scope.launch {
            val pausePolicyFlow = combine(
                wasBackgroundedWhilePaused,
                isBackgroundPausedIdleExpired,
            ) { bgWhilePaused, idleExpired -> bgWhilePaused to idleExpired }

            val gateFlow = combine(
                isAppInForeground,
                localPlaybackActiveFlow,
                appLockObserver.lockState.map { it == AppLockManager.LockState.LOCKED }.distinctUntilChanged(),
                notifEnabledFlow,
                suppressedSessionKey,
            ) { fg, localActive, locked, notifEnabled, suppressedKey ->
                GateState(fg, localActive, locked, notifEnabled, suppressedKey)
            }

            combine(sessionSignalFlow, gateFlow, pausePolicyFlow) {
                (hasSession, isPaused, sessionKey),
                gate,
                (bgWhilePaused, idleExpired),
                ->
                decideRemoteMediaSessionBinding(
                    RemoteMediaBindingInput(
                        isCurrentlyBound = isBound.value,
                        isAppInForeground = gate.isAppInForeground,
                        hasOwnUserSession = hasSession,
                        isRemotePaused = isPaused,
                        wasBackgroundedWhilePaused = bgWhilePaused,
                        isBackgroundPausedIdleExpired = idleExpired,
                        isLocalPlaybackActive = gate.isLocalPlaybackActive,
                        isAppLocked = gate.isAppLocked,
                        isNotificationEnabled = gate.isNotificationEnabled,
                        isSuppressedForCurrentSession = gate.suppressedKey != null &&
                            gate.suppressedKey == sessionKey,
                    ),
                )
            }
                .distinctUntilChanged()
                .collect { shouldBind ->
                    if (shouldBind) {
                        bindController()
                    } else {
                        unbindController()
                    }
                }
        }
    }

    /**
     * Called by [RemoteControlMediaSessionService] before `stopSelf()` on local Stop,
     * task removal, App Lock, or WebSocket disconnect timeout so the bound controller
     * does not keep the service alive.
     */
    fun requestUnbind(suppressCurrentSession: Boolean = false) {
        scope.launch {
            if (suppressCurrentSession) {
                val session = coordinator.ownUserRemoteSession.value
                if (session != null) {
                    suppressedSessionKey.value = session.id to session.nowPlayingItem?.id?.toString()
                }
            }
            unbindController()
        }
    }

    @AndroidxOptIn(UnstableApi::class)
    private fun bindController() {
        if (controllerFuture != null || controller != null) {
            isBound.value = true
            return
        }
        Timber.tag(TAG).d("Binding MediaController to RemoteControlMediaSessionService")
        val token = SessionToken(
            context,
            ComponentName(context, RemoteControlMediaSessionService::class.java),
        )
        val future = MediaController.Builder(context, token).buildAsync()
        controllerFuture = future
        isBound.value = true
        future.addListener(
            {
                runCatching { future.get() }
                    .onSuccess { built ->
                        if (controllerFuture === future) {
                            controller = built
                        } else {
                            runCatching { built.release() }
                        }
                    }
                    .onFailure { error ->
                        Timber.tag(TAG).w(error, "Failed to bind RemoteControlMediaSessionService controller")
                        if (controllerFuture === future) {
                            controllerFuture = null
                            isBound.value = false
                        }
                    }
            },
            MoreExecutors.directExecutor(),
        )
    }

    private fun unbindController() {
        val future = controllerFuture
        val ctrl = controller
        controllerFuture = null
        controller = null
        isBound.value = false
        if (future != null || ctrl != null) {
            Timber.tag(TAG).d("Unbinding MediaController from RemoteControlMediaSessionService")
        }
        future?.let { runCatching { MediaController.releaseFuture(it) } }
        ctrl?.let { runCatching { it.release() } }
    }

    private data class GateState(
        val isAppInForeground: Boolean,
        val isLocalPlaybackActive: Boolean,
        val isAppLocked: Boolean,
        val isNotificationEnabled: Boolean,
        val suppressedKey: Pair<String?, String?>?,
    )

    companion object {
        private const val TAG = "RemoteMediaCtrl"
        private const val BACKGROUND_PAUSED_IDLE_TIMEOUT_MS = 10L * 60L * 1_000L
    }
}
