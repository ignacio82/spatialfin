package dev.spatialfin.unified

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

enum class DeviceClass { XR, TV, PHONE }

fun Context.detectDeviceClass(): DeviceClass = when {
    packageManager.hasSystemFeature("android.software.xr.api.spatial") -> DeviceClass.XR
    packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) -> DeviceClass.TV
    else -> DeviceClass.PHONE
}

/**
 * Capability facade over [DeviceClass]. Call sites asking *"what can this device do?"* should
 * branch on these booleans instead of `when (deviceClass)`, so form-factor-aware behaviour stays
 * documented in one file. Add new capabilities here when a new feature needs to differ per form
 * factor — keeps the rest of the codebase from sprinkling `deviceClass == DeviceClass.TV` checks.
 */
data class DeviceClassCapabilities(val deviceClass: DeviceClass) {
    val isXr: Boolean = deviceClass == DeviceClass.XR
    val isTv: Boolean = deviceClass == DeviceClass.TV
    val isPhone: Boolean = deviceClass == DeviceClass.PHONE

    /** Voice assistant UI ships on phone + XR. TV has no voice surface today. */
    val hasVoiceUi: Boolean = deviceClass != DeviceClass.TV

    /** Leanback platform features (Watch Next channel, system-wide recommendations). */
    val hasLeanback: Boolean = deviceClass == DeviceClass.TV

    /**
     * Wear OS companion host support (mirrors now-playing, vitals, and next-up to paired watch).
     * Android TV does not pair with Wear OS watches via Google Play Services Wearable.
     */
    val hasWearCompanionHost: Boolean = deviceClass != DeviceClass.TV

    /** Only XR persists a user-placed immersive panel pose. */
    val hasPersistedPanelPose: Boolean = deviceClass == DeviceClass.XR

    /**
     * Whether another device's camera can scan a pairing QR code rendered on this screen.
     * False on XR headsets where UI renders inside the wearer's visor — XR shows the
     * human-readable pairing code instead and relies on the headset camera to scan Companion's QR.
     */
    val canDisplayScannableQr: Boolean = deviceClass != DeviceClass.XR

    /**
     * TV deliberately disables Coil crossfade; stacked fades during rapid D-pad nav stall on
     * low-end Google TV GPUs (Chromecast with Google TV / Sabrina).
     */
    val useImageCrossfades: Boolean = deviceClass != DeviceClass.TV

    /**
     * Default Coil disk cache budget in MB when the user has not explicitly customized
     * `AppPreferences.imageCacheSize`. Android TV devices often ship with 4-8 GB storage,
     * so TV defaults to 32 MB while Phone and XR default to 64 MB.
     */
    val defaultImageCacheSizeMb: Int = if (deviceClass == DeviceClass.TV) 32 else 64

    /**
     * Eager LLM (Gemma) init is skipped on TV and XR. TV has no voice surface, and XR needs
     * to give SceneCore/Compose the first frame before LiteRT claims GPU time.
     */
    val eagerInitLlm: Boolean = deviceClass == DeviceClass.PHONE

    /**
     * Xreal-manufactured devices (Beam Pro, model X4000) have no phone screen — the XReal glasses
     * are the native primary display. The external-display Presentation path in BeamPlayerActivity
     * must be skipped on these devices; see isNativeGlassesDevice() there for implementation.
     * This capability is informational only (BeamPlayerActivity can't import from :app:unified).
     */
    val isNativeGlassesDevice: Boolean =
        deviceClass == DeviceClass.PHONE &&
            Build.MANUFACTURER.equals("xreal", ignoreCase = true)
}

/** Convenience accessor so callers don't have to re-detect the class. */
fun Context.deviceCapabilities(): DeviceClassCapabilities =
    DeviceClassCapabilities(detectDeviceClass())
