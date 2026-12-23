package dev.jdtech.jellyfin.film.presentation.home

import android.content.Context
import android.content.SharedPreferences
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.database.ServerDatabaseDao
import dev.jdtech.jellyfin.film.R as FilmR
import dev.jdtech.jellyfin.models.CollectionType
import dev.jdtech.jellyfin.models.HomeItem
import dev.jdtech.jellyfin.models.HomeSection
import dev.jdtech.jellyfin.models.SpatialFinEpisode
import dev.jdtech.jellyfin.models.SpatialFinItem
import dev.jdtech.jellyfin.models.SpatialFinMovie
import dev.jdtech.jellyfin.models.SpatialFinShow
import dev.jdtech.jellyfin.models.UiText
import dev.jdtech.jellyfin.models.isDownloaded
import dev.jdtech.jellyfin.offline.OfflineSyncStatusMonitor
import dev.jdtech.jellyfin.offline.ServerConnectionMonitor
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.session.SessionActivationCoordinator
import dev.jdtech.jellyfin.session.SessionMode
import dev.jdtech.jellyfin.session.SessionNavigationPolicy
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.settings.domain.HomeRowIds
import dev.jdtech.jellyfin.settings.domain.HomeRowLayout
import dev.jdtech.jellyfin.settings.domain.HomeRowPreferences
import dev.jdtech.jellyfin.utils.toView
import dev.jdtech.jellyfin.watchnext.WatchNextScheduler
import java.util.UUID
import javax.inject.Inject
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import dev.jdtech.jellyfin.sendspin.receiver.SendspinReceiverSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

import dev.jdtech.jellyfin.plugins.contract.PluginContentRepository
import dev.jdtech.jellyfin.plugins.contract.PluginRepository
import dev.jdtech.jellyfin.plugins.contract.toSpatialFinItem

