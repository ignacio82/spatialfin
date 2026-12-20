package dev.jdtech.jellyfin.player.beam

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import dagger.hilt.android.EntryPointAccessors
import dev.spatialfin.unified.applock.AppLockManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber
import dev.jdtech.jellyfin.core.R as CoreR

/**
 * Lightweight `mediaPlayback` Foreground Service that keeps external DisplayPort glasses playback
 * alive while the user switches to other apps on the phone or locks the phone screen.
 *
 * - Holds a `PARTIAL_WAKE_LOCK` so ExoPlayer decoding and audio never Doze when the phone sleeps.
 * - Posts an ongoing playback notification with Play/Pause, Stop, and tap-to-return controls.
 * - Watches [DisplayManager] for external display detachment and immediately pauses playback so
 *   audio never blasts out of the phone speaker if the glasses cable is unplugged in a pocket.
 */
@UnstableApi
class BeamGlassesPlaybackService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateObserverJob: Job? = null
    private var appLockJob: Job? = null
    private var occlusionPauseJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var displayManager: DisplayManager? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private var watchedDisplayId: Int = -1
    private var playerListener: Player.Listener? = null
    private var attachedPlayer: Player? = null
    private var userPresentReceiver: BroadcastReceiver? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        displayManager = getSystemService(DisplayManager::class.java)
        registerUserPresentReceiver()
    }

    private fun registerUserPresentReceiver() {
        if (userPresentReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != Intent.ACTION_USER_PRESENT) return
                if (BeamGlassesExternalSession.isActive() && !BeamGlassesExternalSession.isDisplayActivityVisible()) {
                    Timber.i("GLASSES_DISPLAY device unlocked while external display hidden; restoring BeamGlassesDisplayActivity")
                    BeamGlassesExternalSession.bringDisplayActivityToFront(this@BeamGlassesPlaybackService)
                }
            }
        }
        userPresentReceiver = receiver
        ContextCompat.registerReceiver(
            this,
            receiver,
            IntentFilter(Intent.ACTION_USER_PRESENT),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    private fun unregisterUserPresentReceiver() {
        val receiver = userPresentReceiver ?: return
        userPresentReceiver = null
        runCatching { unregisterReceiver(receiver) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE_PLAY_PAUSE -> {
                val player = BeamGlassesExternalSession.activeSession.value?.player
                if (player != null) {
                    BeamGlassesExternalSession.setPausedByOcclusion(false)
                    if (player.isPlaying) {
                        player.pause()
                    } else {
                        if (!BeamGlassesExternalSession.isDisplayActivityVisible()) {
                            BeamGlassesExternalSession.bringDisplayActivityToFront(this)
                        }
                        player.play()
                    }
                    updateNotification()
                }
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                val session = BeamGlassesExternalSession.activeSession.value
                session?.player?.playWhenReady = false
                session?.onRequestStopFromService?.invoke()
                BeamGlassesExternalSession.clearSession(closeDisplayActivity = true)
                stopSelf()
                return START_NOT_STICKY
            }
        }

        val session = BeamGlassesExternalSession.activeSession.value
        if (session == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = buildNotification()
        val started = runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
            true
        }.onFailure { err ->
            Timber.w(err, "GLASSES_DISPLAY failed to promote BeamGlassesPlaybackService to foreground")
        }.getOrDefault(false)
        if (!started) {
            stopSelf()
            return START_NOT_STICKY
        }

        acquireWakeLock()
        watchDisplay(session.targetDisplayId)
        attachPlayerListener(session.player)
        observeSessionAndAppLock()
        return START_NOT_STICKY
    }

    private fun observeSessionAndAppLock() {
        stateObserverJob?.cancel()
        stateObserverJob = serviceScope.launch {
            launch {
                BeamGlassesExternalSession.activeSession.collect { session ->
                    if (session == null) {
                        stopSelf()
                    } else {
                        watchDisplay(session.targetDisplayId)
                        attachPlayerListener(session.player)
                        updateNotification()
                    }
                }
            }
            launch {
                BeamGlassesExternalSession.projectionState.collect {
                    updateNotification()
                }
            }
            launch {
                var sawVisibleOnce = BeamGlassesExternalSession.isDisplayActivityVisible()
                BeamGlassesExternalSession.displayActivityVisible.collect { visible ->
                    if (visible) {
                        sawVisibleOnce = true
                        occlusionPauseJob?.cancel()
                        occlusionPauseJob = null
                        updateNotification()
                    } else if (sawVisibleOnce && BeamGlassesExternalSession.isActive()) {
                        occlusionPauseJob?.cancel()
                        occlusionPauseJob = serviceScope.launch {
                            delay(OCCLUSION_PAUSE_GRACE_MS)
                            val active = BeamGlassesExternalSession.activeSession.value ?: return@launch
                            if (!BeamGlassesExternalSession.isDisplayActivityVisible()) {
                                if (active.player.playWhenReady) {
                                    Timber.i(
                                        "GLASSES_DISPLAY BeamGlassesDisplayActivity hidden for %dms; pausing playback to prevent ghost audio",
                                        OCCLUSION_PAUSE_GRACE_MS,
                                    )
                                    active.player.playWhenReady = false
                                    BeamGlassesExternalSession.setPausedByOcclusion(true)
                                }
                                updateNotification()
                            }
                        }
                    }
                }
            }
        }

        if (appLockJob == null) {
            appLockJob = serviceScope.launch {
                val observer = runCatching {
                    EntryPointAccessors.fromApplication(
                        applicationContext,
                        BeamGlassesEntryPoint::class.java,
                    ).appLockObserver()
                }.getOrNull() ?: return@launch
                observer.lockState.collect { lockState ->
                    if (lockState == AppLockManager.LockState.LOCKED) {
                        Timber.i("GLASSES_DISPLAY stopping background glasses playback due to App Lock")
                        val session = BeamGlassesExternalSession.activeSession.value
                        session?.player?.playWhenReady = false
                        session?.onRequestStopFromService?.invoke()
                        BeamGlassesExternalSession.clearSession(closeDisplayActivity = true)
                        stopSelf()
                    }
                }
            }
        }
    }

    private fun watchDisplay(displayId: Int) {
        if (watchedDisplayId == displayId && displayListener != null) return
        unregisterDisplayListener()
        watchedDisplayId = displayId
        val dm = displayManager ?: return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(id: Int) = Unit
            override fun onDisplayChanged(id: Int) = Unit
            override fun onDisplayRemoved(id: Int) {
                if (id == watchedDisplayId) {
                    Timber.i("GLASSES_DISPLAY external displayId=%d removed while service active; pausing", id)
                    val session = BeamGlassesExternalSession.activeSession.value
                    session?.player?.playWhenReady = false
                    session?.onExternalDisplayDetached?.invoke()
                    BeamGlassesExternalSession.clearSession(closeDisplayActivity = true)
                    stopSelf()
                }
            }
        }
        displayListener = listener
        dm.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
    }

    private fun unregisterDisplayListener() {
        val listener = displayListener ?: return
        displayListener = null
        runCatching { displayManager?.unregisterDisplayListener(listener) }
    }

    private fun attachPlayerListener(player: Player) {
        if (attachedPlayer === player) return
        detachPlayerListener()
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                updateNotification()
            }
        }
        attachedPlayer = player
        playerListener = listener
        player.addListener(listener)
    }

    private fun detachPlayerListener() {
        val p = attachedPlayer
        val l = playerListener
        attachedPlayer = null
        playerListener = null
        if (p != null && l != null) {
            runCatching { p.removeListener(l) }
        }
    }

    private fun acquireWakeLock() {
        val existing = wakeLock
        if (existing?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
        }
        runCatching {
            lock.acquire(MAX_WAKE_LOCK_MS)
            wakeLock = lock
        }.onFailure { err ->
            Timber.w(err, "GLASSES_DISPLAY failed to acquire PARTIAL_WAKE_LOCK")
        }
    }

    private fun releaseWakeLock() {
        val lock = wakeLock ?: return
        wakeLock = null
        if (lock.isHeld) {
            runCatching { lock.release() }
        }
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "External Glasses Playback",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Keeps video playing on USB-C DisplayPort glasses while using other apps or locking the phone"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (BeamGlassesExternalSession.activeSession.value == null) return
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val proj = BeamGlassesExternalSession.projectionState.value
        val player = BeamGlassesExternalSession.activeSession.value?.player
        val isPlaying = player?.isPlaying ?: proj?.isPlaying ?: false
        val title = proj?.title?.takeIf { it.isNotBlank() } ?: "SpatialFin"
        val isVisible = BeamGlassesExternalSession.isDisplayActivityVisible()
        val subtitle = buildString {
            append(
                when {
                    !isVisible && BeamGlassesExternalSession.wasPausedByOcclusion() ->
                        "Paused · Tap to restore video on glasses"
                    isPlaying -> "Playing on external glasses"
                    else -> "Paused on external glasses"
                },
            )
            proj?.subtitle?.takeIf { it.isNotBlank() }?.let {
                append(" · ")
                append(it)
            }
        }

        val openControlsIntent = Intent(this, BeamPlayerActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            REQ_OPEN_CONTROLS,
            openControlsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val playPauseIntent = Intent(this, BeamGlassesPlaybackService::class.java).apply {
            action = ACTION_TOGGLE_PLAY_PAUSE
        }
        val playPausePendingIntent = PendingIntent.getService(
            this,
            REQ_PLAY_PAUSE,
            playPauseIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = Intent(this, BeamGlassesPlaybackService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            REQ_STOP,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(CoreR.drawable.ic_play)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(contentPendingIntent)
            .addAction(
                if (isPlaying) CoreR.drawable.ic_pause else CoreR.drawable.ic_play,
                if (isPlaying) "Pause" else "Play",
                playPausePendingIntent,
            )
            .addAction(
                CoreR.drawable.ic_x,
                "Stop",
                stopPendingIntent,
            )
            .build()
    }

    override fun onDestroy() {
        occlusionPauseJob?.cancel()
        occlusionPauseJob = null
        stateObserverJob?.cancel()
        stateObserverJob = null
        appLockJob?.cancel()
        appLockJob = null
        serviceScope.cancel()
        unregisterUserPresentReceiver()
        detachPlayerListener()
        unregisterDisplayListener()
        releaseWakeLock()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "spatialfin_glasses_playback"
        private const val NOTIFICATION_ID = 43201
        private const val WAKE_LOCK_TAG = "SpatialFin:GlassesPlayback"
        private const val MAX_WAKE_LOCK_MS = 6L * 60L * 60L * 1000L // 6 hours upper bound
        private const val OCCLUSION_PAUSE_GRACE_MS = 750L
        private const val REQ_OPEN_CONTROLS = 4321
        private const val REQ_PLAY_PAUSE = 4322
        private const val REQ_STOP = 4323

        const val ACTION_START = "dev.spatialfin.action.GLASSES_PLAYBACK_START"
        const val ACTION_TOGGLE_PLAY_PAUSE = "dev.spatialfin.action.GLASSES_PLAYBACK_TOGGLE"
        const val ACTION_STOP = "dev.spatialfin.action.GLASSES_PLAYBACK_STOP"

        fun start(context: Context) {
            val intent = Intent(context, BeamGlassesPlaybackService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                context.startForegroundService(intent)
            }.onFailure { err ->
                Timber.w(err, "GLASSES_DISPLAY failed to start BeamGlassesPlaybackService")
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, BeamGlassesPlaybackService::class.java))
            }
        }
    }
}
