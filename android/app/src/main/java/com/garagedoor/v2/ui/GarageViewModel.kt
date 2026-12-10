package com.garagedoor.v2.ui

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.garagedoor.v2.GarageApp
import com.garagedoor.v2.data.CloudSyncState
import com.garagedoor.v2.data.ControlRoute
import com.garagedoor.v2.data.DeviceAction
import com.garagedoor.v2.data.GarageDevice
import com.garagedoor.v2.data.ToggleOutcome
import com.garagedoor.v2.local.LocalCallResult
import com.garagedoor.v2.local.SavedWifiNetworkDto
import com.garagedoor.v2.local.ScannedWifiNetworkDto
import com.google.firebase.auth.FirebaseUser
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class GarageUiState(
    val user: FirebaseUser? = null,
    val offlineLanMode: Boolean = false,
    val cloudState: CloudSyncState = CloudSyncState.Idle,
    val devices: List<GarageDevice> = emptyList(),
    val cooldownUntilByDevice: Map<String, Long> = emptyMap(),
    val isSigningIn: Boolean = false,
    val authError: String? = null,
    val statusMessage: String? = null,
    val selectedConfigDeviceId: String? = null,
    val savedWifiNetworks: List<SavedWifiNetworkDto> = emptyList(),
    val scannedWifiNetworks: List<ScannedWifiNetworkDto> = emptyList(),
    val isConfigBusy: Boolean = false
)

