package dev.jdtech.jellyfin.core.util

import android.app.Activity
import android.app.ActivityManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.jdtech.jellyfin.plugins.contract.PluginPlaybackPlan
import dev.jdtech.jellyfin.plugins.contract.PreparedPluginSession
import dev.jdtech.jellyfin.plugins.contract.XrPluginBinderStatus
import dev.jdtech.jellyfin.plugins.contract.XrPluginSessionDelegate
import dev.jdtech.jellyfin.security.ContentKeyManager
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import dev.jdtech.jellyfin.session.SessionActivationCoordinator
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.settings.domain.XrProcessPreferenceBridge
import dev.jdtech.jellyfin.settings.language.SeriesLanguageOverride
import dev.jdtech.jellyfin.settings.voice.VoiceTelemetryEntry
import dev.spatialfin.unified.applock.AppLockManager
import dev.spatialfin.unified.applock.SystemModalGraceState
import java.util.Collections
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import timber.log.Timber

sealed interface RegisterSessionResult {
    data class Registered(
        val authoritativeSessionEpoch: Long,
        val activeBaseUrl: String?,
        val loggingEnabled: Boolean = false,
    ) : RegisterSessionResult

    data object Rejected : RegisterSessionResult
}

sealed interface EphemeralDekResult {
    data object LockedRejected : EphemeralDekResult

    data class DekGranted(val dek: ByteArray) : EphemeralDekResult

    data object NotNeeded : EphemeralDekResult

    data object Unavailable : EphemeralDekResult
}

