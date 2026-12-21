package dev.spatialfin.localsync.ipc

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import dev.jdtech.jellyfin.network.UrlTargetPolicy
import dev.jdtech.jellyfin.network.newBuilderWithSsrfGuard
import dev.spatialfin.localsync.hosting.EphemeralTlsContext
import dev.spatialfin.localsync.protocol.LocalSyncProtocol
import dev.spatialfin.localsync.protocol.PauseReason
import dev.spatialfin.localsync.service.GuestStreamCredentials
import dev.spatialfin.localsync.service.LocalSyncBridgeService
import dev.spatialfin.localsync.service.LocalSyncPlayerBridge
import dev.spatialfin.localsync.service.LocalSyncPlayerCommand
import dev.spatialfin.localsync.service.LocalSyncStatsSnapshot
import dev.spatialfin.localsync.service.LocalSyncUiAction
import dev.spatialfin.localsync.service.LocalSyncUiState
import dev.spatialfin.localsync.transport.DiscoveredLocalSyncHost
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import okhttp3.OkHttpClient
import timber.log.Timber

/**
 * Symmetric cross-process Messenger IPC constants for `:xrplayer` <-> `:main` Watch Together.
 * Never passes `Parcelable Network` across Binder; XR connects over LAN/Wi-Fi and builds its own
 * SPKI-pinned `OkHttpClient` from [GuestStreamCredentials] in [MSG_UI_SNAPSHOT].
 */
object LocalSyncBridgeIpc {
    const val MSG_REGISTER: Int = 1
    const val MSG_UNREGISTER: Int = 2
    const val MSG_UI_SNAPSHOT: Int = 3
    const val MSG_STATS_SNAPSHOT: Int = 4
    const val MSG_LAN_HOSTS: Int = 5
    const val MSG_UI_ACTION: Int = 6
    const val MSG_PLAYER_COMMAND: Int = 7
    const val MSG_PLAYER_EVENT: Int = 8

    const val KEY_JSON: String = "json"
    const val UNREGISTER_USER_EXIT: Int = 1
    const val UNREGISTER_ABRUPT: Int = 0
}

@Serializable
sealed interface LocalSyncPlayerEvent {
    @Serializable
    @SerialName("user_play")
    data class UserPlay(val currentPositionMs: Long) : LocalSyncPlayerEvent

    @Serializable
    @SerialName("user_pause")
    data class UserPause(val currentPositionMs: Long) : LocalSyncPlayerEvent

    @Serializable
    @SerialName("user_seek")
    data class UserSeek(val targetPositionMs: Long) : LocalSyncPlayerEvent

    @Serializable
    @SerialName("user_skip_intro")
    data class UserSkipIntro(val targetPositionMs: Long) : LocalSyncPlayerEvent

    @Serializable
    @SerialName("user_select_item")
    data class UserSelectItem(val itemSeq: Int) : LocalSyncPlayerEvent

    @Serializable
    @SerialName("interruption")
    data class Interruption(val reason: PauseReason, val currentPositionMs: Long) : LocalSyncPlayerEvent

    @Serializable
    @SerialName("buffering_changed")
    data class BufferingChanged(
        val buffering: Boolean,
        val bufferedDurationMs: Long,
        val currentPositionMs: Long,
    ) : LocalSyncPlayerEvent

    @Serializable
    @SerialName("barrier_ready")
    data class BarrierPlayerReady(val barrierSeq: Long) : LocalSyncPlayerEvent

    @Serializable
    @SerialName("scheduled_start_executed")
    data class ScheduledStartExecuted(val barrierSeq: Long) : LocalSyncPlayerEvent

    @Serializable
    @SerialName("item_ended")
    data object ItemEnded : LocalSyncPlayerEvent

    @Serializable
    @SerialName("decoder_unsupported")
    data class DecoderUnsupported(val reason: String) : LocalSyncPlayerEvent

    @Serializable
    @SerialName("position_sample")
    data class PositionSample(
        val currentPositionMs: Long,
        val bufferedDurationMs: Long,
        val isPlaying: Boolean,
        val isPassthroughAudio: Boolean,
    ) : LocalSyncPlayerEvent
}

