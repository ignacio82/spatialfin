package dev.spatialfin.tv

import dev.jdtech.jellyfin.session.SessionMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvBackPrecedenceTest {

    @Test
    fun `level 1 modal dismissal takes precedence over every other state including rail focus`() {
        assertEquals(
            TvBackAction.DISMISS_MODAL,
            decideTvBackAction(
                hasActiveModal = true,
                isArrangingHomeRow = true,
                isLibraryGridScrolled = true,
                navStackSize = 3,
                isRailVisible = true,
                isFocusInRail = true,
                currentRoute = TvRoute.Plugins,
            ),
        )
    }

    @Test
    fun `level 2 exits HomeRowArrangeState before popping or focusing rail`() {
        assertEquals(
            TvBackAction.EXIT_ROW_ARRANGE,
            decideTvBackAction(
                hasActiveModal = false,
                isArrangingHomeRow = true,
                isLibraryGridScrolled = false,
                navStackSize = 1,
                isRailVisible = true,
                isFocusInRail = false,
                currentRoute = TvRoute.Home,
            ),
        )
    }

    @Test
    fun `level 3 scrolls library grid to top before popping secondary library entry`() {
        assertEquals(
            TvBackAction.SCROLL_LIBRARY_GRID_TO_TOP,
            decideTvBackAction(
                hasActiveModal = false,
                isArrangingHomeRow = false,
                isLibraryGridScrolled = true,
                navStackSize = 2,
                isRailVisible = false,
                isFocusInRail = false,
                currentRoute = TvRoute.Library,
            ),
        )
    }

    @Test
    fun `level 4 pops secondary entry when stack depth is greater than 1`() {
        assertEquals(
            TvBackAction.POP_SECONDARY_ENTRY,
            decideTvBackAction(
                hasActiveModal = false,
                isArrangingHomeRow = false,
                isLibraryGridScrolled = false,
                navStackSize = 2,
                isRailVisible = false,
                isFocusInRail = false,
                currentRoute = TvRoute.Detail,
            ),
        )
    }

    @Test
    fun `level 5 focuses left rail from top-level browse content`() {
        assertEquals(
            TvBackAction.FOCUS_LEFT_RAIL,
            decideTvBackAction(
                hasActiveModal = false,
                isArrangingHomeRow = false,
                isLibraryGridScrolled = false,
                navStackSize = 1,
                isRailVisible = true,
                isFocusInRail = false,
                currentRoute = TvRoute.Home,
            ),
        )
    }

    @Test
    fun `level 6 switches to Home when rail is focused on non-Home route and exits on Home`() {
        assertEquals(
            TvBackAction.SWITCH_TO_HOME_FROM_RAIL,
            decideTvBackAction(
                hasActiveModal = false,
                isArrangingHomeRow = false,
                isLibraryGridScrolled = false,
                navStackSize = 1,
                isRailVisible = true,
                isFocusInRail = true,
                currentRoute = TvRoute.Plugins,
            ),
        )
        assertEquals(
            TvBackAction.ALLOW_SYSTEM_EXIT,
            decideTvBackAction(
                hasActiveModal = false,
                isArrangingHomeRow = false,
                isLibraryGridScrolled = false,
                navStackSize = 1,
                isRailVisible = true,
                isFocusInRail = true,
                currentRoute = TvRoute.Home,
            ),
        )
    }

    @Test
    fun `rail mounts only on top-level browse routes and auto-hides on secondary and two-pane routes`() {
        val allowed =
            tvVisibleNavRoutes(
                sessionMode = SessionMode.SERVER_AUTHENTICATED,
                isOfflineMode = false,
                offlineBrowseEntered = false,
            )

        assertTrue(tvShouldShowNavigationRail(TvNavEntry.Home, allowed))
        assertTrue(tvShouldShowNavigationRail(TvNavEntry.Library(libraryId = null), allowed))
        assertTrue(tvShouldShowNavigationRail(TvNavEntry.MaSearch, allowed))
        assertTrue(tvShouldShowNavigationRail(TvNavEntry.Plugins, allowed))

        val hiddenEntries =
            listOf(
                TvNavEntry.Search,
                TvNavEntry.Settings,
                TvNavEntry.Library(libraryId = "lib-1", libraryName = "Movies", libraryType = "movies"),
                TvNavEntry.Detail(itemId = "ep-1"),
                TvNavEntry.Show(showId = "show-1"),
                TvNavEntry.Person(personId = "person-1"),
                TvNavEntry.SeasonRedirect(seasonId = "season-1"),
                TvNavEntry.NetworkShare(shareId = "share-1"),
                TvNavEntry.AddShare,
                TvNavEntry.AudioDetail(itemId = "a-1", title = "Album", detailType = "Album"),
                TvNavEntry.MaDetail,
                TvNavEntry.PluginBrowse(pluginId = "p-1"),
                TvNavEntry.SourcePicker,
                TvNavEntry.Servers,
            )
        hiddenEntries.forEach { entry ->
            assertFalse("Expected rail hidden on $entry", tvShouldShowNavigationRail(entry, allowed))
        }
    }

    @Test
    fun `hero routes suppress ambient background`() {
        assertTrue(tvIsHeroRoute(TvNavEntry.Home))
        assertTrue(tvIsHeroRoute(TvNavEntry.Show("show-1")))
        assertTrue(tvIsHeroRoute(TvNavEntry.Detail("item-1")))
        assertFalse(tvIsHeroRoute(TvNavEntry.Library()))
        assertFalse(tvIsHeroRoute(TvNavEntry.Settings))
        assertFalse(tvIsHeroRoute(TvNavEntry.Search))
    }
}
