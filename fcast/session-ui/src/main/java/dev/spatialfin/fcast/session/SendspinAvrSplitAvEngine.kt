package dev.spatialfin.fcast.session

import dev.jdtech.jellyfin.cast.adapter.sendspinavr.AvrCapabilities
import dev.jdtech.jellyfin.cast.adapter.sendspinavr.HelloRequestPayload
import dev.jdtech.jellyfin.cast.adapter.sendspinavr.PlaybackLoadPayload
import dev.jdtech.jellyfin.cast.adapter.sendspinavr.SendspinAvrHttpClient
import dev.jdtech.jellyfin.cast.adapter.sendspinavr.SendspinAvrPushEvent
import dev.jdtech.jellyfin.cast.adapter.sendspinavr.SendspinAvrRpcException
import dev.jdtech.jellyfin.cast.adapter.sendspinavr.SendspinAvrTransport
import dev.jdtech.jellyfin.cast.adapter.sendspinavr.SessionStartPayload
import dev.jdtech.jellyfin.cast.adapter.sendspinavr.TheaterAudioProtocol
import dev.jdtech.jellyfin.player.core.splitav.AutoSyncPreparedReply
import dev.jdtech.jellyfin.player.core.splitav.AutoSyncReferenceReply
import dev.jdtech.jellyfin.player.core.splitav.SplitAvTheaterBridge
import dev.jdtech.jellyfin.player.core.splitav.SplitAvVideoBridge
import dev.jdtech.jellyfin.player.core.splitav.SplitAvVideoMaster
import dev.jdtech.jellyfin.player.core.splitav.TheaterAudioTelemetry
import dev.jdtech.jellyfin.player.core.splitav.TheaterAutoSyncState
import dev.jdtech.jellyfin.player.core.splitav.TheaterAutoSyncStatus
import dev.jdtech.jellyfin.player.core.splitav.TheaterClientEvent
import dev.jdtech.jellyfin.player.core.splitav.TheaterHudBanner
import dev.jdtech.jellyfin.player.core.splitav.TheaterHudHelpers
import dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase
import dev.jdtech.jellyfin.player.core.splitav.TheaterSessionSnapshot
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * Spec 0 / Spec 1 Theater Audio (`CastProtocol.SendspinAvr`) Split A/V engine.
 *
 * Drives inverted clock leadership (`spatialfin-avr` owns audio timing + resampler; local video
 * stays locked at `1.0000×`), executes two-step keyframe-hold `T_play` barriers with monotonic
 * `barrier_seq` fencing, maintains state-independent `2 s` heartbeats from `session.start` `rpc.ok`,
 * streams `2 Hz` 4-field `playback.video_timing` beacons, handles all Spec 0 errors/events, and
 * tears down deterministically on `USER_EXIT` (`0 ms` grace) or unexpected detach (`1.5 s` grace).
 */
