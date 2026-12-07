package dev.jdtech.jellyfin.usb

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import dev.jdtech.jellyfin.downloads.ActiveDownloadRegistry
import dev.jdtech.jellyfin.downloads.DownloadStorageManager
import dev.jdtech.jellyfin.session.SessionActivationCoordinator
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.usb.scsi.UnsupportedUsbBridgeException
import dev.jdtech.jellyfin.usb.scsi.UsbMassStorageTransport
import dev.spatialfin.unified.applock.AppLockManager
import dev.spatialfin.unified.applock.AppLockObserver
import dev.spatialfin.unified.applock.SystemModalGraceState
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Main-process coordinator bridging Android [UsbManager] attach/detach/permission events,
 * [AppLockObserver] lock transitions, [SystemModalGraceState] (preventing App Lock self-lockout
 * on Android's USB permission dialog), and [UsbVolumeManager].
 */
class UsbVolumeLifecycleCoordinator(
    private val appContext: Context,
    private val usbVolumeManager: UsbVolumeManager,
    private val downloadStorageManager: dagger.Lazy<DownloadStorageManager>,
    private val sessionActivationCoordinator: dagger.Lazy<SessionActivationCoordinator>,
    private val activeDownloadRegistry: ActiveDownloadRegistry,
    private val appLockObserver: AppLockObserver,
    private val systemModalGraceState: SystemModalGraceState,
    private val appPreferences: AppPreferences,
) {
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, t ->
            Timber.w(t, "UsbVolumeLifecycleCoordinator background error")
        },
    )

    private val usbManager: UsbManager?
        get() = appContext.getSystemService(UsbManager::class.java)

    @Volatile
    private var appLockCollectorStarted = false

    @Volatile
    private var permissionModalActive = false

    fun startObserving() {
        if (!appPreferences.isMainProcess || appLockCollectorStarted) return
        appLockCollectorStarted = true
        scope.launch {
            var previousState = appLockObserver.lockState.value
            if (previousState == AppLockManager.LockState.LOCKED) {
                usbVolumeManager.onAppLocked()
            }
            appLockObserver.lockState.collectLatest { lockState ->
                if (lockState == AppLockManager.LockState.LOCKED) {
                    usbVolumeManager.onAppLocked()
                } else if (previousState == AppLockManager.LockState.LOCKED &&
                    lockState == AppLockManager.LockState.UNLOCKED
                ) {
                    val manager = usbManager ?: return@collectLatest
                    val session = sessionActivationCoordinator.get().sessionState.value
                    usbVolumeManager.onAppUnlocked(
                        usbManager = manager,
                        activeServerId = session.activeServerId,
                        activeUserId = session.activeUserId,
                        onMountedReconcile = { volId, srvId, usrId ->
                            downloadStorageManager.get().reconcileMountedUsbVolume(volId, srvId, usrId)
                        },
                    )
                }
                previousState = lockState
            }
        }
    }

    /** Scans already-connected USB Mass Storage BOT devices at deferred application startup. */
    fun scanConnectedDevices() {
        if (!appPreferences.isMainProcess) return
        if (!appPreferences.getValue(appPreferences.usbEncryptedStorageEnabled)) return
        val manager = usbManager ?: return
        scope.launch {
            for (device in manager.deviceList.values) {
                val isMassStorage = runCatching { UsbMassStorageTransport.findBotInterface(device) != null }
                    .getOrDefault(false)
                if (isMassStorage && manager.hasPermission(device)) {
                    handleAttachedDevice(device, requestPermissionIfMissing = false)
                    break
                }
            }
        }
    }

    /** Handles `ACTION_USB_DEVICE_ATTACHED` (from dynamic receiver or trampoline Activity). */
    fun onUsbDeviceAttached(device: UsbDevice, requestPermissionIfMissing: Boolean = true) {
        if (!appPreferences.isMainProcess) return
        if (!appPreferences.getValue(appPreferences.usbEncryptedStorageEnabled)) return
        scope.launch {
            handleAttachedDevice(device, requestPermissionIfMissing)
        }
    }

    /** Handles explicit user tap on "Grant USB Permission" from UI. */
    fun requestPermissionForDevice(device: UsbDevice) {
        val manager = usbManager ?: return
        if (manager.hasPermission(device)) {
            onUsbDeviceAttached(device, requestPermissionIfMissing = false)
            return
        }
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(appContext.packageName)
        val pi = PendingIntent.getBroadcast(
            appContext,
            PERMISSION_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
        if (!permissionModalActive) {
            permissionModalActive = true
            systemModalGraceState.setSystemModalActive(true)
        }
        manager.requestPermission(device, pi)
    }

    fun onUsbPermissionResult(device: UsbDevice?, granted: Boolean) {
        if (permissionModalActive) {
            permissionModalActive = false
            systemModalGraceState.setSystemModalActive(false)
        }
        if (device == null) return
        scope.launch {
            if (granted) {
                handleAttachedDevice(device, requestPermissionIfMissing = false)
            } else {
                usbVolumeManager.markPermissionRequired(device)
            }
        }
    }

    fun onUsbDeviceDetached(device: UsbDevice) {
        if (!appPreferences.isMainProcess) return
        scope.launch {
            usbVolumeManager.onDeviceDetached(device.deviceName)
        }
    }

    /** Pauses active USB downloads, flushes pending drive cache, zeroes keys, and releases USB interface. */
    suspend fun safeEject() {
        runCatching { activeDownloadRegistry.cancelAll(timeoutMs = 2_000L) }
        usbVolumeManager.safeEject()
    }

    private suspend fun handleAttachedDevice(device: UsbDevice, requestPermissionIfMissing: Boolean) {
        val manager = usbManager ?: return
        try {
            val match = UsbMassStorageTransport.findBotInterface(device) ?: return
            Timber.d("UsbVolumeLifecycleCoordinator: detected BOT USB storage %s (iface=%d)", device.deviceName, match.usbInterface.id)
        } catch (e: UnsupportedUsbBridgeException) {
            usbVolumeManager.probeAndMount(manager, device, null, null)
            return
        }

        if (!manager.hasPermission(device)) {
            usbVolumeManager.markPermissionRequired(device)
            if (requestPermissionIfMissing) {
                requestPermissionForDevice(device)
            }
            return
        }

        val session = sessionActivationCoordinator.get().sessionState.value
        usbVolumeManager.probeAndMount(
            usbManager = manager,
            device = device,
            activeServerId = session.activeServerId,
            activeUserId = session.activeUserId,
            onMountedReconcile = { volId, srvId, usrId ->
                downloadStorageManager.get().reconcileMountedUsbVolume(volId, srvId, usrId)
            },
        )
    }

    companion object {
        const val ACTION_USB_PERMISSION = "dev.spatialfin.action.USB_PERMISSION"
        private const val PERMISSION_REQUEST_CODE = 0x5346
    }
}
