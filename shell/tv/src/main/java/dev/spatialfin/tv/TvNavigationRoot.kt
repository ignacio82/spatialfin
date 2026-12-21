package dev.spatialfin.tv

import dev.jdtech.jellyfin.film.presentation.home.rowId
import dev.jdtech.jellyfin.presentation.components.HiddenHomeRowsCard
import dev.jdtech.jellyfin.presentation.components.HomeRowArrangeSlot
import dev.jdtech.jellyfin.presentation.components.HomeRowArrangeState
import dev.jdtech.jellyfin.settings.domain.HomeRowIds
import dev.jdtech.jellyfin.settings.domain.HomeRowLayout
import dev.jdtech.jellyfin.settings.domain.restorableHiddenRows
import dev.spatialfin.tv.R
import android.widget.Toast
import androidx.activity.compose.BackHandler
import kotlinx.coroutines.launch
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.automirrored.rounded.ManageSearch
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.People
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Refresh
import dev.jdtech.jellyfin.film.domain.detailHeroMetadata
import dev.jdtech.jellyfin.film.domain.initialScrollIndexFor
import dev.jdtech.jellyfin.presentation.film.components.moreFromSeasonTitle
import dev.jdtech.jellyfin.film.domain.languagePreferences
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Border
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.Carousel
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Glow
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.NavigationDrawer
import androidx.tv.material3.NavigationDrawerItem
import androidx.tv.material3.Surface
import androidx.tv.material3.SurfaceDefaults
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import com.skydoves.compose.stability.runtime.TraceRecomposition
import dev.jdtech.jellyfin.core.presentation.components.userPrimaryImageUri
import dev.jdtech.jellyfin.core.presentation.components.FloatingProgressBar
import dev.jdtech.jellyfin.core.presentation.components.MetadataPill
import dev.jdtech.jellyfin.film.presentation.home.HomeState
import dev.jdtech.jellyfin.film.presentation.home.HomeViewModel
import dev.jdtech.jellyfin.models.CollectionType
import dev.jdtech.jellyfin.models.HomeItem
import dev.jdtech.jellyfin.models.SpatialFinAudioBook
import dev.jdtech.jellyfin.models.SpatialFinAudioTrack
import dev.jdtech.jellyfin.models.SpatialFinBoxSet
import dev.jdtech.jellyfin.models.SpatialFinCollection
import dev.jdtech.jellyfin.models.SpatialFinEpisode
import dev.jdtech.jellyfin.models.SpatialFinFolder
import dev.jdtech.jellyfin.models.SpatialFinItem
import dev.jdtech.jellyfin.models.SpatialFinMusicAlbum
import dev.jdtech.jellyfin.models.SpatialFinMusicArtist
import dev.jdtech.jellyfin.models.SpatialFinMovie
import dev.jdtech.jellyfin.models.SpatialFinPlaylist
import dev.jdtech.jellyfin.models.SpatialFinSeason
import dev.jdtech.jellyfin.models.SpatialFinShow
import dev.jdtech.jellyfin.models.isDownloaded
import dev.jdtech.jellyfin.models.toAudioQueueItem
import dev.jdtech.jellyfin.models.versionChipLabel
import dev.jdtech.jellyfin.plugins.model.UniversalSpatialFinItem
import dev.jdtech.jellyfin.player.tv.TvPlayerActivity
import dev.jdtech.jellyfin.presentation.film.components.HomeSkeleton
import dev.jdtech.jellyfin.presentation.film.components.RatingsRow
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.utils.getShowDateString
import dev.jdtech.jellyfin.viewmodels.MainState
import dev.spatialfin.unified.audio.JellyfinAudioDetailScreen
import dev.spatialfin.unified.audio.JellyfinAudioDetailType
import dev.spatialfin.unified.audio.JellyfinAudioLibraryScreen
import dev.spatialfin.unified.audio.JellyfinAudioMiniPlayer
import dev.spatialfin.unified.audio.JellyfinAudioNowPlayingScreen
import androidx.tv.material3.OutlinedButton
import dev.jdtech.jellyfin.onboarding.OnboardingFailureCode
import dev.jdtech.jellyfin.presentation.network.AddShareViewModel
import dev.jdtech.jellyfin.session.RouteRole
import dev.jdtech.jellyfin.session.SessionMode
import dev.jdtech.jellyfin.session.SessionNavigationPolicy
import dev.jdtech.jellyfin.setup.lan.LanSetupController
import dev.jdtech.jellyfin.setup.lan.LanSetupNavigationEvent
import dev.jdtech.jellyfin.setup.onboarding.OnboardingFailureMessages
import dev.jdtech.jellyfin.setup.onboarding.usersCompanionStatusRes
import dev.jdtech.jellyfin.setup.presentation.users.UsersAction
import dev.jdtech.jellyfin.setup.presentation.users.UsersEvent
import dev.jdtech.jellyfin.setup.presentation.users.UsersViewModel
import androidx.lifecycle.compose.LifecycleStartEffect
import dev.jdtech.jellyfin.setup.R as SetupR
import dev.spatialfin.unified.audio.LocalAudioPlaybackDispatcher
import java.util.UUID

@dagger.hilt.EntryPoint
@dagger.hilt.InstallIn(dagger.hilt.components.SingletonComponent::class)
internal interface TvLocalSyncEntryPoint {
    fun localSyncSessionManager(): dev.spatialfin.localsync.service.LocalSyncSessionManager
    fun jellyfinRepository(): dev.jdtech.jellyfin.repository.JellyfinRepository
    fun localMediaRepository(): dev.jdtech.jellyfin.repository.LocalMediaRepository
}

internal enum class TvRoute {
    SourcePicker,
    ConnectServer,
    Servers,
    Login,
    AddShare,
    SetUpFromDevice,
    Home,
    Search,
    Library,
    Plugins,
    PluginBrowse,
    Detail,
    Show,
    Season,
    Person,
    Settings,
    Users,
    /** Music Assistant search + detail (Phase 2). */
    MaSearch,
    MaDetail,
    /** Native Jellyfin albums/artists/playlists/books. */
    AudioDetail,
    /** Network share (SMB/NFS) content browser. */
    NetworkShare,
    /** Full-screen still-image viewer for home-video / photo libraries. */
    Photo,
}

internal fun TvRoute.toRouteRole(): RouteRole =
    when (this) {
        TvRoute.SourcePicker -> RouteRole.SOURCE_PICKER
        TvRoute.ConnectServer,
        TvRoute.SetUpFromDevice,
        TvRoute.AddShare -> RouteRole.SETUP_FLOW
        TvRoute.Servers,
        TvRoute.Users,
        TvRoute.Login -> RouteRole.REAUTH_GATE
        TvRoute.Search,
        TvRoute.Library,
        TvRoute.Person,
        TvRoute.AudioDetail,
        TvRoute.Photo -> RouteRole.SERVER_CONTENT
        TvRoute.Home,
        TvRoute.Detail,
        TvRoute.Show,
        TvRoute.Season,
        TvRoute.Plugins,
        TvRoute.PluginBrowse,
        TvRoute.NetworkShare -> RouteRole.OFFLINE_OR_LOCAL_CONTENT
        TvRoute.MaSearch,
        TvRoute.MaDetail -> RouteRole.MA_CONTENT
        TvRoute.Settings -> RouteRole.SETTINGS
    }

internal fun parseTvRoute(raw: String?): TvRoute =
    when (raw) {
        "Companion" -> TvRoute.SetUpFromDevice
        null -> TvRoute.Home
        else -> runCatching { TvRoute.valueOf(raw) }.getOrNull() ?: TvRoute.Home
    }

internal data class TvNavItem(val route: TvRoute, val label: String, val icon: ImageVector)

private val tvNavItems = listOf(
    TvNavItem(TvRoute.Home, "Home", Icons.Rounded.Home),
    TvNavItem(TvRoute.Search, "Search", Icons.AutoMirrored.Rounded.ManageSearch),
    TvNavItem(TvRoute.MaSearch, "Music", Icons.Rounded.MusicNote),
    TvNavItem(TvRoute.Library, "Libraries", Icons.Rounded.LiveTv),
    TvNavItem(TvRoute.Plugins, "Sources", Icons.Rounded.Apps),
    TvNavItem(TvRoute.Settings, "Settings", Icons.Rounded.Settings),
)

internal fun tvVisibleNavRoutes(
    sessionMode: SessionMode,
    isOfflineMode: Boolean,
    offlineBrowseEntered: Boolean,
): List<TvRoute> =
    when (sessionMode) {
        SessionMode.SERVER_AUTHENTICATED ->
            if (isOfflineMode) {
                listOf(TvRoute.Home, TvRoute.MaSearch, TvRoute.Plugins, TvRoute.Settings)
            } else {
                listOf(TvRoute.Home, TvRoute.Search, TvRoute.MaSearch, TvRoute.Library, TvRoute.Plugins, TvRoute.Settings)
            }
        SessionMode.STANDALONE_SOURCES ->
            listOf(TvRoute.Home, TvRoute.MaSearch, TvRoute.Plugins, TvRoute.Settings)
        SessionMode.SERVER_NEEDS_AUTH ->
            if (offlineBrowseEntered) {
                listOf(TvRoute.Home, TvRoute.Plugins, TvRoute.Settings)
            } else {
                emptyList()
            }
        SessionMode.UNCONFIGURED -> emptyList()
    }

internal data class TvSessionObserverState(
    val routeInitialized: Boolean = false,
    val offlineBrowseEntered: Boolean = false,
    val savedCoordinatorInstanceId: String = "",
    val lastObservedActivationEpoch: Long = -1L,
    val lastObservedSessionMode: SessionMode? = null,
    val lastAuthServerId: String? = null,
    val lastAuthUserId: String? = null,
)

internal data class TvSessionTransitionResult(
    val replaceRootRoute: TvRoute? = null,
    val resetProfileContent: Boolean = false,
    val nextObserverState: TvSessionObserverState,
)

