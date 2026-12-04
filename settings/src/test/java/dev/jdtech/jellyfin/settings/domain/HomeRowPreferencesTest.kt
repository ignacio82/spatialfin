package dev.jdtech.jellyfin.settings.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Exercises [HomeRowPreferences] against an in-memory [FakeSharedPreferences] that
 * notifies listeners on `apply()`, including the full `Up Next` one-shot migration matrix.
 */
class HomeRowPreferencesTest {
    private lateinit var prefs: FakeSharedPreferences
    private lateinit var homeRows: HomeRowPreferences

    private val music = HomeRowIds.latest("11111111-1111-1111-1111-111111111111")
    private val movies = HomeRowIds.latest("22222222-2222-2222-2222-222222222222")

    private val onScreen =
        listOf(HomeRowIds.SUGGESTIONS, HomeRowIds.UP_NEXT, music, movies)

    @Before
    fun setUp() {
        prefs = FakeSharedPreferences()
        homeRows = HomeRowPreferences(AppPreferences(prefs))
    }

    @Test
    fun `hiding a latest row hides it and persists`() {
        homeRows.setVisible(music, false)

        assertFalse(homeRows.isVisible(music))
        assertTrue(homeRows.isVisible(movies))
        assertEquals(
            listOf(HomeRowIds.SUGGESTIONS, HomeRowIds.UP_NEXT, movies),
            homeRows.layout.value.arrange(onScreen) { it },
        )
        assertFalse(HomeRowPreferences(AppPreferences(prefs)).isVisible(music))
    }

    @Test
    fun `moving a latest row up reorders it and persists`() {
        homeRows.move(movies, onScreen, up = true)

        assertEquals(
            listOf(HomeRowIds.SUGGESTIONS, HomeRowIds.UP_NEXT, movies, music),
            homeRows.layout.value.arrange(onScreen) { it },
        )
        assertEquals(
            listOf(HomeRowIds.SUGGESTIONS, HomeRowIds.UP_NEXT, movies, music),
            HomeRowPreferences(AppPreferences(prefs)).layout.value.order,
        )
    }

    @Test
    fun `hiding then showing a latest row brings it back`() {
        homeRows.setVisible(music, false)
        homeRows.setVisible(music, true)

        assertTrue(homeRows.isVisible(music))
    }

    @Test
    fun `the layout flow emits on every change`() {
        val seen = mutableListOf<HomeRowLayout>()
        seen += homeRows.layout.value

        homeRows.setVisible(music, false)
        seen += homeRows.layout.value
        homeRows.move(movies, onScreen, up = true)
        seen += homeRows.layout.value

        assertEquals(3, seen.distinct().size)
    }

    @Test
    fun `toggling ALL_LATEST on unhides individually hidden latest rows`() {
        homeRows.setVisible(music, false)
        assertFalse(homeRows.isVisible(music))

        homeRows.setVisible(HomeRowIds.ALL_LATEST, true)
        assertTrue(homeRows.isVisible(HomeRowIds.ALL_LATEST))
        assertTrue(homeRows.isVisible(music))
        assertTrue(homeRows.isVisible(movies))
    }

    @Test
    fun `toggling ALL_LATEST off hides all latest rows`() {
        homeRows.setVisible(HomeRowIds.ALL_LATEST, false)
        assertFalse(homeRows.isVisible(HomeRowIds.ALL_LATEST))
        assertFalse(homeRows.isVisible(music))
        assertFalse(homeRows.isVisible(movies))
    }

    @Test
    fun `network share visibility syncs with AppPreferences and layout`() {
        val shareRow = HomeRowIds.networkShare("smb1")
        assertTrue(homeRows.isVisible(shareRow))

        homeRows.setVisible(shareRow, false)
        assertFalse(homeRows.isVisible(shareRow))
        assertFalse(AppPreferences(prefs).isNetworkShareHomeVisible("smb1"))

        homeRows.setVisible(shareRow, true)
        assertTrue(homeRows.isVisible(shareRow))
        assertTrue(AppPreferences(prefs).isNetworkShareHomeVisible("smb1"))
    }

