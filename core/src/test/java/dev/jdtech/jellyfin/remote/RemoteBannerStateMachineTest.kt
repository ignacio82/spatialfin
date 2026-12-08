package dev.jdtech.jellyfin.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteBannerStateMachineTest {

    @Test
    fun `hidden when unauthenticated or zero sessions`() {
        val state = RemoteBannerState()
        assertEquals(
            RemoteBannerMode.HIDDEN,
            state.resolveMode(isAuthenticated = false, availableSessionCount = 2, hasBoundSession = true),
        )
        assertEquals(
            RemoteBannerMode.HIDDEN,
            state.resolveMode(isAuthenticated = true, availableSessionCount = 0, hasBoundSession = false),
        )
    }

    @Test
    fun `unbound cross-user sessions show collapsed pill and never auto open banner`() {
        val state = RemoteBannerState(isBannerCollapsed = false, isSheetOpen = false)
        assertEquals(
            RemoteBannerMode.COLLAPSED_PILL,
            state.resolveMode(isAuthenticated = true, availableSessionCount = 2, hasBoundSession = false),
        )
    }

    @Test
    fun `collapsing banner transitions to collapsed pill and activating pill restores banner when bound`() {
        val open = RemoteBannerState()
        assertEquals(
            RemoteBannerMode.BANNER_OPEN,
            open.resolveMode(isAuthenticated = true, availableSessionCount = 1, hasBoundSession = true),
        )

        val collapsed = open.collapse()
        assertTrue(collapsed.isBannerCollapsed)
        assertFalse(collapsed.isSheetOpen)
        assertEquals(
            RemoteBannerMode.COLLAPSED_PILL,
            collapsed.resolveMode(isAuthenticated = true, availableSessionCount = 1, hasBoundSession = true),
        )

        val restoredFromPill = collapsed.activateCollapsedPill(hasBoundSession = true)
        assertFalse(restoredFromPill.isBannerCollapsed)
        assertFalse(restoredFromPill.isSheetOpen)
        assertEquals(
            RemoteBannerMode.BANNER_OPEN,
            restoredFromPill.resolveMode(isAuthenticated = true, availableSessionCount = 1, hasBoundSession = true),
        )

        // When unbound (e.g. only cross-user sessions), activating pill opens the device picker sheet
        val sheetFromUnboundPill = collapsed.activateCollapsedPill(hasBoundSession = false)
        assertTrue(sheetFromUnboundPill.isSheetOpen)
        assertEquals(
            RemoteBannerMode.SHEET_OPEN,
            sheetFromUnboundPill.resolveMode(isAuthenticated = true, availableSessionCount = 1, hasBoundSession = false),
        )

        // Closing sheet preserves isBannerCollapsed = true when opened via deep link while collapsed
        val backToPill = sheetFromUnboundPill.closeSheet()
        assertEquals(
            RemoteBannerMode.COLLAPSED_PILL,
            backToPill.resolveMode(isAuthenticated = true, availableSessionCount = 1, hasBoundSession = true),
        )
    }

    @Test
    fun `resetForUserChange clears collapsed and sheet state`() {
        val reset = RemoteBannerState.resetForUserChange()
        assertFalse(reset.isBannerCollapsed)
        assertFalse(reset.isSheetOpen)
    }
}