internal fun evaluateTvSessionTransition(
    currentRoute: TvRoute,
    state: MainState,
    targetServerId: String?,
    loginIsPersistedServer: Boolean,
    observer: TvSessionObserverState,
): TvSessionTransitionResult {
    if (state.isLoading) {
        return TvSessionTransitionResult(nextObserverState = observer)
    }
    val mode = state.sessionMode
    val coordinatorChanged =
        observer.savedCoordinatorInstanceId.isNotEmpty() &&
            state.coordinatorInstanceId.isNotEmpty() &&
            observer.savedCoordinatorInstanceId != state.coordinatorInstanceId

    val effectivePrevMode = if (coordinatorChanged) null else observer.lastObservedSessionMode
    val activationEpochChanged =
        !coordinatorChanged &&
            observer.lastObservedActivationEpoch >= 0L &&
            state.activationEpoch != observer.lastObservedActivationEpoch
    val wasAuthenticated = effectivePrevMode == SessionMode.SERVER_AUTHENTICATED

    val currentAuthServerId = state.activeServerId.takeIf { mode == SessionMode.SERVER_AUTHENTICATED }
    val currentAuthUserId = state.currentUser?.id?.toString().takeIf { mode == SessionMode.SERVER_AUTHENTICATED }
    val authenticatedProfileSwitched =
        observer.routeInitialized &&
            !coordinatorChanged &&
            wasAuthenticated &&
            mode == SessionMode.SERVER_AUTHENTICATED &&
            (observer.lastAuthServerId != currentAuthServerId || observer.lastAuthUserId != currentAuthUserId)

    var offlineBrowse =
        when {
            !observer.routeInitialized -> observer.offlineBrowseEntered
            mode != SessionMode.SERVER_NEEDS_AUTH -> false
            else -> observer.offlineBrowseEntered
        }

    val role = currentRoute.toRouteRole()
    val reauthTarget = if (state.hasCurrentServer) TvRoute.Users else TvRoute.Servers
    var replaceRoot: TvRoute? = null

    if (!observer.routeInitialized) {
        replaceRoot =
            when (mode) {
                SessionMode.UNCONFIGURED ->
                    if (SessionNavigationPolicy.shouldRedirectToSetup(mode, role)) TvRoute.SourcePicker else null
                SessionMode.STANDALONE_SOURCES ->
                    if (SessionNavigationPolicy.shouldRedirectFromStandalone(mode, role)) TvRoute.Home else null
                SessionMode.SERVER_NEEDS_AUTH ->
                    if (SessionNavigationPolicy.shouldRedirectToReauthGate(mode, role, offlineBrowse)) reauthTarget else null
                SessionMode.SERVER_AUTHENTICATED ->
                    if (role == RouteRole.SOURCE_PICKER || role == RouteRole.REAUTH_GATE) TvRoute.Home else null
            }
    } else if (authenticatedProfileSwitched) {
        offlineBrowse = false
        replaceRoot = TvRoute.Home
    } else {
        val isPersistedForCurrent =
            when (currentRoute) {
                TvRoute.Users -> true
                TvRoute.Login -> loginIsPersistedServer
                else -> false
            }
        val missingServerPop =
            (currentRoute == TvRoute.Users || currentRoute == TvRoute.Login) &&
                SessionNavigationPolicy.shouldPopMissingServerRoute(
                    role = role,
                    targetServerId = targetServerId,
                    isPersistedServer = isPersistedForCurrent,
                    savedServerIds = state.savedServerIds,
                )

        replaceRoot =
            when {
                SessionNavigationPolicy.shouldResetToSourcePickerOnUnconfiguredTransition(
                    previousMode = effectivePrevMode,
                    currentMode = mode,
                    role = role,
                ) -> TvRoute.SourcePicker

                SessionNavigationPolicy.shouldNavigateHomeOnActivation(
                    mode = mode,
                    role = role,
                    activationEpochChanged = activationEpochChanged,
                    wasAuthenticated = wasAuthenticated,
                ) -> {
                    offlineBrowse = false
                    TvRoute.Home
                }

                SessionNavigationPolicy.shouldRedirectToSetup(mode, role) -> TvRoute.SourcePicker

                missingServerPop -> if (state.hasServers) TvRoute.Servers else TvRoute.SourcePicker

                SessionNavigationPolicy.shouldRedirectToReauthGate(mode, role, offlineBrowse) -> reauthTarget

                mode == SessionMode.SERVER_NEEDS_AUTH &&
                    offlineBrowse &&
                    role == RouteRole.MA_CONTENT &&
                    !SessionNavigationPolicy.isMaOverlayAllowed(mode) -> TvRoute.Home

                SessionNavigationPolicy.shouldRedirectFromStandalone(mode, role) -> TvRoute.Home

                SessionNavigationPolicy.shouldExitSourcePicker(mode, role) -> TvRoute.Home

                else -> null
            }
    }

    return TvSessionTransitionResult(
        replaceRootRoute = replaceRoot,
        resetProfileContent = authenticatedProfileSwitched,
        nextObserverState =
            TvSessionObserverState(
                routeInitialized = true,
                offlineBrowseEntered = offlineBrowse,
                savedCoordinatorInstanceId = state.coordinatorInstanceId,
                lastObservedActivationEpoch = state.activationEpoch,
                lastObservedSessionMode = mode,
                lastAuthServerId = currentAuthServerId,
                lastAuthUserId = currentAuthUserId,
            ),
    )
}

val LocalFocusedBackground = compositionLocalOf<(Any?) -> Unit> { {} }
internal val LocalTvOpenTheaterDialog = compositionLocalOf<() -> Unit> { {} }
internal val LocalTvPlaySpatialItem = compositionLocalOf<(
    item: SpatialFinItem,
    startFromBeginning: Boolean,
    startPositionMs: Long?,
    audioStreamIndex: Int?,
    subtitleStreamIndex: Int?,
    subtitlesDisabled: Boolean,
) -> Unit> { { _, _, _, _, _, _ -> } }

