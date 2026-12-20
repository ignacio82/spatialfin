package dev.spatialfin.glasses

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import dev.spatialfin.glasses.usb.GlassesUsbPermissionCoordinator
import dev.spatialfin.glasses.xreal.XrealAirHidBridge
import dev.spatialfin.glasses.xreal.XrealAirProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong

/**
 * Air 2 Pro electrochromic lens tint presets mapped 1:1 to Gate 2a-verified MCU gears `0..3`.
 */
enum class GlassesTintLevel(val gearIndex: Int, val label: String) {
    CLEAR(0, "Clear"),
    LOW(1, "Low"),
    MEDIUM(2, "Medium"),
    DARK(3, "Dark"),
    ;

    companion object {
        fun fromGearIndex(gear: Int): GlassesTintLevel =
            entries.firstOrNull { it.gearIndex == gear } ?: CLEAR

        fun fromKey(raw: String): GlassesTintLevel? = when (raw.trim().lowercase()) {
            "clear", "off", "transparent", "0" -> CLEAR
            "low", "light", "1" -> LOW
            "medium", "med", "mid", "2" -> MEDIUM
            "dark", "max", "high", "cinema", "3" -> DARK
            else -> null
        }

        /**
         * Maps inverted-polarity passthrough opacity (`0.0f` = opaque/dark, `1.0f` = clear)
         * onto Air 2 Pro tint levels (`tint = 1.0f - opacity`).
         */
        fun fromPassthroughOpacity(opacity: Float): GlassesTintLevel {
            val tint = (1.0f - opacity.coerceIn(0f, 1f))
            return when {
                tint < 0.125f -> CLEAR
                tint < 0.50f -> LOW
                tint < 0.85f -> MEDIUM
                else -> DARK
            }
        }
    }
}

enum class WearState {
    UNKNOWN,
    WORN,
    REMOVED,
}

/**
 * DisplayPort modes selectable over XREAL Air `MI_04` `msgid 0x08` (`u32-LE`).
 * Gap codes (`2`, `6`, `7`, `8`) and unpatched `9` are intentionally excluded.
 */
enum class GlassesDisplayMode(
    val modeCode: Int,
    val width: Int,
    val height: Int,
    val refreshRateHz: Float,
    val key: String,
    val label: String,
) {
    MODE_2D_60(XrealAirProtocol.DISP_MODE_2D_60HZ, 1920, 1080, 60f, "1920x1080@60", "2D · 1080p 60 Hz"),
    MODE_2D_72(XrealAirProtocol.DISP_MODE_2D_72HZ, 1920, 1080, 72f, "1920x1080@72", "2D · 1080p 72 Hz"),
    MODE_2D_90(XrealAirProtocol.DISP_MODE_2D_90HZ, 1920, 1080, 90f, "1920x1080@90", "2D · 1080p 90 Hz"),
    MODE_2D_120(XrealAirProtocol.DISP_MODE_2D_120HZ, 1920, 1080, 120f, "1920x1080@120", "2D · 1080p 120 Hz"),
    MODE_3D_60(XrealAirProtocol.DISP_MODE_3D_60HZ, 3840, 1080, 60f, "3840x1080@60", "3D Full-SBS · 60 Hz"),
    MODE_3D_72(XrealAirProtocol.DISP_MODE_3D_72HZ, 3840, 1080, 72f, "3840x1080@72", "3D Full-SBS · 72 Hz"),
    ;

    val is3D: Boolean get() = width >= 3840

    companion object {
        fun fromKey(key: String?): GlassesDisplayMode? =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) }
    }
}

sealed interface GlassesHardwareState {
    val label: String

    data object Disconnected : GlassesHardwareState {
        override val label: String = "Disconnected"
    }

    data object GenericDisplayPort : GlassesHardwareState {
        override val label: String = "Generic DisplayPort"
    }

    data class PermissionRequired(val productId: Int, val modelName: String) : GlassesHardwareState {
        override val label: String = "Permission Required ($modelName)"
    }

    data class PermissionDenied(val productId: Int, val modelName: String) : GlassesHardwareState {
        override val label: String = "Permission Denied ($modelName)"
    }

    data class Connecting(val productId: Int, val modelName: String) : GlassesHardwareState {
        override val label: String = "Connecting ($modelName)"
    }

    data class Connected(
        val productId: Int,
        val modelName: String,
        val firmwareVersion: String?,
        val dpFirmwareVersion: String? = null,
    ) : GlassesHardwareState {
        override val label: String = firmwareVersion?.let { "$modelName (MCU $it)" } ?: modelName
    }

    data class Faulted(val reason: String) : GlassesHardwareState {
        override val label: String = "Fallback: $reason"
    }
}

