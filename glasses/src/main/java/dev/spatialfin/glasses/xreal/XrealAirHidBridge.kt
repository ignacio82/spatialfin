package dev.spatialfin.glasses.xreal

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import dev.spatialfin.glasses.GlassesCapabilities
import dev.spatialfin.glasses.GlassesCommandResult
import dev.spatialfin.glasses.GlassesDisplayMode
import dev.spatialfin.glasses.GlassesHardwareBridge
import dev.spatialfin.glasses.GlassesHardwareState
import dev.spatialfin.glasses.GlassesTelemetryCounters
import dev.spatialfin.glasses.GlassesTintLevel
import dev.spatialfin.glasses.WearState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * USB HID control-plane driver for XREAL Air / Air 2 / Air 2 Pro (`MI_04`, Interface 4).
 *
 * - Owns `MI_04` exclusively on a single serialized coroutine dispatcher (`limitedParallelism(1)`).
 * - Leaves `MI_03` (IMU) unclaimed.
 * - Enforces a `1,000 ms` handshake budget, `500 ms` per-command timeout, and a 3-failure circuit
 *   breaker falling back to `GenericDisplayPortBridge`.
 * - Aggregates packet counters into a single `GLASSES_HID` log every `30 s` (zero per-packet logs).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class XrealAirHidBridge(
    private val usbManager: UsbManager,
    private val device: UsbDevice,
    private val counters: GlassesTelemetryCounters = GlassesTelemetryCounters(),
    private val onCircuitBreakerTripped: () -> Unit = {},
) : GlassesHardwareBridge {

    val deviceName: String = device.deviceName
    val productId: Int = device.productId
    val modelName: String = XrealAirProtocol.modelNameForPid(device.productId)

    private val serialDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val seqCounter = AtomicInteger(0x100)
    private val consecutiveFailures = AtomicInteger(0)
    private val detached = AtomicBoolean(false)

    private val _state = MutableStateFlow<GlassesHardwareState>(
        GlassesHardwareState.Connecting(device.productId, modelName),
    )
    override val state: StateFlow<GlassesHardwareState> = _state.asStateFlow()

    private val _capabilities = MutableStateFlow(GlassesCapabilities())
    override val capabilities: StateFlow<GlassesCapabilities> = _capabilities.asStateFlow()

    private val _wearState = MutableStateFlow(WearState.UNKNOWN)
    override val wearState: StateFlow<WearState> = _wearState.asStateFlow()

    private val _currentBrightness = MutableStateFlow<Int?>(null)
    override val currentBrightness: StateFlow<Int?> = _currentBrightness.asStateFlow()

    private val _currentTint = MutableStateFlow<GlassesTintLevel?>(null)
    override val currentTint: StateFlow<GlassesTintLevel?> = _currentTint.asStateFlow()

    @Volatile
    private var connection: UsbDeviceConnection? = null

    @Volatile
    private var mi04Interface: UsbInterface? = null

    @Volatile
    private var mi04In: UsbEndpoint? = null

    @Volatile
    private var mi04Out: UsbEndpoint? = null

    private var telemetryJob: Job? = null
    private var asyncPollJob: Job? = null
    private val rxScratch = ByteArray(XrealAirProtocol.REPORT_SIZE)

    suspend fun connectAndHandshake(): Boolean = withContext(serialDispatcher) {
        if (detached.get() || !XrealAirProtocol.isAllowedAirDevice(device)) return@withContext false

        val iface = findMi04Interface(device) ?: run {
            Timber.w("GLASSES_HID MI_04 interface not found on pid=0x%04x", device.productId)
            return@withContext false
        }
        val (inEp, outEp) = findEndpoints(iface) ?: run {
            Timber.w("GLASSES_HID MI_04 endpoints missing on pid=0x%04x", device.productId)
            return@withContext false
        }
        val conn = runCatching { usbManager.openDevice(device) }.getOrNull() ?: run {
            Timber.w("GLASSES_HID usbManager.openDevice returned null for pid=0x%04x", device.productId)
            return@withContext false
        }
        if (!conn.claimInterface(iface, true)) {
            Timber.w("GLASSES_HID claimInterface(MI_04) failed for pid=0x%04x", device.productId)
            conn.close()
            return@withContext false
        }

        connection = conn
        mi04Interface = iface
        mi04In = inEp
        mi04Out = outEp

        val handshakeOk = withTimeoutOrNull(HANDSHAKE_TIMEOUT_MS) {
            val mcuFrame = sendAndReceiveLocked(
                XrealAirProtocol.buildGetMcuFirmware(nextSeq()),
                expectedMsgId = XrealAirProtocol.MSG_GET_MCU_FW,
                timeoutMs = COMMAND_TIMEOUT_MS,
            ) ?: return@withTimeoutOrNull false

            val mcuFw = mcuFrame.dataAsAscii().ifBlank { null }
            val dpFw = sendAndReceiveLocked(
                XrealAirProtocol.buildGetDpFirmware(nextSeq()),
                expectedMsgId = XrealAirProtocol.MSG_GET_DP_FW,
                timeoutMs = COMMAND_TIMEOUT_MS,
            )?.dataAsAscii()?.ifBlank { null }

            val brightness = sendAndReceiveLocked(
                XrealAirProtocol.buildGetBrightness(nextSeq()),
                expectedMsgId = XrealAirProtocol.MSG_GET_BRIGHTNESS,
                timeoutMs = COMMAND_TIMEOUT_MS,
            )?.dataAsU32Le()?.coerceIn(
                XrealAirProtocol.MIN_BRIGHTNESS_STEP,
                XrealAirProtocol.MAX_BRIGHTNESS_STEP,
            )
            _currentBrightness.value = brightness

            var supportsEc = false
            if (device.productId == XrealAirProtocol.PID_AIR_2_PRO) {
                val gearCount = sendAndReceiveLocked(
                    XrealAirProtocol.buildGetEcGearCount(nextSeq()),
                    expectedMsgId = XrealAirProtocol.MSG_GET_EC_GEAR_COUNT,
                    timeoutMs = COMMAND_TIMEOUT_MS,
                )?.dataAsU8() ?: 0
                if (gearCount >= 3) {
                    supportsEc = true
                    val currentGear = sendAndReceiveLocked(
                        XrealAirProtocol.buildGetEcGear(nextSeq()),
                        expectedMsgId = XrealAirProtocol.MSG_GET_EC_GEAR,
                        timeoutMs = COMMAND_TIMEOUT_MS,
                    )?.dataAsU8()
                    if (currentGear != null) {
                        _currentTint.value = GlassesTintLevel.fromGearIndex(currentGear)
                    }
                }
            }

            _capabilities.value = GlassesCapabilities(
                vendorId = device.vendorId,
                productId = device.productId,
                modelName = modelName,
                firmwareVersion = mcuFw,
                dpFirmwareVersion = dpFw,
                supportsBrightness = true,
                maxBrightnessSteps = XrealAirProtocol.MAX_BRIGHTNESS_STEP,
                supportsElectrochromicTint = supportsEc,
                supportsWearSensor = true,
                supportsDisplayModeSwitch = true,
                isKnownSdrPanel = true,
            )
            _state.value = GlassesHardwareState.Connected(
                productId = device.productId,
                modelName = modelName,
                firmwareVersion = mcuFw,
                dpFirmwareVersion = dpFw,
            )
            Timber.i(
                "GLASSES_HID connected model=%s pid=0x%04x mcu=%s dp=%s ec=%s brightness=%s",
                modelName,
                device.productId,
                mcuFw ?: "unknown",
                dpFw ?: "unknown",
                supportsEc,
                brightness?.toString() ?: "?",
            )
            true
        } ?: false

        if (handshakeOk) {
            startPeriodicTelemetryAndAsyncPoll()
        }
        handshakeOk
    }

    override suspend fun setBrightness(level: Int): GlassesCommandResult = withContext(serialDispatcher) {
        if (detached.get() || connection == null) return@withContext GlassesCommandResult.Failed("Not connected")
        val clamped = level.coerceIn(
            XrealAirProtocol.MIN_BRIGHTNESS_STEP,
            XrealAirProtocol.MAX_BRIGHTNESS_STEP,
        )
        val reply = sendAndReceiveLocked(
            XrealAirProtocol.buildSetBrightness(nextSeq(), clamped),
            expectedMsgId = XrealAirProtocol.MSG_SET_BRIGHTNESS,
            timeoutMs = COMMAND_TIMEOUT_MS,
        )
        if (reply != null && reply.status == 0) {
            _currentBrightness.value = clamped
            GlassesCommandResult.Success
        } else {
            GlassesCommandResult.Failed("Brightness write failed")
        }
    }

    override suspend fun setTint(level: GlassesTintLevel): GlassesCommandResult = withContext(serialDispatcher) {
        if (!_capabilities.value.supportsElectrochromicTint) {
            return@withContext GlassesCommandResult.Unsupported
        }
        if (detached.get() || connection == null) return@withContext GlassesCommandResult.Failed("Not connected")
        val reply = sendAndReceiveLocked(
            XrealAirProtocol.buildSetEcGear(nextSeq(), level),
            expectedMsgId = XrealAirProtocol.MSG_SET_EC_GEAR,
            timeoutMs = COMMAND_TIMEOUT_MS,
        )
        if (reply != null && reply.status == 0) {
            _currentTint.value = level
            GlassesCommandResult.Success
        } else {
            GlassesCommandResult.Failed("EC tint write failed")
        }
    }

    /**
     * Reads the current display mode code via `msgid 0x07` (used by Phase 3 diagnostics).
     */
    suspend fun readDisplayModeCode(): Int? = withContext(serialDispatcher) {
        if (detached.get() || connection == null) return@withContext null
        sendAndReceiveLocked(
            XrealAirProtocol.buildGetDisplayMode(nextSeq()),
            expectedMsgId = XrealAirProtocol.MSG_GET_DISP_MODE,
            timeoutMs = COMMAND_TIMEOUT_MS,
        )?.dataAsU32Le()
    }

    override suspend fun requestDisplayMode(
        mode: GlassesDisplayMode,
        switchTxId: String,
    ): GlassesCommandResult {
        Timber.i(
            "GLASSES_HPD tx=%s requestMode=%s code=%d",
            switchTxId,
            mode.key,
            mode.modeCode,
        )
        return writeDisplayModeCode(mode.modeCode)
    }

    /**
     * Requests a DisplayPort mode transition via `msgid 0x08` (used by Phase 3 HPD state machine).
     */
    suspend fun writeDisplayModeCode(modeCode: Int): GlassesCommandResult = withContext(serialDispatcher) {
        if (detached.get() || connection == null) return@withContext GlassesCommandResult.Failed("Not connected")
        val reply = sendAndReceiveLocked(
            XrealAirProtocol.buildSetDisplayMode(nextSeq(), modeCode),
            expectedMsgId = XrealAirProtocol.MSG_SET_DISP_MODE,
            timeoutMs = COMMAND_TIMEOUT_MS,
        )
        if (reply != null && reply.status == 0) {
            GlassesCommandResult.Success
        } else {
            GlassesCommandResult.Failed("Display mode write failed")
        }
    }

    override fun isConnectionHealthy(): Boolean {
        if (detached.get()) return false
        val conn = connection ?: return false
        return runCatching { conn.fileDescriptor >= 0 }.getOrDefault(false)
    }

    override fun detach() {
        if (!detached.compareAndSet(false, true)) return
        telemetryJob?.cancel()
        telemetryJob = null
        asyncPollJob?.cancel()
        asyncPollJob = null
        bridgeScope.cancel()

        val conn = connection
        val iface = mi04Interface
        connection = null
        mi04Interface = null
        mi04In = null
        mi04Out = null
        if (conn != null) {
            if (iface != null) {
                runCatching { conn.releaseInterface(iface) }
            }
            runCatching { conn.close() }
        }
        Timber.i("GLASSES_HID detached %s", counters.formatSummary())
        _state.value = GlassesHardwareState.Disconnected
    }

    private fun startPeriodicTelemetryAndAsyncPoll() {
        telemetryJob?.cancel()
        telemetryJob = bridgeScope.launch {
            while (isActive && !detached.get()) {
                delay(TELEMETRY_INTERVAL_MS)
                Timber.i(counters.formatSummary())
            }
        }
        // Lightweight serialized poll to pick up async 0x6C04 wear-sensor push events without
        // competing with synchronous commands on the same MI_04 endpoint.
        asyncPollJob?.cancel()
        asyncPollJob = bridgeScope.launch(serialDispatcher) {
            while (isActive && !detached.get()) {
                val conn = connection
                val inEp = mi04In
                if (conn != null && inEp != null) {
                    val n = conn.bulkTransfer(inEp, rxScratch, rxScratch.size, ASYNC_POLL_TIMEOUT_MS)
                    if (n >= XrealAirProtocol.PAYLOAD_OFFSET) {
                        val frame = XrealAirProtocol.parseMi04Frame(rxScratch, n)
                        if (frame != null) {
                            if (!frame.crcValid) {
                                counters.crcErr.incrementAndGet()
                            } else if (frame.isAsyncEvent) {
                                handleAsyncEvent(frame)
                            }
                        }
                    }
                }
                delay(ASYNC_POLL_INTERVAL_MS)
            }
        }
    }

    private fun sendAndReceiveLocked(
        txPacket: ByteArray,
        expectedMsgId: Int,
        timeoutMs: Long,
    ): XrealAirProtocol.Mi04Frame? {
        val conn = connection ?: return null
        val outEp = mi04Out ?: return null
        val inEp = mi04In ?: return null

        val written = conn.bulkTransfer(outEp, txPacket, txPacket.size, timeoutMs.toInt())
        if (written < 0) {
            recordFailure()
            return null
        }

        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            val remainingMs = ((deadline - System.nanoTime()) / 1_000_000L).coerceAtLeast(10L).toInt()
            val read = conn.bulkTransfer(inEp, rxScratch, rxScratch.size, remainingMs)
            if (read < 0) {
                break
            }
            if (read < XrealAirProtocol.PAYLOAD_OFFSET) continue
            val frame = XrealAirProtocol.parseMi04Frame(rxScratch, read) ?: continue
            if (!frame.crcValid) {
                counters.crcErr.incrementAndGet()
                continue
            }
            if (frame.isAsyncEvent) {
                handleAsyncEvent(frame)
                continue
            }
            if (frame.msgId == expectedMsgId) {
                counters.txOk.incrementAndGet()
                consecutiveFailures.set(0)
                return frame
            }
        }

        recordFailure()
        return null
    }

    private fun handleAsyncEvent(frame: XrealAirProtocol.Mi04Frame) {
        when (frame.msgId) {
            XrealAirProtocol.EVENT_DISPLAY_TOGGLED -> {
                val stateByte = frame.payload.firstOrNull()?.toInt()?.and(0xFF) ?: return
                _wearState.value = if (stateByte == 0x01) WearState.WORN else WearState.REMOVED
            }
            XrealAirProtocol.EVENT_DP_LINK_STATE -> {
                // DP link down (0x00) / up (0x01) observed during HPD transitions; no per-packet log.
            }
        }
    }

    private fun recordFailure() {
        counters.txErr.incrementAndGet()
        if (consecutiveFailures.incrementAndGet() >= CIRCUIT_BREAKER_THRESHOLD) {
            onCircuitBreakerTripped()
        }
    }

    private fun nextSeq(): Int = seqCounter.incrementAndGet()

    companion object {
        const val MI04_INTERFACE_INDEX: Int = 4
        const val HANDSHAKE_TIMEOUT_MS: Long = 1_000L
        const val COMMAND_TIMEOUT_MS: Long = 500L
        const val CIRCUIT_BREAKER_THRESHOLD: Int = 3
        private const val TELEMETRY_INTERVAL_MS: Long = 30_000L
        private const val ASYNC_POLL_TIMEOUT_MS: Int = 25
        private const val ASYNC_POLL_INTERVAL_MS: Long = 120L

        internal fun findMi04Interface(device: UsbDevice): UsbInterface? {
            if (device.interfaceCount > MI04_INTERFACE_INDEX) {
                val iface = device.getInterface(MI04_INTERFACE_INDEX)
                if (iface.interfaceClass == UsbConstants.USB_CLASS_HID) {
                    return iface
                }
            }
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.id == MI04_INTERFACE_INDEX && iface.interfaceClass == UsbConstants.USB_CLASS_HID) {
                    return iface
                }
            }
            return null
        }

        internal fun findEndpoints(iface: UsbInterface): Pair<UsbEndpoint, UsbEndpoint>? {
            var inEp: UsbEndpoint? = null
            var outEp: UsbEndpoint? = null
            for (i in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(i)
                if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep
                else if (ep.direction == UsbConstants.USB_DIR_OUT) outEp = ep
            }
            return if (inEp != null && outEp != null) inEp to outEp else null
        }
    }
}
