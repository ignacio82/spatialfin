package dev.spatialfin

import androidx.compose.runtime.Stable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * Coordinates the single active [androidx.compose.runtime.saveable.SaveableStateHolder] provider
 * for the hoisted XR [androidx.navigation.compose.NavHost] across `HOME <-> FULL` space transitions
 * and `LOCKED <-> UNLOCKED` transitions.
 *
 * `SpatialPanel` hosts its Compose tree inside a `SpatialComposeView` whose default
 * `ViewCompositionStrategy.DisposeOnDetachedFromWindow` can detach asynchronously after `Subspace`
 * leaves composition. Tracking active mounts lets `UnifiedMainActivity` wait for the outgoing
 * provider to actually flush and release `"xr_nav_host"` before mounting the incoming space, and
 * falls back to a unique key if an outgoing subcomposition ever fails to release in time so
 * `SaveableStateHolderImpl` never throws `IllegalArgumentException: Key xr_nav_host was used multiple times`.
 */
@Stable
internal class XrNavHostMountTracker {
    private val activeKeyCounts = LinkedHashMap<String, Int>()
    private val _activeMounts = MutableStateFlow(0)
    val activeMounts: StateFlow<Int> = _activeMounts.asStateFlow()

    /**
     * Pure read-only key selection safe to call inside `remember { ... }`. Returns [preferredKey]
     * whenever it is not currently mounted; otherwise returns the lowest unused fallback key.
     */
    fun selectAvailableKey(preferredKey: String = CANONICAL_KEY): String {
        if ((activeKeyCounts[preferredKey] ?: 0) == 0) return preferredKey
        var index = 1
        while ((activeKeyCounts["${preferredKey}_fallback_$index"] ?: 0) > 0) {
            index++
        }
        val fallback = "${preferredKey}_fallback_$index"
        Timber.w(
            "XrNavHostMountTracker: %s still active (mounts=%d); selecting %s",
            preferredKey,
            _activeMounts.value,
            fallback,
        )
        return fallback
    }

    fun markMounted(key: String) {
        activeKeyCounts[key] = (activeKeyCounts[key] ?: 0) + 1
        _activeMounts.value = activeKeyCounts.values.sum()
    }

    fun markUnmounted(key: String) {
        val next = (activeKeyCounts[key] ?: 0) - 1
        if (next <= 0) {
            activeKeyCounts.remove(key)
        } else {
            activeKeyCounts[key] = next
        }
        _activeMounts.value = activeKeyCounts.values.sum()
    }

    suspend fun awaitAllUnmounted(timeoutMs: Long = DEFAULT_UNMOUNT_TIMEOUT_MS): Boolean {
        if (_activeMounts.value == 0) return true
        return withTimeoutOrNull(timeoutMs) {
            _activeMounts.first { it == 0 }
            true
        } ?: false
    }

    companion object {
        const val CANONICAL_KEY = "xr_nav_host"
        const val DEFAULT_UNMOUNT_TIMEOUT_MS = 500L
    }
}
