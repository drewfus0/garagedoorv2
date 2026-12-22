package com.garagedoor.v2.enroll

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.PatternMatcher
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Joins a controller's `GarageDoor-<id>` setup network for this app only. The setup network has no
 * internet, so all requests to the device must go through the returned [Network]'s socket factory.
 *
 * Android 10+: the system shows its own "connect to device" dialog listing matching networks, and the
 * phone returns to its normal WiFi when [release] is called. Android 8/9: the user joins the network
 * in WiFi settings first, and this returns the current WiFi network.
 */
class SetupNetworkConnector(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private var callback: ConnectivityManager.NetworkCallback? = null

    val usesSystemDialog: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    suspend fun connect(
        setupPassword: String,
        exactSsid: String? = null,
        timeoutMs: Int = 90_000
    ): Network {
        release()
        if (!usesSystemDialog) {
            @Suppress("DEPRECATION")
            return connectivity.allNetworks.firstOrNull { network ->
                connectivity.getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            } ?: throw IOException(
                "Not on WiFi. Join the ${exactSsid ?: "GarageDoor-<id>"} network in WiFi settings, then try again."
            )
        }
        require(setupPassword.length in 8..63) { "The setup password must be 8 to 63 characters" }
        val specifierBuilder = WifiNetworkSpecifier.Builder()
            .setWpa2Passphrase(setupPassword)
        if (!exactSsid.isNullOrBlank()) {
            specifierBuilder.setSsid(exactSsid)
        } else {
            specifierBuilder.setSsidPattern(
                PatternMatcher(EnrollmentCredentials.SETUP_SSID_PREFIX, PatternMatcher.PATTERN_PREFIX)
            )
        }
        val specifier = specifierBuilder.build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()

        return suspendCancellableCoroutine { cont ->
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (cont.isActive) cont.resume(network)
                }

                override fun onUnavailable() {
                    if (cont.isActive) {
                        cont.resumeWithException(
                            IOException("Could not join the setup network (cancelled, out of range, or wrong password)")
                        )
                    }
                }
            }
            callback = cb
            connectivity.requestNetwork(request, cb, timeoutMs)
            cont.invokeOnCancellation { release() }
        }
    }

    /** Drops the setup network; the phone falls back to its normal WiFi or mobile data. */
    fun release() {
        val cb = callback ?: return
        callback = null
        runCatching { connectivity.unregisterNetworkCallback(cb) }
    }
}
