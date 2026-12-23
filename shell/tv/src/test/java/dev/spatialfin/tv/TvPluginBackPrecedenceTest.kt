package dev.spatialfin.tv

import org.junit.Assert.assertEquals
import org.junit.Test

class TvPluginBackPrecedenceTest {

    @Test
    fun `active TV plugin modal takes precedence over popping PluginBrowse or focusing rail`() {
        val withModal = decideTvBackAction(
            hasActiveModal = true,
            isArrangingHomeRow = false,
            isLibraryGridScrolled = false,
            navStackSize = 2,
            isRailVisible = true,
            isFocusInRail = false,
            currentRoute = TvRoute.Plugins,
        )
        assertEquals(TvBackAction.DISMISS_MODAL, withModal)

        val withoutModalSecondary = decideTvBackAction(
            hasActiveModal = false,
            isArrangingHomeRow = false,
            isLibraryGridScrolled = false,
            navStackSize = 2,
            isRailVisible = true,
            isFocusInRail = false,
            currentRoute = TvRoute.PluginBrowse,
        )
        assertEquals(TvBackAction.POP_SECONDARY_ENTRY, withoutModalSecondary)
    }
}
