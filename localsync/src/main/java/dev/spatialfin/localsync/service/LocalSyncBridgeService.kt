package dev.spatialfin.localsync.service

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import dagger.hilt.android.AndroidEntryPoint
import dev.spatialfin.localsync.ipc.LocalSyncBridgeIpc
import dev.spatialfin.localsync.ipc.LocalSyncBridgeIpcCodec
import dev.spatialfin.localsync.ipc.LocalSyncPlayerEvent
import dev.spatialfin.localsync.protocol.PauseReason
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Main-process Messenger IPC bridge endpoint connecting `:xrplayer` ([LocalSyncBridgeIpcClient])
 * to the `:main`-process `@Singleton` [LocalSyncSessionManager].
 *
 * Mirrors `SplitAvBridgeService` (`HandlerThread` + `IBinder.DeathRecipient`) so abrupt `:xrplayer`
 * process termination cleanly tears down or pauses the active Watch Together session.
 */
@AndroidEntryPoint
class LocalSyncBridgeService : Service() {

    @Inject lateinit var sessionManager: LocalSyncSessionManager

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var handlerThread: HandlerThread
    private lateinit var incomingHandler: Handler
    private lateinit var messenger: Messenger

    @Volatile private var clientMessenger: Messenger? = null
    @Volatile private var linkedClientBinder: IBinder? = null

