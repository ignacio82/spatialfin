package dev.spatialfin.tv

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Login
import androidx.compose.material.icons.rounded.People
import androidx.compose.material.icons.rounded.SpeakerGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.core.presentation.components.userPrimaryImageUri
import dev.jdtech.jellyfin.models.User

internal val TV_RAIL_COLLAPSED_WIDTH = 68.dp
internal val TV_RAIL_EXPANDED_WIDTH = 232.dp
internal val TV_RAIL_ROW_HEIGHT = 44.dp
internal const val TV_RAIL_ANIM_MS = 120

/**
 * Pure 6-level Android TV `BACK` precedence decision model.
 *
 * Level 1: Dismiss active modal dialog / sheet / overlay.
 * Level 2: Exit `HomeRowArrangeState`.
 * Level 3: Scroll `TvLibraryScreen` grid back to index 0 and focus item 0.
 * Level 4: Pop secondary / two-pane `TvNavEntry` from the backstack.
 * Level 5: Move focus from top-level browse content to the left navigation rail.
 * Level 6: When focus is already in the left rail on a non-Home top-level route, switch to
 *          `Home` and focus content; on `Home`, allow system exit (`ALLOW_SYSTEM_EXIT`).
 */
internal enum class TvBackAction {
    DISMISS_MODAL,
    EXIT_ROW_ARRANGE,
    SCROLL_LIBRARY_GRID_TO_TOP,
    POP_SECONDARY_ENTRY,
    FOCUS_LEFT_RAIL,
    SWITCH_TO_HOME_FROM_RAIL,
    ALLOW_SYSTEM_EXIT,
}

internal fun decideTvBackAction(
    hasActiveModal: Boolean,
    isArrangingHomeRow: Boolean,
    isLibraryGridScrolled: Boolean,
    navStackSize: Int,
    isRailVisible: Boolean,
    isFocusInRail: Boolean,
    currentRoute: TvRoute,
): TvBackAction =
    when {
        hasActiveModal -> TvBackAction.DISMISS_MODAL
        isArrangingHomeRow -> TvBackAction.EXIT_ROW_ARRANGE
        isLibraryGridScrolled -> TvBackAction.SCROLL_LIBRARY_GRID_TO_TOP
        navStackSize > 1 -> TvBackAction.POP_SECONDARY_ENTRY
        isRailVisible && !isFocusInRail -> TvBackAction.FOCUS_LEFT_RAIL
        isRailVisible && isFocusInRail && currentRoute != TvRoute.Home ->
            TvBackAction.SWITCH_TO_HOME_FROM_RAIL
        else -> TvBackAction.ALLOW_SYSTEM_EXIT
    }

/**
 * Canonical rail visibility rule: mounted ONLY on top-level browse routes (`Home`, Libraries hub,
 * `Music`, `Sources`) and auto-hidden on every secondary/two-pane route (`Search`, `Settings`,
 * `Detail`, `Show`, `Person`, `Library` collection grid, `MaDetail`, `AudioDetail`, `NetworkShare`,
 * `AddShare`, `Photo`, `SeasonRedirect`, `PluginBrowse`, and setup/auth routes).
 */
internal fun tvShouldShowNavigationRail(
    topEntry: TvNavEntry,
    allowedTopRoutes: List<TvRoute>,
): Boolean {
    if (allowedTopRoutes.isEmpty()) return false
    return when (topEntry) {
        is TvNavEntry.Home -> TvRoute.Home in allowedTopRoutes
        is TvNavEntry.Library -> topEntry.libraryId == null && TvRoute.Library in allowedTopRoutes
        is TvNavEntry.MaSearch -> TvRoute.MaSearch in allowedTopRoutes
        is TvNavEntry.Plugins -> TvRoute.Plugins in allowedTopRoutes
        else -> false
    }
}

internal fun tvIsHeroRoute(topEntry: TvNavEntry): Boolean =
    topEntry is TvNavEntry.Home || topEntry is TvNavEntry.Show || topEntry is TvNavEntry.Detail

