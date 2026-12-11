package dev.spatialfin.unified.remote

import android.app.ForegroundServiceStartNotAllowedException
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dagger.hilt.android.AndroidEntryPoint
import dev.jdtech.jellyfin.remote.RemoteControlSessionCoordinator
import dev.spatialfin.R
import dev.spatialfin.unified.DeviceClass
import dev.spatialfin.unified.UnifiedMainActivity
import dev.spatialfin.unified.applock.AppLockManager
import dev.spatialfin.unified.applock.AppLockObserver
import dev.spatialfin.unified.detectDeviceClass
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.jellyfin.sdk.model.api.SessionInfoDto
import timber.log.Timber

/**
 * Phone-only Media3 [MediaSessionService] that exposes active own-user SpatialFin
 * remote playback to the Android notification shade and lock-screen media card.
 *
 * Security & lifecycle invariants:
 * - Phone-only (`DeviceClass.PHONE`); refuses TV/XR sessions.
 * - Own-user sessions only (`coordinator.ownUserRemoteSession`).
 * - Private App Lock teardown guard: when locked, clears session and stops self.
 * - Restricts `onConnect` to self / SystemUI / media notification controllers and
 *   rejects `onPlaybackResumption`.
 * - Every teardown path (`handleStop`, `onTaskRemoved`, 45s background WS disconnect
 *   watchdog, lock) notifies [RemoteMediaSessionController.requestUnbind] before `stopSelf()`.
 */
@UnstableApi
@AndroidEntryPoint
class RemoteControlMediaSessionService : MediaSessionService() {

    @Inject
    lateinit var coordinator: RemoteControlSessionCoordinator

    @Inject
    lateinit var appLockObserver: AppLockObserver

    @Inject
    lateinit var remoteMediaSessionController: RemoteMediaSessionController

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var mediaSession: MediaSession? = null
    private var teardownStarted = false

    private val sessionCallback = object : MediaSession.Callback {
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            if (!isTrustedController(session, controller)) {
                Timber.tag(TAG).w(
                    "Rejected untrusted remote MediaSession controller: pkg=%s uid=%d",
                    controller.packageName,
                    controller.uid,
                )
                return MediaSession.ConnectionResult.reject()
            }
            Timber.tag(TAG).d(
                "Accepted remote MediaSession controller: pkg=%s uid=%d",
                controller.packageName,
                controller.uid,
            )
            val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS
                .buildUpon()
                .add(SWITCH_DEVICE_COMMAND)
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
                .setAvailableSessionCommands(sessionCommands)
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            if (customCommand.customAction == ACTION_SWITCH_DEVICE) {
                val next = coordinator.cycleOwnUserRemoteSession()
                next?.id?.let { session.setSessionActivity(openRemoteSheetIntent(it)) }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            return super.onCustomCommand(session, controller, customCommand, args)
        }

        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            isForPlayback: Boolean,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            return Futures.immediateFailedFuture(
                UnsupportedOperationException("Remote control sessions do not support playback resumption"),
            )
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannels()

        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .setChannelId(NOTIFICATION_CHANNEL_ID)
                .setChannelName(dev.jdtech.jellyfin.settings.R.string.settings_remote_control_title)
                .setNotificationId(NOTIFICATION_ID)
                .build(),
        )

        if (detectDeviceClass() != DeviceClass.PHONE) {
            stopSelf()
            return
        }

        scope.launch {
            appLockObserver.lockState.collect { lock ->
                if (lock == AppLockManager.LockState.LOCKED) {
                    teardownAndStop(reason = "app_locked", suppressCurrentSession = false)
                }
            }
        }

        if (appLockObserver.lockState.value == AppLockManager.LockState.LOCKED) {
            return
        }

        coordinator.setPhoneServiceRunning(true)

        val player = RemoteControlMediaPlayer(
            looper = Looper.getMainLooper(),
            delegate = RemoteControlMediaPlayer.coordinatorDelegate(coordinator),
            onLocalStopTeardown = {
                teardownAndStop(reason = "local_stop", suppressCurrentSession = true)
            },
            artworkLoader = { item, baseUrl, token ->
                RemoteArtworkLoader.loadArtworkBytes(
                    context = applicationContext,
                    item = item,
                    baseUrl = baseUrl,
                    accessToken = token,
                )
            },
        )

        mediaSession = MediaSession.Builder(this, player)
            .setId(SESSION_ID)
            .setCallback(sessionCallback)
            .setSessionActivity(openRemoteSheetIntent(coordinator.ownUserRemoteSession.value?.id))
            .build()

        scope.launch {
            combine(
                coordinator.ownUserRemoteSession,
                coordinator.ownUserRemoteSessions,
            ) { session, ownSessions -> session to ownSessions }
                .collect { (session, ownSessions) ->
                    if (session == null) {
                        teardownAndStop(reason = "session_ended", suppressCurrentSession = false)
                    } else {
                        mediaSession?.setSessionActivity(openRemoteSheetIntent(session.id))
                        mediaSession?.setMediaButtonPreferences(
                            buildSwitchDeviceButtons(session, ownSessions),
                        )
                    }
                }
        }