@Singleton
class XrPlayerSessionCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val appLockManager: dagger.Lazy<AppLockManager>,
    private val sessionActivationCoordinator: dagger.Lazy<SessionActivationCoordinator>,
    private val contentKeyManager: dagger.Lazy<ContentKeyManager>,
    private val systemModalGraceState: SystemModalGraceState,
    private val appPreferences: AppPreferences,
    private val xrProcessPreferenceBridge: dagger.Lazy<XrProcessPreferenceBridge>,
    private val jellyfinApi: dagger.Lazy<dev.jdtech.jellyfin.api.JellyfinApi>,
    private val pluginSessionDelegate: dagger.Lazy<XrPluginSessionDelegate>,
) {
    constructor(
        context: Context,
        appLockManager: dagger.Lazy<AppLockManager>,
        sessionActivationCoordinator: dagger.Lazy<SessionActivationCoordinator>,
        contentKeyManager: dagger.Lazy<ContentKeyManager>,
        systemModalGraceState: SystemModalGraceState,
        appPreferences: AppPreferences,
        xrProcessPreferenceBridge: dagger.Lazy<XrProcessPreferenceBridge>,
        jellyfinApi: dagger.Lazy<dev.jdtech.jellyfin.api.JellyfinApi>,
    ) : this(
        context = context,
        appLockManager = appLockManager,
        sessionActivationCoordinator = sessionActivationCoordinator,
        contentKeyManager = contentKeyManager,
        systemModalGraceState = systemModalGraceState,
        appPreferences = appPreferences,
        xrProcessPreferenceBridge = xrProcessPreferenceBridge,
        jellyfinApi = jellyfinApi,
        pluginSessionDelegate = dagger.Lazy { NoOpXrPluginSessionDelegate },
    )
    private data class ClientRegistration(
        val token: IBinder,
        val deathRecipient: IBinder.DeathRecipient,
        val pid: Int,
        var permissionPromptPending: Boolean = false,
        var usbReaderSession: dev.jdtech.jellyfin.usb.UsbReaderBinderSession? = null,
    )

    private val lock = Any()
    private val startedMainActivities: MutableSet<Activity> =
        Collections.newSetFromMap(WeakHashMap())
    private val activeClients = LinkedHashMap<IBinder, ClientRegistration>()

    @Volatile
    private var pendingXrLaunchUntilElapsedMs: Long = 0L

    @Volatile
    private var modalWatchdogDeadlineElapsedMs: Long = 0L

    @Volatile
    private var pendingLockJob: Job? = null

    @Volatile
    private var launchTimeoutJob: Job? = null

    @Volatile
    private var modalWatchdogJob: Job? = null

    internal var forceCloseFallbackDelayMs: Long = FORCE_CLOSE_FALLBACK_MS

    internal var killPidsAction: (Set<Int>) -> Unit = ::killXrPlayerProcessPids

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, t ->
            Timber.w(t, "XrPlayerSessionCoordinator background job failed")
        },
    )

    private val _hasActiveXrPlayer = kotlinx.coroutines.flow.MutableStateFlow(false)
    val hasActiveXrPlayer: kotlinx.coroutines.flow.StateFlow<Boolean> = _hasActiveXrPlayer

    val xrPlayerActive: Boolean
        get() = synchronized(lock) { activeClients.isNotEmpty() }

    init {
        if (appPreferences.isMainProcess) {
            scope.launch {
                var previousCount = systemModalGraceState.activeCount.value
                systemModalGraceState.activeCount.collectLatest { count ->
                    if (count > 0 && previousCount == 0) {
                        armModalWatchdog(systemModalGraceState.requestedMaxGraceMs.value)
                    } else if (count == 0 && previousCount > 0) {
                        // Shorten remaining watchdog deadline to a 2 s handoff window so
                        // onActivityResult arriving before onStart() never self-locks.
                        armModalWatchdog(HANDOFF_GRACE_MS)
                    }
                    previousCount = count
                }
            }
        }
    }

    fun onMainActivityStarted(activity: Activity) {
        if (!appPreferences.isMainProcess) return
        synchronized(lock) {
            startedMainActivities.add(activity)
            pendingLockJob?.cancel()
            pendingLockJob = null
        }
    }

    fun onMainActivityStopped(activity: Activity) {
        if (!appPreferences.isMainProcess) return
        if (activity.isChangingConfigurations) return
        val shouldEvaluate = synchronized(lock) {
            startedMainActivities.remove(activity)
            startedMainActivities.isEmpty()
        }
        if (shouldEvaluate) {
            evaluateAppBackgroundedLockedOrDeferred()
        }
    }

    fun notifyPendingLaunch(intent: Intent?): Boolean {
        if (intent == null) return false
        val component = intent.component ?: return false
        if (component.packageName != context.packageName) return false
        if (component.className !in XR_PLAYER_ACTIVITY_CLASSES) return false
        if (!isDeviceInteractive()) return false
        val deadline = SystemClock.elapsedRealtime() + PENDING_LAUNCH_GRACE_MS
        synchronized(lock) {
            pendingXrLaunchUntilElapsedMs = maxOf(pendingXrLaunchUntilElapsedMs, deadline)
            launchTimeoutJob?.cancel()
            launchTimeoutJob = scope.launch {
                delay(PENDING_LAUNCH_GRACE_MS)
                synchronized(lock) {
                    if (SystemClock.elapsedRealtime() >= pendingXrLaunchUntilElapsedMs) {
                        pendingXrLaunchUntilElapsedMs = 0L
                    }
                }
                evaluateAppBackgroundedLockedOrDeferred()
            }
        }
        return true
    }

    fun registerSession(clientToken: IBinder, callingPid: Int): RegisterSessionResult {
        if (!appPreferences.isMainProcess) return RegisterSessionResult.Rejected
        val lockManager = appLockManager.get()
        lockManager.refreshState()
        if (lockManager.lockState.value == AppLockManager.LockState.LOCKED) {
            return RegisterSessionResult.Rejected
        }
        val snapshot = runBlocking(Dispatchers.IO) {
            sessionActivationCoordinator.get().ensureInitialized()
        }
        val deathRecipient = IBinder.DeathRecipient {
            Timber.i("XrPlayerSessionCoordinator: :xrplayer client binder died (pid=%d)", callingPid)
            unregisterSession(clientToken, isFinishing = true)
        }
        val linked = runCatching {
            clientToken.linkToDeath(deathRecipient, 0)
            true
        }.getOrDefault(false)
        if (!linked) {
            return RegisterSessionResult.Rejected
        }
        synchronized(lock) {
            activeClients.remove(clientToken)?.let { prior ->
                runCatching { prior.token.unlinkToDeath(prior.deathRecipient, 0) }
            }
            activeClients[clientToken] = ClientRegistration(
                token = clientToken,
                deathRecipient = deathRecipient,
                pid = callingPid,
                permissionPromptPending = false,
            )
            pendingXrLaunchUntilElapsedMs = 0L
            pendingLockJob?.cancel()
            pendingLockJob = null
            _hasActiveXrPlayer.value = activeClients.isNotEmpty()
        }
        // Synchronously close the main-process Jellyfin WebSocket BEFORE returning Registered
        // to `:xrplayer` so `:xrplayer` becomes the sole WebSocket on Jellyfin Server for this deviceId.
        runBlocking(Dispatchers.IO) {
            runCatching { jellyfinApi.get().setWebSocketSuspended(true) }
                .onFailure { Timber.w(it, "XrPlayerSessionCoordinator: failed to suspend main WebSocket") }
        }
        return RegisterSessionResult.Registered(
            authoritativeSessionEpoch = snapshot.sessionEpoch,
            activeBaseUrl = snapshot.activeServerAddress,
            loggingEnabled = appPreferences.getValue(appPreferences.loggingEnabled),
        )
    }

    fun unregisterSession(clientToken: IBinder, isFinishing: Boolean): Boolean {
        if (!appPreferences.isMainProcess) return false
        val hasRemainingClients: Boolean
        val removedReg = synchronized(lock) {
            val removed = activeClients.remove(clientToken)
            if (removed != null) {
                runCatching { removed.token.unlinkToDeath(removed.deathRecipient, 0) }
            }
            hasRemainingClients = activeClients.isNotEmpty()
            _hasActiveXrPlayer.value = hasRemainingClients
            removed
        }
        if (!hasRemainingClients) {
            scope.launch(Dispatchers.IO) {
                runCatching { jellyfinApi.get().setWebSocketSuspended(false) }
                    .onFailure { Timber.w(it, "XrPlayerSessionCoordinator: failed to resume main WebSocket") }
            }
        }
        removedReg?.usbReaderSession?.closeAllHandles()
        runCatching { pluginSessionDelegate?.get()?.revokeClientSessions(clientToken) }
        val shouldScheduleGraceLock = synchronized(lock) {
            activeClients.isEmpty() && startedMainActivities.isEmpty()
        }
        return if (shouldScheduleGraceLock) {
            if (isFinishing) {
                scheduleDeferredLock(HANDOFF_GRACE_MS)
                false
            } else {
                evaluateAppBackgroundedLockedOrDeferred()
                appLockManager.get().lockState.value == AppLockManager.LockState.LOCKED
            }
        } else {
            !isFinishing && appLockManager.get().lockState.value == AppLockManager.LockState.LOCKED
        }
    }

    fun requestEphemeralDek(
        clientToken: IBinder,
        isOfflineLocalDownload: Boolean = true,
    ): EphemeralDekResult {
        if (!appPreferences.isMainProcess) return EphemeralDekResult.LockedRejected
        val lockManager = appLockManager.get()
        lockManager.refreshState()
        if (lockManager.lockState.value == AppLockManager.LockState.LOCKED) {
            return EphemeralDekResult.LockedRejected
        }
        val isRegistered = synchronized(lock) { activeClients.containsKey(clientToken) }
        if (!isRegistered) {
            return EphemeralDekResult.LockedRejected
        }
        // Only grant the ContentKeyManager DEK for offline encrypted local downloads;
        // universal plugin / streaming sessions never need or receive the DEK in :xrplayer.
        if (!isOfflineLocalDownload) {
            return EphemeralDekResult.NotNeeded
        }
        val ckm = contentKeyManager.get()
        val storedMode = ckm.storedMode()
        if (!lockManager.isEnabled() &&
            !appPreferences.getValue(appPreferences.contentEncryptionEnabled) &&
            storedMode == ContentKeyManager.StoredDekMode.NONE
        ) {
            return EphemeralDekResult.NotNeeded
        }
        val dek = ckm.getDekOrNull()
        return if (dek != null) {
            EphemeralDekResult.DekGranted(dek)
        } else if (!lockManager.isEnabled() && storedMode == ContentKeyManager.StoredDekMode.NONE) {
            EphemeralDekResult.NotNeeded
        } else {
            EphemeralDekResult.Unavailable
        }
    }

    fun setPermissionPromptPending(clientToken: IBinder, pending: Boolean) {
        if (!appPreferences.isMainProcess) return
        synchronized(lock) {
            activeClients[clientToken]?.permissionPromptPending = pending
        }
        if (pending) {
            armModalWatchdog(MODAL_GRACE_MAX_MS)
        } else {
            armModalWatchdog(HANDOFF_GRACE_MS)
        }
    }

    fun setExtendedModalGracePending(clientToken: IBinder, maxGraceMs: Long) {
        if (!appPreferences.isMainProcess) return
        synchronized(lock) {
            activeClients[clientToken]?.permissionPromptPending = true
        }
        armModalWatchdog(maxGraceMs.coerceIn(MODAL_GRACE_MAX_MS, 60_000L))
    }

    fun notifyMainSessionUpdated(newSessionEpoch: Long, newBaseUrl: String?) {
        if (!appPreferences.isMainProcess) return
        val tokens = synchronized(lock) { activeClients.keys.toList() }
        for (token in tokens) {
            val data = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR_CLIENT)
                data.writeLong(newSessionEpoch)
                data.writeString(newBaseUrl)
                token.transact(TX_CLIENT_SESSION_UPDATED, data, null, IBinder.FLAG_ONEWAY)
            } catch (t: Throwable) {
                Timber.d(t, "Failed to push onMainSessionUpdated to :xrplayer client")
            } finally {
                data.recycle()
            }
        }
    }

    fun getOrCreateUsbReaderBinder(
        clientToken: IBinder,
        usbVolumeManager: dev.jdtech.jellyfin.usb.UsbVolumeManager,
        appLockObserver: dev.spatialfin.unified.applock.AppLockObserver,
    ): IBinder? {
        if (!appPreferences.isMainProcess) return null
        val lockManager = appLockManager.get()
        lockManager.refreshState()
        if (lockManager.lockState.value == AppLockManager.LockState.LOCKED) return null
        return synchronized(lock) {
            val reg = activeClients[clientToken] ?: return@synchronized null
            reg.usbReaderSession ?: dev.jdtech.jellyfin.usb.UsbReaderBinderSession(
                usbVolumeManager = usbVolumeManager,
                appLockObserver = appLockObserver,
                isClientTokenActive = { synchronized(lock) { activeClients.containsKey(clientToken) } },
            ).also { reg.usbReaderSession = it }
        }
    }

    fun notifyUsbDetached(volumeId: UUID) {
        if (!appPreferences.isMainProcess) return
        val snapshot = synchronized(lock) { activeClients.values.toList() }
        for (reg in snapshot) {
            reg.usbReaderSession?.closeAllHandles()
            val data = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR_CLIENT)
                data.writeString(volumeId.toString())
                reg.token.transact(TX_CLIENT_USB_DETACHED, data, null, IBinder.FLAG_ONEWAY)
            } catch (t: Throwable) {
                Timber.d(t, "Failed to push TX_CLIENT_USB_DETACHED to :xrplayer client")
            } finally {
                data.recycle()
            }
        }
    }

    fun forceCloseAllXrClients(expectedEpoch: Long) {
        if (!appPreferences.isMainProcess) return
        runCatching { pluginSessionDelegate?.get()?.revokeAllSessions() }
        val snapshot = synchronized(lock) { activeClients.values.toList() }
        if (snapshot.isEmpty()) return
        for (reg in snapshot) {
            reg.usbReaderSession?.closeAllHandles()
        }
        val targetTokens = snapshot.map { it.token }.toSet()
        val targetPids = snapshot.map { it.pid }.filter { it > 0 && it != Process.myPid() }.toSet()
        for (reg in snapshot) {
            val data = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR_CLIENT)
                reg.token.transact(TX_CLIENT_FORCE_CLOSE, data, null, IBinder.FLAG_ONEWAY)
            } catch (t: Throwable) {
                Timber.d(t, "Failed to send onForceClose to :xrplayer client")
            } finally {
                data.recycle()
            }
        }
        if (targetPids.isNotEmpty()) {
            scope.launch {
                delay(forceCloseFallbackDelayMs)
                val stillAlivePids = synchronized(lock) {
                    val activeNewerPids = activeClients.values
                        .filter { it.token !in targetTokens }
                        .map { it.pid }
                        .toSet()
                    activeClients.values
                        .filter { it.token in targetTokens && it.pid in targetPids && it.pid !in activeNewerPids }
                        .map { it.pid }
                        .toSet()
                }
                if (stillAlivePids.isEmpty()) return@launch
                val isLocked = appLockManager.get().lockState.value == AppLockManager.LockState.LOCKED
                if (!isLocked && sessionActivationCoordinator.get().sessionEpoch.get() != expectedEpoch) return@launch
                killPidsAction(stillAlivePids)
            }
        }
    }

    private fun killXrPlayerProcessPids(pids: Set<Int>) {
        val am = context.getSystemService(ActivityManager::class.java) ?: return
        val xrProcessName = "${context.packageName}:xrplayer"
        val running = runCatching { am.runningAppProcesses }.getOrNull().orEmpty()
        for (proc in running) {
            if (proc.processName == xrProcessName && proc.pid in pids) {
                Timber.w("XrPlayerSessionCoordinator: force-killing unresponsive :xrplayer pid=%d", proc.pid)
                runCatching { Process.killProcess(proc.pid) }
            }
        }
    }

    internal fun handleClientSetPendingSyncPlayLeave(serverId: String, userId: String, expectedSessionEpoch: Long) {
        xrProcessPreferenceBridge.get().setPendingSyncPlayLeave(serverId, userId, expectedSessionEpoch)
    }

    internal fun handleClientClearPendingSyncPlayLeave(serverId: String, userId: String, expectedSessionEpoch: Long) {
        xrProcessPreferenceBridge.get().clearPendingSyncPlayLeave(serverId, userId, expectedSessionEpoch)
    }

    internal fun handleClientSetSeriesLanguageOverride(seriesId: String, override: SeriesLanguageOverride?) {
        xrProcessPreferenceBridge.get().setSeriesLanguageOverride(seriesId, override)
    }

    internal fun handleClientSetPlayerMaxBitrate(bitrate: Long) {
        xrProcessPreferenceBridge.get().setPlayerMaxBitrate(bitrate)
    }

    internal fun handleClientRecordVoiceTelemetry(entry: VoiceTelemetryEntry) {
        xrProcessPreferenceBridge.get().recordVoiceTelemetry(entry)
    }

    internal fun handleClientReportStopAndMaybeRunHygiene(
        sourceType: XrProcessPreferenceBridge.StopSourceType,
        itemId: UUID?,
        localMediaId: Long?,
        networkVideoId: String?,
        positionMs: Long,
        durationMs: Long,
        playedPercentage: Int,
        markedPlayed: Boolean,
        runHygiene: Boolean,
        serverId: String?,
        userId: UUID?,
        expectedSessionEpoch: Long,
    ) {
        xrProcessPreferenceBridge.get().reportStopAndMaybeRunHygiene(
            sourceType = sourceType,
            itemId = itemId,
            localMediaId = localMediaId,
            networkVideoId = networkVideoId,
            positionMs = positionMs,
            durationMs = durationMs,
            playedPercentage = playedPercentage,
            markedPlayed = markedPlayed,
            runHygiene = runHygiene,
            serverId = serverId,
            userId = userId,
            expectedSessionEpoch = expectedSessionEpoch,
        )
    }

    private fun armModalWatchdog(durationMs: Long) {
        val now = SystemClock.elapsedRealtime()
        modalWatchdogDeadlineElapsedMs = now + durationMs
        modalWatchdogJob?.cancel()
        modalWatchdogJob = scope.launch {
            while (SystemClock.elapsedRealtime() < modalWatchdogDeadlineElapsedMs) {
                if (!isDeviceInteractive()) {
                    modalWatchdogDeadlineElapsedMs = 0L
                    break
                }
                delay(MODAL_WATCHDOG_TICK_MS)
            }
            modalWatchdogDeadlineElapsedMs = 0L
            synchronized(lock) {
                activeClients.values.forEach { it.permissionPromptPending = false }
            }
            evaluateAppBackgroundedLockedOrDeferred()
        }
    }

    private fun scheduleDeferredLock(graceMs: Long) {
        synchronized(lock) {
            pendingLockJob?.cancel()
            pendingLockJob = scope.launch {
                delay(graceMs)
                evaluateAppBackgroundedLockedOrDeferred()
            }
        }
    }

    private fun evaluateAppBackgroundedLockedOrDeferred() {
        if (!appPreferences.isMainProcess) return
        val now = SystemClock.elapsedRealtime()
        val shouldDefer = synchronized(lock) {
            if (startedMainActivities.isNotEmpty()) return
            val hasPendingPrompt = activeClients.values.any { it.permissionPromptPending }
            activeClients.isNotEmpty() ||
                (isDeviceInteractive() && now < pendingXrLaunchUntilElapsedMs) ||
                (isDeviceInteractive() && (systemModalGraceState.activeCount.value > 0 || hasPendingPrompt)) ||
                (isDeviceInteractive() && now < modalWatchdogDeadlineElapsedMs)
        }
        if (!shouldDefer) {
            appLockManager.get().onAppBackgrounded()
        }
    }

    internal fun isClientRegisteredAndUnlocked(clientToken: IBinder): Boolean {
        if (!appPreferences.isMainProcess) return false
        val lockManager = appLockManager.get()
        lockManager.refreshState()
        if (lockManager.lockState.value == AppLockManager.LockState.LOCKED) return false
        return synchronized(lock) { activeClients.containsKey(clientToken) }
    }

    internal fun pluginFetchPlan(clientToken: IBinder, playbackSessionId: String): Pair<Int, PluginPlaybackPlan?> {
        if (!isClientRegisteredAndUnlocked(clientToken)) return XrPluginBinderStatus.STATUS_LOCKED to null
        val delegate = pluginSessionDelegate?.get() ?: return XrPluginBinderStatus.STATUS_PLUGIN_ERROR to null
        return delegate.fetchPlanForClient(clientToken, playbackSessionId)
    }

    internal fun pluginResolveItem(
        clientToken: IBinder,
        pluginId: String,
        videoUrl: String,
        itemId: String,
    ): Pair<Int, PreparedPluginSession?> {
        if (!isClientRegisteredAndUnlocked(clientToken)) return XrPluginBinderStatus.STATUS_LOCKED to null
        val delegate = pluginSessionDelegate?.get() ?: return XrPluginBinderStatus.STATUS_PLUGIN_ERROR to null
        return delegate.resolveItemForClient(clientToken, pluginId, videoUrl, itemId)
    }

    internal fun pluginTickTracker(clientToken: IBinder, playbackSessionId: String, positionSeconds: Long): Int {
        if (!isClientRegisteredAndUnlocked(clientToken)) return XrPluginBinderStatus.STATUS_LOCKED
        val delegate = pluginSessionDelegate?.get() ?: return XrPluginBinderStatus.STATUS_PLUGIN_ERROR
        return delegate.tickTracker(clientToken, playbackSessionId, positionSeconds)
    }

    internal fun pluginRefreshStream(
        clientToken: IBinder,
        playbackSessionId: String,
        failedUrl: String,
        httpCode: Int,
    ): Pair<Int, PluginPlaybackPlan?> {
        if (!isClientRegisteredAndUnlocked(clientToken)) return XrPluginBinderStatus.STATUS_LOCKED to null
        val delegate = pluginSessionDelegate?.get() ?: return XrPluginBinderStatus.STATUS_PLUGIN_ERROR to null
        return delegate.refreshStreamForClient(clientToken, playbackSessionId, failedUrl, httpCode)
    }

    internal fun pluginEndSession(clientToken: IBinder, playbackSessionId: String): Int {
        if (!appPreferences.isMainProcess) return XrPluginBinderStatus.STATUS_LOCKED
        val delegate = pluginSessionDelegate?.get() ?: return XrPluginBinderStatus.STATUS_PLUGIN_ERROR
        return delegate.endSession(clientToken, playbackSessionId)
    }

    internal fun pluginExecuteWidevineDrm(
        clientToken: IBinder,
        playbackSessionId: String,
        isProvisioning: Boolean,
        url: String,
        requestBody: ByteArray,
    ): Triple<Int, Int, ByteArray> {
        if (!isClientRegisteredAndUnlocked(clientToken)) {
            return Triple(XrPluginBinderStatus.STATUS_LOCKED, 0, ByteArray(0))
        }
        val delegate = pluginSessionDelegate?.get()
            ?: return Triple(XrPluginBinderStatus.STATUS_PLUGIN_ERROR, 0, ByteArray(0))
        return delegate.executeWidevineDrm(clientToken, playbackSessionId, isProvisioning, url, requestBody)
    }

    fun handleClientDiagnosticsLine(priority: Int, tag: String?, message: String) {
        if (!appPreferences.isMainProcess) return
        if (!appPreferences.getValue(appPreferences.loggingEnabled)) return
        val safeTag = tag?.take(48)?.ifBlank { "XrPlayer" } ?: "XrPlayer"
        val safeMessage = message.take(1024)
        Timber.tag("xrplayer:$safeTag").log(priority, "%s", safeMessage)
    }

    private fun isDeviceInteractive(): Boolean {
        val pm = context.getSystemService(PowerManager::class.java) ?: return true
        return runCatching { pm.isInteractive }.getOrDefault(true)
    }

    companion object {
        const val XR_PLAYER_ACTIVITY_FQCN = "dev.jdtech.jellyfin.player.xr.XrPlayerActivity"
        const val XR_FCAST_INBOUND_ACTIVITY_FQCN = "dev.jdtech.jellyfin.player.xr.XrFCastInboundPlayerActivity"

        val XR_PLAYER_ACTIVITY_CLASSES: Set<String> = setOf(
            XR_PLAYER_ACTIVITY_FQCN,
            XR_FCAST_INBOUND_ACTIVITY_FQCN,
        )

        internal const val DESCRIPTOR_SERVICE = "dev.jdtech.jellyfin.core.util.IXrPlayerSessionService"
        internal const val DESCRIPTOR_CLIENT = "dev.jdtech.jellyfin.core.util.IXrPlayerSessionClient"

        internal const val TX_REGISTER_SESSION = IBinder.FIRST_CALL_TRANSACTION + 0
        internal const val TX_UNREGISTER_SESSION = IBinder.FIRST_CALL_TRANSACTION + 1
        internal const val TX_REQUEST_EPHEMERAL_DEK = IBinder.FIRST_CALL_TRANSACTION + 2
        internal const val TX_SET_PERMISSION_PROMPT_PENDING = IBinder.FIRST_CALL_TRANSACTION + 3
        internal const val TX_NOTIFY_PENDING_LAUNCH = IBinder.FIRST_CALL_TRANSACTION + 4
        internal const val TX_SET_PENDING_SYNCPLAY_LEAVE = IBinder.FIRST_CALL_TRANSACTION + 5
        internal const val TX_CLEAR_PENDING_SYNCPLAY_LEAVE = IBinder.FIRST_CALL_TRANSACTION + 6
        internal const val TX_SET_SERIES_LANG_OVERRIDE = IBinder.FIRST_CALL_TRANSACTION + 7
        internal const val TX_SET_PLAYER_MAX_BITRATE = IBinder.FIRST_CALL_TRANSACTION + 8
        internal const val TX_RECORD_VOICE_TELEMETRY = IBinder.FIRST_CALL_TRANSACTION + 9
        internal const val TX_REPORT_STOP_AND_HYGIENE = IBinder.FIRST_CALL_TRANSACTION + 10
        internal const val TX_GET_USB_READER_BINDER = IBinder.FIRST_CALL_TRANSACTION + 11
        internal const val TX_FORWARD_DIAGNOSTICS_LINE = IBinder.FIRST_CALL_TRANSACTION + 12
        internal const val TX_FETCH_PLUGIN_PLAYBACK_PLAN = IBinder.FIRST_CALL_TRANSACTION + 13
        internal const val TX_RESOLVE_PLUGIN_ITEM = IBinder.FIRST_CALL_TRANSACTION + 14
        internal const val TX_TICK_PLUGIN_PLAYBACK_TRACKER = IBinder.FIRST_CALL_TRANSACTION + 15
        internal const val TX_REFRESH_PLUGIN_STREAM = IBinder.FIRST_CALL_TRANSACTION + 16
        internal const val TX_END_PLUGIN_PLAYBACK_SESSION = IBinder.FIRST_CALL_TRANSACTION + 17
        internal const val TX_EXECUTE_PLUGIN_WIDEVINE_DRM = IBinder.FIRST_CALL_TRANSACTION + 18

        internal val pluginIpcJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        private val pfdPipeExecutor = Executors.newCachedThreadPool { r ->
            Thread(r, "XrBinderPfdPipe").apply { isDaemon = true }
        }

        internal fun writeFramedBytes(reply: Parcel?, bytes: ByteArray) {
            if (reply == null) return
            if (bytes.size <= XrPluginBinderStatus.INLINE_PAYLOAD_LIMIT_BYTES) {
                reply.writeInt(XrPluginBinderStatus.PAYLOAD_INLINE)
                reply.writeByteArray(bytes)
            } else {
                val pipe = ParcelFileDescriptor.createPipe()
                val readPfd = pipe[0]
                val writePfd = pipe[1]
                pfdPipeExecutor.execute {
                    runCatching {
                        ParcelFileDescriptor.AutoCloseOutputStream(writePfd).use { os ->
                            os.write(bytes)
                            os.flush()
                        }
                    }
                }
                reply.writeInt(XrPluginBinderStatus.PAYLOAD_PFD)
                readPfd.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE)
            }
        }

        internal fun readFramedBytes(reply: Parcel): ByteArray {
            return when (reply.readInt()) {
                XrPluginBinderStatus.PAYLOAD_INLINE -> reply.createByteArray() ?: ByteArray(0)
                XrPluginBinderStatus.PAYLOAD_PFD -> {
                    val pfd = ParcelFileDescriptor.CREATOR.createFromParcel(reply)
                    ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
                }
                else -> ByteArray(0)
            }
        }

        internal const val TX_CLIENT_SESSION_UPDATED = IBinder.FIRST_CALL_TRANSACTION + 100
        internal const val TX_CLIENT_FORCE_CLOSE = IBinder.FIRST_CALL_TRANSACTION + 101
        internal const val TX_CLIENT_USB_DETACHED = IBinder.FIRST_CALL_TRANSACTION + 102

        internal const val DEK_STATUS_LOCKED_REJECTED = 0
        internal const val DEK_STATUS_GRANTED = 1
        internal const val DEK_STATUS_NOT_NEEDED = 2
        internal const val DEK_STATUS_UNAVAILABLE = 3

        private const val PENDING_LAUNCH_GRACE_MS = 8_000L
        private const val MODAL_GRACE_MAX_MS = 20_000L
        private const val MODAL_WATCHDOG_TICK_MS = 500L
        private const val HANDOFF_GRACE_MS = 2_000L
        private const val FORCE_CLOSE_FALLBACK_MS = 500L
    }
}