/**
 * Android TV Z-overlay left navigation rail:
 * - Fixed [TV_RAIL_COLLAPSED_WIDTH] (`68dp`) icon gutter when unfocused.
 * - Z-layered [TV_RAIL_EXPANDED_WIDTH] (`232dp`) overlay panel animated purely via `graphicsLayer`
 *   (`translationX` / `alpha`, `tween(120)`) over a dark translucent scrim when any rail item holds
 *   focus — zero content-pane re-measure/relayout on expand or collapse.
 * - Fits all `<= 8` `44dp` focusable rows inside `<= 424dp` (`<= 492dp` TV safe height).
 */
@Composable
internal fun TvNavigationRail(
    currentRoute: TvRoute,
    navItems: List<TvNavItem>,
    railFocusRequester: FocusRequester,
    contentFocusRequester: FocusRequester,
    isRailFocused: Boolean,
    onRailFocusChanged: (Boolean) -> Unit,
    onNavigate: (TvRoute) -> Unit,
    onCollapseToContent: () -> Unit,
    user: User?,
    serverAddress: String?,
    showUserSwitcher: Boolean,
    showSignInAction: Boolean,
    onUserClick: () -> Unit,
    onSignInClick: () -> Unit,
    theaterRoomLabel: String?,
    onTheaterAudioClick: (() -> Unit)?,
    onWatchTogetherClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val expandProgress by
        animateFloatAsState(
            targetValue = if (isRailFocused) 1f else 0f,
            animationSpec = tween(durationMillis = TV_RAIL_ANIM_MS),
            label = "tvRailExpand",
        )
    val density = LocalDensity.current
    val slideOffsetPx = with(density) { (TV_RAIL_EXPANDED_WIDTH - TV_RAIL_COLLAPSED_WIDTH).toPx() }

    val hasWatchTogetherUtility = onWatchTogetherClick != null
    val hasTheaterUtility = onTheaterAudioClick != null
    val hasAccountUtility = showSignInAction || showUserSwitcher
    val totalFooterRows = (if (hasWatchTogetherUtility) 1 else 0) + (if (hasTheaterUtility) 1 else 0) + (if (hasAccountUtility) 1 else 0)
    val totalRows = navItems.size + totalFooterRows

    Box(modifier = modifier.fillMaxSize()) {
        // Translucent scrim behind expanded rail overlay (zero layout pass)
        if (expandProgress > 0.01f) {
            Box(
                modifier =
                    Modifier.fillMaxSize()
                        .graphicsLayer { alpha = expandProgress * 0.58f }
                        .background(Color.Black)
            )
        }

        // Fixed-width 232dp Z-overlay surface shifted left by graphicsLayer when collapsed so only
        // the crisp 68dp icon gutter stays visible without triggering any layout pass.
        Box(
            modifier =
                Modifier.width(TV_RAIL_EXPANDED_WIDTH)
                    .fillMaxHeight()
                    .graphicsLayer {
                        // Keep the left edge anchored at x = 0; clip the background smoothly using
                        // alpha/translation on the expanded backdrop layer while icons stay fixed.
                        translationX = 0f
                    }
        ) {
            // Collapsed 68dp gutter background
            Box(
                modifier =
                    Modifier.width(TV_RAIL_COLLAPSED_WIDTH)
                        .fillMaxHeight()
                        .background(Color(0xE606111B))
            )
            // Expanded 232dp overlay background animated purely via graphicsLayer
            Box(
                modifier =
                    Modifier.fillMaxSize()
                        .graphicsLayer {
                            alpha = expandProgress
                            translationX = -(1f - expandProgress) * slideOffsetPx * 0.15f
                        }
                        .background(Color(0xF5081422))
                        .border(
                            width = 1.dp,
                            color = Color.White.copy(alpha = 0.08f * expandProgress),
                        )
            )

            Column(
                modifier =
                    Modifier.fillMaxSize()
                        .onFocusChanged { focusState -> onRailFocusChanged(focusState.hasFocus) }
                        .focusGroup()
                        .padding(horizontal = 10.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                // App icon header (decorative, non-focusable)
                Row(
                    modifier = Modifier.height(36.dp).padding(start = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Image(
                        painter = painterResource(id = CoreR.drawable.ic_launcher_foreground),
                        contentDescription = "SpatialFin",
                        modifier = Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)),
                    )
                    if (expandProgress > 0.05f) {
                        Text(
                            text = "SpatialFin",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                            maxLines = 1,
                            modifier = Modifier.graphicsLayer { alpha = expandProgress },
                        )
                    }
                }

                Spacer(Modifier.height(6.dp))

                // Primary destinations (<= 6 rows, 44dp each)
                navItems.forEachIndexed { index, item ->
                    val isSelected = currentRoute == item.route
                    val isFirst = index == 0
                    val isLast = totalFooterRows == 0 && index == navItems.lastIndex
                    val requesterModifier =
                        if (isSelected || (navItems.none { it.route == currentRoute } && index == 0)) {
                            Modifier.focusRequester(railFocusRequester)
                        } else {
                            Modifier
                        }
                    TvRailRow(
                        label = item.label,
                        icon = item.icon,
                        selected = isSelected,
                        expandProgress = expandProgress,
                        isFirst = isFirst,
                        isLast = isLast,
                        contentFocusRequester = contentFocusRequester,
                        modifier = requesterModifier,
                        onClick = {
                            if (isSelected) {
                                onCollapseToContent()
                            } else {
                                onNavigate(item.route)
                            }
                        },
                    )
                }

                if (totalFooterRows > 0) {
                    Box(
                        modifier =
                            Modifier.fillMaxWidth()
                                .padding(vertical = 4.dp, horizontal = 8.dp)
                                .height(1.dp)
                                .background(Color.White.copy(alpha = 0.12f))
                    )
                }

                if (hasWatchTogetherUtility) {
                    val isLastRow = !hasTheaterUtility && !hasAccountUtility
                    TvRailRow(
                        label = "Watch Together",
                        icon = androidx.compose.material.icons.Icons.Rounded.People,
                        selected = false,
                        expandProgress = expandProgress,
                        isFirst = navItems.isEmpty(),
                        isLast = isLastRow,
                        contentFocusRequester = contentFocusRequester,
                        onClick = { onWatchTogetherClick.invoke() },
                    )
                }

                if (hasTheaterUtility) {
                    val isRoomPicked = !theaterRoomLabel.isNullOrBlank()
                    val isLastRow = !hasAccountUtility
                    TvRailRow(
                        label = theaterRoomLabel ?: "Theater Audio",
                        icon = Icons.Rounded.SpeakerGroup,
                        selected = isRoomPicked,
                        expandProgress = expandProgress,
                        isFirst = navItems.isEmpty(),
                        isLast = isLastRow,
                        contentFocusRequester = contentFocusRequester,
                        accentTint = if (isRoomPicked) Color(0xFF4FC3F7) else null,
                        onClick = { onTheaterAudioClick.invoke() },
                    )
                }

                if (showSignInAction) {
                    TvRailRow(
                        label = "Sign in",
                        icon = Icons.AutoMirrored.Rounded.Login,
                        selected = false,
                        expandProgress = expandProgress,
                        isFirst = totalRows == 1,
                        isLast = true,
                        contentFocusRequester = contentFocusRequester,
                        onClick = onSignInClick,
                    )
                } else if (showUserSwitcher) {
                    TvRailProfileRow(
                        user = user,
                        serverAddress = serverAddress,
                        expandProgress = expandProgress,
                        isFirst = totalRows == 1,
                        isLast = true,
                        contentFocusRequester = contentFocusRequester,
                        onClick = onUserClick,
                    )
                }
            }
        }
    }
}