    @Test
    fun `offline and plugin rows hide and unhide cleanly`() {
        val offlineRow = HomeRowIds.offline("movies")
        val pluginRow = HomeRowIds.plugin("my_plugin", "home")

        homeRows.setVisible(offlineRow, false)
        assertFalse(homeRows.isVisible(offlineRow))

        homeRows.setVisible(pluginRow, false)
        assertFalse(homeRows.isVisible(pluginRow))

        val restorable = homeRows.layout.value.restorableHiddenRows()
        val restorableIds = restorable.map { it.first }.toSet()
        assertTrue(restorableIds.contains(offlineRow))
        assertTrue(restorableIds.contains(pluginRow))

        homeRows.setVisible(offlineRow, true)
        assertTrue(homeRows.isVisible(offlineRow))

        homeRows.setVisible(pluginRow, true)
        assertTrue(homeRows.isVisible(pluginRow))
    }

    @Test
    fun `hiding and unhiding UP_NEXT dual-writes legacy booleans and survives restart without snap-back`() {
        val appPrefs = AppPreferences(prefs)
        assertTrue(homeRows.isVisible(HomeRowIds.UP_NEXT))

        homeRows.setVisible(HomeRowIds.UP_NEXT, false)
        assertFalse(homeRows.isVisible(HomeRowIds.UP_NEXT))
        assertFalse(appPrefs.getValue(appPrefs.homeContinueWatching))
        assertFalse(appPrefs.getValue(appPrefs.homeNextUp))

        val restartedHidden = HomeRowPreferences(AppPreferences(prefs))
        assertFalse(restartedHidden.isVisible(HomeRowIds.UP_NEXT))

        restartedHidden.setVisible(HomeRowIds.UP_NEXT, true)
        assertTrue(restartedHidden.isVisible(HomeRowIds.UP_NEXT))
        assertTrue(appPrefs.getValue(appPrefs.homeContinueWatching))
        assertTrue(appPrefs.getValue(appPrefs.homeNextUp))

        val restartedVisible = HomeRowPreferences(AppPreferences(prefs))
        assertTrue(restartedVisible.isVisible(HomeRowIds.UP_NEXT))
    }

    @Test
    fun `migration merges continue-only and next_up-only orders at earliest non-negative index`() {
        // Case 1: continue-only in order
        val p1 = FakeSharedPreferences()
        val app1 = AppPreferences(p1)
        app1.setValue(
            app1.homeRowLayout,
            """{"order":["suggestions","continue","latest:m"],"hidden":[]}""",
        )
        val migrated1 = HomeRowPreferences(app1)
        assertEquals(listOf("suggestions", HomeRowIds.UP_NEXT, "latest:m"), migrated1.layout.value.order)
        assertTrue(migrated1.isVisible(HomeRowIds.UP_NEXT))

        // Case 2: next_up-only in order (continue missing -> indexOf == -1 must be filtered out)
        val p2 = FakeSharedPreferences()
        val app2 = AppPreferences(p2)
        app2.setValue(
            app2.homeRowLayout,
            """{"order":["latest:m","next_up","suggestions"],"hidden":[]}""",
        )
        val migrated2 = HomeRowPreferences(app2)
        assertEquals(listOf("latest:m", HomeRowIds.UP_NEXT, "suggestions"), migrated2.layout.value.order)

        // Case 3: both present, next_up before continue -> up_next lands at earliest index
        val p3 = FakeSharedPreferences()
        val app3 = AppPreferences(p3)
        app3.setValue(
            app3.homeRowLayout,
            """{"order":["suggestions","next_up","latest:m","continue"],"hidden":[]}""",
        )
        val migrated3 = HomeRowPreferences(app3)
        assertEquals(listOf("suggestions", HomeRowIds.UP_NEXT, "latest:m"), migrated3.layout.value.order)
    }