sealed interface GlassesCommandResult {
    data object Success : GlassesCommandResult
    data object Unsupported : GlassesCommandResult
    data class Failed(val reason: String) : GlassesCommandResult
}

data class GlassesCapabilities(
    val vendorId: Int = 0,
    val productId: Int = 0,
    val modelName: String = "Generic DisplayPort",
    val firmwareVersion: String? = null,
    val dpFirmwareVersion: String? = null,
    val supportsBrightness: Boolean = false,
    val maxBrightnessSteps: Int = 0,
    val supportsElectrochromicTint: Boolean = false,
    val supportsWearSensor: Boolean = false,
    val supportsDisplayModeSwitch: Boolean = false,
    val isKnownSdrPanel: Boolean = false,
)

/**
 * Lock-free atomic telemetry counters aggregated every 30 s into a single `GLASSES_HID` log line.
 * Zero Timber logging is permitted inside hot packet loops.
 */
class GlassesTelemetryCounters {
    val txOk = AtomicLong(0L)
    val txErr = AtomicLong(0L)
    val crcErr = AtomicLong(0L)

    fun formatSummary(): String =
        "GLASSES_HID txOk=${txOk.get()} txErr=${txErr.get()} crcErr=${crcErr.get()}"

    fun reset() {
        txOk.set(0L)
        txErr.set(0L)
        crcErr.set(0L)
    }
}

/**
 * Capability-gated hardware control interface for USB-C DisplayPort glasses.
 */
interface GlassesHardwareBridge {
    val state: StateFlow<GlassesHardwareState>
    val capabilities: StateFlow<GlassesCapabilities>
    val wearState: StateFlow<WearState>
    val currentBrightness: StateFlow<Int?>
    val currentTint: StateFlow<GlassesTintLevel?>

    /** Sets OLED luminance (`0` = lowest visible step, never panel power-off). */
    suspend fun setBrightness(level: Int): GlassesCommandResult

    /** Sets Air 2 Pro electrochromic lens tint (`CLEAR`, `LOW`, `MEDIUM`, `DARK`). */
    suspend fun setTint(level: GlassesTintLevel): GlassesCommandResult

    /** Requests a DisplayPort mode transition via `MI_04` `msgid 0x08` (causes HPD reconnect). */
    suspend fun requestDisplayMode(mode: GlassesDisplayMode, switchTxId: String): GlassesCommandResult

    fun isConnectionHealthy(): Boolean
    fun detach()
}

/**
 * Zero-USB fallback bridge used for generic DisplayPort glasses/monitors, XREAL One,
 * Beam Pro, TV/XR, or when opt-in XREAL HID permission is disabled/denied.
 */
class GenericDisplayPortBridge : GlassesHardwareBridge {
    private val _state = MutableStateFlow<GlassesHardwareState>(GlassesHardwareState.GenericDisplayPort)
    override val state: StateFlow<GlassesHardwareState> = _state.asStateFlow()

    private val _capabilities = MutableStateFlow(GlassesCapabilities())
    override val capabilities: StateFlow<GlassesCapabilities> = _capabilities.asStateFlow()

    private val _wearState = MutableStateFlow(WearState.UNKNOWN)
    override val wearState: StateFlow<WearState> = _wearState.asStateFlow()

    private val _currentBrightness = MutableStateFlow<Int?>(null)
    override val currentBrightness: StateFlow<Int?> = _currentBrightness.asStateFlow()

    private val _currentTint = MutableStateFlow<GlassesTintLevel?>(null)
    override val currentTint: StateFlow<GlassesTintLevel?> = _currentTint.asStateFlow()

    override suspend fun setBrightness(level: Int): GlassesCommandResult = GlassesCommandResult.Unsupported
    override suspend fun setTint(level: GlassesTintLevel): GlassesCommandResult = GlassesCommandResult.Unsupported
    override suspend fun requestDisplayMode(mode: GlassesDisplayMode, switchTxId: String): GlassesCommandResult =
        GlassesCommandResult.Unsupported
    override fun isConnectionHealthy(): Boolean = false
    override fun detach() = Unit
}

/**
 * Dynamic singleton bridge delegating between [GenericDisplayPortBridge] and [XrealAirHidBridge].
 *
 * Performs zero USB work unless all four gates hold:
 * 1. [isEligibleHost] returns `true` (`isMainProcess && isPhone && !isNativeGlassesDevice`).
 * 2. [isHidOptInEnabled] returns `true` (`pref_glasses_hid_enabled`).
 * 3. An attached [UsbDevice] matches [XrealAirProtocol.isAllowedAirDevice].
 * 4. `usbManager.hasPermission(device)` is `true` AND the bounded 1,000 ms `MI_04` handshake succeeds.
 */
