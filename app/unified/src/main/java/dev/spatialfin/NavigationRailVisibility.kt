package dev.spatialfin

import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavDestination.Companion.hierarchy

internal fun NavDestination?.shouldShowNavigationRail(
    navigationItems: List<TabBarItem>,
    searchExpanded: Boolean,
    keepVisibleDuringSearch: Boolean = false,
): Boolean {
    // Search remains expanded when opening a result so Back can restore it.
    // In Full Space XR (`keepVisibleDuringSearch = true`), keep the left rail orbiter
    // visible during Search so the user is never stranded without top-level navigation.
    val isSearchVisible =
        !keepVisibleDuringSearch && searchExpanded && this?.hasRoute(MediaRoute::class) == true
    return navigationItems.any { item ->
        this?.hierarchy?.any { it.hasRoute(item.route::class) } == true
    } && !isSearchVisible
}
