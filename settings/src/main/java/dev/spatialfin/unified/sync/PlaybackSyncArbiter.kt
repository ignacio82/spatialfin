package dev.spatialfin.unified.sync

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Mutually exclusive playback synchronization modes across SpatialFin.
 */
enum class ActiveSyncMode {
    NONE,
    LOCAL_WATCH_TOGETHER,
    JELLYFIN_SYNCPLAY,
    SPLIT_AV,
    REMOTE_CONTROL,
}

/**
 * Result of requesting ownership of a playback synchronization mode from [PlaybackSyncArbiter].
 */
sealed interface SyncModeAcquireResult {
    data object Acquired : SyncModeAcquireResult

    data class Conflict(val activeMode: ActiveSyncMode) : SyncModeAcquireResult
}

/**
 * Leaf zero-dependency singleton enforcing mutual exclusion between Local Watch Together,
 * Jellyfin Server SyncPlay, Split-A/V Theater Audio, and inbound Jellyfin Remote Control.
 *
 * Lives in `:settings` so `:localsync`, `:fcast:session-ui`, `:core`, and `:player:local` can
 * arbitrate directly in-process without introducing Gradle cycles.
 */
@Singleton
class PlaybackSyncArbiter @Inject constructor() {
    private val lock = Any()
    private val _activeMode = MutableStateFlow(ActiveSyncMode.NONE)
    val activeMode: StateFlow<ActiveSyncMode> = _activeMode.asStateFlow()

    /**
     * Attempts to acquire [mode]. Succeeds idempotently if [mode] is already active or current
     * mode is [ActiveSyncMode.NONE]; otherwise returns [SyncModeAcquireResult.Conflict] with the
     * active conflicting mode so callers can prompt the user before stopping it.
     */
    fun tryAcquire(mode: ActiveSyncMode): SyncModeAcquireResult {
        require(mode != ActiveSyncMode.NONE) { "Use release() to return to ActiveSyncMode.NONE" }
        synchronized(lock) {
            val current = _activeMode.value
            if (current == ActiveSyncMode.NONE || current == mode) {
                _activeMode.value = mode
                return SyncModeAcquireResult.Acquired
            }
            return SyncModeAcquireResult.Conflict(current)
        }
    }

    /**
     * Releases [mode] if it currently holds ownership.
     */
    fun release(mode: ActiveSyncMode) {
        synchronized(lock) {
            if (_activeMode.value == mode) {
                _activeMode.value = ActiveSyncMode.NONE
            }
        }
    }

    /**
     * Returns true when [mode] currently owns synchronization.
     */
    fun isActive(mode: ActiveSyncMode): Boolean = _activeMode.value == mode

    /**
     * Returns true when any mode other than [ActiveSyncMode.NONE] and [allowedMode] is active.
     */
    fun hasConflictFor(allowedMode: ActiveSyncMode): Boolean {
        val current = _activeMode.value
        return current != ActiveSyncMode.NONE && current != allowedMode
    }
}