private val AUDIO_COLLECTION_TYPES =
    setOf(CollectionType.Music, CollectionType.Playlists, CollectionType.Books)

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
@TraceRecomposition(tag = "tv-shell", threshold = 3)
fun TvNavigationRoot(
    state: MainState,
    appPreferences: AppPreferences,
    lanSetupController: LanSetupController,
    maSession: dev.jdtech.jellyfin.data.musicassistant.repository.MaSessionRepository,
    maServiceClient: dev.jdtech.jellyfin.data.musicassistant.api.ServiceClient,
    fcastSession: dev.spatialfin.fcast.session.CastSessionManager? = null,
    onLogout: () -> Unit = {},
    initialSearchQuery: String? = null,
    onInitialSearchConsumed: () -> Unit = {},
    maDeepLink: kotlinx.coroutines.flow.StateFlow<dev.jdtech.jellyfin.deeplink.MaDeepLink.Parsed?>? = null,
    onMaDeepLinkHandled: () -> Unit = {},
) {
    val homeViewModel: HomeViewModel = hiltViewModel()
    val homeState by homeViewModel.state.collectAsStateWithLifecycle()
    val homeRowLayout by homeViewModel.rowLayout.collectAsStateWithLifecycle()
    val searchViewModel: dev.spatialfin.tv.TvSearchViewModel = hiltViewModel()
    val addShareViewModel: AddShareViewModel = hiltViewModel()

    var navStack by rememberSaveable(stateSaver = TvNavBackstackSaver) {
        mutableStateOf<List<TvNavEntry>>(listOf(TvNavEntry.Home))
    }
    val topEntry = navStack.lastOrNull() ?: TvNavEntry.Home
    val currentRoute = topEntry.route
    LaunchedEffect(topEntry) {
        val routeName = topEntry::class.simpleName ?: "UnknownTvRoute"
        timber.log.Timber.tag("Nav").i("TV -> %s (depth=%d)", routeName, navStack.size)
        dev.jdtech.jellyfin.core.diagnostics.CrashContextSnapshot.recordRoute(routeName)
    }

    var routeInitialized by rememberSaveable { mutableStateOf(false) }
    var offlineBrowseEntered by rememberSaveable { mutableStateOf(false) }
    var savedCoordinatorInstanceId by rememberSaveable { mutableStateOf("") }
    var lastObservedActivationEpoch by rememberSaveable { mutableStateOf(-1L) }
    var lastObservedSessionModeName by rememberSaveable { mutableStateOf<String?>(null) }
    var lastAuthServerId by rememberSaveable { mutableStateOf<String?>(null) }
    var lastAuthUserId by rememberSaveable { mutableStateOf<String?>(null) }

    var setUpFromDeviceVisitId by rememberSaveable { mutableStateOf(0) }
    var connectServerVisitId by rememberSaveable { mutableStateOf(0) }

    fun pushEntry(entry: TvNavEntry) {
        navStack = pushTvEntry(navStack, entry)
    }

    fun replaceRootEntry(entry: TvNavEntry) {
        navStack = replaceTvRoot(entry)
    }

    fun replaceTopEntry(entry: TvNavEntry) {
        navStack = replaceTvTop(navStack, entry)
    }

    fun replaceRoot(route: TvRoute) {
        replaceRootEntry(tvNavEntryForRootRoute(route))
    }

    fun navigate(route: TvRoute) {
        pushEntry(tvNavEntryForRootRoute(route))
    }

    fun openConnectServer() {
        connectServerVisitId += 1
        pushEntry(TvNavEntry.ConnectServer(visitId = connectServerVisitId))
    }

    fun openSetUpFromDevice(clearCompletedDrain: Boolean = true) {
        setUpFromDeviceVisitId += 1
        pushEntry(
            TvNavEntry.SetUpFromDevice(
                clearCompletedDrain = clearCompletedDrain,
                visitId = setUpFromDeviceVisitId,
            )
        )
    }

    fun openUsersFor(serverId: String, serverName: String, serverAddress: String) {
        pushEntry(
            TvNavEntry.Users(
                serverId = serverId,
                serverName = serverName,
                serverAddress = serverAddress,
            )
        )
    }

    fun openLoginFor(
        serverId: String,
        serverName: String,
        serverAddress: String,
        username: String?,
        lanSetupSessionId: String? = null,
        failureCode: OnboardingFailureCode? = null,
        isPersistedServer: Boolean = true,
        replaceExistingLogin: Boolean = false,
    ) {
        val entry =
            TvNavEntry.Login(
                serverId = serverId,
                serverName = serverName,
                serverAddress = serverAddress,
                prefilledUsername = username,
                lanSetupSessionId = lanSetupSessionId,
                initialFailureCodeWire = failureCode?.wireCode,
                isPersistedServer = isPersistedServer,
            )
        val trimmed =
            if (replaceExistingLogin) navStack.dropLastWhile { it is TvNavEntry.Login }
            else navStack
        navStack = pushTvEntry(trimmed, entry)
    }

    fun popBack() {
        navStack = popTvEntry(navStack)
    }

    var selectedLibrary by remember { mutableStateOf<SpatialFinCollection?>(null) }
    var focusedBackgroundUrl by remember { mutableStateOf<Any?>(null) }
    var showWatchTogetherDialog by rememberSaveable { mutableStateOf(false) }

    // Make the MA session track local SendSpin playback → one unified player.
    dev.spatialfin.unified.music.MaLocalPlaybackBridge(maSession)

    // Shared MA play dispatcher — drives home-row taps (music/audiobooks/
    // podcasts play on tap, not "open detail") and the player picker sheet.
    val tvAppContext = LocalContext.current
    val maDispatcher = remember(tvAppContext, maSession, maServiceClient) {
        dev.spatialfin.unified.MaPlayDispatcher(
            context = tvAppContext,
            session = maSession,
            serviceClient = maServiceClient,
        )
    }
    val jellyfinAudioDispatcher = LocalAudioPlaybackDispatcher.current

    val isServerAuthenticated = state.sessionMode == SessionMode.SERVER_AUTHENTICATED
    val maOverlayAllowed = SessionNavigationPolicy.isMaOverlayAllowed(state.sessionMode)

    LaunchedEffect(state.isLoading) {
        if (!state.isLoading) {
            homeViewModel.loadData()
        }
    }

    LaunchedEffect(
        state.isLoading,
        state.sessionMode,
        state.activationEpoch,
        state.coordinatorInstanceId,
        state.savedServerIds,
        state.hasServers,
        state.hasCurrentServer,
        state.activeServerId,
        state.currentUser?.id,
        offlineBrowseEntered,
        currentRoute,
    ) {
        if (state.isLoading) return@LaunchedEffect
        val observer = TvSessionObserverState(
            routeInitialized = routeInitialized,
            offlineBrowseEntered = offlineBrowseEntered,
            savedCoordinatorInstanceId = savedCoordinatorInstanceId,
            lastObservedActivationEpoch = lastObservedActivationEpoch,
            lastObservedSessionMode = lastObservedSessionModeName?.let {
                runCatching { SessionMode.valueOf(it) }.getOrNull()
            },
            lastAuthServerId = lastAuthServerId,
            lastAuthUserId = lastAuthUserId,
        )
        val activeTargetServerId =
            when (topEntry) {
                is TvNavEntry.Users -> topEntry.serverId.takeIf { it.isNotBlank() }
                is TvNavEntry.Login -> topEntry.serverId.takeIf { it.isNotBlank() }
                else -> null
            } ?: state.activeServerId
        val activeLoginPersisted = (topEntry as? TvNavEntry.Login)?.isPersistedServer ?: true
        val result = evaluateTvSessionTransition(
            currentRoute = currentRoute,
            state = state,
            targetServerId = activeTargetServerId,
            loginIsPersistedServer = activeLoginPersisted,
            observer = observer,
        )
        routeInitialized = result.nextObserverState.routeInitialized
        offlineBrowseEntered = result.nextObserverState.offlineBrowseEntered
        savedCoordinatorInstanceId = result.nextObserverState.savedCoordinatorInstanceId
        lastObservedActivationEpoch = result.nextObserverState.lastObservedActivationEpoch
        lastObservedSessionModeName = result.nextObserverState.lastObservedSessionMode?.name
        lastAuthServerId = result.nextObserverState.lastAuthServerId
        lastAuthUserId = result.nextObserverState.lastAuthUserId

        if (result.resetProfileContent) {
            selectedLibrary = null
            searchViewModel.setQuery("")
        }
        result.replaceRootRoute?.let { rootTarget ->
            val rootEntry =
                when (rootTarget) {
                    TvRoute.Users ->
                        TvNavEntry.Users(
                            serverId = state.activeServerId.orEmpty(),
                            serverName = state.activeServerName.orEmpty(),
                            serverAddress = state.currentServerAddress.orEmpty(),
                        )
                    else -> tvNavEntryForRootRoute(rootTarget)
                }
            replaceRootEntry(rootEntry)
        }
    }

    LaunchedEffect(lanSetupController) {
        lanSetupController.navigationEvents.collect { event ->
            if (!lanSetupController.consumeNavigationEventIfCurrent(event)) return@collect
            when (event) {
                is LanSetupNavigationEvent.NavigateToLogin -> {
                    openLoginFor(
                        serverId = event.serverId,
                        serverName = event.serverName,
                        serverAddress = event.serverAddress,
                        username = event.prefilledUsername,
                        lanSetupSessionId = event.lanSetupSessionId,
                        failureCode = event.initialFailureCode,
                        isPersistedServer = (event.lanSetupSessionId == null),
                        replaceExistingLogin = true,
                    )
                }
                is LanSetupNavigationEvent.NavigateToSetUpFromDevice -> {
                    openSetUpFromDevice(clearCompletedDrain = false)
                }
                is LanSetupNavigationEvent.ReturnToAddServer -> {
                    val idx = navStack.indexOfLast { it is TvNavEntry.ConnectServer }
                    if (idx >= 0) {
                        navStack = navStack.take(idx + 1)
                    } else {
                        navStack = navStack.dropLastWhile { it is TvNavEntry.Login }
                        openConnectServer()
                    }
                }
            }
        }
    }

    LaunchedEffect(initialSearchQuery, state.isLoading, state.sessionMode) {
        val query = initialSearchQuery?.trim().orEmpty()
        if (query.isNotEmpty() && !state.isLoading) {
            if (SessionNavigationPolicy.isSearchAllowed(state.sessionMode)) {
                searchViewModel.setQuery(query)
                searchViewModel.search()
                navigate(TvRoute.Search)
            }
            onInitialSearchConsumed()
        }
    }

    // MA detail nav state — hoisted above openItem so a home-row tap on a
    // podcast/audiobook can route into the detail screen.
    var maDetailSeed by remember {
        mutableStateOf<dev.jdtech.jellyfin.data.musicassistant.data.model.server.ServerMediaItem?>(null)
    }
    var maDetailKind by remember {
        mutableStateOf<dev.spatialfin.unified.music.MaDetailViewModel.DetailKind?>(null)
    }
    fun openMaBrowse(target: dev.spatialfin.unified.music.MaBrowseTarget) {
        maDetailSeed = target.item
        maDetailKind = target.detailKind
        pushEntry(TvNavEntry.MaDetail)
    }

    fun openJellyfinAudioDetail(
        itemId: UUID,
        title: String,
        detailType: JellyfinAudioDetailType,
        parentId: UUID? = null,
    ) {
        pushEntry(
            TvNavEntry.AudioDetail(
                itemId = itemId.toString(),
                title = title,
                detailType = detailType.name,
                parentId = parentId?.toString(),
            )
        )
    }

    fun openPluginBrowse(pluginId: String, rowId: String?) {
        pushEntry(TvNavEntry.PluginBrowse(pluginId = pluginId, rowId = rowId))
    }

    fun openItem(item: SpatialFinItem) {
        when (item) {
            is UniversalSpatialFinItem -> {
                tvAppContext.startActivity(
                    TvPlayerActivity.createIntentForUniversalMedia(
                        context = tvAppContext,
                        pluginId = item.universalMediaItem.pluginId,
                        itemId = item.universalMediaItem.id,
                        videoUrl = item.universalMediaItem.videoUrl,
                        title = item.name,
                    )
                )
            }
            is dev.jdtech.jellyfin.models.NetworkVideoItem -> {
                tvAppContext.startActivity(
                    TvPlayerActivity.createIntentForNetworkMedia(
                        context = tvAppContext,
                        networkVideoId = item.networkVideoId,
                    )
                )
            }
            is dev.jdtech.jellyfin.models.SpatialFinPhoto -> {
                pushEntry(
                    TvNavEntry.Photo(
                        photoId = item.id.toString(),
                        parentId = item.parentId?.toString(),
                    )
                )
            }
            is SpatialFinShow -> pushEntry(TvNavEntry.Show(showId = item.id.toString()))
            is SpatialFinSeason ->
                pushEntry(
                    TvNavEntry.Show(
                        showId = item.seriesId.toString(),
                        initialSeasonId = item.id.toString(),
                    )
                )
            is SpatialFinCollection -> Unit
            is SpatialFinMusicAlbum ->
                openJellyfinAudioDetail(item.id, item.name, JellyfinAudioDetailType.Album)
            is SpatialFinMusicArtist ->
                openJellyfinAudioDetail(item.id, item.name, JellyfinAudioDetailType.Artist)
            is SpatialFinPlaylist ->
                openJellyfinAudioDetail(item.id, item.name, JellyfinAudioDetailType.Playlist)
            is SpatialFinAudioBook ->
                openJellyfinAudioDetail(item.id, item.name, JellyfinAudioDetailType.Book)
            is SpatialFinAudioTrack ->
                jellyfinAudioDispatcher?.playQueue(listOf(item.toAudioQueueItem()))
            else -> {
                val maUri = item.originalTitle
                if (!maUri.isNullOrBlank() && maUri.contains("://")) {
                    val target = dev.spatialfin.unified.music.maDetailTargetForUri(maUri, item.name)
                    if (target != null) {
                        openMaBrowse(target)
                        return
                    }
                    maDispatcher.playUri(maUri, title = item.name, artworkUrl = item.images.primary?.toString())
                } else {
                    pushEntry(TvNavEntry.Detail(itemId = item.id.toString()))
                }
            }
        }
    }

    var showNowPlaying by remember { mutableStateOf(false) }
    var showJellyfinAudioNowPlaying by remember { mutableStateOf(false) }
    var showPickerSheet by remember { mutableStateOf(false) }
    var showParty by remember { mutableStateOf(false) }
    var showTheaterAudioDialog by remember { mutableStateOf(false) }
    val activeFcastSession = fcastSession ?: dev.spatialfin.fcast.session.LocalFCastSession.current
    val pickedCastTarget = activeFcastSession?.pickedTarget?.collectAsStateWithLifecycle()?.value
    val activeTheaterRoomLabel = pickedCastTarget
        ?.takeIf { it.protocol == dev.jdtech.jellyfin.cast.CastProtocol.SendspinAvr }
        ?.name
    val tvContext = LocalContext.current
    val tvLaunchScope = androidx.compose.runtime.rememberCoroutineScope()
    val launchTvSpatialItem: (
        SpatialFinItem,
        Boolean,
        Long?,
        Int?,
        Int?,
        Boolean,
    ) -> Unit = { playItem, startFromBeginning, startPositionMs, audioStreamIndex, subtitleStreamIndex, subtitlesDisabled ->
        val effectiveStartMs = if (startFromBeginning) {
            0L
        } else {
            startPositionMs ?: (playItem.playbackPositionTicks / 10_000L).takeIf { it > 0L }
        }
        val localIntentBuilder = {
            TvPlayerActivity.createIntentForSpatialItem(
                context = tvContext,
                item = playItem,
                startFromBeginning = startFromBeginning,
                startPositionMs = startPositionMs,
                audioStreamIndex = audioStreamIndex,
                subtitleStreamIndex = subtitleStreamIndex,
                subtitlesDisabled = subtitlesDisabled,
            )
        }
        if (activeFcastSession != null) {
            dev.spatialfin.fcast.session.launchPlayback(
                context = tvContext,
                sessionManager = activeFcastSession,
                scope = tvLaunchScope,
                item = playItem,
                startPositionMs = effectiveStartMs,
                audioStreamIndex = audioStreamIndex,
                formFactor = "tv",
                splitAvIntentBuilder = {
                    TvPlayerActivity.createIntentForSpatialItem(
                        context = tvContext,
                        item = playItem,
                        startFromBeginning = startFromBeginning,
                        startPositionMs = effectiveStartMs,
                        audioStreamIndex = audioStreamIndex,
                        subtitleStreamIndex = subtitleStreamIndex,
                        subtitlesDisabled = subtitlesDisabled,
                        splitAvVideoRole = true,
                        holdAtStart = true,
                    )
                },
                splitAvIntentBuilderForPlan = { plan ->
                    TvPlayerActivity.createIntentForSpatialItem(
                        context = tvContext,
                        item = playItem,
                        startFromBeginning = startFromBeginning,
                        startPositionMs = plan.startPositionMs ?: effectiveStartMs,
                        mediaSourceIndex = plan.mediaSourceIndex,
                        audioStreamIndex = plan.audioStreamIndex ?: audioStreamIndex,
                        subtitleStreamIndex = subtitleStreamIndex,
                        subtitlesDisabled = subtitlesDisabled,
                        splitAvVideoRole = true,
                        holdAtStart = plan.holdAtStart,
                    )
                },
                intentBuilder = localIntentBuilder,
            )
        } else {
            localIntentBuilder()?.let(tvContext::startActivity)
        }
    }

    LaunchedEffect(maOverlayAllowed) {
        if (!maOverlayAllowed) {
            showNowPlaying = false
            showParty = false
            showPickerSheet = false
            maDetailSeed = null
            maDetailKind = null
        }
    }
    LaunchedEffect(isServerAuthenticated) {
        if (!isServerAuthenticated) {
            showJellyfinAudioNowPlaying = false
        }
    }

    CompositionLocalProvider(
        LocalFocusedBackground provides { focusedBackgroundUrl = it },
        LocalTvOpenTheaterDialog provides { showTheaterAudioDialog = true },
        LocalTvPlaySpatialItem provides launchTvSpatialItem,
        dev.spatialfin.unified.LocalMaPlayDispatcher provides maDispatcher,
    ) {
        Box(modifier = Modifier.fillMaxSize().background(TV_CANVAS_DARK)) {
            if (!tvIsHeroRoute(topEntry)) {
                TvAmbientBackground(backgroundModel = focusedBackgroundUrl)
            }
            val allowedTopRoutes = tvVisibleNavRoutes(
                sessionMode = state.sessionMode,
                isOfflineMode = state.isOfflineMode,
                offlineBrowseEntered = offlineBrowseEntered,
            )
            val showLeftRail =
                !state.isLoading &&
                    routeInitialized &&
                    tvShouldShowNavigationRail(topEntry, allowedTopRoutes)
            var showUserSwitcher by remember { mutableStateOf(false) }
            var isFocusInRail by remember { mutableStateOf(false) }
            var homeArrangingRowId by rememberSaveable { mutableStateOf<String?>(null) }
            var isLibraryGridScrolled by remember { mutableStateOf(false) }
            var scrollLibraryGridToTopAction by remember { mutableStateOf<(() -> Unit)?>(null) }
            val railFocusRequester = remember { FocusRequester() }
            val contentFocusRequester = remember { FocusRequester() }
            val homeInitialFocusRequester = remember { FocusRequester() }

            LaunchedEffect(showLeftRail) {
                if (!showLeftRail) isFocusInRail = false
            }
            LaunchedEffect(topEntry) {
                if (topEntry !is TvNavEntry.Library || topEntry.libraryId == null) {
                    isLibraryGridScrolled = false
                    scrollLibraryGridToTopAction = null
                }
                if (topEntry !is TvNavEntry.Home) {
                    homeArrangingRowId = null
                }
            }

            val remoteController =
                dev.jdtech.jellyfin.presentation.shell.LocalRemoteControlHostController.current
            val isRemoteSheetOpen by
                (remoteController?.isSheetOpen?.collectAsStateWithLifecycle()
                    ?: remember { mutableStateOf(false) })

            val hasActiveModal =
                isRemoteSheetOpen ||
                    showTheaterAudioDialog ||
                    showUserSwitcher ||
                    showNowPlaying ||
                    showJellyfinAudioNowPlaying ||
                    showParty ||
                    showPickerSheet

            val backAction =
                decideTvBackAction(
                    hasActiveModal = hasActiveModal,
                    isArrangingHomeRow = topEntry is TvNavEntry.Home && homeArrangingRowId != null,
                    isLibraryGridScrolled =
                        topEntry is TvNavEntry.Library &&
                            topEntry.libraryId != null &&
                            isLibraryGridScrolled,
                    navStackSize = navStack.size,
                    isRailVisible = showLeftRail,
                    isFocusInRail = isFocusInRail,
                    currentRoute = currentRoute,
                )

            BackHandler(enabled = backAction != TvBackAction.ALLOW_SYSTEM_EXIT) {
                when (backAction) {
                    TvBackAction.DISMISS_MODAL -> {
                        when {
                            isRemoteSheetOpen -> remoteController?.closeSheet()
                            showPickerSheet -> showPickerSheet = false
                            showParty -> showParty = false
                            showJellyfinAudioNowPlaying -> showJellyfinAudioNowPlaying = false
                            showNowPlaying -> showNowPlaying = false
                            showTheaterAudioDialog -> showTheaterAudioDialog = false
                            showUserSwitcher -> showUserSwitcher = false
                        }
                    }
                    TvBackAction.EXIT_ROW_ARRANGE -> homeArrangingRowId = null
                    TvBackAction.SCROLL_LIBRARY_GRID_TO_TOP -> scrollLibraryGridToTopAction?.invoke()
                    TvBackAction.POP_SECONDARY_ENTRY -> popBack()
                    TvBackAction.FOCUS_LEFT_RAIL -> {
                        requestFocusLogged(railFocusRequester, "TvNavigationRail", currentRoute.name)
                    }
                    TvBackAction.SWITCH_TO_HOME_FROM_RAIL -> {
                        replaceRoot(TvRoute.Home)
                        requestFocusLogged(contentFocusRequester, "ContentPane(Home)", TvRoute.Home.name)
                    }
                    TvBackAction.ALLOW_SYSTEM_EXIT -> Unit
                }
            }

            val onSignInFromOffline: () -> Unit = {
                offlineBrowseEntered = false
                if (state.hasCurrentServer) {
                    replaceRootEntry(
                        TvNavEntry.Users(
                            serverId = state.activeServerId.orEmpty(),
                            serverName = state.activeServerName.orEmpty(),
                            serverAddress = state.currentServerAddress.orEmpty(),
                        )
                    )
                } else {
                    replaceRoot(if (state.hasServers) TvRoute.Servers else TvRoute.ConnectServer)
                }
            }

            val contentStartInset = if (showLeftRail) TV_RAIL_COLLAPSED_WIDTH else 0.dp
            val contentHorizontalPadding =
                if (tvIsHeroRoute(topEntry)) 0.dp else 32.dp

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(start = contentStartInset),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = contentHorizontalPadding)
                        .focusRequester(contentFocusRequester)
                        .focusGroup()
                        .focusRestorer(),
                ) {
                    if (state.isLoading || !routeInitialized) {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text("Loading SpatialFin…", style = MaterialTheme.typography.titleLarge)
                        }
                    } else when (topEntry) {
                        is TvNavEntry.SourcePicker -> TvSourcePickerScreen(
                            onConnectToServer = {
                                if (state.hasServers) navigate(TvRoute.Servers) else openConnectServer()
                            },
                            onSetUpFromDevice = { openSetUpFromDevice(clearCompletedDrain = true) },
                            onAddNetworkShare = {
                                addShareViewModel.resetTransientState()
                                pushEntry(TvNavEntry.AddShare)
                            },
                            onJoinWatchTogether = { showWatchTogetherDialog = true },
                        )
                        is TvNavEntry.ConnectServer -> TvConnectServerScreen(
                            entryId = "tv-connect:${topEntry.visitId}",
                            onSuccess = { sId, sName, sAddr ->
                                openUsersFor(sId, sName, sAddr)
                            },
                            onBack = { popBack() },
                        )
                        is TvNavEntry.Servers -> TvServersScreen(
                            onNavigateToUsers = { sId, sName, sAddr ->
                                openUsersFor(sId, sName, sAddr)
                            },
                            onAddServerClick = { openConnectServer() },
                            onSetUpFromDeviceClick = { openSetUpFromDevice(clearCompletedDrain = true) },
                            onBack = if (navStack.size > 1) { { popBack() } } else null,
                        )
                        is TvNavEntry.Login -> {
                            val loginServerId = topEntry.serverId.ifBlank { state.activeServerId.orEmpty() }
                            val loginServerName = topEntry.serverName.ifBlank { state.activeServerName.orEmpty() }
                            val loginServerAddress = topEntry.serverAddress.ifBlank { state.currentServerAddress.orEmpty() }
                            val isBrokerFallback =
                                topEntry.initialFailureCodeWire != null && topEntry.lanSetupSessionId == null
                            TvLoginScreen(
                                serverId = loginServerId,
                                serverName = loginServerName,
                                serverAddress = loginServerAddress,
                                prefilledUsername = topEntry.prefilledUsername,
                                lanSetupSessionId = topEntry.lanSetupSessionId,
                                initialFailureCode = topEntry.initialFailureCodeWire?.let(OnboardingFailureCode::fromWireCode),
                                onChangeServerClick = { pushEntry(TvNavEntry.Servers) },
                                onBack = {
                                    if (isBrokerFallback) {
                                        lanSetupController.clearCompletedDrainOnFallbackBack()
                                    }
                                    popBack()
                                },
                                onBrowseOfflineMedia = if (state.sessionMode == SessionMode.SERVER_NEEDS_AUTH) {
                                    {
                                        offlineBrowseEntered = true
                                        replaceRoot(TvRoute.Home)
                                    }
                                } else {
                                    null
                                },
                            )
                        }
                        is TvNavEntry.AddShare -> TvAddShareScreen(
                            viewModel = addShareViewModel,
                            showSkipSetup = state.sessionMode == SessionMode.UNCONFIGURED,
                            onBack = { popBack() },
                        )
                        is TvNavEntry.SetUpFromDevice -> TvSetUpFromDeviceScreen(
                            entryId = "tv-setup:${topEntry.visitId}",
                            clearCompletedDrain = topEntry.clearCompletedDrain,
                            onBack = { popBack() },
                            onBrokerFallbackToLogin = { sId, sName, sAddr, user, code ->
                                openLoginFor(
                                    serverId = sId,
                                    serverName = sName,
                                    serverAddress = sAddr,
                                    username = user,
                                    lanSetupSessionId = null,
                                    failureCode = code,
                                    isPersistedServer = true,
                                    replaceExistingLogin = true,
                                )
                            },
                        )
                        is TvNavEntry.Home -> TvHomeScreen(
                            homeState = homeState,
                            state = state,
                            offlineBrowseEntered = offlineBrowseEntered,
                            onOpenLibrary = { lib ->
                                selectedLibrary = lib
                                pushEntry(
                                    TvNavEntry.Library(
                                        libraryId = lib.id.toString(),
                                        libraryName = lib.name,
                                        libraryType = lib.type.type,
                                    )
                                )
                            },
                            onOpenItem = ::openItem,
                            onPlayItem = { item ->
                                val launched =
                                    if (item is SpatialFinMovie || item is SpatialFinEpisode) {
                                        TvPlayerActivity.createIntentForSpatialItem(tvContext, item)?.let { intent ->
                                            tvContext.startActivity(intent)
                                            true
                                        } ?: false
                                    } else {
                                        false
                                    }
                                if (!launched) openItem(item)
                            },
                            onOpenPluginBrowse = ::openPluginBrowse,
                            onOpenSetUpFromDevice = { openSetUpFromDevice(clearCompletedDrain = true) },
                            onConnectToServer = {
                                if (state.hasServers) pushEntry(TvNavEntry.Servers) else openConnectServer()
                            },
                            onAddNetworkShare = {
                                addShareViewModel.resetTransientState()
                                pushEntry(TvNavEntry.AddShare)
                            },
                            onSignInClick = onSignInFromOffline,
                            onOpenSearch = { pushEntry(TvNavEntry.Search) },
                            onRefresh = { homeViewModel.onAction(dev.jdtech.jellyfin.film.presentation.home.HomeAction.OnRetryClick) },
                            onOpenNetworkShare = { shareId -> pushEntry(TvNavEntry.NetworkShare(shareId = shareId)) },
                            rowLayout = homeRowLayout,
                            onMoveRow = homeViewModel::moveRow,
                            onSetRowVisible = homeViewModel::setRowVisible,
                            arrangingRowId = homeArrangingRowId,
                            onArrangingRowIdChange = { homeArrangingRowId = it },
                            initialFocusRequester = homeInitialFocusRequester,
                        )
                        is TvNavEntry.Search -> TvSearchScreen(::openItem)
                        is TvNavEntry.Library -> {
                            val library =
                                topEntry.libraryId?.let { id ->
                                    homeState.libraries.firstOrNull { it.id.toString() == id }
                                } ?: selectedLibrary
                            if (library != null && library.type in AUDIO_COLLECTION_TYPES) {
                                JellyfinAudioLibraryScreen(
                                    libraryId = library.id,
                                    libraryName = library.name,
                                    libraryType = library.type,
                                    onBack = { popBack() },
                                    onDetailClick = { id, title, detailType ->
                                        openJellyfinAudioDetail(
                                            itemId = id,
                                            title = title,
                                            detailType = detailType,
                                            parentId = library.id,
                                        )
                                    },
                                    modifier = Modifier.fillMaxSize(),
                                )
                            } else {
                                TvLibraryScreen(
                                    library = library,
                                    availableLibraries = homeState.libraries,
                                    onBackToHome = { popBack() },
                                    onSelectLibrary = { lib ->
                                        selectedLibrary = lib
                                        val targetEntry =
                                            TvNavEntry.Library(
                                                libraryId = lib.id.toString(),
                                                libraryName = lib.name,
                                                libraryType = lib.type.type,
                                            )
                                        if (topEntry.libraryId == null) {
                                            pushEntry(targetEntry)
                                        } else {
                                            replaceTopEntry(targetEntry)
                                        }
                                    },
                                    onOpenItem = ::openItem,
                                    onScrolledStateChanged = { scrolled ->
                                        isLibraryGridScrolled = scrolled
                                    },
                                    onRegisterScrollToTop = { action ->
                                        scrollLibraryGridToTopAction = action
                                    },
                                )
                            }
                        }
                        is TvNavEntry.Plugins -> TvSourcesScreen(
                            sections = homeState.universalPluginSections,
                            onBackToHome = { replaceRoot(TvRoute.Home) },
                            onOpenItem = ::openItem,
                            onOpenPluginBrowse = ::openPluginBrowse,
                        )
                        is TvNavEntry.PluginBrowse -> {
                            dev.jdtech.jellyfin.plugins.ui.PluginBrowseScreen(
                                pluginId = topEntry.pluginId,
                                rowId = topEntry.rowId,
                                onBack = { popBack() },
                                onItemClick = ::openItem,
                            )
                        }
                        is TvNavEntry.Detail ->
                            TvItemDetailScreen(
                                itemId = runCatching { UUID.fromString(topEntry.itemId) }.getOrNull(),
                                onBack = { popBack() },
                                onOpenItem = ::openItem,
                                onOpenPerson = { personId -> pushEntry(TvNavEntry.Person(personId = personId.toString())) },
                                onOpenShow = { showId -> pushEntry(TvNavEntry.Show(showId = showId.toString())) },
                            )
                        is TvNavEntry.Show ->
                            TvShowScreen(
                                showId = runCatching { UUID.fromString(topEntry.showId) }.getOrNull(),
                                initialSeasonId = topEntry.initialSeasonId?.let { runCatching { UUID.fromString(it) }.getOrNull() },
                                onBack = { popBack() },
                                onOpenEpisode = { epId -> pushEntry(TvNavEntry.Detail(itemId = epId.toString())) },
                                onOpenPerson = { personId -> pushEntry(TvNavEntry.Person(personId = personId.toString())) },
                                onOpenItem = ::openItem,
                            )
                        is TvNavEntry.SeasonRedirect ->
                            TvSeasonRedirectScreen(
                                seasonId = runCatching { UUID.fromString(topEntry.seasonId) }.getOrNull(),
                                onResolvedShow = { showId, initialSeasonId ->
                                    replaceTopEntry(
                                        TvNavEntry.Show(
                                            showId = showId.toString(),
                                            initialSeasonId = initialSeasonId.toString(),
                                        )
                                    )
                                },
                                onBack = { popBack() },
                            )
                        is TvNavEntry.Person ->
                            runCatching { UUID.fromString(topEntry.personId) }.getOrNull()?.let { pid ->
                                dev.jdtech.jellyfin.presentation.film.PersonScreen(
                                    pid,
                                    { popBack() },
                                    { replaceRoot(TvRoute.Home) },
                                    ::openItem,
                                )
                            } ?: popBack()
                        is TvNavEntry.Settings -> TvSettingsScreen(
                            appPreferences = appPreferences,
                            homeRowPreferences = homeViewModel.homeRowPreferences,
                            isServerAuthenticated = isServerAuthenticated,
                            canRemoteControlOtherUsers = state.canRemoteControlOtherUsers,
                            hasServers = state.hasServers,
                            onOpenSetUpFromDevice = { openSetUpFromDevice(clearCompletedDrain = true) },
                            onOpenAddShare = {
                                addShareViewModel.resetTransientState()
                                pushEntry(TvNavEntry.AddShare)
                            },
                            onConnectOrSwitchServer = {
                                if (state.hasServers) pushEntry(TvNavEntry.Servers) else openConnectServer()
                            },
                            onOpenUsers = {
                                openUsersFor(
                                    serverId = state.activeServerId.orEmpty(),
                                    serverName = state.activeServerName.orEmpty(),
                                    serverAddress = state.currentServerAddress.orEmpty(),
                                )
                            },
                            onLogout = onLogout,
                        )
                        is TvNavEntry.Users -> {
                            val uServerId = topEntry.serverId.ifBlank { state.activeServerId.orEmpty() }
                            val uServerName = topEntry.serverName.ifBlank { state.activeServerName.orEmpty() }
                            val uServerAddress = topEntry.serverAddress.ifBlank { state.currentServerAddress.orEmpty() }
                            TvUsersScreen(
                                serverId = uServerId,
                                serverName = uServerName,
                                serverAddress = uServerAddress,
                                isServerAuthenticated = isServerAuthenticated,
                                onBack = if (navStack.size > 1) { { popBack() } } else null,
                                onChangeServer = { pushEntry(TvNavEntry.Servers) },
                                onNeedsLogin = { username, failureCode ->
                                    openLoginFor(
                                        serverId = uServerId,
                                        serverName = uServerName,
                                        serverAddress = uServerAddress,
                                        username = username,
                                        failureCode = failureCode,
                                        isPersistedServer = true,
                                    )
                                },
                                onBrowseOfflineMedia = if (state.sessionMode == SessionMode.SERVER_NEEDS_AUTH) {
                                    {
                                        offlineBrowseEntered = true
                                        replaceRoot(TvRoute.Home)
                                    }
                                } else {
                                    null
                                },
                                onLogout = onLogout.takeIf { isServerAuthenticated },
                            )
                        }
                        is TvNavEntry.MaSearch -> dev.spatialfin.unified.music.MaSearchScreen(
                            onBack = { popBack() },
                            onOpenItem = ::openMaBrowse,
                        )
                        is TvNavEntry.MaDetail -> {
                            val seed = maDetailSeed
                            val kind = maDetailKind
                            if (seed == null || kind == null) {
                                popBack()
                            } else {
                                dev.spatialfin.unified.music.MaDetailScreen(
                                    seed = seed,
                                    kind = kind,
                                    onBack = { popBack() },
                                    onOpenItem = ::openMaBrowse,
                                )
                            }
                        }
                        is TvNavEntry.AudioDetail -> {
                            val itemId = runCatching { UUID.fromString(topEntry.itemId) }.getOrNull()
                            val detailType =
                                runCatching { JellyfinAudioDetailType.valueOf(topEntry.detailType) }.getOrNull()
                            if (itemId == null || detailType == null) {
                                popBack()
                            } else {
                                JellyfinAudioDetailScreen(
                                    itemId = itemId,
                                    title = topEntry.title,
                                    detailType = detailType,
                                    parentId = topEntry.parentId?.let { runCatching { UUID.fromString(it) }.getOrNull() },
                                    onBack = { popBack() },
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                        }
                        is TvNavEntry.NetworkShare ->
                            TvNetworkShareScreen(
                                shareId = topEntry.shareId,
                                onBack = { popBack() },
                                onOpenItem = ::openItem,
                            )
                        is TvNavEntry.Photo ->
                            runCatching { UUID.fromString(topEntry.photoId) }.getOrNull()?.let { photoId ->
                                dev.jdtech.jellyfin.presentation.film.PhotoViewerScreen(
                                    photoId = photoId,
                                    parentId = topEntry.parentId?.let { runCatching { UUID.fromString(it) }.getOrNull() },
                                    onBack = { popBack() },
                                )
                            } ?: popBack()
                    }
                }

                if (isServerAuthenticated) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = 16.dp, end = 24.dp),
                    ) {
                        remoteController?.RenderOverlay(
                            modifier = androidx.compose.ui.Modifier,
                            isTv = true,
                            isXrFullSpace = false,
                            onCollapseFocusRestore = {
                                requestFocusLogged(
                                    contentFocusRequester,
                                    "ContentPane(RemoteCollapse)",
                                    currentRoute.name,
                                )
                            },
                            slot = dev.jdtech.jellyfin.presentation.shell.RemoteControlOverlaySlot.PILL_ONLY,
                        )
                    }
                }

                // Mini-players constrained inside the content pane bounds so they never overlap the left rail.
                val maNowPlayingTv by maSession.session.collectAsStateWithLifecycle()
                val maPresentsPlayback =
                    maOverlayAllowed && (maNowPlayingTv.nowPlaying != null || maNowPlayingTv.pendingPlayUri != null)
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 16.dp),
                ) {
                    Column {
                        if (isServerAuthenticated) {
                            remoteController?.RenderOverlay(
                                modifier = androidx.compose.ui.Modifier,
                                isTv = true,
                                isXrFullSpace = false,
                                onCollapseFocusRestore = {
                                    requestFocusLogged(
                                        contentFocusRequester,
                                        "ContentPane(RemoteCollapse)",
                                        currentRoute.name,
                                    )
                                },
                                slot = dev.jdtech.jellyfin.presentation.shell.RemoteControlOverlaySlot.BANNER_AND_SHEET,
                            )
                        }
                        if (maOverlayAllowed) {
                            dev.spatialfin.unified.music.MaMiniPlayer(
                                session = maSession,
                                onExpand = { showNowPlaying = true },
                            )
                        }
                        if (isServerAuthenticated) {
                            jellyfinAudioDispatcher?.let { dispatcher ->
                                JellyfinAudioMiniPlayer(
                                    dispatcher = dispatcher,
                                    onExpand = { showJellyfinAudioNowPlaying = true },
                                    suppressed = maPresentsPlayback,
                                )
                            }
                        }
                    }
                }
            }

            if (showLeftRail) {
                val visibleNavItems = tvNavItems.filter { it.route in allowedTopRoutes }
                TvNavigationRail(
                    currentRoute = currentRoute,
                    navItems = visibleNavItems,
                    railFocusRequester = railFocusRequester,
                    contentFocusRequester = contentFocusRequester,
                    isRailFocused = isFocusInRail,
                    onRailFocusChanged = { isFocusInRail = it },
                    onNavigate = { targetRoute ->
                        when (targetRoute) {
                            TvRoute.Search -> pushEntry(TvNavEntry.Search)
                            TvRoute.Settings -> pushEntry(TvNavEntry.Settings)
                            TvRoute.Library -> {
                                selectedLibrary = null
                                replaceRootEntry(TvNavEntry.Library())
                                requestFocusLogged(contentFocusRequester, "ContentPane(Library)", targetRoute.name)
                            }
                            else -> {
                                replaceRoot(targetRoute)
                                val focusTarget =
                                    if (targetRoute == TvRoute.Home) homeInitialFocusRequester
                                    else contentFocusRequester
                                requestFocusLogged(focusTarget, "ContentPane(${targetRoute.name})", targetRoute.name)
                            }
                        }
                    },
                    onCollapseToContent = {
                        val focusTarget =
                            if (currentRoute == TvRoute.Home) homeInitialFocusRequester
                            else contentFocusRequester
                        requestFocusLogged(focusTarget, "ContentPane.collapse", currentRoute.name)
                    },
                    user = state.currentUser,
                    serverAddress = state.currentServerAddress,
                    showUserSwitcher = isServerAuthenticated,
                    showSignInAction = state.sessionMode == SessionMode.SERVER_NEEDS_AUTH && offlineBrowseEntered,
                    onUserClick = { showUserSwitcher = true },
                    onSignInClick = onSignInFromOffline,
                    theaterRoomLabel = activeTheaterRoomLabel,
                    onTheaterAudioClick = activeFcastSession?.let { { showTheaterAudioDialog = true } },
                    onWatchTogetherClick = { showWatchTogetherDialog = true },
                )
            }

            if (showWatchTogetherDialog) {
                val appContext = tvAppContext.applicationContext
                val tvLocalSyncEntry = remember(appContext) {
                    dagger.hilt.android.EntryPointAccessors.fromApplication(
                        appContext,
                        TvLocalSyncEntryPoint::class.java,
                    )
                }
                var hubVideos by remember { mutableStateOf<List<dev.spatialfin.localsync.service.WatchTogetherVideoOption>>(emptyList()) }
                var hubVideosLoading by remember { mutableStateOf(true) }
                var hubSyncPlayGroups by remember { mutableStateOf<List<dev.jdtech.jellyfin.models.SyncPlayGroup>>(emptyList()) }
                var hubGroupsLoading by remember { mutableStateOf(false) }
                val tvScope = androidx.compose.runtime.rememberCoroutineScope()
                val canQueryServer = isServerAuthenticated && !state.isOfflineMode
                val refreshHubParties: () -> Unit = {
                    if (canQueryServer) {
                        hubGroupsLoading = true
                        tvScope.launch {
                            hubSyncPlayGroups = runCatching { tvLocalSyncEntry.jellyfinRepository().getSyncPlayGroups() }.getOrDefault(emptyList())
                            hubGroupsLoading = false
                        }
                    } else {
                        hubSyncPlayGroups = emptyList()
                    }
                }
                LaunchedEffect(showWatchTogetherDialog, canQueryServer) {
                    hubVideosLoading = true
                    val options = mutableListOf<dev.spatialfin.localsync.service.WatchTogetherVideoOption>()
                    val seen = mutableSetOf<String>()
                    val jfRepo = tvLocalSyncEntry.jellyfinRepository()
                    runCatching { jfRepo.getDownloads() }.getOrDefault(emptyList()).forEach { item ->
                        val kind = when (item) {
                            is SpatialFinMovie -> "Movie"
                            is SpatialFinEpisode -> "Episode"
                            else -> null
                        } ?: return@forEach
                        val key = "jf:${item.id}"
                        if (seen.add(key)) {
                            val sub = (item as? SpatialFinEpisode)?.let { ep ->
                                listOfNotNull(ep.seriesName, "S${ep.parentIndexNumber}E${ep.indexNumber}").joinToString(" · ")
                            }
                            options += dev.spatialfin.localsync.service.WatchTogetherVideoOption(
                                id = key,
                                title = item.name,
                                subtitle = sub,
                                badge = "Downloaded",
                                isOfflineReady = true,
                                jellyfinItemId = item.id,
                                jellyfinItemKind = kind,
                            )
                        }
                    }
                    runCatching { tvLocalSyncEntry.localMediaRepository().getVideos() }.getOrDefault(emptyList()).take(12).forEach { local ->
                        val key = "local:${local.mediaStoreId}"
                        if (seen.add(key)) {
                            options += dev.spatialfin.localsync.service.WatchTogetherVideoOption(
                                id = key,
                                title = local.name,
                                subtitle = local.folderName,
                                badge = "Local",
                                isOfflineReady = true,
                                localMediaStoreId = local.mediaStoreId,
                            )
                        }
                    }
                    if (canQueryServer) {
                        runCatching { jfRepo.getResumeItems() }.getOrDefault(emptyList()).take(12).forEach { item ->
                            val kind = when (item) {
                                is SpatialFinMovie -> "Movie"
                                is SpatialFinEpisode -> "Episode"
                                else -> null
                            } ?: return@forEach
                            val key = "jf:${item.id}"
                            if (seen.add(key)) {
                                val sub = (item as? SpatialFinEpisode)?.let { ep ->
                                    listOfNotNull(ep.seriesName, "S${ep.parentIndexNumber}E${ep.indexNumber}").joinToString(" · ")
                                }
                                options += dev.spatialfin.localsync.service.WatchTogetherVideoOption(
                                    id = key,
                                    title = item.name,
                                    subtitle = sub,
                                    badge = "Continue Watching",
                                    isOfflineReady = false,
                                    jellyfinItemId = item.id,
                                    jellyfinItemKind = kind,
                                )
                            }
                        }
                    }
                    hubVideos = options
                    hubVideosLoading = false
                    refreshHubParties()
                }
                dev.jdtech.jellyfin.player.tv.TvWatchTogetherHubDialog(
                    sessionManager = tvLocalSyncEntry.localSyncSessionManager(),
                    videoOptions = hubVideos,
                    videoOptionsLoading = hubVideosLoading,
                    canUseServerSyncPlay = canQueryServer,
                    jellyfinGroups = hubSyncPlayGroups,
                    jellyfinGroupsLoading = hubGroupsLoading,
                    onRefreshParties = refreshHubParties,
                    onStartPartyForVideo = { option, mode ->
                        showWatchTogetherDialog = false
                        val intent = when {
                            option.localMediaStoreId != null -> TvPlayerActivity.createIntentForLocalMedia(
                                context = tvAppContext,
                                mediaStoreId = option.localMediaStoreId!!,
                                openSyncPlayDialogOnStart = true,
                                watchTogetherMode = mode.wireValue,
                            )
                            option.jellyfinItemId != null && option.jellyfinItemKind != null -> TvPlayerActivity.createIntent(
                                context = tvAppContext,
                                itemId = option.jellyfinItemId!!,
                                itemKind = option.jellyfinItemKind!!,
                                openSyncPlayDialogOnStart = true,
                                watchTogetherMode = mode.wireValue,
                            )
                            else -> null
                        }
                        if (intent != null) {
                            tvAppContext.startActivity(intent)
                        }
                    },
                    onJoinJellyfinGroup = if (canQueryServer) {
                        { groupId ->
                            showWatchTogetherDialog = false
                            tvAppContext.startActivity(TvPlayerActivity.createIntentForSyncPlayGroup(tvAppContext, groupId))
                        }
                    } else {
                        null
                    },
                    onJoinedGuest = {
                        showWatchTogetherDialog = false
                        tvAppContext.startActivity(TvPlayerActivity.createIntentForLocalSyncGuest(tvAppContext))
                    },
                    onDismiss = { showWatchTogetherDialog = false },
                )
            }

            if (showTheaterAudioDialog && activeFcastSession != null) {
                TvTheaterAudioDialog(
                    sessionManager = activeFcastSession,
                    onDismiss = { showTheaterAudioDialog = false },
                )
            }

            if (showUserSwitcher && isServerAuthenticated) {
                val activeId = state.activeServerId.orEmpty()
                val activeName = state.activeServerName.orEmpty()
                val activeAddr = state.currentServerAddress.orEmpty()
                TvUserSwitcherDialog(
                    state = state,
                    serverId = activeId,
                    serverName = activeName,
                    serverAddress = activeAddr,
                    isServerAuthenticated = isServerAuthenticated,
                    onDismissRequest = { showUserSwitcher = false },
                    onNeedsLogin = { username, failureCode ->
                        openLoginFor(
                            serverId = activeId,
                            serverName = activeName,
                            serverAddress = activeAddr,
                            username = username,
                            failureCode = failureCode,
                            isPersistedServer = true,
                        )
                    },
                    onAddUser = {
                        openLoginFor(
                            serverId = activeId,
                            serverName = activeName,
                            serverAddress = activeAddr,
                            username = null,
                            isPersistedServer = true,
                        )
                    },
                    onLogout = onLogout,
                )
            }
            if (maDeepLink != null) {
                val pendingDeepLink by maDeepLink.collectAsStateWithLifecycle()
                LaunchedEffect(pendingDeepLink, state.isLoading, maOverlayAllowed) {
                    if (pendingDeepLink != null && !state.isLoading) {
                        if (maOverlayAllowed) {
                            when (pendingDeepLink) {
                                dev.jdtech.jellyfin.deeplink.MaDeepLink.Parsed.Queue -> showNowPlaying = true
                                dev.jdtech.jellyfin.deeplink.MaDeepLink.Parsed.Party -> showParty = true
                                else -> Unit
                            }
                        }
                        onMaDeepLinkHandled()
                    }
                }
            }
            if (showNowPlaying && maOverlayAllowed) {
                BackHandler(onBack = { showNowPlaying = false })
                dev.spatialfin.unified.music.MaNowPlayingScreen(
                    session = maSession,
                    onBack = { showNowPlaying = false },
                    onPickPlayer = { showPickerSheet = true },
                    onOpenSearch = {
                        showNowPlaying = false
                        navigate(TvRoute.MaSearch)
                    },
                    onOpenParty = { showParty = true },
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (isServerAuthenticated) {
                jellyfinAudioDispatcher?.let { dispatcher ->
                    if (showJellyfinAudioNowPlaying) {
                        BackHandler(onBack = { showJellyfinAudioNowPlaying = false })
                        JellyfinAudioNowPlayingScreen(
                            dispatcher = dispatcher,
                            onBack = { showJellyfinAudioNowPlaying = false },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
            if (showParty && maOverlayAllowed) {
                BackHandler(onBack = { showParty = false })
                dev.spatialfin.unified.music.MaPartyScreen(
                    session = maSession,
                    onBack = { showParty = false },
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (showPickerSheet && maOverlayAllowed) {
                dev.spatialfin.unified.music.MaPlayerPickerSheet(
                    session = maSession,
                    dispatcher = maDispatcher,
                    onDismiss = { showPickerSheet = false },
                )
            }
        }
    }
}

@Composable
private fun TvAmbientBackground(backgroundModel: Any?) {
    val context = LocalContext.current
    var settledModel by remember { mutableStateOf<Any?>(backgroundModel) }
    LaunchedEffect(backgroundModel) { kotlinx.coroutines.delay(220); settledModel = backgroundModel }
    val sizedModel = remember(settledModel) { settledModel?.let { coil3.request.ImageRequest.Builder(context).data(it).size(960, 540).build() } }
    Box(modifier = Modifier.fillMaxSize()) {
        AsyncImage(model = sizedModel, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alpha = 0.32f)
        Box(modifier = Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color(0x6606111B), Color(0xE006111B)))))
        Box(modifier = Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Brush.radialGradient(listOf(MaterialTheme.colorScheme.primary.copy(alpha = 0.20f), Color.Transparent), center = androidx.compose.ui.geometry.Offset(350f, 300f), radius = 650f)))
        Box(modifier = Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Brush.radialGradient(listOf(MaterialTheme.colorScheme.secondary.copy(alpha = 0.12f), Color.Transparent), center = androidx.compose.ui.geometry.Offset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY), radius = 600f)))
    }
}