object LocalSyncBridgeIpcCodec {
    private val lanHostsSerializer = ListSerializer(DiscoveredLocalSyncHost.serializer())

    fun encodeUiState(state: LocalSyncUiState): String =
        LocalSyncProtocol.json.encodeToString(LocalSyncUiState.serializer(), state)

    fun decodeUiState(raw: String): LocalSyncUiState? =
        runCatching { LocalSyncProtocol.json.decodeFromString(LocalSyncUiState.serializer(), raw) }.getOrNull()

    fun encodeStats(stats: LocalSyncStatsSnapshot): String =
        LocalSyncProtocol.json.encodeToString(LocalSyncStatsSnapshot.serializer(), stats)

    fun decodeStats(raw: String): LocalSyncStatsSnapshot? =
        runCatching { LocalSyncProtocol.json.decodeFromString(LocalSyncStatsSnapshot.serializer(), raw) }.getOrNull()

    fun encodeLanHosts(hosts: List<DiscoveredLocalSyncHost>): String =
        LocalSyncProtocol.json.encodeToString(lanHostsSerializer, hosts)

    fun decodeLanHosts(raw: String): List<DiscoveredLocalSyncHost>? =
        runCatching { LocalSyncProtocol.json.decodeFromString(lanHostsSerializer, raw) }.getOrNull()

    fun encodeUiAction(action: LocalSyncUiAction): String =
        LocalSyncProtocol.json.encodeToString(LocalSyncUiAction.serializer(), action)

    fun decodeUiAction(raw: String): LocalSyncUiAction? =
        runCatching { LocalSyncProtocol.json.decodeFromString(LocalSyncUiAction.serializer(), raw) }.getOrNull()

    fun encodeCommand(command: LocalSyncPlayerCommand): String =
        LocalSyncProtocol.json.encodeToString(LocalSyncPlayerCommand.serializer(), command)

    fun decodeCommand(raw: String): LocalSyncPlayerCommand? =
        runCatching { LocalSyncProtocol.json.decodeFromString(LocalSyncPlayerCommand.serializer(), raw) }.getOrNull()

    fun encodePlayerEvent(event: LocalSyncPlayerEvent): String =
        LocalSyncProtocol.json.encodeToString(LocalSyncPlayerEvent.serializer(), event)

    fun decodePlayerEvent(raw: String): LocalSyncPlayerEvent? =
        runCatching { LocalSyncProtocol.json.decodeFromString(LocalSyncPlayerEvent.serializer(), raw) }.getOrNull()

    fun buildPinnedGuestClient(
        baseClient: OkHttpClient,
        creds: GuestStreamCredentials,
    ): OkHttpClient {
        val (sslContext, trustManager, hostnameVerifier) =
            EphemeralTlsContext.createPinnedClientTls(creds.hostSpki)
        return baseClient.newBuilderWithSsrfGuard(
            policy = UrlTargetPolicy.PRIVATE_LAN_ONLY,
            allowCrossOriginRedirects = false,
            maxRedirects = 0,
        )
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier(hostnameVerifier)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val req = chain.request().newBuilder()
                    .header(LocalSyncProtocol.AUTH_HEADER_NAME, creds.sessionToken)
                    .build()
                chain.proceed(req)
            }
            .build()
    }
}

/**
 * `:xrplayer`-side [LocalSyncPlayerBridge] proxy that binds to [LocalSyncBridgeService] in `:main`.
 */
