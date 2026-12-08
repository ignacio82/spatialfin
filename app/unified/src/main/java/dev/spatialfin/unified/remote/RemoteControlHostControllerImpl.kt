package dev.spatialfin.unified.remote

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.jdtech.jellyfin.presentation.shell.RemoteControlHostController
import dev.jdtech.jellyfin.presentation.shell.RemoteControlOverlaySlot
import dev.jdtech.jellyfin.remote.RemoteControlSessionCoordinator
import dev.spatialfin.unified.RemoteControlOverlayHost
import kotlinx.coroutines.flow.StateFlow

class RemoteControlHostControllerImpl(
    private val coordinator: RemoteControlSessionCoordinator,
) : RemoteControlHostController {

    override val isSheetOpen: StateFlow<Boolean>
        get() = coordinator.isSheetOpen

    override fun openSheet(sessionId: String?) {
        coordinator.openSheet(sessionId)
    }

    override fun closeSheet() {
        coordinator.closeSheet()
    }

    @Composable
    override fun RenderOverlay(
        modifier: Modifier,
        isTv: Boolean,
        isXrFullSpace: Boolean,
        onCollapseFocusRestore: (() -> Unit)?,
        slot: RemoteControlOverlaySlot,
    ) {
        RemoteControlOverlayHost(
            coordinator = coordinator,
            isTv = isTv,
            isXrFullSpace = isXrFullSpace,
            onCollapseFocusRestore = onCollapseFocusRestore,
            slot = slot,
            modifier = modifier,
        )
    }
}