@Composable
private fun TvRailRow(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    expandProgress: Float,
    isFirst: Boolean,
    isLast: Boolean,
    contentFocusRequester: FocusRequester,
    accentTint: Color? = null,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(12.dp)
    val iconTint =
        when {
            focused -> MaterialTheme.colorScheme.onPrimary
            accentTint != null -> accentTint
            selected -> MaterialTheme.colorScheme.primary
            else -> Color.White.copy(alpha = 0.78f)
        }
    val containerColor =
        when {
            focused -> MaterialTheme.colorScheme.primary
            selected -> MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
            else -> Color.Transparent
        }

    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .height(TV_RAIL_ROW_HEIGHT)
                .focusProperties {
                    if (isFirst) up = FocusRequester.Cancel
                    if (isLast) down = FocusRequester.Cancel
                    left = FocusRequester.Cancel
                    right = contentFocusRequester
                }
                .onFocusChanged { focused = it.isFocused }
                .clip(shape)
                .background(containerColor)
                .border(
                    width = if (focused) TV_FOCUS_RING else 0.dp,
                    color = if (focused) Color.White.copy(alpha = 0.85f) else Color.Transparent,
                    shape = shape,
                )
                .clickable(onClick = onClick)
                .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = iconTint,
            modifier = Modifier.size(22.dp),
        )
        if (expandProgress > 0.05f) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (selected || focused) FontWeight.SemiBold else FontWeight.Normal,
                color = if (focused) MaterialTheme.colorScheme.onPrimary else Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.graphicsLayer { alpha = expandProgress },
            )
        }
    }
}

