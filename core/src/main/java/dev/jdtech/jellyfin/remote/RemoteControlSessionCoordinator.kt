package dev.jdtech.jellyfin.remote

import android.os.SystemClock
import dev.jdtech.jellyfin.core.util.XrPlayerSessionCoordinator
import dev.jdtech.jellyfin.models.SpatialFinChapter
import dev.jdtech.jellyfin.models.SpatialFinMediaStream
import dev.jdtech.jellyfin.models.toSpatialFinChapters
import dev.jdtech.jellyfin.models.toSpatialFinMediaStream
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.session.SessionActivationCoordinator
import dev.jdtech.jellyfin.session.SessionMode
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.spatialfin.unified.applock.AppLockManager
import dev.spatialfin.unified.applock.AppLockObserver
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.sockets.SocketApiState
import org.jellyfin.sdk.model.api.GeneralCommandType
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.api.PlaystateCommand
import org.jellyfin.sdk.model.api.SessionInfoDto
import timber.log.Timber

@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
@Singleton
class RemoteControlSessionCoordinator @Inject constructor(
    private val repository: JellyfinRepository,
    private val sessionActivationCoordinator: SessionActivationCoordinator,
    private val appLockObserver: AppLockObserver,
    private val appPreferences: AppPreferences,
    private val xrPlayerSessionCoordinator: XrPlayerSessionCoordinator,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val foregroundSource = MutableStateFlow<StateFlow<Boolean>>(MutableStateFlow(false))
    val isForeground: StateFlow<Boolean> = foregroundSource
        .flatMapLatest { it }
        .stateIn(scope, SharingStarted.Eagerly, false)

    private val _isPhoneServiceRunning = MutableStateFlow(false)
    val isPhoneServiceRunning: StateFlow<Boolean> = _isPhoneServiceRunning.asStateFlow()

    private val _isWebSocketDisconnected = MutableStateFlow(false)
    val isWebSocketDisconnected: StateFlow<Boolean> = _isWebSocketDisconnected.asStateFlow()

    private val policyRefreshTrigger = MutableStateFlow(0L)
    private val manualSessionRefreshTrigger = MutableStateFlow(0L)

    private val selectedSessionId = MutableStateFlow<String?>(null)
    private val rawSessions = MutableStateFlow<List<SessionInfoDto>>(emptyList())
    private val latestWsFrameEpoch = AtomicLong(0L)
    private var lastLoggedFilterSummary: String? = null

    private val _bannerState = MutableStateFlow(RemoteBannerState())
    val bannerState: StateFlow<RemoteBannerState> = _bannerState.asStateFlow()

    private val _playbackClockState = MutableStateFlow<RemotePlaybackClockState?>(null)
    val playbackClockState: StateFlow<RemotePlaybackClockState?> = _playbackClockState.asStateFlow()

    private val _ownUserPlaybackClockState = MutableStateFlow<RemotePlaybackClockState?>(null)
    val ownUserPlaybackClockState: StateFlow<RemotePlaybackClockState?> = _ownUserPlaybackClockState.asStateFlow()

    private val _commandFeedback = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val commandFeedback: SharedFlow<String> = _commandFeedback.asSharedFlow()

    private data class SeekRequest(val sessionId: String, val positionTicks: Long)
    private data class VolumeRequest(val sessionId: String, val volumePercent: Int)

    private val seekRequests = MutableSharedFlow<SeekRequest>(extraBufferCapacity = 16)
    private val volumeRequests = MutableSharedFlow<VolumeRequest>(extraBufferCapacity = 16)

    val baseUrl: String get() = repository.getBaseUrl()
    val accessToken: String? get() = repository.getAccessToken()

    val allowOtherUsersPref: StateFlow<Boolean> = appPreferences
        .observe(appPreferences.remoteControlOtherUsers)
        .stateIn(scope, SharingStarted.Eagerly, appPreferences.getValue(appPreferences.remoteControlOtherUsers))

    /**
     * 3-state Jellyfin server policy for the active user:
     * - `true`: administrator or `enableRemoteControlOfOtherUsers == true`
     * - `false`: explicitly denied by server
     * - `null`: offline, unauthenticated, or policy fetch failed (fail-closed for filtering)
     */
    val canControlOtherUsers: StateFlow<Boolean?> = combine(
        sessionActivationCoordinator.sessionState
            .map { Triple(it.sessionMode, it.activeServerId, it.activeUserId to it.connectionEpoch) }
            .distinctUntilChanged(),
        appLockObserver.lockState.map { it == AppLockManager.LockState.LOCKED }.distinctUntilChanged(),
        policyRefreshTrigger,
    ) { sessionKey, locked, _ -> Triple(sessionKey, locked, Unit) }
        .mapLatest { (sessionKey, locked, _) ->
            val (mode, serverId, userAndEpoch) = sessionKey
            val (activeUserId, _) = userAndEpoch
            if (locked || mode != SessionMode.SERVER_AUTHENTICATED || serverId == null || activeUserId == null) {
                null
            } else {
                repository.getCurrentUserPolicy()
            }
        }
        .stateIn(scope, SharingStarted.Eagerly, null)

    val effectiveAllowOtherUsers: StateFlow<Boolean> = combine(
        allowOtherUsersPref,
        canControlOtherUsers,
    ) { pref, policy -> pref && policy == true }
        .stateIn(scope, SharingStarted.Eagerly, false)

    val activeRemoteSessions: StateFlow<List<SessionInfoDto>> = combine(
        rawSessions,
        sessionActivationCoordinator.sessionState,
        appLockObserver.lockState,
        allowOtherUsersPref,
        canControlOtherUsers,
    ) { sessions, sessionState, lockState, allowOtherPref, serverPolicy ->
        if (lockState == AppLockManager.LockState.LOCKED ||
            sessionState.sessionMode != SessionMode.SERVER_AUTHENTICATED ||
            sessionState.activeUserId == null
        ) {
            return@combine emptyList()
        }
        val result = RemoteSessionFilterPolicy.filterAndSort(
            sessions = sessions,
            activeUserId = sessionState.activeUserId,
            ownDeviceId = repository.getDeviceId(),
            allowOtherUsers = allowOtherPref,
            serverPolicyAllowsOtherUsers = serverPolicy == true,
        )
        val deviceNames = result.sessions.map { it.deviceName ?: it.client ?: it.id.orEmpty() }
        val summary =
            "raw=${sessions.size}, eligible=${result.sessions.size}, devices=$deviceNames, " +
                "allowPref=$allowOtherPref, serverPolicy=$serverPolicy, drops=${result.dropCounts}"
        if (summary != lastLoggedFilterSummary) {
            lastLoggedFilterSummary = summary
            Timber.tag(TAG).d("Remote session filter transition: %s", summary)
        }
        result.sessions
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    val activeRemoteSession: StateFlow<SessionInfoDto?> = combine(
        activeRemoteSessions,
        selectedSessionId,
        sessionActivationCoordinator.sessionState.map { it.activeUserId }.distinctUntilChanged(),
    ) { sessions, selectedId, activeUserId ->
        RemoteSessionFilterPolicy.resolveSelectedSession(
            filtered = sessions,
            previouslySelectedId = selectedId,
            activeUserId = activeUserId,
        )
    }.stateIn(scope, SharingStarted.Eagerly, null)

    /** All eligible own-user sessions, used by the Phone notification switcher. */
    val ownUserRemoteSessions: StateFlow<List<SessionInfoDto>> = combine(
        activeRemoteSessions,
        sessionActivationCoordinator.sessionState.map { it.activeUserId }.distinctUntilChanged(),
    ) { sessions, activeUserId ->
        sessions.filter { RemoteSessionFilterPolicy.isOwnUserSession(it, activeUserId) }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** Own-user session only, used by the Phone lock-screen MediaSessionService. */
    val ownUserRemoteSession: StateFlow<SessionInfoDto?> = combine(
        ownUserRemoteSessions,
        selectedSessionId,
        sessionActivationCoordinator.sessionState.map { it.activeUserId }.distinctUntilChanged(),
    ) { ownSessions, selectedId, activeUserId ->
        RemoteSessionFilterPolicy.resolveSelectedSession(
            filtered = ownSessions,
            previouslySelectedId = selectedId,
            activeUserId = activeUserId,
        )
    }.stateIn(scope, SharingStarted.Eagerly, null)

    val isSheetOpen: StateFlow<Boolean> = bannerState
        .map { it.isSheetOpen }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, false)

    val bannerMode: StateFlow<RemoteBannerMode> = combine(
        bannerState,
        sessionActivationCoordinator.sessionState.map { it.sessionMode == SessionMode.SERVER_AUTHENTICATED }.distinctUntilChanged(),
        activeRemoteSessions.map { it.size }.distinctUntilChanged(),
        activeRemoteSession.map { it != null }.distinctUntilChanged(),
    ) { state, isAuthenticated, count, hasBound ->
        state.resolveMode(
            isAuthenticated = isAuthenticated,
            availableSessionCount = count,
            hasBoundSession = hasBound,
        )
    }.stateIn(scope, SharingStarted.Eagerly, RemoteBannerMode.HIDDEN)

    /** Demand-gated to SHEET_OPEN and deduplicated by (sessionId, itemId, mediaSourceId). */
    val activeMediaStreams: StateFlow<List<SpatialFinMediaStream>> = combine(
        isSheetOpen,
        activeRemoteSession,
    ) { sheetOpen, session -> if (sheetOpen) session else null }
        .distinctUntilChangedBy { session ->
            session?.let { Triple(it.id, it.nowPlayingItem?.id, it.playState?.mediaSourceId) }
        }
        .mapLatest { session ->
            val nowPlaying = session?.nowPlayingItem ?: return@mapLatest emptyList()
            val sessionStreams = nowPlaying.mediaStreams
                .orEmpty()
                .map { it.toSpatialFinMediaStream(repository) }
                .filterSelectableRemoteStreams()
            if (sessionStreams.isNotEmpty()) return@mapLatest sessionStreams

            try {
                val mediaSourceId = session.playState?.mediaSourceId
                val sources = repository.getMediaSources(nowPlaying.id)
                val selectedSource = mediaSourceId
                    ?.let { sourceId -> sources.firstOrNull { it.id == sourceId } }
                    ?: sources.firstOrNull()
                selectedSource?.mediaStreams.orEmpty().filterSelectableRemoteStreams()
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed to fetch remote media streams for item %s", nowPlaying.id)
                emptyList()
            }
        }
        .stateIn(scope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Demand-gated to SHEET_OPEN and deduplicated by (sessionId, itemId). */
    val activeChapters: StateFlow<List<SpatialFinChapter>> = combine(
        isSheetOpen,
        activeRemoteSession,
    ) { sheetOpen, session -> if (sheetOpen) session else null }
        .distinctUntilChangedBy { session ->
            session?.let { it.id to it.nowPlayingItem?.id }
        }
        .mapLatest { session ->
            val nowPlaying = session?.nowPlayingItem ?: return@mapLatest emptyList()
            val sessionChapters = nowPlaying.toSpatialFinChapters(repository, nowPlaying.id)
            if (sessionChapters.isNotEmpty()) return@mapLatest sessionChapters

            try {
                repository.getItem(nowPlaying.id)?.chapters.orEmpty()
            } catch (e: Exception) {
                Timber.tag(TAG).d(e, "Failed to fetch remote chapters for item %s", nowPlaying.id)
                emptyList()
            }
        }
        .stateIn(scope, SharingStarted.WhileSubscribed(5_000), emptyList())

    init {
        observeUserIdentityResets()
        observeDemandDrivenSessions()
        observeClockReconciliation()
        observeCoalescedCommands()
    }

    fun bindForegroundState(foregroundFlow: StateFlow<Boolean>) {
        foregroundSource.value = foregroundFlow
    }

    fun setPhoneServiceRunning(running: Boolean) {
        _isPhoneServiceRunning.value = running
    }

    fun isOwnUser(session: SessionInfoDto): Boolean =
        RemoteSessionFilterPolicy.isOwnUserSession(
            session = session,
            activeUserId = sessionActivationCoordinator.sessionState.value.activeUserId,
        )

    fun selectRemoteSession(sessionId: String) {
        selectedSessionId.value = sessionId
    }

    /**
     * Cycles the selected remote target to the next active own-user session, wrapping around.
     * Used by the Phone notification / lock-screen Switch Device button.
     */
    fun cycleOwnUserRemoteSession(): SessionInfoDto? {
        val sessions = ownUserRemoteSessions.value
        val next = RemoteSessionFilterPolicy.cycleNextSession(
            sessions = sessions,
            currentSessionId = ownUserRemoteSession.value?.id,
        ) ?: return null
        next.id?.let { nextId ->
            selectedSessionId.value = nextId
            Timber.tag(TAG).d(
                "Cycled own-user remote session -> %s (%s)",
                redactedSessionId(nextId),
                next.deviceName ?: next.client ?: "SpatialFin",
            )
        }
        return next
    }

    fun refreshSessions() {
        manualSessionRefreshTrigger.update { it + 1L }
    }

    fun collapseBanner() {
        _bannerState.update { it.collapse() }
    }

    fun expandBanner() {
        _bannerState.update { it.expandBanner() }
    }

    fun activateCollapsedPill() {
        val hasBound = activeRemoteSession.value != null
        _bannerState.update { it.activateCollapsedPill(hasBoundSession = hasBound) }
    }

    fun openSheet(sessionId: String? = null) {
        if (!sessionId.isNullOrBlank()) {
            selectedSessionId.value = sessionId
        }
        refreshSessions()
        _bannerState.update { it.openSheet() }
    }

    fun closeSheet() {
        _bannerState.update { it.closeSheet() }
    }

    fun togglePlayPause(sessionId: String) {
        val currentClock = _playbackClockState.value
        val currentlyPaused = if (currentClock != null && currentClock.sessionId == sessionId) {
            currentClock.isPaused
        } else {
            activeRemoteSession.value?.playState?.isPaused == true
        }
        setPlayWhenReady(sessionId, playWhenReady = currentlyPaused)
    }

    fun setPlayWhenReady(sessionId: String, playWhenReady: Boolean) {
        val targetPaused = !playWhenReady
        val now = SystemClock.elapsedRealtime()
        updateClocksForSession(sessionId) { current ->
            RemotePlaybackClock.applyOptimisticPlayPause(current, targetPaused, now)
        }
        val command = if (playWhenReady) PlaystateCommand.UNPAUSE else PlaystateCommand.PAUSE
        dispatchPlaystateCommand(sessionId, command)
    }

    fun sendPlaystateCommand(sessionId: String, command: PlaystateCommand) {
        when (command) {
            PlaystateCommand.PLAY_PAUSE -> togglePlayPause(sessionId)
            PlaystateCommand.PAUSE -> setPlayWhenReady(sessionId, playWhenReady = false)
            PlaystateCommand.UNPAUSE -> setPlayWhenReady(sessionId, playWhenReady = true)
            PlaystateCommand.NEXT_TRACK -> sendNextTrack(sessionId)
            else -> dispatchPlaystateCommand(sessionId, command)
        }
    }

    /** Sends `PLAY_NEXT` directly for compatibility with shipping SpatialFin receivers. */
    fun sendNextTrack(sessionId: String) {
        sendGeneralCommand(sessionId, GeneralCommandType.PLAY_NEXT, null)
    }

    fun sendPreviousTrack(sessionId: String) {
        dispatchPlaystateCommand(sessionId, PlaystateCommand.PREVIOUS_TRACK)
    }

    fun seekTo(sessionId: String, positionTicks: Long, immediate: Boolean = false) {
        val clampedTicks = positionTicks.coerceAtLeast(0L)
        val now = SystemClock.elapsedRealtime()
        updateClocksForSession(sessionId) { current ->
            RemotePlaybackClock.applyOptimisticSeek(
                current = current,
                targetPositionMs = clampedTicks / RemotePlaybackClock.TICKS_PER_MILLISECOND,
                nowElapsedMs = now,
            )
        }
        if (immediate) {
            dispatchSeek(sessionId, clampedTicks)
        } else {
            seekRequests.tryEmit(SeekRequest(sessionId, clampedTicks))
        }
    }

    fun seekBy(sessionId: String, deltaSeconds: Long) {
        val now = SystemClock.elapsedRealtime()
        val currentMs = currentClockForSession(sessionId)
            ?.currentPositionMs(now)
            ?: ((sessionById(sessionId)?.playState?.positionTicks ?: 0L) / RemotePlaybackClock.TICKS_PER_MILLISECOND)
        val targetMs = (currentMs + deltaSeconds * 1_000L).coerceAtLeast(0L)
        seekTo(sessionId, targetMs * RemotePlaybackClock.TICKS_PER_MILLISECOND, immediate = false)
    }

    fun setVolume(sessionId: String, volumePercent: Int, immediate: Boolean = false) {
        val clamped = volumePercent.coerceIn(0, 100)
        val now = SystemClock.elapsedRealtime()
        updateClocksForSession(sessionId) { current ->
            RemotePlaybackClock.applyOptimisticVolume(
                current = current,
                volumePercent = clamped,
                isMuted = clamped == 0,
                nowElapsedMs = now,
            )
        }
        if (immediate) {
            dispatchVolume(sessionId, clamped)
        } else {
            volumeRequests.tryEmit(VolumeRequest(sessionId, clamped))
        }
    }

    fun adjustVolumeBy(sessionId: String, deltaPercent: Int) {
        val currentVol = currentClockForSession(sessionId)?.volumePercent
            ?: (sessionById(sessionId)?.playState?.volumeLevel ?: 100)
        setVolume(sessionId, (currentVol + deltaPercent).coerceIn(0, 100), immediate = false)
    }

    fun toggleMute(sessionId: String) {
        val now = SystemClock.elapsedRealtime()
        updateClocksForSession(sessionId) { current ->
            RemotePlaybackClock.applyOptimisticVolume(
                current = current,
                volumePercent = current.volumePercent,
                isMuted = !current.isMuted,
                nowElapsedMs = now,
            )
        }
        sendGeneralCommand(sessionId, GeneralCommandType.TOGGLE_MUTE, null)
    }

    private fun currentClockForSession(sessionId: String): RemotePlaybackClockState? =
        _playbackClockState.value?.takeIf { it.sessionId == sessionId }
            ?: _ownUserPlaybackClockState.value?.takeIf { it.sessionId == sessionId }

    private fun sessionById(sessionId: String): SessionInfoDto? =
        activeRemoteSession.value?.takeIf { it.id == sessionId }
            ?: ownUserRemoteSession.value?.takeIf { it.id == sessionId }

    private inline fun updateClocksForSession(
        sessionId: String,
        transform: (RemotePlaybackClockState) -> RemotePlaybackClockState,
    ) {
        _playbackClockState.update { current ->
            if (current != null && current.sessionId == sessionId) transform(current) else current
        }
        _ownUserPlaybackClockState.update { current ->
            if (current != null && current.sessionId == sessionId) transform(current) else current
        }
    }

    fun sendGeneralCommand(
        sessionId: String,
        command: GeneralCommandType,
        args: Map<String, String>? = null,
    ) {
        scope.launch {
            val startMs = SystemClock.elapsedRealtime()
            runCatching { repository.sendGeneralCommand(sessionId, command, args) }
                .onSuccess {
                    Timber.tag(TAG).d(
                        "Remote general command %s -> session=%s ok (%dms)",
                        command.name,
                        redactedSessionId(sessionId),
                        SystemClock.elapsedRealtime() - startMs,
                    )
                }
                .onFailure { error ->
                    handleCommandFailure(sessionId, command.name, error, startMs)
                }
        }
    }

    private fun observeUserIdentityResets() {
        scope.launch {
            sessionActivationCoordinator.sessionState
                .map { Triple(it.sessionMode, it.activeServerId, it.activeUserId) }
                .distinctUntilChanged()
                .collect { (mode, _, _) ->
                    selectedSessionId.value = null
                    rawSessions.value = emptyList()
                    _playbackClockState.value = null
                    _ownUserPlaybackClockState.value = null
                    _isWebSocketDisconnected.value = false
                    _bannerState.value = RemoteBannerState.resetForUserChange()
                    if (mode != SessionMode.SERVER_AUTHENTICATED) {
                        lastLoggedFilterSummary = null
                    }
                }
        }
    }

    private fun observeDemandDrivenSessions() {
        scope.launch {
            combine(
                sessionActivationCoordinator.sessionState
                    .map { Triple(it.sessionMode, it.activeUserId, it.connectionEpoch) }
                    .distinctUntilChanged(),
                appLockObserver.lockState.map { it == AppLockManager.LockState.LOCKED }.distinctUntilChanged(),
                combine(
                    isForeground,
                    _isPhoneServiceRunning,
                    xrPlayerSessionCoordinator.hasActiveXrPlayer,
                ) { fg, svc, xrPlayerActive ->
                    // Yield the main-process Jellyfin WebSocket whenever `:xrplayer` is active so
                    // Jellyfin routes all Playstate/GeneralCommand messages to the `:xrplayer`
                    // process instead of the main process (same deviceId/token).
                    (fg || svc) && !xrPlayerActive
                }.distinctUntilChanged(),
            ) { sessionKey, locked, active ->
                val (mode, userId, connEpoch) = sessionKey
                if (locked || !active || mode != SessionMode.SERVER_AUTHENTICATED || userId == null) {
                    null
                } else {
                    userId to connEpoch
                }
            }
                .distinctUntilChanged()
                .collectLatest { activeKey ->
                    if (activeKey == null) {
                        rawSessions.value = emptyList()
                        _isWebSocketDisconnected.value = false
                        return@collectLatest
                    }
                    val (activeUserId, _) = activeKey
                    // Seed immediately, re-seed on WS reconnect or manual refresh, and stream live WS frames.
                    launch { seedSessionsIfNotSuperseded(activeUserId) }
                    launch {
                        repository.observeSocketState().collect { socketState ->
                            _isWebSocketDisconnected.value = socketState is SocketApiState.Disconnected
                            if (socketState is SocketApiState.Connected) {
                                seedSessionsIfNotSuperseded(activeUserId)
                            }
                        }
                    }
                    launch {
                        manualSessionRefreshTrigger.collect { tick ->
                            if (tick > 0L) seedSessionsIfNotSuperseded(activeUserId)
                        }
                    }
                    repository.observeSessions().collect { sessions ->
                        latestWsFrameEpoch.incrementAndGet()
                        rawSessions.value = sessions
                    }
                }
        }
    }

    private suspend fun seedSessionsIfNotSuperseded(activeUserId: UUID) {
        val epochBeforeSeed = latestWsFrameEpoch.get()
        val controllableParam = if (effectiveAllowOtherUsers.value) null else activeUserId
        runCatching { repository.getSessions(controllableByUserId = controllableParam) }
            .onSuccess { seeded ->
                if (latestWsFrameEpoch.get() == epochBeforeSeed) {
                    rawSessions.value = seeded
                } else {
                    Timber.tag(TAG).d("Discarded stale HTTP getSessions seed superseded by WebSocket frame")
                }
            }
            .onFailure { error ->
                Timber.tag(TAG).d(error, "Failed to seed Jellyfin remote sessions via HTTP")
            }
    }

    private fun observeClockReconciliation() {
        scope.launch {
            activeRemoteSession.collect { session ->
                val now = SystemClock.elapsedRealtime()
                _playbackClockState.update { current ->
                    RemotePlaybackClock.reconcile(current, session, now)
                }
            }
        }
        scope.launch {
            ownUserRemoteSession.collect { session ->
                val now = SystemClock.elapsedRealtime()
                _ownUserPlaybackClockState.update { current ->
                    RemotePlaybackClock.reconcile(current, session, now)
                }
            }
        }
    }

    private fun observeCoalescedCommands() {
        scope.launch {
            seekRequests
                .debounce(250L)
                .collectLatest { req -> dispatchSeek(req.sessionId, req.positionTicks) }
        }
        scope.launch {
            volumeRequests
                .debounce(200L)
                .collectLatest { req -> dispatchVolume(req.sessionId, req.volumePercent) }
        }
    }

    private fun dispatchPlaystateCommand(sessionId: String, command: PlaystateCommand) {
        scope.launch {
            val startMs = SystemClock.elapsedRealtime()
            runCatching { repository.sendPlaystateCommand(sessionId, command) }
                .onSuccess {
                    Timber.tag(TAG).d(
                        "Remote playstate %s -> session=%s ok (%dms)",
                        command.name,
                        redactedSessionId(sessionId),
                        SystemClock.elapsedRealtime() - startMs,
                    )
                }
                .onFailure { error ->
                    handleCommandFailure(sessionId, command.name, error, startMs)
                }
        }
    }

    private fun dispatchSeek(sessionId: String, positionTicks: Long) {
        scope.launch {
            val startMs = SystemClock.elapsedRealtime()
            runCatching {
                repository.sendPlaystateCommand(
                    sessionId = sessionId,
                    command = PlaystateCommand.SEEK,
                    seekPositionTicks = positionTicks,
                )
            }
                .onSuccess {
                    Timber.tag(TAG).d(
                        "Remote SEEK ticks=%d -> session=%s ok (%dms)",
                        positionTicks,
                        redactedSessionId(sessionId),
                        SystemClock.elapsedRealtime() - startMs,
                    )
                }
                .onFailure { error ->
                    handleCommandFailure(sessionId, PlaystateCommand.SEEK.name, error, startMs)
                }
        }
    }

    private fun dispatchVolume(sessionId: String, volumePercent: Int) {
        sendGeneralCommand(
            sessionId = sessionId,
            command = GeneralCommandType.SET_VOLUME,
            args = mapOf("Volume" to volumePercent.coerceIn(0, 100).toString()),
        )
    }

    private fun handleCommandFailure(
        sessionId: String,
        commandName: String,
        error: Throwable,
        startMs: Long,
    ) {
        val status = extractHttpStatus(error)
        Timber.tag(TAG).w(
            error,
            "Remote command %s -> session=%s failed status=%s (%dms)",
            commandName,
            redactedSessionId(sessionId),
            status ?: "unknown",
            SystemClock.elapsedRealtime() - startMs,
        )
        val now = SystemClock.elapsedRealtime()
        _playbackClockState.value =
            RemotePlaybackClock.rollbackPending(activeRemoteSession.value, now)
        _ownUserPlaybackClockState.value =
            RemotePlaybackClock.rollbackPending(ownUserRemoteSession.value, now)
        when (status) {
            403 -> {
                _commandFeedback.tryEmit("Permission denied by Jellyfin server")
                policyRefreshTrigger.update { it + 1L }
            }
            404 -> {
                _commandFeedback.tryEmit("Remote playback session ended")
                manualSessionRefreshTrigger.update { it + 1L }
            }
        }
    }

    private fun extractHttpStatus(error: Throwable): Int? {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < 12) {
            if (current is InvalidStatusException) return current.status
            current = current.cause
            depth++
        }
        return null
    }

    private fun redactedSessionId(sessionId: String): String =
        if (sessionId.length <= 8) sessionId else sessionId.take(8)

    private fun List<SpatialFinMediaStream>.filterSelectableRemoteStreams(): List<SpatialFinMediaStream> =
        filter { stream ->
            stream.index != null &&
                (stream.type == MediaStreamType.AUDIO || stream.type == MediaStreamType.SUBTITLE)
        }.sortedWith(
            compareBy<SpatialFinMediaStream> { it.type.name }
                .thenBy { it.index ?: Int.MAX_VALUE },
        )

    companion object {
        private const val TAG = "RemoteControl"
    }
}