@OptIn(ExperimentalCoroutinesApi::class)
class GarageViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as GarageApp
    private val authRepo = app.authRepository
    private val repo = app.garageRepository
    private val firebaseSource = app.firebaseDataSource

    private val _uiState = MutableStateFlow(GarageUiState(user = authRepo.currentUser))
    val uiState: StateFlow<GarageUiState> = _uiState.asStateFlow()

    private val retryTrigger = MutableStateFlow(0)

    init {
        app.nsdDiscovery.start()

        viewModelScope.launch {
            authRepo.observeAuthState().collect { user ->
                _uiState.update {
                    it.copy(
                        user = user,
                        authError = null,
                        offlineLanMode = if (user != null) false else it.offlineLanMode
                    )
                }
            }
        }

        viewModelScope.launch {
            val cloudFlow = authRepo.observeAuthState().flatMapLatest { user ->
                if (user == null) {
                    flowOf(CloudSyncState.Idle)
                } else {
                    retryTrigger.flatMapLatest { firebaseSource.observeDevices() }
                }
            }
            repo.observeMergedDevices(cloudFlow).collect { (cloudState, devices) ->
                _uiState.update { it.copy(cloudState = cloudState, devices = devices) }
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        app.nsdDiscovery.stop()
    }

    fun signInWithEmail(email: String, password: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(isSigningIn = true, authError = null) }
            val result = authRepo.signInWithEmail(email, password)
            _uiState.update { state ->
                state.copy(
                    isSigningIn = false,
                    authError = result.exceptionOrNull()?.localizedMessage
                )
            }
        }
    }

    fun signInWithGoogle(activityContext: Context, webClientId: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(isSigningIn = true, authError = null) }
            val result = authRepo.signInWithGoogle(activityContext, webClientId)
            _uiState.update { state ->
                state.copy(
                    isSigningIn = false,
                    authError = result.exceptionOrNull()?.localizedMessage
                )
            }
        }
    }

    fun enterOfflineLanMode() {
        _uiState.update { it.copy(offlineLanMode = true, authError = null) }
    }

    fun exitOfflineLanMode() {
        _uiState.update { it.copy(offlineLanMode = false, selectedConfigDeviceId = null) }
    }

    fun signOut() {
        authRepo.signOut()
        _uiState.update { it.copy(selectedConfigDeviceId = null, statusMessage = "Signed out") }
    }

    fun retryAllowlistCheck() {
        retryTrigger.update { it + 1 }
    }

    fun clearStatusMessage() {
        _uiState.update { it.copy(statusMessage = null) }
    }

    fun toggleDevice(device: GarageDevice) {
        val now = System.currentTimeMillis()
        val cooldownUntil = _uiState.value.cooldownUntilByDevice[device.id] ?: 0L
        if (cooldownUntil > now) return

        val nextCooldown = now + 3500L
        _uiState.update {
            it.copy(cooldownUntilByDevice = it.cooldownUntilByDevice + (device.id to nextCooldown))
        }

        viewModelScope.launch {
            val allowCloud = !_uiState.value.offlineLanMode && _uiState.value.user != null
            when (val outcome = repo.toggleDoor(device, allowCloudFallback = allowCloud)) {
                is ToggleOutcome.Success -> {
                    val via = if (outcome.route == ControlRoute.LAN_DIRECT) "LAN Direct" else "Firebase Cloud"
                    _uiState.update { it.copy(statusMessage = "${device.name}: toggled via $via") }
                }
                is ToggleOutcome.Cooldown -> {
                    _uiState.update {
                        it.copy(statusMessage = "${device.name}: cooling down (${outcome.remainingMs} ms)")
                    }
                }
                is ToggleOutcome.Error -> {
                    _uiState.update { it.copy(statusMessage = "${device.name}: ${outcome.message}") }
                }
            }
            delay(3600L)
            _uiState.update {
                it.copy(cooldownUntilByDevice = it.cooldownUntilByDevice - device.id)
            }
        }
    }

    fun requestCloudAction(device: GarageDevice, action: DeviceAction) {
        viewModelScope.launch {
            if (action == DeviceAction.OTA_UPDATE && device.canUseLan) {
                val lanRes = repo.triggerLocalOta(device.lanEndpoint!!, device.localSecret!!)
                if (lanRes is LocalCallResult.Success) {
                    _uiState.update { it.copy(statusMessage = "${device.name}: OTA scheduled via LAN") }
                    return@launch
                }
            }
            val result = repo.sendCloudAction(device.id, action)
            _uiState.update {
                it.copy(
                    statusMessage = result.fold(
                        onSuccess = { "${device.name}: ${action.wireValue} sent" },
                        onFailure = { "${device.name}: ${it.message}" }
                    )
                )
            }
        }
    }

    fun openDeviceConfig(deviceId: String) {
        _uiState.update {
            it.copy(
                selectedConfigDeviceId = deviceId,
                savedWifiNetworks = emptyList(),
                scannedWifiNetworks = emptyList()
            )
        }
        refreshDeviceConfig(deviceId)
    }

    fun closeDeviceConfig() {
        _uiState.update { it.copy(selectedConfigDeviceId = null) }
    }

    fun saveManualSecret(deviceId: String, secret: String) {
        repo.saveManualSecret(deviceId, secret)
        _uiState.update { it.copy(statusMessage = "Saved local secret") }
        refreshDeviceConfig(deviceId)
    }

    fun refreshDeviceConfig(deviceId: String) {
        val device = _uiState.value.devices.firstOrNull { it.id == deviceId } ?: return
        val endpoint = device.lanEndpoint ?: return
        val secret = device.localSecret ?: return

        viewModelScope.launch {
            _uiState.update { it.copy(isConfigBusy = true) }
            repo.refreshLanStatus(device)
            when (val nets = repo.localApi().getWifiNetworks(endpoint, secret)) {
                is LocalCallResult.Success -> _uiState.update { it.copy(savedWifiNetworks = nets.value) }
                is LocalCallResult.Unauthorized -> _uiState.update { it.copy(statusMessage = nets.message) }
                is LocalCallResult.Error -> _uiState.update { it.copy(statusMessage = nets.message) }
                is LocalCallResult.Cooldown -> Unit
            }
            _uiState.update { it.copy(isConfigBusy = false) }
        }
    }

    fun scanWifi(device: GarageDevice) {
        val endpoint = device.lanEndpoint ?: return
        val secret = device.localSecret ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isConfigBusy = true) }
            when (val res = repo.localApi().scanWifi(endpoint, secret)) {
                is LocalCallResult.Success -> _uiState.update { it.copy(scannedWifiNetworks = res.value) }
                is LocalCallResult.Unauthorized -> _uiState.update { it.copy(statusMessage = res.message) }
                is LocalCallResult.Error -> _uiState.update { it.copy(statusMessage = res.message) }
                is LocalCallResult.Cooldown -> Unit
            }
            _uiState.update { it.copy(isConfigBusy = false) }
        }
    }

    fun saveWifiNetwork(device: GarageDevice, ssid: String, password: String, enabled: Boolean) {
        val endpoint = device.lanEndpoint ?: return
        val secret = device.localSecret ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isConfigBusy = true) }
            when (val res = repo.localApi().saveWifiNetwork(endpoint, secret, ssid, password, enabled)) {
                is LocalCallResult.Success -> {
                    _uiState.update { it.copy(statusMessage = "Saved WiFi network '$ssid'") }
                    refreshDeviceConfig(device.id)
                }
                is LocalCallResult.Unauthorized -> _uiState.update { it.copy(statusMessage = res.message) }
                is LocalCallResult.Error -> _uiState.update { it.copy(statusMessage = res.message) }
                is LocalCallResult.Cooldown -> Unit
            }
            _uiState.update { it.copy(isConfigBusy = false) }
        }
    }

    fun deleteWifiNetwork(device: GarageDevice, ssid: String) {
        val endpoint = device.lanEndpoint ?: return
        val secret = device.localSecret ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isConfigBusy = true) }
            when (val res = repo.localApi().deleteWifiNetwork(endpoint, secret, ssid)) {
                is LocalCallResult.Success -> {
                    _uiState.update { it.copy(statusMessage = "Removed WiFi network '$ssid'") }
                    refreshDeviceConfig(device.id)
                }
                is LocalCallResult.Unauthorized -> _uiState.update { it.copy(statusMessage = res.message) }
                is LocalCallResult.Error -> _uiState.update { it.copy(statusMessage = res.message) }
                is LocalCallResult.Cooldown -> Unit
            }
            _uiState.update { it.copy(isConfigBusy = false) }
        }
    }

    fun updateDeviceSettings(device: GarageDevice, name: String, sensorInverted: Boolean) {
        val endpoint = device.lanEndpoint ?: return
        val secret = device.localSecret ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isConfigBusy = true) }
            when (val res = repo.localApi().updateDevice(endpoint, secret, name.trim(), sensorInverted)) {
                is LocalCallResult.Success -> {
                    _uiState.update { it.copy(statusMessage = "Updated device settings") }
                    refreshDeviceConfig(device.id)
                }
                is LocalCallResult.Unauthorized -> _uiState.update { it.copy(statusMessage = res.message) }
                is LocalCallResult.Error -> _uiState.update { it.copy(statusMessage = res.message) }
                is LocalCallResult.Cooldown -> Unit
            }
            _uiState.update { it.copy(isConfigBusy = false) }
        }
    }
}
