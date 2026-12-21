package dev.spatialfin.localsync.service

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.jdtech.jellyfin.usb.UsbObjectReader
import dev.spatialfin.localsync.engine.LocalSyncEngine
import dev.spatialfin.localsync.engine.ThreeBandDriftController
import dev.spatialfin.localsync.hosting.EphemeralTlsContext
import dev.spatialfin.localsync.hosting.HostMediaDataSourceProvider
import dev.spatialfin.localsync.hosting.HostedExternalSubtitleInput
import dev.spatialfin.localsync.hosting.LocalSyncAssetRegistry
import dev.spatialfin.localsync.hosting.LocalSyncHttpServer
import dev.spatialfin.localsync.hosting.LocalSyncWsServer
import dev.spatialfin.localsync.hosting.MkvFontExtractor
import dev.spatialfin.localsync.protocol.HostedChapterRef
import dev.spatialfin.localsync.protocol.HostedStreamLabel
import dev.spatialfin.localsync.protocol.LeaveReason
import dev.spatialfin.localsync.protocol.LocalSyncFormFactor
import dev.spatialfin.localsync.protocol.LocalSyncProtocol
import dev.spatialfin.localsync.protocol.LocalSyncRole
import dev.spatialfin.localsync.protocol.LocalSyncSessionState
import dev.spatialfin.localsync.protocol.LocalSyncUnderlay
import dev.spatialfin.localsync.protocol.PauseReason
import dev.spatialfin.localsync.protocol.QrPairingPayload
import dev.spatialfin.localsync.protocol.SyncWsMessage
import dev.spatialfin.localsync.protocol.TransportAction
import dev.spatialfin.localsync.transport.DiscoveredLocalSyncHost
import dev.spatialfin.localsync.transport.HotspotLease
import dev.spatialfin.localsync.transport.LocalHotspotManager
import dev.spatialfin.localsync.transport.LocalLanDiscovery
import dev.spatialfin.localsync.transport.LocalSyncGuestConnector
import dev.spatialfin.localsync.transport.PairedGuestSession
import dev.spatialfin.localsync.transport.PairingCodec
import dev.spatialfin.localsync.transport.QrDecodeResult
import dev.spatialfin.unified.applock.AppLockManager
import dev.spatialfin.unified.applock.AppLockObserver
import dev.spatialfin.unified.sync.ActiveSyncMode
import dev.spatialfin.unified.sync.PlaybackSyncArbiter
import dev.spatialfin.unified.sync.SyncModeAcquireResult
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import timber.log.Timber

/**
 * Main-app-process Hilt `@Singleton` coordinating Local Watch Together sessions across Host and
 * Guest roles, enforcing [PlaybackSyncArbiter], managing [LocalSyncSessionService] lifecycle, and
 * exposing [LocalSyncPlayerBridge] directly to Beam/TV and over `LocalSyncBridgeService` to XR.
 */