internal class SendspinAvrSplitAvEngine(
    private val transportFactory: (SendspinAvrSessionConfig) -> SendspinAvrTransport,
    private val httpClient: SendspinAvrHttpClient? = null,
    private val clockUs: () -> Long = SendspinAvrTransport.DEFAULT_BOOTTIME_CLOCK_US,
    private val masterFlow: StateFlow<SplitAvVideoMaster?> = SplitAvVideoBridge.activeMaster,
    private val onAuthInvalid: (String) -> Unit = {},
    private val onLcrScreenLockChanged: (Boolean) -> Unit = {},
    private val onClientDisplayOffsetChanged: (Int) -> Unit = {},
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val heartbeatIntervalMs: Long = DEFAULT_HEARTBEAT_INTERVAL_MS,
    private val videoTimingIntervalMs: Long = DEFAULT_VIDEO_TIMING_INTERVAL_MS,
    private val seekDebounceMs: Long = DEFAULT_SEEK_DEBOUNCE_MS,
    private val syncDelayDebounceMs: Long = DEFAULT_SYNC_DELAY_DEBOUNCE_MS,
    private val disconnectGraceMs: Long = DEFAULT_DISCONNECT_GRACE_MS,
    private val barrierTimeoutMs: Long = DEFAULT_BARRIER_TIMEOUT_MS,
    private val initialFirstFrameTimeoutMs: Long = if (barrierTimeoutMs == DEFAULT_BARRIER_TIMEOUT_MS) {
        DEFAULT_INITIAL_FIRST_FRAME_TIMEOUT_MS
    } else {
        barrierTimeoutMs
    },
    private val stopTimeoutMs: Long = DEFAULT_STOP_TIMEOUT_MS,
    private val initialClockSamples: Int = SendspinAvrTransport.DEFAULT_INITIAL_CLOCK_SAMPLES,
    private val pingIntervalMs: Long = SendspinAvrTransport.DEFAULT_PING_INTERVAL_MS,
    private val reconnectAttemptTimeoutMs: Long = SplitAvRecoveryPolicy.PER_ATTEMPT_TIMEOUT_MS,
    private val recoveryTimeScale: Double = 1.0,
) : SplitAvSessionEngine {

    private val _state = MutableStateFlow(SplitAvController.State.Idle)
    override val state: StateFlow<SplitAvController.State> = _state.asStateFlow()

    private val _lastDriftMs = MutableStateFlow<Long?>(null)
    override val lastDriftMs: StateFlow<Long?> = _lastDriftMs.asStateFlow()

    private val _theaterSnapshot = MutableStateFlow<TheaterSessionSnapshot?>(null)
    override val theaterSnapshot: StateFlow<TheaterSessionSnapshot?> = _theaterSnapshot.asStateFlow()

    private val barrierSeq = AtomicLong(1L)
    private val sessionGeneration = AtomicLong(0L)
    private val resyncTimestampsMs = ArrayDeque<Long>()

    @Volatile private var activeConfig: SendspinAvrSessionConfig? = null
    @Volatile private var recoverableConfig: SendspinAvrSessionConfig? = null
    @Volatile private var activeTransport: SendspinAvrTransport? = null
    @Volatile private var serverCapabilities: AvrCapabilities = AvrCapabilities()
    @Volatile private var activeFsmState: String = "idle"
    @Volatile private var hasRemoteSessionStarted: Boolean = false
    @Volatile private var hasBoundMasterOnce: Boolean = false
    @Volatile private var initialBarrierCompleted: Boolean = false
    @Volatile private var activeBarrierInFlight: Boolean = false
    @Volatile private var isMachinePaused: Boolean = false
    @Volatile private var isMachineResumed: Boolean = false
    @Volatile private var suppressNextSeekMs: Long? = null
    @Volatile private var previousRendererMode: String? = null
    @Volatile private var pauseOwnership: PauseOwnership = PauseOwnership.NONE
    @Volatile private var pauseOwnershipBeforeOutage: PauseOwnership = PauseOwnership.NONE
    @Volatile private var recoverySubState: SplitAvRecoveryPolicy.RecoverySubState =
        SplitAvRecoveryPolicy.RecoverySubState.None
    @Volatile private var outageStartedAtMs: Long? = null
    @Volatile private var lastFaultStage: String? = null
    @Volatile private var lastFaultCode: String? = null

    private var sessionJob: Job? = null
    private var seekDebounceJob: Job? = null
    private var syncDelayDebounceJob: Job? = null
    private var autoSyncUndoExpiryJob: Job? = null
    private var barrierJob: Job? = null
    private var graceStopJob: Job? = null
    private var videoTimingJob: Job? = null
    private var recoveryJob: Job? = null

    private data class AutoSyncUndoRecord(
        val delayKey: String,
        val priorDelayUs: Long,
        val priorSource: String?,
        val hadPriorLearnedEntry: Boolean,
        val expiresAtMs: Long,
    )

    @Volatile private var autoSyncUndoRecord: AutoSyncUndoRecord? = null

    private fun clearAutoSyncUndo(clearStatus: Boolean = false) {
        autoSyncUndoRecord = null
        autoSyncUndoExpiryJob?.cancel()
        autoSyncUndoExpiryJob = null
        if (clearStatus) {
            updateSnapshot { s -> s.copy(autoSync = TheaterAutoSyncStatus()) }
        }
    }

    fun hasRecoverableSession(): Boolean {
        if (recoverableConfig == null) return false
        val phase = _theaterSnapshot.value?.phase ?: return false
        return phase != TheaterSessionPhase.IDLE
    }

    private fun scaledDelayMs(rawMs: Long): Long =
        (rawMs * recoveryTimeScale).toLong().coerceAtLeast(1L)

    private fun nowMs(): Long = clockUs() / 1_000L

    suspend fun start(config: SendspinAvrSessionConfig): Boolean =
        startInternal(config = config, isAutoReconnectAttempt = false)

    private suspend fun startInternal(
        config: SendspinAvrSessionConfig,
        isAutoReconnectAttempt: Boolean,
    ): Boolean {
        val gen = sessionGeneration.incrementAndGet()
        if (!isAutoReconnectAttempt) {
            recoveryJob?.cancel()
            recoveryJob = null
            recoverySubState = SplitAvRecoveryPolicy.RecoverySubState.None
            outageStartedAtMs = null
        }
        cancelJobsForRestart(keepRecoveryJob = isAutoReconnectAttempt)
        tearDownTransportLocked(reason = "preempted", stopRemote = !isAutoReconnectAttempt)

        activeConfig = config
        recoverableConfig = config
        activeFsmState = "starting"
        hasRemoteSessionStarted = false
        barrierSeq.set(1L)
        hasBoundMasterOnce = false
        initialBarrierCompleted = false
        activeBarrierInFlight = false
        isMachinePaused = false
        isMachineResumed = false
        suppressNextSeekMs = null
        previousRendererMode = null
        if (!isAutoReconnectAttempt) {
            pauseOwnership = if (config.startPaused) PauseOwnership.USER_PAUSED else PauseOwnership.SYSTEM_HOLD_BARRIER
            pauseOwnershipBeforeOutage = pauseOwnership
        }
        synchronized(resyncTimestampsMs) { resyncTimestampsMs.clear() }
        _lastDriftMs.value = null
        val targetPhase = if (isAutoReconnectAttempt) TheaterSessionPhase.RECOVERING else TheaterSessionPhase.CONNECTING
        _state.value = if (isAutoReconnectAttempt) SplitAvController.State.Degraded else SplitAvController.State.Connecting
        val existingSnap = _theaterSnapshot.value
        _theaterSnapshot.value = (existingSnap ?: TheaterSessionSnapshot()).copy(
            active = targetPhase.isActiveSession,
            phase = targetPhase,
            canRetryRoom = true,
            serverId = normalizedServerId(config.receiver.id),
            serverName = config.receiver.name,
            sessionId = config.sessionId,
            lcrScreenLockEnabled = config.initialLcrScreenLock,
            anchorUuid = config.initialAnchorUuid,
            anchorToMlpTransform = config.initialAnchorToMlpTransform,
            roomGeometry = config.initialRoomGeometry,
            banner = if (isAutoReconnectAttempt) existingSnap?.banner else null,
            clientDisplayOffsetMs = (config.clientDisplayOffsetUs / 1_000L).toInt().coerceIn(-300, 300),
            telemetry = (existingSnap?.telemetry ?: TheaterAudioTelemetry()).copy(
                sessionId = config.sessionId,
                state = if (isAutoReconnectAttempt) "recovering" else "starting",
            ),
        )

        val transport = transportFactory(config)
        activeTransport = transport
        val endpoint = SendspinAvrHttpClient.Endpoint(
            host = config.receiver.host,
            port = config.receiver.port,
            useTls = config.receiver.useTls,
            roomId = config.receiver.roomId,
            tlsSpkiSha256 = config.tlsSpkiSha256,
        )
        val connectTimeout = if (isAutoReconnectAttempt) {
            reconnectAttemptTimeoutMs
        } else {
            SendspinAvrTransport.DEFAULT_RPC_TIMEOUT_MS
        }

        return try {
            val helloOk = transport.connect(
                endpoint = endpoint,
                bearerToken = config.bearerToken,
                hello = HelloRequestPayload(
                    clientId = config.clientId,
                    clientName = config.clientName,
                    formFactor = config.formFactor,
                    appVersion = config.appVersion,
                    minProtocolVersion = TheaterAudioProtocol.VERSION,
                    maxProtocolVersion = TheaterAudioProtocol.VERSION,
                    hdmiBitstreamAware = true,
                ),
                initialClockSamples = initialClockSamples,
                pingIntervalMs = pingIntervalMs,
                rpcTimeoutMs = connectTimeout,
            )
            serverCapabilities = helloOk.capabilities
            updateSnapshot {
                it.copy(
                    maxSafeVolume = helloOk.maxSafeVolume.coerceIn(0.1, 1.0),
                    masterVolume = it.masterVolume.coerceAtMost(helloOk.maxSafeVolume),
                    perCodecDelaysSupported = helloOk.capabilities.perCodecDelays,
                    liveAutoSyncSupported = helloOk.capabilities.liveAutoSync,
                )
            }
            val startOk = startAvrSession(transport, config, config.forceTakeover, timeoutMs = connectTimeout)
            if (!startOk || sessionGeneration.get() != gen) return false

            SplitAvSessionRegistry.setActive(config.receiver)
            _state.value = SplitAvController.State.AwaitingMaster
            recoverySubState = SplitAvRecoveryPolicy.RecoverySubState.None
            outageStartedAtMs = null
            Timber.tag(TAG).i(
                "session started server=%s session_id=%s barrier_seq=%d reconnect=%b",
                config.receiver.id, config.sessionId, barrierSeq.get(), isAutoReconnectAttempt,
            )
            sessionJob = scope.launch { runSessionLoops(gen, transport, config) }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: SendspinAvrRpcException) {
            if (isAutoReconnectAttempt) {
                tearDownTransportLocked(reason = "reconnect_attempt_failed", stopRemote = false)
                if (!SplitAvRecoveryPolicy.isReleaseReasonRetryable(e.code, e.retryable)) {
                    enterRecoveryPrompt(
                        stage = "session",
                        code = e.code,
                        retryable = false,
                        requiresRepair = e.code == "auth_invalid" || e.code == "tls_pin_mismatch",
                        customMessage = e.rpcMessage,
                    )
                }
            } else {
                handleRpcFailure(config, e, foldBack = false)
            }
            false
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "SendspinAvr session start failed session_id=%s", config.sessionId)
            tearDownTransportLocked(reason = "start_failed", stopRemote = false)
            if (!isAutoReconnectAttempt) {
                enterRecoveryPrompt(
                    stage = "transport",
                    code = "ws_disconnected",
                    retryable = true,
                    customMessage = e.message ?: "Theater Audio connection failed",
                )
            }
            false
        }
    }

    private suspend fun startAvrSession(
        transport: SendspinAvrTransport,
        config: SendspinAvrSessionConfig,
        forceTakeover: Boolean,
        timeoutMs: Long = SendspinAvrTransport.DEFAULT_RPC_TIMEOUT_MS,
    ): Boolean {
        return try {
            val startOk = transport.startSession(
                sessionId = config.sessionId,
                payload = SessionStartPayload(
                    sourceType = TheaterAudioProtocol.VALID_SOURCE_TYPE,
                    streamUrl = config.streamUrl,
                    streamLayout = config.streamLayout,
                    mediaSourceId = config.mediaSourceId,
                    audioStreamIndex = config.audioStreamIndex,
                    sourceCodec = config.sourceCodec,
                    targetPtsUs = config.initialTargetPtsUs,
                    jellyfinToken = config.jellyfinToken,
                    forceTakeover = forceTakeover,
                ),
                timeoutMs = timeoutMs,
            )
            barrierSeq.set(startOk.barrierSeq)
            hasRemoteSessionStarted = true
            activeFsmState = "starting"
            true
        } catch (e: SendspinAvrRpcException) {
            if (e.code == "session_busy" && !forceTakeover) {
                publishBanner(
                    code = "session_busy",
                    message = "Theater room is busy — take over playback?",
                    retryable = true,
                    requiresTakeoverConfirm = true,
                )
                updateSnapshot {
                    it.copy(
                        active = false,
                        phase = TheaterSessionPhase.RECOVERY_PROMPT,
                        canRetryRoom = true,
                    )
                }
                _state.value = SplitAvController.State.Degraded
                false
            } else {
                throw e
            }
        }
    }

    private suspend fun runSessionLoops(
        gen: Long,
        transport: SendspinAvrTransport,
        config: SendspinAvrSessionConfig,
    ) = coroutineScope {
        // Immediate state-independent lease heartbeat before activeMaster binds.
        launch {
            while (isActive && sessionGeneration.get() == gen && activeTransport === transport) {
                val fsm = activeFsmState
                if (fsm in HEARTBEAT_LEASE_STATES) {
                    transport.sendHeartbeat(config.sessionId, barrierSeq.get(), fsm)
                }
                delay(heartbeatIntervalMs)
            }
        }

        launch {
            transport.pushEvents.collect { event ->
                if (sessionGeneration.get() != gen) return@collect
                handlePushEvent(event, config)
            }
        }

        masterFlow.collectLatest { master ->
            if (sessionGeneration.get() != gen) return@collectLatest
            if (master == null) {
                videoTimingJob?.cancel()
                videoTimingJob = null
                if (hasBoundMasterOnce && graceStopJob == null && _state.value in ACTIVE_STATES) {
                    _state.value = SplitAvController.State.AwaitingMaster
                    onMasterDisconnected(userExit = false)
                }
                return@collectLatest
            }

            graceStopJob?.cancel()
            graceStopJob = null
            hasBoundMasterOnce = true
            master.setAudioMuted(true)
            master.setPlaybackSpeed(1.0f)

            coroutineScope {
                launch { observeUserSeeks(gen, master, transport, config) }
                launch { observeBufferingStalls(gen, master, transport, config) }
                launch { observePlayStateTransitions(gen, master, transport, config) }
                launch { observeTrackSwitches(gen, master, transport, config) }
                launch { observeMediaItemTransitions(gen, master, transport, config) }

                val targetMs = if (!initialBarrierCompleted) {
                    config.initialTargetPtsUs / 1_000L
                } else {
                    master.currentPositionMs()
                }
                if (!initialBarrierCompleted && config.startPaused) {
                    initialBarrierCompleted = true
                    pauseOwnership = PauseOwnership.USER_PAUSED
                    isMachinePaused = true
                    master.pauseFromMaster()
                    activeFsmState = "paused"
                    _state.value = SplitAvController.State.Playing
                    updateSnapshot { snap ->
                        snap.copy(
                            active = true,
                            phase = TheaterSessionPhase.PLAYING,
                            recoveryAttempt = 0,
                            recoveryRemainingSeconds = null,
                            banner = null,
                            telemetry = snap.telemetry.copy(sessionId = config.sessionId, state = "paused"),
                        )
                    }
                } else {
                    launchBarrier(gen, master, transport, config, targetMs)
                }
            }
        }
    }

    private suspend fun observeUserSeeks(
        gen: Long,
        master: SplitAvVideoMaster,
        transport: SendspinAvrTransport,
        config: SendspinAvrSessionConfig,
    ) {
        master.userSeeks.collect { masterPosMs ->
            if (sessionGeneration.get() != gen || !hasRemoteSessionStarted) return@collect
            if (suppressNextSeekMs == masterPosMs) {
                suppressNextSeekMs = null
                return@collect
            }
            barrierJob?.cancel()
            videoTimingJob?.cancel()
            videoTimingJob = null
            activeBarrierInFlight = false
            activeFsmState = "paused"
            val pauseSeq = barrierSeq.incrementAndGet()
            runCatching { transport.pause(config.sessionId, pauseSeq, flush = true) }
                .onFailure { Timber.tag(TAG).w(it, "Seek flush pause failed session_id=%s", config.sessionId) }
            seekDebounceJob?.cancel()
            seekDebounceJob = scope.launch {
                delay(seekDebounceMs)
                if (sessionGeneration.get() == gen && masterFlow.value === master) {
                    launchBarrier(gen, master, transport, config, masterPosMs)
                }
            }
        }
    }

    private suspend fun observeBufferingStalls(
        gen: Long,
        master: SplitAvVideoMaster,
        transport: SendspinAvrTransport,
        config: SendspinAvrSessionConfig,
    ) {
        var wasStalled = false
        master.isBufferingStalled.collect { stalled ->
            if (sessionGeneration.get() != gen) return@collect
            if (stalled == wasStalled) return@collect
            wasStalled = stalled
            if (stalled && !activeBarrierInFlight && activeFsmState == "playing") {
                activeFsmState = "stalled"
                videoTimingJob?.cancel()
                videoTimingJob = null
                val stallSeq = barrierSeq.incrementAndGet()
                runCatching { transport.stall(config.sessionId, stallSeq) }
                    .onFailure { Timber.tag(TAG).w(it, "playback.stall failed session_id=%s", config.sessionId) }
            } else if (!stalled && activeFsmState == "stalled") {
                launchBarrier(gen, master, transport, config, master.currentPositionMs())
            }
        }
    }

    private suspend fun observePlayStateTransitions(
        gen: Long,
        master: SplitAvVideoMaster,
        transport: SendspinAvrTransport,
        config: SendspinAvrSessionConfig,
    ) {
        var lastPlaying: Boolean? = null
        master.isPlaying.collect { playing ->
            if (sessionGeneration.get() != gen || !hasRemoteSessionStarted) return@collect
            val currentPhase = _theaterSnapshot.value?.phase ?: TheaterSessionPhase.IDLE
            if (SplitAvRecoveryPolicy.shouldIgnorePlaybackToggleDuring(currentPhase)) {
                if (playing) {
                    isMachinePaused = true
                    master.pauseFromMaster()
                }
                lastPlaying = false
                return@collect
            }
            if (!initialBarrierCompleted || activeBarrierInFlight) {
                lastPlaying = playing
                if (!playing) isMachinePaused = false
                return@collect
            }
            if (playing == lastPlaying) return@collect
            lastPlaying = playing

            if (!playing && isMachinePaused) {
                isMachinePaused = false
                return@collect
            }
            if (playing && isMachineResumed) {
                isMachineResumed = false
                return@collect
            }
            if (!playing) {
                isMachineResumed = false
                pauseOwnership = PauseOwnership.USER_PAUSED
                videoTimingJob?.cancel()
                videoTimingJob = null
                activeFsmState = "paused"
                val pauseSeq = barrierSeq.incrementAndGet()
                runCatching { transport.pause(config.sessionId, pauseSeq, flush = true) }
                    .onFailure { Timber.tag(TAG).w(it, "playback.pause failed session_id=%s", config.sessionId) }
            } else {
                isMachinePaused = false
                pauseOwnership = PauseOwnership.SYSTEM_HOLD_BARRIER
                launchBarrier(gen, master, transport, config, master.currentPositionMs())
            }
        }
    }

    private suspend fun observeTrackSwitches(
        gen: Long,
        master: SplitAvVideoMaster,
        transport: SendspinAvrTransport,
        config: SendspinAvrSessionConfig,
    ) {
        master.trackSwitches.collect { req ->
            performAudioTrackSwitch(gen, master, transport, config, req.audioStreamIndex, req.codec)
        }
    }

    private suspend fun performAudioTrackSwitch(
        gen: Long,
        master: SplitAvVideoMaster,
        transport: SendspinAvrTransport,
        config: SendspinAvrSessionConfig,
        audioStreamIndex: Int,
        codec: String?,
    ) {
        if (sessionGeneration.get() != gen) return
        val resolved = config.resolveTrackSwitchStream?.invoke(audioStreamIndex, codec)
        val updatedConfig = config.copy(
            streamUrl = resolved?.streamUrl ?: config.streamUrl,
            streamLayout = resolved?.streamLayout ?: config.streamLayout,
            mediaSourceId = resolved?.mediaSourceId ?: config.mediaSourceId,
            audioStreamIndex = resolved?.audioStreamIndex ?: audioStreamIndex,
            sourceCodec = resolved?.sourceCodec ?: codec ?: config.sourceCodec,
            jellyfinToken = resolved?.jellyfinToken ?: config.jellyfinToken,
        )
        activeConfig = updatedConfig
        recoverableConfig = updatedConfig
        clearAutoSyncUndo(clearStatus = true)
        val loadSeq = barrierSeq.incrementAndGet()
        val posMs = master.currentPositionMs()
        barrierJob?.cancel()
        videoTimingJob?.cancel()
        videoTimingJob = null
        activeFsmState = "awaiting_go"
        try {
            transport.loadMedia(
                sessionId = updatedConfig.sessionId,
                payload = PlaybackLoadPayload(
                    barrierSeq = loadSeq,
                    audioStreamIndex = updatedConfig.audioStreamIndex,
                    targetPtsUs = posMs * 1_000L,
                    streamUrl = resolved?.streamUrl,
                    streamLayout = resolved?.streamLayout,
                    mediaSourceId = resolved?.mediaSourceId,
                    sourceCodec = resolved?.sourceCodec ?: codec,
                    jellyfinToken = resolved?.jellyfinToken,
                ),
            )
            launchBarrier(gen, master, transport, updatedConfig, posMs, explicitSeq = loadSeq)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SendspinAvrRpcException) {
            handleRpcFailure(updatedConfig, e, foldBack = e.code in FOLD_BACK_ERROR_CODES)
        }
    }

    private suspend fun observeMediaItemTransitions(
        gen: Long,
        master: SplitAvVideoMaster,
        transport: SendspinAvrTransport,
        config: SendspinAvrSessionConfig,
    ) {
        master.mediaItemTransitions.collect { nextItem ->
            performMediaItemTransition(
                gen = gen,
                master = master,
                transport = transport,
                config = config,
                itemId = nextItem.itemId,
                mediaSourceId = nextItem.mediaSourceId,
                audioStreamIndex = nextItem.audioStreamIndex,
            )
        }
    }

    private suspend fun performMediaItemTransition(
        gen: Long,
        master: SplitAvVideoMaster,
        transport: SendspinAvrTransport,
        config: SendspinAvrSessionConfig,
        itemId: String,
        mediaSourceId: String?,
        audioStreamIndex: Int,
    ) {
        if (sessionGeneration.get() != gen) return
        barrierJob?.cancel()
        videoTimingJob?.cancel()
        videoTimingJob = null
        isMachinePaused = true
        master.pauseFromMaster()
        val resolved = config.resolveMediaItemStream?.invoke(
            itemId,
            mediaSourceId,
            audioStreamIndex,
        )
        if (resolved == null) {
            Timber.tag(TAG).w("Next item %s offline-only or unresolvable — folding back", itemId)
            foldBackToLocalPlayback(master, "offline_item")
            return
        }
        val updatedConfig = config.copy(
            streamUrl = resolved.streamUrl,
            streamLayout = resolved.streamLayout,
            mediaSourceId = resolved.mediaSourceId,
            audioStreamIndex = resolved.audioStreamIndex,
            sourceCodec = resolved.sourceCodec,
            jellyfinToken = resolved.jellyfinToken,
            initialTargetPtsUs = 0L,
        )
        activeConfig = updatedConfig
        recoverableConfig = updatedConfig
        clearAutoSyncUndo(clearStatus = true)
        val loadSeq = barrierSeq.incrementAndGet()
        activeFsmState = "awaiting_go"
        try {
            transport.loadMedia(
                sessionId = updatedConfig.sessionId,
                payload = PlaybackLoadPayload(
                    barrierSeq = loadSeq,
                    audioStreamIndex = resolved.audioStreamIndex,
                    targetPtsUs = 0L,
                    streamUrl = resolved.streamUrl,
                    streamLayout = resolved.streamLayout,
                    mediaSourceId = resolved.mediaSourceId,
                    sourceCodec = resolved.sourceCodec,
                    jellyfinToken = resolved.jellyfinToken,
                ),
            )
            launchBarrier(gen, master, transport, updatedConfig, targetPositionMs = 0L, explicitSeq = loadSeq)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SendspinAvrRpcException) {
            handleRpcFailure(updatedConfig, e, foldBack = e.code in FOLD_BACK_ERROR_CODES)
        }
    }

    private fun launchBarrier(
        gen: Long,
        master: SplitAvVideoMaster,
        transport: SendspinAvrTransport,
        config: SendspinAvrSessionConfig,
        targetPositionMs: Long,
        explicitSeq: Long? = null,
        reason: String? = null,
    ) {
        barrierJob?.cancel()
        barrierJob = scope.launch {
            runTwoStepBarrier(gen, master, transport, config, targetPositionMs, explicitSeq, reason)
        }
    }

    private suspend fun runTwoStepBarrier(
        gen: Long,
        master: SplitAvVideoMaster,
        transport: SendspinAvrTransport,
        config: SendspinAvrSessionConfig,
        targetPositionMs: Long,
        explicitSeq: Long? = null,
        reason: String? = null,
    ) {
        activeBarrierInFlight = true
        videoTimingJob?.cancel()
        videoTimingJob = null
        master.setPlaybackSpeed(1.0f)

        var seq = explicitSeq ?: if (!initialBarrierCompleted) {
            barrierSeq.get()
        } else {
            barrierSeq.incrementAndGet()
        }
        var retries = 0

        try {
            while (sessionGeneration.get() == gen && retries <= MAX_MISSED_LEAD_RETRIES) {
                activeFsmState = "awaiting_go"
                val readyDeferred = scope.async(start = CoroutineStart.UNDISPATCHED) {
                    master.firstFrameReady.first { it.barrierSeq == seq }
                }
                suppressNextSeekMs = targetPositionMs
                master.prepareAndHoldAt(seq, targetPositionMs)

                val firstFrameTimeoutMs = if (!initialBarrierCompleted) {
                    initialFirstFrameTimeoutMs
                } else {
                    barrierTimeoutMs
                }
                val readyFrame = withTimeout(firstFrameTimeoutMs) { readyDeferred.await() }
                if (sessionGeneration.get() != gen) return

                val readyOk = transport.signalReady(
                    sessionId = config.sessionId,
                    barrierSeq = seq,
                    actualPtsUs = readyFrame.actualPtsUs,
                    timeoutMs = barrierTimeoutMs,
                )
                if (readyOk.barrierSeq != barrierSeq.get() && readyOk.barrierSeq != seq) {
                    return
                }
                val nowUs = clockUs()
                val thetaUs = transport.clockSync.snapshot(nowUs).thetaUs
                val tPlayClientUs = readyOk.tPlayAvrUs - thetaUs - config.clientDisplayOffsetUs
                val leadRemainingUs = tPlayClientUs - nowUs
                if (leadRemainingUs < MIN_CLIENT_LEAD_US) {
                    retries++
                    Timber.tag(TAG).w(
                        "Missed T_play lead (remaining=%d us, retry=%d/%d) session_id=%s",
                        leadRemainingUs, retries, MAX_MISSED_LEAD_RETRIES, config.sessionId,
                    )
                    if (retries > MAX_MISSED_LEAD_RETRIES) {
                        tearDownTransportLocked(reason = "missed_t_play", stopRemote = true)
                        enterRecoveryPrompt(
                            stage = "transport",
                            code = "seek_timeout",
                            retryable = true,
                            customMessage = "Audio sync barrier missed playback window",
                        )
                        return
                    }
                    seq = barrierSeq.incrementAndGet()
                    continue
                }

                isMachinePaused = false
                isMachineResumed = true
                pauseOwnership = PauseOwnership.NONE
                recoverySubState = SplitAvRecoveryPolicy.RecoverySubState.None
                outageStartedAtMs = null
                master.startAtBoottimeUs(seq, tPlayClientUs)
                initialBarrierCompleted = true
                activeBarrierInFlight = false
                activeFsmState = "playing"
                _state.value = SplitAvController.State.Playing
                if (reason == REASON_SYNC_CALIBRATION) {
                    synchronized(resyncTimestampsMs) { resyncTimestampsMs.clear() }
                }
                val budget = readyOk.delayBudgetUs
                updateSnapshot { snap ->
                    snap.copy(
                        active = true,
                        phase = TheaterSessionPhase.PLAYING,
                        recoveryAttempt = 0,
                        recoveryRemainingSeconds = null,
                        canRetryRoom = true,
                        banner = null,
                        telemetry = snap.telemetry.copy(
                            sessionId = config.sessionId,
                            state = "playing",
                            dspGroupDelayUs = budget?.dspGroupDelayUs ?: readyOk.leadBreakdownUs.dspGroupDelayUs,
                            codecActive = readyOk.codecActive,
                            rendererMode = readyOk.rendererMode,
                            activeDecodeChain = readyOk.activeDecodeChain,
                            tPlayLaunchErrorUs = master.lastTPlayLaunchErrorUs(),
                            effectiveHwDelayUs = budget?.effectiveHwDelayUs ?: snap.telemetry.effectiveHwDelayUs,
                            hwDelaySource = readyOk.hwDelaySource ?: snap.telemetry.hwDelaySource,
                            delayKey = readyOk.delayKey ?: snap.telemetry.delayKey,
                            actualPrerollUs = budget?.actualPrerollUs ?: snap.telemetry.actualPrerollUs,
                            maxAirFlightUs = budget?.maxAirFlightUs ?: snap.telemetry.maxAirFlightUs,
                            totalLeadUs = budget?.totalLeadUs ?: snap.telemetry.totalLeadUs,
                        ),
                    )
                }
                startVideoTimingLoop(gen, seq, master, transport, config)
                return
            }
        } catch (e: TimeoutCancellationException) {
            Timber.tag(TAG).w(e, "T_play barrier timed out session_id=%s", config.sessionId)
            tearDownTransportLocked(reason = "barrier_timeout", stopRemote = true)
            enterRecoveryPrompt(
                stage = "transport",
                code = "seek_timeout",
                retryable = true,
                customMessage = "Theater Audio sync timed out",
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: SendspinAvrRpcException) {
            handleRpcFailure(config, e, foldBack = false, master = master)
        } finally {
            activeBarrierInFlight = false
        }
    }

    private fun startVideoTimingLoop(
        gen: Long,
        barrierSeqForLoop: Long,
        master: SplitAvVideoMaster,
        transport: SendspinAvrTransport,
        config: SendspinAvrSessionConfig,
    ) {
        videoTimingJob?.cancel()
        videoTimingJob = scope.launch {
            while (isActive && sessionGeneration.get() == gen && activeFsmState == "playing") {
                val nowUs = clockUs()
                val clockSnap = transport.clockSync.snapshot(nowUs)
                val timing = master.renderedVideoTiming()
                val mediaPtsUs = timing?.mediaPositionUs ?: (master.currentPositionMs().coerceAtLeast(0L) * 1_000L)
                val releaseBootUs = timing?.releaseBoottimeUs ?: nowUs
                val visibleAvrUs = releaseBootUs + config.clientDisplayOffsetUs + clockSnap.thetaUs
                transport.sendVideoTiming(
                    sessionId = config.sessionId,
                    barrierSeq = barrierSeqForLoop,
                    mediaPtsUs = mediaPtsUs,
                    visibleAvrUs = visibleAvrUs,
                    clockUncertaintyUs = clockSnap.uncertaintyUs,
                )
                updateSnapshot { snap ->
                    snap.copy(
                        telemetry = snap.telemetry.copy(
                            clockUncertaintyUs = clockSnap.uncertaintyUs,
                            tPlayLaunchErrorUs = master.lastTPlayLaunchErrorUs() ?: snap.telemetry.tPlayLaunchErrorUs,
                        ),
                    )
                }
                delay(videoTimingIntervalMs)
            }
        }
    }

    private suspend fun handlePushEvent(
        event: SendspinAvrPushEvent,
        config: SendspinAvrSessionConfig,
    ) {
        when (event) {
            is SendspinAvrPushEvent.TelemetrySession -> {
                val t = event.payload
                _lastDriftMs.value = t.driftUs / 1_000L
                val degraded = t.speakers.firstOrNull { !it.online || it.degradedCrossfade }?.role
                val enteredHardwareFixedBitstream =
                    t.rendererMode == "hdmi_bitstream" &&
                        previousRendererMode != "hdmi_bitstream" &&
                        t.volumeControl == "hardware_fixed" &&
                        t.masterVolume < 0.70
                previousRendererMode = t.rendererMode
                updateSnapshot { snap ->
                    snap.copy(
                        masterVolume = t.masterVolume,
                        muted = t.muted,
                        eqBypass = t.eqBypass,
                        upmixMode = t.upmixMode,
                        maZoneState = t.maZoneState,
                        telemetry = snap.telemetry.copy(
                            sessionId = event.sessionId ?: config.sessionId,
                            state = t.state,
                            driftUs = t.driftUs,
                            resamplerPpm = t.resamplerPpm,
                            dspGroupDelayUs = t.dspGroupDelayUs,
                            codecActive = t.codecActive,
                            rendererMode = t.rendererMode,
                            activeDecodeChain = t.activeDecodeChain,
                            activeOamdObjects = t.activeOamdObjects,
                            eqBypass = t.eqBypass,
                            degradedSpeaker = degraded,
                            fallbackActive = t.fallbackActive,
                            fallbackReason = t.fallbackReason,
                            bitstreamCodec = t.bitstreamCodec,
                            volumeControl = t.volumeControl,
                            hdmiRouteReason = t.hdmiRouteReason,
                            pipelineHealth = t.pipelineHealth ?: snap.telemetry.pipelineHealth,
                            lastFaultStage = t.lastFaultStage ?: snap.telemetry.lastFaultStage,
                            lastFaultCode = t.lastFaultCode ?: snap.telemetry.lastFaultCode,
                            httpRetries = t.recoveryCounters?.httpRetries ?: snap.telemetry.httpRetries,
                            decodeSkips = t.recoveryCounters?.decodeSkips ?: snap.telemetry.decodeSkips,
                            alsaXruns = t.recoveryCounters?.alsaXruns ?: snap.telemetry.alsaXruns,
                            alsaReopens = t.recoveryCounters?.alsaReopens ?: snap.telemetry.alsaReopens,
                            effectiveHwDelayUs = t.delayBudgetUs?.effectiveHwDelayUs ?: snap.telemetry.effectiveHwDelayUs,
                            hwDelaySource = t.hwDelaySource ?: snap.telemetry.hwDelaySource,
                            delayKey = t.delayKey ?: snap.telemetry.delayKey,
                            actualPrerollUs = t.delayBudgetUs?.actualPrerollUs ?: snap.telemetry.actualPrerollUs,
                            maxAirFlightUs = t.delayBudgetUs?.maxAirFlightUs ?: snap.telemetry.maxAirFlightUs,
                            totalLeadUs = t.delayBudgetUs?.totalLeadUs ?: snap.telemetry.totalLeadUs,
                        ),
                        lastToast = if (enteredHardwareFixedBitstream) {
                            "Soundbar controls volume in Bitstream mode"
                        } else {
                            snap.lastToast
                        },
                    )
                }
            }
            is SendspinAvrPushEvent.PlaybackResyncRequired -> {
                if (event.payload.barrierSeq != barrierSeq.get()) return
                val nowMs = clockUs() / 1_000L
                val count = synchronized(resyncTimestampsMs) {
                    while (resyncTimestampsMs.isNotEmpty() &&
                        nowMs - resyncTimestampsMs.first() > RESYNC_WINDOW_MS
                    ) {
                        resyncTimestampsMs.removeFirst()
                    }
                    resyncTimestampsMs.addLast(nowMs)
                    resyncTimestampsMs.size
                }
                Timber.tag(TAG).w(
                    "playback.resync_required drift_us=%d count=%d/4 session_id=%s",
                    event.payload.driftUs, count, config.sessionId,
                )
                val master = masterFlow.value
                if (count >= MAX_RESYNCS_BEFORE_FOLD_BACK) {
                    tearDownTransportLocked(reason = "resync_cap", stopRemote = true)
                    enterRecoveryPrompt(
                        stage = "transport",
                        code = "seek_timeout",
                        retryable = true,
                        customMessage = "Too many audio resyncs on ${config.receiver.name}",
                    )
                } else if (master != null) {
                    val transport = activeTransport ?: return
                    launchBarrier(sessionGeneration.get(), master, transport, config, master.currentPositionMs())
                }
            }
            is SendspinAvrPushEvent.AudioInterrupted -> {
                val p = event.payload
                if (p.barrierSeq != 0L && p.barrierSeq != barrierSeq.get()) return
                val action = SplitAvRecoveryPolicy.onAudioInterrupted(
                    nowMs = nowMs(),
                    stage = p.stage,
                    code = p.code,
                    retryable = p.retryable,
                    recovering = p.recovering,
                    recoveryBudgetMs = p.recoveryBudgetMs,
                    existingOutageStartedAtMs = outageStartedAtMs,
                )
                executeOutageAction(action, config)
            }
            is SendspinAvrPushEvent.AudioRecovered -> {
                val p = event.payload
                if (p.barrierSeq != 0L && p.barrierSeq != barrierSeq.get()) return
                if (_theaterSnapshot.value?.phase != TheaterSessionPhase.RECOVERING) return
                recoveryJob?.cancel()
                recoveryJob = null
                recoverySubState = SplitAvRecoveryPolicy.RecoverySubState.None
                outageStartedAtMs = null
                val master = masterFlow.value
                val transport = activeTransport
                if (master != null && transport != null) {
                    if (SplitAvRecoveryPolicy.shouldAutoResumeAfterRecovery(pauseOwnershipBeforeOutage)) {
                        pauseOwnership = PauseOwnership.SYSTEM_HOLD_BARRIER
                        launchBarrier(sessionGeneration.get(), master, transport, config, master.currentPositionMs())
                    } else {
                        pauseOwnership = PauseOwnership.USER_PAUSED
                        activeFsmState = "paused"
                        _state.value = SplitAvController.State.Playing
                        updateSnapshot { snap ->
                            snap.copy(
                                active = true,
                                phase = TheaterSessionPhase.PLAYING,
                                recoveryAttempt = 0,
                                recoveryRemainingSeconds = null,
                                banner = null,
                                telemetry = snap.telemetry.copy(state = "paused"),
                            )
                        }
                    }
                }
            }
            is SendspinAvrPushEvent.SessionReleased -> {
                hasRemoteSessionStarted = false
                val action = SplitAvRecoveryPolicy.onSessionReleased(
                    nowMs = nowMs(),
                    reason = event.payload.reason,
                    explicitRetryable = event.payload.retryable,
                    existingOutageStartedAtMs = outageStartedAtMs,
                )
                executeOutageAction(action, config)
            }
            is SendspinAvrPushEvent.RoomStateChanged -> updateSnapshot {
                it.copy(
                    masterVolume = event.payload.masterVolume,
                    muted = event.payload.muted,
                    eqBypass = event.payload.eqBypass,
                    upmixMode = event.payload.upmixMode,
                    hdmiOutputMode = event.payload.hdmiOutputMode,
                )
            }
            is SendspinAvrPushEvent.RoomProfileUpdated -> updateSnapshot { snap ->
                val geom = snap.roomGeometry?.copy(
                    roomProfileVersion = event.payload.roomProfileVersion,
                    layout = event.payload.layout,
                )
                snap.copy(roomGeometry = geom)
            }
            is SendspinAvrPushEvent.SpeakerDegraded -> updateSnapshot {
                it.copy(
                    telemetry = it.telemetry.copy(degradedSpeaker = event.payload.role),
                    lastToast = "Speaker ${event.payload.role} offline — rerouted (${event.payload.reason})",
                )
            }
            is SendspinAvrPushEvent.SpeakerRestored -> updateSnapshot {
                val cleared = if (it.telemetry.degradedSpeaker == event.payload.role) null else it.telemetry.degradedSpeaker
                it.copy(
                    telemetry = it.telemetry.copy(degradedSpeaker = cleared),
                    lastToast = "Speaker ${event.payload.role} restored",
                )
            }
            is SendspinAvrPushEvent.DecoderFallback -> {
                previousRendererMode = event.payload.rendererMode
                updateSnapshot {
                    it.copy(
                        telemetry = it.telemetry.copy(
                            codecActive = event.payload.codecActive,
                            rendererMode = event.payload.rendererMode,
                            activeDecodeChain = event.payload.toChain,
                            activeOamdObjects = null,
                            fallbackActive = true,
                            fallbackReason = event.payload.reason,
                            bitstreamCodec = null,
                            volumeControl = "software",
                        ),
                        lastToast = "Decoder fallback to ${event.payload.rendererMode}",
                    )
                }
            }
            is SendspinAvrPushEvent.MaStateChanged -> updateSnapshot {
                it.copy(maZoneState = event.payload.maZoneState)
            }
            is SendspinAvrPushEvent.Disconnected -> {
                if (_state.value in ACTIVE_STATES && _theaterSnapshot.value?.phase != TheaterSessionPhase.RECOVERY_PROMPT) {
                    hasRemoteSessionStarted = false
                    val action = SplitAvRecoveryPolicy.onWebSocketDisconnected(
                        nowMs = nowMs(),
                        existingOutageStartedAtMs = outageStartedAtMs,
                    )
                    executeOutageAction(action, config)
                }
            }
        }
    }

    private fun pauseVideoForRecovery() {
        if (pauseOwnership != PauseOwnership.SYSTEM_HOLD_RECOVERY) {
            pauseOwnershipBeforeOutage = pauseOwnership
        }
        pauseOwnership = PauseOwnership.SYSTEM_HOLD_RECOVERY
        barrierJob?.cancel()
        barrierJob = null
        videoTimingJob?.cancel()
        videoTimingJob = null
        activeBarrierInFlight = false
        activeFsmState = "paused"
        masterFlow.value?.let { master ->
            isMachinePaused = true
            master.pauseFromMaster()
        }
    }

    private fun executeOutageAction(
        action: SplitAvRecoveryPolicy.OutageAction,
        config: SendspinAvrSessionConfig,
    ) {
        pauseVideoForRecovery()
        when (action) {
            is SplitAvRecoveryPolicy.OutageAction.WaitForServer -> {
                val sub = action.subState
                outageStartedAtMs = sub.outageStartedAtMs
                lastFaultStage = sub.stage
                lastFaultCode = sub.code
                recoverySubState = sub
                _state.value = SplitAvController.State.Degraded
                val roomName = config.receiver.name
                val msg = TheaterHudHelpers.formatFaultMessage(sub.stage, sub.code, roomName)
                val remaining = SplitAvRecoveryPolicy.remainingBudgetSeconds(sub.outageStartedAtMs, nowMs())
                updateSnapshot { snap ->
                    snap.copy(
                        active = true,
                        phase = TheaterSessionPhase.RECOVERING,
                        recoveryAttempt = 0,
                        recoveryRemainingSeconds = remaining,
                        canRetryRoom = true,
                        banner = TheaterHudBanner(code = sub.code, message = msg, retryable = true),
                        telemetry = snap.telemetry.copy(
                            state = "recovering",
                            lastFaultStage = sub.stage,
                            lastFaultCode = sub.code,
                        ),
                    )
                }
                startServerWaitLoop(sub, config)
            }
            is SplitAvRecoveryPolicy.OutageAction.StartClientReconnect -> {
                val sub = action.subState
                outageStartedAtMs = sub.outageStartedAtMs
                lastFaultStage = sub.stage
                lastFaultCode = sub.code
                recoverySubState = sub
                _state.value = SplitAvController.State.Degraded
                startClientReconnectLoop(sub, config)
            }
            is SplitAvRecoveryPolicy.OutageAction.HoldInRecoveryPrompt -> {
                enterRecoveryPrompt(
                    stage = action.stage,
                    code = action.code,
                    retryable = action.retryable,
                    requiresRepair = action.code == "auth_invalid" || action.code == "tls_pin_mismatch",
                )
            }
        }
    }

    private fun startServerWaitLoop(
        sub: SplitAvRecoveryPolicy.RecoverySubState.WaitingServerRecovery,
        config: SendspinAvrSessionConfig,
    ) {
        recoveryJob?.cancel()
        val gen = sessionGeneration.get()
        recoveryJob = scope.launch {
            while (isActive && sessionGeneration.get() == gen &&
                recoverySubState is SplitAvRecoveryPolicy.RecoverySubState.WaitingServerRecovery
            ) {
                val curMs = nowMs()
                if (curMs >= sub.serverDeadlineMs) {
                    val clientSub = SplitAvRecoveryPolicy.RecoverySubState.ClientReconnecting(
                        outageStartedAtMs = sub.outageStartedAtMs,
                        attemptIndex = 0,
                        stage = sub.stage,
                        code = sub.code,
                    )
                    recoverySubState = clientSub
                    startClientReconnectLoop(clientSub, config)
                    return@launch
                }
                val remSec = SplitAvRecoveryPolicy.remainingBudgetSeconds(sub.outageStartedAtMs, curMs)
                updateSnapshot { it.copy(recoveryRemainingSeconds = remSec) }
                delay(scaledDelayMs(500L))
            }
        }
    }

    private fun startClientReconnectLoop(
        initialSub: SplitAvRecoveryPolicy.RecoverySubState.ClientReconnecting,
        config: SendspinAvrSessionConfig,
    ) {
        recoveryJob?.cancel()
        recoveryJob = scope.launch {
            var attempt = initialSub.attemptIndex
            val roomName = config.receiver.name
            val msg = TheaterHudHelpers.formatFaultMessage(initialSub.stage, initialSub.code, roomName)
            while (isActive) {
                val curMs = nowMs()
                val waitMs = SplitAvRecoveryPolicy.nextClientAttemptDelayMs(
                    outageStartedAtMs = initialSub.outageStartedAtMs,
                    nowMs = curMs,
                    attemptIndex = attempt,
                )
                if (waitMs == null) {
                    enterRecoveryPrompt(
                        stage = initialSub.stage,
                        code = initialSub.code,
                        retryable = true,
                    )
                    return@launch
                }
                val remSec = SplitAvRecoveryPolicy.remainingBudgetSeconds(initialSub.outageStartedAtMs, curMs)
                updateSnapshot { snap ->
                    snap.copy(
                        active = true,
                        phase = TheaterSessionPhase.RECOVERING,
                        recoveryAttempt = attempt + 1,
                        recoveryRemainingSeconds = remSec,
                        canRetryRoom = true,
                        banner = TheaterHudBanner(code = initialSub.code, message = msg, retryable = true),
                        telemetry = snap.telemetry.copy(
                            state = "recovering",
                            lastFaultStage = initialSub.stage,
                            lastFaultCode = initialSub.code,
                        ),
                    )
                }
                if (waitMs > 0L) {
                    delay(scaledDelayMs(waitMs))
                }
                val latestCfg = recoverableConfig ?: config
                val livePosUs = (masterFlow.value?.currentPositionMs() ?: (latestCfg.initialTargetPtsUs / 1_000L)) * 1_000L
                val reconnectCfg = latestCfg.copy(
                    initialTargetPtsUs = livePosUs,
                    forceTakeover = SplitAvRecoveryPolicy.shouldUseForceTakeoverOnReconnect(lastFaultCode),
                    startPaused = !SplitAvRecoveryPolicy.shouldAutoResumeAfterRecovery(pauseOwnershipBeforeOutage),
                )
                val ok = startInternal(config = reconnectCfg, isAutoReconnectAttempt = true)
                if (ok) {
                    return@launch
                }
                if (_theaterSnapshot.value?.phase == TheaterSessionPhase.RECOVERY_PROMPT ||
                    _theaterSnapshot.value?.phase == TheaterSessionPhase.FOLDED_BACK_LOCAL ||
                    _theaterSnapshot.value?.phase == TheaterSessionPhase.IDLE
                ) {
                    return@launch
                }
                attempt++
            }
        }
    }

    private fun enterRecoveryPrompt(
        stage: String,
        code: String,
        retryable: Boolean,
        requiresRepair: Boolean = false,
        customMessage: String? = null,
    ) {
        recoveryJob?.cancel()
        recoveryJob = null
        recoverySubState = SplitAvRecoveryPolicy.RecoverySubState.None
        outageStartedAtMs = null
        lastFaultStage = stage
        lastFaultCode = code
        pauseVideoForRecovery()
        _state.value = SplitAvController.State.Degraded
        val roomName = (recoverableConfig ?: activeConfig)?.receiver?.name ?: _theaterSnapshot.value?.serverName ?: "Theater Room"
        val message = customMessage ?: TheaterHudHelpers.formatFaultMessage(stage, code, roomName)
        val canRetry = recoverableConfig != null && !requiresRepair && retryable
        updateSnapshot { snap ->
            snap.copy(
                active = false,
                phase = TheaterSessionPhase.RECOVERY_PROMPT,
                recoveryAttempt = 0,
                recoveryRemainingSeconds = null,
                canRetryRoom = canRetry,
                banner = TheaterHudBanner(
                    code = code,
                    message = message,
                    retryable = retryable && canRetry,
                    requiresRepair = requiresRepair,
                ),
                telemetry = snap.telemetry.copy(
                    state = "interrupted",
                    lastFaultStage = stage,
                    lastFaultCode = code,
                ),
            )
        }
    }

    private suspend fun handleRpcFailure(
        config: SendspinAvrSessionConfig,
        e: SendspinAvrRpcException,
        foldBack: Boolean,
        master: SplitAvVideoMaster? = masterFlow.value,
    ) {
        Timber.tag(TAG).w(e, "RPC failure code=%s session_id=%s", e.code, config.sessionId)
        val serverId = normalizedServerId(config.receiver.id)
        if (e.code == "auth_invalid") {
            onAuthInvalid(serverId)
        }
        if (e.code == "session_busy") {
            return
        }
        if (foldBack) {
            foldBackToLocalPlayback(master, e.code)
        } else {
            tearDownTransportLocked(reason = e.code, stopRemote = false)
            enterRecoveryPrompt(
                stage = if (e.code == "codec_unsupported") "decode" else "transport",
                code = e.code,
                retryable = SplitAvRecoveryPolicy.isReleaseReasonRetryable(e.code, e.retryable),
                requiresRepair = e.code == "auth_invalid" || e.code == "tls_pin_mismatch",
                customMessage = when (e.code) {
                    "tls_pin_mismatch" -> "Theater AVR TLS certificate changed — re-pair to confirm."
                    "auth_invalid" -> "Room pairing expired — re-pair required"
                    else -> e.rpcMessage
                },
            )
        }
    }

    private suspend fun foldBackToLocalPlayback(
        master: SplitAvVideoMaster?,
        reason: String,
    ) {
        sessionGeneration.incrementAndGet()
        withContext(NonCancellable) {
            recoveryJob?.cancel()
            recoveryJob = null
            recoverySubState = SplitAvRecoveryPolicy.RecoverySubState.None
            outageStartedAtMs = null
            pauseOwnership = PauseOwnership.NONE
            cancelJobsForRestart(keepRecoveryJob = false)
            tearDownTransportLocked(reason = reason, stopRemote = true)
            _state.value = SplitAvController.State.Idle
            _lastDriftMs.value = null
            activeFsmState = "idle"
            hasRemoteSessionStarted = false
            previousRendererMode = null
            SplitAvSessionRegistry.setActive(null)
            master?.let {
                it.setPlaybackSpeed(1.0f)
                it.setAudioMuted(false)
                it.foldBackToLocal()
                if (!it.isPlaying.value && pauseOwnershipBeforeOutage != PauseOwnership.USER_PAUSED) {
                    it.resumeFromMaster()
                }
            }
            updateSnapshot { snap ->
                snap.copy(
                    active = false,
                    phase = TheaterSessionPhase.FOLDED_BACK_LOCAL,
                    recoveryAttempt = 0,
                    recoveryRemainingSeconds = null,
                    canRetryRoom = recoverableConfig != null,
                    banner = null,
                    telemetry = snap.telemetry.copy(state = "folded_back_local"),
                )
            }
            activeConfig = null
        }
    }

    override suspend fun pause() {
        if (_state.value !in ACTIVE_STATES) return
        val transport = activeTransport ?: return
        val config = activeConfig ?: return
        pauseOwnership = PauseOwnership.USER_PAUSED
        masterFlow.value?.let { master ->
            if (master.isPlaying.value) {
                isMachinePaused = true
                master.pauseFromMaster()
            }
        }
        videoTimingJob?.cancel()
        videoTimingJob = null
        activeFsmState = "paused"
        val seq = barrierSeq.incrementAndGet()
        runCatching { transport.pause(config.sessionId, seq, flush = true) }
    }

    override suspend fun resume() {
        if (_state.value !in ACTIVE_STATES) return
        val phase = _theaterSnapshot.value?.phase ?: TheaterSessionPhase.IDLE
        if (SplitAvRecoveryPolicy.shouldIgnorePlaybackToggleDuring(phase)) return
        val master = masterFlow.value ?: return
        val transport = activeTransport ?: return
        val config = activeConfig ?: return
        pauseOwnership = PauseOwnership.SYSTEM_HOLD_BARRIER
        launchBarrier(sessionGeneration.get(), master, transport, config, master.currentPositionMs())
    }

    override suspend fun seekTo(positionMs: Long) {
        if (_state.value !in ACTIVE_STATES) return
        val phase = _theaterSnapshot.value?.phase ?: TheaterSessionPhase.IDLE
        if (SplitAvRecoveryPolicy.shouldIgnorePlaybackToggleDuring(phase)) return
        val master = masterFlow.value ?: return
        val transport = activeTransport ?: return
        val config = activeConfig ?: return
        val seq = barrierSeq.incrementAndGet()
        runCatching { transport.pause(config.sessionId, seq, flush = true) }
        launchBarrier(sessionGeneration.get(), master, transport, config, positionMs.coerceAtLeast(0L))
    }

    override fun currentMasterPositionMs(): Long? {
        if (_state.value !in ACTIVE_STATES) return null
        return masterFlow.value?.currentPositionMs()
    }

    override suspend fun endFromMaster() {
        foldBackToLocalPlayback(masterFlow.value, "fold_back")
    }

    override suspend fun endByReceiver() {
        foldBackToLocalPlayback(masterFlow.value, "receiver_ended")
    }

    override suspend fun stop(reason: String) {
        stopInternal(reason = reason, preserveBanner = false)
    }

    private suspend fun stopInternal(reason: String, preserveBanner: Boolean) {
        sessionGeneration.incrementAndGet()
        withContext(NonCancellable) {
            recoveryJob?.cancel()
            recoveryJob = null
            recoverySubState = SplitAvRecoveryPolicy.RecoverySubState.None
            outageStartedAtMs = null
            pauseOwnership = PauseOwnership.NONE
            cancelJobsForRestart(keepRecoveryJob = false)
            tearDownTransportLocked(reason = reason, stopRemote = true)
            _state.value = SplitAvController.State.Idle
            _lastDriftMs.value = null
            activeFsmState = "idle"
            hasRemoteSessionStarted = false
            previousRendererMode = null
            SplitAvSessionRegistry.setActive(null)
            _theaterSnapshot.value = if (preserveBanner) {
                _theaterSnapshot.value?.copy(
                    active = false,
                    phase = TheaterSessionPhase.RECOVERY_PROMPT,
                    canRetryRoom = recoverableConfig != null,
                    telemetry = _theaterSnapshot.value!!.telemetry.copy(state = "idle"),
                )
            } else {
                recoverableConfig = null
                null
            }
            activeConfig = null
        }
    }

    override fun onMasterDisconnected(userExit: Boolean) {
        val gen = sessionGeneration.get()
        if (_state.value == SplitAvController.State.Idle && !hasRecoverableSession()) return
        if (userExit) {
            graceStopJob?.cancel()
            graceStopJob = null
            scope.launch { stop("activity_exit") }
            return
        }
        val transport = activeTransport ?: return
        val config = activeConfig ?: return
        if (graceStopJob?.isActive == true) return
        videoTimingJob?.cancel()
        videoTimingJob = null
        activeFsmState = "paused"
        val pauseSeq = barrierSeq.incrementAndGet()
        scope.launch {
            runCatching { transport.pause(config.sessionId, pauseSeq, flush = true) }
        }
        graceStopJob = scope.launch {
            delay(disconnectGraceMs)
            if (sessionGeneration.get() == gen && masterFlow.value == null && _state.value in ACTIVE_STATES) {
                Timber.tag(TAG).w("Master stayed disconnected for %d ms; stopping session_id=%s", disconnectGraceMs, config.sessionId)
                stop("master_lost")
            }
        }
    }

    override suspend fun handleTheaterClientEvent(event: TheaterClientEvent) {
        if (event is TheaterClientEvent.ReconnectRequested) {
            val cfg = recoverableConfig ?: activeConfig ?: return
            masterFlow.value?.setAudioMuted(true)
            val posUs = (masterFlow.value?.currentPositionMs() ?: (cfg.initialTargetPtsUs / 1_000L)) * 1_000L
            start(
                cfg.copy(
                    initialTargetPtsUs = posUs,
                    forceTakeover = true,
                    startPaused = false,
                ),
            )
            return
        }
        if (event is TheaterClientEvent.FoldBackRequested) {
            foldBackToLocalPlayback(masterFlow.value, "fold_back")
            return
        }
        if (event is TheaterClientEvent.ConfirmTakeover) {
            val cfg = recoverableConfig ?: activeConfig ?: return
            if (event.confirm) {
                masterFlow.value?.setAudioMuted(true)
                val posUs = (masterFlow.value?.currentPositionMs() ?: (cfg.initialTargetPtsUs / 1_000L)) * 1_000L
                start(cfg.copy(initialTargetPtsUs = posUs, forceTakeover = true, startPaused = false))
            } else {
                foldBackToLocalPlayback(masterFlow.value, "takeover_declined")
            }
            return
        }
        if (event is TheaterClientEvent.SetClientDisplayOffset) {
            val clampedMs = event.offsetMs.coerceIn(MIN_CLIENT_DISPLAY_OFFSET_MS, MAX_CLIENT_DISPLAY_OFFSET_MS)
            onClientDisplayOffsetChanged(clampedMs)
            val offsetUs = clampedMs * 1_000L
            activeConfig = activeConfig?.copy(clientDisplayOffsetUs = offsetUs)
            recoverableConfig = recoverableConfig?.copy(clientDisplayOffsetUs = offsetUs)
            updateSnapshot { s -> s.copy(clientDisplayOffsetMs = clampedMs) }
            val cfg = activeConfig
            val transport = activeTransport
            val master = masterFlow.value
            if (cfg != null && transport != null && master != null && activeFsmState == "playing") {
                launchBarrier(
                    gen = sessionGeneration.get(),
                    master = master,
                    transport = transport,
                    config = cfg,
                    targetPositionMs = master.currentPositionMs(),
                    reason = REASON_SYNC_CALIBRATION,
                )
            }
            return
        }
        if (event is TheaterClientEvent.ResetTheaterSyncDelays) {
            syncDelayDebounceJob?.cancel()
            syncDelayDebounceJob = null
            clearAutoSyncUndo(clearStatus = true)
            val cfg = activeConfig ?: recoverableConfig ?: return
            val client = httpClient ?: return
            val endpoint = SendspinAvrHttpClient.Endpoint(
                host = cfg.receiver.host,
                port = cfg.receiver.port,
                useTls = cfg.receiver.useTls,
                roomId = cfg.receiver.roomId,
                tlsSpkiSha256 = cfg.tlsSpkiSha256,
            )
            when (val res = client.deleteSyncDelays(endpoint, cfg.bearerToken, endpoint.roomId, event.key)) {
                is SendspinAvrHttpClient.HttpResult.Success -> {
                    val label = if (event.key == null) {
                        "Reset learned sync delays for ${cfg.receiver.name}"
                    } else {
                        "Removed saved sync delay for ${cfg.receiver.name}"
                    }
                    updateSnapshot { s -> s.copy(lastToast = label) }
                    val transport = activeTransport
                    val master = masterFlow.value
                    if (activeConfig != null && transport != null && master != null && activeFsmState == "playing") {
                        launchBarrier(
                            gen = sessionGeneration.get(),
                            master = master,
                            transport = transport,
                            config = activeConfig!!,
                            targetPositionMs = master.currentPositionMs(),
                            reason = REASON_SYNC_CALIBRATION,
                        )
                    }
                }
                is SendspinAvrHttpClient.HttpResult.Error -> {
                    Timber.tag(TAG).w("deleteSyncDelays failed code=%s msg=%s", res.errorCode, res.message)
                    updateSnapshot { s -> s.copy(lastToast = "Failed to reset sync delays: ${res.message}") }
                }
            }
            return
        }
        if (event is TheaterClientEvent.AutoSyncStatusUpdate) {
            updateSnapshot { s -> s.copy(autoSync = event.status) }
            return
        }
        if (event is TheaterClientEvent.AutoSyncStartRequested) {
            val cfg = activeConfig
            val tr = activeTransport
            if (cfg == null || tr == null || activeFsmState != "playing") {
                SplitAvTheaterBridge.emitAutoSyncPrepared(
                    AutoSyncPreparedReply(
                        syncAttemptId = event.syncAttemptId,
                        errorCode = "sync_discontinuity",
                        errorMessage = "Auto-Sync requires active playing audio",
                    ),
                )
                return
            }
            updateSnapshot { s ->
                s.copy(autoSync = TheaterAutoSyncStatus(TheaterAutoSyncState.PREPARING, "Preparing Auto-Sync…"))
            }
            val armedAtUs = clockUs()
            val armResult = runCatching {
                val armOk = tr.armSyncReference(cfg.sessionId, event.durationMs)
                val clockSnap = tr.runBurstSync(samples = 5)
                armOk to clockSnap
            }
            armResult.onSuccess { (armOk, clockSnap) ->
                SplitAvTheaterBridge.emitAutoSyncPrepared(
                    AutoSyncPreparedReply(
                        syncAttemptId = event.syncAttemptId,
                        thetaUs = clockSnap.thetaUs,
                        clockUncertaintyUs = clockSnap.uncertaintyUs,
                        barrierSeq = armOk.barrierSeq,
                        armedAtBoottimeUs = armedAtUs,
                    ),
                )
            }.onFailure { err ->
                val code = (err as? SendspinAvrRpcException)?.code ?: "internal_error"
                Timber.tag(TAG).w(err, "Auto-Sync arm/burst failed attempt=%s", event.syncAttemptId)
                SplitAvTheaterBridge.emitAutoSyncPrepared(
                    AutoSyncPreparedReply(
                        syncAttemptId = event.syncAttemptId,
                        errorCode = code,
                        errorMessage = err.message,
                    ),
                )
            }
            return
        }
        if (event is TheaterClientEvent.AutoSyncReferenceRequested) {
            val cfg = activeConfig
            val client = httpClient
            if (cfg == null || client == null) {
                SplitAvTheaterBridge.emitAutoSyncReference(
                    AutoSyncReferenceReply(
                        syncAttemptId = event.syncAttemptId,
                        errorCode = "sync_discontinuity",
                        errorMessage = "No active Theater session for Auto-Sync reference",
                    ),
                )
                return
            }
            val endpoint = SendspinAvrHttpClient.Endpoint(
                host = cfg.receiver.host,
                port = cfg.receiver.port,
                useTls = cfg.receiver.useTls,
                roomId = cfg.receiver.roomId,
                tlsSpkiSha256 = cfg.tlsSpkiSha256,
            )
            when (
                val res = client.fetchSyncReference(
                    endpoint = endpoint,
                    bearerToken = cfg.bearerToken,
                    sessionId = cfg.sessionId,
                    windowStartAvrUs = event.windowStartAvrUs,
                    windowEndAvrUs = event.windowEndAvrUs,
                    barrierSeq = event.barrierSeq,
                )
            ) {
                is SendspinAvrHttpClient.HttpResult.Success -> {
                    val v = res.value
                    SplitAvTheaterBridge.emitAutoSyncReference(
                        AutoSyncReferenceReply(
                            syncAttemptId = event.syncAttemptId,
                            pcm8kLeI16Bytes = v.pcm8kLeI16Bytes,
                            refStartAvrUs = v.refStartAvrUs,
                            sampleRateHz = v.sampleRateHz,
                            barrierSeq = v.barrierSeq,
                            driftEditEpoch = v.driftEditEpoch,
                            appliedHwDelayUs = v.appliedHwDelayUs,
                            airFlightUs = v.airFlightUs,
                            outputMode = v.outputMode,
                            codecFamily = v.codecFamily,
                        ),
                    )
                }
                is SendspinAvrHttpClient.HttpResult.Error -> {
                    SplitAvTheaterBridge.emitAutoSyncReference(
                        AutoSyncReferenceReply(
                            syncAttemptId = event.syncAttemptId,
                            errorCode = res.errorCode,
                            errorMessage = res.message,
                        ),
                    )
                }
            }
            return
        }
        if (event is TheaterClientEvent.AutoSyncResult) {
            // Numeric-only structured telemetry (zero raw audio samples).
            Timber.tag(TAG).i(
                "auto_sync.result sync_attempt_id=%s output_mode=%s codec_family=%s mic_source=%s routed_device_type=%d clock_uncertainty_us=%d ref_rms_dbfs=%.1f mic_rms_dbfs=%.1f psr=%.2f subwindow_spread_us=%d measured_lag_us=%d applied_delay_us=%d accepted=%b reject_reason=%s",
                event.syncAttemptId,
                event.outputMode,
                event.codecFamily,
                event.micSource,
                event.routedDeviceType,
                event.clockUncertaintyUs,
                event.refRmsDbfs,
                event.micRmsDbfs,
                event.psr,
                event.subwindowSpreadUs,
                event.measuredLagUs,
                event.recommendedHwDelayUs,
                event.accepted,
                event.rejectReason ?: "none",
            )
            if (!event.accepted) {
                scheduleAutoSyncStatusClear(AUTO_SYNC_FAILURE_DISMISS_MS)
                return
            }
            if (event.withinDeadband) {
                val lagMs = kotlin.math.abs(event.measuredLagUs) / 1_000L
                updateSnapshot { s ->
                    s.copy(
                        autoSync = TheaterAutoSyncStatus(
                            state = TheaterAutoSyncState.SUCCEEDED,
                            message = "Already in sync (±${lagMs} ms)",
                            canUndo = false,
                        ),
                    )
                }
                scheduleAutoSyncStatusClear(AUTO_SYNC_DEADBAND_DISMISS_MS)
                return
            }
            val cfg = activeConfig ?: return
            val tr = activeTransport ?: return
            val snapBefore = _theaterSnapshot.value
            val priorSource = snapBefore?.telemetry?.hwDelaySource
            val priorDelayUs = (snapBefore?.telemetry?.effectiveHwDelayUs ?: event.appliedHwDelayUs)
                .coerceIn(0L, MAX_HW_DELAY_US)
            val hadPriorLearned = priorSource != null && priorSource != "default"
            val newDelayUs = event.recommendedHwDelayUs.coerceIn(0L, MAX_HW_DELAY_US)
            val gen = sessionGeneration.get()
            runCatching {
                tr.setSyncDelay(
                    sessionId = cfg.sessionId,
                    delayUs = newDelayUs,
                    persist = true,
                    source = "auto_sync",
                    confidence = event.confidence,
                )
            }.onSuccess { ok ->
                autoSyncUndoRecord = AutoSyncUndoRecord(
                    delayKey = ok.delayKey,
                    priorDelayUs = priorDelayUs,
                    priorSource = priorSource,
                    hadPriorLearnedEntry = hadPriorLearned,
                    expiresAtMs = nowMs() + AUTO_SYNC_UNDO_TTL_MS,
                )
                val deltaMs = (ok.appliedDelayUs - priorDelayUs) / 1_000L
                val deltaLabel = if (deltaMs >= 0) "+${deltaMs} ms" else "${deltaMs} ms"
                updateSnapshot { s ->
                    s.copy(
                        telemetry = s.telemetry.copy(
                            effectiveHwDelayUs = ok.appliedDelayUs,
                            delayKey = ok.delayKey,
                            hwDelaySource = "auto_sync",
                        ),
                        autoSync = TheaterAutoSyncStatus(
                            state = TheaterAutoSyncState.SUCCEEDED,
                            message = "Synced (${ok.appliedDelayUs / 1_000L} ms, $deltaLabel)",
                            canUndo = true,
                        ),
                    )
                }
                scheduleAutoSyncStatusClear(AUTO_SYNC_UNDO_TTL_MS)
                val master = masterFlow.value
                if (sessionGeneration.get() == gen && master != null && activeFsmState == "playing") {
                    launchBarrier(
                        gen = gen,
                        master = master,
                        transport = tr,
                        config = cfg,
                        targetPositionMs = master.currentPositionMs(),
                        reason = REASON_SYNC_CALIBRATION,
                    )
                }
            }.onFailure { err ->
                Timber.tag(TAG).w(err, "Auto-Sync set_sync_delay failed attempt=%s", event.syncAttemptId)
                updateSnapshot { s ->
                    s.copy(
                        autoSync = TheaterAutoSyncStatus(
                            state = TheaterAutoSyncState.FAILED,
                            message = err.message ?: "Failed to save Auto-Sync delay",
                            canUndo = false,
                        ),
                    )
                }
                scheduleAutoSyncStatusClear(AUTO_SYNC_FAILURE_DISMISS_MS)
            }
            return
        }
        if (event is TheaterClientEvent.UndoAutoSyncRequested) {
            val rec = autoSyncUndoRecord ?: return
            if (nowMs() > rec.expiresAtMs) {
                clearAutoSyncUndo(clearStatus = true)
                return
            }
            clearAutoSyncUndo(clearStatus = true)
            val cfg = activeConfig ?: recoverableConfig ?: return
            val tr = activeTransport
            val gen = sessionGeneration.get()
            if (rec.hadPriorLearnedEntry) {
                tr?.let { active ->
                    runCatching {
                        active.setSyncDelay(
                            sessionId = cfg.sessionId,
                            delayUs = rec.priorDelayUs,
                            persist = true,
                            source = rec.priorSource ?: "manual",
                        )
                    }.onSuccess { ok ->
                        updateSnapshot { s ->
                            s.copy(
                                telemetry = s.telemetry.copy(
                                    effectiveHwDelayUs = ok.appliedDelayUs,
                                    delayKey = ok.delayKey,
                                    hwDelaySource = rec.priorSource ?: "manual",
                                ),
                                lastToast = "Restored previous sync delay (${ok.appliedDelayUs / 1_000L} ms)",
                            )
                        }
                    }
                }
            } else {
                val endpoint = SendspinAvrHttpClient.Endpoint(
                    host = cfg.receiver.host,
                    port = cfg.receiver.port,
                    useTls = cfg.receiver.useTls,
                    roomId = cfg.receiver.roomId,
                    tlsSpkiSha256 = cfg.tlsSpkiSha256,
                )
                httpClient?.deleteSyncDelays(endpoint, cfg.bearerToken, endpoint.roomId, rec.delayKey)
                tr?.let { active ->
                    runCatching {
                        active.setSyncDelay(
                            sessionId = cfg.sessionId,
                            delayUs = rec.priorDelayUs,
                            persist = false,
                            source = "manual",
                        )
                    }
                }
                updateSnapshot { s ->
                    s.copy(
                        telemetry = s.telemetry.copy(
                            effectiveHwDelayUs = rec.priorDelayUs,
                            hwDelaySource = "default",
                        ),
                        lastToast = "Undid Auto-Sync adjustment",
                    )
                }
            }
            val master = masterFlow.value
            if (activeConfig != null && tr != null && master != null && activeFsmState == "playing") {
                launchBarrier(
                    gen = gen,
                    master = master,
                    transport = tr,
                    config = activeConfig!!,
                    targetPositionMs = master.currentPositionMs(),
                    reason = REASON_SYNC_CALIBRATION,
                )
            }
            return
        }
        val config = activeConfig ?: return
        val transport = activeTransport
        when (event) {
            is TheaterClientEvent.AdjustTheaterSyncDelay -> {
                clearAutoSyncUndo(clearStatus = false)
                val active = transport ?: return
                val clampedUs = event.delayUs.coerceIn(0L, MAX_HW_DELAY_US)
                updateSnapshot { s ->
                    s.copy(
                        telemetry = s.telemetry.copy(
                            effectiveHwDelayUs = clampedUs,
                            hwDelaySource = if (event.persist) event.source else s.telemetry.hwDelaySource,
                        ),
                    )
                }
                if (event.persist) {
                    syncDelayDebounceJob?.cancel()
                    syncDelayDebounceJob = null
                    applySyncDelayAndResync(
                        gen = sessionGeneration.get(),
                        config = config,
                        transport = active,
                        delayUs = clampedUs,
                        persist = true,
                        source = event.source,
                        confidence = event.confidence,
                    )
                } else {
                    val gen = sessionGeneration.get()
                    syncDelayDebounceJob?.cancel()
                    syncDelayDebounceJob = scope.launch {
                        delay(syncDelayDebounceMs)
                        if (sessionGeneration.get() == gen && activeTransport === active) {
                            applySyncDelayAndResync(
                                gen = gen,
                                config = config,
                                transport = active,
                                delayUs = clampedUs,
                                persist = false,
                                source = event.source,
                                confidence = event.confidence,
                            )
                        }
                    }
                }
            }
            is TheaterClientEvent.SetVolume -> transport?.let {
                runCatching {
                    val ok = it.setVolume(config.sessionId, event.volume, event.muted)
                    updateSnapshot { s -> s.copy(masterVolume = ok.masterVolume, muted = ok.muted) }
                }
            }
            is TheaterClientEvent.SetMuted -> transport?.let {
                val vol = _theaterSnapshot.value?.masterVolume ?: 1.0
                runCatching {
                    val ok = it.setVolume(config.sessionId, vol, event.muted)
                    updateSnapshot { s -> s.copy(masterVolume = ok.masterVolume, muted = ok.muted) }
                }
            }
            is TheaterClientEvent.CecVolumeStep -> transport?.let {
                runCatching { it.setVolume(config.sessionId, 0.0, false, cecStep = event.action) }
            }
            is TheaterClientEvent.SetEqBypass -> transport?.let {
                runCatching {
                    val ok = it.setEqBypass(config.sessionId, event.bypass)
                    updateSnapshot { s ->
                        s.copy(
                            eqBypass = ok.eqBypass,
                            telemetry = s.telemetry.copy(eqBypass = ok.eqBypass, dspGroupDelayUs = ok.dspGroupDelayUs),
                        )
                    }
                }
            }
            is TheaterClientEvent.SetUpmixMode -> transport?.let {
                runCatching {
                    val ok = it.setUpmixMode(config.sessionId, event.mode)
                    updateSnapshot { s -> s.copy(upmixMode = ok.upmixMode) }
                }
            }
            is TheaterClientEvent.SetLcrScreenLockPref -> {
                onLcrScreenLockChanged(event.enabled)
                updateSnapshot { s -> s.copy(lcrScreenLockEnabled = event.enabled) }
            }
            is TheaterClientEvent.CenterSnap -> transport?.let {
                runCatching { it.centerSnap(config.sessionId, event.durationMs, event.gainDbfs) }
            }
            is TheaterClientEvent.AudioTrackChanged -> {
                val master = masterFlow.value ?: return
                val active = transport ?: return
                performAudioTrackSwitch(
                    gen = sessionGeneration.get(),
                    master = master,
                    transport = active,
                    config = config,
                    audioStreamIndex = event.mediaStreamIndex,
                    codec = event.codec,
                )
            }
            is TheaterClientEvent.MediaItemChanged -> {
                val master = masterFlow.value ?: return
                val active = transport ?: return
                performMediaItemTransition(
                    gen = sessionGeneration.get(),
                    master = master,
                    transport = active,
                    config = config,
                    itemId = event.itemId,
                    mediaSourceId = event.mediaSourceId,
                    audioStreamIndex = event.audioStreamIndex,
                )
            }
            is TheaterClientEvent.SwitchRoom -> Unit
            is TheaterClientEvent.BufferingStall -> Unit
            is TheaterClientEvent.ConfirmTakeover,
            TheaterClientEvent.ReconnectRequested,
            TheaterClientEvent.FoldBackRequested,
            is TheaterClientEvent.ResetTheaterSyncDelays,
            is TheaterClientEvent.SetClientDisplayOffset,
            is TheaterClientEvent.AutoSyncStartRequested,
            is TheaterClientEvent.AutoSyncReferenceRequested,
            is TheaterClientEvent.AutoSyncResult,
            is TheaterClientEvent.AutoSyncStatusUpdate,
            TheaterClientEvent.UndoAutoSyncRequested,
            -> Unit
        }
    }

    private fun scheduleAutoSyncStatusClear(delayMs: Long) {
        autoSyncUndoExpiryJob?.cancel()
        autoSyncUndoExpiryJob = scope.launch {
            delay(scaledDelayMs(delayMs))
            autoSyncUndoRecord = null
            updateSnapshot { s -> s.copy(autoSync = TheaterAutoSyncStatus()) }
        }
    }

    private suspend fun applySyncDelayAndResync(
        gen: Long,
        config: SendspinAvrSessionConfig,
        transport: SendspinAvrTransport,
        delayUs: Long,
        persist: Boolean,
        source: String,
        confidence: Double?,
    ) {
        if (sessionGeneration.get() != gen) return
        val result = runCatching {
            transport.setSyncDelay(
                sessionId = config.sessionId,
                delayUs = delayUs,
                persist = persist,
                source = source,
                confidence = confidence,
            )
        }
        result.onSuccess { ok ->
            updateSnapshot { s ->
                s.copy(
                    telemetry = s.telemetry.copy(
                        effectiveHwDelayUs = ok.appliedDelayUs,
                        delayKey = ok.delayKey,
                        hwDelaySource = if (ok.persisted) source else s.telemetry.hwDelaySource,
                    ),
                    lastToast = if (ok.persisted) {
                        "Saved ${ok.appliedDelayUs / 1_000L} ms sync delay for ${config.receiver.name}"
                    } else {
                        s.lastToast
                    },
                )
            }
            val master = masterFlow.value
            if (sessionGeneration.get() == gen && master != null && activeFsmState == "playing") {
                launchBarrier(
                    gen = gen,
                    master = master,
                    transport = transport,
                    config = config,
                    targetPositionMs = master.currentPositionMs(),
                    reason = REASON_SYNC_CALIBRATION,
                )
            }
        }.onFailure { err ->
            Timber.tag(TAG).w(err, "room.set_sync_delay failed session_id=%s", config.sessionId)
            updateSnapshot { s ->
                s.copy(lastToast = err.message ?: "Unable to update Theater sync delay")
            }
        }
    }

    override fun shutdown() {
        sessionGeneration.incrementAndGet()
        cancelJobsForRestart(keepRecoveryJob = false)
        activeTransport?.disconnect()
        activeTransport = null
        activeConfig = null
        recoverableConfig = null
        scope.cancel()
    }

    private fun cancelJobsForRestart(keepRecoveryJob: Boolean = false) {
        if (!keepRecoveryJob) {
            recoveryJob?.cancel()
            recoveryJob = null
        }
        graceStopJob?.cancel()
        graceStopJob = null
        seekDebounceJob?.cancel()
        seekDebounceJob = null
        syncDelayDebounceJob?.cancel()
        syncDelayDebounceJob = null
        clearAutoSyncUndo(clearStatus = false)
        barrierJob?.cancel()
        barrierJob = null
        videoTimingJob?.cancel()
        videoTimingJob = null
        sessionJob?.cancel()
        sessionJob = null
    }

    private suspend fun tearDownTransportLocked(reason: String, stopRemote: Boolean) {
        val transport = activeTransport ?: return
        val config = activeConfig
        val hadSession = hasRemoteSessionStarted
        hasRemoteSessionStarted = false
        activeTransport = null
        if (stopRemote && hadSession && config != null && transport.connected.value) {
            withTimeoutOrNull(stopTimeoutMs) {
                runCatching { transport.stopSession(config.sessionId, reason, timeoutMs = stopTimeoutMs) }
            }
        }
        transport.disconnect()
    }

    private fun publishBanner(
        code: String,
        message: String,
        retryable: Boolean = false,
        requiresTakeoverConfirm: Boolean = false,
        requiresRepair: Boolean = false,
    ) {
        updateSnapshot {
            it.copy(
                banner = TheaterHudBanner(
                    code = code,
                    message = message,
                    retryable = retryable,
                    requiresTakeoverConfirm = requiresTakeoverConfirm,
                    requiresRepair = requiresRepair,
                ),
            )
        }
    }

    private inline fun updateSnapshot(transform: (TheaterSessionSnapshot) -> TheaterSessionSnapshot) {
        while (true) {
            val current = _theaterSnapshot.value ?: TheaterSessionSnapshot()
            val next = transform(current)
            if (_theaterSnapshot.compareAndSet(_theaterSnapshot.value, next)) return
        }
    }

    private fun normalizedServerId(receiverId: String): String =
        receiverId.removePrefix("SendspinAvr:")

    private companion object {
        const val TAG = "TheaterAudio"
        const val DEFAULT_HEARTBEAT_INTERVAL_MS = 2_000L
        const val DEFAULT_VIDEO_TIMING_INTERVAL_MS = 500L
        const val DEFAULT_SEEK_DEBOUNCE_MS = 150L
        const val DEFAULT_SYNC_DELAY_DEBOUNCE_MS = 350L
        const val DEFAULT_DISCONNECT_GRACE_MS = 1_500L
        const val DEFAULT_BARRIER_TIMEOUT_MS = 5_000L
        const val DEFAULT_INITIAL_FIRST_FRAME_TIMEOUT_MS = 20_000L
        const val DEFAULT_STOP_TIMEOUT_MS = 200L
        const val MIN_CLIENT_LEAD_US = 1_000L
        const val MAX_MISSED_LEAD_RETRIES = 3
        const val RESYNC_WINDOW_MS = 30_000L
        const val MAX_RESYNCS_BEFORE_FOLD_BACK = 4
        const val MAX_HW_DELAY_US = 500_000L
        const val MIN_CLIENT_DISPLAY_OFFSET_MS = -300
        const val MAX_CLIENT_DISPLAY_OFFSET_MS = 300
        const val REASON_SYNC_CALIBRATION = "sync_calibration"
        const val AUTO_SYNC_UNDO_TTL_MS = 30_000L
        const val AUTO_SYNC_FAILURE_DISMISS_MS = 8_000L
        const val AUTO_SYNC_DEADBAND_DISMISS_MS = 6_000L

        val HEARTBEAT_LEASE_STATES = setOf("starting", "awaiting_go", "playing", "paused", "stalled")
        val FOLD_BACK_ERROR_CODES = setOf("codec_unsupported", "speaker_offline_critical", "jellyfin_auth_failed")
        val ACTIVE_STATES = setOf(
            SplitAvController.State.Connecting,
            SplitAvController.State.AwaitingMaster,
            SplitAvController.State.Playing,
            SplitAvController.State.Degraded,
        )
    }
}
