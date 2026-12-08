package dev.jdtech.jellyfin.presentation.shell

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import kotlinx.coroutines.flow.StateFlow

/*
 * Seams that let the form-factor shell modules (`:shell:tv`, `:shell:beam`)
 * reach a couple of app-level host subsystems that stay in `:app:unified`
 * without an upward shell -> app dependency. The app supplies the
 * implementations via `CompositionLocalProvider` where it mounts each shell
 * (UnifiedMainActivity), and the shells consume them through `.current`.
 */

enum class RemoteControlOverlaySlot {
    ALL,
    BANNER_AND_SHEET,
    PILL_ONLY,
}

/**
 * Minimal cross-shell seam for the network remote-control overlay.
 * Backed by `@Singleton RemoteControlSessionCoordinator` (`:core`) and rendered
 * inside `:app:unified`; form-factor shells only observe modal state, close/open
 * the expanded sheet, and mount [RenderOverlay].
 */
interface RemoteControlHostController {
    val isSheetOpen: StateFlow<Boolean>
    fun openSheet(sessionId: String? = null)
    fun closeSheet()

    @Composable
    fun RenderOverlay(
        modifier: Modifier,
        isTv: Boolean,
        isXrFullSpace: Boolean,
        onCollapseFocusRestore: (() -> Unit)?,
        slot: RemoteControlOverlaySlot = RemoteControlOverlaySlot.ALL,
    )
}

val LocalRemoteControlHostController =
    compositionLocalOf<RemoteControlHostController?> { null }

/**
 * Reads + applies the FCast/SendSpin cast-receiver configuration for the cast
 * settings card. The backing wiring (`FCastReceiverWiring`) launches the
 * theater-only `XrFCastInboundPlayerActivity`, so it's `:player:xr`-coupled and
 * stays in `:app:unified`; the shell settings hubs reach the pure
 * pref-derived values + the restart-on-apply action through this controller.
 */
interface FCastReceiverController {
    fun isReceiverEnabled(prefs: AppPreferences): Boolean
    fun resolveDisplayName(prefs: AppPreferences): String
    fun applyReceiverConfig(context: Context, prefs: AppPreferences)
}

val LocalFCastReceiverController =
    compositionLocalOf<FCastReceiverController?> { null }
