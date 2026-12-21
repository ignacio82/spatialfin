package dev.spatialfin.localsync.engine

import dev.spatialfin.localsync.protocol.HostedItemManifest
import dev.spatialfin.localsync.protocol.LeaveReason
import dev.spatialfin.localsync.protocol.LocalSyncFormFactor
import dev.spatialfin.localsync.protocol.LocalSyncProtocol
import dev.spatialfin.localsync.protocol.LocalSyncSessionState
import dev.spatialfin.localsync.protocol.PauseReason
import dev.spatialfin.localsync.protocol.PeerSummary
import dev.spatialfin.localsync.protocol.RejectCode
import dev.spatialfin.localsync.protocol.SyncWsMessage
import dev.spatialfin.localsync.protocol.TransportAction
import java.util.UUID
import kotlin.math.roundToLong

/**
 * Pure Kotlin Host-authoritative state machine for Local Watch Together (`v = 1`).
 *
 * All time arguments are monotonic milliseconds (`SystemClock.elapsedRealtime()` on Android;
 * injectable fake clock in JVM tests). Every state mutation returns an explicit list of
 * [EngineEffect]s so transport, UI, and player layers execute deterministically with zero hidden
 * timers or Android dependencies.
 */
class LocalSyncEngine(
    val sessionId: String,
    val hostPeerId: String,
    val hostDeviceName: String,
    val hostFormFactor: LocalSyncFormFactor,
    private val commandIdGenerator: () -> String = { UUID.randomUUID().toString() },
) {
    sealed interface EngineEffect {
        data class Broadcast(val message: SyncWsMessage) : EngineEffect

        data class SendToPeer(val peerId: String, val message: SyncWsMessage) : EngineEffect

        /** Instructs the Host's own player to execute a coordinated action. */
        data class HostPlayerPrepare(
            val barrierSeq: Long,
            val itemSeq: Int,
            val targetPosMs: Long,
            val playbackSpeed: Float,
        ) : EngineEffect

        data class HostPlayerStartAt(
            val barrierSeq: Long,
            val targetPosMs: Long,
            val startHostMonoMs: Long,
            val playbackSpeed: Float,
        ) : EngineEffect

        data class HostPlayerPause(
            val reason: PauseReason,
            val actorName: String?,
        ) : EngineEffect

        data object CancelPendingStartRunnable : EngineEffect

        data class ShowBarrierTimeoutBanner(val missingPeerNames: List<String>) : EngineEffect

        data class ShowDisconnectGraceOptions(val disconnectedPeerNames: List<String>) : EngineEffect

        data class PeerCodecUnsupported(val peerName: String, val reason: String) : EngineEffect
    }

    private data class PeerRecord(
        val peerId: String,
        var deviceName: String,
        var formFactor: LocalSyncFormFactor,
        var connected: Boolean = true,
        var buffering: Boolean = false,
        var bufferedDurationMs: Long = 0L,
        var clockCalibrated: Boolean = false,
        var disconnectedAtMonoMs: Long? = null,
        var bufferingSinceMonoMs: Long? = null,
        var rttMs: Long? = null,
    )

    var state: LocalSyncSessionState = LocalSyncSessionState.LOBBY
        private set

    var stateEpoch: Long = 1L
        private set

    var activeItem: HostedItemManifest? = null
        private set

    var playbackSpeed: Float = 1.0f
        private set

    var lastPauseReason: PauseReason? = null
        private set

    var lastActorName: String? = null
        private set

    private val peers = LinkedHashMap<String, PeerRecord>()
    private var currentBarrierSeq: Long = 0L
    private var barrierStartedAtMonoMs: Long? = null
    private var barrierTargetPosMs: Long = 0L
    private var hostReadyForBarrier: Boolean = false
    private val readyPeersForBarrier = LinkedHashSet<String>()
    private var scheduledStartHostMonoMs: Long? = null
    private var coastingStartedAtMonoMs: Long? = null
    private var reconnectGraceUntilMonoMs: Long? = null
    private var bufferingWaitStartedAtMonoMs: Long? = null
    private val seenCommandIds = ArrayDeque<String>()
    private val seenCommandSet = HashSet<String>()

    fun connectedGuestCount(): Int = peers.values.count { it.connected }

    fun totalPeerCount(): Int = 1 + peers.size

    fun canAcceptNewGuest(): Boolean = peers.size < LocalSyncProtocol.MAX_GUESTS

    fun peerSummaries(): List<PeerSummary> =
        buildList {
            add(
                PeerSummary(
                    peerId = hostPeerId,
                    deviceName = hostDeviceName,
                    formFactor = hostFormFactor,
                    isHost = true,
                    connected = true,
                ),
            )
            for (peer in peers.values) {
                add(
                    PeerSummary(
                        peerId = peer.peerId,
                        deviceName = peer.deviceName,
                        formFactor = peer.formFactor,
                        isHost = false,
                        connected = peer.connected,
                        buffering = peer.buffering,
                        rttMs = peer.rttMs,
                    ),
                )
            }
        }

    fun registerGuest(
        peerId: String,
        deviceName: String,
        formFactor: LocalSyncFormFactor,
    ): Boolean {
        val existing = peers[peerId]
        if (existing != null) {
            existing.deviceName = deviceName
            existing.formFactor = formFactor
            existing.connected = true
            existing.disconnectedAtMonoMs = null
            return true
        }
        if (!canAcceptNewGuest()) return false
        peers[peerId] = PeerRecord(
            peerId = peerId,
            deviceName = deviceName,
            formFactor = formFactor,
            connected = true,
        )
        return true
    }

    fun onGuestHello(msg: SyncWsMessage.Hello, nowHostMonoMs: Long): List<EngineEffect> {
        if (!registerGuest(msg.peerId, msg.deviceName, msg.formFactor)) {
            return listOf(
                EngineEffect.SendToPeer(
                    peerId = msg.peerId,
                    message = SyncWsMessage.CommandRejected(
                        sessionId = sessionId,
                        peerId = hostPeerId,
                        stateEpoch = stateEpoch,
                        commandId = nextCommandId(),
                        rejectedCommandId = msg.commandId,
                        code = RejectCode.INVALID_STATE,
                        message = "Session is full (max ${LocalSyncProtocol.MAX_GUESTS} Guests)",
                    ),
                ),
            )
        }
        val effects = mutableListOf<EngineEffect>()
        val item = activeItem
        if (item != null) {
            effects += EngineEffect.SendToPeer(
                peerId = msg.peerId,
                message = SyncWsMessage.LoadItem(
                    sessionId = sessionId,
                    peerId = hostPeerId,
                    stateEpoch = stateEpoch,
                    commandId = nextCommandId(),
                    item = item,
                    startPositionMs = barrierTargetPosMs,
                ),
            )
        }
        if (state == LocalSyncSessionState.COASTING_RECONNECT && allPeersConnected()) {
            state = LocalSyncSessionState.PLAYING
            coastingStartedAtMonoMs = null
            reconnectGraceUntilMonoMs = null
            stateEpoch++
        } else if (state == LocalSyncSessionState.RECONNECTING && allPeersConnected()) {
            reconnectGraceUntilMonoMs = null
        }
        effects += EngineEffect.Broadcast(buildSessionStateMessage())
        return effects
    }

    fun markGuestClockCalibrated(peerId: String, rttMs: Long?) {
        peers[peerId]?.let {
            it.clockCalibrated = true
            it.rttMs = rttMs
        }
    }

    fun publishItem(
        item: HostedItemManifest,
        startPositionMs: Long,
        autoStart: Boolean,
        nowHostMonoMs: Long,
    ): List<EngineEffect> {
        activeItem = item
        barrierTargetPosMs = startPositionMs.coerceAtLeast(0L)
        stateEpoch++
        val effects = mutableListOf<EngineEffect>()
        effects += EngineEffect.CancelPendingStartRunnable
        effects += EngineEffect.Broadcast(
            SyncWsMessage.LoadItem(
                sessionId = sessionId,
                peerId = hostPeerId,
                stateEpoch = stateEpoch,
                commandId = nextCommandId(),
                item = item,
                startPositionMs = barrierTargetPosMs,
            ),
        )
        if (autoStart) {
            effects += startPrepareBarrier(barrierTargetPosMs, nowHostMonoMs)
        } else {
            state = LocalSyncSessionState.PAUSED_USER
            lastPauseReason = PauseReason.USER
            lastActorName = hostDeviceName
            effects += EngineEffect.Broadcast(buildSessionStateMessage())
        }
        return effects
    }

    fun onTransportRequest(
        req: SyncWsMessage.TransportRequest,
        currentHostPosMs: Long,
        nowHostMonoMs: Long,
    ): List<EngineEffect> {
        if (!rememberCommandId(req.commandId)) return emptyList()
        if (state == LocalSyncSessionState.ENDED) return emptyList()

        val actorName = resolveActorName(req.peerId)
        return when (req.action) {
            TransportAction.PLAY -> {
                if (req.stateEpoch != stateEpoch) {
                    return listOf(
                        EngineEffect.SendToPeer(
                            peerId = req.peerId,
                            message = SyncWsMessage.CommandRejected(
                                sessionId = sessionId,
                                peerId = hostPeerId,
                                stateEpoch = stateEpoch,
                                commandId = nextCommandId(),
                                rejectedCommandId = req.commandId,
                                code = RejectCode.STALE_EPOCH,
                                message = "Stale stateEpoch ${req.stateEpoch}; expected $stateEpoch",
                            ),
                        ),
                    )
                }
                if (activeItem == null) return emptyList()
                val targetPos = (req.posMs ?: currentHostPosMs).coerceAtLeast(0L)
                lastPauseReason = null
                lastActorName = actorName
                startPrepareBarrier(targetPos, nowHostMonoMs)
            }

            TransportAction.PAUSE -> {
                val isInterruption = req.reason != PauseReason.USER
                pauseInternal(
                    reason = req.reason,
                    actorName = actorName,
                    isInterruption = isInterruption,
                )
            }

            TransportAction.SEEK, TransportAction.SKIP_INTRO -> {
                val targetPos = (req.posMs ?: currentHostPosMs).coerceAtLeast(0L)
                val wasPlaying =
                    state == LocalSyncSessionState.PLAYING ||
                        state == LocalSyncSessionState.COASTING_RECONNECT ||
                        state == LocalSyncSessionState.SCHEDULED_START ||
                        state == LocalSyncSessionState.PREPARING_BARRIER
                barrierTargetPosMs = targetPos
                if (wasPlaying && activeItem != null) {
                    startPrepareBarrier(targetPos, nowHostMonoMs)
                } else {
                    stateEpoch++
                    listOf(
                        EngineEffect.CancelPendingStartRunnable,
                        EngineEffect.Broadcast(
                            SyncWsMessage.Prepare(
                                sessionId = sessionId,
                                peerId = hostPeerId,
                                stateEpoch = stateEpoch,
                                commandId = nextCommandId(),
                                barrierSeq = ++currentBarrierSeq,
                                itemSeq = activeItem?.itemSeq ?: 0,
                                targetPosMs = targetPos,
                                playbackSpeed = playbackSpeed,
                            ),
                        ),
                        EngineEffect.HostPlayerPrepare(
                            barrierSeq = currentBarrierSeq,
                            itemSeq = activeItem?.itemSeq ?: 0,
                            targetPosMs = targetPos,
                            playbackSpeed = playbackSpeed,
                        ),
                        EngineEffect.Broadcast(buildSessionStateMessage()),
                    )
                }
            }

            TransportAction.SELECT_ITEM -> {
                // Item publication itself happens via publishItem() once Host resolves the file.
                emptyList()
            }
        }
    }

    fun onHostPlayerReady(barrierSeq: Long, nowHostMonoMs: Long): List<EngineEffect> {
        if (state != LocalSyncSessionState.PREPARING_BARRIER || barrierSeq != currentBarrierSeq) {
            return emptyList()
        }
        hostReadyForBarrier = true
        return maybeReleaseBarrier(nowHostMonoMs)
    }

    fun onGuestReady(msg: SyncWsMessage.Ready, nowHostMonoMs: Long): List<EngineEffect> {
        if (!msg.codecSupported) {
            val peerName = resolveActorName(msg.peerId)
            val reason = msg.unsupportedReason ?: "Unsupported video or audio codec"
            return listOf(
                EngineEffect.PeerCodecUnsupported(peerName = peerName, reason = reason),
            ) + pauseInternal(
                reason = PauseReason.PEER_DISCONNECTED,
                actorName = peerName,
                isInterruption = true,
            )
        }
        if (state != LocalSyncSessionState.PREPARING_BARRIER || msg.barrierSeq != currentBarrierSeq) {
            return emptyList()
        }
        readyPeersForBarrier.add(msg.peerId)
        return maybeReleaseBarrier(nowHostMonoMs)
    }

    fun onScheduledStartFired(barrierSeq: Long): List<EngineEffect> {
        if (state != LocalSyncSessionState.SCHEDULED_START || barrierSeq != currentBarrierSeq) {
            return emptyList()
        }
        state = LocalSyncSessionState.PLAYING
        scheduledStartHostMonoMs = null
        stateEpoch++
        return listOf(EngineEffect.Broadcast(buildSessionStateMessage()))
    }

    fun onGuestBufferingState(
        msg: SyncWsMessage.BufferingState,
        currentHostPosMs: Long,
        nowHostMonoMs: Long,
    ): List<EngineEffect> {
        val peer = peers[msg.peerId] ?: return emptyList()
        peer.bufferedDurationMs = msg.bufferedDurationMs
        if (msg.buffering) {
            if (peer.bufferingSinceMonoMs == null) {
                peer.bufferingSinceMonoMs = nowHostMonoMs
            }
            val sustained = (nowHostMonoMs - (peer.bufferingSinceMonoMs ?: nowHostMonoMs)) >= BUFFERING_DEBOUNCE_MS
            if (sustained && !peer.buffering) {
                peer.buffering = true
                if (state == LocalSyncSessionState.PLAYING || state == LocalSyncSessionState.COASTING_RECONNECT) {
                    state = LocalSyncSessionState.BUFFERING_WAIT
                    bufferingWaitStartedAtMonoMs = nowHostMonoMs
                    lastPauseReason = PauseReason.BUFFERING
                    lastActorName = peer.deviceName
                    stateEpoch++
                    return listOf(
                        EngineEffect.CancelPendingStartRunnable,
                        EngineEffect.HostPlayerPause(PauseReason.BUFFERING, peer.deviceName),
                        EngineEffect.Broadcast(buildSessionStateMessage()),
                    )
                }
            }
            return emptyList()
        } else {
            peer.buffering = false
            peer.bufferingSinceMonoMs = null
            if (state == LocalSyncSessionState.BUFFERING_WAIT && peers.values.none { it.connected && it.buffering }) {
                bufferingWaitStartedAtMonoMs = null
                lastPauseReason = null
                return startPrepareBarrier(currentHostPosMs, nowHostMonoMs)
            }
            return emptyList()
        }
    }

    fun onGuestSocketDisconnected(peerId: String, nowHostMonoMs: Long): List<EngineEffect> {
        val peer = peers[peerId] ?: return emptyList()
        peer.connected = false
        peer.disconnectedAtMonoMs = nowHostMonoMs
        peer.buffering = false
        peer.bufferingSinceMonoMs = null

        if (state == LocalSyncSessionState.PLAYING &&
            peer.clockCalibrated &&
            peer.bufferedDurationMs > COASTING_MIN_BUFFER_MS
        ) {
            state = LocalSyncSessionState.COASTING_RECONNECT
            coastingStartedAtMonoMs = nowHostMonoMs
            reconnectGraceUntilMonoMs = nowHostMonoMs + DISCONNECT_GRACE_MS
            stateEpoch++
            return listOf(EngineEffect.Broadcast(buildSessionStateMessage()))
        }

        if (state == LocalSyncSessionState.PLAYING ||
            state == LocalSyncSessionState.SCHEDULED_START ||
            state == LocalSyncSessionState.PREPARING_BARRIER ||
            state == LocalSyncSessionState.COASTING_RECONNECT
        ) {
            state = LocalSyncSessionState.RECONNECTING
            coastingStartedAtMonoMs = null
            reconnectGraceUntilMonoMs = nowHostMonoMs + DISCONNECT_GRACE_MS
            lastPauseReason = PauseReason.PEER_DISCONNECTED
            lastActorName = peer.deviceName
            stateEpoch++
            return listOf(
                EngineEffect.CancelPendingStartRunnable,
                EngineEffect.HostPlayerPause(PauseReason.PEER_DISCONNECTED, peer.deviceName),
                EngineEffect.Broadcast(buildSessionStateMessage()),
            )
        }
        return listOf(EngineEffect.Broadcast(buildSessionStateMessage()))
    }

    fun onGuestLeave(msg: SyncWsMessage.Leave): List<EngineEffect> {
        peers.remove(msg.peerId)
        readyPeersForBarrier.remove(msg.peerId)
        stateEpoch++
        return listOf(EngineEffect.Broadcast(buildSessionStateMessage()))
    }

    fun onTick(nowHostMonoMs: Long): List<EngineEffect> {
        val effects = mutableListOf<EngineEffect>()

        // 1. Barrier 10 s timeout
        if (state == LocalSyncSessionState.PREPARING_BARRIER) {
            val started = barrierStartedAtMonoMs
            if (started != null && (nowHostMonoMs - started) >= BARRIER_TIMEOUT_MS) {
                val missing = peers.values
                    .filter { it.connected && it.peerId !in readyPeersForBarrier }
                    .map { it.deviceName }
                if (missing.isNotEmpty() || !hostReadyForBarrier) {
                    effects += EngineEffect.ShowBarrierTimeoutBanner(missing)
                }
            }
        }

        // 2. Non-pausing COASTING_RECONNECT cap (10 s) or empty buffer -> paused RECONNECTING
        if (state == LocalSyncSessionState.COASTING_RECONNECT) {
            val coastStart = coastingStartedAtMonoMs ?: nowHostMonoMs
            val coastElapsed = nowHostMonoMs - coastStart
            val anyLowBuffer = peers.values.any { !it.connected && it.bufferedDurationMs <= COASTING_MIN_BUFFER_MS }
            if (coastElapsed >= COASTING_MAX_DURATION_MS || anyLowBuffer) {
                val disconnectedName = peers.values.firstOrNull { !it.connected }?.deviceName
                state = LocalSyncSessionState.RECONNECTING
                coastingStartedAtMonoMs = null
                lastPauseReason = PauseReason.PEER_DISCONNECTED
                lastActorName = disconnectedName
                stateEpoch++
                effects += EngineEffect.CancelPendingStartRunnable
                effects += EngineEffect.HostPlayerPause(PauseReason.PEER_DISCONNECTED, disconnectedName)
                effects += EngineEffect.Broadcast(buildSessionStateMessage())
            }
        }

        // 3. 15 s disconnect grace -> Host Keep waiting / Continue solo options
        if (state == LocalSyncSessionState.RECONNECTING) {
            val graceUntil = reconnectGraceUntilMonoMs
            if (graceUntil != null && nowHostMonoMs >= graceUntil) {
                val names = peers.values.filter { !it.connected }.map { it.deviceName }
                if (names.isNotEmpty()) {
                    effects += EngineEffect.ShowDisconnectGraceOptions(names)
                }
            }
        }

        // 4. 15 s BUFFERING_WAIT escape hatch
        if (state == LocalSyncSessionState.BUFFERING_WAIT) {
            val waitStart = bufferingWaitStartedAtMonoMs
            if (waitStart != null && (nowHostMonoMs - waitStart) >= DISCONNECT_GRACE_MS) {
                val names = peers.values.filter { it.connected && it.buffering }.map { it.deviceName }
                if (names.isNotEmpty()) {
                    effects += EngineEffect.ShowDisconnectGraceOptions(names)
                }
            }
        }

        return effects
    }

    /** Host taps "Continue solo" (or "Play without lagging peer") to drop stalled/offline peers and resume. */
    fun continueWithoutUnresponsivePeers(currentHostPosMs: Long, nowHostMonoMs: Long): List<EngineEffect> {
        peers.entries.removeAll { (_, peer) ->
            !peer.connected ||
                peer.buffering ||
                (state == LocalSyncSessionState.PREPARING_BARRIER && peer.peerId !in readyPeersForBarrier)
        }
        reconnectGraceUntilMonoMs = null
        bufferingWaitStartedAtMonoMs = null
        coastingStartedAtMonoMs = null
        lastPauseReason = null
        if (activeItem != null) {
            return startPrepareBarrier(currentHostPosMs, nowHostMonoMs)
        }
        state = LocalSyncSessionState.LOBBY
        stateEpoch++
        return listOf(EngineEffect.Broadcast(buildSessionStateMessage()))
    }

    /** Host taps "Keep waiting" to extend the grace window by another 15 s. */
    fun extendWaitingGrace(nowHostMonoMs: Long) {
        if (state == LocalSyncSessionState.RECONNECTING) {
            reconnectGraceUntilMonoMs = nowHostMonoMs + DISCONNECT_GRACE_MS
        } else if (state == LocalSyncSessionState.BUFFERING_WAIT) {
            bufferingWaitStartedAtMonoMs = nowHostMonoMs
        }
    }

    fun endSession(reason: LeaveReason = LeaveReason.USER_EXIT): List<EngineEffect> {
        state = LocalSyncSessionState.ENDED
        stateEpoch++
        return listOf(
            EngineEffect.CancelPendingStartRunnable,
            EngineEffect.Broadcast(
                SyncWsMessage.Leave(
                    sessionId = sessionId,
                    peerId = hostPeerId,
                    stateEpoch = stateEpoch,
                    commandId = nextCommandId(),
                    reason = reason,
                ),
            ),
            EngineEffect.Broadcast(buildSessionStateMessage()),
        )
    }

    fun buildHeartbeat(hostMediaPosMs: Long, hostMonoMs: Long): SyncWsMessage.Heartbeat =
        SyncWsMessage.Heartbeat(
            sessionId = sessionId,
            peerId = hostPeerId,
            stateEpoch = stateEpoch,
            commandId = nextCommandId(),
            playing = state == LocalSyncSessionState.PLAYING || state == LocalSyncSessionState.COASTING_RECONNECT,
            itemSeq = activeItem?.itemSeq ?: 0,
            hostMediaPosMs = hostMediaPosMs,
            hostMonoMs = hostMonoMs,
            playbackSpeed = playbackSpeed,
        )

    private fun startPrepareBarrier(targetPosMs: Long, nowHostMonoMs: Long): List<EngineEffect> {
        val itemSeq = activeItem?.itemSeq ?: 0
        currentBarrierSeq++
        barrierTargetPosMs = targetPosMs.coerceAtLeast(0L)
        barrierStartedAtMonoMs = nowHostMonoMs
        hostReadyForBarrier = false
        readyPeersForBarrier.clear()
        scheduledStartHostMonoMs = null
        coastingStartedAtMonoMs = null
        reconnectGraceUntilMonoMs = null
        bufferingWaitStartedAtMonoMs = null
        state = LocalSyncSessionState.PREPARING_BARRIER
        stateEpoch++

        val prepare = SyncWsMessage.Prepare(
            sessionId = sessionId,
            peerId = hostPeerId,
            stateEpoch = stateEpoch,
            commandId = nextCommandId(),
            barrierSeq = currentBarrierSeq,
            itemSeq = itemSeq,
            targetPosMs = barrierTargetPosMs,
            playbackSpeed = playbackSpeed,
        )
        return listOf(
            EngineEffect.CancelPendingStartRunnable,
            EngineEffect.Broadcast(prepare),
            EngineEffect.HostPlayerPrepare(
                barrierSeq = currentBarrierSeq,
                itemSeq = itemSeq,
                targetPosMs = barrierTargetPosMs,
                playbackSpeed = playbackSpeed,
            ),
            EngineEffect.Broadcast(buildSessionStateMessage()),
        )
    }

    private fun maybeReleaseBarrier(nowHostMonoMs: Long): List<EngineEffect> {
        if (!hostReadyForBarrier) return emptyList()
        val connectedGuests = peers.values.filter { it.connected }
        if (connectedGuests.any { it.peerId !in readyPeersForBarrier }) {
            return emptyList()
        }
        val startAtMs = nowHostMonoMs + START_BARRIER_LEAD_MS
        scheduledStartHostMonoMs = startAtMs
        barrierStartedAtMonoMs = null
        state = LocalSyncSessionState.SCHEDULED_START
        stateEpoch++

        val startMsg = SyncWsMessage.StartAt(
            sessionId = sessionId,
            peerId = hostPeerId,
            stateEpoch = stateEpoch,
            commandId = nextCommandId(),
            barrierSeq = currentBarrierSeq,
            targetPosMs = barrierTargetPosMs,
            startHostMonoMs = startAtMs,
            playbackSpeed = playbackSpeed,
        )
        return listOf(
            EngineEffect.Broadcast(startMsg),
            EngineEffect.HostPlayerStartAt(
                barrierSeq = currentBarrierSeq,
                targetPosMs = barrierTargetPosMs,
                startHostMonoMs = startAtMs,
                playbackSpeed = playbackSpeed,
            ),
            EngineEffect.Broadcast(buildSessionStateMessage()),
        )
    }

    private fun pauseInternal(
        reason: PauseReason,
        actorName: String?,
        isInterruption: Boolean,
    ): List<EngineEffect> {
        state = if (isInterruption) {
            LocalSyncSessionState.PAUSED_INTERRUPTION
        } else {
            LocalSyncSessionState.PAUSED_USER
        }
        lastPauseReason = reason
        lastActorName = actorName
        barrierStartedAtMonoMs = null
        scheduledStartHostMonoMs = null
        coastingStartedAtMonoMs = null
        stateEpoch++
        return listOf(
            EngineEffect.CancelPendingStartRunnable,
            EngineEffect.HostPlayerPause(reason = reason, actorName = actorName),
            EngineEffect.Broadcast(buildSessionStateMessage()),
        )
    }

    private fun buildSessionStateMessage(): SyncWsMessage.SessionState =
        SyncWsMessage.SessionState(
            sessionId = sessionId,
            peerId = hostPeerId,
            stateEpoch = stateEpoch,
            commandId = nextCommandId(),
            peers = peerSummaries(),
            state = state,
            pauseReason = lastPauseReason,
            actorName = lastActorName,
            activeItem = activeItem,
            graceUntilHostMonoMs = reconnectGraceUntilMonoMs,
        )

    private fun resolveActorName(peerId: String): String =
        if (peerId == hostPeerId) hostDeviceName else peers[peerId]?.deviceName ?: "Guest"

    private fun allPeersConnected(): Boolean = peers.values.all { it.connected }

    private fun rememberCommandId(commandId: String): Boolean {
        if (!seenCommandSet.add(commandId)) return false
        seenCommandIds.addLast(commandId)
        while (seenCommandIds.size > MAX_SEEN_COMMAND_IDS) {
            val evicted = seenCommandIds.removeFirst()
            seenCommandSet.remove(evicted)
        }
        return true
    }

    private fun nextCommandId(): String = commandIdGenerator()

    companion object {
        const val START_BARRIER_LEAD_MS: Long = 350L
        const val BARRIER_TIMEOUT_MS: Long = 10_000L
        const val BUFFERING_DEBOUNCE_MS: Long = 600L
        const val COASTING_MIN_BUFFER_MS: Long = 2_000L
        const val COASTING_MAX_DURATION_MS: Long = 10_000L
        const val DISCONNECT_GRACE_MS: Long = 15_000L
        private const val MAX_SEEN_COMMAND_IDS: Int = 256

        /**
         * Computes the Guest start delay and optional forward seek target when a `START_AT` frame
         * arrives. If `startHostMonoMs` has already passed (late delivery), returns `delayMs = 0L`
         * and advances `seekPositionMs` by `(lateMs * playbackSpeed)`.
         */
        fun computeGuestStartSchedule(
            targetPosMs: Long,
            startHostMonoMs: Long,
            playbackSpeed: Float,
            guestNowMonoMs: Long,
            thetaMs: Long,
        ): Pair<Long, Long> {
            val estimatedHostNowMs = guestNowMonoMs + thetaMs
            val delayMs = startHostMonoMs - estimatedHostNowMs
            return if (delayMs >= 0L) {
                delayMs to targetPosMs
            } else {
                val lateMs = -delayMs
                val advancedPos = (targetPosMs + (lateMs * playbackSpeed).roundToLong()).coerceAtLeast(0L)
                0L to advancedPos
            }
        }
    }
}
