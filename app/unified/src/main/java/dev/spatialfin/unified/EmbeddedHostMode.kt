package dev.spatialfin.unified

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent

/**
 * Host-agnostic opt-in contract for external Android XR shells or embedding builds launching
 * SpatialFin inside a constrained window or `SpatialActivityPanel`.
 *
 * Callers pass [EXTRA_EMBEDDED_HOST] (`true`) on the initial `UnifiedMainActivity` intent.
 * Setting this extra only restricts capabilities (disables Full Space promotion, routes XR
 * playback to `MultitaskPlayerActivity`, hides Full Space / Split A/V / room-pinning UI, and
 * blocks SyncPlay), so it requires no caller authentication.
 */
object EmbeddedHostMode {
    const val EXTRA_EMBEDDED_HOST = "dev.spatialfin.extra.EMBEDDED_HOST"

    private const val MAX_CONTEXT_UNWRAP_STEPS = 32

    interface EmbeddedHostState {
        val isEmbeddedHost: Boolean
    }

    fun hasExtra(intent: Intent?): Boolean =
        intent?.getBooleanExtra(EXTRA_EMBEDDED_HOST, false) == true

    fun isActive(context: Context): Boolean {
        var current: Context? = context
        var steps = 0
        while (current != null && steps < MAX_CONTEXT_UNWRAP_STEPS) {
            if (current is EmbeddedHostState) {
                return current.isEmbeddedHost
            }
            if (current is Activity) {
                return hasExtra(current.intent)
            }
            val next = (current as? ContextWrapper)?.baseContext
            if (next == null || next === current) {
                break
            }
            current = next
            steps++
        }
        return false
    }
}
