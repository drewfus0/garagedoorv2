package com.garagedoor.v2.ui

import com.garagedoor.v2.data.CloudDeviceSnapshot
import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.garagedoor.v2.BuildConfig
import com.garagedoor.v2.GarageApp
import com.garagedoor.v2.data.AccessRequestRecord
import com.garagedoor.v2.data.CloudSyncState
import com.garagedoor.v2.data.ControlRoute
import com.garagedoor.v2.data.DeviceAccessLevel
import com.garagedoor.v2.data.DeviceAction
import com.garagedoor.v2.data.DeviceDirectoryEntry
import com.garagedoor.v2.data.GarageDevice
import com.garagedoor.v2.data.SecretRotation
import com.garagedoor.v2.data.SelfAccessState
import com.garagedoor.v2.data.ToggleOutcome
import com.garagedoor.v2.data.UserAccessRecord
import com.garagedoor.v2.data.UserRole
import com.garagedoor.v2.local.LocalCallResult
import com.garagedoor.v2.local.SavedWifiNetworkDto
import com.garagedoor.v2.local.ScannedWifiNetworkDto
import com.garagedoor.v2.update.FirmwareManifestChecker
import com.garagedoor.v2.update.FirmwareVersions
import com.google.firebase.auth.FirebaseUser
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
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
    val selfAccess: SelfAccessState = SelfAccessState.Loading,
    val ownPendingRequest: AccessRequestRecord? = null,
    val deviceDirectory: List<DeviceDirectoryEntry> = emptyList(),
    val cloudState: CloudSyncState = CloudSyncState.Idle,
    val devices: List<GarageDevice> = emptyList(),
    val allUsers: List<UserAccessRecord> = emptyList(),
    val accessRequests: List<AccessRequestRecord> = emptyList(),
    val showUserManagement: Boolean = false,
    val showAddDevice: Boolean = false,
    val isUserActionBusy: Boolean = false,
    val cooldownUntilByDevice: Map<String, Long> = emptyMap(),
    /** When this phone last toggled each device over the LAN (epoch ms), to label it "you" in the feed. */
    val ownLanToggleAtMs: Map<String, Long> = emptyMap(),
    val isSigningIn: Boolean = false,
    val authError: String? = null,
    val statusMessage: String? = null,
    val selectedConfigDeviceId: String? = null,
    val savedWifiNetworks: List<SavedWifiNetworkDto> = emptyList(),
    val scannedWifiNetworks: List<ScannedWifiNetworkDto> = emptyList(),
    val isConfigBusy: Boolean = false,
    /** Latest published firmware per OTA board, for the "update available" hint. */
    val latestFirmwareByBoard: Map<String, String?> = emptyMap()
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

    private val firmwareChecker = FirmwareManifestChecker(BuildConfig.OTA_BASE_URL)
    private var firmwareCheckJob: Job? = null

    init {
        app.nsdDiscovery.start()

        viewModelScope.launch {
            authRepo.observeAuthState().collect { user ->
                _uiState.update {
                    it.copy(
                        user = user,
                        authError = null,
                        offlineLanMode = if (user != null) false else it.offlineLanMode,
                        showUserManagement = if (user == null) false else it.showUserManagement,
                        showAddDevice = if (user == null) false else it.showAddDevice
                    )
                }
            }
        }

        val selfAccessFlow = authRepo.observeAuthState().flatMapLatest { user ->
            if (user == null) {
                flowOf(SelfAccessState.NotAllowlisted(null))
            } else {
                retryTrigger.flatMapLatest { firebaseSource.observeSelfAccess() }
            }
        }

        viewModelScope.launch {
            selfAccessFlow.collect { access ->
                pruneSecretsForAccess(access)
                _uiState.update { state ->
                    val canManage = (access as? SelfAccessState.Allowed)?.access?.canManageAnyUsers == true
                    state.copy(
                        selfAccess = access,
                        showUserManagement = if (canManage) state.showUserManagement else false
                    )
                }
            }
        }

        viewModelScope.launch {
            authRepo.observeAuthState().flatMapLatest { user ->
                if (user == null) flowOf(emptyList()) else firebaseSource.observeDeviceDirectory()
            }.collect { dir ->
                _uiState.update { it.copy(deviceDirectory = dir) }
            }
        }

        viewModelScope.launch {
            authRepo.observeAuthState().flatMapLatest { user ->
                if (user == null) flowOf(null) else firebaseSource.observeSelfAccessRequest()
            }.collect { req ->
                _uiState.update { it.copy(ownPendingRequest = req) }
            }
        }

        viewModelScope.launch {
            val cloudFlow = selfAccessFlow.flatMapLatest { selfState ->
                when (selfState) {
                    is SelfAccessState.Allowed -> firebaseSource.observeDevicesForAccess(selfState.access)
                    is SelfAccessState.NotAllowlisted -> flowOf(CloudSyncState.PermissionDenied)
                    is SelfAccessState.Error -> flowOf(CloudSyncState.Error(selfState.message))
                    is SelfAccessState.Loading -> flowOf(CloudSyncState.Loading)
                }
            }
            repo.observeMergedDevices(cloudFlow).collect { (cloudState, devices) ->
                _uiState.update { it.copy(cloudState = cloudState, devices = devices) }
                refreshLatestFirmware(devices)
                if (cloudState is CloudSyncState.Connected) requestMissingLanKeys(cloudState.devices)
                val isAdmin = (_uiState.value.selfAccess as? SelfAccessState.Allowed)?.access?.isAdmin == true
                if (isAdmin && cloudState is CloudSyncState.Connected) {
                    val entries = cloudState.devices.map {
                        DeviceDirectoryEntry(id = it.id, name = it.name?.ifBlank { null } ?: "Garage ${it.id}")
                    }
                    firebaseSource.syncDeviceDirectory(entries, _uiState.value.deviceDirectory)
                }
            }
        }

        viewModelScope.launch {
            selfAccessFlow.flatMapLatest { selfState ->
                val access = (selfState as? SelfAccessState.Allowed)?.access
                if (access != null && access.canManageAnyUsers) {
                    firebaseSource.observeAllUsers()
                } else {
                    flowOf(emptyList())
                }
            }.collect { users ->
                _uiState.update { it.copy(allUsers = users) }
            }
        }

        viewModelScope.launch {
            selfAccessFlow.flatMapLatest { selfState ->
                val access = (selfState as? SelfAccessState.Allowed)?.access
                if (access != null && access.canManageAnyUsers) {
                    firebaseSource.observeAccessRequests()
                } else {
                    flowOf(emptyList())
                }
            }.collect { reqs ->
                _uiState.update { it.copy(accessRequests = reqs) }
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

    private val lanKeyRequested = mutableSetOf<String>()

    /**
     * Asks each device the user can toggle for their own LAN key, once per app session. The key
     * listener may lag the first device snapshot, so it waits a few seconds and checks again first.
     */
    private fun requestMissingLanKeys(cloudDevices: List<CloudDeviceSnapshot>) {
        val isAdmin = (_uiState.value.selfAccess as? SelfAccessState.Allowed)?.access?.isAdmin == true
        for (dev in cloudDevices) {
            if (!dev.lanUserKey.isNullOrBlank()) continue
            if (!isAdmin && !dev.accessLevel.canToggle) continue
            if (!lanKeyRequested.add(dev.id)) continue
            viewModelScope.launch {
                delay(5_000)
                val current = (_uiState.value.cloudState as? CloudSyncState.Connected)?.devices
                    ?.firstOrNull { it.id == dev.id }
                if (current != null && current.lanUserKey.isNullOrBlank()) {
                    firebaseSource.requestLanKey(dev.id)
                }
            }
        }
    }

    /**
     * Drops cloud-synced LAN secrets the signed-in user may no longer read (access revoked or
     * lowered below ota_reboot). Admins can read every secret, so nothing is pruned for them.
     */
    private fun pruneSecretsForAccess(access: SelfAccessState) {
        when (access) {
            is SelfAccessState.Allowed -> if (!access.access.isAdmin) {
                repo.pruneCloudSecrets(
                    SecretRotation.secretHolderDeviceIds(access.access, emptyList()),
                    access.access.devices.filterValues { it.canView }.keys
                )
            }
            // Only when actually signed in: a signed-out emission is handled by signOut().
            is SelfAccessState.NotAllowlisted -> if (authRepo.currentUser != null) {
                repo.pruneCloudSecrets(emptySet())
            }
            is SelfAccessState.Loading, is SelfAccessState.Error -> Unit
        }
    }

    /**
     * After a user's access is reduced, sends rotate_secret to every device whose secret they could
     * read before but not after, so any copy they kept stops working. Returns a status suffix.
     */
    private suspend fun rotateSecretsAfterAccessChange(
        before: UserAccessRecord?,
        after: UserAccessRecord?
    ): String {
        if (before == null) return ""
        val state = _uiState.value
        val allIds = (state.devices.map { it.id } + state.deviceDirectory.map { it.id }).toSet()
        // Per-user LAN keys: the device re-checks every key now instead of at its next 5-minute check.
        val recheckIds = SecretRotation.devicesNeedingLanRecheck(before, after, allIds)
        val recheckFailed = recheckIds.filter { firebaseSource.sendCommand(it, DeviceAction.LAN_RECHECK).isFailure }
        val recheckNote = if (recheckFailed.isEmpty()) "" else
            " · LAN key re-check FAILED on ${recheckFailed.joinToString()} (the door re-checks within 5 minutes)"

        val ids = SecretRotation.devicesNeedingRotation(before, after, allIds)
        if (ids.isEmpty()) return recheckNote
        val failed = ids.filter { firebaseSource.sendCommand(it, DeviceAction.ROTATE_SECRET).isFailure }
        return recheckNote + if (failed.isEmpty()) {
            " · LAN secret rotation sent to ${ids.size} door${if (ids.size == 1) "" else "s"}"
        } else {
            " · LAN secret rotation FAILED on ${failed.joinToString()}; use Rotate Secret on those doors"
        }
    }

    fun signOut() {
        // Remove every stored LAN secret so a signed-out phone (or Android Auto) keeps no door access.
        repo.clearAllSecrets()
        authRepo.signOut()
        _uiState.update {
            it.copy(
                selectedConfigDeviceId = null,
                showUserManagement = false,
                statusMessage = "Signed out"
            )
        }
    }

    fun retryAllowlistCheck() {
        retryTrigger.update { it + 1 }
    }

    fun clearStatusMessage() {
        _uiState.update { it.copy(statusMessage = null) }
    }

    /** Looks up published firmware for boards of devices this user can update (cached by the checker). */
    private fun refreshLatestFirmware(devices: List<GarageDevice>) {
        if (firmwareCheckJob?.isActive == true) return
        val boards = devices.filter { it.accessLevel.canOtaReboot }
            .map { it.board ?: FirmwareVersions.DEFAULT_OTA_BOARD }
            .toSet()
        if (boards.isEmpty()) return
        firmwareCheckJob = viewModelScope.launch {
            val latest = boards.associateWith { firmwareChecker.latestVersion(it) }
            _uiState.update { it.copy(latestFirmwareByBoard = it.latestFirmwareByBoard + latest) }
        }
    }

    fun openUserManagement() {
        _uiState.update { it.copy(showUserManagement = true) }
    }

    fun closeUserManagement() {
        _uiState.update { it.copy(showUserManagement = false) }
    }

    fun openAddDevice() {
        _uiState.update { it.copy(showAddDevice = true) }
    }

    fun closeAddDevice() {
        _uiState.update { it.copy(showAddDevice = false) }
    }

    fun submitAccessRequest(
        displayName: String,
        note: String,
        requestedDeviceId: String? = null,
        requestedLevel: DeviceAccessLevel? = null
    ) {
        viewModelScope.launch {
            _uiState.update { it.copy(isUserActionBusy = true) }
            val res = firebaseSource.submitAccessRequest(
                displayName = displayName,
                note = note,
                requestedDeviceId = requestedDeviceId,
                requestedLevel = requestedLevel
            )
            _uiState.update {
                it.copy(
                    isUserActionBusy = false,
                    statusMessage = res.fold(
                        onSuccess = { "Access request submitted" },
                        onFailure = { e -> e.localizedMessage ?: "Failed to submit request" }
                    )
                )
            }
        }
    }

    fun cancelAccessRequest() {
        viewModelScope.launch {
            _uiState.update { it.copy(isUserActionBusy = true) }
            val res = firebaseSource.cancelAccessRequest()
            _uiState.update {
                it.copy(
                    isUserActionBusy = false,
                    statusMessage = res.fold(
                        onSuccess = { "Access request cancelled" },
                        onFailure = { e -> e.localizedMessage ?: "Failed to cancel request" }
                    )
                )
            }
        }
    }

    fun approveAccessRequest(
        req: AccessRequestRecord,
        role: UserRole,
        deviceGrants: Map<String, DeviceAccessLevel>
    ) {
        val existingUser = _uiState.value.allUsers.firstOrNull { it.uid == req.uid }
        viewModelScope.launch {
            _uiState.update { it.copy(isUserActionBusy = true) }
            val res = firebaseSource.approveAccessRequest(req, role, deviceGrants, existingUser)
            val rotation = if (res.isSuccess && existingUser != null) {
                rotateSecretsAfterAccessChange(
                    existingUser,
                    SecretRotation.afterGrantEdit(existingUser, role, deviceGrants, removeOnNone = false)
                )
            } else ""
            _uiState.update {
                it.copy(
                    isUserActionBusy = false,
                    statusMessage = res.fold(
                        onSuccess = { "Approved ${req.displayName.ifBlank { req.email }}$rotation" },
                        onFailure = { e -> e.localizedMessage ?: "Approval failed" }
                    )
                )
            }
        }
    }

    fun denyAccessRequest(req: AccessRequestRecord) {
        viewModelScope.launch {
            _uiState.update { it.copy(isUserActionBusy = true) }
            val res = firebaseSource.denyAccessRequest(req.uid)
            _uiState.update {
                it.copy(
                    isUserActionBusy = false,
                    statusMessage = res.fold(
                        onSuccess = { "Denied request" },
                        onFailure = { e -> e.localizedMessage ?: "Deny failed" }
                    )
                )
            }
        }
    }

    fun upsertUserByUid(
        targetUid: String,
        email: String,
        displayName: String,
        role: UserRole,
        deviceGrants: Map<String, DeviceAccessLevel>
    ) {
        val existing = _uiState.value.allUsers.firstOrNull { it.uid == targetUid.trim() }
        viewModelScope.launch {
            _uiState.update { it.copy(isUserActionBusy = true) }
            val res = firebaseSource.upsertUserByUid(
                targetUid = targetUid,
                email = email,
                displayName = displayName,
                role = role,
                deviceGrants = deviceGrants,
                existingUser = existing
            )
            val rotation = if (res.isSuccess && existing != null) {
                rotateSecretsAfterAccessChange(
                    existing,
                    SecretRotation.afterGrantEdit(existing, role, deviceGrants, removeOnNone = true)
                )
            } else ""
            _uiState.update {
                it.copy(
                    isUserActionBusy = false,
                    statusMessage = res.fold(
                        onSuccess = { "Saved user access$rotation" },
                        onFailure = { e -> e.localizedMessage ?: "Failed to save user" }
                    )
                )
            }
        }
    }

    fun updateUserRole(targetUid: String, newRole: UserRole) {
        val before = _uiState.value.allUsers.firstOrNull { it.uid == targetUid }
        viewModelScope.launch {
            _uiState.update { it.copy(isUserActionBusy = true) }
            val res = firebaseSource.updateUserRole(targetUid, newRole)
            val rotation = if (res.isSuccess) {
                rotateSecretsAfterAccessChange(before, before?.copy(role = newRole))
            } else ""
            _uiState.update {
                it.copy(
                    isUserActionBusy = false,
                    statusMessage = res.fold(
                        onSuccess = { "Updated role to ${newRole.wireValue}$rotation" },
                        onFailure = { e -> e.localizedMessage ?: "Role update failed" }
                    )
                )
            }
        }
    }

    fun updateUserDeviceLevel(
        targetUid: String,
        deviceId: String,
        level: DeviceAccessLevel
    ) {
        val before = _uiState.value.allUsers.firstOrNull { it.uid == targetUid }
        viewModelScope.launch {
            _uiState.update { it.copy(isUserActionBusy = true) }
            val res = firebaseSource.updateUserDeviceLevel(
                targetUid = targetUid,
                deviceId = deviceId,
                level = level
            )
            val rotation = if (res.isSuccess) {
                rotateSecretsAfterAccessChange(
                    before,
                    before?.copy(
                        devices = SecretRotation.applyGrants(before.devices, mapOf(deviceId to level), removeOnNone = true)
                    )
                )
            } else ""
            _uiState.update {
                it.copy(
                    isUserActionBusy = false,
                    statusMessage = res.fold(
                        onSuccess = { "Updated access level to ${level.label}$rotation" },
                        onFailure = { e -> e.localizedMessage ?: "Permission update failed" }
                    )
                )
            }
        }
    }

    fun removeUser(targetUid: String) {
        val before = _uiState.value.allUsers.firstOrNull { it.uid == targetUid }
        viewModelScope.launch {
            _uiState.update { it.copy(isUserActionBusy = true) }
            val res = firebaseSource.removeUser(targetUid)
            val rotation = if (res.isSuccess) rotateSecretsAfterAccessChange(before, null) else ""
            _uiState.update {
                it.copy(
                    isUserActionBusy = false,
                    statusMessage = res.fold(
                        onSuccess = { "User removed$rotation" },
                        onFailure = { e -> e.localizedMessage ?: "Failed to remove user" }
                    )
                )
            }
        }
    }

    fun toggleDevice(device: GarageDevice) {
        val now = System.currentTimeMillis()
        val cooldownUntil = _uiState.value.cooldownUntilByDevice[device.id] ?: 0L
        if (cooldownUntil > now) return

        val nextCooldown = now + 600L
        _uiState.update {
            it.copy(cooldownUntilByDevice = it.cooldownUntilByDevice + (device.id to nextCooldown))
        }

        viewModelScope.launch {
            val allowCloud = !_uiState.value.offlineLanMode && _uiState.value.user != null
            when (val outcome = repo.toggleDoor(device, allowCloudFallback = allowCloud)) {
                is ToggleOutcome.Success -> {
                    val via = if (outcome.route == ControlRoute.LAN_DIRECT) "LAN Direct" else "Firebase Cloud"
                    _uiState.update {
                        it.copy(
                            statusMessage = "${device.name}: toggled via $via",
                            ownLanToggleAtMs = if (outcome.route == ControlRoute.LAN_DIRECT) {
                                it.ownLanToggleAtMs + (device.id to System.currentTimeMillis())
                            } else {
                                it.ownLanToggleAtMs
                            }
                        )
                    }
                }
                is ToggleOutcome.Cooldown -> {
                    _uiState.update {
                        it.copy(statusMessage = "${device.name}: cooling down (${outcome.remainingMs} ms)")
                    }
                }
                is ToggleOutcome.Error -> {
                    _uiState.update { it.copy(statusMessage = "${device.name}: ${outcome.message}") }
                }
                is ToggleOutcome.Unconfirmed -> {
                    _uiState.update { it.copy(statusMessage = "${device.name}: ${outcome.message}") }
                }
            }
            delay(650L)
            _uiState.update {
                it.copy(cooldownUntilByDevice = it.cooldownUntilByDevice - device.id)
            }
        }
    }

    fun requestCloudAction(device: GarageDevice, action: DeviceAction) {
        viewModelScope.launch {
            if (action == DeviceAction.OTA_UPDATE && device.canUseLan) {
                val lanRes = repo.triggerLocalOta(device.lanEndpoint!!, device.lanCredential!!)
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
        val trimmed = secret.trim()
        repo.saveManualSecret(deviceId, trimmed)
        _uiState.update { it.copy(statusMessage = "Saved local secret") }
        refreshDeviceConfig(deviceId, secretOverride = trimmed)
    }

    fun refreshDeviceConfig(deviceId: String, secretOverride: String? = null) {
        val device = _uiState.value.devices.firstOrNull { it.id == deviceId } ?: return
        val endpoint = device.lanEndpoint ?: return
        // A manually entered shared secret (secretOverride) is tried on its own, without the user key.
        val override = secretOverride?.takeIf { it.isNotBlank() }
        val effectiveDevice = if (override == null) device else device.copy(localSecret = override, lanUserKey = null)
        val secret = effectiveDevice.lanCredential ?: return

        viewModelScope.launch {
            _uiState.update { it.copy(isConfigBusy = true) }
            repo.refreshLanStatus(effectiveDevice)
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
        val secret = device.lanCredential ?: return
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
        val secret = device.lanCredential ?: return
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
        val secret = device.lanCredential ?: return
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
        val secret = device.lanCredential ?: return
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
