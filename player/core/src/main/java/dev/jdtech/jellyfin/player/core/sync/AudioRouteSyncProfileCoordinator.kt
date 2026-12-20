package dev.jdtech.jellyfin.player.core.sync

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import dev.jdtech.jellyfin.player.core.splitav.SplitAvTheaterBridge
import dev.jdtech.jellyfin.player.core.splitav.TheaterSessionPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import timber.log.Timber

/**
 * Coarse PII-free local audio output route classes for per-route lip-sync offset persistence.
 * Never persists device names, USB serial numbers, or Bluetooth MAC addresses.
 */
enum class LocalAudioRouteClass(val displayLabel: String) {
    USB_AUDIO("USB Audio"),
    BLUETOOTH("Bluetooth"),
    WIRED_HEADSET("Wired Headset"),
    SPEAKER("Device Speaker"),
}

data class AudioRouteSyncState(
    val routeClass: LocalAudioRouteClass = LocalAudioRouteClass.SPEAKER,
    val isSplitAvOwner: Boolean = false,
    val currentOffsetMs: Long = 0L,
)

/**
 * Activity-scoped coordinator that observes the active local Android audio output route and
 * persists/restores coarse per-route audio lip-sync offsets via [AudioSubtitleSyncController].
 *
 * Automatically suspends local route writes and loads whenever Split-A/V Theater Audio owns
 * audio (`CONNECTING`, `PLAYING`, `RECOVERING`, `RECOVERY_PROMPT`), resuming immediately on
 * normal playback (`null` / `IDLE`) or local fold-back (`FOLDED_BACK_LOCAL`).
 */
