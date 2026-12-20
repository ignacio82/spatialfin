package dev.jdtech.jellyfin.player.beam.glasses

import android.content.Context
import android.os.Build
import dev.jdtech.jellyfin.core.diagnostics.PlayerLaunchBreadcrumbs
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.spatialfin.glasses.GlassesCommandResult
import dev.spatialfin.glasses.GlassesDisplayMode
import dev.spatialfin.glasses.GlassesHardwareBridge
import dev.spatialfin.unified.ExternalDisplaySelector
import dev.spatialfin.unified.SelectedExternalDisplay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.util.UUID
import kotlin.math.abs

/**
 * Rendering tier for external DisplayPort glasses playback.
 */
enum class GlassesRenderTier(val statsLabel: String) {
    /** Zero-copy HWC SurfaceView (2D 0DoF, 75-100% scale, DRM, >= 16:9 HSBS/FSBS). */
    TIER_0_SURFACE_VIEW("Tier 0 (HWC SurfaceView)"),

    /** Media3 GlEffect pipeline (OU->SBS repack, <16:9 SBS pillarbox, HDR10 PQ->SDR tone-map). */
    TIER_1_MEDIA3_EFFECT("Tier 1 (Media3 GlEffect)"),
}

/**
 * Phone-side control surface state while projecting to external DisplayPort glasses.
 */
enum class PhoneSurfaceMode {
    ACTIVE_CONTROLS,
    OLED_BLACKOUT_TOUCHPAD,
    POCKET_LOCK,
}

/**
 * User-selected video output destination while an external DisplayPort display is attached.
 */
enum class GlassesVideoOutputTarget {
    GLASSES,
    PHONE,
}

/**
 * External display lifecycle states across Phase 1 (`PhoneOnly` <-> `ExternalActive`) and
 * Phase 3 (HPD mode switching, verification, automatic rollback, and unusable fallback).
 */
sealed interface GlassesDisplayState {
    val telemetryToken: String

    data object PhoneOnly : GlassesDisplayState {
        override val telemetryToken: String = "PHONE_ONLY"
    }

    data class ExternalActive(
        val display: SelectedExternalDisplay,
    ) : GlassesDisplayState {
        override val telemetryToken: String = "EXTERNAL_ACTIVE"
    }

    data class ModeSwitchPending(
        val switchTxId: String,
        val previousDisplay: SelectedExternalDisplay,
        val targetMode: GlassesDisplayMode,
        val requiresUserConfirmation: Boolean,
        val startedAtMs: Long,
    ) : GlassesDisplayState {
        override val telemetryToken: String = "MODE_SWITCH_PENDING"
    }

    data class VerifyingMode(
        val switchTxId: String,
        val display: SelectedExternalDisplay,
        val targetMode: GlassesDisplayMode,
        val requiresUserConfirmation: Boolean,
        val countdownSecondsRemaining: Int,
    ) : GlassesDisplayState {
        override val telemetryToken: String = "VERIFYING_MODE"
    }

    data class RollbackPending(
        val switchTxId: String,
        val reason: String,
        val attempt: Int,
    ) : GlassesDisplayState {
        override val telemetryToken: String = "ROLLBACK_PENDING"
    }

    data class ExternalUnusable(
        val reason: String,
    ) : GlassesDisplayState {
        override val telemetryToken: String = "EXTERNAL_UNUSABLE"
    }
}

data class VerifiedModeEntry(
    val hostFingerprint: String,
    val productId: Int,
    val firmwareVersion: String,
    val modeKey: String,
    val verifiedAtEpochMs: Long,
)

/**
 * Coordinates external DisplayPort display attach/detach, `"Video: Glasses / Phone"` output
 * toggling, out-of-band Settings mode verification, HPD-resilient `msgid 0x08` switching, and
 * automatic rollback to `1920x1080@60`.
 */