// TvHomeScreen & TvHomeHero now live in TvHomeScreen.kt.

@Composable
private fun TvSettingsScreen(
    appPreferences: AppPreferences,
    homeRowPreferences: dev.jdtech.jellyfin.settings.domain.HomeRowPreferences,
    isServerAuthenticated: Boolean,
    canRemoteControlOtherUsers: Boolean?,
    hasServers: Boolean,
    onOpenSetUpFromDevice: () -> Unit,
    onOpenAddShare: () -> Unit,
    onConnectOrSwitchServer: () -> Unit,
    onOpenUsers: () -> Unit,
    onLogout: () -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(24.dp),
        contentPadding = PaddingValues(top = 24.dp, bottom = 48.dp),
    ) {
        item {
            Text("Preferences", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        }
        item {
            TvSettingsPreferences(
                appPreferences = appPreferences,
                homeRowPreferences = homeRowPreferences,
                isServerAuthenticated = isServerAuthenticated,
                canRemoteControlOtherUsers = canRemoteControlOtherUsers,
                hasServers = hasServers,
                onOpenSetUpFromDevice = onOpenSetUpFromDevice,
                onOpenAddShare = onOpenAddShare,
                onConnectOrSwitchServer = onConnectOrSwitchServer,
                onOpenUsers = onOpenUsers,
                onLogout = onLogout,
            )
        }
    }
}