    private val clientDeathRecipient = IBinder.DeathRecipient {
        if (!::incomingHandler.isInitialized) return@DeathRecipient
        incomingHandler.post {
            Timber.w("LocalSyncPlay: :xrplayer IPC binder died — cleaning up Watch Together session")
            unlinkClientDeathLocked()
            clientMessenger = null
            if (sessionManager.uiState.value.active) {
                sessionManager.onInterruption(PauseReason.BACKGROUNDED, 0L)
                sessionManager.stopSession("XR player exited")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        handlerThread = HandlerThread("LocalSyncBridgeIpc").apply { start() }
        incomingHandler = Handler(handlerThread.looper) { msg -> handleIncoming(msg) }
        messenger = Messenger(incomingHandler)

        serviceScope.launch {
            sessionManager.uiState.collect { state ->
                sendToClient(
                    LocalSyncBridgeIpc.MSG_UI_SNAPSHOT,
                    LocalSyncBridgeIpcCodec.encodeUiState(state),
                )
            }
        }
        serviceScope.launch {
            sessionManager.statsSnapshot.collect { stats ->
                if (stats != null) {
                    sendToClient(
                        LocalSyncBridgeIpc.MSG_STATS_SNAPSHOT,
                        LocalSyncBridgeIpcCodec.encodeStats(stats),
                    )
                }
            }
        }
        serviceScope.launch {
            sessionManager.discoveredHosts.collect { hosts ->
                sendToClient(
                    LocalSyncBridgeIpc.MSG_LAN_HOSTS,
                    LocalSyncBridgeIpcCodec.encodeLanHosts(hosts),
                )
            }
        }
        serviceScope.launch {
            sessionManager.commands.collect { cmd ->
                sendToClient(
                    LocalSyncBridgeIpc.MSG_PLAYER_COMMAND,
                    LocalSyncBridgeIpcCodec.encodeCommand(cmd),
                )
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        unlinkClientDeathLocked()
        clientMessenger = null
        serviceScope.cancel()
        if (::handlerThread.isInitialized) {
            handlerThread.quitSafely()
        }
        super.onDestroy()
    }

    private fun handleIncoming(msg: Message): Boolean {
        when (msg.what) {
            LocalSyncBridgeIpc.MSG_REGISTER -> {
                val client = msg.replyTo ?: return true
                unlinkClientDeathLocked()
                linkClientDeathLocked(client.binder)
                clientMessenger = client
                // Push immediate current snapshots so newly-bound :xrplayer hydrates immediately.
                sendToClient(
                    LocalSyncBridgeIpc.MSG_UI_SNAPSHOT,
                    LocalSyncBridgeIpcCodec.encodeUiState(sessionManager.uiState.value),
                )
                sessionManager.statsSnapshot.value?.let { stats ->
                    sendToClient(
                        LocalSyncBridgeIpc.MSG_STATS_SNAPSHOT,
                        LocalSyncBridgeIpcCodec.encodeStats(stats),
                    )
                }
                sendToClient(
                    LocalSyncBridgeIpc.MSG_LAN_HOSTS,
                    LocalSyncBridgeIpcCodec.encodeLanHosts(sessionManager.discoveredHosts.value),
                )
                Timber.i("LocalSyncPlay: LocalSyncBridgeService registered :xrplayer client")
                return true
            }

            LocalSyncBridgeIpc.MSG_UNREGISTER -> {
                val userExit = msg.arg1 == LocalSyncBridgeIpc.UNREGISTER_USER_EXIT
                unlinkClientDeathLocked()
                clientMessenger = null
                if (userExit && sessionManager.uiState.value.active) {
                    sessionManager.stopSession(null)
                }
                Timber.i("LocalSyncPlay: LocalSyncBridgeService unregistered :xrplayer client userExit=%b", userExit)
                return true
            }

            LocalSyncBridgeIpc.MSG_UI_ACTION -> {
                val raw = msg.data?.getString(LocalSyncBridgeIpc.KEY_JSON) ?: return true
                val action = LocalSyncBridgeIpcCodec.decodeUiAction(raw) ?: return true
                sessionManager.dispatchUiAction(action)
                return true
            }

            LocalSyncBridgeIpc.MSG_PLAYER_EVENT -> {
                val raw = msg.data?.getString(LocalSyncBridgeIpc.KEY_JSON) ?: return true
                val event = LocalSyncBridgeIpcCodec.decodePlayerEvent(raw) ?: return true
                dispatchPlayerEvent(event)
                return true
            }

            else -> return false
        }
    }

    private fun dispatchPlayerEvent(event: LocalSyncPlayerEvent) {
        when (event) {
            is LocalSyncPlayerEvent.UserPlay -> sessionManager.onUserPlay(event.currentPositionMs)
            is LocalSyncPlayerEvent.UserPause -> sessionManager.onUserPause(event.currentPositionMs)
            is LocalSyncPlayerEvent.UserSeek -> sessionManager.onUserSeek(event.targetPositionMs)
            is LocalSyncPlayerEvent.UserSkipIntro -> sessionManager.onUserSkipIntro(event.targetPositionMs)
            is LocalSyncPlayerEvent.UserSelectItem -> sessionManager.onUserSelectItem(event.itemSeq)
            is LocalSyncPlayerEvent.Interruption -> sessionManager.onInterruption(event.reason, event.currentPositionMs)
            is LocalSyncPlayerEvent.BufferingChanged -> sessionManager.onBufferingChanged(
                buffering = event.buffering,
                bufferedDurationMs = event.bufferedDurationMs,
                currentPositionMs = event.currentPositionMs,
            )
            is LocalSyncPlayerEvent.BarrierPlayerReady -> sessionManager.onBarrierPlayerReady(event.barrierSeq)
            is LocalSyncPlayerEvent.ScheduledStartExecuted -> sessionManager.onScheduledStartExecuted(event.barrierSeq)
            LocalSyncPlayerEvent.ItemEnded -> sessionManager.onItemEnded()
            is LocalSyncPlayerEvent.DecoderUnsupported -> sessionManager.onDecoderUnsupported(event.reason)
            is LocalSyncPlayerEvent.PositionSample -> sessionManager.onPositionSample(
                currentPositionMs = event.currentPositionMs,
                bufferedDurationMs = event.bufferedDurationMs,
                isPlaying = event.isPlaying,
                isPassthroughAudio = event.isPassthroughAudio,
            )
        }
    }

    private fun sendToClient(what: Int, payload: String) {
        val client = clientMessenger ?: return
        val msg = Message.obtain(null, what).apply {
            data = Bundle().apply { putString(LocalSyncBridgeIpc.KEY_JSON, payload) }
        }
        runCatching { client.send(msg) }
            .onFailure { Timber.w(it, "LocalSyncPlay: failed to push IPC msg=%d to :xrplayer", what) }
    }

    private fun linkClientDeathLocked(binder: IBinder) {
        runCatching {
            binder.linkToDeath(clientDeathRecipient, 0)
            linkedClientBinder = binder
        }.onFailure { Timber.w(it, "LocalSyncPlay: failed to linkToDeath on :xrplayer binder") }
    }

    private fun unlinkClientDeathLocked() {
        val prev = linkedClientBinder ?: return
        linkedClientBinder = null
        runCatching { prev.unlinkToDeath(clientDeathRecipient, 0) }
    }
}