        // 45s background WebSocket disconnect watchdog so we never strand a stale card.
        scope.launch {
            combine(
                coordinator.isForeground,
                coordinator.isWebSocketDisconnected,
            ) { fg, disconnected -> !fg && disconnected }
                .distinctUntilChanged()
                .collectLatest { bgDisconnected ->
                    if (bgDisconnected) {
                        delay(BACKGROUND_WS_DISCONNECT_TIMEOUT_MS)
                        teardownAndStop(reason = "ws_disconnect_timeout", suppressCurrentSession = false)
                    }
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (detectDeviceClass() != DeviceClass.PHONE ||
            appLockObserver.lockState.value == AppLockManager.LockState.LOCKED
        ) {
            try {
                runCatching {
                    val notification = NotificationCompat.Builder(this, LOCKED_CHANNEL_ID)
                        .setSmallIcon(android.R.drawable.ic_media_pause)
                        .setSilent(true)
                        .setOngoing(false)
                        .build()
                    ServiceCompat.startForeground(
                        this,
                        LOCKED_NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                    )
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                }
            } finally {
                teardownAndStop(reason = "locked_on_start", suppressCurrentSession = false)
            }
            return START_NOT_STICKY
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        if (detectDeviceClass() != DeviceClass.PHONE) return null
        if (appLockObserver.lockState.value == AppLockManager.LockState.LOCKED) return null
        return mediaSession
    }

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        try {
            super.onUpdateNotification(session, startInForegroundRequired)
        } catch (e: ForegroundServiceStartNotAllowedException) {
            Timber.tag(TAG).w(e, "ForegroundServiceStartNotAllowedException updating remote media notification")
            teardownAndStop(reason = "fgs_start_not_allowed", suppressCurrentSession = false)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        teardownAndStop(reason = "task_removed", suppressCurrentSession = true)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        coordinator.setPhoneServiceRunning(false)
        scope.cancel()
        releaseSession()
        super.onDestroy()
    }

    private fun teardownAndStop(reason: String, suppressCurrentSession: Boolean) {
        if (teardownStarted) return
        teardownStarted = true
        Timber.tag(TAG).d("Tearing down RemoteControlMediaSessionService (reason=%s)", reason)
        coordinator.setPhoneServiceRunning(false)
        remoteMediaSessionController.requestUnbind(suppressCurrentSession = suppressCurrentSession)
        releaseSession()
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
        stopSelf()
    }

    private fun releaseSession() {
        mediaSession?.run {
            player.release()
            release()
        }
        mediaSession = null
    }

    private fun isTrustedController(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
    ): Boolean {
        if (controller.packageName == packageName) return true
        if (session.isMediaNotificationController(controller)) return true
        if (session.isAutoCompanionController(controller)) return true
        if (controller.uid == android.os.Process.SYSTEM_UID) return true
        if (controller.packageName in TRUSTED_SYSTEM_CONTROLLER_PACKAGES) {
            return true
        }
        return false
    }

    private fun ensureNotificationChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(NOTIFICATION_CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                getString(dev.jdtech.jellyfin.settings.R.string.settings_remote_control_title),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
        if (nm.getNotificationChannel(LOCKED_CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                LOCKED_CHANNEL_ID,
                getString(dev.jdtech.jellyfin.settings.R.string.settings_remote_control_title),
                NotificationManager.IMPORTANCE_MIN,
            ).apply {
                setSound(null, null)
                enableVibration(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildSwitchDeviceButtons(
        activeSession: SessionInfoDto,
        ownSessions: List<SessionInfoDto>,
    ): List<CommandButton> {
        if (ownSessions.size < 2) return emptyList()
        val currentIndex = ownSessions.indexOfFirst { it.id == activeSession.id }
        val nextSession = ownSessions[(currentIndex + 1) % ownSessions.size]
        val nextDeviceName = nextSession.deviceName?.takeIf { it.isNotBlank() }
            ?: nextSession.client?.takeIf { it.isNotBlank() }
            ?: "next device"
        return listOf(
            CommandButton.Builder(CommandButton.ICON_UNDEFINED)
                .setCustomIconResId(R.drawable.ic_remote_switch_device)
                .setDisplayName("Switch to $nextDeviceName")
                .setSessionCommand(SWITCH_DEVICE_COMMAND)
                .setSlots(CommandButton.SLOT_FORWARD_SECONDARY, CommandButton.SLOT_OVERFLOW)
                .build(),
        )
    }

    private fun openRemoteSheetIntent(sessionId: String?): PendingIntent {
        val intent = Intent(this, UnifiedMainActivity::class.java).apply {
            action = UnifiedMainActivity.ACTION_OPEN_REMOTE_CONTROL
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            if (!sessionId.isNullOrBlank()) {
                putExtra(UnifiedMainActivity.EXTRA_REMOTE_SESSION_ID, sessionId)
            }
        }
        return PendingIntent.getActivity(
            this,
            NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    companion object {
        private const val TAG = "RemoteControlService"
        const val SESSION_ID = "spatialfin_remote_control"
        const val NOTIFICATION_CHANNEL_ID = "remote_control_playback"
        const val NOTIFICATION_ID = 41204
        const val ACTION_OPEN_REMOTE_CONTROL = "dev.spatialfin.action.OPEN_REMOTE_CONTROL"
        const val EXTRA_REMOTE_SESSION_ID = "extra_remote_session_id"
        const val ACTION_SWITCH_DEVICE = "dev.spatialfin.action.REMOTE_SWITCH_DEVICE"

        private val SWITCH_DEVICE_COMMAND = SessionCommand(ACTION_SWITCH_DEVICE, Bundle.EMPTY)

        private const val LOCKED_CHANNEL_ID = "spatialfin_remote_locked_teardown"
        private const val LOCKED_NOTIFICATION_ID = 41203
        private const val BACKGROUND_WS_DISCONNECT_TIMEOUT_MS = 45_000L
        private val TRUSTED_SYSTEM_CONTROLLER_PACKAGES = setOf(
            "com.android.systemui",
            "android",
            "android.media.session.MediaController",
            "com.android.bluetooth",
        )
    }
}