class GlassesDisplayStateMachine(
    private val appContext: Context? = null,
    private val appPreferences: AppPreferences? = null,
    private val hostFingerprintProvider: () -> String = { Build.FINGERPRINT ?: "unknown" },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
    private val nowMsProvider: () -> Long = { System.currentTimeMillis() },
) {
    private val _state = MutableStateFlow<GlassesDisplayState>(GlassesDisplayState.PhoneOnly)
    val state: StateFlow<GlassesDisplayState> = _state.asStateFlow()

    private val _outputTarget = MutableStateFlow(GlassesVideoOutputTarget.GLASSES)
    val outputTarget: StateFlow<GlassesVideoOutputTarget> = _outputTarget.asStateFlow()

    private val _attachedDisplay = MutableStateFlow<SelectedExternalDisplay?>(null)
    val attachedDisplay: StateFlow<SelectedExternalDisplay?> = _attachedDisplay.asStateFlow()

    private val _lastNotice = MutableStateFlow<String?>(null)
    val lastNotice: StateFlow<String?> = _lastNotice.asStateFlow()

    private var hpdTimeoutJob: Job? = null
    private var confirmCountdownJob: Job? = null
    private var activeBridge: GlassesHardwareBridge? = null
    private var activePid: Int = 0
    private var activeFirmware: String = ""

    /**
     * Updates the currently selected external presentation display (or `null` when detached / on
     * native glasses devices such as XREAL Beam Pro).
     */
    fun onExternalDisplayObserved(display: SelectedExternalDisplay?) {
        val previousAttached = _attachedDisplay.value
        _attachedDisplay.value = display
        val currentState = _state.value

        when (currentState) {
            is GlassesDisplayState.ModeSwitchPending -> {
                if (display == null) {
                    // Expected transient HPD drop during mode switch; stay in ModeSwitchPending
                    // without bouncing through PhoneOnly.
                    return
                }
                val samePanel = ExternalDisplaySelector.matchesSamePhysicalPanel(
                    prev = currentState.previousDisplay,
                    candidate = display,
                    solePresentationDisplay = true,
                )
                if (!samePanel) return
                // Wait until the display id actually changed OR mode already matches target.
                val modeMatches = matchesExpectedMode(display, currentState.targetMode)
                val displayReattached = display.displayId != currentState.previousDisplay.displayId
                if (!displayReattached && !modeMatches) return

                hpdTimeoutJob?.cancel()
                hpdTimeoutJob = null
                val elapsedMs = (nowMsProvider() - currentState.startedAtMs).coerceAtLeast(0L)
                if (modeMatches) {
                    if (currentState.requiresUserConfirmation) {
                        Timber.i(
                            "GLASSES_HPD tx=%s hpdDropMs=%d actual=%dx%d@%.2f outcome=AWAITING_CONFIRM",
                            currentState.switchTxId,
                            elapsedMs,
                            display.width,
                            display.height,
                            display.refreshRateHz,
                        )
                        startConfirmationCountdown(
                            switchTxId = currentState.switchTxId,
                            display = display,
                            targetMode = currentState.targetMode,
                        )
                    } else {
                        Timber.i(
                            "GLASSES_HPD tx=%s hpdDropMs=%d actual=%dx%d@%.2f outcome=VERIFIED",
                            currentState.switchTxId,
                            elapsedMs,
                            display.width,
                            display.height,
                            display.refreshRateHz,
                        )
                        clearBreadcrumbsAsync()
                        _state.value = GlassesDisplayState.ExternalActive(display)
                    }
                } else {
                    Timber.w(
                        "GLASSES_HPD tx=%s hpdDropMs=%d target=%s actual=%dx%d@%.2f outcome=MISMATCH_ROLLBACK",
                        currentState.switchTxId,
                        elapsedMs,
                        currentState.targetMode.key,
                        display.width,
                        display.height,
                        display.refreshRateHz,
                    )
                    removeVerifiedMode(currentState.targetMode.key)
                    triggerRollback(
                        switchTxId = currentState.switchTxId,
                        reason = "Host rejected ${currentState.targetMode.label} (returned ${display.width}x${display.height}@${display.refreshRateHz.toInt()}Hz)",
                        attempt = 1,
                    )
                }
                return
            }

            is GlassesDisplayState.RollbackPending -> {
                if (display == null) return
                if (matchesExpectedMode(display, GlassesDisplayMode.MODE_2D_60)) {
                    hpdTimeoutJob?.cancel()
                    hpdTimeoutJob = null
                    Timber.i(
                        "GLASSES_HPD tx=%s actual=%dx%d@%.2f outcome=ROLLBACK_OK",
                        currentState.switchTxId,
                        display.width,
                        display.height,
                        display.refreshRateHz,
                    )
                    clearBreadcrumbsAsync()
                    _lastNotice.value = "${currentState.reason}. Restored 1080p 60 Hz."
                    _state.value = GlassesDisplayState.ExternalActive(display)
                }
                return
            }

            is GlassesDisplayState.VerifyingMode -> {
                if (display == null) {
                    confirmCountdownJob?.cancel()
                    confirmCountdownJob = null
                    clearBreadcrumbsAsync()
                    _state.value = GlassesDisplayState.PhoneOnly
                }
                return
            }

            else -> Unit
        }

        if (display == null) {
            if (previousAttached != null) {
                Timber.i("GLASSES_DISPLAY detached displayId=%d", previousAttached.displayId)
            }
            clearBreadcrumbsAsync()
            _state.value = GlassesDisplayState.PhoneOnly
            return
        }

        val changedPanel = previousAttached == null ||
            previousAttached.displayId != display.displayId ||
            previousAttached.width != display.width ||
            previousAttached.height != display.height ||
            previousAttached.refreshRateHz != display.refreshRateHz
        if (changedPanel) {
            Timber.i(
                "GLASSES_DISPLAY attached displayId=%d mode=%dx%d@%.2f sdrPanel=%s pnp=%s pid=%s",
                display.displayId,
                display.width,
                display.height,
                display.refreshRateHz,
                display.isKnownSdrPanel,
                display.pnpId ?: "none",
                display.productId ?: "none",
            )
        }

        _state.value = when (_outputTarget.value) {
            GlassesVideoOutputTarget.GLASSES -> GlassesDisplayState.ExternalActive(display)
            GlassesVideoOutputTarget.PHONE -> GlassesDisplayState.PhoneOnly
        }
    }

    /**
     * Initiates an HPD display mode switch (`msgid 0x08`) via [bridge].
     *
     * When [requiresUserConfirmation] is `true` (out-of-band Settings probe), waits for the HPD
     * reconnect, verifies exact `WxH@Hz`, and then runs a 10-second confirmation countdown
     * requiring an explicit [confirmPendingMode] call before persisting into
     * `pref_glasses_verified_modes_json`.
     */
    fun beginModeSwitch(
        targetMode: GlassesDisplayMode,
        bridge: GlassesHardwareBridge,
        requiresUserConfirmation: Boolean,
        productId: Int = bridge.capabilities.value.productId,
        firmwareVersion: String = bridge.capabilities.value.firmwareVersion.orEmpty(),
    ): Boolean {
        val currentDisplay = _attachedDisplay.value ?: return false
        if (!bridge.isConnectionHealthy()) {
            _lastNotice.value = "XREAL USB HID connection is not active"
            return false
        }
        val switchTxId = UUID.randomUUID().toString().take(8)
        activeBridge = bridge
        activePid = productId
        activeFirmware = firmwareVersion

        val fromMode = "${currentDisplay.width}x${currentDisplay.height}@${currentDisplay.refreshRateHz.toInt()}"
        Timber.i(
            "GLASSES_HPD tx=%s fromMode=%s toMode=%s confirm=%s",
            switchTxId,
            fromMode,
            targetMode.key,
            requiresUserConfirmation,
        )
        markBreadcrumbAsync("glasses-hpd:${targetMode.key}")

        _state.value = GlassesDisplayState.ModeSwitchPending(
            switchTxId = switchTxId,
            previousDisplay = currentDisplay,
            targetMode = targetMode,
            requiresUserConfirmation = requiresUserConfirmation,
            startedAtMs = nowMsProvider(),
        )

        hpdTimeoutJob?.cancel()
        hpdTimeoutJob = scope.launch {
            val result = bridge.requestDisplayMode(targetMode, switchTxId)
            if (result !is GlassesCommandResult.Success) {
                Timber.w("GLASSES_HPD tx=%s writeFailed=%s", switchTxId, result)
                clearBreadcrumbsAsync()
                _lastNotice.value = "Failed to request ${targetMode.label}"
                _state.value = GlassesDisplayState.ExternalActive(currentDisplay)
                return@launch
            }
            delay(HPD_RECONNECT_TIMEOUT_MS)
            val stillPending = _state.value as? GlassesDisplayState.ModeSwitchPending
            if (stillPending?.switchTxId == switchTxId) {
                if (bridge.isConnectionHealthy()) {
                    Timber.w("GLASSES_HPD tx=%s outcome=TIMEOUT_ROLLBACK", switchTxId)
                    removeVerifiedMode(targetMode.key)
                    triggerRollback(
                        switchTxId = switchTxId,
                        reason = "${targetMode.label} timed out after ${HPD_RECONNECT_TIMEOUT_MS} ms",
                        attempt = 1,
                    )
                } else {
                    Timber.w("GLASSES_HPD tx=%s outcome=TIMEOUT_USB_DETACHED", switchTxId)
                    clearBreadcrumbsAsync()
                    _state.value = GlassesDisplayState.PhoneOnly
                }
            }
        }
        return true
    }

    /**
     * Explicit `"Keep Mode"` confirmation during out-of-band Settings probing.
     */
    fun confirmPendingMode() {
        val verifying = _state.value as? GlassesDisplayState.VerifyingMode ?: return
        confirmCountdownJob?.cancel()
        confirmCountdownJob = null
        recordVerifiedMode(
            productId = activePid,
            firmwareVersion = activeFirmware,
            modeKey = verifying.targetMode.key,
        )
        Timber.i(
            "GLASSES_HPD tx=%s mode=%s outcome=USER_CONFIRMED",
            verifying.switchTxId,
            verifying.targetMode.key,
        )
        clearBreadcrumbsAsync()
        _lastNotice.value = "${verifying.targetMode.label} verified and saved."
        _state.value = GlassesDisplayState.ExternalActive(verifying.display)
    }

    /**
     * Explicit `"Revert"` action during out-of-band Settings probing (or timeout expiry).
     */
    fun revertPendingMode(reason: String = "Mode not confirmed") {
        val verifying = _state.value as? GlassesDisplayState.VerifyingMode ?: return
        confirmCountdownJob?.cancel()
        confirmCountdownJob = null
        removeVerifiedMode(verifying.targetMode.key)
        triggerRollback(
            switchTxId = verifying.switchTxId,
            reason = reason,
            attempt = 1,
        )
    }

    /**
     * Stateless attach-time recovery when Air 2 / Air 2 Pro attaches stuck in `1280x720@60`.
     */
    fun triggerStatelessRecoveryTo1080p60(
        bridge: GlassesHardwareBridge,
        reason: String = "Recovered glasses from non-native 1280x720@60",
    ): Boolean {
        if (!bridge.isConnectionHealthy()) return false
        activeBridge = bridge
        val txId = UUID.randomUUID().toString().take(8)
        triggerRollback(switchTxId = txId, reason = reason, attempt = 1)
        return true
    }

    private fun startConfirmationCountdown(
        switchTxId: String,
        display: SelectedExternalDisplay,
        targetMode: GlassesDisplayMode,
    ) {
        confirmCountdownJob?.cancel()
        confirmCountdownJob = scope.launch {
            for (remaining in CONFIRM_COUNTDOWN_SECONDS downTo 1) {
                _state.value = GlassesDisplayState.VerifyingMode(
                    switchTxId = switchTxId,
                    display = display,
                    targetMode = targetMode,
                    requiresUserConfirmation = true,
                    countdownSecondsRemaining = remaining,
                )
                delay(1_000L)
            }
            val stillVerifying = _state.value as? GlassesDisplayState.VerifyingMode
            if (stillVerifying?.switchTxId == switchTxId) {
                revertPendingMode("${targetMode.label} confirmation timed out")
            }
        }
    }

    private fun triggerRollback(
        switchTxId: String,
        reason: String,
        attempt: Int,
    ) {
        val bridge = activeBridge
        if (bridge == null || !bridge.isConnectionHealthy() || attempt > MAX_ROLLBACK_ATTEMPTS) {
            Timber.e(
                "GLASSES_HPD tx=%s attempt=%d outcome=EXTERNAL_UNUSABLE reason=%s",
                switchTxId,
                attempt,
                reason,
            )
            clearBreadcrumbsAsync()
            _lastNotice.value = "Glasses display could not be restored automatically. Unplug and reconnect USB-C."
            _state.value = GlassesDisplayState.ExternalUnusable(reason)
            return
        }

        _state.value = GlassesDisplayState.RollbackPending(
            switchTxId = switchTxId,
            reason = reason,
            attempt = attempt,
        )

        hpdTimeoutJob?.cancel()
        hpdTimeoutJob = scope.launch {
            val res = bridge.requestDisplayMode(GlassesDisplayMode.MODE_2D_60, "$switchTxId-rb$attempt")
            if (res !is GlassesCommandResult.Success) {
                triggerRollback(switchTxId, reason, attempt + 1)
                return@launch
            }
            delay(HPD_RECONNECT_TIMEOUT_MS)
            val stillRollingBack = _state.value as? GlassesDisplayState.RollbackPending
            if (stillRollingBack?.switchTxId == switchTxId) {
                val latest = _attachedDisplay.value
                if (latest != null && matchesExpectedMode(latest, GlassesDisplayMode.MODE_2D_60)) {
                    clearBreadcrumbsAsync()
                    _lastNotice.value = "$reason. Restored 1080p 60 Hz."
                    _state.value = GlassesDisplayState.ExternalActive(latest)
                } else {
                    triggerRollback(switchTxId, reason, attempt + 1)
                }
            }
        }
    }

    /**
     * Switches video output between external glasses and the phone screen without unplugging USB-C.
     */
    fun setVideoOutputTarget(target: GlassesVideoOutputTarget) {
        if (_outputTarget.value == target) return
        _outputTarget.value = target
        val attached = _attachedDisplay.value
        _state.value = if (target == GlassesVideoOutputTarget.GLASSES && attached != null) {
            GlassesDisplayState.ExternalActive(attached)
        } else {
            GlassesDisplayState.PhoneOnly
        }
        Timber.i(
            "GLASSES_DISPLAY outputTarget=%s state=%s",
            target.name,
            _state.value.telemetryToken,
        )
    }

    fun isProjectingExternally(): Boolean = _state.value is GlassesDisplayState.ExternalActive

    fun isHpdTransitionActive(): Boolean =
        _state.value is GlassesDisplayState.ModeSwitchPending ||
            _state.value is GlassesDisplayState.RollbackPending

    fun verifiedModesForCurrentHost(
        productId: Int = activePid,
        firmwareVersion: String = activeFirmware,
    ): Set<String> {
        val raw = appPreferences?.getValue(appPreferences.glassesVerifiedModesJson)
        val host = hostFingerprintProvider()
        return decodeVerifiedModesJson(raw)
            .filter { entry ->
                entry.hostFingerprint == host &&
                    (productId == 0 || entry.productId == productId) &&
                    (firmwareVersion.isBlank() || entry.firmwareVersion == firmwareVersion)
            }
            .map { it.modeKey }
            .toSet()
    }

    fun recordVerifiedMode(productId: Int, firmwareVersion: String, modeKey: String) {
        val prefs = appPreferences ?: return
        if (!prefs.isMainProcess) return
        val host = hostFingerprintProvider()
        val existing = decodeVerifiedModesJson(prefs.getValue(prefs.glassesVerifiedModesJson))
            .filterNot {
                it.hostFingerprint == host &&
                    it.productId == productId &&
                    it.firmwareVersion == firmwareVersion &&
                    it.modeKey == modeKey
            }
        val updated = existing + VerifiedModeEntry(
            hostFingerprint = host,
            productId = productId,
            firmwareVersion = firmwareVersion,
            modeKey = modeKey,
            verifiedAtEpochMs = nowMsProvider(),
        )
        prefs.setValue(prefs.glassesVerifiedModesJson, encodeVerifiedModesJson(updated))
    }

    fun removeVerifiedMode(modeKey: String) {
        val prefs = appPreferences ?: return
        if (!prefs.isMainProcess) return
        val host = hostFingerprintProvider()
        val updated = decodeVerifiedModesJson(prefs.getValue(prefs.glassesVerifiedModesJson))
            .filterNot { it.hostFingerprint == host && it.modeKey == modeKey }
        prefs.setValue(
            prefs.glassesVerifiedModesJson,
            if (updated.isEmpty()) null else encodeVerifiedModesJson(updated),
        )
    }

    fun clearVerifiedModesForCurrentHost() {
        val prefs = appPreferences ?: return
        if (!prefs.isMainProcess) return
        val host = hostFingerprintProvider()
        val remaining = decodeVerifiedModesJson(prefs.getValue(prefs.glassesVerifiedModesJson))
            .filterNot { it.hostFingerprint == host }
        prefs.setValue(
            prefs.glassesVerifiedModesJson,
            if (remaining.isEmpty()) null else encodeVerifiedModesJson(remaining),
        )
    }

    fun clearNotice() {
        _lastNotice.value = null
    }

    fun reset() {
        hpdTimeoutJob?.cancel()
        hpdTimeoutJob = null
        confirmCountdownJob?.cancel()
        confirmCountdownJob = null
        clearBreadcrumbsAsync()
        _attachedDisplay.value = null
        _outputTarget.value = GlassesVideoOutputTarget.GLASSES
        _state.value = GlassesDisplayState.PhoneOnly
    }

    private fun markBreadcrumbAsync(phase: String) {
        val ctx = appContext ?: return
        scope.launch(ioDispatcher) {
            runCatching { PlayerLaunchBreadcrumbs.markPending(ctx, phase) }
        }
    }

    private fun clearBreadcrumbsAsync() {
        val ctx = appContext ?: return
        scope.launch(ioDispatcher) {
            runCatching { PlayerLaunchBreadcrumbs.clear(ctx) }
        }
    }

    companion object {
        const val HPD_RECONNECT_TIMEOUT_MS: Long = 6_000L
        const val CONFIRM_COUNTDOWN_SECONDS: Int = 10
        const val MAX_ROLLBACK_ATTEMPTS: Int = 2
        const val REFRESH_TOLERANCE_HZ: Float = 1.5f
        private const val SCHEMA_VERSION: Int = 1

        fun matchesExpectedMode(
            display: SelectedExternalDisplay,
            expected: GlassesDisplayMode,
        ): Boolean =
            display.width == expected.width &&
                display.height == expected.height &&
                abs(display.refreshRateHz - expected.refreshRateHz) <= REFRESH_TOLERANCE_HZ

        /**
         * Returns `true` when an Air 2 / Air 2 Pro panel is stuck in patched `nyan` firmware's
         * non-native `1280x720@60` fallback mode.
         */
        fun isStuckIn720pFallback(display: SelectedExternalDisplay): Boolean =
            display.minAllowedWidth >= 1920 &&
                display.minAllowedHeight >= 1080 &&
                (display.width < display.minAllowedWidth || display.height < display.minAllowedHeight)

        fun encodeVerifiedModesJson(entries: List<VerifiedModeEntry>): String {
            val arr = JSONArray()
            for (entry in entries) {
                arr.put(
                    JSONObject().apply {
                        put("host", entry.hostFingerprint)
                        put("pid", entry.productId)
                        put("fw", entry.firmwareVersion)
                        put("mode", entry.modeKey)
                        put("ts", entry.verifiedAtEpochMs)
                    },
                )
            }
            return JSONObject().apply {
                put("v", SCHEMA_VERSION)
                put("verified", arr)
            }.toString()
        }

        fun decodeVerifiedModesJson(raw: String?): List<VerifiedModeEntry> {
            if (raw.isNullOrBlank()) return emptyList()
            return runCatching {
                val root = JSONObject(raw)
                if (root.optInt("v", -1) != SCHEMA_VERSION) return emptyList()
                val arr = root.optJSONArray("verified") ?: return emptyList()
                buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val host = obj.optString("host", "")
                        val mode = obj.optString("mode", "")
                        if (host.isNotBlank() && mode.isNotBlank()) {
                            add(
                                VerifiedModeEntry(
                                    hostFingerprint = host,
                                    productId = obj.optInt("pid", 0),
                                    firmwareVersion = obj.optString("fw", ""),
                                    modeKey = mode,
                                    verifiedAtEpochMs = obj.optLong("ts", 0L),
                                ),
                            )
                        }
                    }
                }
            }.onFailure { err ->
                Timber.w(err, "GLASSES_HPD corrupt verified modes JSON; ignoring")
            }.getOrDefault(emptyList())
        }
    }
}
