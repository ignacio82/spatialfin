package dev.jdtech.jellyfin.player.beam

import dev.jdtech.jellyfin.core.diagnostics.CrashContextSnapshot
import dev.jdtech.jellyfin.player.beam.glasses.GlassesDisplayState
import dev.jdtech.jellyfin.player.beam.glasses.GlassesRenderTier
import dev.jdtech.jellyfin.player.core.sync.AudioRouteSyncProfileCoordinator
import dev.jdtech.jellyfin.player.core.sync.AudioRouteSyncState
import dev.jdtech.jellyfin.player.core.sync.AudioSubtitleSyncController
import dev.jdtech.jellyfin.player.local.presentation.GlassesPlaybackTelemetry
import dev.jdtech.jellyfin.player.session.voice.XrPlayerAction
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.spatialfin.glasses.GlassesCommandResult
import dev.spatialfin.glasses.GlassesHardwareBridge
import dev.spatialfin.glasses.GlassesTintLevel
import dev.spatialfin.glasses.xreal.XrealAirProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Distinct pause owners arbitrated by [BeamGlassesSessionBinder] so activity lifecycle callbacks
 * never accidentally override wear-sensor pauses or active HPD display mode switches.
 */
enum class PauseOwner {
    USER,
    WEAR_SENSOR,
    HPD_SWITCH,
    LIFECYCLE_STOP,
}

/**
 * Coordinates cross-cutting Beam glasses session invariants outside Compose UI:
 * - [PauseOwner] arbitration across `onResume()` and `onStop()`
 * - Activity-scoped [AudioRouteSyncProfileCoordinator] binding to main-process [AppPreferences]
 * - [CrashContextSnapshot] allowlisted glasses token updates
 * - Compact [GlassesPlaybackTelemetry] assembly for `PlaybackStatsOverlay`
 * - Unified [hasPhoneModalOpen] evaluation
 */