@Composable
private fun TvSourcesScreen(
    sections: List<HomeItem.Section>,
    onBackToHome: () -> Unit,
    onOpenItem: (SpatialFinItem) -> Unit,
    onOpenPluginBrowse: (String, String?) -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(22.dp),
        contentPadding = PaddingValues(top = 24.dp, bottom = 48.dp),
    ) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TvHeroButton("Back home", Icons.Rounded.Home, false, onClick = onBackToHome)
            }
        }
        item {
            TvPageHeaderCard(
                title = "Sources",
                body = "Browse universal source plugins and rows from your connected services.",
            )
        }
        if (sections.isEmpty()) {
            item {
                TvPlaceholderScreen(
                    "No sources yet",
                    "Install or enable a universal source plugin to show rows here.",
                )
            }
        } else {
            items(sections, key = { it.id }) { section ->
                val firstItem = section.homeSection.items.firstOrNull() as? UniversalSpatialFinItem
                val pluginId = firstItem?.universalMediaItem?.pluginId
                val rowId = firstItem?.universalMediaItem?.homeRowId
                TvContentShelf(
                    title = section.homeSection.name.asString(),
                    items = section.homeSection.items,
                    onOpenItem = onOpenItem,
                    actionLabel = if (pluginId != null) "See all" else null,
                    onAction = if (pluginId != null) {
                        { onOpenPluginBrowse(pluginId, rowId) }
                    } else {
                        null
                    },
                )
            }
        }
    }
}