@Singleton
class LocalSyncSessionManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val baseOkHttpClient: OkHttpClient,
    private val hostMediaDataSourceProvider: HostMediaDataSourceProvider,
    private val mkvFontExtractor: MkvFontExtractor,
    private val appLockObserver: AppLockObserver,
    private val usbObjectReader: UsbObjectReader,
    private val playbackSyncArbiter: PlaybackSyncArbiter,
) : LocalSyncPlayerBridge {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val hotspotManager = LocalHotspotManager(context)
    private val guestConnector = LocalSyncGuestConnector(context, baseOkHttpClient)
    private val lanDiscovery = LocalLanDiscovery(context)
    private val assetRegistry = LocalSyncAssetRegistry(
        context = context,
        dataSourceProvider = hostMediaDataSourceProvider,
        fontExtractor = mkvFontExtractor,
        usbObjectReader = usbObjectReader,
    )

    private val _uiState = MutableStateFlow(LocalSyncUiState())
    override val uiState: StateFlow<LocalSyncUiState> = _uiState.asStateFlow()

    private val _statsSnapshot = MutableStateFlow<LocalSyncStatsSnapshot?>(null)
    override val statsSnapshot: StateFlow<LocalSyncStatsSnapshot?> = _statsSnapshot.asStateFlow()

    private val _commands = MutableSharedFlow<LocalSyncPlayerCommand>(extraBufferCapacity = 32)
    override val commands: SharedFlow<LocalSyncPlayerCommand> = _commands.asSharedFlow()

    val discoveredHosts: StateFlow<List<DiscoveredLocalSyncHost>> = lanDiscovery.discoveredHosts

    private val driftController = ThreeBandDriftController()
    private val lobbyOpen = AtomicBoolean(false)

    @Volatile private var hostEngine: LocalSyncEngine? = null
    @Volatile private var hostHttpServer: LocalSyncHttpServer? = null
    @Volatile private var hostWsServer: LocalSyncWsServer? = null
    @Volatile private var guestSession: PairedGuestSession? = null
    @Volatile private var guestWebSocket: WebSocket? = null
    @Volatile private var guestPinnedOkHttp: OkHttpClient? = null
    @Volatile private var lastKnownHostPositionMs: Long = 0L
    @Volatile private var lastKnownGuestBufferMs: Long = 0L
    @Volatile private var lastKnownPassthroughAudio: Boolean = false
    @Volatile private var lastKnownPlayerPlaying: Boolean = false

    private var heartbeatJob: Job? = null
    private var clockPingJob: Job? = null
    private var appLockGraceJob: Job? = null
    private var guestReconnectJob: Job? = null
    private var pendingSasJob: Job? = null

    init {
        // Observe App Lock state: immediate media socket cutoff + 5-min control grace window.
        scope.launch {
            appLockObserver.lockState.collect { lockState ->
                val locked = lockState == AppLockManager.LockState.LOCKED
                _uiState.update { it.copy(isAppLocked = locked) }
                if (locked) {
                    handleHostAppLocked()
                } else {
                    appLockGraceJob?.cancel()
                    appLockGraceJob = null
                }
            }
        }
        // Observe USB drive detaches: fail-closed pause with attribution.
        scope.launch {
            usbObjectReader.observeDetachEvents().collect {
                if (_uiState.value.isHost) {
                    onInterruption(PauseReason.SOURCE_DETACHED, lastKnownHostPositionMs)
                }
            }
        }
    }

    fun getGuestOkHttpClient(): OkHttpClient? = guestPinnedOkHttp

    fun isAlwaysOnVpnActive(): Boolean = guestConnector.isAlwaysOnVpnActive()

    fun checkHotspotPreFlight() = hotspotManager.checkPreFlight()

    fun hasPhysicalLanIpv4(): Boolean = hotspotManager.resolvePhysicalLanIpv4() != null

    fun startLanDiscovery() {
        lanDiscovery.startDiscovery()
    }

    fun stopLanDiscovery() {
        lanDiscovery.stopDiscovery()
    }

    fun setLobbyOpen(open: Boolean) {
        lobbyOpen.set(open)
    }

    fun rotateHostQrSecret() {
        val server = hostHttpServer ?: return
        val currentState = _uiState.value
        val qrRaw = currentState.qrPayloadText ?: return
        val decoded = (PairingCodec.decodeQrPayload(qrRaw) as? QrDecodeResult.Valid)?.payload ?: return
        val newSec = server.rotateQrSecret()
        val updated = decoded.copy(sec = newSec)
        _uiState.update { it.copy(qrPayloadText = PairingCodec.encodeQrPayload(updated)) }
    }

    /**
     * Starts a Host session over either [LocalSyncUnderlay.HOTSPOT] (`LocalOnlyHotspot`) or
     * [LocalSyncUnderlay.LAN] (`NsdManager` + commit-reveal SAS).
     */
    suspend fun startHostSession(
        underlay: LocalSyncUnderlay,
        formFactor: LocalSyncFormFactor,
        mediaUri: Uri,
        title: String,
        durationMs: Long,
        mimeType: String,
        fileExtension: String = "mkv",
        encryptedAtRest: Boolean = false,
        seriesName: String? = null,
        seasonNumber: Int? = null,
        episodeNumber: Int? = null,
        mediaStreams: List<HostedStreamLabel> = emptyList(),
        externalSubtitles: List<HostedExternalSubtitleInput> = emptyList(),
        chapters: List<HostedChapterRef> = emptyList(),
        startPositionMs: Long = 0L,
        deviceName: String = Build.MODEL.ifBlank { "SpatialFin Host" },
    ): Result<LocalSyncUiState> = withContext(Dispatchers.IO) {
        when (val acquire = playbackSyncArbiter.tryAcquire(ActiveSyncMode.LOCAL_WATCH_TOGETHER)) {
            is SyncModeAcquireResult.Conflict -> {
                val msg = "Stop ${acquire.activeMode.name} before starting Local Watch Together"
                _uiState.update { it.copy(errorMessage = msg) }
                return@withContext Result.failure(IllegalStateException(msg))
            }
            SyncModeAcquireResult.Acquired -> Unit
        }

        stopInternal(sendLeave = false, releaseArbiter = false)

        val sessionId = EphemeralTlsContext.generateRandomTokenBase64Url(12)
        val hostPeerId = "host_${UUID.randomUUID().toString().substring(0, 8)}"
        val tlsContext = EphemeralTlsContext.generate(sessionId)

        var hotspotSsid: String? = null
        var hotspotPsk: String? = null
        var hotspotSecType: dev.spatialfin.localsync.protocol.HotspotSecurityType? = null
        var hotspotBssid: String? = null
        val bindAddress: InetAddress

        if (underlay == LocalSyncUnderlay.HOTSPOT) {
            val hotspot = hotspotManager.startHotspot(
                onStopped = {
                    scope.launch { stopSession("Offline hotspot stopped by system") }
                },
                onFailed = { _, message ->
                    _uiState.update { it.copy(errorMessage = message) }
                    scope.launch { stopSession(message) }
                },
            ).getOrElse { err ->
                playbackSyncArbiter.release(ActiveSyncMode.LOCAL_WATCH_TOGETHER)
                _uiState.update { it.copy(errorMessage = err.message) }
                return@withContext Result.failure(err)
            }
            hotspotSsid = hotspot.ssid
            hotspotPsk = hotspot.passphrase
            hotspotSecType = hotspot.securityType
            hotspotBssid = hotspot.bssid
            bindAddress = hotspot.hostAddress
        } else {
            bindAddress = hotspotManager.resolvePhysicalLanIpv4() ?: run {
                playbackSyncArbiter.release(ActiveSyncMode.LOCAL_WATCH_TOGETHER)
                val msg = "Connect to Wi-Fi or Ethernet before hosting on Same Wi-Fi"
                _uiState.update { it.copy(errorMessage = msg) }
                return@withContext Result.failure(IllegalStateException(msg))
            }
        }

        val asset = runCatching {
            assetRegistry.publishMedia(
                mediaUri = mediaUri,
                title = title,
                durationMs = durationMs,
                mimeType = mimeType,
                fileExtension = fileExtension,
                encryptedAtRest = encryptedAtRest,
                seriesName = seriesName,
                seasonNumber = seasonNumber,
                episodeNumber = episodeNumber,
                mediaStreams = mediaStreams,
                externalSubtitles = externalSubtitles,
                chapters = chapters,
            )
        }.getOrElse { err ->
            hotspotManager.stopHotspot()
            playbackSyncArbiter.release(ActiveSyncMode.LOCAL_WATCH_TOGETHER)
            _uiState.update { it.copy(errorMessage = err.message ?: "Media cannot be hosted") }
            return@withContext Result.failure(err)
        }

        val engine = LocalSyncEngine(
            sessionId = sessionId,
            hostPeerId = hostPeerId,
            hostDeviceName = deviceName,
            hostFormFactor = formFactor,
        )
        hostEngine = engine
        lobbyOpen.set(true)

        lateinit var httpServer: LocalSyncHttpServer
        lateinit var wsServer: LocalSyncWsServer

        httpServer = LocalSyncHttpServer(
            sessionId = sessionId,
            hostName = deviceName,
            tlsContext = tlsContext,
            bindAddress = bindAddress,
            assetRegistry = assetRegistry,
            wsPortProvider = { wsServer.port },
            isLobbyOpen = { lobbyOpen.get() },
            isAppLocked = { appLockObserver.lockState.value == AppLockManager.LockState.LOCKED },
            canAcceptGuest = { engine.canAcceptNewGuest() },
            onPendingApprovalChanged = { list ->
                _uiState.update { state ->
                    state.copy(
                        pendingApprovals = list.map {
                            PendingApprovalUi(
                                pairId = it.pairId,
                                deviceName = it.deviceName,
                                formFactor = it.formFactor,
                                sasCode = it.sasCode,
                            )
                        },
                    )
                }
            },
            onPeerPaired = { cred ->
                engine.registerGuest(cred.peerId, cred.deviceName, cred.formFactor)
                refreshHostUiState(engine)
            },
        )

        wsServer = LocalSyncWsServer(
            bindAddress = bindAddress,
            tlsContext = tlsContext,
            authenticator = { token -> httpServer.authenticateToken(token) },
            onMessageReceived = { peerId, msg -> handleHostWsMessage(peerId, msg) },
            onPeerDisconnected = { peerId ->
                val eng = hostEngine ?: return@LocalSyncWsServer
                val effects = eng.onGuestSocketDisconnected(peerId, nowMonoMs())
                executeHostEffects(effects, eng)
            },
        )

        val httpPort = httpServer.start()
        val wsPort = wsServer.startAndAwaitPort()
        hostHttpServer = httpServer
        hostWsServer = wsServer

        if (underlay == LocalSyncUnderlay.LAN) {
            lanDiscovery.startAdvertising(sessionId = sessionId, hostName = deviceName, httpPort = httpPort)
        }

        val hostIp = bindAddress.hostAddress.orEmpty()
        val qrPayload = QrPairingPayload(
            mode = underlay,
            sid = sessionId,
            ssid = hotspotSsid,
            psk = hotspotPsk,
            secType = hotspotSecType,
            bssid = hotspotBssid,
            ip = hostIp,
            port = httpPort,
            spki = tlsContext.spkiSha256Base64Url,
            sec = httpServer.lobbyQrSecret,
        )
        val qrText = PairingCodec.encodeQrPayload(qrPayload)

        lastKnownHostPositionMs = startPositionMs
        engine.publishItem(asset.manifest, startPositionMs, autoStart = false, nowHostMonoMs = nowMonoMs())

        _uiState.value = LocalSyncUiState(
            active = true,
            role = LocalSyncRole.HOST,
            underlay = underlay,
            sessionId = sessionId,
            localPeerId = hostPeerId,
            state = engine.state,
            stateEpoch = engine.stateEpoch,
            peers = engine.peerSummaries(),
            activeItem = asset.manifest,
            qrPayloadText = qrText,
            hostEndpointIp = hostIp,
            hostHttpPort = httpPort,
        )

        LocalSyncSessionService.start(context, mediaUri)
        startHostTicker()
        Timber.i("LocalSyncPlay: Host started (%s) on %s:%d (ws=%d)", underlay, hostIp, httpPort, wsPort)
        Result.success(_uiState.value)
    }

    /** Publishes a new episode/item on an already-active Host session. */
    suspend fun publishNextHostItem(
        mediaUri: Uri,
        title: String,
        durationMs: Long,
        mimeType: String,
        fileExtension: String = "mkv",
        encryptedAtRest: Boolean = false,
        seriesName: String? = null,
        seasonNumber: Int? = null,
        episodeNumber: Int? = null,
        mediaStreams: List<HostedStreamLabel> = emptyList(),
        externalSubtitles: List<HostedExternalSubtitleInput> = emptyList(),
        chapters: List<HostedChapterRef> = emptyList(),
        startPositionMs: Long = 0L,
        autoStart: Boolean = true,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val engine = hostEngine ?: return@withContext Result.failure(IllegalStateException("Not hosting"))
        val asset = runCatching {
            assetRegistry.publishMedia(
                mediaUri = mediaUri,
                title = title,
                durationMs = durationMs,
                mimeType = mimeType,
                fileExtension = fileExtension,
                encryptedAtRest = encryptedAtRest,
                seriesName = seriesName,
                seasonNumber = seasonNumber,
                episodeNumber = episodeNumber,
                mediaStreams = mediaStreams,
                externalSubtitles = externalSubtitles,
                chapters = chapters,
            )
        }.getOrElse { return@withContext Result.failure(it) }
        lastKnownHostPositionMs = startPositionMs
        val effects = engine.publishItem(asset.manifest, startPositionMs, autoStart, nowMonoMs())
        executeHostEffects(effects, engine)
        Result.success(Unit)
    }

    /** Joins a Host session via a scanned [QrPairingPayload] string (hotspot or LAN). */
    suspend fun joinViaQrText(
        rawQr: String,
        formFactor: LocalSyncFormFactor,
        deviceName: String = Build.MODEL.ifBlank { "SpatialFin Guest" },
    ): Result<GuestStreamCredentials> = withContext(Dispatchers.IO) {
        val decoded = when (val res = PairingCodec.decodeQrPayload(rawQr)) {
            is QrDecodeResult.Valid -> res.payload
            is QrDecodeResult.IncompatibleVersion -> return@withContext Result.failure(IllegalStateException(res.message))
            is QrDecodeResult.Invalid -> return@withContext Result.failure(IllegalArgumentException(res.message))
        }
        when (val acquire = playbackSyncArbiter.tryAcquire(ActiveSyncMode.LOCAL_WATCH_TOGETHER)) {
            is SyncModeAcquireResult.Conflict -> {
                val msg = "Stop ${acquire.activeMode.name} before joining Local Watch Together"
                _uiState.update { it.copy(errorMessage = msg) }
                return@withContext Result.failure(IllegalStateException(msg))
            }
            SyncModeAcquireResult.Acquired -> Unit
        }
        stopInternal(sendLeave = false, releaseArbiter = false)

        var lease: HotspotLease? = null
        val targetIp: String
        if (decoded.mode == LocalSyncUnderlay.HOTSPOT) {
            lease = guestConnector.joinHotspot(
                payload = decoded,
                onNetworkRebound = {
                    guestPinnedOkHttp?.connectionPool?.evictAll()
                },
            ).getOrElse { err ->
                Timber.w(err, "LocalSyncPlay: joinHotspot failed")
                playbackSyncArbiter.release(ActiveSyncMode.LOCAL_WATCH_TOGETHER)
                _uiState.update { it.copy(errorMessage = err.message) }
                return@withContext Result.failure(err)
            }
            targetIp = lease.resolvedHostIp
        } else {
            // Retry up to 4 times (~11s total) to ride out brief Wi-Fi transitions (e.g. Quick Share
            // P2P handoff tearing down its transient Wi-Fi Direct session on the Host or Guest).
            var reachable = false
            for (attempt in 1..4) {
                if (guestConnector.probeLanReachability(decoded.ip, decoded.port, timeoutMs = 2_000)) {
                    reachable = true
                    break
                }
                Timber.d(
                    "LocalSyncPlay: LAN reachability probe attempt %d/4 to %s:%d failed",
                    attempt,
                    decoded.ip,
                    decoded.port,
                )
                if (attempt < 4) delay(1_000L)
            }
            if (!reachable) {
                Timber.w("LocalSyncPlay: LAN reachability failed after 4 attempts to %s:%d", decoded.ip, decoded.port)
                playbackSyncArbiter.release(ActiveSyncMode.LOCAL_WATCH_TOGETHER)
                _uiState.update {
                    it.copy(
                        isolationDetected = true,
                        errorMessage = "Could not reach Host on Wi-Fi. Make sure the Watch Party is still open or switch to Direct Offline.",
                    )
                }
                return@withContext Result.failure(
                    IllegalStateException("Could not reach Host on Wi-Fi. Make sure the Watch Party is still open."),
                )
            }
            targetIp = decoded.ip
        }

        var pairResult = guestConnector.pairWithQr(
            payload = decoded,
            hostIp = targetIp,
            deviceName = deviceName,
            formFactor = formFactor,
            hotspotLease = lease,
        )
        if (pairResult.isFailure && decoded.mode == LocalSyncUnderlay.LAN) {
            Timber.d(pairResult.exceptionOrNull(), "LocalSyncPlay: first pairWithQr attempt failed; retrying once")
            delay(1_000L)
            pairResult = guestConnector.pairWithQr(
                payload = decoded,
                hostIp = targetIp,
                deviceName = deviceName,
                formFactor = formFactor,
                hotspotLease = lease,
            )
        }
        val paired = pairResult.getOrElse { err ->
            Timber.w(err, "LocalSyncPlay: pairWithQr failed to %s:%d", targetIp, decoded.port)
            lease?.release?.invoke()
            playbackSyncArbiter.release(ActiveSyncMode.LOCAL_WATCH_TOGETHER)
            _uiState.update { it.copy(errorMessage = err.message) }
            return@withContext Result.failure(err)
        }

        activateGuestSession(paired, decoded.mode, deviceName, formFactor)
    }

    /**
     * Joins a Host over **Same Wi-Fi** using the 2.5 s isolation probe + 3-step SHA-256
     * commit-reveal SAS handshake + Host approval (zero D-pad PIN entry on TV/XR).
     */
    suspend fun joinViaLanCommitReveal(
        hostIp: String,
        httpPort: Int,
        formFactor: LocalSyncFormFactor,
        deviceName: String = Build.MODEL.ifBlank { "SpatialFin Guest" },
    ): Result<GuestStreamCredentials> = withContext(Dispatchers.IO) {
        when (val acquire = playbackSyncArbiter.tryAcquire(ActiveSyncMode.LOCAL_WATCH_TOGETHER)) {
            is SyncModeAcquireResult.Conflict -> {
                val msg = "Stop ${acquire.activeMode.name} before joining Local Watch Together"
                _uiState.update { it.copy(errorMessage = msg) }
                return@withContext Result.failure(IllegalStateException(msg))
            }
            SyncModeAcquireResult.Acquired -> Unit
        }
        stopInternal(sendLeave = false, releaseArbiter = false)

        if (!guestConnector.probeLanReachability(hostIp, httpPort)) {
            playbackSyncArbiter.release(ActiveSyncMode.LOCAL_WATCH_TOGETHER)
            _uiState.update {
                it.copy(
                    isolationDetected = true,
                    errorMessage = "This Wi-Fi blocks direct connections. Switch to Direct Offline Connection on a phone Host.",
                )
            }
            return@withContext Result.failure(IllegalStateException("Wi-Fi client isolation detected"))
        }

        val handle = guestConnector.startCommitRevealPairing(
            hostIp = hostIp,
            httpPort = httpPort,
            deviceName = deviceName,
            formFactor = formFactor,
        ).getOrElse { err ->
            playbackSyncArbiter.release(ActiveSyncMode.LOCAL_WATCH_TOGETHER)
            _uiState.update { it.copy(errorMessage = err.message) }
            return@withContext Result.failure(err)
        }

        _uiState.update {
            it.copy(
                pendingGuestSasCode = handle.sasCode,
                statusBanner = "Confirm code ${handle.sasCode} on the Host device",
                errorMessage = null,
                isolationDetected = false,
            )
        }

        val paired = guestConnector.awaitCommitRevealApproval(handle).getOrElse { err ->
            playbackSyncArbiter.release(ActiveSyncMode.LOCAL_WATCH_TOGETHER)
            _uiState.update {
                it.copy(
                    pendingGuestSasCode = null,
                    statusBanner = null,
                    errorMessage = err.message,
                )
            }
            return@withContext Result.failure(err)
        }

        activateGuestSession(paired, LocalSyncUnderlay.LAN, deviceName, formFactor)
    }

    private fun activateGuestSession(
        paired: PairedGuestSession,
        underlay: LocalSyncUnderlay,
        deviceName: String,
        formFactor: LocalSyncFormFactor,
    ): Result<GuestStreamCredentials> {
        guestSession = paired
        guestPinnedOkHttp = paired.okHttpClient
        driftController.resetAll()

        val creds = GuestStreamCredentials(
            sessionId = paired.sessionId,
            peerId = paired.peerId,
            hostIp = paired.hostIp,
            httpPort = paired.httpPort,
            wsPort = paired.wsPort,
            hostSpki = paired.hostSpki,
            sessionToken = paired.sessionToken,
        )

        _uiState.value = LocalSyncUiState(
            active = true,
            role = LocalSyncRole.GUEST,
            underlay = underlay,
            sessionId = paired.sessionId,
            localPeerId = paired.peerId,
            state = LocalSyncSessionState.LOBBY,
            guestCredentials = creds,
            hostEndpointIp = paired.hostIp,
            hostHttpPort = paired.httpPort,
        )

        LocalSyncSessionService.start(context, null)
        connectGuestWebSocket(paired, deviceName, formFactor)
        return Result.success(creds)
    }

    private fun connectGuestWebSocket(
        paired: PairedGuestSession,
        deviceName: String,
        formFactor: LocalSyncFormFactor,
    ) {
        guestWebSocket?.cancel()
        val request = Request.Builder()
            .url("wss://${paired.hostIp}:${paired.wsPort}/")
            .header(LocalSyncProtocol.AUTH_HEADER_NAME, paired.sessionToken)
            .build()

        guestWebSocket = paired.okHttpClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    Timber.i("LocalSyncPlay: Guest WSS connected to %s:%d", paired.hostIp, paired.wsPort)
                    guestReconnectJob?.cancel()
                    val hello = SyncWsMessage.Hello(
                        sessionId = paired.sessionId,
                        peerId = paired.peerId,
                        commandId = UUID.randomUUID().toString(),
                        deviceName = deviceName,
                        formFactor = formFactor,
                    )
                    sendGuestMessage(hello)
                    startGuestClockPings(paired)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val msg = runCatching {
                        LocalSyncProtocol.json.decodeFromString(SyncWsMessage.serializer(), text)
                    }.getOrNull() ?: return
                    handleGuestWsMessage(msg)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    Timber.w(t, "LocalSyncPlay: Guest WSS dropped")
                    if (_uiState.value.isGuest) {
                        enterGuestReconnectLoop(paired, deviceName, formFactor)
                    }
                }
            },
        )
    }

    private fun enterGuestReconnectLoop(
        paired: PairedGuestSession,
        deviceName: String,
        formFactor: LocalSyncFormFactor,
    ) {
        if (guestReconnectJob?.isActive == true) return
        val canCoast =
            lastKnownPlayerPlaying &&
                lastKnownGuestBufferMs > LocalSyncEngine.COASTING_MIN_BUFFER_MS &&
                driftController.currentOffsetMs() != null
        _uiState.update {
            it.copy(
                state = if (canCoast) {
                    LocalSyncSessionState.COASTING_RECONNECT
                } else {
                    LocalSyncSessionState.RECONNECTING
                },
                statusBanner = "Reconnecting…",
            )
        }
        if (!canCoast) {
            _commands.tryEmit(LocalSyncPlayerCommand.Pause(PauseReason.PEER_DISCONNECTED, "Connection"))
        }
        guestReconnectJob = scope.launch {
            var attempt = 0
            val coastStart = nowMonoMs()
            while (isActive && _uiState.value.isGuest) {
                if (_uiState.value.state == LocalSyncSessionState.COASTING_RECONNECT &&
                    ((nowMonoMs() - coastStart) >= LocalSyncEngine.COASTING_MAX_DURATION_MS ||
                        lastKnownGuestBufferMs <= LocalSyncEngine.COASTING_MIN_BUFFER_MS)
                ) {
                    _uiState.update { it.copy(state = LocalSyncSessionState.RECONNECTING) }
                    _commands.tryEmit(LocalSyncPlayerCommand.Pause(PauseReason.PEER_DISCONNECTED, "Connection"))
                }
                val backoffMs = minOf(1_000L * (1 shl attempt.coerceAtMost(3)), 4_000L)
                delay(backoffMs)
                attempt++
                if (!_uiState.value.isGuest) break
                connectGuestWebSocket(paired, deviceName, formFactor)
                return@launch
            }
        }
    }

    private fun startGuestClockPings(paired: PairedGuestSession) {
        clockPingJob?.cancel()
        clockPingJob = scope.launch {
            // 8-ping burst at 50 ms spacing on join
            repeat(8) {
                if (!isActive || !_uiState.value.isGuest) return@launch
                sendGuestMessage(
                    SyncWsMessage.ClockPing(
                        sessionId = paired.sessionId,
                        peerId = paired.peerId,
                        commandId = UUID.randomUUID().toString(),
                        t1 = nowMonoMs(),
                    ),
                )
                delay(50L)
            }
            // Steady-state 1 ping every 5 s
            while (isActive && _uiState.value.isGuest) {
                delay(5_000L)
                sendGuestMessage(
                    SyncWsMessage.ClockPing(
                        sessionId = paired.sessionId,
                        peerId = paired.peerId,
                        commandId = UUID.randomUUID().toString(),
                        t1 = nowMonoMs(),
                    ),
                )
            }
        }
    }

    private fun handleGuestWsMessage(msg: SyncWsMessage) {
        when (msg) {
            is SyncWsMessage.ClockPong -> {
                val t4 = nowMonoMs()
                driftController.recordClockSample(msg.t1, msg.t2, msg.t3, t4)
                updateGuestStats()
            }

            is SyncWsMessage.SessionState -> {
                _uiState.update {
                    it.copy(
                        state = msg.state,
                        stateEpoch = msg.stateEpoch,
                        peers = msg.peers,
                        activeItem = msg.activeItem ?: it.activeItem,
                        pauseReason = msg.pauseReason,
                        actorName = msg.actorName,
                        statusBanner = if (msg.state == LocalSyncSessionState.PLAYING) null else it.statusBanner,
                    )
                }
                if (msg.state == LocalSyncSessionState.PAUSED_USER ||
                    msg.state == LocalSyncSessionState.PAUSED_INTERRUPTION ||
                    msg.state == LocalSyncSessionState.BUFFERING_WAIT ||
                    msg.state == LocalSyncSessionState.RECONNECTING
                ) {
                    _commands.tryEmit(LocalSyncPlayerCommand.CancelPendingStart)
                    _commands.tryEmit(
                        LocalSyncPlayerCommand.Pause(
                            reason = msg.pauseReason ?: PauseReason.USER,
                            actorName = msg.actorName,
                        ),
                    )
                }
                updateGuestStats()
            }

            is SyncWsMessage.LoadItem -> {
                driftController.resetDriftTracking()
                _uiState.update { it.copy(activeItem = msg.item, stateEpoch = msg.stateEpoch) }
                _commands.tryEmit(
                    LocalSyncPlayerCommand.LoadItem(
                        item = msg.item,
                        startPositionMs = msg.startPositionMs,
                        credentials = _uiState.value.guestCredentials,
                    ),
                )
            }

            is SyncWsMessage.Prepare -> {
                driftController.resetDriftTracking()
                _uiState.update { it.copy(state = LocalSyncSessionState.PREPARING_BARRIER, stateEpoch = msg.stateEpoch) }
                _commands.tryEmit(
                    LocalSyncPlayerCommand.PrepareBarrier(
                        barrierSeq = msg.barrierSeq,
                        itemSeq = msg.itemSeq,
                        targetPosMs = msg.targetPosMs,
                        playbackSpeed = msg.playbackSpeed,
                    ),
                )
            }

            is SyncWsMessage.StartAt -> {
                val theta = driftController.currentOffsetMs() ?: 0L
                val (delayMs, targetPos) = LocalSyncEngine.computeGuestStartSchedule(
                    targetPosMs = msg.targetPosMs,
                    startHostMonoMs = msg.startHostMonoMs,
                    playbackSpeed = msg.playbackSpeed,
                    guestNowMonoMs = nowMonoMs(),
                    thetaMs = theta,
                )
                _uiState.update { it.copy(state = LocalSyncSessionState.SCHEDULED_START, stateEpoch = msg.stateEpoch) }
                _commands.tryEmit(
                    LocalSyncPlayerCommand.StartAt(
                        barrierSeq = msg.barrierSeq,
                        targetPosMs = targetPos,
                        delayMs = delayMs,
                        playbackSpeed = msg.playbackSpeed,
                    ),
                )
            }

            is SyncWsMessage.Heartbeat -> {
                if (!msg.playing) return
                val decision = driftController.evaluate(
                    hostMediaPosMs = msg.hostMediaPosMs,
                    hostMonoMs = msg.hostMonoMs,
                    hostSpeed = msg.playbackSpeed,
                    guestMonoMs = nowMonoMs(),
                    actualPosMs = lastKnownHostPositionMs,
                    isPassthroughAudio = lastKnownPassthroughAudio,
                )
                when (decision) {
                    is ThreeBandDriftController.DriftDecision.Hold ->
                        _commands.tryEmit(LocalSyncPlayerCommand.SetSpeedMultiplier(decision.speed))
                    is ThreeBandDriftController.DriftDecision.SpeedNudge ->
                        _commands.tryEmit(LocalSyncPlayerCommand.SetSpeedMultiplier(decision.speed))
                    is ThreeBandDriftController.DriftDecision.HardSeek ->
                        _commands.tryEmit(LocalSyncPlayerCommand.SeekTo(decision.targetPositionMs))
                }
                updateGuestStats(msg.playbackSpeed)
            }

            is SyncWsMessage.Leave -> {
                scope.launch { stopSession("Host ended Watch Together") }
            }

            is SyncWsMessage.CommandRejected -> {
                Timber.d("LocalSyncPlay: Host rejected command %s (%s)", msg.rejectedCommandId, msg.code)
            }

            else -> Unit
        }
    }

    private fun handleHostWsMessage(peerId: String, msg: SyncWsMessage) {
        val engine = hostEngine ?: return
        val now = nowMonoMs()
        when (msg) {
            is SyncWsMessage.ClockPing -> {
                val pong = SyncWsMessage.ClockPong(
                    sessionId = engine.sessionId,
                    peerId = engine.hostPeerId,
                    commandId = msg.commandId,
                    t1 = msg.t1,
                    t2 = now,
                    t3 = nowMonoMs(),
                )
                hostWsServer?.sendToPeer(peerId, pong)
                engine.markGuestClockCalibrated(peerId, rttMs = null)
            }

            is SyncWsMessage.Hello -> {
                executeHostEffects(engine.onGuestHello(msg.copy(peerId = peerId), now), engine)
            }

            is SyncWsMessage.Ready -> {
                executeHostEffects(engine.onGuestReady(msg.copy(peerId = peerId), now), engine)
            }

            is SyncWsMessage.TransportRequest -> {
                executeHostEffects(
                    engine.onTransportRequest(msg.copy(peerId = peerId), lastKnownHostPositionMs, now),
                    engine,
                )
            }

            is SyncWsMessage.BufferingState -> {
                executeHostEffects(
                    engine.onGuestBufferingState(msg.copy(peerId = peerId), lastKnownHostPositionMs, now),
                    engine,
                )
            }

            is SyncWsMessage.Leave -> {
                executeHostEffects(engine.onGuestLeave(msg.copy(peerId = peerId)), engine)
            }

            else -> Unit
        }
    }

    private fun executeHostEffects(effects: List<LocalSyncEngine.EngineEffect>, engine: LocalSyncEngine) {
        val ws = hostWsServer
        for (effect in effects) {
            when (effect) {
                is LocalSyncEngine.EngineEffect.Broadcast -> ws?.broadcastMessage(effect.message)
                is LocalSyncEngine.EngineEffect.SendToPeer -> ws?.sendToPeer(effect.peerId, effect.message)
                is LocalSyncEngine.EngineEffect.HostPlayerPrepare -> {
                    _commands.tryEmit(
                        LocalSyncPlayerCommand.PrepareBarrier(
                            barrierSeq = effect.barrierSeq,
                            itemSeq = effect.itemSeq,
                            targetPosMs = effect.targetPosMs,
                            playbackSpeed = effect.playbackSpeed,
                        ),
                    )
                }
                is LocalSyncEngine.EngineEffect.HostPlayerStartAt -> {
                    val delayMs = (effect.startHostMonoMs - nowMonoMs()).coerceAtLeast(0L)
                    _commands.tryEmit(
                        LocalSyncPlayerCommand.StartAt(
                            barrierSeq = effect.barrierSeq,
                            targetPosMs = effect.targetPosMs,
                            delayMs = delayMs,
                            playbackSpeed = effect.playbackSpeed,
                        ),
                    )
                }
                is LocalSyncEngine.EngineEffect.HostPlayerPause -> {
                    _commands.tryEmit(LocalSyncPlayerCommand.Pause(effect.reason, effect.actorName))
                }
                LocalSyncEngine.EngineEffect.CancelPendingStartRunnable -> {
                    _commands.tryEmit(LocalSyncPlayerCommand.CancelPendingStart)
                }
                is LocalSyncEngine.EngineEffect.ShowBarrierTimeoutBanner -> {
                    _uiState.update {
                        it.copy(
                            showBarrierTimeoutBanner = true,
                            barrierMissingPeerNames = effect.missingPeerNames,
                        )
                    }
                }
                is LocalSyncEngine.EngineEffect.ShowDisconnectGraceOptions -> {
                    _uiState.update {
                        it.copy(
                            showDisconnectGracePrompt = true,
                            disconnectedPeerNames = effect.disconnectedPeerNames,
                        )
                    }
                }
                is LocalSyncEngine.EngineEffect.PeerCodecUnsupported -> {
                    _uiState.update {
                        it.copy(
                            errorMessage = "${effect.peerName} cannot decode this video (${effect.reason})",
                        )
                    }
                }
            }
        }
        refreshHostUiState(engine)
    }

    private fun refreshHostUiState(engine: LocalSyncEngine) {
        _uiState.update { current ->
            current.copy(
                state = engine.state,
                stateEpoch = engine.stateEpoch,
                peers = engine.peerSummaries(),
                activeItem = engine.activeItem,
                pauseReason = engine.lastPauseReason,
                actorName = engine.lastActorName,
                showBarrierTimeoutBanner =
                    if (engine.state != LocalSyncSessionState.PREPARING_BARRIER) false else current.showBarrierTimeoutBanner,
                showDisconnectGracePrompt =
                    if (engine.state != LocalSyncSessionState.RECONNECTING &&
                        engine.state != LocalSyncSessionState.BUFFERING_WAIT
                    ) {
                        false
                    } else {
                        current.showDisconnectGracePrompt
                    },
            )
        }
        updateHostStats(engine)
    }

    private fun startHostTicker() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive && hostEngine != null) {
                delay(1_000L)
                val engine = hostEngine ?: break
                val now = nowMonoMs()
                val tickEffects = engine.onTick(now)
                if (tickEffects.isNotEmpty()) {
                    executeHostEffects(tickEffects, engine)
                }
                if (engine.state == LocalSyncSessionState.PLAYING ||
                    engine.state == LocalSyncSessionState.COASTING_RECONNECT
                ) {
                    hostWsServer?.broadcastMessage(
                        engine.buildHeartbeat(
                            hostMediaPosMs = lastKnownHostPositionMs,
                            hostMonoMs = now,
                        ),
                    )
                }
                updateHostStats(engine)
            }
        }
    }

    private fun handleHostAppLocked() {
        if (!_uiState.value.isHost) return
        // Immediately close all active HTTP media/manifest sockets while retaining control WSS for 5 min.
        hostHttpServer?.closeActiveMediaSockets()
        onInterruption(PauseReason.APP_LOCK, lastKnownHostPositionMs)
        appLockGraceJob?.cancel()
        appLockGraceJob = scope.launch {
            delay(APP_LOCK_GRACE_WINDOW_MS)
            if (appLockObserver.lockState.value == AppLockManager.LockState.LOCKED && _uiState.value.isHost) {
                Timber.i("LocalSyncPlay: App Lock 5-minute grace expired; tearing down Host session")
                stopSession("Session ended after 5 minutes locked")
            }
        }
    }

    // ---- LocalSyncPlayerBridge implementation ----

    override fun dispatchUiAction(action: LocalSyncUiAction) {
        when (action) {
            is LocalSyncUiAction.StartHost -> {
                scope.launch {
                    startHostSession(
                        underlay = action.underlay,
                        formFactor = action.formFactor,
                        mediaUri = Uri.parse(action.mediaUriString),
                        title = action.title,
                        durationMs = action.durationMs,
                        mimeType = action.mimeType,
                        fileExtension = action.fileExtension,
                        encryptedAtRest = action.encryptedAtRest,
                        startPositionMs = action.startPositionMs,
                    )
                }
            }
            is LocalSyncUiAction.ApprovePeer -> approvePendingPeer(action.pairId)
            is LocalSyncUiAction.RejectPeer -> rejectPendingPeer(action.pairId)
            LocalSyncUiAction.ContinueSolo -> continueSolo()
            LocalSyncUiAction.KeepWaiting -> keepWaiting()
            is LocalSyncUiAction.SetBtNudge -> setBtNudgeMs(action.nudgeMs)
            LocalSyncUiAction.StartLanDiscovery -> startLanDiscovery()
            LocalSyncUiAction.StopLanDiscovery -> stopLanDiscovery()
            is LocalSyncUiAction.JoinLanHost -> {
                scope.launch {
                    joinViaLanCommitReveal(
                        hostIp = action.hostIp,
                        httpPort = action.httpPort,
                        formFactor = action.formFactor,
                    )
                }
            }
            LocalSyncUiAction.RotateQr -> rotateHostQrSecret()
            LocalSyncUiAction.Leave -> scope.launch { stopSession(null) }
        }
    }

    fun approvePendingPeer(pairId: String) {
        hostHttpServer?.approvePendingPair(pairId)
    }

    fun rejectPendingPeer(pairId: String) {
        hostHttpServer?.rejectPendingPair(pairId)
    }

    fun setBtNudgeMs(nudgeMs: Long) {
        driftController.guestBtNudgeMs = nudgeMs
        _uiState.update { it.copy(btNudgeMs = driftController.guestBtNudgeMs) }
    }

    fun continueSolo() {
        val engine = hostEngine ?: return
        executeHostEffects(engine.continueWithoutUnresponsivePeers(lastKnownHostPositionMs, nowMonoMs()), engine)
    }

    fun keepWaiting() {
        val engine = hostEngine ?: return
        engine.extendWaitingGrace(nowMonoMs())
        _uiState.update { it.copy(showDisconnectGracePrompt = false) }
    }

    override fun onUserPlay(currentPositionMs: Long) {
        sendOrApplyTransport(TransportAction.PLAY, currentPositionMs, PauseReason.USER)
    }

    override fun onUserPause(currentPositionMs: Long) {
        sendOrApplyTransport(TransportAction.PAUSE, currentPositionMs, PauseReason.USER)
    }

    override fun onUserSeek(targetPositionMs: Long) {
        sendOrApplyTransport(TransportAction.SEEK, targetPositionMs, PauseReason.USER)
    }

    override fun onUserSkipIntro(targetPositionMs: Long) {
        sendOrApplyTransport(TransportAction.SKIP_INTRO, targetPositionMs, PauseReason.USER)
    }

    override fun onUserSelectItem(itemSeq: Int) {
        val ui = _uiState.value
        if (!ui.active) return
        val msg = SyncWsMessage.TransportRequest(
            sessionId = ui.sessionId ?: return,
            peerId = ui.localPeerId ?: return,
            stateEpoch = ui.stateEpoch,
            commandId = UUID.randomUUID().toString(),
            action = TransportAction.SELECT_ITEM,
            itemSeq = itemSeq,
            reason = PauseReason.USER,
        )
        if (ui.isGuest) sendGuestMessage(msg)
    }

    override fun onInterruption(reason: PauseReason, currentPositionMs: Long) {
        sendOrApplyTransport(TransportAction.PAUSE, currentPositionMs, reason)
    }

    override fun onBufferingChanged(buffering: Boolean, bufferedDurationMs: Long, currentPositionMs: Long) {
        lastKnownGuestBufferMs = bufferedDurationMs
        val ui = _uiState.value
        if (!ui.isGuest) return
        sendGuestMessage(
            SyncWsMessage.BufferingState(
                sessionId = ui.sessionId ?: return,
                peerId = ui.localPeerId ?: return,
                stateEpoch = ui.stateEpoch,
                commandId = UUID.randomUUID().toString(),
                buffering = buffering,
                bufferedDurationMs = bufferedDurationMs,
            ),
        )
    }

    override fun onBarrierPlayerReady(barrierSeq: Long) {
        val ui = _uiState.value
        if (ui.isHost) {
            val engine = hostEngine ?: return
            executeHostEffects(engine.onHostPlayerReady(barrierSeq, nowMonoMs()), engine)
        } else if (ui.isGuest) {
            sendGuestMessage(
                SyncWsMessage.Ready(
                    sessionId = ui.sessionId ?: return,
                    peerId = ui.localPeerId ?: return,
                    stateEpoch = ui.stateEpoch,
                    commandId = UUID.randomUUID().toString(),
                    barrierSeq = barrierSeq,
                    codecSupported = true,
                ),
            )
        }
    }

    override fun onScheduledStartExecuted(barrierSeq: Long) {
        val engine = hostEngine ?: return
        executeHostEffects(engine.onScheduledStartFired(barrierSeq), engine)
    }

    override fun onItemEnded() {
        // Guest holds calmly at EOF waiting for Host's next LOAD_ITEM; Host transitions via publishNextHostItem.
    }

    override fun onDecoderUnsupported(reason: String) {
        val ui = _uiState.value
        if (!ui.isGuest) return
        sendGuestMessage(
            SyncWsMessage.Ready(
                sessionId = ui.sessionId ?: return,
                peerId = ui.localPeerId ?: return,
                stateEpoch = ui.stateEpoch,
                commandId = UUID.randomUUID().toString(),
                barrierSeq = 0L,
                codecSupported = false,
                unsupportedReason = reason,
            ),
        )
        _uiState.update { it.copy(errorMessage = "This device cannot decode the Host's video ($reason)") }
    }

    override fun onPositionSample(
        currentPositionMs: Long,
        bufferedDurationMs: Long,
        isPlaying: Boolean,
        isPassthroughAudio: Boolean,
    ) {
        lastKnownHostPositionMs = currentPositionMs
        lastKnownGuestBufferMs = bufferedDurationMs
        lastKnownPlayerPlaying = isPlaying
        lastKnownPassthroughAudio = isPassthroughAudio
    }

    fun stopSession(message: String? = null) {
        stopInternal(sendLeave = true, releaseArbiter = true, endMessage = message)
    }

    private fun stopInternal(
        sendLeave: Boolean,
        releaseArbiter: Boolean,
        endMessage: String? = null,
    ) {
        heartbeatJob?.cancel()
        clockPingJob?.cancel()
        appLockGraceJob?.cancel()
        guestReconnectJob?.cancel()
        pendingSasJob?.cancel()
        lobbyOpen.set(false)
        dev.spatialfin.localsync.transport.WatchTogetherInviteShare.clearInviteFiles(context)

        val engine = hostEngine
        if (sendLeave && engine != null) {
            executeHostEffects(engine.endSession(LeaveReason.USER_EXIT), engine)
        }
        val ui = _uiState.value
        if (sendLeave && ui.isGuest && ui.sessionId != null && ui.localPeerId != null) {
            sendGuestMessage(
                SyncWsMessage.Leave(
                    sessionId = ui.sessionId,
                    peerId = ui.localPeerId,
                    stateEpoch = ui.stateEpoch,
                    commandId = UUID.randomUUID().toString(),
                    reason = LeaveReason.USER_EXIT,
                ),
            )
        }

        hostEngine = null
        hostWsServer?.stopGracefully()
        hostWsServer = null
        hostHttpServer?.stop()
        hostHttpServer = null
        assetRegistry.clear()
        lanDiscovery.stopAdvertising()
        hotspotManager.stopHotspot()

        guestWebSocket?.close(1000, "Session ended")
        guestWebSocket = null
        guestSession?.hotspotLease?.release?.invoke()
        guestSession = null
        guestPinnedOkHttp = null
        driftController.resetAll()

        if (releaseArbiter) {
            playbackSyncArbiter.release(ActiveSyncMode.LOCAL_WATCH_TOGETHER)
        }
        LocalSyncSessionService.stop(context)

        _statsSnapshot.value = null
        _uiState.value = LocalSyncUiState(errorMessage = endMessage)
        _commands.tryEmit(LocalSyncPlayerCommand.EndSession(endMessage))
    }

    private fun sendOrApplyTransport(action: TransportAction, posMs: Long, reason: PauseReason) {
        val ui = _uiState.value
        if (!ui.active) return
        val req = SyncWsMessage.TransportRequest(
            sessionId = ui.sessionId ?: return,
            peerId = ui.localPeerId ?: return,
            stateEpoch = ui.stateEpoch,
            commandId = UUID.randomUUID().toString(),
            action = action,
            posMs = posMs,
            reason = reason,
        )
        if (ui.isHost) {
            val engine = hostEngine ?: return
            executeHostEffects(engine.onTransportRequest(req, posMs, nowMonoMs()), engine)
        } else if (ui.isGuest) {
            sendGuestMessage(req)
        }
    }

    private fun sendGuestMessage(msg: SyncWsMessage) {
        val ws = guestWebSocket ?: return
        val payload = LocalSyncProtocol.json.encodeToString(SyncWsMessage.serializer(), msg)
        runCatching { ws.send(payload) }
    }

    private fun updateHostStats(engine: LocalSyncEngine) {
        val ui = _uiState.value
        _statsSnapshot.value = LocalSyncStatsSnapshot(
            active = true,
            role = LocalSyncRole.HOST,
            underlay = ui.underlay,
            endpointLabel = "${ui.hostEndpointIp.orEmpty()}:${ui.hostHttpPort ?: 0}",
            peerCount = engine.totalPeerCount(),
            playbackSpeed = engine.playbackSpeed,
            httpBytesTransferred = hostHttpServer?.totalBytesServed?.get() ?: 0L,
            httpErrorCount = hostHttpServer?.totalHttpErrors?.get() ?: 0L,
            lastPauseCause = engine.lastPauseReason?.name,
        )
    }

    private fun updateGuestStats(speed: Float = 1.0f) {
        val ui = _uiState.value
        _statsSnapshot.value = LocalSyncStatsSnapshot(
            active = true,
            role = LocalSyncRole.GUEST,
            underlay = ui.underlay,
            endpointLabel = "${ui.hostEndpointIp.orEmpty()}:${ui.hostHttpPort ?: 0}",
            peerCount = ui.peers.size,
            rttMs = driftController.currentMinRttMs(),
            clockOffsetMs = driftController.currentOffsetMs(),
            smoothedDriftMs = driftController.currentSmoothedDriftMs(),
            playbackSpeed = speed,
            hardSeekCount30s = driftController.recentHardSeekCount(nowMonoMs()),
            guestRamBufferMs = lastKnownGuestBufferMs,
            lastPauseCause = ui.pauseReason?.name,
        )
    }

    private fun nowMonoMs(): Long = SystemClock.elapsedRealtime()

    companion object {
        private const val APP_LOCK_GRACE_WINDOW_MS: Long = 5L * 60L * 1000L
    }
}
