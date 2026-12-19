package com.garagedoor.v2.enroll

import android.app.Application
import android.net.Network
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import android.util.Log
import com.garagedoor.v2.GarageApp
import com.garagedoor.v2.local.CloudConfigRequestDto
import com.garagedoor.v2.local.LanEndpoint
import com.garagedoor.v2.local.LocalApiClient
import com.garagedoor.v2.local.LocalCallResult
import com.garagedoor.v2.local.ScannedWifiNetworkDto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

enum class AddDeviceStep {
    /** Enter the setup WiFi password from the board's sticker (scripts/flash-device.sh). */
    CONNECT,
    /** On the setup network: pick the home WiFi the device should join. */
    WIFI,
    /** Back on the home WiFi, waiting for the device to show up on the LAN. */
    FIND_ON_LAN,
    /** Name the device and create its Firebase login. */
    ENROLL,
    DONE
}

data class AddDeviceUiState(
    val step: AddDeviceStep = AddDeviceStep.CONNECT,
    val busy: Boolean = false,
    val progress: String? = null,
    val error: String? = null,
    val deviceId: String? = null,
    val firmwareVersion: String? = null,
    val scannedNetworks: List<ScannedWifiNetworkDto> = emptyList(),
    val homeSsid: String? = null,
    val lanHost: String? = null,
    val usesSystemDialog: Boolean = true,
    /** Set once a Firebase account exists, so leaving early can warn about the orphaned account. */
    val accountCreated: Boolean = false
)

/**
 * Admin-only "Add device" flow:
 * setup network -> read setup secret -> device joins home WiFi -> find it on the LAN ->
 * create its Firebase account -> map account to device ID -> send the login to the device -> wait for cloud.
 * The setup secret stops working the moment the device has its login, so the wait goes through
 * Firebase; LAN access afterwards uses the per-user key the app requests like for any device.
 *
 * Every step is safe to retry: nothing here toggles the relay, and work already done (account, mapping)
 * is remembered and skipped on retry.
 */
class AddDeviceViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as GarageApp
    private val connector = SetupNetworkConnector(application)
    private val accounts = DeviceAccountCreator(application)
    private val lanClient = LocalApiClient()

    private val _state = MutableStateFlow(AddDeviceUiState(usesSystemDialog = connector.usesSystemDialog))
    val state: StateFlow<AddDeviceUiState> = _state.asStateFlow()

    private var setupClient: LocalApiClient? = null
    private var localSecret: String? = null
    private var credentials: DeviceAccountCredentials? = null
    private var accountUid: String? = null
    private var mapped = false
    /** `state/updatedAtSec` before the login was sent (null: never published); newer means connected. */
    private var cloudBaseline: Long? = null
    private var cloudBaselineRead = false
    private var job: Job? = null

    private companion object {
        const val TAG = "AddDevice"
        val SETUP_ENDPOINT = LanEndpoint("192.168.4.1")
        const val LAN_SEARCH_TIMEOUT_MS = 120_000L
        const val CLOUD_WAIT_TIMEOUT_MS = 90_000L
    }

    fun clearError() = _state.update { it.copy(error = null) }

    private fun launchStep(block: suspend () -> Unit) {
        if (job?.isActive == true) return
        job = viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(error = e.message ?: e.javaClass.simpleName) }
            } finally {
                _state.update { it.copy(busy = false, progress = null) }
            }
        }
    }

    private fun progress(text: String) = _state.update { it.copy(progress = text) }

    private fun <T> LocalCallResult<T>.orThrow(what: String): T = when (this) {
        is LocalCallResult.Success -> value
        is LocalCallResult.Unauthorized -> throw IllegalStateException("$what: the device rejected the setup secret")
        is LocalCallResult.Cooldown -> throw IllegalStateException("$what: device busy, try again")
        is LocalCallResult.Error -> throw IllegalStateException("$what: $message")
    }

    /** Step 1: join the setup network and read the device's ID and setup secret. */
    fun connectToSetupNetwork(setupPassword: String) = launchStep {
        progress(if (connector.usesSystemDialog) "Pick the GarageDoor network in the system dialog..." else "Checking WiFi...")
        val network = connector.connect(setupPassword.trim())
        val client = LocalApiClient(httpClient = boundClient(network))
        setupClient = client

        progress("Reading device details...")
        val info = client.getInfo(SETUP_ENDPOINT).orThrow("Device not reachable on the setup network")
        if (!EnrollmentCredentials.isValidDeviceId(info.deviceId)) {
            throw IllegalStateException("Unexpected device ID '${info.deviceId}'")
        }
        if (info.enrolled == true) {
            throw IllegalStateException(
                "Device ${info.deviceId} is already enrolled. To re-enroll it, hold its reset touch pad " +
                    "for 3 seconds (the LED turns solid), let go, and set it up again."
            )
        }
        val setup = client.getSetupSecret(SETUP_ENDPOINT).orThrow(
            "The device would not share its secret (firmware 2.1.0-alpha.3 or newer, in setup mode, is needed)"
        )
        if (setup.deviceId != info.deviceId || !EnrollmentCredentials.isValidLocalSecret(setup.localSecret)) {
            throw IllegalStateException("The device sent an invalid setup secret")
        }
        localSecret = setup.localSecret
        _state.update { it.copy(deviceId = info.deviceId, firmwareVersion = info.firmwareVersion) }

        progress("Scanning for WiFi networks...")
        val scanned = when (val r = client.scanWifi(SETUP_ENDPOINT, setup.localSecret)) {
            is LocalCallResult.Success -> r.value.filter { it.ssid.isNotBlank() }.distinctBy { it.ssid }
                .sortedByDescending { it.rssi }
            else -> emptyList()  // the SSID can still be typed in
        }
        _state.update { it.copy(step = AddDeviceStep.WIFI, scannedNetworks = scanned) }
    }

    /** Step 2: hand the home WiFi to the device, leave the setup network, and look for it on the LAN. */
    fun saveHomeWifi(ssid: String, password: String) = launchStep {
        val client = setupClient ?: throw IllegalStateException("Not connected to the setup network")
        val secret = localSecret ?: throw IllegalStateException("Missing LAN secret")
        val cleanSsid = ssid.trim()
        require(cleanSsid.length in 1..32) { "WiFi name must be 1 to 32 characters" }
        progress("Sending WiFi details to the device...")
        client.saveWifiNetwork(SETUP_ENDPOINT, secret, cleanSsid, password, enabled = true)
            .orThrow("Saving WiFi on the device failed")
        connector.release()
        setupClient = null
        _state.update { it.copy(step = AddDeviceStep.FIND_ON_LAN, homeSsid = cleanSsid) }
        findOnLan()
    }

    /** Step 3 (automatic, or retried): wait for the device to advertise itself on the home LAN. */
    fun retryFindOnLan() = launchStep { findOnLan() }

    /** Step 3 fallback: the user types the IP shown in their router's client list. */
    fun useManualHost(host: String) = launchStep {
        val clean = host.trim()
        require(clean.isNotEmpty()) { "Enter the device's IP address" }
        verifyOnLan(LanEndpoint(clean))
    }

    private suspend fun findOnLan() {
        val deviceId = _state.value.deviceId ?: throw IllegalStateException("Missing device ID")
        progress("Waiting for the device to join ${_state.value.homeSsid ?: "your WiFi"}...")
        // The phone just switched networks; restart mDNS discovery on the home WiFi.
        delay(3_000)
        app.nsdDiscovery.restart()
        val found = withTimeoutOrNull(LAN_SEARCH_TIMEOUT_MS) {
            app.nsdDiscovery.discovered.first { devices -> devices.containsKey(deviceId) }[deviceId]
        } ?: throw IllegalStateException(
            "Device $deviceId did not appear on your WiFi within 2 minutes. Check the WiFi password, " +
                "or enter its IP address from your router below."
        )
        verifyOnLan(found.endpoint)
    }

    private suspend fun verifyOnLan(endpoint: LanEndpoint) {
        val deviceId = _state.value.deviceId ?: throw IllegalStateException("Missing device ID")
        val secret = localSecret ?: throw IllegalStateException("Missing LAN secret")
        progress("Checking the device at ${endpoint.host}...")
        val info = lanClient.getInfo(endpoint).orThrow("Device not reachable at ${endpoint.host}")
        if (info.deviceId != deviceId) {
            throw IllegalStateException("${endpoint.host} is device ${info.deviceId}, not $deviceId")
        }
        lanClient.getStatus(endpoint, secret).orThrow("Signed request failed")
        _state.update { it.copy(step = AddDeviceStep.ENROLL, lanHost = endpoint.host) }
    }

    /** Step 4: create the Firebase login, map it, and hand it to the device. */
    fun enroll(name: String) = launchStep {
        val deviceId = _state.value.deviceId ?: throw IllegalStateException("Missing device ID")
        val host = _state.value.lanHost ?: throw IllegalStateException("Device not found on the LAN yet")
        val secret = localSecret ?: throw IllegalStateException("Missing LAN secret")
        val cleanName = name.trim().ifEmpty { "Garage Door" }.take(64)
        val endpoint = LanEndpoint(host)

        val creds = credentials ?: EnrollmentCredentials.generate(deviceId, accounts.projectId)
            .also { credentials = it }
        val uid = accountUid ?: run {
            progress("Creating the device's Firebase account...")
            accounts.createAccount(creds).also {
                accountUid = it
                _state.update { s -> s.copy(accountCreated = true) }
            }
        }
        if (!mapped) {
            progress("Authorizing the account for device $deviceId...")
            val replaced = accounts.mapAccountToDevice(uid, deviceId, cleanName)
            if (replaced != null) {
                Log.i(TAG, "Device $deviceId re-enrolled; removed the mapping of its previous account")
            }
            mapped = true
        }

        if (!cloudBaselineRead) {
            cloudBaseline = accounts.stateUpdatedAtSec(deviceId)
            cloudBaselineRead = true
        }

        progress("Sending the login to the device...")
        val sent = lanClient.configureCloud(
            endpoint,
            secret,
            CloudConfigRequestDto(
                name = cleanName,
                firebaseApiKey = accounts.apiKey,
                firebaseDbUrl = accounts.databaseUrl,
                firebaseEmail = creds.email,
                firebasePassword = creds.password
            )
        )
        if (sent is LocalCallResult.Unauthorized) {
            // A retry after a lost response: the device already took the login, so it is enrolled
            // and refuses the setup secret. Anything else is a real failure.
            val enrolled = (lanClient.getInfo(endpoint) as? LocalCallResult.Success)?.value?.enrolled == true
            if (!enrolled) sent.orThrow("Sending the login to the device failed")
        } else {
            sent.orThrow("Sending the login to the device failed")
        }

        progress("Waiting for the device to connect to Firebase...")
        val connected = withTimeoutOrNull(CLOUD_WAIT_TIMEOUT_MS) {
            while (true) {
                val updated = runCatching { accounts.stateUpdatedAtSec(deviceId) }.getOrNull()
                val baseline = cloudBaseline
                if (updated != null && (baseline == null || updated > baseline)) break
                delay(3_000)
            }
            true
        } ?: false
        if (!connected) {
            throw IllegalStateException(
                "The device has its login but has not connected to Firebase yet. Check its internet " +
                    "access, then tap Enroll again (nothing is created twice)."
            )
        }
        credentials = null  // the device stores its own login now
        localSecret = null  // dead now: the enrolled device replaced its setup secret
        _state.update { it.copy(step = AddDeviceStep.DONE, error = null) }
    }

    private fun boundClient(network: Network): OkHttpClient = LocalApiClient.defaultOkHttpClient()
        .newBuilder()
        .socketFactory(network.socketFactory)
        .connectTimeout(4_000, TimeUnit.MILLISECONDS)
        .readTimeout(15_000, TimeUnit.MILLISECONDS)  // the WiFi scan blocks for a few seconds
        .build()

    fun cancel() {
        job?.cancel()
        connector.release()
        setupClient = null
    }

    override fun onCleared() {
        cancel()
        super.onCleared()
    }
}