@Composable
private fun TvUsersScreen(
    serverId: String,
    serverName: String,
    serverAddress: String,
    isServerAuthenticated: Boolean,
    onBack: (() -> Unit)?,
    onChangeServer: () -> Unit,
    onNeedsLogin: (prefilledUsername: String?, failureCode: OnboardingFailureCode?) -> Unit,
    onBrowseOfflineMedia: (() -> Unit)? = null,
    onLogout: (() -> Unit)? = null,
    viewModel: UsersViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val state by viewModel.state.collectAsStateWithLifecycle()
    var failureCode by remember { mutableStateOf<OnboardingFailureCode?>(null) }
    val primaryFocus = remember { androidx.compose.ui.focus.FocusRequester() }

    LaunchedEffect(serverId, serverName, serverAddress) {
        viewModel.loadUsers(
            serverId = serverId,
            serverName = serverName,
            serverAddress = serverAddress,
        )
        runCatching { primaryFocus.requestFocus() }
    }
    LifecycleStartEffect(viewModel) {
        viewModel.onResumeOrStart()
        onStopOrDispose {
            viewModel.onPauseOrStop()
        }
    }
    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                UsersEvent.UserActivated -> {
                    failureCode = null
                    // Authoritative SessionNavigationPolicy navigates to TvRoute.Home.
                }
                is UsersEvent.NeedsLogin -> {
                    failureCode = null
                    onNeedsLogin(event.username, event.failureCode)
                }
                is UsersEvent.Failed -> {
                    failureCode = event.code
                }
            }
        }
    }
    androidx.compose.foundation.lazy.LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(20.dp),
        contentPadding = PaddingValues(top = 24.dp, bottom = 48.dp),
    ) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                if (onBack != null) {
                    TvHeroButton("Back", Icons.AutoMirrored.Rounded.ArrowBack, false, onClick = onBack)
                }
                OutlinedButton(onClick = onChangeServer) { Text("Switch server") }
                OutlinedButton(
                    onClick = { onNeedsLogin(null, null) },
                    modifier =
                        if (state.users.isEmpty() && state.companionUsers.isEmpty() && state.publicUsers.isEmpty()) {
                            Modifier.focusRequester(primaryFocus)
                        } else {
                            Modifier
                        },
                ) {
                    Text("Add user")
                }
                if (isServerAuthenticated && onLogout != null) {
                    OutlinedButton(onClick = onLogout) { Text("Sign out") }
                }
                if (onBrowseOfflineMedia != null) {
                    OutlinedButton(onClick = onBrowseOfflineMedia) { Text("Browse local & network media") }
                }
            }
        }
        item {
            TvPageHeaderCard(
                "Choose a user",
                (state.serverName ?: serverName).takeIf { it.isNotBlank() }?.let { "Connected to $it" }
                    ?: "Choose a user to continue.",
            )
        }
        failureCode?.let { code ->
            item {
                TvInlineErrorBanner(
                    message = OnboardingFailureMessages.message(context, code),
                    wireCode = code.wireCode,
                )
            }
        }
        if (state.isConnectingCompanion) {
            item {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text(
                        text = androidx.compose.ui.res.stringResource(SetupR.string.users_companion_connecting),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (state.users.isEmpty() && state.companionUsers.isEmpty() && state.publicUsers.isEmpty()) {
            item { TvPlaceholderScreen("No users", "No saved or public users are available for this server yet.") }
        } else {
            item {
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                    state.users.forEach { user ->
                        val companionStatus = state.companionStatusFor(user)
                        val hasToken = !user.accessToken.isNullOrBlank()
                        val (role, roleColor) =
                            when {
                                !hasToken && companionStatus != null && companionStatus.requiresCredentialUpdate ->
                                    androidx.compose.ui.res.stringResource(usersCompanionStatusRes(companionStatus)) to MaterialTheme.colorScheme.error
                                !hasToken && companionStatus != null ->
                                    androidx.compose.ui.res.stringResource(SetupR.string.users_status_companion_ready) to MaterialTheme.colorScheme.primary
                                !hasToken ->
                                    androidx.compose.ui.res.stringResource(SetupR.string.users_status_sign_in_required) to MaterialTheme.colorScheme.onSurfaceVariant
                                companionStatus != null && companionStatus.needsRelink ->
                                    androidx.compose.ui.res.stringResource(SetupR.string.users_status_signed_in_companion_relink) to MaterialTheme.colorScheme.error
                                else ->
                                    androidx.compose.ui.res.stringResource(SetupR.string.users_status_signed_in) to MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        TvUserCard(
                            name = user.name,
                            role = role,
                            avatarUri = dev.jdtech.jellyfin.core.presentation.components.userPrimaryImageUri(state.serverAddress ?: serverAddress, user.id),
                            roleColor = roleColor,
                        ) {
                            failureCode = null
                            viewModel.onAction(UsersAction.OnUserClick(user.id))
                        }
                    }
                    state.companionUsers.forEach { candidate ->
                        val roleColor =
                            if (candidate.requiresCredentialUpdate) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            }
                        TvUserCard(
                            name = candidate.username,
                            role = androidx.compose.ui.res.stringResource(usersCompanionStatusRes(candidate)),
                            avatarUri = candidate.userId?.let { dev.jdtech.jellyfin.core.presentation.components.userPrimaryImageUri(state.serverAddress ?: serverAddress, it) },
                            roleColor = roleColor,
                        ) {
                            failureCode = null
                            viewModel.onAction(UsersAction.OnCompanionUserClick(candidate))
                        }
                    }
                    state.publicUsers.forEach { user ->
                        TvUserCard(
                            user.name,
                            "Public user",
                            dev.jdtech.jellyfin.core.presentation.components.userPrimaryImageUri(state.serverAddress ?: serverAddress, user.id),
                        ) {
                            failureCode = null
                            viewModel.onAction(UsersAction.OnPublicUserClick(user.name))
                        }
                    }
                }
            }
        }
    }
}

