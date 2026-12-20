package dev.spatialfin.glasses.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import dev.spatialfin.glasses.xreal.XrealAirProtocol
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Manages opt-in runtime Android [UsbManager] permissions and ref-counted attach/detach
 * broadcast receivers for XREAL Air-family glasses.
 *
 * Key hygiene invariants:
 * - Zero manifest `USB_DEVICE_ATTACHED` intent-filters (no cross-app or XREAL One collisions).
 * - Dedicated [PERMISSION_REQUEST_CODE] (`0x5347`), disjoint from `UsbVolumeLifecycleCoordinator` (`0x5346`).
 * - Explicit-package `FLAG_MUTABLE` `PendingIntent` + framework `Context.RECEIVER_NOT_EXPORTED` on API 33+.
 * - Brackets `usbManager.requestPermission(...)` with [setSystemModalGraceActive] guarded per request
 *   by an [AtomicBoolean] release token + 15 s watchdog + immediate cleanup on [dispose].
 */
class GlassesUsbPermissionCoordinator(
    private val appContext: Context,
    private val setSystemModalGraceActive: (Boolean) -> Unit = {},
) {
    private val usbManager: UsbManager? by lazy {
        appContext.getSystemService(UsbManager::class.java)
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val receiverRefCount = AtomicInteger(0)

    @Volatile
    private var attachReceiverRegistered = false

    @Volatile
    private var detachReceiverRegistered = false

    @Volatile
    private var watchedDetachDeviceName: String? = null

    @Volatile
    private var onAllowedDeviceAttached: ((UsbDevice) -> Unit)? = null

    @Volatile
    private var onDeviceDetached: ((UsbDevice) -> Unit)? = null

    @Volatile
    private var onPermissionResult: ((UsbDevice, Boolean) -> Unit)? = null

    private var activeGraceToken: GraceToken? = null
    private val graceLock = Any()

    private class GraceToken(
        private val releaseCallback: () -> Unit,
    ) {
        private val released = AtomicBoolean(false)
        var watchdogRunnable: Runnable? = null

        fun releaseOnce() {
            if (released.compareAndSet(false, true)) {
                releaseCallback()
            }
        }
    }

    private val permissionAndAttachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val device = extractUsbDevice(intent)
            when (action) {
                ACTION_GLASSES_USB_PERMISSION -> {
                    releaseActiveGraceToken()
                    if (device == null || !XrealAirProtocol.isAllowedAirDevice(device)) {
                        Timber.w("GLASSES_HID ignored USB permission broadcast for non-Air device")
                        return
                    }
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    onPermissionResult?.invoke(device, granted)
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    if (device != null && XrealAirProtocol.isAllowedAirDevice(device)) {
                        onAllowedDeviceAttached?.invoke(device)
                    }
                }
            }
        }
    }

    private val detachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != UsbManager.ACTION_USB_DEVICE_DETACHED) return
            val device = extractUsbDevice(intent) ?: return
            val watched = watchedDetachDeviceName
            if (watched == null || device.deviceName == watched || XrealAirProtocol.isAllowedAirDevice(device)) {
                onDeviceDetached?.invoke(device)
            }
        }
    }

    fun setCallbacks(
        onAllowedDeviceAttached: (UsbDevice) -> Unit,
        onDeviceDetached: (UsbDevice) -> Unit,
        onPermissionResult: (UsbDevice, Boolean) -> Unit,
    ) {
        this.onAllowedDeviceAttached = onAllowedDeviceAttached
        this.onDeviceDetached = onDeviceDetached
        this.onPermissionResult = onPermissionResult
    }

    /**
     * Ref-counted receiver acquisition for `ACTION_USB_DEVICE_ATTACHED` and
     * [ACTION_GLASSES_USB_PERMISSION] while Settings or `BeamPlayerActivity` is open.
     * Scans already-attached devices immediately on first acquisition.
     */
    fun acquireReceiver() {
        val count = receiverRefCount.incrementAndGet()
        if (count == 1 && !attachReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(ACTION_GLASSES_USB_PERMISSION)
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            }
            registerNotExportedReceiver(permissionAndAttachReceiver, filter)
            attachReceiverRegistered = true
        }
        // Scan already-attached devices (handles glasses plugged in before opening Settings/Player).
        val mgr = usbManager ?: return
        mgr.deviceList.values
            .firstOrNull { XrealAirProtocol.isAllowedAirDevice(it) }
            ?.let { onAllowedDeviceAttached?.invoke(it) }
    }

    fun releaseReceiver() {
        val remaining = receiverRefCount.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
        if (remaining == 0) {
            releaseActiveGraceToken()
            if (attachReceiverRegistered) {
                attachReceiverRegistered = false
                runCatching { appContext.unregisterReceiver(permissionAndAttachReceiver) }
            }
        }
    }

    /**
     * Keeps `ACTION_USB_DEVICE_DETACHED` registered on `applicationContext` whenever a USB
     * connection is open so unplugging while browsing Home detaches handles immediately.
     */
    fun registerDetachWatcher(deviceName: String) {
        watchedDetachDeviceName = deviceName
        if (!detachReceiverRegistered) {
            val filter = IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED)
            registerNotExportedReceiver(detachReceiver, filter)
            detachReceiverRegistered = true
        }
    }

    fun unregisterDetachWatcher() {
        watchedDetachDeviceName = null
        if (detachReceiverRegistered) {
            detachReceiverRegistered = false
            runCatching { appContext.unregisterReceiver(detachReceiver) }
        }
    }

    fun requestPermission(device: UsbDevice): Boolean {
        if (!XrealAirProtocol.isAllowedAirDevice(device)) return false
        val mgr = usbManager ?: return false
        if (mgr.hasPermission(device)) {
            onPermissionResult?.invoke(device, true)
            return true
        }
        // Ensure our permission broadcast receiver is registered even if caller didn't acquire yet.
        if (!attachReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(ACTION_GLASSES_USB_PERMISSION)
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            }
            registerNotExportedReceiver(permissionAndAttachReceiver, filter)
            attachReceiverRegistered = true
        }

        val intent = Intent(ACTION_GLASSES_USB_PERMISSION).apply {
            setPackage(appContext.packageName)
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        val pendingIntent = PendingIntent.getBroadcast(
            appContext,
            PERMISSION_REQUEST_CODE,
            intent,
            flags,
        )

        val token = acquireGraceToken()
        return try {
            mgr.requestPermission(device, pendingIntent)
            true
        } catch (e: Exception) {
            Timber.w(e, "GLASSES_HID requestPermission failed")
            token.releaseOnce()
            false
        }
    }

    fun dispose() {
        releaseActiveGraceToken()
        if (attachReceiverRegistered) {
            attachReceiverRegistered = false
            runCatching { appContext.unregisterReceiver(permissionAndAttachReceiver) }
        }
        unregisterDetachWatcher()
        receiverRefCount.set(0)
    }

    private fun acquireGraceToken(): GraceToken {
        releaseActiveGraceToken()
        setSystemModalGraceActive(true)
        val token = GraceToken {
            setSystemModalGraceActive(false)
        }
        val watchdog = Runnable {
            synchronized(graceLock) {
                if (activeGraceToken === token) {
                    activeGraceToken = null
                }
            }
            token.releaseOnce()
        }
        token.watchdogRunnable = watchdog
        synchronized(graceLock) {
            activeGraceToken = token
        }
        mainHandler.postDelayed(watchdog, MODAL_GRACE_WATCHDOG_MS)
        return token
    }

    private fun releaseActiveGraceToken() {
        val token = synchronized(graceLock) {
            val current = activeGraceToken
            activeGraceToken = null
            current
        } ?: return
        token.watchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        token.releaseOnce()
    }

    private fun registerNotExportedReceiver(receiver: BroadcastReceiver, filter: IntentFilter) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION", "UnspecifiedRegisterReceiverFlag")
            appContext.registerReceiver(receiver, filter)
        }
    }

    private fun extractUsbDevice(intent: Intent): UsbDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }

    companion object {
        const val ACTION_GLASSES_USB_PERMISSION = "dev.spatialfin.action.GLASSES_USB_PERMISSION"
        /** Disjoint from `UsbVolumeLifecycleCoordinator`'s `0x5346`. */
        const val PERMISSION_REQUEST_CODE = 0x5347
        private const val MODAL_GRACE_WATCHDOG_MS = 15_000L
    }
}
