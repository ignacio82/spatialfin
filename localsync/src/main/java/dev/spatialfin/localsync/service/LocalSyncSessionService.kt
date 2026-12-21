package dev.spatialfin.localsync.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Main-app-process Foreground Service (`mediaPlayback`) keeping Local Watch Together sessions,
 * `LocalOnlyHotspot` reservations, Guest `WifiNetworkSpecifier` leases, TLS/WSS servers, and SAF
 * `FLAG_GRANT_READ_URI_PERMISSION` grants alive across Activity recreations (foldable fold/unfold)
 * and `:xrplayer` restarts.
 */
@AndroidEntryPoint
class LocalSyncSessionService : Service() {

    @Inject
    lateinit var sessionManager: LocalSyncSessionManager

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        acquireLocks()
        serviceScope.launch {
            sessionManager.uiState.collect { state ->
                if (state.active) {
                    val notification = buildNotification(peerCount = state.peers.size.coerceAtLeast(1))
                    getSystemService(NotificationManager::class.java)
                        ?.notify(NOTIFICATION_ID, notification)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            sessionManager.stopSession("Watch Together ended")
            stopSelf()
            return START_NOT_STICKY
        }

        // Retain SAF URI read grant forwarded on start Intent when hosting content:// media.
        intent?.data?.let { uri ->
            if (intent.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0) {
                runCatching {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
        }

        val peerCount = sessionManager.uiState.value.peers.size.coerceAtLeast(1)
        val notification = buildNotification(peerCount)
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                } else {
                    0
                },
            )
        } catch (t: Throwable) {
            Timber.w(t, "LocalSyncPlay: startForeground(mediaPlayback) fallback")
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        releaseLocks()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun acquireLocks() {
        runCatching {
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            wifiLock = wm?.createWifiLock(
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
                "SpatialFin:LocalWatchTogether",
            )?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        runCatching {
            val pm = applicationContext.getSystemService(PowerManager::class.java)
            wakeLock = pm?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "SpatialFin:LocalWatchTogetherWake",
            )?.apply {
                setReferenceCounted(false)
                acquire(MAX_WAKE_LOCK_MS)
            }
        }
    }

    private fun releaseLocks() {
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wifiLock = null
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Watch Together (Nearby / Offline)",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Keeps offline and LAN Watch Together sessions connected"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(peerCount: Int): Notification {
        val stopIntent = Intent(this, LocalSyncSessionService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Watch Together")
            .setContentText("$peerCount connected")
            .setOngoing(true)
            .setSilent(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "End", stopPendingIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "spatialfin_local_watch_together"
        private const val NOTIFICATION_ID = 41_820
        private const val ACTION_STOP = "dev.spatialfin.localsync.ACTION_STOP"
        private const val MAX_WAKE_LOCK_MS = 4L * 60L * 60L * 1000L

        fun start(context: Context, grantedMediaUri: Uri? = null) {
            val intent = Intent(context, LocalSyncSessionService::class.java).apply {
                if (grantedMediaUri != null) {
                    data = grantedMediaUri
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            runCatching { context.startForegroundService(intent) }
                .onFailure { Timber.w(it, "LocalSyncPlay: failed starting LocalSyncSessionService") }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, LocalSyncSessionService::class.java)) }
        }
    }
}