internal data class TvHomeStatusModel(
    val title: String,
    val body: String,
    val detail: String? = null,
    val showReconnect: Boolean = false,
)

internal fun HomeState.tvStatusModel(): TvHomeStatusModel? {
    val syncSummary =
        when {
            syncStatus.isRunning ->
                "Syncing ${syncStatus.runningChangeCount.coerceAtLeast(syncStatus.pendingChanges)} changes"
            syncStatus.pendingChanges > 0 && !syncStatus.lastErrorMessage.isNullOrBlank() ->
                "Sync needs attention · ${syncStatus.pendingChanges} pending"
            syncStatus.pendingChanges > 0 ->
                "${syncStatus.pendingChanges} changes waiting to sync"
            else -> null
        }

    return when {
        manualOfflineMode ->
            TvHomeStatusModel(
                title = "Offline mode",
                body = "You are browsing downloaded and cached media.",
                detail = syncSummary,
                showReconnect = true,
            )
        isConnectionDegraded ->
            TvHomeStatusModel(
                title = "Reconnecting",
                body = "SpatialFin is using local content while it checks your Jellyfin server.",
                detail = syncSummary,
                showReconnect = true,
            )
        isOfflineMode ->
            TvHomeStatusModel(
                title = "Server offline",
                body = "Downloaded movies, shows, and favorites are still available.",
                detail = syncSummary,
                showReconnect = true,
            )
        syncSummary != null ->
            TvHomeStatusModel(
                title = "Offline sync",
                body = syncSummary,
                showReconnect = syncStatus.pendingChanges > 0 && !syncStatus.isRunning,
            )
        else -> null
    }
}

@Composable
internal fun TvHomeStatusCard(model: TvHomeStatusModel, onReconnect: () -> Unit) {
    val shape = RoundedCornerShape(TV_RADIUS_PANEL)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        colors = SurfaceDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.58f)),
        shape = shape,
        border = Border(BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.28f))),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(24.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.WifiOff, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(model.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Text(model.body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                model.detail?.let {
                    Text(it, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                }
            }
            if (model.showReconnect) {
                TvHeroButton("Reconnect", Icons.Rounded.Refresh, false, onClick = onReconnect)
            }
        }
    }
}

// Home rails are nested inside the TvHomeScreen's LazyColumn. Configuring a
// ahead/behind viewport cache window on each shelf LazyRow pre-composes off-screen
// cards before D-pad focus moves into them, avoiding pop-in on weak TV GPUs
// (Chromecast w/ Google TV, Amlogic Mali-G31).
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun rememberTvShelfCacheWindow() =
    remember { LazyLayoutCacheWindow(aheadFraction = 1f, behindFraction = 0.5f) }

// TvContentShelf & TvLibraryShelf now live in TvHomeScreen.kt.

@Composable
private fun TvLibraryScreen(
    library: SpatialFinCollection?,
    availableLibraries: List<SpatialFinCollection>,
    onBackToHome: () -> Unit,
    onSelectLibrary: (SpatialFinCollection) -> Unit,
    onOpenItem: (SpatialFinItem) -> Unit,
    onScrolledStateChanged: (Boolean) -> Unit = {},
    onRegisterScrollToTop: ((() -> Unit)?) -> Unit = {},
    viewModel: TvLibraryViewModel = hiltViewModel(),
) {
    if (library == null && availableLibraries.isEmpty()) { TvPlaceholderScreen("Library unavailable", "No libraries available."); return }
    val libraryState by viewModel.state.collectAsStateWithLifecycle()
    val gridState = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
    val firstItemFocusRequester = remember { FocusRequester() }
    val scrollScope = androidx.compose.runtime.rememberCoroutineScope()
    LaunchedEffect(library?.id) {
        library?.let { viewModel.load(it.id, it.name, it.type) }
    }
    val isScrolled by remember {
        androidx.compose.runtime.derivedStateOf { gridState.firstVisibleItemIndex > 0 }
    }
    LaunchedEffect(isScrolled) { onScrolledStateChanged(isScrolled) }
    androidx.compose.runtime.DisposableEffect(library?.id, gridState) {
        if (library != null) {
            onRegisterScrollToTop {
                scrollScope.launch {
                    gridState.scrollToItem(0)
                    requestFocusLogged(firstItemFocusRequester, "TvLibraryGrid.item0", "Library")
                }
            }
        } else {
            onRegisterScrollToTop(null)
        }
        onDispose {
            onScrolledStateChanged(false)
            onRegisterScrollToTop(null)
        }
    }
    var offlineOnly by remember { mutableStateOf(false) }
    val filteredItems = remember(libraryState.items, offlineOnly) { if (offlineOnly) libraryState.items.filter { it.isDownloaded() } else libraryState.items }
    val cardShape =
        when (library?.type) {
            CollectionType.Music,
            CollectionType.Books,
            CollectionType.Playlists -> TvCardShape.SQUARE
            CollectionType.HomeVideos,
            CollectionType.MusicVideos -> TvCardShape.LANDSCAPE
            else -> TvCardShape.PORTRAIT
        }
    LazyVerticalGrid(
        columns = GridCells.Fixed(if (cardShape == TvCardShape.LANDSCAPE) 4 else 6),
        state = gridState,
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(28.dp),
        horizontalArrangement = Arrangement.spacedBy(20.dp),
        contentPadding = PaddingValues(top = 24.dp, bottom = 48.dp),
    ) {
        val spanCount = if (cardShape == TvCardShape.LANDSCAPE) 4 else 6
        if (library == null) { item(span = { GridItemSpan(spanCount) }) { TvLibraryShelf("Available libraries", availableLibraries, onSelectLibrary) }; return@LazyVerticalGrid }
        item(span = { GridItemSpan(spanCount) }) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Box(Modifier.width(4.dp).height(28.dp).clip(RoundedCornerShape(999.dp)).background(MaterialTheme.colorScheme.primary))
                Text(library.name, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                TvHeroButton("Back home", Icons.Rounded.Home, false, onClick = onBackToHome)
                if (availableLibraries.size > 1) TvHeroButton("Jump to first library", Icons.AutoMirrored.Rounded.ManageSearch, false, onClick = { onSelectLibrary(availableLibraries.first()) })
                TvHeroButton(if (offlineOnly) "Available offline" else "All titles", if (offlineOnly) Icons.Rounded.CloudDone else Icons.Rounded.CloudDownload, false, offlineOnly, onClick = { offlineOnly = !offlineOnly })
            }
        }
        when {
            libraryState.isLoading -> item(span = { GridItemSpan(spanCount) }) { TvPlaceholderScreen("Loading library", "Fetching ${library.name}…") }
            libraryState.error != null -> item(span = { GridItemSpan(spanCount) }) { TvPlaceholderScreen("Couldn't load library", libraryState.error?.localizedMessage ?: "Error") }
            filteredItems.isEmpty() -> item(span = { GridItemSpan(spanCount) }) { TvPlaceholderScreen("No titles", "This library is empty.") }
            else -> gridItemsIndexed(filteredItems, key = { _, it -> it.id }) { index, item ->
                val itemMod =
                    if (index == 0) Modifier.fillMaxWidth().focusRequester(firstItemFocusRequester)
                    else Modifier.fillMaxWidth()
                TvMediaCard(item, false, itemMod, shape = cardShape) { onOpenItem(item) }
            }
        }
    }
}

@Composable
private fun TvNetworkShareScreen(
    shareId: String,
    onBack: () -> Unit,
    onOpenItem: (SpatialFinItem) -> Unit,
    viewModel: dev.jdtech.jellyfin.presentation.network.NetworkShareViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(shareId) { viewModel.load(shareId) }

    val title = state.share?.let { it.displayName ?: it.shareName } ?: "Network share"
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(20.dp),
        contentPadding = PaddingValues(top = 24.dp, bottom = 48.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Box(Modifier.width(4.dp).height(28.dp).clip(RoundedCornerShape(999.dp)).background(MaterialTheme.colorScheme.primary))
                Text(title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                TvHeroButton("Back home", Icons.Rounded.Home, false, onClick = onBack)
                TvHeroButton(if (state.isScanning) "Scanning…" else "Rescan", Icons.Rounded.Refresh, false, onClick = { if (!state.isScanning) viewModel.scanShare(shareId) })
            }
        }
        when {
            state.isLoading -> item { TvPlaceholderScreen("Loading share", "Reading content from this network share.") }
            state.error != null -> item { TvPlaceholderScreen("Share unavailable", state.error?.message ?: "Failed to read this network share.") }
            state.movies.isEmpty() && state.tvShows.isEmpty() && state.uncategorized.isEmpty() ->
                item { TvPlaceholderScreen("Nothing here yet", "No videos found on this share. Try Rescan.") }
            else -> {
                if (state.movies.isNotEmpty()) item { TvContentShelf("Movies", state.movies, onOpenItem = onOpenItem) }
                state.tvShows.forEach { (series, episodes) ->
                    if (episodes.isNotEmpty()) item(key = "series:$series") { TvContentShelf(series, episodes, onOpenItem = onOpenItem) }
                }
                if (state.uncategorized.isNotEmpty()) item { TvContentShelf("All videos", state.uncategorized, onOpenItem = onOpenItem) }
            }
        }
    }
}

@Composable
private fun TvSearchScreen(onOpenItem: (SpatialFinItem) -> Unit, viewModel: dev.spatialfin.tv.TvSearchViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    // Live search as the query changes (on-screen keyboard, paired hardware
    // keyboard, or the system IME) — debounced so each keypress doesn't fire a
    // request. The explicit Search action / IME action still force a search.
    LaunchedEffect(state.query) {
        if (state.query.trim().length >= 2) {
            kotlinx.coroutines.delay(350L)
            viewModel.search()
        }
    }
    // Land focus on the keyboard (not the text field) so entering Search doesn't
    // pop the system IME; the field stays available for hardware keyboards.
    val keyboardFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(120L)
        runCatching { keyboardFocus.requestFocus() }
    }
    // Two-column 10-foot layout (design ui_kits/tv/TvSearchScreen.jsx): query
    // field + on-screen keyboard on the left, live results grid on the right.
    Row(
        modifier = Modifier.fillMaxSize().padding(top = 24.dp, bottom = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(40.dp),
    ) {
        Column(
            modifier = Modifier.width(452.dp).fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(22.dp),
        ) {
            OutlinedTextField(
                value = state.query,
                onValueChange = viewModel::setQuery,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { androidx.compose.material3.Text("Search movies & shows") },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSearch = { viewModel.search() }),
            )
            TvOnScreenKeyboard(
                onKey = { ch -> viewModel.setQuery(state.query + ch) },
                onSpace = { viewModel.setQuery(state.query + " ") },
                onDelete = { viewModel.setQuery(state.query.dropLast(1)) },
                onClear = { viewModel.setQuery("") },
                firstKeyFocusRequester = keyboardFocus,
            )
        }
        Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
            val header = when {
                state.query.isBlank() -> "Search your library"
                else -> "Results for “${state.query.trim()}” · ${state.items.size}"
            }
            Text(
                header,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(18.dp))
            when {
                state.isLoading -> TvPlaceholderScreen("Searching", "Looking through Jellyfin...")
                state.error != null -> TvPlaceholderScreen("Search failed", state.error?.localizedMessage ?: "Unknown error")
                state.hasSearched && state.items.isEmpty() -> TvPlaceholderScreen("No results", "Try another title.")
                state.items.isNotEmpty() -> LazyVerticalGrid(
                    columns = GridCells.Fixed(4),
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(26.dp),
                    horizontalArrangement = Arrangement.spacedBy(22.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                ) {
                    gridItems(state.items, key = { it.id }) { TvMediaCard(it, false, Modifier.fillMaxWidth(), portrait = true) { onOpenItem(it) } }
                }
                else -> TvPlaceholderScreen("Ready to search", "Use the keyboard to find movies and shows.")
            }
        }
    }
}

