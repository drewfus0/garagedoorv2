package com.garagedoor.v2.local

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.net.Inet4Address
import java.net.InetAddress
import java.util.ArrayDeque
import java.util.concurrent.Executors

data class DiscoveredLanDevice(
    val deviceId: String,
    val serviceName: String,
    val endpoint: LanEndpoint,
    val firmwareVersion: String?
)

/**
 * Discovers garage controllers advertising `_garagedoor._tcp.` on the home LAN via Android NsdManager.
 * Replaces brute-force 254-IP subnet scanning with instant zero-scan mDNS discovery.
 */
class NsdDiscoveryManager(context: Context) {
    companion object {
        private const val TAG = "NsdDiscoveryManager"
        private const val SERVICE_TYPE = "_garagedoor._tcp."
    }

    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val resolveExecutor = Executors.newSingleThreadExecutor()

    private var multicastLock: WifiManager.MulticastLock? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var isDiscovering = false
    private var activeClients = 0
    private val activeServiceCallbacks = mutableSetOf<Any>()
    private val pendingLegacyResolves = ArrayDeque<NsdServiceInfo>()
    private var isLegacyResolving = false

    private val _discovered = MutableStateFlow<Map<String, DiscoveredLanDevice>>(emptyMap())
    val discovered: StateFlow<Map<String, DiscoveredLanDevice>> = _discovered.asStateFlow()

    @Synchronized
    fun start() {
        activeClients++
        if (isDiscovering) return
        try {
            multicastLock = wifiManager.createMulticastLock("garagedoor_mdns_lock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to acquire multicast lock: ${e.message}")
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                Log.d(TAG, "mDNS discovery started for $regType")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains("_garagedoor._tcp")) return
                resolveService(serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val lostName = serviceInfo.serviceName
                _discovered.update { current ->
                    current.filterValues { it.serviceName != lostName }
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Log.d(TAG, "mDNS discovery stopped")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "Start discovery failed: $errorCode")
                synchronized(this@NsdDiscoveryManager) {
                    stopDiscoveryInternal()
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "Stop discovery failed: $errorCode")
            }
        }

