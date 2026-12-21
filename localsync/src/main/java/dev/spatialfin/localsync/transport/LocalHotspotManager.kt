package dev.spatialfin.localsync.transport

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import dev.jdtech.jellyfin.network.SafeUrlPolicy
import dev.spatialfin.localsync.protocol.HotspotSecurityType
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import timber.log.Timber
import kotlin.coroutines.resume

data class HotspotPreFlightResult(
    val ok: Boolean,
    val blockingError: String? = null,
    val warnings: List<String> = emptyList(),
    val missingPermissions: List<String> = emptyList(),
)

data class ActiveHotspotInfo(
    val ssid: String,
    val passphrase: String,
    val securityType: HotspotSecurityType,
    val bssid: String?,
    val hostAddress: InetAddress,
    val reservation: WifiManager.LocalOnlyHotspotReservation,
)

/**
 * Manages Android `LocalOnlyHotspot` creation (API 31+, strictly reading `softApConfiguration`,
 * never deprecated `wifiConfiguration`), pre-flight checks, API 31–32 vs. 33+ permission gating,
 * and `NetworkInterface` RFC 1918 IPv4 diffing.
 */
class LocalHotspotManager(
    private val context: Context,
) {
    private val wifiManager: WifiManager? =
        context.applicationContext.getSystemService(WifiManager::class.java)
    private val connectivityManager: ConnectivityManager? =
        context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val locationManager: LocationManager? =
        context.applicationContext.getSystemService(LocationManager::class.java)

    @Volatile
    private var activeReservation: WifiManager.LocalOnlyHotspotReservation? = null

    fun requiredHostPermissions(): List<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            listOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    fun checkPreFlight(): HotspotPreFlightResult {
        val wm = wifiManager ?: return HotspotPreFlightResult(
            ok = false,
            blockingError = "Wi-Fi hardware is unavailable on this device",
        )
        val missing = requiredHostPermissions().filter { perm ->
            ContextCompat.checkSelfPermission(context, perm) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            return HotspotPreFlightResult(
                ok = false,
                blockingError = "Wi-Fi nearby-device permission is required to host offline",
                missingPermissions = missing,
            )
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            val locationOn = locationManager?.isLocationEnabled == true
            if (!locationOn) {
                return HotspotPreFlightResult(
                    ok = false,
                    blockingError = "Turn on Location Services to create an offline hotspot on Android 12",
                )
            }
        }
        if (!wm.isWifiEnabled) {
            return HotspotPreFlightResult(
                ok = false,
                blockingError = "Enable Wi-Fi (Airplane Mode can stay on) before hosting offline",
            )
        }
        val warnings = mutableListOf<String>()
        if (isVpnActive()) {
            warnings += "An active VPN may interfere with local hotspot or LAN connections"
        }
        return HotspotPreFlightResult(ok = true, warnings = warnings)
    }

    fun isVpnActive(): Boolean {
        val cm = connectivityManager ?: return false
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    /**
     * Resolves an active non-loopback strict RFC 1918 IPv4 LAN address for **Same Wi-Fi** hosting.
     */
    fun resolvePhysicalLanIpv4(): InetAddress? {
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList() }
            .getOrNull().orEmpty()
        val candidates = mutableListOf<Pair<String, Inet4Address>>()
        for (iface in interfaces) {
            if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
            val name = iface.name.lowercase()
            if (name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("rmnet") ||
                name.startsWith("ccmni") || name.startsWith("dummy")
            ) {
                continue
            }
            for (addr in iface.inetAddresses.toList()) {
                if (addr is Inet4Address && SafeUrlPolicy.isStrictPrivateLanOrUlaAddress(addr)) {
                    candidates += name to addr
                }
            }
        }
        return candidates
            .sortedBy { (name, _) ->
                when {
                    name.startsWith("wlan") -> 0
                    name.startsWith("eth") -> 1
                    else -> 2
                }
            }
            .firstOrNull()?.second
    }

    @SuppressLint("MissingPermission")
    suspend fun startHotspot(
        onStopped: () -> Unit,
        onFailed: (Int, String) -> Unit,
    ): Result<ActiveHotspotInfo> {
        val preFlight = checkPreFlight()
        if (!preFlight.ok) {
            return Result.failure(IllegalStateException(preFlight.blockingError ?: "Hotspot pre-flight failed"))
        }
        val wm = wifiManager ?: return Result.failure(IllegalStateException("WifiManager unavailable"))
        stopHotspot()

        val beforeIps = snapshotPrivateIpv4s()
        val reservationResult = suspendCancellableCoroutine<Result<WifiManager.LocalOnlyHotspotReservation>> { cont ->
            val handler = Handler(Looper.getMainLooper())
            try {
                wm.startLocalOnlyHotspot(
                    object : WifiManager.LocalOnlyHotspotCallback() {
                        override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                            activeReservation = reservation
                            if (cont.isActive) {
                                cont.resume(Result.success(reservation))
                            }
                        }

                        override fun onStopped() {
                            activeReservation = null
                            Timber.i("LocalSyncPlay: LocalOnlyHotspot stopped by OS")
                            onStopped()
                        }

                        override fun onFailed(reason: Int) {
                            activeReservation = null
                            val message = failureReasonToMessage(reason)
                            Timber.w("LocalSyncPlay: LocalOnlyHotspot failed (%d): %s", reason, message)
                            if (cont.isActive) {
                                cont.resume(Result.failure(IllegalStateException(message)))
                            } else {
                                onFailed(reason, message)
                            }
                        }
                    },
                    handler,
                )
            } catch (t: Throwable) {
                if (cont.isActive) cont.resume(Result.failure(t))
            }
        }

        val reservation = reservationResult.getOrElse { return Result.failure(it) }
        val config = reservation.softApConfiguration
        val ssid = extractSsid(config)
        val passphrase = config.passphrase.orEmpty()
        if (ssid.isBlank() || passphrase.isBlank()) {
            stopHotspot()
            return Result.failure(IllegalStateException("Hotspot started without SSID or passphrase"))
        }
        val secType = when (config.securityType) {
            SoftApConfiguration.SECURITY_TYPE_WPA3_SAE,
            SoftApConfiguration.SECURITY_TYPE_WPA3_SAE_TRANSITION,
            -> HotspotSecurityType.WPA3_SAE
            else -> HotspotSecurityType.WPA2
        }
        val bssid = config.bssid?.toString()

        val hostIp = awaitSoftApIpv4(beforeIps)
        if (hostIp == null) {
            stopHotspot()
            return Result.failure(IllegalStateException("Timed out waiting for offline hotspot IPv4 address"))
        }
        return Result.success(
            ActiveHotspotInfo(
                ssid = ssid,
                passphrase = passphrase,
                securityType = secType,
                bssid = bssid,
                hostAddress = hostIp,
                reservation = reservation,
            ),
        )
    }

    fun stopHotspot() {
        runCatching { activeReservation?.close() }
        activeReservation = null
    }

    private suspend fun awaitSoftApIpv4(beforeIps: Map<String, String>): InetAddress? {
        repeat(20) {
            val after = snapshotPrivateIpv4s()
            val added = after.entries.filter { (iface, ip) -> beforeIps[iface] != ip }
            val preferred = added
                .sortedBy { (iface, _) -> softApInterfacePriority(iface) }
                .firstOrNull()
            if (preferred != null) {
                return InetAddress.getByName(preferred.value)
            }
            val fallbackSoftAp = after.entries
                .filter { (iface, _) -> isSoftApInterfaceName(iface) }
                .sortedBy { (iface, _) -> softApInterfacePriority(iface) }
                .firstOrNull()
            if (fallbackSoftAp != null) {
                return InetAddress.getByName(fallbackSoftAp.value)
            }
            delay(100L)
        }
        return null
    }

    private fun snapshotPrivateIpv4s(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList() }
            .getOrNull().orEmpty()
        for (iface in interfaces) {
            if (!iface.isUp || iface.isLoopback) continue
            for (addr in iface.inetAddresses.toList()) {
                if (addr is Inet4Address && SafeUrlPolicy.isStrictPrivateLanOrUlaAddress(addr)) {
                    addr.hostAddress?.let { out[iface.name.lowercase()] = it }
                }
            }
        }
        return out
    }

    private fun isSoftApInterfaceName(name: String): Boolean =
        name.startsWith("swlan") ||
            name.startsWith("ap") ||
            name.startsWith("softap") ||
            name == "wlan1" ||
            name == "wlan2"

    private fun softApInterfacePriority(name: String): Int =
        when {
            name.startsWith("swlan") -> 0
            name.startsWith("ap") -> 1
            name.startsWith("softap") -> 2
            name.startsWith("wlan") && name != "wlan0" -> 3
            else -> 4
        }

    @Suppress("DEPRECATION")
    private fun extractSsid(config: SoftApConfiguration): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val wifiSsid = config.wifiSsid
            if (wifiSsid != null) {
                return String(wifiSsid.bytes, Charsets.UTF_8).trim('"')
            }
        }
        return config.ssid?.trim('"').orEmpty()
    }

    private fun failureReasonToMessage(reason: Int): String =
        when (reason) {
            WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE ->
                "Turn off mobile tethering or Personal Hotspot before hosting offline"
            WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL ->
                "No Wi-Fi channel available for offline hotspot"
            WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED ->
                "Offline hotspot is disabled by device policy"
            else -> "Could not start offline hotspot (error $reason)"
        }
}