@HiltViewModel
class HomeViewModel
@Inject
constructor(
    val repository: JellyfinRepository,
    val jellyfinApi: dev.jdtech.jellyfin.api.JellyfinApi,
    val appPreferences: AppPreferences,
    val homeRowPreferences: HomeRowPreferences,
    private val homeStateCache: HomeStateCache,
    val database: ServerDatabaseDao,
    private val connectionMonitor: ServerConnectionMonitor,
    private val offlineSyncStatusMonitor: OfflineSyncStatusMonitor,
    private val watchNextScheduler: WatchNextScheduler,
    private val sessionActivationCoordinator: SessionActivationCoordinator,
    private val pluginContentRepository: PluginContentRepository,
    private val pluginRepository: PluginRepository,
    private val musicAssistantRepository: dev.jdtech.jellyfin.film.repository.MusicAssistantRepository,
    private val networkMediaRepository: dev.jdtech.jellyfin.repository.NetworkMediaRepository,
    @ApplicationContext private val appContext: Context,
) : ViewModel() {
    private val _state = MutableStateFlow(HomeState())

    /**
     * The home content, filtered and ordered by the user's saved row layout.
     *
     * The filter is applied *here*, on every emission, rather than only when a
     * row is fetched. [HomeStateCache] outlives any single ViewModel, so a
     * section captured while its row was still enabled used to come straight
     * back out of the cache — that is how a disabled Suggestions row kept
     * reappearing on home. Resolving visibility at read time makes a hidden row
     * unrenderable no matter which path produced the state.
     */
    val state =
        combine(_state, homeRowPreferences.layout) { state, layout -> state.arrangedBy(layout) }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.Eagerly,
                initialValue = HomeState(),
            )

    /** The saved order/visibility, for shells that render the arrange controls. */
    val rowLayout = homeRowPreferences.layout

    private val uuidSuggestions = UUID.fromString("31e47044-9b79-4bb0-99d0-0e477ed65420")
    private val uuidUpNext =
        UUID(4937169328197226115, -4704919157662094443) // 44845958-8326-4e83-beb4-c4f42e9eeb95
    private val uuidOfflineFavorites =
        UUID.fromString("efad1d86-fc13-4d17-8204-44f6b35456ce")
    private val uuidOfflineMovies =
        UUID.fromString("4dd2d857-5917-4c97-8886-68dff8dd8452")
    private val uuidOfflineShows =
        UUID.fromString("78482034-8cc1-47a9-9ff1-0ecb1da759f4")

    private val uiTextUpNext = UiText.StringResource(CoreR.string.up_next)
    private val uiTextOfflineFavorites =
        UiText.StringResource(FilmR.string.offline_favorites)
    private val uiTextOfflineMovies =
        UiText.StringResource(FilmR.string.offline_downloaded_movies)
    private val uiTextOfflineShows =
        UiText.StringResource(FilmR.string.offline_downloaded_shows)
    private var hasLoadedData = false
    private var loadJob: Job? = null

    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when {
            key == appPreferences.displayRatings.backendName ||
            key == appPreferences.displayExtraInfo.backendName -> {
                homeStateCache.invalidate()
                if (hasLoadedData) {
                    loadData(forceRefresh = true)
                }
            }
            else -> {
                if (appPreferences.isNetworkShareHomeVisiblePreferenceKey(key)) {
                    viewModelScope.launch(Dispatchers.Default) {
                        loadNetworkShareSections()
                        cacheCurrentHome(appPreferences.getValue(appPreferences.currentServer))
                    }
                }
            }
        }
    }

    init {
        observeConnectionState()
        observeSyncStatus()
        observeRealtimeEvents()
        observeSessionState()
        observeNetworkShareChanges()
        observePluginSettingsChanges()
        observeMusicAssistantRemote()
        observeHomeRowLayout()
        appPreferences.sharedPreferences.registerOnSharedPreferenceChangeListener(preferenceListener)
    }

    private fun observeHomeRowLayout() {
        viewModelScope.launch {
            var previousHidden = homeRowPreferences.layout.value.hidden
            homeRowPreferences.layout.drop(1).collect { layout ->
                val visibilityChanged = layout.hidden != previousHidden
                previousHidden = layout.hidden
                if (visibilityChanged) {
                    homeStateCache.invalidate()
                    if (hasLoadedData) {
                        loadData(forceRefresh = true)
                    }
                }
            }
        }
    }

    /**
     * When off-LAN Music Assistant control becomes reachable over WebRTC (a few seconds after
     * launch on cellular), the home MA rows that came up empty against the unreachable LAN
     * server can finally be fetched — reload just those rows.
     */
    private fun observeMusicAssistantRemote() {
        viewModelScope.launch {
            SendspinReceiverSession.state
                .map { it.musicAssistantRemoteReady }
                .distinctUntilChanged()
                .collect { ready ->
                    val mode = sessionActivationCoordinator.sessionState.value.sessionMode
                    if (ready && hasLoadedData && SessionNavigationPolicy.isMaOverlayAllowed(mode)) {
                        runCatching { loadMusicAssistantItems() }
                            .onFailure { Timber.w(it, "MA home rows reload on remote-ready failed") }
                    }
                }
        }
    }

    private fun observePluginSettingsChanges() {
        viewModelScope.launch {
            pluginRepository.settingsChanges.collect {
                homeStateCache.invalidate()
                if (hasLoadedData && !_state.value.isLoading) {
                    loadData(forceRefresh = true)
                }
            }
        }
    }

    override fun onCleared() {
        appPreferences.sharedPreferences.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        super.onCleared()
    }

    fun loadData(forceRefresh: Boolean = false) {
        hasLoadedData = true
        Timber.i("Loading data")
        loadJob?.cancel()
        loadJob = viewModelScope.launch(Dispatchers.Default) {
            val session = sessionActivationCoordinator.sessionState.value
            val sessionMode = session.sessionMode
            val expectedEpoch = session.sessionEpoch

            when (sessionMode) {
                SessionMode.UNCONFIGURED -> {
                    homeStateCache.invalidate()
                    _state.update {
                        it.copy(
                            server = null,
                            suggestionsSection = null,
                            upNextSection = null,
                            views = persistentListOf(),
                            libraries = persistentListOf(),
                            offlineLibrarySections = persistentListOf(),
                            universalPluginSections = persistentListOf(),
                            musicAssistantSections = persistentListOf(),
                            networkShareSections = persistentListOf(),
                            isLoading = false,
                            error = null,
                        )
                    }
                    return@launch
                }
                SessionMode.STANDALONE_SOURCES -> {
                    homeStateCache.invalidate()
                    _state.update {
                        it.copy(
                            server = null,
                            suggestionsSection = null,
                            upNextSection = null,
                            views = persistentListOf(),
                            libraries = persistentListOf(),
                            offlineLibrarySections = persistentListOf(),
                            isLoading = false,
                            error = null,
                        )
                    }
                    loadNetworkShareSections()
                    try {
                        loadUniversalPluginItems()
                    } catch (e: Exception) {
                        Timber.w(e, "loadUniversalPluginItems failed in standalone mode")
                    }
                    try {
                        loadMusicAssistantItems()
                    } catch (e: Exception) {
                        Timber.w(e, "loadMusicAssistantItems failed in standalone mode")
                    }
                    return@launch
                }
                SessionMode.SERVER_NEEDS_AUTH -> {
                    val serverId = session.activeServerId ?: appPreferences.getValue(appPreferences.currentServer)
                    homeStateCache.invalidate()
                    _state.update {
                        it.copy(
                            suggestionsSection = null,
                            upNextSection = null,
                            views = persistentListOf(),
                            libraries = persistentListOf(),
                            musicAssistantSections = persistentListOf(),
                            isLoading = false,
                            error = null,
                        )
                    }
                    serverId?.let { runCatching { loadServerName(it) } }
                    runCatching { loadOfflineLibrarySections() }
                        .onFailure { Timber.w(it, "loadOfflineLibrarySections failed in SERVER_NEEDS_AUTH") }
                    loadNetworkShareSections()
                    try {
                        loadUniversalPluginItems()
                    } catch (e: Exception) {
                        Timber.w(e, "loadUniversalPluginItems failed in SERVER_NEEDS_AUTH")
                    }
                    return@launch
                }
                SessionMode.SERVER_AUTHENTICATED -> Unit
            }

            val serverId = session.activeServerId ?: appPreferences.getValue(appPreferences.currentServer)
            val currentUserId = session.activeUserId ?: jellyfinApi.userId
            val cached = homeStateCache.get(serverId, currentUserId)
            if (cached != null) {
                _state.emit(cached.copy(isLoading = false, error = null))
                if (!forceRefresh && homeStateCache.isFresh(serverId, currentUserId)) {
                    Timber.i("Serving fresh cached home")
                    // Still fetch plugins and MA items dynamically in background
                    try {
                        loadUniversalPluginItems()
                        cacheCurrentHome(serverId)
                    } catch (e: Exception) {
                        Timber.w(e, "loadUniversalPluginItems failed after first paint (cached)")
                    }
                    try {
                        loadMusicAssistantItems()
                        cacheCurrentHome(serverId)
                    } catch (e: Exception) {
                        Timber.w(e, "loadMusicAssistantItems failed after first paint (cached)")
                    }
                    loadNetworkShareSections()
                    cacheCurrentHome(serverId)
                    return@launch
                }
            } else {
                _state.emit(_state.value.copy(isLoading = true, error = null))
            }
            // Watchdog: a wedged HTTP/2 connection pool can leave SDK calls
            // looping through retries far longer than any single per-request
            // timeout. Cap the entire load so the UI never gets stuck in an
            // endless "Loading your room" state.
            val completed = withTimeoutOrNull(LOAD_TIMEOUT_MS) {
                try {
                    serverId?.let { loadServerName(it) }

                    val isOffline = connectionMonitor.shouldUseOfflineRepository()
                    loadAboveTheFoldFeed(isOffline = isOffline)
                    if (isOffline) {
                        _state.update {
                            it.copy(
                                suggestionsSection = null,
                                views = persistentListOf(),
                                libraries = persistentListOf(),
                            )
                        }
                        loadOfflineLibrarySections()
                        _state.emit(_state.value.copy(isLoading = false))
                        loadNetworkShareSections()
                        // Music Assistant is independent of Jellyfin connectivity: when the
                        // Jellyfin server is unreachable but MA is reachable (LAN, or off-LAN
                        // over the WebRTC ma-api channel), still populate the MA home rows.
                        try {
                            loadMusicAssistantItems()
                        } catch (e: Exception) {
                            Timber.w(e, "loadMusicAssistantItems failed in offline mode")
                        }
                        cacheCurrentHome(serverId)
                    } else {
                        // Resolve the main loading spinner as soon as the above-the-fold
                        // content (up next / suggestions) is in. loadViews()
                        // does N+1 API calls (one per library for latest media) and was
                        // blocking first paint by 200-500ms on slow TV connections.
                        // Universal plugins can be much slower, especially signed-in
                        // web feeds, so they also refresh after first paint.
                        _state.emit(_state.value.copy(isLoading = false))
                        cacheCurrentHome(serverId)
                        // Publish resume/next-up to Google TV's Watch Next row. No-op
                        // on non-TV devices, so unconditional here is fine. Fire after
                        // the sections are in _state so Watch Next mirrors what the
                        // user just saw on the home screen.
                        watchNextScheduler.syncNow(appContext)
                        try {
                            loadUniversalPluginItems()
                            cacheCurrentHome(serverId)
                        } catch (e: Exception) {
                            Timber.w(e, "loadUniversalPluginItems failed after first paint")
                        }
                        try {
                            loadMusicAssistantItems()
                            cacheCurrentHome(serverId)
                        } catch (e: Exception) {
                            Timber.w(e, "loadMusicAssistantItems failed after first paint")
                        }
                        // Before loadViews: the library inventory is a single call and
                        // the TV/Beam library pickers are blocked on it, whereas
                        // loadViews is N+1 and may be switched off entirely.
                        try {
                            loadLibraries()
                            cacheCurrentHome(serverId)
                        } catch (e: Exception) {
                            Timber.w(e, "loadLibraries failed after first paint")
                        }
                        try {
                            loadViews()
                            cacheCurrentHome(serverId)
                        } catch (e: Exception) {
                            Timber.w(e, "loadViews failed after first paint")
                        }
                        loadNetworkShareSections()
                        cacheCurrentHome(serverId)

                        if (!connectionMonitor.state.value.serverAccessible) {
                            loadOfflineLibrarySections()
                        } else {
                            _state.update { it.copy(offlineLibrarySections = persistentListOf()) }
                        }
                        cacheCurrentHome(serverId)
                    }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Timber.w(e, "loadData failed; attempting offline fallback")
                    // Mark the server inaccessible if the failure looks network-shaped.
                    // This ensures the status card surfaces a "Reconnect" affordance
                    // even when the exception slipped past SmartJellyfinRepository's
                    // own runWithFallback (e.g. unexpected exception types, partial
                    // failures of the offline impl during a fallback).
                    if (connectionMonitor.isConnectionFailure(e)) {
                        connectionMonitor.markServerInaccessible(expectedEpoch)
                    }
                    // Always try to populate downloaded content. Without this, a
                    // partial-failure online attempt leaves the home screen empty
                    // even though we have local content the user could watch right
                    // now. Wrapped in its own try/catch so a broken offline DB
                    // doesn't mask the original error.
                    runCatching { loadOfflineLibrarySections() }
                        .onFailure { Timber.w(it, "offline fallback also failed") }
                    runCatching { loadNetworkShareSections() }
                        .onFailure { Timber.w(it, "network share fallback also failed") }
                    val fallback = homeStateCache.get(serverId, currentUserId)
                    val fallbackState = fallback?.copy(networkShareSections = _state.value.networkShareSections)
                    _state.emit(
                        (fallbackState ?: _state.value).copy(
                            error = HomeLoadError(e.message ?: "Failed to load home content."),
                            isLoading = false,
                        )
                    )
                }
                Unit
            }
            if (completed == null) {
                Timber.w("loadData watchdog tripped after %d ms; aborting load", LOAD_TIMEOUT_MS)
                connectionMonitor.markServerInaccessible(expectedEpoch)
                runCatching { loadOfflineLibrarySections() }
                    .onFailure { Timber.w(it, "offline fallback after watchdog failed") }
                runCatching { loadNetworkShareSections() }
                    .onFailure { Timber.w(it, "network share fallback after watchdog failed") }
                val fallback = homeStateCache.get(serverId, currentUserId)
                val fallbackState = fallback?.copy(networkShareSections = _state.value.networkShareSections)
                _state.emit(
                    (fallbackState ?: _state.value).copy(
                        error = HomeLoadError("Server didn't respond. Pull to retry."),
                        isLoading = false,
                    )
                )
            }
        }
    }

    private suspend fun loadServerName(serverId: String) {
        val server = database.get(serverId)
        if (server != null) {
            _state.emit(_state.value.copy(server = server))
        }
    }

    private suspend fun loadAboveTheFoldFeed(isOffline: Boolean) {
        val startNs = System.nanoTime()
        val upNextVisible = homeRowPreferences.isVisible(HomeRowIds.UP_NEXT)
        val suggestionsVisible = !isOffline && homeRowPreferences.isVisible(HomeRowIds.SUGGESTIONS)

        var resumeResult: Result<List<SpatialFinItem>>? = null
        var nextUpResult: Result<List<SpatialFinEpisode>>? = null
        var suggestionsResult: Result<List<SpatialFinItem>>? = null

        supervisorScope {
            val resumeDeferred =
                if (upNextVisible) {
                    async { runCatching { repository.getResumeItems() } }
                } else {
                    null
                }
            val nextUpDeferred =
                if (upNextVisible) {
                    async { runCatching { repository.getNextUp() } }
                } else {
                    null
                }
            val suggestionsDeferred =
                if (suggestionsVisible) {
                    async { runCatching { repository.getSuggestions() } }
                } else {
                    null
                }

            resumeResult = resumeDeferred?.await()
            nextUpResult = nextUpDeferred?.await()
            suggestionsResult = suggestionsDeferred?.await()
        }

        // Propagate coroutine cancellation cleanly.
        listOfNotNull(resumeResult, nextUpResult, suggestionsResult).forEach { result ->
            result.exceptionOrNull()?.let { error ->
                if (error is CancellationException) throw error
            }
        }

        val attempted = listOfNotNull(resumeResult, nextUpResult, suggestionsResult)
        if (!isOffline && attempted.isNotEmpty() && attempted.all { it.isFailure }) {
            throw attempted.first().exceptionOrNull()!!
        }

        val resumeItems = resumeResult?.getOrElse { error ->
            Timber.tag("HomeFeed").w(error, "getResumeItems failed")
            emptyList()
        }.orEmpty()
        val nextUpItems = nextUpResult?.getOrElse { error ->
            Timber.tag("HomeFeed").w(error, "getNextUp failed")
            emptyList()
        }.orEmpty()
        val suggestionItems = suggestionsResult?.getOrElse { error ->
            Timber.tag("HomeFeed").w(error, "getSuggestions failed")
            emptyList()
        }.orEmpty()

        val mergedUpNext =
            if (upNextVisible) mergeUpNextItems(resumeItems, nextUpItems) else emptyList()

        val upNextSection =
            if (mergedUpNext.isEmpty()) {
                null
            } else {
                HomeItem.Section(
                    HomeSection(
                        id = uuidUpNext,
                        name = uiTextUpNext,
                        items = mergedUpNext,
                        rowId = HomeRowIds.UP_NEXT,
                    )
                )
            }

        val suggestionsSection =
            if (!suggestionsVisible || suggestionItems.isEmpty()) {
                null
            } else {
                HomeItem.Suggestions(id = uuidSuggestions, items = suggestionItems)
            }

        _state.update { current ->
            current.copy(
                upNextSection = upNextSection,
                suggestionsSection = suggestionsSection,
            )
        }

        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        Timber.tag("HomeFeed")
            .i(
                "Loaded above-the-fold feed in %dms (offline=%s, upNext=%d, suggestions=%d, resumeOk=%s, nextUpOk=%s, suggestionsOk=%s)",
                elapsedMs,
                isOffline,
                mergedUpNext.size,
                suggestionItems.size,
                resumeResult?.isSuccess ?: "skipped",
                nextUpResult?.isSuccess ?: "skipped",
                suggestionsResult?.isSuccess ?: "skipped",
            )
    }

    /**
     * The server's library inventory, deliberately independent of `homeLatest` and of
     * whether a library has anything recent in it. [loadViews] answers "what is new",
     * this answers "what exists" — the TV and Beam library pickers need the latter.
     */
    private suspend fun loadLibraries() {
        Timber.i("Loading libraries")
        _state.update { it.copy(libraries = repository.getLibraries().toImmutableList()) }
    }

    private suspend fun loadViews() {
        Timber.i("Loading views")
        val items =
            if (homeRowPreferences.isVisible(HomeRowIds.ALL_LATEST)) {
                repository
                    .getUserViews()
                    .filter { view ->
                        CollectionType.fromString(view.collectionType?.serialName) in
                            CollectionType.supported
                    }
                    .map { view -> view to repository.getLatestMedia(view.id) }
                    .filter { (_, latest) -> latest.isNotEmpty() }
                    .map { (view, latest) -> view.toView(latest) }
                    .map { HomeItem.ViewItem(it) }
            } else {
                emptyList()
            }

        _state.emit(_state.value.copy(views = items.toImmutableList()))
    }

    private suspend fun loadOfflineLibrarySections() {
        Timber.i("Loading offline library sections")
        val downloadedItems = repository.getDownloads()
        val favoriteItems =
            repository
                .getFavoriteItems()
                .filter { it is SpatialFinShow || it.isDownloaded() }
        val sections = buildList {
            if (favoriteItems.isNotEmpty()) {
                add(
                    HomeItem.Section(
                        HomeSection(
                            id = uuidOfflineFavorites,
                            name = uiTextOfflineFavorites,
                            items = favoriteItems,
                            rowId = HomeRowIds.offline("favorites"),
                        )
                    )
                )
            }
            downloadedItems
                .filterIsInstance<SpatialFinMovie>()
                .filter { it.isDownloaded() }
                .takeIf { it.isNotEmpty() }
                ?.let {
                    add(
                        HomeItem.Section(
                            HomeSection(
                                id = uuidOfflineMovies,
                                name = uiTextOfflineMovies,
                                items = it,
                                rowId = HomeRowIds.offline("movies"),
                            )
                        )
                    )
                }
            downloadedItems
                .filterIsInstance<SpatialFinShow>()
                .takeIf { it.isNotEmpty() }
                ?.let {
                    add(
                        HomeItem.Section(
                            HomeSection(
                                id = uuidOfflineShows,
                                name = uiTextOfflineShows,
                                items = it,
                                rowId = HomeRowIds.offline("shows"),
                            )
                        )
                    )
                }
        }
        _state.update { it.copy(offlineLibrarySections = sections.toImmutableList()) }
    }

    private fun observeConnectionState() {
        viewModelScope.launch {
            var previousState = connectionMonitor.state.value
            connectionMonitor.state.collect { connectionState ->
                _state.update {
                    it.copy(
                        isOfflineMode = connectionState.effectiveOfflineMode,
                        isConnectionDegraded = connectionState.isDegradedMode,
                        manualOfflineMode = connectionState.manualOfflineMode,
                    )
                }
                val shouldReload =
                    previousState.effectiveOfflineMode != connectionState.effectiveOfflineMode ||
                        (!previousState.serverAccessible && connectionState.serverAccessible)
                previousState = connectionState
                // Loop guard: if the probe is flapping while a previous load is
                // still in flight, stacking another loadData() makes the home
                // banner blink and races the offline fallback against itself.
                // The outstanding load already covers the latest state.
                if (shouldReload &&
                    hasLoadedData &&
                    !_state.value.isLoading &&
                    sessionActivationCoordinator.sessionState.value.sessionMode == SessionMode.SERVER_AUTHENTICATED
                ) {
                    loadData()
                }
            }
        }
    }

    private fun observeSyncStatus() {
        viewModelScope.launch {
            offlineSyncStatusMonitor.state.collect { syncStatus ->
                _state.update { it.copy(syncStatus = syncStatus) }
            }
        }
    }

    private fun observeRealtimeEvents() {
        viewModelScope.launch {
            repository.observeRealtimeEvents()
                .debounce(300)
                .collect {
                    if (hasLoadedData &&
                        !_state.value.isLoading &&
                        sessionActivationCoordinator.sessionState.value.sessionMode == SessionMode.SERVER_AUTHENTICATED
                    ) {
                        loadData()
                    }
                }
        }
    }

    private fun observeSessionState() {
        viewModelScope.launch {
            var lastKey: QuadrupleKey? = null
            sessionActivationCoordinator.sessionState
                .filter { !it.isLoading }
                .collect { session ->
                    val key = QuadrupleKey(
                        session.sessionMode,
                        session.activeServerId,
                        session.activeUserId,
                        session.sessionEpoch,
                    )
                    val changed = lastKey != null && lastKey != key
                    lastKey = key
                    if (changed && hasLoadedData) {
                        loadData(forceRefresh = true)
                    }
                }
        }
    }

    private data class QuadrupleKey(
        val mode: SessionMode,
        val serverId: String?,
        val userId: UUID?,
        val epoch: Long,
    )

    private fun observeNetworkShareChanges() {
        viewModelScope.launch {
            combine(
                database.observeNetworkShareCount(),
                database.observeNetworkVideoCount(),
            ) { shares, videos -> shares to videos }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    if (hasLoadedData) {
                        loadNetworkShareSections()
                    }
                }
        }
    }

    /** Moves a home row one slot up or down and persists the new order. */
    fun moveRow(rowId: String, currentOrder: List<String>, up: Boolean) {
        homeRowPreferences.move(rowId, currentOrder, up)
    }

    /** Shows or hides a home row, persisting through to the preference that owns it. */
    fun setRowVisible(rowId: String, visible: Boolean) {
        homeRowPreferences.setVisible(rowId, visible)
        // Re-enabling a row whose fetch is gated on its preference (suggestions,
        // continue watching, next up, latest) needs the data pulled back in; the
        // shared-preference listener above takes care of that.
    }

    fun onAction(action: HomeAction) {
        when (action) {
            is HomeAction.OnRetryClick, is HomeAction.OnReconnectClick -> {
                if (action is HomeAction.OnReconnectClick) {
                    connectionMonitor.reconnect()
                } else {
                    connectionMonitor.triggerRefresh()
                }
                loadData(forceRefresh = true)
            }
            else -> Unit
        }
    }

    private suspend fun loadUniversalPluginItems() {
        withContext(Dispatchers.Default) {
            try {
                val accumulated = LinkedHashMap<String, HomeItem.Section>()
                pluginContentRepository.getHomeByPlugin().collect { emission ->
                    val items = emission.page.items.map { it.toSpatialFinItem() }
                    if (items.isNotEmpty()) {
                        val rowKey = "${emission.pluginId}:${emission.row.id}"
                        accumulated[rowKey] = HomeItem.Section(
                            dev.jdtech.jellyfin.models.HomeSection(
                                id = UUID.nameUUIDFromBytes("universal:$rowKey".toByteArray()),
                                name = UiText.DynamicString(emission.row.name.ifBlank { emission.pluginName }),
                                items = items,
                                rowId = HomeRowIds.plugin(emission.pluginId, emission.row.id),
                            ),
                        )
                        _state.update {
                            it.copy(universalPluginSections = accumulated.values.toImmutableList())
                        }
                    }
                }
                if (accumulated.isEmpty()) {
                    _state.update { it.copy(universalPluginSections = persistentListOf()) }
                }
            } catch (e: Exception) {
                Timber.e(e, "Error loading plugin contents")
            }
        }
    }

    private suspend fun loadMusicAssistantItems() {
        withContext(Dispatchers.Default) {
            if (!SessionNavigationPolicy.isMaOverlayAllowed(sessionActivationCoordinator.sessionState.value.sessionMode)) {
                _state.update { it.copy(musicAssistantSections = persistentListOf()) }
                return@withContext
            }
            try {
                val sections = mutableListOf<HomeItem.Section>()
                if (appPreferences.sharedPreferences.getBoolean("home_ma_recently_played", true)) {
                    val recentlyPlayed = musicAssistantRepository.getRecentlyPlayed()
                    if (recentlyPlayed.isNotEmpty()) {
                        sections.add(
                            HomeItem.Section(
                                dev.jdtech.jellyfin.models.HomeSection(
                                    id = UUID.nameUUIDFromBytes("ma:recently_played".toByteArray()),
                                    name = UiText.DynamicString("Recently Played (Music Assistant)"),
                                    items = recentlyPlayed,
                                    rowId = HomeRowIds.musicAssistant("recently_played"),
                                )
                            )
                        )
                    }
                }
                if (appPreferences.sharedPreferences.getBoolean("home_ma_favorites", true)) {
                    val favorites = musicAssistantRepository.getFavorites()
                    if (favorites.isNotEmpty()) {
                        sections.add(
                            HomeItem.Section(
                                dev.jdtech.jellyfin.models.HomeSection(
                                    id = UUID.nameUUIDFromBytes("ma:favorites".toByteArray()),
                                    name = UiText.DynamicString("Favorites (Music Assistant)"),
                                    items = favorites,
                                    rowId = HomeRowIds.musicAssistant("favorites"),
                                )
                            )
                        )
                    }
                }
                if (appPreferences.sharedPreferences.getBoolean("home_ma_playlists", true)) {
                    val playlists = musicAssistantRepository.getPlaylists()
                    if (playlists.isNotEmpty()) {
                        sections.add(
                            HomeItem.Section(
                                dev.jdtech.jellyfin.models.HomeSection(
                                    id = UUID.nameUUIDFromBytes("ma:playlists".toByteArray()),
                                    name = UiText.DynamicString("Playlists (Music Assistant)"),
                                    items = playlists,
                                    rowId = HomeRowIds.musicAssistant("playlists"),
                                )
                            )
                        )
                    }
                }
                // Recommendations are a separate request to MA's recommendations
                // engine; surfaced as the third MA row so the user sees fresh
                // suggestions next to recently-played and their saved playlists.
                if (appPreferences.sharedPreferences.getBoolean("home_ma_recommendations", true)) {
                    val recommendations = musicAssistantRepository.getRecommendations()
                    if (recommendations.isNotEmpty()) {
                        sections.add(
                            HomeItem.Section(
                                dev.jdtech.jellyfin.models.HomeSection(
                                    id = UUID.nameUUIDFromBytes("ma:recommendations".toByteArray()),
                                    name = UiText.DynamicString("Recommended for you (Music Assistant)"),
                                    items = recommendations,
                                    rowId = HomeRowIds.musicAssistant("recommendations"),
                                )
                            )
                        )
                    }
                }
                // Audiobooks — only present when the server has an audiobook
                // provider; the fetch returns empty otherwise and the row is
                // skipped. Off by default would hide a feature the user enabled
                // server-side, so default true and let them disable it.
                if (appPreferences.sharedPreferences.getBoolean("home_ma_audiobooks", true)) {
                    val audiobooks = musicAssistantRepository.getAudiobooks()
                    if (audiobooks.isNotEmpty()) {
                        sections.add(
                            HomeItem.Section(
                                dev.jdtech.jellyfin.models.HomeSection(
                                    id = UUID.nameUUIDFromBytes("ma:audiobooks".toByteArray()),
                                    name = UiText.DynamicString("Audiobooks (Music Assistant)"),
                                    items = audiobooks,
                                    rowId = HomeRowIds.musicAssistant("audiobooks"),
                                )
                            )
                        )
                    }
                }
                if (appPreferences.sharedPreferences.getBoolean("home_ma_radio", true)) {
                    val radios = musicAssistantRepository.getRadios()
                    if (radios.isNotEmpty()) {
                        sections.add(
                            HomeItem.Section(
                                dev.jdtech.jellyfin.models.HomeSection(
                                    id = UUID.nameUUIDFromBytes("ma:radio".toByteArray()),
                                    name = UiText.DynamicString("Radio (Music Assistant)"),
                                    items = radios,
                                    rowId = HomeRowIds.musicAssistant("radio"),
                                )
                            )
                        )
                    }
                }
                if (appPreferences.sharedPreferences.getBoolean("home_ma_podcasts", true)) {
                    val podcasts = musicAssistantRepository.getPodcasts()
                    if (podcasts.isNotEmpty()) {
                        sections.add(
                            HomeItem.Section(
                                dev.jdtech.jellyfin.models.HomeSection(
                                    id = UUID.nameUUIDFromBytes("ma:podcasts".toByteArray()),
                                    name = UiText.DynamicString("Podcasts (Music Assistant)"),
                                    items = podcasts,
                                    rowId = HomeRowIds.musicAssistant("podcasts"),
                                )
                            )
                        )
                    }
                }
                _state.update {
                    it.copy(musicAssistantSections = sections.toImmutableList())
                }
            } catch (e: Exception) {
                Timber.w(e, "Error loading music assistant items")
            }
        }
    }

    /**
     * Surface configured network shares (SMB/NFS) as home rows. The data is
     * device-local (Room), independent of the Jellyfin connection, so this runs
     * in both the online and offline paths.
     */
    private suspend fun loadNetworkShareSections() {
        withContext(Dispatchers.IO) {
            try {
                val sections = networkMediaRepository.getShares().mapNotNull { share ->
                    if (!appPreferences.isNetworkShareHomeVisible(share.id)) {
                        return@mapNotNull null
                    }
                    val videos = networkMediaRepository.getVideosByShare(share.id)
                        .distinctBy { it.networkVideoId }
                    HomeItem.NetworkShareSection(
                        shareId = share.id,
                        homeSection = HomeSection(
                            id = UUID.nameUUIDFromBytes("network-share:${share.id}".toByteArray()),
                            name = UiText.DynamicString(share.displayName ?: share.shareName),
                            items = videos,
                        ),
                    )
                }
                _state.update { it.copy(networkShareSections = sections.toImmutableList()) }
            } catch (e: Exception) {
                Timber.w(e, "Error loading network share sections")
            }
        }
    }

    private fun cacheCurrentHome(serverId: String?) {
        homeStateCache.put(
            serverId = serverId,
            userId = jellyfinApi.userId,
            state = _state.value.copy(isLoading = false, error = null),
        )
    }

    private companion object {
        // Generous upper bound for a full home load (resume + next-up +
        // suggestions + N library "latest" calls). Sized well above any
        // legitimate slow LAN load yet small enough that a wedged HTTP/2
        // pool is unstuck in under two minutes without user intervention.
        const val LOAD_TIMEOUT_MS = 90_000L
    }
}
