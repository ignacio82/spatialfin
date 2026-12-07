package dev.spatialfin.unified

import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.usb.UsbVolumeLifecycleCoordinator
import dev.jdtech.jellyfin.usb.UsbVolumeManager
import dev.jdtech.jellyfin.usb.UsbVolumeState
import dev.spatialfin.unified.applock.AppLockManager
import javax.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Translucent, zero-UI trampoline receiving `android.hardware.usb.action.USB_DEVICE_ATTACHED`
 * for USB Mass Storage BOT drives (`class=8, subclass=6, protocol=0x50`).
 *
 * When a known encrypted SpatialFin drive is plugged in and App Lock is unlocked (and auto-open
 * is disabled), this mounts the drive cleanly in the background and finishes immediately without
 * stealing focus from whatever the user is doing on Galaxy XR / phone / TV.
 *
 * When user action is needed (App Lock locked, uninitialized/forgotten drive, or auto-open
 * Downloads enabled), it forwards to [UnifiedMainActivity] with the appropriate extra.
 */
@AndroidEntryPoint
class UsbAttachTrampolineActivity : AppCompatActivity() {

    @Inject lateinit var appPreferences: AppPreferences
    @Inject lateinit var appLockManager: AppLockManager
    @Inject lateinit var usbVolumeManager: UsbVolumeManager
    @Inject lateinit var usbVolumeLifecycleCoordinator: UsbVolumeLifecycleCoordinator

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val device = extractUsbDevice(intent)
        if (device == null || !appPreferences.getValue(appPreferences.usbEncryptedStorageEnabled)) {
            finish()
            return
        }

        Timber.i("UsbAttachTrampolineActivity: USB attached device=%s vid=0x%04x pid=0x%04x", device.deviceName, device.vendorId, device.productId)

        if (appLockManager.lockState.value == AppLockManager.LockState.LOCKED) {
            usbVolumeLifecycleCoordinator.onUsbDeviceAttached(device, requestPermissionIfMissing = false)
            forwardToMain(EXTRA_UNLOCK_FOR_USB)
            finish()
            return
        }

        usbVolumeLifecycleCoordinator.startObserving()
        usbVolumeLifecycleCoordinator.onUsbDeviceAttached(device, requestPermissionIfMissing = true)

        lifecycleScope.launch {
            // Wait briefly for the fast superblock probe to settle (typically < 150ms)
            var settled: UsbVolumeState = usbVolumeManager.state.value
            repeat(20) {
                settled = usbVolumeManager.state.value
                when (settled) {
                    is UsbVolumeState.Mounted,
                    is UsbVolumeState.UninitializedDrive,
                    is UsbVolumeState.ForgottenDriveDetected,
                    is UsbVolumeState.LockedByAppLock,
                    is UsbVolumeState.UnsupportedBridge,
                    is UsbVolumeState.Error,
                    -> return@repeat
                    else -> delay(50L)
                }
            }

            when (settled) {
                is UsbVolumeState.UninitializedDrive,
                is UsbVolumeState.ForgottenDriveDetected,
                -> forwardToMain(EXTRA_OPEN_USB_INITIALIZE)
                is UsbVolumeState.LockedByAppLock -> forwardToMain(EXTRA_UNLOCK_FOR_USB)
                is UsbVolumeState.Mounted -> {
                    if (appPreferences.getValue(appPreferences.usbAutoOpenDownloadsOnAttach)) {
                        forwardToMain(EXTRA_OPEN_DOWNLOADS)
                    }
                }
                else -> Unit
            }
            finish()
        }
    }

    private fun forwardToMain(flagExtra: String) {
        val mainIntent = Intent(this, UnifiedMainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(flagExtra, true)
        }
        startActivity(mainIntent)
    }

    @Suppress("DEPRECATION")
    private fun extractUsbDevice(intent: Intent?): UsbDevice? {
        if (intent == null) return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    companion object {
        const val EXTRA_OPEN_USB_INITIALIZE = "spatialfin_open_usb_initialize"
        const val EXTRA_OPEN_DOWNLOADS = "spatialfin_open_downloads"
        const val EXTRA_UNLOCK_FOR_USB = "spatialfin_unlock_for_usb"
    }
}