private object NoOpXrPluginSessionDelegate : XrPluginSessionDelegate {
    override fun fetchPlanForClient(clientToken: IBinder, playbackSessionId: String) =
        XrPluginBinderStatus.STATUS_SESSION_NOT_FOUND to null

    override fun resolveItemForClient(clientToken: IBinder, pluginId: String, videoUrl: String, itemId: String) =
        XrPluginBinderStatus.STATUS_PLUGIN_ERROR to null

    override fun tickTracker(clientToken: IBinder, playbackSessionId: String, positionSeconds: Long) =
        XrPluginBinderStatus.STATUS_OK

    override fun refreshStreamForClient(clientToken: IBinder, playbackSessionId: String, failedUrl: String, httpCode: Int) =
        XrPluginBinderStatus.STATUS_SESSION_NOT_FOUND to null

    override fun endSession(clientToken: IBinder, playbackSessionId: String) =
        XrPluginBinderStatus.STATUS_OK

    override fun executeWidevineDrm(
        clientToken: IBinder,
        playbackSessionId: String,
        isProvisioning: Boolean,
        url: String,
        requestBody: ByteArray,
    ) = Triple(XrPluginBinderStatus.STATUS_PLUGIN_ERROR, 0, ByteArray(0))

    override fun revokeClientSessions(clientToken: IBinder) = Unit
    override fun revokeAllSessions() = Unit
}