@Composable
private fun TvRailProfileRow(
    user: User?,
    serverAddress: String?,
    expandProgress: Float,
    isFirst: Boolean,
    isLast: Boolean,
    contentFocusRequester: FocusRequester,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(12.dp)
    val containerColor = if (focused) MaterialTheme.colorScheme.primary else Color.Transparent

    Row(
        modifier =
            Modifier.fillMaxWidth()
                .height(TV_RAIL_ROW_HEIGHT)
                .focusProperties {
                    if (isFirst) up = FocusRequester.Cancel
                    if (isLast) down = FocusRequester.Cancel
                    left = FocusRequester.Cancel
                    right = contentFocusRequester
                }
                .onFocusChanged { focused = it.isFocused }
                .clip(shape)
                .background(containerColor)
                .border(
                    width = if (focused) TV_FOCUS_RING else 0.dp,
                    color = if (focused) Color.White.copy(alpha = 0.85f) else Color.Transparent,
                    shape = shape,
                )
                .clickable(onClick = onClick)
                .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (user != null) {
            val avatarUri = serverAddress?.let { userPrimaryImageUri(it, user.id) }
            if (avatarUri != null) {
                AsyncImage(
                    model = avatarUri,
                    contentDescription = user.name,
                    modifier = Modifier.size(26.dp).clip(CircleShape),
                    contentScale = ContentScale.Crop,
                )
            } else {
                val initial = user.name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
                Box(
                    modifier =
                        Modifier.size(26.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.secondaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        initial,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }
            if (expandProgress > 0.05f) {
                Text(
                    text = user.name,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (focused) MaterialTheme.colorScheme.onPrimary else Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.graphicsLayer { alpha = expandProgress },
                )
            }
        } else {
            Icon(
                imageVector = Icons.Rounded.People,
                contentDescription = "Profile",
                tint = if (focused) MaterialTheme.colorScheme.onPrimary else Color.White,
                modifier = Modifier.size(22.dp),
            )
            if (expandProgress > 0.05f) {
                Text(
                    text = "Sign in",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (focused) MaterialTheme.colorScheme.onPrimary else Color.White,
                    maxLines = 1,
                    modifier = Modifier.graphicsLayer { alpha = expandProgress },
                )
            }
        }
    }
}
