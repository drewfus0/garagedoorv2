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
import java.util.concurrent.Executors

data class DiscoveredLanDevice(
    val deviceId: String,
    val serviceName: String,
    val endpoint: LanEndpoint,
    val firmwareVersion: String?
)

/**
 * Discovers ESP8266 controllers advertising `_garagedoor._tcp.` on the home LAN via Android NsdManager.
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
        if (listener != null) {
            runCatching { nsdManager.stopServiceDiscovery(listener) }
        }
        runCatching { multicastLock?.release() }
        multicastLock = null
    }

    private fun resolveService(serviceInfo: NsdServiceInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                nsdManager.registerServiceInfoCallback(
                    serviceInfo,
                    resolveExecutor,
                    object : NsdManager.ServiceInfoCallback {
                        override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) = Unit

                        override fun onServiceUpdated(info: NsdServiceInfo) {
                            val host = info.hostAddresses.firstOrNull()?.hostAddress ?: return
                            upsertResolved(info, host, info.port)
                            runCatching { nsdManager.unregisterServiceInfoCallback(this) }
                        }

                        override fun onServiceLost() = Unit
                        override fun onServiceInfoCallbackUnregistered() = Unit
                    }
                )
            } catch (e: Exception) {
                Log.w(TAG, "registerServiceInfoCallback failed: ${e.message}")
            }
        } else {
            @Suppress("DEPRECATION")
            try {
                nsdManager.resolveService(
                    serviceInfo,
                    object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                            Log.w(TAG, "Resolve failed (${info.serviceName}): $errorCode")
                        }

                        override fun onServiceResolved(info: NsdServiceInfo) {
                            val host = info.host?.hostAddress ?: return
                            upsertResolved(info, host, info.port)
                        }
                    }
                )
            } catch (e: Exception) {
                Log.w(TAG, "resolveService failed: ${e.message}")
            }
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