class AudioRouteSyncProfileCoordinator(
    private val audioManager: AudioManager?,
    private val splitAvSnapshotFlow: StateFlow<dev.jdtech.jellyfin.player.core.splitav.TheaterSessionSnapshot?> =
        SplitAvTheaterBridge.snapshot,
    private val routeResolver: (() -> LocalAudioRouteClass)? = null,
) {
    constructor(context: Context) : this(
        audioManager = context.applicationContext.getSystemService(AudioManager::class.java),
    )

    private val _activeRouteState = MutableStateFlow(AudioRouteSyncState())
    val activeRouteState: StateFlow<AudioRouteSyncState> = _activeRouteState.asStateFlow()

    private val lock = Any()
    private val profiles = LinkedHashMap<LocalAudioRouteClass, Long>()

    @Volatile
    private var attachedSyncController: AudioSubtitleSyncController? = null

    @Volatile
    private var saveJsonCallback: ((String) -> Unit)? = null

    @Volatile
    private var isApplyingRouteOffset: Boolean = false

    private var offsetCollectorJob: Job? = null
    private var splitAvCollectorJob: Job? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null

    fun attach(
        scope: CoroutineScope,
        syncController: AudioSubtitleSyncController,
        loadJson: () -> String?,
        saveJson: (String) -> Unit,
    ) {
        detach()
        val loaded = decodeProfilesJson(loadJson())
        synchronized(lock) {
            profiles.clear()
            profiles.putAll(loaded)
        }
        attachedSyncController = syncController
        saveJsonCallback = saveJson
        syncController.retainAudioOffsetAcrossItems = true

        val initialRoute = resolveCurrentRoute()
        val initialSplitAvOwner = isSplitAvAudioOwner(splitAvSnapshotFlow.value?.phase)
        applyRouteIfLocalOwned(
            routeClass = initialRoute,
            isSplitAvOwner = initialSplitAvOwner,
            syncController = syncController,
        )

        val mgr = audioManager
        if (mgr != null) {
            val callback = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                    onRouteChanged()
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                    onRouteChanged()
                }
            }
            audioDeviceCallback = callback
            runCatching {
                mgr.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
            }.onFailure { err ->
                Timber.w(err, "AV_SYNC_ROUTE failed to register AudioDeviceCallback")
            }
        }

        splitAvCollectorJob = scope.launch {
            splitAvSnapshotFlow.collect { snapshot ->
                val splitAvOwner = isSplitAvAudioOwner(snapshot?.phase)
                val current = _activeRouteState.value
                if (splitAvOwner != current.isSplitAvOwner) {
                    val route = resolveCurrentRoute()
                    applyRouteIfLocalOwned(
                        routeClass = route,
                        isSplitAvOwner = splitAvOwner,
                        syncController = syncController,
                    )
                }
            }
        }

        offsetCollectorJob = scope.launch {
            syncController.audioOffsetMs.collect { newOffsetMs ->
                if (isApplyingRouteOffset) return@collect
                val splitAvOwner = isSplitAvAudioOwner(splitAvSnapshotFlow.value?.phase)
                val route = _activeRouteState.value.routeClass
                if (splitAvOwner) {
                    _activeRouteState.value = _activeRouteState.value.copy(
                        isSplitAvOwner = true,
                    )
                    return@collect
                }
                val clamped = newOffsetMs.coerceIn(
                    AudioSubtitleSyncController.MIN_AUDIO_OFFSET_MS,
                    AudioSubtitleSyncController.MAX_AUDIO_OFFSET_MS,
                )
                val serialized = synchronized(lock) {
                    if (profiles[route] == clamped) {
                        null
                    } else {
                        profiles[route] = clamped
                        encodeProfilesJson(profiles)
                    }
                }
                _activeRouteState.value = AudioRouteSyncState(
                    routeClass = route,
                    isSplitAvOwner = false,
                    currentOffsetMs = clamped,
                )
                if (serialized != null) {
                    Timber.i(
                        "AV_SYNC_ROUTE route=%s offsetMs=%d owner=LOCAL action=persist",
                        route.name,
                        clamped,
                    )
                    runCatching { saveJsonCallback?.invoke(serialized) }
                        .onFailure { Timber.w(it, "AV_SYNC_ROUTE failed to persist profiles JSON") }
                }
            }
        }
    }

    fun detach() {
        offsetCollectorJob?.cancel()
        offsetCollectorJob = null
        splitAvCollectorJob?.cancel()
        splitAvCollectorJob = null

        val callback = audioDeviceCallback
        audioDeviceCallback = null
        val mgr = audioManager
        if (callback != null && mgr != null) {
            runCatching { mgr.unregisterAudioDeviceCallback(callback) }
                .onFailure { Timber.w(it, "AV_SYNC_ROUTE failed to unregister AudioDeviceCallback") }
        }

        attachedSyncController?.retainAudioOffsetAcrossItems = false
        attachedSyncController = null
        saveJsonCallback = null
        isApplyingRouteOffset = false
    }

    /**
     * Re-evaluates the active audio route (used by [AudioDeviceCallback] and tests).
     */
    fun onRouteChanged() {
        val controller = attachedSyncController ?: return
        val route = resolveCurrentRoute()
        val splitAvOwner = isSplitAvAudioOwner(splitAvSnapshotFlow.value?.phase)
        applyRouteIfLocalOwned(
            routeClass = route,
            isSplitAvOwner = splitAvOwner,
            syncController = controller,
        )
    }

    fun snapshotProfiles(): Map<LocalAudioRouteClass, Long> =
        synchronized(lock) { LinkedHashMap(profiles) }

    private fun resolveCurrentRoute(): LocalAudioRouteClass {
        routeResolver?.let { return it() }
        val mgr = audioManager ?: return LocalAudioRouteClass.SPEAKER
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val routed = runCatching {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
                mgr.getAudioDevicesForAttributes(attrs)
            }.getOrNull()
            if (!routed.isNullOrEmpty()) {
                return classifyOutputDeviceTypes(routed.map { it.type })
            }
        }
        val outputs = runCatching { mgr.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull()
        return if (!outputs.isNullOrEmpty()) {
            classifyOutputDeviceTypes(outputs.map { it.type })
        } else {
            LocalAudioRouteClass.SPEAKER
        }
    }

    private fun applyRouteIfLocalOwned(
        routeClass: LocalAudioRouteClass,
        isSplitAvOwner: Boolean,
        syncController: AudioSubtitleSyncController,
    ) {
        if (isSplitAvOwner) {
            _activeRouteState.value = AudioRouteSyncState(
                routeClass = routeClass,
                isSplitAvOwner = true,
                currentOffsetMs = syncController.currentAudioOffsetMs(),
            )
            Timber.i(
                "AV_SYNC_ROUTE route=%s offsetMs=%d owner=SPLIT_AV",
                routeClass.name,
                syncController.currentAudioOffsetMs(),
            )
            return
        }

        val targetOffset = synchronized(lock) { profiles[routeClass] ?: 0L }
            .coerceIn(
                AudioSubtitleSyncController.MIN_AUDIO_OFFSET_MS,
                AudioSubtitleSyncController.MAX_AUDIO_OFFSET_MS,
            )

        isApplyingRouteOffset = true
        try {
            syncController.setAudioOffsetMs(targetOffset)
        } finally {
            isApplyingRouteOffset = false
        }
        _activeRouteState.value = AudioRouteSyncState(
            routeClass = routeClass,
            isSplitAvOwner = false,
            currentOffsetMs = targetOffset,
        )
        Timber.i(
            "AV_SYNC_ROUTE route=%s offsetMs=%d owner=LOCAL",
            routeClass.name,
            targetOffset,
        )
    }

    companion object {
        private const val SCHEMA_VERSION = 1

        /**
         * Canonical Split-A/V ownership predicate: active only while Theater Audio owns playback
         * (`CONNECTING`, `PLAYING`, `RECOVERING`, `RECOVERY_PROMPT`). Both normal non-Split-A/V
         * playback (`null` / `IDLE`) and local fold-back (`FOLDED_BACK_LOCAL`) return `false`.
         */
        fun isSplitAvAudioOwner(phase: TheaterSessionPhase?): Boolean =
            phase != null &&
                phase != TheaterSessionPhase.IDLE &&
                phase != TheaterSessionPhase.FOLDED_BACK_LOCAL

        /**
         * Classifies Android [AudioDeviceInfo] output type IDs into a single coarse route class
         * prioritized `USB_AUDIO > BLUETOOTH > WIRED_HEADSET > SPEAKER`.
         */
        fun classifyOutputDeviceTypes(deviceTypes: Collection<Int>): LocalAudioRouteClass {
            var hasUsb = false
            var hasBluetooth = false
            var hasWired = false
            for (type in deviceTypes) {
                when (type) {
                    AudioDeviceInfo.TYPE_USB_DEVICE,
                    AudioDeviceInfo.TYPE_USB_HEADSET,
                    AudioDeviceInfo.TYPE_USB_ACCESSORY -> hasUsb = true

                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    AudioDeviceInfo.TYPE_BLE_HEADSET,
                    AudioDeviceInfo.TYPE_BLE_SPEAKER,
                    AudioDeviceInfo.TYPE_BLE_BROADCAST,
                    AudioDeviceInfo.TYPE_HEARING_AID -> hasBluetooth = true

                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_LINE_ANALOG,
                    AudioDeviceInfo.TYPE_LINE_DIGITAL,
                    AudioDeviceInfo.TYPE_AUX_LINE -> hasWired = true
                }
            }
            return when {
                hasUsb -> LocalAudioRouteClass.USB_AUDIO
                hasBluetooth -> LocalAudioRouteClass.BLUETOOTH
                hasWired -> LocalAudioRouteClass.WIRED_HEADSET
                else -> LocalAudioRouteClass.SPEAKER
            }
        }

        fun encodeProfilesJson(profiles: Map<LocalAudioRouteClass, Long>): String {
            val routesObj = JSONObject()
            for ((route, offset) in profiles) {
                val clamped = offset.coerceIn(
                    AudioSubtitleSyncController.MIN_AUDIO_OFFSET_MS,
                    AudioSubtitleSyncController.MAX_AUDIO_OFFSET_MS,
                )
                routesObj.put(route.name, clamped)
            }
            return JSONObject().apply {
                put("v", SCHEMA_VERSION)
                put("routes", routesObj)
            }.toString()
        }

        fun decodeProfilesJson(raw: String?): Map<LocalAudioRouteClass, Long> {
            if (raw.isNullOrBlank()) return emptyMap()
            return runCatching {
                val root = JSONObject(raw)
                if (root.optInt("v", -1) != SCHEMA_VERSION) return emptyMap()
                val routesObj = root.optJSONObject("routes") ?: return emptyMap()
                val result = LinkedHashMap<LocalAudioRouteClass, Long>()
                for (route in LocalAudioRouteClass.entries) {
                    if (routesObj.has(route.name) && !routesObj.isNull(route.name)) {
                        val rawOffset = routesObj.optLong(route.name, 0L)
                        result[route] = rawOffset.coerceIn(
                            AudioSubtitleSyncController.MIN_AUDIO_OFFSET_MS,
                            AudioSubtitleSyncController.MAX_AUDIO_OFFSET_MS,
                        )
                    }
                }
                result
            }.onFailure { err ->
                Timber.w(err, "AV_SYNC_ROUTE corrupt profiles JSON; resetting to defaults")
            }.getOrDefault(emptyMap())
        }
    }
}