// On-screen keyboard grid (design components/tv/TvKeyboard.jsx). Six rows of six
// keys cover A–Z + 0–9; the action row adds Space / Delete / Clear. Every key is
// a focusable TV Surface with the standard focus-scale + primary fill, so the
// D-pad reaches each one — no system IME required.
@Composable
private fun TvOnScreenKeyboard(
    onKey: (Char) -> Unit,
    onSpace: () -> Unit,
    onDelete: () -> Unit,
    onClear: () -> Unit,
    firstKeyFocusRequester: androidx.compose.ui.focus.FocusRequester? = null,
) {
    val rows = listOf("ABCDEF", "GHIJKL", "MNOPQR", "STUVWX", "YZ0123", "456789")
    Column(
        modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        rows.forEachIndexed { ri, row ->
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEachIndexed { ci, ch ->
                    val keyModifier = Modifier.weight(1f).let { m ->
                        if (ri == 0 && ci == 0 && firstKeyFocusRequester != null) m.focusRequester(firstKeyFocusRequester) else m
                    }
                    TvKeyboardKey(label = ch.toString(), modifier = keyModifier, onClick = { onKey(ch) })
                }
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TvKeyboardKey(label = "SPACE", modifier = Modifier.weight(3f), onClick = onSpace)
            TvKeyboardKey(icon = Icons.AutoMirrored.Rounded.Backspace, contentDescription = "Delete", modifier = Modifier.weight(1.5f), onClick = onDelete)
            TvKeyboardKey(label = "CLEAR", modifier = Modifier.weight(1.5f), onClick = onClear)
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvKeyboardKey(
    modifier: Modifier = Modifier,
    label: String? = null,
    icon: ImageVector? = null,
    contentDescription: String? = null,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    Surface(
        onClick = onClick,
        modifier = modifier.height(56.dp),
        shape = ClickableSurfaceDefaults.shape(shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.White.copy(alpha = 0.06f),
            focusedContainerColor = MaterialTheme.colorScheme.primary,
            contentColor = Color.White,
            focusedContentColor = MaterialTheme.colorScheme.onPrimary,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = TV_FOCUS_SCALE),
        border = ClickableSurfaceDefaults.border(
            focusedBorder = Border(BorderStroke(TV_FOCUS_RING, MaterialTheme.colorScheme.primary), shape = shape),
        ),
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (icon != null) {
                Icon(icon, contentDescription = contentDescription, modifier = Modifier.size(24.dp))
            } else {
                Text(label.orEmpty(), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

// Detail screens (TvItemDetailScreen, TvShowScreen, TvSeasonRedirectScreen, TvDetailHeroCard,
// TvCastRow, TvShowEpisodesSection) now live in TvDetailScreens.kt.

@Composable
private fun TvStatusCard(title: String, value: String, detail: String, modifier: Modifier = Modifier) {
    Box(modifier = modifier.clip(RoundedCornerShape(24.dp)).background(Color.White.copy(alpha = 0.05f))) {
        Column(modifier = Modifier.fillMaxWidth().padding(20.dp)) { Text(title, style = MaterialTheme.typography.labelLarge); Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold); Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2) }
    }
}

// TvActionTile, TvMediaCard, TvLandscapeCard, TvLibraryCard, TvSimilarRow, TvChaptersRow,
// TvEpisodeCard, and TvEpisodeStillOverlay now live in TvCards.kt.

@Composable
private fun TvEpisodeHighlightCard(episode: SpatialFinEpisode, onClick: () -> Unit) {
    var isFocused by remember { mutableStateOf(false) }
    val cardShape = RoundedCornerShape(TV_RADIUS_CARD)
    val fraction = buildPlaybackFraction(episode)
    val supporting = listOfNotNull(
        tvEpisodeLabel(episode),
        tvRuntimeLabel(episode.runtimeTicks),
        episode.premiereDate?.year?.toString(),
    ).joinToString("  ·  ")
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().height(196.dp).onFocusChanged { isFocused = it.isFocused },
        colors = CardDefaults.colors(containerColor = Color(0x77131A24)),
        shape = CardDefaults.shape(cardShape),
        scale = tvCardScale(),
        border = tvCardBorder(cardShape),
    ) {
        Row(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxHeight().aspectRatio(16f / 9f).background(Color(0xFF0F1720))) {
                AsyncImage(tvBackdropArtwork(episode), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                TvEpisodeStillOverlay(episode, isFocused)
                fraction?.let {
                    FloatingProgressBar(
                        progress = it,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp).align(Alignment.BottomCenter),
                        progressColor = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Column(Modifier.weight(1f).fillMaxHeight().padding(24.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("NEXT UP", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                Text(episode.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (supporting.isNotBlank()) Text(supporting, style = MaterialTheme.typography.bodySmall, color = Color(0xFFD5DCE6))
                if (episode.overview.isNotBlank()) Text(episode.overview, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.weight(1f))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Rounded.PlayArrow, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                    Text(
                        if (episode.playbackPositionTicks > 0L) "Resume episode" else "Play episode",
                        style = MaterialTheme.typography.labelLarge,
                        color = Color(0xFFD7DEE8),
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

@Composable
private fun TvUserCard(
    name: String,
    role: String,
    avatarUri: android.net.Uri?,
    roleColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    onClick: () -> Unit,
) {
    var isFocused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(24.dp)
    Surface(
        onClick = onClick,
        modifier = Modifier.width(180.dp).onFocusChanged { isFocused = it.isFocused }.tvFocus(isFocused, shape),
        colors = ClickableSurfaceDefaults.colors(containerColor = Color.Transparent, focusedContainerColor = Color.White.copy(alpha = 0.1f)),
        shape = ClickableSurfaceDefaults.shape(shape = shape)
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.size(128.dp).clip(RoundedCornerShape(999.dp)).background(Color(0xFF1A2433)).border(if (isFocused) 2.dp else 0.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(999.dp))) {
                if (avatarUri != null) AsyncImage(avatarUri, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                else Text(name.take(1).uppercase(), Modifier.align(Alignment.Center), style = MaterialTheme.typography.headlineMedium, color = Color.White)
            }
            Text(name, fontWeight = FontWeight.SemiBold)
            Text(
                text = role,
                style = MaterialTheme.typography.labelSmall,
                color = roleColor,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
        }
    }
}

@Composable
internal fun TvMetadataPill(text: String) { MetadataPill { Text(text, style = MaterialTheme.typography.labelMedium, color = Color.White) } }

@Composable
private fun TvPageHeaderCard(title: String, body: String) {
    Surface(modifier = Modifier.fillMaxWidth(), colors = SurfaceDefaults.colors(containerColor = Color.White.copy(0.04f)), shape = RoundedCornerShape(30.dp)) {
        Column(Modifier.fillMaxWidth().padding(28.dp)) { Text(title, style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold); Text(body, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable
internal fun TvPlaceholderScreen(title: String, body: String) {
    Surface(modifier = Modifier.fillMaxWidth(), colors = SurfaceDefaults.colors(containerColor = Color(0x77131A24)), shape = RoundedCornerShape(30.dp)) {
        Column(Modifier.fillMaxWidth().padding(32.dp)) { Text(title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold); Text(body, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun TvHeroButton(label: String, icon: ImageVector? = null, primary: Boolean = true, selected: Boolean = false, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val baseContainer = if (primary || selected) Color.White.copy(alpha = 0.9f) else Color.White.copy(alpha = 0.16f)
    val baseContent = if (primary || selected) Color.Black else Color.White
    Button(
        onClick = onClick,
        modifier = modifier,
        shape = ButtonDefaults.shape(shape = RoundedCornerShape(999.dp)),
        colors = ButtonDefaults.colors(
            containerColor = baseContainer,
            contentColor = baseContent,
            focusedContainerColor = Color.White,
            focusedContentColor = Color.Black,
            pressedContainerColor = Color.White,
            pressedContentColor = Color.Black,
        ),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
        }
        Text(label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvHeroButton(label: String, icon: Painter, primary: Boolean = true, selected: Boolean = false, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val baseContainer = if (primary || selected) Color.White.copy(alpha = 0.9f) else Color.White.copy(alpha = 0.16f)
    val baseContent = if (primary || selected) Color.Black else Color.White
    Button(
        onClick = onClick,
        modifier = modifier,
        shape = ButtonDefaults.shape(shape = RoundedCornerShape(999.dp)),
        colors = ButtonDefaults.colors(
            containerColor = baseContainer,
            contentColor = baseContent,
            focusedContainerColor = Color.White,
            focusedContentColor = Color.Black,
            pressedContainerColor = Color.White,
            pressedContentColor = Color.Black,
        ),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Icon(icon, null, Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun TvIconHeroButton(icon: ImageVector, contentDescription: String, selected: Boolean = false, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val baseContainer = if (selected) Color.White.copy(alpha = 0.9f) else Color.White.copy(alpha = 0.16f)
    val baseContent = if (selected) Color.Black else Color.White
    Button(
        onClick = onClick,
        modifier = modifier,
        shape = ButtonDefaults.shape(shape = RoundedCornerShape(999.dp)),
        colors = ButtonDefaults.colors(
            containerColor = baseContainer,
            contentColor = baseContent,
            focusedContainerColor = Color.White,
            focusedContentColor = Color.Black,
            pressedContainerColor = Color.White,
            pressedContentColor = Color.Black,
        ),
        contentPadding = PaddingValues(10.dp),
    ) {
        Icon(icon, contentDescription, Modifier.size(18.dp))
    }
}

@Composable
internal fun TvVersionRow(versions: List<SpatialFinMovie>, currentId: UUID, onVersionClick: (SpatialFinMovie) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Other Versions", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            items(versions, key = { it.id }) { version ->
                TvVersionCard(version, selected = version.id == currentId) { onVersionClick(version) }
            }
        }
    }
}

@Composable
private fun TvVersionCard(version: SpatialFinMovie, selected: Boolean, onClick: () -> Unit) {
    var isFocused by remember { mutableStateOf(false) }
    val cardShape = RoundedCornerShape(TV_RADIUS_CARD)
    Card(
        onClick = onClick,
        modifier = Modifier
            .width(200.dp)
            .height(100.dp)
            .onFocusChanged { isFocused = it.isFocused }
            .border(if (selected && !isFocused) 2.dp else 0.dp, if (selected && !isFocused) MaterialTheme.colorScheme.secondary else Color.Transparent, cardShape),
        colors = CardDefaults.colors(containerColor = if (selected) Color(0xAA1A2433) else Color(0x77131A24)),
        shape = CardDefaults.shape(cardShape),
        scale = tvCardScale(),
        border = tvCardBorder(cardShape),
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(16.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = version.versionChipLabel(),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                color = if (selected) MaterialTheme.colorScheme.primary else Color.White
            )
            if (selected) {
                Text(
                    text = "Current",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.secondary
                )
            }
        }
    }
}

// TV focus & artwork helpers now live in TvDimens.kt and TvCards.kt.

internal fun tvEpisodeLabel(e: SpatialFinEpisode): String = buildString { if (e.parentIndexNumber > 0) append("S${e.parentIndexNumber}"); if (e.indexNumber > 0) append("E${e.indexNumber}"); if (isEmpty()) append("Episode") }
internal fun tvFormatChapterTime(ms: Long): String { val s = ms/1000; val h = s/3600; val m = (s%3600)/60; val sec = s%60; return if (h>0) "%d:%02d:%02d".format(h,m,sec) else "%d:%02d".format(m,sec) }

