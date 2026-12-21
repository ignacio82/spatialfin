package dev.spatialfin.localsync.transport

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import dev.jdtech.jellyfin.network.SafeUrlPolicy
import dev.spatialfin.localsync.protocol.LocalSyncProtocol
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import timber.log.Timber

@Serializable
data class DiscoveredLocalSyncHost(
    val serviceName: String,
    val sessionId: String,
    val hostName: String,
    val ip: String,
    val httpPort: Int,
)

/**
 * Android platform `NsdManager` LAN advertiser and browser (`_spatialfin-watch._tcp.`),
 * avoiding extra third-party mDNS libraries (`jmdns` excluded from `:localsync`).
 */
class LocalLanDiscovery(
    context: Context,
) {
    private val nsdManager: NsdManager? =
        context.applicationContext.getSystemService(NsdManager::class.java)
    private val callbackExecutor = Executors.newSingleThreadExecutor()

    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private val activeInfoCallbacks = ConcurrentHashMap<String, Any>()
    private val hostsByServiceName = ConcurrentHashMap<String, DiscoveredLocalSyncHost>()

    private val _discoveredHosts = MutableStateFlow<List<DiscoveredLocalSyncHost>>(emptyList())
    val discoveredHosts: StateFlow<List<DiscoveredLocalSyncHost>> = _discoveredHosts.asStateFlow()

    fun startAdvertising(
        sessionId: String,
        hostName: String,
        httpPort: Int,
    ) {
        val manager = nsdManager ?: return
        stopAdvertising()
        val info = NsdServiceInfo().apply {
            serviceName = "SpatialFin-${sessionId.take(6)}"
            serviceType = LocalSyncProtocol.NSD_SERVICE_TYPE
            port = httpPort
            setAttribute("v", LocalSyncProtocol.PROTOCOL_VERSION.toString())
            setAttribute("sid", sessionId)
            setAttribute("name", hostName.take(40))
            setAttribute("pairMode", "sas")
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                Timber.i("LocalSyncPlay: NSD registered %s on port %d", serviceInfo.serviceName, httpPort)
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Timber.w("LocalSyncPlay: NSD registration failed (%d)", errorCode)
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                Timber.i("LocalSyncPlay: NSD unregistered %s", serviceInfo.serviceName)
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Timber.d("LocalSyncPlay: NSD unregistration failed (%d)", errorCode)
            }
        }
        registrationListener = listener
        runCatching { manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { Timber.w(it, "LocalSyncPlay: failed to start NSD advertising") }
    }

    fun stopAdvertising() {
        val manager = nsdManager ?: return
        val listener = registrationListener ?: return
        registrationListener = null
        runCatching { manager.unregisterService(listener) }
    }

    fun startDiscovery() {
        val manager = nsdManager ?: return
        stopDiscovery()
        hostsByServiceName.clear()
        _discoveredHosts.value = emptyList()

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                Timber.i("LocalSyncPlay: NSD discovery started for %s", regType)
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                resolveServiceCompat(manager, serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                hostsByServiceName.remove(serviceInfo.serviceName)
                publishHosts()
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Timber.i("LocalSyncPlay: NSD discovery stopped")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Timber.w("LocalSyncPlay: NSD start discovery failed (%d)", errorCode)
                stopDiscovery()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Timber.d("LocalSyncPlay: NSD stop discovery failed (%d)", errorCode)
            }
        }
        discoveryListener = listener
        runCatching {
            manager.discoverServices(LocalSyncProtocol.NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure { Timber.w(it, "LocalSyncPlay: failed to start NSD discovery") }
    }

    fun stopDiscovery() {
        val manager = nsdManager ?: return
        val listener = discoveryListener
        discoveryListener = null
        if (listener != null) {
            runCatching { manager.stopServiceDiscovery(listener) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            for ((_, cb) in activeInfoCallbacks) {
                if (cb is NsdManager.ServiceInfoCallback) {
                    runCatching { manager.unregisterServiceInfoCallback(cb) }
                }
            }
        }
        activeInfoCallbacks.clear()
    }

    private fun resolveServiceCompat(manager: NsdManager, serviceInfo: NsdServiceInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val cb = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                    activeInfoCallbacks.remove(serviceInfo.serviceName)
                }

                override fun onServiceUpdated(updated: NsdServiceInfo) {
                    val hostAddr = updated.hostAddresses
                        .firstOrNull { it is Inet4Address && SafeUrlPolicy.isStrictPrivateLanOrUlaAddress(it) }
                        ?: updated.hostAddresses.firstOrNull { SafeUrlPolicy.isStrictPrivateLanOrUlaAddress(it) }
                    val ip = hostAddr?.hostAddress ?: return
                    recordResolvedService(updated, ip)
                }

                override fun onServiceLost() {
                    hostsByServiceName.remove(serviceInfo.serviceName)
                    publishHosts()
                }

                override fun onServiceInfoCallbackUnregistered() {
                    activeInfoCallbacks.remove(serviceInfo.serviceName)
                }
            }
            activeInfoCallbacks[serviceInfo.serviceName] = cb
            runCatching { manager.registerServiceInfoCallback(serviceInfo, callbackExecutor, cb) }
        } else {
            @Suppress("DEPRECATION")
            manager.resolveService(
                serviceInfo,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                        Timber.d("LocalSyncPlay: NSD resolve failed (%d) for %s", errorCode, info.serviceName)
                    }

                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        @Suppress("DEPRECATION")
                        val hostAddr = resolved.host ?: return
                        if (!SafeUrlPolicy.isStrictPrivateLanOrUlaAddress(hostAddr)) return
                        val ip = hostAddr.hostAddress ?: return
                        recordResolvedService(resolved, ip)
                    }
                },
            )
        }
    }

    private fun recordResolvedService(info: NsdServiceInfo, ip: String) {
        val attrs = info.attributes
        val sid = attrs["sid"]?.toString(Charsets.UTF_8) ?: info.serviceName
        val name = attrs["name"]?.toString(Charsets.UTF_8) ?: info.serviceName
        val port = info.port
        if (port !in 1..65535) return
        hostsByServiceName[info.serviceName] = DiscoveredLocalSyncHost(
            serviceName = info.serviceName,
            sessionId = sid,
            hostName = name,
            ip = ip,
            httpPort = port,
        )
        publishHosts()
    }

    private fun publishHosts() {
        _discoveredHosts.value = hostsByServiceName.values.sortedBy { it.hostName.lowercase() }
    }
}
