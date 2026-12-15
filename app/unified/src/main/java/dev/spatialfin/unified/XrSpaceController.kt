package dev.spatialfin.unified

import android.os.Handler
import android.os.Looper
import androidx.xr.runtime.Session
import androidx.xr.scenecore.Scene
import androidx.xr.scenecore.SpatialCapability
import androidx.xr.scenecore.scene
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber

/** The two XR browsing/playback modes supported by SpatialFin. */
enum class XrSpaceMode { HOME, FULL }

/**
 * Runtime state exposed to Compose.
 *
 * [transitioning] flips true briefly around a mode switch so the UI can fade the
 * main surface instead of popping straight into the new layout. The controller
 * clears it on a short timer; Compose is expected to animate alpha when it
 * changes.
 */
data class XrSpaceUiState(
    val mode: XrSpaceMode = XrSpaceMode.HOME,
    val spatialUiAvailable: Boolean = false,
    val transitioning: Boolean = false,
)

/**
 * Owns XR space-mode transitions for [UnifiedMainActivity].
 *
 * Wraps [Session] so callers never call requestFullSpace / requestHomeSpace directly.
 * All transitions are guarded by a capability check so the app never crashes when spatial
 * features are unavailable.
 */
class XrSpaceController private constructor(
    private val session: Session,
    private val appPreferences: AppPreferences,
    private val isEmbeddedHost: Boolean,
    private val sceneProvider: () -> Scene,
) {
    constructor(
        session: Session,
        appPreferences: AppPreferences,
        isEmbeddedHost: Boolean = false,
    ) : this(
        session = session,
        appPreferences = appPreferences,
        isEmbeddedHost = isEmbeddedHost,
        sceneProvider = { session.scene },
    )

    internal constructor(
        session: Session,
        appPreferences: AppPreferences,
        isEmbeddedHost: Boolean = false,
        sceneProvider: () -> Scene,
        @Suppress("UNUSED_PARAMETER") internalMarker: Unit = Unit,
    ) : this(
        session = session,
        appPreferences = appPreferences,
        isEmbeddedHost = isEmbeddedHost,
        sceneProvider = sceneProvider,
    )

    private val _uiState = MutableStateFlow(
        XrSpaceUiState(spatialUiAvailable = checkSpatialCapability())
    )
    val uiState: StateFlow<XrSpaceUiState> = _uiState.asStateFlow()

    val currentMode: XrSpaceMode get() = _uiState.value.mode

    /**
     * Read the launch preference and enter Full Space if configured and capable.
     *
     * If [isCasting] reports an active FCast session, the guard short-circuits — there's nothing
     * to render immersively while a remote receiver is doing the playback, and flipping into Full
     * Space would just show the user a black void.
     */
    fun applyLaunchPreference(isCasting: () -> Boolean = { false }) {
        if (isEmbeddedHost) {
            Timber.d("XrSpaceController: skipping launch preference — embedded host active")
            return
        }
        if (isCasting()) {
            Timber.d("XrSpaceController: skipping Full Space promotion — cast is active")
            return
        }
        val launchMode = appPreferences.getValue(appPreferences.xrLaunchMode)
        val lastUsed = appPreferences.getValue(appPreferences.xrLastUsedMode)
        val wantFull = when (launchMode) {
            "full" -> true
            "last_used" -> lastUsed == "full"
            else -> false // "home" is the default
        }
        Timber.i(
            "XrSpaceController: launchMode=%s lastUsed=%s wantFull=%b",
            launchMode,
            lastUsed,
            wantFull,
        )
        if (wantFull) {
            enterFullSpace()
        } else {
            enterHomeSpace()
        }
    }

    fun enterHomeSpace() {
        if (isEmbeddedHost) {
            Timber.d("XrSpaceController: skipping enterHomeSpace — embedded host active")
            return
        }
        // Flip the mode atomically together with the transitioning flag so the
        // outgoing composable (FullSpaceContent) disposes immediately. Fading the
        // old tree while the Subspace is already tearing down raced the XR
        // SpatialPanel node teardown on device. Only the incoming HomeSpaceContent
        // animates alpha from 0 → 1.
        runCatching { sceneProvider().requestHomeSpace() }
            .onFailure { Timber.w(it, "XrSpaceController: requestHomeSpace failed") }
        _uiState.value = _uiState.value.copy(mode = XrSpaceMode.HOME, transitioning = true)
        appPreferences.setValue(appPreferences.xrLastUsedMode, "home")
        scheduleEndTransition()
    }

    fun enterFullSpace() {
        if (isEmbeddedHost) {
            Timber.d("XrSpaceController: skipping enterFullSpace — embedded host active")
            return
        }
        // Don't gate on SPATIAL_3D_CONTENT here — that capability only becomes true *after*
        // the app is already in Full Space, so checking it before requesting the transition
        // would always block the user-initiated switch.  Let the system decide; if the device
        // cannot honor it, requestFullSpace() will throw and we log + stay in HOME.
        runCatching { sceneProvider().requestFullSpace() }
            .onSuccess {
                _uiState.value = _uiState.value.copy(
                    mode = XrSpaceMode.FULL,
                    spatialUiAvailable = true,
                    transitioning = true,
                )
                appPreferences.setValue(appPreferences.xrLastUsedMode, "full")
                scheduleEndTransition()
            }
            .onFailure {
                Timber.w(it, "XrSpaceController: requestFullSpace failed — staying in Home Space")
            }
    }

    private fun scheduleEndTransition() {
        transitionHandler.removeCallbacksAndMessages(null)
        transitionHandler.postDelayed(
            { _uiState.value = _uiState.value.copy(transitioning = false) },
            TRANSITION_FADE_MS,
        )
    }

    fun toggleSpace() = when (currentMode) {
        XrSpaceMode.HOME -> enterFullSpace()
        XrSpaceMode.FULL -> enterHomeSpace()
    }

    /** Re-check hardware capability (e.g. after a configuration change). */
    fun refreshCapabilities() {
        _uiState.value = _uiState.value.copy(spatialUiAvailable = checkSpatialCapability())
    }

    private fun checkSpatialCapability(): Boolean = runCatching {
        sceneProvider().spatialCapabilities.contains(SpatialCapability.SPATIAL_3D_CONTENT)
    }.getOrDefault(false)

    private val transitionHandler = Handler(Looper.getMainLooper())

    companion object {
        /** How long the fade overlay stays on-screen after a mode switch. */
        const val TRANSITION_FADE_MS = 320L
    }
}