class BeamGlassesSessionBinder(
    private val appPreferences: AppPreferences,
    private val routeSyncCoordinator: AudioRouteSyncProfileCoordinator,
) {
    private val pauseLock = Any()
    private val activePauseOwners = LinkedHashSet<PauseOwner>()

    @Volatile
    var wasPlayingBeforeHpd: Boolean = false
        private set

    private val _pauseOwnersSnapshot = MutableStateFlow<Set<PauseOwner>>(emptySet())
    val pauseOwners: StateFlow<Set<PauseOwner>> = _pauseOwnersSnapshot.asStateFlow()

    /** Session-scoped manual electrochromic tint override (`null` = Auto mode). */
    private val _manualSessionTintOverride = MutableStateFlow<GlassesTintLevel?>(null)
    val manualSessionTintOverride: StateFlow<GlassesTintLevel?> = _manualSessionTintOverride.asStateFlow()

    val audioRouteState: StateFlow<AudioRouteSyncState>
        get() = routeSyncCoordinator.activeRouteState

    fun setManualSessionTintOverride(level: GlassesTintLevel?) {
        _manualSessionTintOverride.value = level
    }

    /**
     * Evaluates the electrochromic tint precedence table (Technical Plan §5):
     * 1. Exit / Phone Output / Activity Stop / App Lock -> always CLEAR
     * 2. Phone Modal Open (`hasPhoneModalOpen`) -> temporarily CLEAR
     * 3. Manual session tint override -> persists for Activity lifetime until Auto or exit
     * 4. Auto cinema dimming -> DARK when playing (`playWhenReadyDebounced`), else CLEAR
     */
    fun resolveTargetTint(
        isProjectingExternal: Boolean,
        isStoppingOrLocked: Boolean,
        hasPhoneModalOpen: Boolean,
        autoDimEnabled: Boolean,
        debouncedPlayWhenReady: Boolean,
    ): GlassesTintLevel {
        if (!isProjectingExternal || isStoppingOrLocked) return GlassesTintLevel.CLEAR
        if (hasPhoneModalOpen) return GlassesTintLevel.CLEAR
        _manualSessionTintOverride.value?.let { return it }
        if (!autoDimEnabled) return GlassesTintLevel.CLEAR
        return if (debouncedPlayWhenReady) GlassesTintLevel.DARK else GlassesTintLevel.CLEAR
    }

    /**
     * Returns whether opt-in wear-sensor auto-pause is permitted right now.
     * Always suppressed when OFF, during SyncPlay, during Split-A/V, or when outputting to Phone.
     */
    fun canTriggerWearAutoPause(
        wearAutoPauseEnabled: Boolean,
        isProjectingExternal: Boolean,
        isPlaying: Boolean,
        syncPlayActive: Boolean,
        splitAvActive: Boolean,
    ): Boolean =
        wearAutoPauseEnabled &&
            isProjectingExternal &&
            isPlaying &&
            !syncPlayActive &&
            !splitAvActive

    /**
     * Handles Phase 2+ glasses voice actions (OLED brightness, EC tint, and inverted-polarity
     * passthrough voice family). Returns `null` when [action] is not a glasses voice command or
     * when passthrough should fall through on non-glasses playback.
     */
    suspend fun handleGlassesVoiceAction(
        action: XrPlayerAction,
        bridge: GlassesHardwareBridge,
        isProjectingExternal: Boolean,
    ): String? {
        val caps = bridge.capabilities.value
        return when (action) {
            is XrPlayerAction.SetGlassesBrightness -> {
                if (!caps.supportsBrightness) return "Glasses brightness control is not connected"
                val maxStep = caps.maxBrightnessSteps.coerceAtLeast(XrealAirProtocol.MAX_BRIGHTNESS_STEP)
                val step = (action.levelFraction.coerceIn(0f, 1f) * maxStep).roundToInt().coerceIn(0, maxStep)
                when (val res = bridge.setBrightness(step)) {
                    GlassesCommandResult.Success -> "Glasses brightness set to ${(step * 100) / maxStep}%"
                    GlassesCommandResult.Unsupported -> "Glasses brightness is not supported"
                    is GlassesCommandResult.Failed -> "Could not set glasses brightness: ${res.reason}"
                }
            }
            is XrPlayerAction.AdjustGlassesBrightness -> {
                if (!caps.supportsBrightness) return "Glasses brightness control is not connected"
                val maxStep = caps.maxBrightnessSteps.coerceAtLeast(XrealAirProtocol.MAX_BRIGHTNESS_STEP)
                val current = bridge.currentBrightness.value ?: (maxStep / 2)
                val deltaSteps = (action.delta * maxStep).roundToInt().let {
                    if (it == 0) if (action.delta >= 0f) 1 else -1 else it
                }
                val next = (current + deltaSteps).coerceIn(0, maxStep)
                when (val res = bridge.setBrightness(next)) {
                    GlassesCommandResult.Success -> "Glasses brightness ${(next * 100) / maxStep}%"
                    GlassesCommandResult.Unsupported -> "Glasses brightness is not supported"
                    is GlassesCommandResult.Failed -> "Could not adjust glasses brightness: ${res.reason}"
                }
            }
            is XrPlayerAction.SetGlassesTint -> {
                if (!caps.supportsElectrochromicTint) return "Electrochromic lens tint is not available"
                if (action.level.trim().equals("auto", ignoreCase = true)) {
                    setManualSessionTintOverride(null)
                    return "Lens tint set to auto"
                }
                val level = GlassesTintLevel.fromKey(action.level)
                    ?: return "Unknown lens tint level: ${action.level}"
                setManualSessionTintOverride(level)
                when (val res = bridge.setTint(level)) {
                    GlassesCommandResult.Success -> "Lens tint set to ${level.label.lowercase()}"
                    GlassesCommandResult.Unsupported -> "Electrochromic lens tint is not supported"
                    is GlassesCommandResult.Failed -> "Could not set lens tint: ${res.reason}"
                }
            }
            is XrPlayerAction.ReportPassthroughStatus -> {
                if (!isProjectingExternal || !caps.supportsElectrochromicTint) return null
                val current = bridge.currentTint.value ?: GlassesTintLevel.CLEAR
                "Glasses lens tint is ${current.label.lowercase()}"
            }
            is XrPlayerAction.SetPassthrough -> {
                if (!isProjectingExternal || !caps.supportsElectrochromicTint) return null
                // Inverted polarity: passthrough ON = CLEAR lenses; passthrough OFF = DARK lenses.
                val target = if (action.enabled) GlassesTintLevel.CLEAR else GlassesTintLevel.DARK
                setManualSessionTintOverride(target)
                when (bridge.setTint(target)) {
                    GlassesCommandResult.Success -> if (action.enabled) "Lenses cleared" else "Lenses darkened"
                    else -> "Could not update glasses tint"
                }
            }
            is XrPlayerAction.TogglePassthrough -> {
                if (!isProjectingExternal || !caps.supportsElectrochromicTint) return null
                val current = bridge.currentTint.value ?: GlassesTintLevel.CLEAR
                val target = if (current == GlassesTintLevel.CLEAR) GlassesTintLevel.DARK else GlassesTintLevel.CLEAR
                setManualSessionTintOverride(target)
                when (bridge.setTint(target)) {
                    GlassesCommandResult.Success -> "Lens tint set to ${target.label.lowercase()}"
                    else -> "Could not toggle glasses tint"
                }
            }
            is XrPlayerAction.SetPassthroughOpacity -> {
                if (!isProjectingExternal || !caps.supportsElectrochromicTint) return null
                val target = GlassesTintLevel.fromPassthroughOpacity(action.opacity)
                setManualSessionTintOverride(target)
                when (bridge.setTint(target)) {
                    GlassesCommandResult.Success -> "Lens tint set to ${target.label.lowercase()}"
                    else -> "Could not set glasses tint"
                }
            }
            else -> null
        }
    }

    fun attachAudioRouteSync(
        scope: CoroutineScope,
        syncController: AudioSubtitleSyncController,
    ) {
        routeSyncCoordinator.attach(
            scope = scope,
            syncController = syncController,
            loadJson = { appPreferences.getValue(appPreferences.audioRouteSyncProfilesJson) },
            saveJson = { json ->
                if (appPreferences.isMainProcess) {
                    appPreferences.setValue(appPreferences.audioRouteSyncProfilesJson, json)
                }
            },
        )
    }

    fun detachAudioRouteSync() {
        routeSyncCoordinator.detach()
    }

    fun addPauseOwner(owner: PauseOwner) {
        synchronized(pauseLock) {
            activePauseOwners.add(owner)
            _pauseOwnersSnapshot.value = activePauseOwners.toSet()
        }
    }

    fun removePauseOwner(owner: PauseOwner) {
        synchronized(pauseLock) {
            activePauseOwners.remove(owner)
            _pauseOwnersSnapshot.value = activePauseOwners.toSet()
        }
    }

    fun hasPauseOwner(owner: PauseOwner): Boolean =
        synchronized(pauseLock) { owner in activePauseOwners }

    /**
     * Explicit user play clears user, wear-sensor, and lifecycle pause latches.
     */
    fun onExplicitUserPlay() {
        synchronized(pauseLock) {
            activePauseOwners.remove(PauseOwner.USER)
            activePauseOwners.remove(PauseOwner.WEAR_SENSOR)
            activePauseOwners.remove(PauseOwner.LIFECYCLE_STOP)
            _pauseOwnersSnapshot.value = activePauseOwners.toSet()
        }
    }

    fun onExplicitUserPause() {
        addPauseOwner(PauseOwner.USER)
    }

    fun beginHpdPause(currentlyPlaying: Boolean) {
        synchronized(pauseLock) {
            wasPlayingBeforeHpd = currentlyPlaying
            activePauseOwners.add(PauseOwner.HPD_SWITCH)
            _pauseOwnersSnapshot.value = activePauseOwners.toSet()
        }
    }

    /**
     * Ends an HPD switch fence and returns whether playback should auto-resume.
     */
    fun endHpdPauseShouldResume(): Boolean {
        synchronized(pauseLock) {
            activePauseOwners.remove(PauseOwner.HPD_SWITCH)
            val shouldResume = wasPlayingBeforeHpd &&
                PauseOwner.USER !in activePauseOwners &&
                PauseOwner.WEAR_SENSOR !in activePauseOwners &&
                PauseOwner.LIFECYCLE_STOP !in activePauseOwners
            wasPlayingBeforeHpd = false
            _pauseOwnersSnapshot.value = activePauseOwners.toSet()
            return shouldResume
        }
    }

    /**
     * Called from `BeamPlayerActivity.onStop()`. Returns `true` if `viewModel.playWhenReady`
     * should be updated from `player.playWhenReady`; returns `false` while [PauseOwner.HPD_SWITCH]
     * is active so transient HPD pauses do not overwrite the pre-HPD play intent.
     */
    fun onActivityStopShouldRecordPlayWhenReady(): Boolean {
        synchronized(pauseLock) {
            activePauseOwners.add(PauseOwner.LIFECYCLE_STOP)
            _pauseOwnersSnapshot.value = activePauseOwners.toSet()
            return PauseOwner.HPD_SWITCH !in activePauseOwners
        }
    }

    /**
     * Called from `BeamPlayerActivity.onResume()`. Returns whether `player.playWhenReady` may be
     * restored from [savedPlayWhenReady]. Never overrides [PauseOwner.WEAR_SENSOR] or
     * [PauseOwner.HPD_SWITCH].
     */
    fun shouldRestorePlayWhenReadyOnResume(savedPlayWhenReady: Boolean): Boolean {
        synchronized(pauseLock) {
            activePauseOwners.remove(PauseOwner.LIFECYCLE_STOP)
            _pauseOwnersSnapshot.value = activePauseOwners.toSet()
            if (!savedPlayWhenReady) return false
            if (PauseOwner.WEAR_SENSOR in activePauseOwners) return false
            if (PauseOwner.HPD_SWITCH in activePauseOwners) return false
            return true
        }
    }

    fun updateCrashContext(
        displayState: GlassesDisplayState,
        renderTier: GlassesRenderTier,
        connectedPid: Int? = null,
    ) {
        val pidHex = connectedPid?.let { String.format(Locale.US, "%04x", it and 0xFFFF) } ?: "none"
        CrashContextSnapshot.updateContext(
            glassesState = displayState.telemetryToken,
            glassesRenderTier = renderTier.name,
            glassesPidHex = pidHex,
        )
    }

    fun buildTelemetry(
        displayState: GlassesDisplayState,
        renderTier: GlassesRenderTier,
        colorPipeline: String = "Tier 0 Direct",
        hidStatus: String = "Generic DP",
        tintAndBrightness: String? = null,
    ): GlassesPlaybackTelemetry? {
        val active = displayState as? GlassesDisplayState.ExternalActive ?: return null
        val d = active.display
        val displaySummary = String.format(
            Locale.US,
            "%dx%d@%.0fHz%s",
            d.width,
            d.height,
            d.refreshRateHz,
            if (d.isKnownSdrPanel) " (SDR)" else "",
        )
        val route = routeSyncCoordinator.activeRouteState.value
        val routeSyncSummary = if (route.isSplitAvOwner) {
            "Split-A/V Theater (Local suspended)"
        } else {
            val signed = AudioSubtitleSyncController.formatSignedOffsetMs(route.currentOffsetMs)
            "${route.routeClass.displayLabel} ($signed)"
        }
        return GlassesPlaybackTelemetry(
            displaySummary = displaySummary,
            renderTier = renderTier.statsLabel,
            colorPipeline = colorPipeline,
            hidStatus = hidStatus,
            tintAndBrightness = tintAndBrightness,
            audioRouteSync = routeSyncSummary,
        )
    }

    companion object {
        /**
         * Single unified predicate covering all 5 Beam phone modal sources.
         */
        fun computeHasPhoneModalOpen(
            activeDialogNonNull: Boolean,
            playbackErrorNonNull: Boolean,
            transcodeInProgress: Boolean,
            showBeamAutoSyncRationale: Boolean,
            voiceSearchDialogActive: Boolean,
        ): Boolean =
            activeDialogNonNull ||
                playbackErrorNonNull ||
                transcodeInProgress ||
                showBeamAutoSyncRationale ||
                voiceSearchDialogActive
    }
}