        discoveryListener = listener
        isDiscovering = true
        try {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Log.w(TAG, "discoverServices threw: ${e.message}")
            stopDiscoveryInternal()
        }
    }

    /**
     * Restarts discovery without changing the client count, e.g. after the phone moved from a
     * device's setup network back to the home WiFi. No-op when nobody is discovering.
     */
    @Synchronized
    fun restart() {
        if (activeClients <= 0) return
        stopDiscoveryInternal()
        activeClients--
        start()
    }

    @Synchronized
    fun stop() {
        if (activeClients <= 0) return
        activeClients--
        if (activeClients == 0) {
            stopDiscoveryInternal()
        }
    }

    private fun stopDiscoveryInternal() {
        val listener = discoveryListener
        discoveryListener = null
        isDiscovering = false
        pendingLegacyResolves.clear()
        isLegacyResolving = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val callbacks = activeServiceCallbacks.toList()
            activeServiceCallbacks.clear()
            for (cb in callbacks) {
                runCatching {
                    nsdManager.unregisterServiceInfoCallback(cb as NsdManager.ServiceInfoCallback)
                }
            }
        } else {
            activeServiceCallbacks.clear()
        }
        if (listener != null) {
            runCatching { nsdManager.stopServiceDiscovery(listener) }
        }
        runCatching { multicastLock?.release() }
        multicastLock = null
    }

    private fun resolveService(serviceInfo: NsdServiceInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val callback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                    Log.w(TAG, "ServiceInfoCallback registration failed (${serviceInfo.serviceName}): $errorCode")
                    synchronized(this@NsdDiscoveryManager) {
                        activeServiceCallbacks.remove(this)
                    }
                }

                override fun onServiceUpdated(info: NsdServiceInfo) {
                    val host = selectPreferredHostAddress(info.hostAddresses) ?: return
                    upsertResolved(info, host, info.port)
                    synchronized(this@NsdDiscoveryManager) {
                        activeServiceCallbacks.remove(this)
                    }
                    runCatching { nsdManager.unregisterServiceInfoCallback(this) }
                }

                override fun onServiceLost() = Unit

                override fun onServiceInfoCallbackUnregistered() {
                    synchronized(this@NsdDiscoveryManager) {
                        activeServiceCallbacks.remove(this)
                    }
                }
            }
            synchronized(this) {
                if (!isDiscovering) return
                activeServiceCallbacks.add(callback)
            }
            try {
                nsdManager.registerServiceInfoCallback(
                    serviceInfo,
                    resolveExecutor,
                    callback
                )
            } catch (e: Exception) {
                Log.w(TAG, "registerServiceInfoCallback failed: ${e.message}")
                synchronized(this) {
                    activeServiceCallbacks.remove(callback)
                }
            }
        } else {
            synchronized(this) {
                if (!isDiscovering) return
                if (pendingLegacyResolves.none { it.serviceName == serviceInfo.serviceName }) {
                    pendingLegacyResolves.addLast(serviceInfo)
                }
                drainLegacyResolveQueueLocked()
            }
        }
    }

    private fun drainLegacyResolveQueueLocked() {
        if (!isDiscovering || isLegacyResolving) return
        val next = pendingLegacyResolves.pollFirst() ?: return
        isLegacyResolving = true
        @Suppress("DEPRECATION")
        try {
            nsdManager.resolveService(
                next,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                        Log.w(TAG, "Resolve failed (${info.serviceName}): $errorCode")
                        synchronized(this@NsdDiscoveryManager) {
                            isLegacyResolving = false
                            drainLegacyResolveQueueLocked()
                        }
                    }

                    override fun onServiceResolved(info: NsdServiceInfo) {
                        val host = selectPreferredHostAddress(listOfNotNull(info.host))
                        if (host != null) {
                            upsertResolved(info, host, info.port)
                        }
                        synchronized(this@NsdDiscoveryManager) {
                            isLegacyResolving = false
                            drainLegacyResolveQueueLocked()
                        }
                    }
                }
            )
        } catch (e: Exception) {
            Log.w(TAG, "resolveService failed: ${e.message}")
            isLegacyResolving = false
            drainLegacyResolveQueueLocked()
        }
    }

    private fun upsertResolved(info: NsdServiceInfo, host: String, port: Int) {
        val attrs = info.attributes
        val idBytes = attrs["id"]
        val verBytes = attrs["ver"]
        val deviceId = idBytes?.toString(Charsets.UTF_8)?.takeIf { it.isNotBlank() }
            ?: info.serviceName.removePrefix("garage-")
        val ver = verBytes?.toString(Charsets.UTF_8)?.takeIf { it.isNotBlank() }

        val entry = DiscoveredLanDevice(
            deviceId = deviceId,
            serviceName = info.serviceName,
            endpoint = LanEndpoint(host = host, port = if (port > 0) port else 80),
            firmwareVersion = ver
        )
        _discovered.update { it + (deviceId to entry) }
        Log.d(TAG, "Resolved LAN device $deviceId at $host:${entry.endpoint.port}")
    }
}

/**
 * Selects the best host address for contacting a garage controller over HTTP:
 * prefers IPv4 (`Inet4Address`), falling back to a non-link-local IPv6 address.
 * Skips IPv6 link-local addresses (`fe80::...%iface`) which break OkHttp URLs against the controller.
 */
internal fun selectPreferredHostAddress(addresses: List<InetAddress>): String? {
    val ipv4 = addresses.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
    if (ipv4 != null) {
        return ipv4.hostAddress
    }
    val nonLinkLocal = addresses.firstOrNull { !it.isLinkLocalAddress && !it.isLoopbackAddress }
    return nonLinkLocal?.hostAddress?.substringBefore('%')
}