class GlassesBridgeManager(
    private val appContext: Context,
    private val permissionCoordinator: GlassesUsbPermissionCoordinator,
    private val isEligibleHost: () -> Boolean,
    private val isHidOptInEnabled: () -> Boolean,
    private val hidBridgeFactory: (UsbManager, UsbDevice, GlassesTelemetryCounters, () -> Unit) -> XrealAirHidBridge =
        { usbManager, device, counters, onFault ->
            XrealAirHidBridge(
                usbManager = usbManager,
                device = device,
                counters = counters,
                onCircuitBreakerTripped = onFault,
            )
        },
) : GlassesHardwareBridge {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val genericBridge = GenericDisplayPortBridge()
    val counters = GlassesTelemetryCounters()

    private val _state = MutableStateFlow<GlassesHardwareState>(GlassesHardwareState.GenericDisplayPort)
    override val state: StateFlow<GlassesHardwareState> = _state.asStateFlow()

    private val _capabilities = MutableStateFlow(GlassesCapabilities())
    override val capabilities: StateFlow<GlassesCapabilities> = _capabilities.asStateFlow()

    private val _wearState = MutableStateFlow(WearState.UNKNOWN)
    override val wearState: StateFlow<WearState> = _wearState.asStateFlow()

    private val _currentBrightness = MutableStateFlow<Int?>(null)
    override val currentBrightness: StateFlow<Int?> = _currentBrightness.asStateFlow()

    private val _currentTint = MutableStateFlow<GlassesTintLevel?>(null)
    override val currentTint: StateFlow<GlassesTintLevel?> = _currentTint.asStateFlow()

    @Volatile
    private var activeHidBridge: XrealAirHidBridge? = null

    @Volatile
    private var appLocked: Boolean = false

    private var bridgeForwardingJob: Job? = null
    private var connectJob: Job? = null
    private val usbManager: UsbManager? by lazy {
        appContext.getSystemService(UsbManager::class.java)
    }

    init {
        permissionCoordinator.setCallbacks(
            onAllowedDeviceAttached = { device -> onCandidateDeviceObserved(device, requestPermissionIfMissing = false) },
            onDeviceDetached = { device -> onDeviceDetached(device) },
            onPermissionResult = { device, granted ->
                if (!granted) {
                    _state.value = GlassesHardwareState.PermissionDenied(
                        productId = device.productId,
                        modelName = XrealAirProtocol.modelNameForPid(device.productId),
                    )
                    Timber.i("GLASSES_HID usb permission denied pid=0x%04x", device.productId)
                } else {
                    onCandidateDeviceObserved(device, requestPermissionIfMissing = false)
                }
            },
        )
    }

    /**
     * Scans `usbManager.deviceList.values` for pre-attached XREAL Air devices.
     * Safe no-op on TV, XR, `:xrplayer`, Beam Pro, or when opt-in is disabled / App Lock is active.
     */
    fun scanAttachedDevices(requestPermissionIfMissing: Boolean = false) {
        if (!isEligibleHost() || appLocked) {
            detachInternal(resetStateToGeneric = true)
            return
        }
        if (!isHidOptInEnabled()) {
            detachInternal(resetStateToGeneric = true)
            return
        }
        val mgr = usbManager ?: return
        val allowed = mgr.deviceList.values.firstOrNull { XrealAirProtocol.isAllowedAirDevice(it) }
        if (allowed == null) {
            detachInternal(resetStateToGeneric = true)
            return
        }
        onCandidateDeviceObserved(allowed, requestPermissionIfMissing = requestPermissionIfMissing)
    }

    /**
     * Invoked when the user explicitly toggles `pref_glasses_hid_enabled` in Settings.
     */
    fun onHidOptInChanged(enabled: Boolean) {
        if (!enabled) {
            detachInternal(resetStateToGeneric = true)
            return
        }
        scanAttachedDevices(requestPermissionIfMissing = true)
    }

    /**
     * Explicit user retry button from Settings or `BeamGlassesControlSheet`.
     */
    fun requestOrRetryPermission() {
        if (!isEligibleHost() || appLocked || !isHidOptInEnabled()) return
        val mgr = usbManager ?: return
        val allowed = mgr.deviceList.values.firstOrNull { XrealAirProtocol.isAllowedAirDevice(it) } ?: return
        if (mgr.hasPermission(allowed)) {
            connectToDevice(mgr, allowed)
        } else {
            permissionCoordinator.requestPermission(allowed)
        }
    }

    /**
     * Invoked by `:player:beam`'s `AppLockObserver` binding when the app locks:
     * clears electrochromic tint, detaches USB handles, and stops all HID activity.
     */
    fun onAppLocked() {
        appLocked = true
        val bridge = activeHidBridge
        if (bridge != null) {
            scope.launch {
                runCatching { bridge.setTint(GlassesTintLevel.CLEAR) }
                detachInternal(resetStateToGeneric = true)
            }
        } else {
            detachInternal(resetStateToGeneric = true)
        }
    }

    /**
     * Invoked by `:player:beam`'s `AppLockObserver` binding when the app unlocks:
     * re-scans attached Air devices if opt-in is enabled.
     */
    fun onAppUnlocked() {
        appLocked = false
        scanAttachedDevices(requestPermissionIfMissing = false)
    }

    fun activeBridgeForInternalUse(): XrealAirHidBridge? = activeHidBridge

    override suspend fun setBrightness(level: Int): GlassesCommandResult =
        activeHidBridge?.setBrightness(level) ?: genericBridge.setBrightness(level)

    override suspend fun setTint(level: GlassesTintLevel): GlassesCommandResult =
        activeHidBridge?.setTint(level) ?: genericBridge.setTint(level)

    override suspend fun requestDisplayMode(
        mode: GlassesDisplayMode,
        switchTxId: String,
    ): GlassesCommandResult =
        activeHidBridge?.requestDisplayMode(mode, switchTxId)
            ?: genericBridge.requestDisplayMode(mode, switchTxId)

    override fun isConnectionHealthy(): Boolean = activeHidBridge?.isConnectionHealthy() == true

    override fun detach() {
        detachInternal(resetStateToGeneric = true)
    }

    private fun onCandidateDeviceObserved(device: UsbDevice, requestPermissionIfMissing: Boolean) {
        if (!isEligibleHost() || appLocked || !isHidOptInEnabled()) return
        if (!XrealAirProtocol.isAllowedAirDevice(device)) return
        val mgr = usbManager ?: return

        val current = activeHidBridge
        if (current != null && current.deviceName == device.deviceName && current.isConnectionHealthy()) {
            return
        }

        if (!mgr.hasPermission(device)) {
            if (requestPermissionIfMissing) {
                permissionCoordinator.requestPermission(device)
            } else {
                val model = XrealAirProtocol.modelNameForPid(device.productId)
                if (_state.value !is GlassesHardwareState.PermissionDenied) {
                    _state.value = GlassesHardwareState.PermissionRequired(device.productId, model)
                }
            }
            return
        }
        connectToDevice(mgr, device)
    }

    private fun connectToDevice(mgr: UsbManager, device: UsbDevice) {
        connectJob?.cancel()
        detachInternal(resetStateToGeneric = false)
        val model = XrealAirProtocol.modelNameForPid(device.productId)
        _state.value = GlassesHardwareState.Connecting(device.productId, model)

        connectJob = scope.launch {
            val bridge = hidBridgeFactory(mgr, device, counters) {
                Timber.w("GLASSES_HID circuit breaker tripped; falling back to GenericDisplayPortBridge")
                detachInternal(resetStateToGeneric = false)
                _state.value = GlassesHardwareState.Faulted("HID timeout")
            }
            val connected = bridge.connectAndHandshake()
            if (!connected) {
                bridge.detach()
                _capabilities.value = GlassesCapabilities()
                _wearState.value = WearState.UNKNOWN
                _currentBrightness.value = null
                _currentTint.value = null
                _state.value = GlassesHardwareState.Faulted("Handshake failed")
                return@launch
            }
            activeHidBridge = bridge
            permissionCoordinator.registerDetachWatcher(device.deviceName)
            bridgeForwardingJob?.cancel()
            bridgeForwardingJob = scope.launch {
                launch { bridge.state.collect { _state.value = it } }
                launch { bridge.capabilities.collect { _capabilities.value = it } }
                launch { bridge.wearState.collect { _wearState.value = it } }
                launch { bridge.currentBrightness.collect { _currentBrightness.value = it } }
                launch { bridge.currentTint.collect { _currentTint.value = it } }
            }
        }
    }

    private fun onDeviceDetached(device: UsbDevice) {
        val current = activeHidBridge
        if (current != null && current.deviceName == device.deviceName) {
            Timber.i("GLASSES_HID device detached pid=0x%04x %s", device.productId, counters.formatSummary())
            detachInternal(resetStateToGeneric = true)
        } else if (XrealAirProtocol.isAllowedAirDevice(device)) {
            _state.value = GlassesHardwareState.GenericDisplayPort
        }
    }

    private fun detachInternal(resetStateToGeneric: Boolean) {
        connectJob?.cancel()
        connectJob = null
        bridgeForwardingJob?.cancel()
        bridgeForwardingJob = null
        val prev = activeHidBridge
        activeHidBridge = null
        prev?.detach()
        permissionCoordinator.unregisterDetachWatcher()
        _capabilities.value = GlassesCapabilities()
        _wearState.value = WearState.UNKNOWN
        _currentBrightness.value = null
        _currentTint.value = null
        if (resetStateToGeneric) {
            _state.value = GlassesHardwareState.GenericDisplayPort
        }
    }
}
