package dev.spatialfin.unified.applock

import androidx.compose.runtime.staticCompositionLocalOf
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Seam for bracketing main-process system modals (e.g., BiometricPrompt / ConfirmDeviceCredential,
 * runtime permission dialogs) so App Lock background detection grants a bounded interactive grace
 * window while an OS modal temporarily pauses our Activity.
 */
fun interface SystemModalGraceHook {
    fun setSystemModalActive(active: Boolean)

    companion object {
        val NoOp = SystemModalGraceHook {}
    }
}

/**
 * Leaf zero-dependency singleton implementation of [SystemModalGraceHook].
 * Both [AppLockManager] and `XrPlayerSessionCoordinator` can inject this independently
 * without creating a Hilt singleton cycle.
 */
@Singleton
class SystemModalGraceState @Inject constructor() : SystemModalGraceHook {
    private val counter = AtomicInteger(0)
    private val _activeCount = MutableStateFlow(0)
    val activeCount: StateFlow<Int> = _activeCount.asStateFlow()

    private val _requestedMaxGraceMs = MutableStateFlow(DEFAULT_MODAL_GRACE_MAX_MS)
    val requestedMaxGraceMs: StateFlow<Long> = _requestedMaxGraceMs.asStateFlow()

    override fun setSystemModalActive(active: Boolean) {
        val next =
            if (active) {
                counter.incrementAndGet()
            } else {
                counter.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
            }
        if (next == 0) {
            _requestedMaxGraceMs.value = DEFAULT_MODAL_GRACE_MAX_MS
        }
        _activeCount.value = next
    }

    /**
     * Brackets a long-lived OS modal (such as Android's `WifiNetworkSpecifier` picker) with a
     * scoped extended App Lock grace ceiling while preserving SAM compatibility on
     * [SystemModalGraceHook].
     */
    fun acquireExtendedGrace(maxGraceMs: Long = EXTENDED_WIFI_PICKER_GRACE_MS) {
        _requestedMaxGraceMs.value = maxOf(_requestedMaxGraceMs.value, maxGraceMs.coerceIn(DEFAULT_MODAL_GRACE_MAX_MS, MAX_ALLOWED_GRACE_MS))
        setSystemModalActive(true)
    }

    fun releaseExtendedGrace() {
        setSystemModalActive(false)
    }

    companion object {
        const val DEFAULT_MODAL_GRACE_MAX_MS: Long = 20_000L
        const val EXTENDED_WIFI_PICKER_GRACE_MS: Long = 45_000L
        private const val MAX_ALLOWED_GRACE_MS: Long = 60_000L
    }
}

val LocalSystemModalGraceHook =
    staticCompositionLocalOf<SystemModalGraceHook> { SystemModalGraceHook.NoOp }