class LocalSyncBridgeIpcClient(
    private val context: Context,
    private val baseOkHttpClient: OkHttpClient,
) : LocalSyncPlayerBridge {

    private val _uiState = MutableStateFlow(LocalSyncUiState())
    override val uiState: StateFlow<LocalSyncUiState> = _uiState.asStateFlow()

    private val _statsSnapshot = MutableStateFlow<LocalSyncStatsSnapshot?>(null)
    override val statsSnapshot: StateFlow<LocalSyncStatsSnapshot?> = _statsSnapshot.asStateFlow()

    private val _commands = MutableSharedFlow<LocalSyncPlayerCommand>(extraBufferCapacity = 32)
    override val commands: SharedFlow<LocalSyncPlayerCommand> = _commands.asSharedFlow()

    private val _discoveredHosts = MutableStateFlow<List<DiscoveredLocalSyncHost>>(emptyList())
    val discoveredHosts: StateFlow<List<DiscoveredLocalSyncHost>> = _discoveredHosts.asStateFlow()

    private val bound = AtomicBoolean(false)
    private val pendingOutbound = ConcurrentLinkedQueue<Pair<Int, String>>()

    @Volatile private var serviceMessenger: Messenger? = null
    @Volatile private var cachedGuestCreds: GuestStreamCredentials? = null
    @Volatile private var cachedGuestClient: OkHttpClient? = null

    private var handlerThread: HandlerThread? = null
    private var incomingMessenger: Messenger? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service == null) return
            val remote = Messenger(service)
            serviceMessenger = remote
            val regMsg = Message.obtain(null, LocalSyncBridgeIpc.MSG_REGISTER).apply {
                replyTo = incomingMessenger
            }
            runCatching { remote.send(regMsg) }
                .onFailure { Timber.w(it, "LocalSyncPlay: IPC register send failed") }
            flushPending(remote)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceMessenger = null
        }
    }

    fun bind() {
        if (!bound.compareAndSet(false, true)) return
        val thread = HandlerThread("LocalSyncBridgeIpcClient").apply { start() }
        handlerThread = thread
        incomingMessenger = Messenger(
            Handler(thread.looper) { msg ->
                handleIncoming(msg)
                true
            },
        )
        val intent = Intent(context.applicationContext, LocalSyncBridgeService::class.java)
        runCatching {
            context.applicationContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        }.onFailure { err ->
            Timber.w(err, "LocalSyncPlay: failed to bind LocalSyncBridgeService")
            bound.set(false)
        }
    }

    fun unbind(userExit: Boolean) {
        if (!bound.compareAndSet(true, false)) return
        val remote = serviceMessenger
        serviceMessenger = null
        if (remote != null) {
            val msg = Message.obtain(
                null,
                LocalSyncBridgeIpc.MSG_UNREGISTER,
                if (userExit) LocalSyncBridgeIpc.UNREGISTER_USER_EXIT else LocalSyncBridgeIpc.UNREGISTER_ABRUPT,
                0,
            )
            runCatching { remote.send(msg) }
        }
        runCatching { context.applicationContext.unbindService(connection) }
        handlerThread?.quitSafely()
        handlerThread = null
        incomingMessenger = null
        pendingOutbound.clear()
        cachedGuestCreds = null
        cachedGuestClient = null
    }

    fun getGuestOkHttpClient(): OkHttpClient? {
        val creds = _uiState.value.guestCredentials ?: return null
        if (cachedGuestCreds == creds && cachedGuestClient != null) {
            return cachedGuestClient
        }
        val built = runCatching {
            LocalSyncBridgeIpcCodec.buildPinnedGuestClient(baseOkHttpClient, creds)
        }.onFailure { Timber.w(it, "LocalSyncPlay: failed to build pinned Guest OkHttpClient in :xrplayer") }
            .getOrNull()
        cachedGuestCreds = creds
        cachedGuestClient = built
        return built
    }

    override fun dispatchUiAction(action: LocalSyncUiAction) {
        sendJson(LocalSyncBridgeIpc.MSG_UI_ACTION, LocalSyncBridgeIpcCodec.encodeUiAction(action))
    }

    override fun onUserPlay(currentPositionMs: Long) =
        sendEvent(LocalSyncPlayerEvent.UserPlay(currentPositionMs))

    override fun onUserPause(currentPositionMs: Long) =
        sendEvent(LocalSyncPlayerEvent.UserPause(currentPositionMs))

    override fun onUserSeek(targetPositionMs: Long) =
        sendEvent(LocalSyncPlayerEvent.UserSeek(targetPositionMs))

    override fun onUserSkipIntro(targetPositionMs: Long) =
        sendEvent(LocalSyncPlayerEvent.UserSkipIntro(targetPositionMs))

    override fun onUserSelectItem(itemSeq: Int) =
        sendEvent(LocalSyncPlayerEvent.UserSelectItem(itemSeq))

    override fun onInterruption(reason: PauseReason, currentPositionMs: Long) =
        sendEvent(LocalSyncPlayerEvent.Interruption(reason, currentPositionMs))

    override fun onBufferingChanged(buffering: Boolean, bufferedDurationMs: Long, currentPositionMs: Long) =
        sendEvent(LocalSyncPlayerEvent.BufferingChanged(buffering, bufferedDurationMs, currentPositionMs))

    override fun onBarrierPlayerReady(barrierSeq: Long) =
        sendEvent(LocalSyncPlayerEvent.BarrierPlayerReady(barrierSeq))

    override fun onScheduledStartExecuted(barrierSeq: Long) =
        sendEvent(LocalSyncPlayerEvent.ScheduledStartExecuted(barrierSeq))

    override fun onItemEnded() =
        sendEvent(LocalSyncPlayerEvent.ItemEnded)

    override fun onDecoderUnsupported(reason: String) =
        sendEvent(LocalSyncPlayerEvent.DecoderUnsupported(reason))

    override fun onPositionSample(
        currentPositionMs: Long,
        bufferedDurationMs: Long,
        isPlaying: Boolean,
        isPassthroughAudio: Boolean,
    ) = sendEvent(
        LocalSyncPlayerEvent.PositionSample(
            currentPositionMs = currentPositionMs,
            bufferedDurationMs = bufferedDurationMs,
            isPlaying = isPlaying,
            isPassthroughAudio = isPassthroughAudio,
        ),
    )

    private fun sendEvent(event: LocalSyncPlayerEvent) {
        sendJson(LocalSyncBridgeIpc.MSG_PLAYER_EVENT, LocalSyncBridgeIpcCodec.encodePlayerEvent(event))
    }

    private fun sendJson(what: Int, payload: String) {
        val remote = serviceMessenger
        if (remote == null) {
            if (what != LocalSyncBridgeIpc.MSG_PLAYER_EVENT || pendingOutbound.size < 32) {
                pendingOutbound.add(what to payload)
            }
            return
        }
        val msg = Message.obtain(null, what).apply {
            data = Bundle().apply { putString(LocalSyncBridgeIpc.KEY_JSON, payload) }
        }
        runCatching { remote.send(msg) }
            .onFailure { Timber.w(it, "LocalSyncPlay: IPC send failed what=%d", what) }
    }

    private fun flushPending(remote: Messenger) {
        while (true) {
            val next = pendingOutbound.poll() ?: break
            val msg = Message.obtain(null, next.first).apply {
                data = Bundle().apply { putString(LocalSyncBridgeIpc.KEY_JSON, next.second) }
            }
            runCatching { remote.send(msg) }
        }
    }

    private fun handleIncoming(msg: Message) {
        val raw = msg.data?.getString(LocalSyncBridgeIpc.KEY_JSON) ?: return
        when (msg.what) {
            LocalSyncBridgeIpc.MSG_UI_SNAPSHOT -> {
                LocalSyncBridgeIpcCodec.decodeUiState(raw)?.let { state ->
                    _uiState.value = state
                    if (state.guestCredentials == null) {
                        cachedGuestCreds = null
                        cachedGuestClient = null
                    }
                }
            }
            LocalSyncBridgeIpc.MSG_STATS_SNAPSHOT -> {
                _statsSnapshot.value = LocalSyncBridgeIpcCodec.decodeStats(raw)
            }
            LocalSyncBridgeIpc.MSG_LAN_HOSTS -> {
                LocalSyncBridgeIpcCodec.decodeLanHosts(raw)?.let { hosts ->
                    _discoveredHosts.value = hosts
                }
            }
            LocalSyncBridgeIpc.MSG_PLAYER_COMMAND -> {
                LocalSyncBridgeIpcCodec.decodeCommand(raw)?.let { cmd ->
                    _commands.tryEmit(cmd)
                }
            }
        }
    }
}