@AndroidEntryPoint
class XrPlayerSessionService : Service() {

    @Inject
    lateinit var coordinator: XrPlayerSessionCoordinator

    @Inject
    lateinit var usbVolumeManager: dagger.Lazy<dev.jdtech.jellyfin.usb.UsbVolumeManager>

    @Inject
    lateinit var appLockObserver: dev.spatialfin.unified.applock.AppLockObserver

    private var usbDetachRelayJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        usbDetachRelayJob = CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            usbVolumeManager.get().observeDetachEvents().collect { volumeId ->
                coordinator.notifyUsbDetached(volumeId)
            }
        }
    }

    override fun onDestroy() {
        usbDetachRelayJob?.cancel()
        usbDetachRelayJob = null
        super.onDestroy()
    }

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                return true
            }
            if (Binder.getCallingUid() != Process.myUid()) {
                throw SecurityException("XrPlayerSessionService rejects cross-UID caller")
            }
            return when (code) {
                XrPlayerSessionCoordinator.TX_REGISTER_SESSION -> {
                    data.enforceInterface(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                    val token = data.readStrongBinder()
                    val result = coordinator.registerSession(token, Binder.getCallingPid())
                    reply?.writeNoException()
                    when (result) {
                        is RegisterSessionResult.Registered -> {
                            reply?.writeInt(1)
                            reply?.writeLong(result.authoritativeSessionEpoch)
                            reply?.writeString(result.activeBaseUrl)
                            reply?.writeInt(if (result.loggingEnabled) 1 else 0)
                        }
                        RegisterSessionResult.Rejected -> {
                            reply?.writeInt(0)
                        }
                    }
                    true
                }
                XrPlayerSessionCoordinator.TX_UNREGISTER_SESSION -> {
                    data.enforceInterface(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                    val token = data.readStrongBinder()
                    val isFinishing = data.readInt() != 0
                    val shouldFinish = coordinator.unregisterSession(token, isFinishing)
                    reply?.writeNoException()
                    reply?.writeInt(if (shouldFinish) 1 else 0)
                    true
                }
                XrPlayerSessionCoordinator.TX_REQUEST_EPHEMERAL_DEK -> {
                    data.enforceInterface(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                    val token = data.readStrongBinder()
                    val isOfflineLocal = if (data.dataAvail() >= 4) data.readInt() != 0 else true
                    val result = coordinator.requestEphemeralDek(token, isOfflineLocal)
                    reply?.writeNoException()
                    when (result) {
                        EphemeralDekResult.LockedRejected ->
                            reply?.writeInt(XrPlayerSessionCoordinator.DEK_STATUS_LOCKED_REJECTED)
                        is EphemeralDekResult.DekGranted -> {
                            try {
                                reply?.writeInt(XrPlayerSessionCoordinator.DEK_STATUS_GRANTED)
                                reply?.writeByteArray(result.dek)
                            } finally {
                                result.dek.fill(0)
                            }
                        }
                        EphemeralDekResult.NotNeeded ->
                            reply?.writeInt(XrPlayerSessionCoordinator.DEK_STATUS_NOT_NEEDED)
                        EphemeralDekResult.Unavailable ->
                            reply?.writeInt(XrPlayerSessionCoordinator.DEK_STATUS_UNAVAILABLE)
                    }
                    true
                }
                XrPlayerSessionCoordinator.TX_SET_PERMISSION_PROMPT_PENDING -> {
                    data.enforceInterface(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                    val token = data.readStrongBinder()
                    val pending = data.readInt() != 0
                    val maxGraceMs = if (data.dataAvail() >= 8) data.readLong() else 0L
                    if (pending && maxGraceMs > 0L) {
                        coordinator.setExtendedModalGracePending(token, maxGraceMs)
                    } else {
                        coordinator.setPermissionPromptPending(token, pending)
                    }
                    reply?.writeNoException()
                    true
                }
                XrPlayerSessionCoordinator.TX_NOTIFY_PENDING_LAUNCH -> {
                    data.enforceInterface(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                    val targetClass = data.readString()
                    val launchIntent = targetClass?.let {
                        Intent().setClassName(packageName, it)
                    }
                    coordinator.notifyPendingLaunch(launchIntent)
                    reply?.writeNoException()
                    true
                }
                XrPlayerSessionCoordinator.TX_SET_PENDING_SYNCPLAY_LEAVE -> {
                    data.enforceInterface(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                    val serverId = data.readString().orEmpty()
                    val userId = data.readString().orEmpty()
                    val expectedEpoch = data.readLong()
                    if (serverId.isNotBlank() && userId.isNotBlank()) {
                        coordinator.handleClientSetPendingSyncPlayLeave(serverId, userId, expectedEpoch)
                    }
                    reply?.writeNoException()
                    true
                }
                XrPlayerSessionCoordinator.TX_CLEAR_PENDING_SYNCPLAY_LEAVE -> {
                    data.enforceInterface(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                    val serverId = data.readString().orEmpty()
                    val userId = data.readString().orEmpty()
                    val expectedEpoch = data.readLong()
                    coordinator.handleClientClearPendingSyncPlayLeave(serverId, userId, expectedEpoch)
                    reply?.writeNoException()
                    true
                }
                XrPlayerSessionCoordinator.TX_SET_SERIES_LANG_OVERRIDE -> {
                    data.enforceInterface(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                    val seriesId = data.readString().orEmpty()
                    val hasOverride = data.readInt() != 0
                    val override = if (hasOverride) {
                        val audioLang = data.readString()
                        val audioSig = data.readString()
                        val subLang = data.readString()
                        val subSig = data.readString()
                        val subEnabledFlag = data.readInt()
                        val subEnabled = when (subEnabledFlag) {
                            1 -> true
                            0 -> false
                            else -> null
                        }
                        SeriesLanguageOverride(
                            audioLanguageCode = audioLang,
                            audioTrackSignature = audioSig,
                            subtitleLanguageCode = subLang,
                            subtitleTrackSignature = subSig,
                            subtitlesEnabled = subEnabled,
                        )
                    } else {
                        null
                    }
                    if (seriesId.isNotBlank()) {
                        coordinator.handleClientSetSeriesLanguageOverride(seriesId, override)
                    }
                    reply?.writeNoException()
                    true
                }
                XrPlayerSessionCoordinator.TX_SET_PLAYER_MAX_BITRATE -> {
                    data.enforceInterface(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                    val bitrate = data.readLong()
                    coordinator.handleClientSetPlayerMaxBitrate(bitrate)
                    reply?.writeNoException()
                    true
                }
                XrPlayerSessionCoordinator.TX_RECORD_VOICE_TELEMETRY -> {
                    data.enforceInterface(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                    val entry = VoiceTelemetryEntry(
                        transcript = data.readString().orEmpty(),
                        normalizedTranscript = data.readString().orEmpty(),
                        action = data.readString().orEmpty(),
                        strategy = data.readString().orEmpty(),
                        latencyMs = data.readLong(),
                        success = data.readInt() != 0,
                        retry = data.readInt() != 0,
                        timestampMs = data.readLong(),
                        selectedSkill = data.readString().orEmpty(),
                        validatedInput = data.readString().orEmpty(),
                        resultDisposition = data.readString().orEmpty(),
                        details = data.readString().orEmpty(),
                    )
                    coordinator.handleClientRecordVoiceTelemetry(entry)
                    reply?.writeNoException()
                    true
                }
                XrPlayerSessionCoordinator.TX_REPORT_STOP_AND_HYGIENE -> {
                    data.enforceInterface(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                    val sourceType = runCatching {
                        XrProcessPreferenceBridge.StopSourceType.valueOf(data.readString().orEmpty())
                    }.getOrDefault(XrProcessPreferenceBridge.StopSourceType.JELLYFIN)
                    val itemId = data.readString()?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                    val hasLocalMediaId = data.readInt() != 0
                    val localMediaId = if (hasLocalMediaId) data.readLong() else null
                    val networkVideoId = data.readString()
                    val positionMs = data.readLong()
                    val durationMs = data.readLong()
                    val playedPercentage = data.readInt()
                    val markedPlayed = data.readInt() != 0
                    val runHygiene = data.readInt() != 0
                    val serverId = data.readString()
                    val userId = data.readString()?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                    val expectedEpoch = data.readLong()
                    coordinator.handleClientReportStopAndMaybeRunHygiene(
                        sourceType = sourceType,
                        itemId = itemId,
                        localMediaId = localMediaId,
                        networkVideoId = networkVideoId,
                        positionMs = positionMs,
                        durationMs = durationMs,
                        playedPercentage = playedPercentage,
                        markedPlayed = markedPlayed,
                        runHygiene = runHygiene,
                        serverId = serverId,
                        userId = userId,
                        expectedSessionEpoch = expectedEpoch,
                    )
                    reply?.writeNoException()
                    true
                }
                XrPlayerSessionCoordinator.TX_GET_USB_READER_BINDER -> {
                    data.enforceInterface(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                    val token = data.readStrongBinder()
                    val usbBinder = coordinator.getOrCreateUsbReaderBinder(
                        clientToken = token,
                        usbVolumeManager = usbVolumeManager.get(),
                        appLockObserver = appLockObserver,
                    )
                    reply?.writeNoException()
                    reply?.writeStrongBinder(usbBinder)
                    true
                }
                XrPlayerSessionCoordinator.TX_FORWARD_DIAGNOSTICS_LINE -> {
                    data.enforceInterface(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                    val priority = data.readInt()
                    val tag = data.readString()
                    val message = data.readString().orEmpty()
                    coordinator.handleClientDiagnosticsLine(priority, tag, message)
                    reply?.writeNoException()
                    true
                }
                XrPlayerSessionCoordinator.TX_FETCH_PLUGIN_PLAYBACK_PLAN -> {
                    data.enforceInterface(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                    val token = data.readStrongBinder()
                    val sessionId = data.readString().orEmpty()
                    val (status, plan) = coordinator.pluginFetchPlan(token, sessionId)
                    reply?.writeNoException()
                    reply?.writeInt(status)
                    if (status == XrPluginBinderStatus.STATUS_OK && plan != null) {
                        val bytes = XrPlayerSessionCoordinator.pluginIpcJson.encodeToString(plan).toByteArray(Charsets.UTF_8)
                        XrPlayerSessionCoordinator.writeFramedBytes(reply, bytes)
                    }
                    true
                }
                XrPlayerSessionCoordinator.TX_RESOLVE_PLUGIN_ITEM -> {
                    data.enforceInterface(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                    val token = data.readStrongBinder()
                    val pluginId = data.readString().orEmpty()
                    val videoUrl = data.readString().orEmpty()
                    val itemId = data.readString().orEmpty()
                    val (status, prepared) = coordinator.pluginResolveItem(token, pluginId, videoUrl, itemId)
                    reply?.writeNoException()
                    reply?.writeInt(status)
                    if (status == XrPluginBinderStatus.STATUS_OK && prepared != null) {
                        val bytes = XrPlayerSessionCoordinator.pluginIpcJson.encodeToString(prepared).toByteArray(Charsets.UTF_8)
                        XrPlayerSessionCoordinator.writeFramedBytes(reply, bytes)
                    }
                    true
                }
                XrPlayerSessionCoordinator.TX_TICK_PLUGIN_PLAYBACK_TRACKER -> {
                    data.enforceInterface(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                    val token = data.readStrongBinder()
                    val sessionId = data.readString().orEmpty()
                    val positionSeconds = data.readLong()
                    val status = coordinator.pluginTickTracker(token, sessionId, positionSeconds)
                    reply?.writeNoException()
                    reply?.writeInt(status)
                    true
                }
                XrPlayerSessionCoordinator.TX_REFRESH_PLUGIN_STREAM -> {
                    data.enforceInterface(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                    val token = data.readStrongBinder()
                    val sessionId = data.readString().orEmpty()
                    val failedUrl = data.readString().orEmpty()
                    val httpCode = data.readInt()
                    val (status, plan) = coordinator.pluginRefreshStream(token, sessionId, failedUrl, httpCode)
                    reply?.writeNoException()
                    reply?.writeInt(status)
                    if (status == XrPluginBinderStatus.STATUS_OK && plan != null) {
                        val bytes = XrPlayerSessionCoordinator.pluginIpcJson.encodeToString(plan).toByteArray(Charsets.UTF_8)
                        XrPlayerSessionCoordinator.writeFramedBytes(reply, bytes)
                    }
                    true
                }
                XrPlayerSessionCoordinator.TX_END_PLUGIN_PLAYBACK_SESSION -> {
                    data.enforceInterface(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                    val token = data.readStrongBinder()
                    val sessionId = data.readString().orEmpty()
                    val status = coordinator.pluginEndSession(token, sessionId)
                    reply?.writeNoException()
                    reply?.writeInt(status)
                    true
                }
                XrPlayerSessionCoordinator.TX_EXECUTE_PLUGIN_WIDEVINE_DRM -> {
                    data.enforceInterface(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                    val token = data.readStrongBinder()
                    val sessionId = data.readString().orEmpty()
                    val isProvisioning = data.readInt() != 0
                    val url = data.readString().orEmpty()
                    val requestBody = data.createByteArray() ?: ByteArray(0)
                    val (status, httpCode, respBody) = coordinator.pluginExecuteWidevineDrm(
                        token,
                        sessionId,
                        isProvisioning,
                        url,
                        requestBody,
                    )
                    reply?.writeNoException()
                    reply?.writeInt(status)
                    if (status == XrPluginBinderStatus.STATUS_OK) {
                        reply?.writeInt(httpCode)
                        XrPlayerSessionCoordinator.writeFramedBytes(reply, respBody)
                    }
                    true
                }
                else -> super.onTransact(code, data, reply, flags)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder
}

/**
 * `:xrplayer`-side Binder client + main-process launch-arming bridge.
 */
object XrPlayerSessionClient {

    interface SessionCallbacks {
        fun onRegistered(result: RegisterSessionResult)
        fun onMainSessionUpdated(newSessionEpoch: Long, newBaseUrl: String?)
        fun onForceClose()
        fun onBindFailed(reason: String)
    }

    private val bindExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "XrPlayerSessionBind").apply { isDaemon = true }
    }

    @Volatile
    private var mainProcessCoordinator: XrPlayerSessionCoordinator? = null

    @Volatile
    private var activeBinder: IBinder? = null

    @Volatile
    private var activeConnection: ServiceConnection? = null

    @Volatile
    private var activeClientToken: IBinder? = null

    @Volatile
    private var activeCallbacks: SessionCallbacks? = null

    @Volatile
    private var boundAppContext: Context? = null

    @Volatile
    private var connectLatch: CountDownLatch = CountDownLatch(0)

    private val pendingIpcQueue = ConcurrentLinkedQueue<(IBinder) -> Unit>()

    private val diagnosticsLock = Any()
    private val preBindDiagnosticsRing = ArrayDeque<Triple<Int, String?, String>>(MAX_PRE_BIND_DIAGNOSTICS_LINES)
    @Volatile private var diagnosticsRegistrationResolved = false
    @Volatile private var diagnosticsForwardingEnabled = false
    @Volatile private var diagnosticsTreeInstalled = false

    private const val MAX_PRE_BIND_DIAGNOSTICS_LINES = 64

    /**
     * Plants a single allowlisted [Timber.Tree] inside `:xrplayer` that forwards `WARN`/`ERROR`
     * lines and `subtitle:` lifecycle summaries over Binder IPC to `:main`'s single log sink.
     * Pre-bind lines buffer in a bounded 64-entry ring until [RegisterSessionResult.Registered]
     * resolves `loggingEnabled`.
     */
    fun installDiagnosticsTreeOnce() {
        if (diagnosticsTreeInstalled || mainProcessCoordinator != null) return
        synchronized(diagnosticsLock) {
            if (diagnosticsTreeInstalled || mainProcessCoordinator != null) return
            diagnosticsTreeInstalled = true
            Timber.plant(
                object : Timber.Tree() {
                    override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                        if (!shouldForwardDiagnosticsLine(priority, message)) return
                        val full = if (t != null) "$message (${t.javaClass.simpleName}: ${t.message})" else message
                        forwardDiagnosticsLine(priority, tag, full)
                    }
                },
            )
        }
    }

    internal fun shouldForwardDiagnosticsLine(priority: Int, message: String): Boolean =
        priority >= android.util.Log.WARN ||
            message.startsWith("subtitle:") ||
            message.startsWith("LocalSyncPlay:")

    fun forwardDiagnosticsLine(priority: Int, tag: String?, message: String) {
        if (mainProcessCoordinator != null) return
        if (!shouldForwardDiagnosticsLine(priority, message)) return
        val capped = message.take(1024)
        val shouldSendNow: Boolean
        synchronized(diagnosticsLock) {
            if (!diagnosticsRegistrationResolved) {
                if (preBindDiagnosticsRing.size >= MAX_PRE_BIND_DIAGNOSTICS_LINES) {
                    preBindDiagnosticsRing.removeFirst()
                }
                preBindDiagnosticsRing.addLast(Triple(priority, tag, capped))
                return
            }
            shouldSendNow = diagnosticsForwardingEnabled
        }
        if (!shouldSendNow) return
        val binder = activeBinder ?: return
        if (!binder.isBinderAlive) return
        bindExecutor.execute { sendDiagnosticsLine(binder, priority, tag, capped) }
    }

    private fun onDiagnosticsRegistrationResolved(binder: IBinder?, loggingEnabled: Boolean) {
        val buffered: List<Triple<Int, String?, String>>
        synchronized(diagnosticsLock) {
            diagnosticsRegistrationResolved = true
            diagnosticsForwardingEnabled = loggingEnabled
            buffered = if (loggingEnabled) preBindDiagnosticsRing.toList() else emptyList()
            preBindDiagnosticsRing.clear()
        }
        if (loggingEnabled && binder != null && binder.isBinderAlive && buffered.isNotEmpty()) {
            for ((priority, tag, msg) in buffered) {
                sendDiagnosticsLine(binder, priority, tag, msg)
            }
        }
    }

    private fun sendDiagnosticsLine(binder: IBinder, priority: Int, tag: String?, message: String) {
        if (!binder.isBinderAlive) return
        val data = Parcel.obtain()
        try {
            data.writeInterfaceToken(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
            data.writeInt(priority)
            data.writeString(tag)
            data.writeString(message)
            binder.transact(
                XrPlayerSessionCoordinator.TX_FORWARD_DIAGNOSTICS_LINE,
                data,
                null,
                IBinder.FLAG_ONEWAY,
            )
        } catch (_: Throwable) {
            // Never log from the log-forwarding path to avoid recursion.
        } finally {
            data.recycle()
        }
    }

    // Read-through shadow state in :xrplayer so cross-episode transitions and reopened dialogs
    // observe writes immediately without waiting on main-process SharedPreferences propagation.
    private val shadowSeriesLanguageOverrides = ConcurrentHashMap<String, SeriesLanguageOverride>()
    private val shadowClearedSeriesLanguageOverrides = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var shadowPlayerMaxBitrate: Long? = null

    @Volatile
    private var ipcUsbObjectReader: dev.jdtech.jellyfin.usb.IpcUsbObjectReader? = null

    fun attachIpcUsbObjectReader(reader: dev.jdtech.jellyfin.usb.IpcUsbObjectReader) {
        ipcUsbObjectReader = reader
        val binder = activeBinder
        val token = activeClientToken
        if (binder != null && binder.isBinderAlive && token != null) {
            bindExecutor.execute { refreshUsbReaderBinder(binder, token) }
        }
    }

    private fun refreshUsbReaderBinder(service: IBinder, token: IBinder) {
        val reader = ipcUsbObjectReader ?: return
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
            data.writeStrongBinder(token)
            service.transact(XrPlayerSessionCoordinator.TX_GET_USB_READER_BINDER, data, reply, 0)
            reply.readException()
            val usbBinder = reply.readStrongBinder()
            reader.attachRemoteBinder(usbBinder)
        } catch (t: Throwable) {
            Timber.w(t, "XrPlayerSessionClient: refreshUsbReaderBinder failed")
            reader.attachRemoteBinder(null)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun installMainProcessCoordinator(coordinator: XrPlayerSessionCoordinator) {
        mainProcessCoordinator = coordinator
    }

    fun notifyPendingLaunch(intent: Intent?) {
        if (intent == null) return
        val coordinator = mainProcessCoordinator
        if (coordinator != null) {
            coordinator.notifyPendingLaunch(intent)
            return
        }
        val component = intent.component ?: return
        if (component.className !in XrPlayerSessionCoordinator.XR_PLAYER_ACTIVITY_CLASSES) return
        val binder = activeBinder ?: return
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
            data.writeString(component.className)
            binder.transact(XrPlayerSessionCoordinator.TX_NOTIFY_PENDING_LAUNCH, data, reply, 0)
            reply.readException()
        } catch (t: Throwable) {
            Timber.w(t, "XrPlayerSessionClient: notifyPendingLaunch Binder call failed")
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun bindAndRegister(
        context: Context,
        callbacks: SessionCallbacks,
    ): Boolean {
        val appContext = context.applicationContext
        boundAppContext = appContext
        activeCallbacks = callbacks

        val existing = activeBinder
        val existingToken = activeClientToken
        if (existing != null && existing.isBinderAlive && existingToken != null) {
            bindExecutor.execute {
                val res = performRegister(existing, existingToken)
                if (res is RegisterSessionResult.Registered) {
                    refreshUsbReaderBinder(existing, existingToken)
                }
                flushPendingQueue(existing)
                callbacks.onRegistered(res)
            }
            return true
        }

        val token = createClientToken(callbacks)
        activeClientToken = token
        val latch = CountDownLatch(1)
        connectLatch = latch

        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (service == null) {
                    latch.countDown()
                    callbacks.onBindFailed("null_service_binder")
                    return
                }
                activeBinder = service
                latch.countDown()
                val res = performRegister(service, token)
                if (res is RegisterSessionResult.Registered) {
                    refreshUsbReaderBinder(service, token)
                }
                flushPendingQueue(service)
                callbacks.onRegistered(res)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                activeBinder = null
                ipcUsbObjectReader?.attachRemoteBinder(null)
                callbacks.onBindFailed("service_disconnected")
            }

            override fun onBindingDied(name: ComponentName?) {
                activeBinder = null
                ipcUsbObjectReader?.attachRemoteBinder(null)
                latch.countDown()
                callbacks.onBindFailed("binding_died")
            }

            override fun onNullBinding(name: ComponentName?) {
                activeBinder = null
                ipcUsbObjectReader?.attachRemoteBinder(null)
                latch.countDown()
                callbacks.onBindFailed("null_binding")
            }
        }
        activeConnection = connection

        val intent = Intent(appContext, XrPlayerSessionService::class.java)
        return try {
            val bound = appContext.bindService(
                intent,
                Context.BIND_AUTO_CREATE,
                bindExecutor,
                connection,
            )
            if (!bound) {
                latch.countDown()
                callbacks.onBindFailed("bind_returned_false")
            }
            bound
        } catch (t: Throwable) {
            latch.countDown()
            callbacks.onBindFailed("bind_exception:${t.javaClass.simpleName}")
            false
        }
    }

    fun requestEphemeralDek(isOfflineLocalDownload: Boolean = true): EphemeralDekResult {
        val binder = activeBinder ?: return EphemeralDekResult.LockedRejected
        val token = activeClientToken ?: return EphemeralDekResult.LockedRejected
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
            data.writeStrongBinder(token)
            data.writeInt(if (isOfflineLocalDownload) 1 else 0)
            binder.transact(XrPlayerSessionCoordinator.TX_REQUEST_EPHEMERAL_DEK, data, reply, 0)
            reply.readException()
            when (reply.readInt()) {
                XrPlayerSessionCoordinator.DEK_STATUS_GRANTED -> {
                    val bytes = reply.createByteArray()
                    if (bytes != null) EphemeralDekResult.DekGranted(bytes) else EphemeralDekResult.Unavailable
                }
                XrPlayerSessionCoordinator.DEK_STATUS_NOT_NEEDED -> EphemeralDekResult.NotNeeded
                XrPlayerSessionCoordinator.DEK_STATUS_UNAVAILABLE -> EphemeralDekResult.Unavailable
                else -> EphemeralDekResult.LockedRejected
            }
        } catch (t: Throwable) {
            Timber.w(t, "XrPlayerSessionClient: requestEphemeralDek failed")
            EphemeralDekResult.LockedRejected
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun fetchPluginPlaybackPlan(playbackSessionId: String): Pair<Int, PluginPlaybackPlan?> {
        val binder = activeBinder ?: return XrPluginBinderStatus.STATUS_LOCKED to null
        val token = activeClientToken ?: return XrPluginBinderStatus.STATUS_LOCKED to null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
            data.writeStrongBinder(token)
            data.writeString(playbackSessionId)
            binder.transact(XrPlayerSessionCoordinator.TX_FETCH_PLUGIN_PLAYBACK_PLAN, data, reply, 0)
            reply.readException()
            val status = reply.readInt()
            if (status == XrPluginBinderStatus.STATUS_OK) {
                val bytes = XrPlayerSessionCoordinator.readFramedBytes(reply)
                val plan = XrPlayerSessionCoordinator.pluginIpcJson.decodeFromString<PluginPlaybackPlan>(
                    String(bytes, Charsets.UTF_8),
                )
                status to plan
            } else {
                status to null
            }
        } catch (t: Throwable) {
            Timber.w(t, "XrPlayerSessionClient: fetchPluginPlaybackPlan failed")
            XrPluginBinderStatus.STATUS_PLUGIN_ERROR to null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun resolvePluginItem(
        pluginId: String,
        videoUrl: String,
        itemId: String,
    ): Pair<Int, PreparedPluginSession?> {
        val binder = activeBinder ?: return XrPluginBinderStatus.STATUS_LOCKED to null
        val token = activeClientToken ?: return XrPluginBinderStatus.STATUS_LOCKED to null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
            data.writeStrongBinder(token)
            data.writeString(pluginId)
            data.writeString(videoUrl)
            data.writeString(itemId)
            binder.transact(XrPlayerSessionCoordinator.TX_RESOLVE_PLUGIN_ITEM, data, reply, 0)
            reply.readException()
            val status = reply.readInt()
            if (status == XrPluginBinderStatus.STATUS_OK) {
                val bytes = XrPlayerSessionCoordinator.readFramedBytes(reply)
                val prepared = XrPlayerSessionCoordinator.pluginIpcJson.decodeFromString<PreparedPluginSession>(
                    String(bytes, Charsets.UTF_8),
                )
                status to prepared
            } else {
                status to null
            }
        } catch (t: Throwable) {
            Timber.w(t, "XrPlayerSessionClient: resolvePluginItem failed")
            XrPluginBinderStatus.STATUS_PLUGIN_ERROR to null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun tickPluginPlaybackTracker(playbackSessionId: String, positionSeconds: Long): Int {
        val binder = activeBinder ?: return XrPluginBinderStatus.STATUS_LOCKED
        val token = activeClientToken ?: return XrPluginBinderStatus.STATUS_LOCKED
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
            data.writeStrongBinder(token)
            data.writeString(playbackSessionId)
            data.writeLong(positionSeconds)
            binder.transact(XrPlayerSessionCoordinator.TX_TICK_PLUGIN_PLAYBACK_TRACKER, data, reply, 0)
            reply.readException()
            reply.readInt()
        } catch (t: Throwable) {
            Timber.d(t, "XrPlayerSessionClient: tickPluginPlaybackTracker failed")
            XrPluginBinderStatus.STATUS_PLUGIN_ERROR
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun refreshPluginStream(
        playbackSessionId: String,
        failedUrl: String,
        httpCode: Int,
    ): Pair<Int, PluginPlaybackPlan?> {
        val binder = activeBinder ?: return XrPluginBinderStatus.STATUS_LOCKED to null
        val token = activeClientToken ?: return XrPluginBinderStatus.STATUS_LOCKED to null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
            data.writeStrongBinder(token)
            data.writeString(playbackSessionId)
            data.writeString(failedUrl)
            data.writeInt(httpCode)
            binder.transact(XrPlayerSessionCoordinator.TX_REFRESH_PLUGIN_STREAM, data, reply, 0)
            reply.readException()
            val status = reply.readInt()
            if (status == XrPluginBinderStatus.STATUS_OK) {
                val bytes = XrPlayerSessionCoordinator.readFramedBytes(reply)
                val plan = XrPlayerSessionCoordinator.pluginIpcJson.decodeFromString<PluginPlaybackPlan>(
                    String(bytes, Charsets.UTF_8),
                )
                status to plan
            } else {
                status to null
            }
        } catch (t: Throwable) {
            Timber.w(t, "XrPlayerSessionClient: refreshPluginStream failed")
            XrPluginBinderStatus.STATUS_PLUGIN_ERROR to null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun endPluginPlaybackSession(playbackSessionId: String): Int {
        val binder = activeBinder ?: return XrPluginBinderStatus.STATUS_LOCKED
        val token = activeClientToken ?: return XrPluginBinderStatus.STATUS_LOCKED
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
            data.writeStrongBinder(token)
            data.writeString(playbackSessionId)
            binder.transact(XrPlayerSessionCoordinator.TX_END_PLUGIN_PLAYBACK_SESSION, data, reply, 0)
            reply.readException()
            reply.readInt()
        } catch (t: Throwable) {
            Timber.d(t, "XrPlayerSessionClient: endPluginPlaybackSession failed")
            XrPluginBinderStatus.STATUS_PLUGIN_ERROR
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun executePluginWidevineDrm(
        playbackSessionId: String,
        isProvisioning: Boolean,
        url: String,
        requestBody: ByteArray,
    ): Triple<Int, Int, ByteArray> {
        val binder = activeBinder ?: return Triple(XrPluginBinderStatus.STATUS_LOCKED, 0, ByteArray(0))
        val token = activeClientToken ?: return Triple(XrPluginBinderStatus.STATUS_LOCKED, 0, ByteArray(0))
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
            data.writeStrongBinder(token)
            data.writeString(playbackSessionId)
            data.writeInt(if (isProvisioning) 1 else 0)
            data.writeString(url)
            data.writeByteArray(requestBody)
            binder.transact(XrPlayerSessionCoordinator.TX_EXECUTE_PLUGIN_WIDEVINE_DRM, data, reply, 0)
            reply.readException()
            val status = reply.readInt()
            if (status == XrPluginBinderStatus.STATUS_OK) {
                val httpCode = reply.readInt()
                val bytes = XrPlayerSessionCoordinator.readFramedBytes(reply)
                Triple(status, httpCode, bytes)
            } else {
                Triple(status, 0, ByteArray(0))
            }
        } catch (t: Throwable) {
            Timber.w(t, "XrPlayerSessionClient: executePluginWidevineDrm failed")
            Triple(XrPluginBinderStatus.STATUS_PLUGIN_ERROR, 0, ByteArray(0))
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun setPermissionPromptPending(pending: Boolean, maxGraceMs: Long = 0L) {
        val token = activeClientToken ?: return
        enqueueOrSend { binder ->
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                data.writeStrongBinder(token)
                data.writeInt(if (pending) 1 else 0)
                if (pending && maxGraceMs > 0L) {
                    data.writeLong(maxGraceMs)
                }
                binder.transact(XrPlayerSessionCoordinator.TX_SET_PERMISSION_PROMPT_PENDING, data, reply, 0)
                reply.readException()
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    fun unregisterAndUnbind(context: Context, isFinishing: Boolean): Boolean {
        flushPendingSync(timeoutMs = 1_000L)
        val binder = activeBinder
        val token = activeClientToken
        var shouldFinish = false
        if (binder != null && token != null && binder.isBinderAlive) {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                data.writeStrongBinder(token)
                data.writeInt(if (isFinishing) 1 else 0)
                binder.transact(XrPlayerSessionCoordinator.TX_UNREGISTER_SESSION, data, reply, 0)
                reply.readException()
                shouldFinish = reply.readInt() != 0
            } catch (t: Throwable) {
                Timber.d(t, "XrPlayerSessionClient: unregisterSession failed")
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
        val conn = activeConnection
        ipcUsbObjectReader?.attachRemoteBinder(null)
        activeBinder = null
        activeConnection = null
        activeClientToken = null
        if (conn != null) {
            runCatching { context.applicationContext.unbindService(conn) }
        }
        return shouldFinish
    }

    fun flushPendingSync(timeoutMs: Long = 1_000L) {
        if (pendingIpcQueue.isEmpty()) return
        var binder = activeBinder
        if (binder == null || !binder.isBinderAlive) {
            runCatching { connectLatch.await(timeoutMs, TimeUnit.MILLISECONDS) }
            binder = activeBinder
        }
        if ((binder == null || !binder.isBinderAlive) && boundAppContext != null) {
            binder = bindOnDemandForFlush(boundAppContext!!, timeoutMs)
        }
        if (binder != null && binder.isBinderAlive) {
            flushPendingQueue(binder)
        }
    }

    fun enqueueSetPendingSyncPlayLeave(serverId: String, userId: String, expectedSessionEpoch: Long) {
        enqueueOrSend { binder ->
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                data.writeString(serverId)
                data.writeString(userId)
                data.writeLong(expectedSessionEpoch)
                binder.transact(XrPlayerSessionCoordinator.TX_SET_PENDING_SYNCPLAY_LEAVE, data, reply, 0)
                reply.readException()
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    fun enqueueClearPendingSyncPlayLeave(serverId: String, userId: String, expectedSessionEpoch: Long) {
        enqueueOrSend { binder ->
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                data.writeString(serverId)
                data.writeString(userId)
                data.writeLong(expectedSessionEpoch)
                binder.transact(XrPlayerSessionCoordinator.TX_CLEAR_PENDING_SYNCPLAY_LEAVE, data, reply, 0)
                reply.readException()
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    fun hasShadowSeriesLanguageOverride(seriesId: String): Boolean =
        shadowSeriesLanguageOverrides.containsKey(seriesId) ||
            shadowClearedSeriesLanguageOverrides.contains(seriesId)

    fun getShadowSeriesLanguageOverride(seriesId: String): SeriesLanguageOverride? =
        if (shadowClearedSeriesLanguageOverrides.contains(seriesId)) {
            null
        } else {
            shadowSeriesLanguageOverrides[seriesId]
        }

    fun enqueueSetSeriesLanguageOverride(seriesId: String, override: SeriesLanguageOverride?) {
        if (override == null) {
            shadowSeriesLanguageOverrides.remove(seriesId)
            shadowClearedSeriesLanguageOverrides.add(seriesId)
        } else {
            shadowClearedSeriesLanguageOverrides.remove(seriesId)
            shadowSeriesLanguageOverrides[seriesId] = override
        }
        enqueueOrSend { binder ->
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                data.writeString(seriesId)
                if (override != null) {
                    data.writeInt(1)
                    data.writeString(override.audioLanguageCode)
                    data.writeString(override.audioTrackSignature)
                    data.writeString(override.subtitleLanguageCode)
                    data.writeString(override.subtitleTrackSignature)
                    data.writeInt(
                        when (override.subtitlesEnabled) {
                            true -> 1
                            false -> 0
                            null -> -1
                        },
                    )
                } else {
                    data.writeInt(0)
                }
                binder.transact(XrPlayerSessionCoordinator.TX_SET_SERIES_LANG_OVERRIDE, data, reply, 0)
                reply.readException()
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    fun getShadowPlayerMaxBitrate(): Long? = shadowPlayerMaxBitrate

    fun enqueueSetPlayerMaxBitrate(bitrate: Long) {
        shadowPlayerMaxBitrate = bitrate
        enqueueOrSend { binder ->
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                data.writeLong(bitrate)
                binder.transact(XrPlayerSessionCoordinator.TX_SET_PLAYER_MAX_BITRATE, data, reply, 0)
                reply.readException()
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    fun enqueueRecordVoiceTelemetry(entry: VoiceTelemetryEntry) {
        enqueueOrSend { binder ->
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                data.writeString(entry.transcript)
                data.writeString(entry.normalizedTranscript)
                data.writeString(entry.action)
                data.writeString(entry.strategy)
                data.writeLong(entry.latencyMs)
                data.writeInt(if (entry.success) 1 else 0)
                data.writeInt(if (entry.retry) 1 else 0)
                data.writeLong(entry.timestampMs)
                data.writeString(entry.selectedSkill)
                data.writeString(entry.validatedInput)
                data.writeString(entry.resultDisposition)
                data.writeString(entry.details)
                binder.transact(XrPlayerSessionCoordinator.TX_RECORD_VOICE_TELEMETRY, data, reply, 0)
                reply.readException()
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    fun enqueueReportStopAndMaybeRunHygiene(
        sourceType: XrProcessPreferenceBridge.StopSourceType,
        itemId: UUID?,
        localMediaId: Long?,
        networkVideoId: String?,
        positionMs: Long,
        durationMs: Long,
        playedPercentage: Int,
        markedPlayed: Boolean,
        runHygiene: Boolean,
        serverId: String?,
        userId: UUID?,
        expectedSessionEpoch: Long,
    ) {
        enqueueOrSend { binder ->
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
                data.writeString(sourceType.name)
                data.writeString(itemId?.toString())
                if (localMediaId != null) {
                    data.writeInt(1)
                    data.writeLong(localMediaId)
                } else {
                    data.writeInt(0)
                }
                data.writeString(networkVideoId)
                data.writeLong(positionMs)
                data.writeLong(durationMs)
                data.writeInt(playedPercentage)
                data.writeInt(if (markedPlayed) 1 else 0)
                data.writeInt(if (runHygiene) 1 else 0)
                data.writeString(serverId)
                data.writeString(userId?.toString())
                data.writeLong(expectedSessionEpoch)
                binder.transact(XrPlayerSessionCoordinator.TX_REPORT_STOP_AND_HYGIENE, data, reply, 0)
                reply.readException()
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    private fun enqueueOrSend(tx: (IBinder) -> Unit) {
        val binder = activeBinder
        if (binder != null && binder.isBinderAlive && pendingIpcQueue.isEmpty()) {
            try {
                tx(binder)
                return
            } catch (t: Throwable) {
                Timber.d(t, "XrPlayerSessionClient: direct IPC send failed; queueing")
            }
        }
        pendingIpcQueue.add(tx)
        val live = activeBinder
        if (live != null && live.isBinderAlive) {
            flushPendingQueue(live)
        }
    }

    private fun flushPendingQueue(binder: IBinder) {
        while (true) {
            val next = pendingIpcQueue.peek() ?: break
            try {
                next(binder)
                pendingIpcQueue.poll()
            } catch (t: Throwable) {
                Timber.w(t, "XrPlayerSessionClient: queued IPC transaction failed")
                break
            }
        }
    }

    private fun bindOnDemandForFlush(appContext: Context, timeoutMs: Long): IBinder? {
        val latch = CountDownLatch(1)
        var resolved: IBinder? = null
        val tempConn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                resolved = service
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) = Unit
            override fun onBindingDied(name: ComponentName?) {
                latch.countDown()
            }

            override fun onNullBinding(name: ComponentName?) {
                latch.countDown()
            }
        }
        val intent = Intent(appContext, XrPlayerSessionService::class.java)
        val bound = runCatching {
            appContext.bindService(intent, Context.BIND_AUTO_CREATE, bindExecutor, tempConn)
        }.getOrDefault(false)
        if (!bound) return null
        runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
        val result = resolved
        if (result != null && result.isBinderAlive) {
            flushPendingQueue(result)
        }
        runCatching { appContext.unbindService(tempConn) }
        return result
    }

    private fun performRegister(binder: IBinder, token: IBinder): RegisterSessionResult {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(XrPlayerSessionCoordinator.DESCRIPTOR_SERVICE)
            data.writeStrongBinder(token)
            binder.transact(XrPlayerSessionCoordinator.TX_REGISTER_SESSION, data, reply, 0)
            reply.readException()
            val ok = reply.readInt() != 0
            if (ok) {
                val epoch = reply.readLong()
                val baseUrl = reply.readString()
                val loggingEnabled = if (reply.dataAvail() > 0) reply.readInt() != 0 else false
                onDiagnosticsRegistrationResolved(binder, loggingEnabled)
                RegisterSessionResult.Registered(
                    authoritativeSessionEpoch = epoch,
                    activeBaseUrl = baseUrl,
                    loggingEnabled = loggingEnabled,
                )
            } else {
                onDiagnosticsRegistrationResolved(null, loggingEnabled = false)
                RegisterSessionResult.Rejected
            }
        } catch (t: Throwable) {
            Timber.w(t, "XrPlayerSessionClient: registerSession IPC failed")
            RegisterSessionResult.Rejected
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun createClientToken(callbacks: SessionCallbacks): Binder =
        object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code == INTERFACE_TRANSACTION) {
                    reply?.writeString(XrPlayerSessionCoordinator.DESCRIPTOR_CLIENT)
                    return true
                }
                if (Binder.getCallingUid() != Process.myUid()) {
                    throw SecurityException("XrPlayerSessionClient rejects cross-UID callback")
                }
                return when (code) {
                    XrPlayerSessionCoordinator.TX_CLIENT_SESSION_UPDATED -> {
                        data.enforceInterface(XrPlayerSessionCoordinator.DESCRIPTOR_CLIENT)
                        val newEpoch = data.readLong()
                        val newBaseUrl = data.readString()
                        callbacks.onMainSessionUpdated(newEpoch, newBaseUrl)
                        true
                    }
                    XrPlayerSessionCoordinator.TX_CLIENT_FORCE_CLOSE -> {
                        data.enforceInterface(XrPlayerSessionCoordinator.DESCRIPTOR_CLIENT)
                        callbacks.onForceClose()
                        true
                    }
                    XrPlayerSessionCoordinator.TX_CLIENT_USB_DETACHED -> {
                        data.enforceInterface(XrPlayerSessionCoordinator.DESCRIPTOR_CLIENT)
                        val volumeIdStr = data.readString().orEmpty()
                        runCatching { UUID.fromString(volumeIdStr) }.getOrNull()?.let { volId ->
                            ipcUsbObjectReader?.notifyDetachedFromMain(volId)
                        }
                        true
                    }
                    else -> super.onTransact(code, data, reply, flags)
                }
            }
        }
}