    @Test
    fun `migration preserves visibility on split hidden flags and hides only when both off`() {
        // Split: continue off, next_up on -> UP_NEXT stays visible and strips legacy hidden IDs
        val pSplit = FakeSharedPreferences()
        val appSplit = AppPreferences(pSplit)
        appSplit.setValue(appSplit.homeContinueWatching, false)
        appSplit.setValue(appSplit.homeNextUp, true)
        appSplit.setValue(appSplit.homeRowLayout, """{"order":[],"hidden":["continue"]}""")
        val splitRows = HomeRowPreferences(appSplit)
        assertTrue(splitRows.isVisible(HomeRowIds.UP_NEXT))
        assertFalse(HomeRowIds.LEGACY_CONTINUE_WATCHING in splitRows.layout.value.hidden)
        assertTrue(splitRows.layout.value.restorableHiddenRows().none { it.first == HomeRowIds.LEGACY_CONTINUE_WATCHING })

        // Both off (one via boolean, one via JSON hidden) -> UP_NEXT hidden
        val pBothOff = FakeSharedPreferences()
        val appBothOff = AppPreferences(pBothOff)
        appBothOff.setValue(appBothOff.homeContinueWatching, false)
        appBothOff.setValue(appBothOff.homeNextUp, true)
        appBothOff.setValue(appBothOff.homeRowLayout, """{"order":[],"hidden":["next_up"]}""")
        val bothOffRows = HomeRowPreferences(appBothOff)
        assertFalse(bothOffRows.isVisible(HomeRowIds.UP_NEXT))
        assertEquals(listOf(HomeRowIds.UP_NEXT to "Up Next"), bothOffRows.layout.value.restorableHiddenRows())

        // Re-enabling after migration must NOT snap back on restart
        bothOffRows.setVisible(HomeRowIds.UP_NEXT, true)
        assertTrue(HomeRowPreferences(AppPreferences(pBothOff)).isVisible(HomeRowIds.UP_NEXT))
    }

    @Test
    fun `hiding suggestions row hides it and persists in layout and preferences`() {
        assertTrue(homeRows.isVisible(HomeRowIds.SUGGESTIONS))

        homeRows.setVisible(HomeRowIds.SUGGESTIONS, false)

        assertFalse(homeRows.isVisible(HomeRowIds.SUGGESTIONS))
        assertFalse(AppPreferences(prefs).getValue(AppPreferences(prefs).homeSuggestions))
        assertTrue(homeRows.layout.value.hidden.contains(HomeRowIds.SUGGESTIONS))
        val restarted = HomeRowPreferences(AppPreferences(prefs))
        assertFalse(restarted.isVisible(HomeRowIds.SUGGESTIONS))
        assertTrue(restarted.layout.value.hidden.contains(HomeRowIds.SUGGESTIONS))
    }

    @Test
    fun `unhiding suggestions row restores visibility and persists`() {
        homeRows.setVisible(HomeRowIds.SUGGESTIONS, false)
        assertFalse(homeRows.isVisible(HomeRowIds.SUGGESTIONS))

        homeRows.setVisible(HomeRowIds.SUGGESTIONS, true)
        assertTrue(homeRows.isVisible(HomeRowIds.SUGGESTIONS))
        assertTrue(AppPreferences(prefs).getValue(AppPreferences(prefs).homeSuggestions))
        assertFalse(homeRows.layout.value.hidden.contains(HomeRowIds.SUGGESTIONS))

        val restarted = HomeRowPreferences(AppPreferences(prefs))
        assertTrue(restarted.isVisible(HomeRowIds.SUGGESTIONS))
        assertFalse(restarted.layout.value.hidden.contains(HomeRowIds.SUGGESTIONS))
    }

    @Test
    fun `toggling home suggestions via shared preferences syncs layout hidden set`() {
        val appPrefs = AppPreferences(prefs)
        assertTrue(homeRows.isVisible(HomeRowIds.SUGGESTIONS))

        appPrefs.setValue(appPrefs.homeSuggestions, false)
        assertFalse(homeRows.isVisible(HomeRowIds.SUGGESTIONS))
        assertTrue(homeRows.layout.value.hidden.contains(HomeRowIds.SUGGESTIONS))

        appPrefs.setValue(appPrefs.homeSuggestions, true)
        assertTrue(homeRows.isVisible(HomeRowIds.SUGGESTIONS))
        assertFalse(homeRows.layout.value.hidden.contains(HomeRowIds.SUGGESTIONS))
    }

    @Test
    fun `companion sync does not overwrite home row visibility`() {
        val appPrefs = AppPreferences(prefs)
        homeRows.setVisible(HomeRowIds.SUGGESTIONS, false)
        assertFalse(homeRows.isVisible(HomeRowIds.SUGGESTIONS))

        val applied = appPrefs.applyCompanionPreference("home_suggestions", "true")
        assertFalse(applied)
        assertFalse(homeRows.isVisible(HomeRowIds.SUGGESTIONS))
        assertFalse(appPrefs.getValue(appPrefs.homeSuggestions))
    }
}
