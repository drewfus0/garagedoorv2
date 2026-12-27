package com.garagedoor.v2.ui

import com.garagedoor.v2.data.CloudDeviceSnapshot
import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.garagedoor.v2.BuildConfig
import com.garagedoor.v2.auth.GoogleSignInErrors
import com.garagedoor.v2.GarageApp
import com.garagedoor.v2.data.AccessRequestRecord
import com.garagedoor.v2.data.AndroidAppConfig
import com.garagedoor.v2.data.CloudSyncState
import com.garagedoor.v2.data.ControlRoute
import com.garagedoor.v2.data.DeviceAccessLevel
import com.garagedoor.v2.data.DeviceAction
import com.garagedoor.v2.data.DeviceDirectoryEntry
import com.garagedoor.v2.data.DevicePresence
import com.garagedoor.v2.data.DoorColor
import com.garagedoor.v2.data.DoorIcon
import com.garagedoor.v2.data.DoorUi
import com.garagedoor.v2.data.GarageDevice
import com.garagedoor.v2.data.AccessChange
import com.garagedoor.v2.data.SelfAccessState
import com.garagedoor.v2.data.ToggleOutcome
import com.garagedoor.v2.data.UserAccessRecord
import com.garagedoor.v2.data.UserRole
import com.garagedoor.v2.enroll.EnrollmentCredentials
import com.garagedoor.v2.enroll.SetupNetworkConnector
import com.garagedoor.v2.local.LanEndpoint
import com.garagedoor.v2.local.LocalApiClient
import com.garagedoor.v2.local.LocalCallResult
import com.garagedoor.v2.local.LocalGarageApi
import com.garagedoor.v2.local.SavedWifiNetworkDto
import com.garagedoor.v2.local.ScannedWifiNetworkDto
import com.garagedoor.v2.update.FirmwareManifestChecker
import com.garagedoor.v2.update.FirmwareVersions
import com.google.firebase.auth.FirebaseUser
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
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

enum class MainTab {
    DOORS,
    ACCOUNT
}

data class GarageUiState(
    val user: FirebaseUser? = null,
    val offlineLanMode: Boolean = false,
    val activeTab: MainTab = MainTab.DOORS,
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
    val isApRecoveryConnected: Boolean = false,
    val apUsesSystemDialog: Boolean = true,
    /** Latest published firmware per OTA board, for the "update available" hint. */
    val latestFirmwareByBoard: Map<String, String?> = emptyMap(),
    /** Ping-based presence per device id (see DevicePresence); absent means the heartbeat decides. */
    val presenceByDevice: Map<String, DevicePresence.Presence> = emptyMap(),
    /** Latest published Android app info from /appConfig/android (Play Store link & version). */
    val androidAppConfig: AndroidAppConfig? = null
)

@OptIn(ExperimentalCoroutinesApi::class)
class GarageViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as GarageApp
    private val authRepo = app.authRepository
    private val repo = app.garageRepository
    private val firebaseSource = app.firebaseDataSource
    private val apConnector = SetupNetworkConnector(application)
    private var apRecoveryClient: LocalApiClient? = null
    private var apRecoveryDeviceId: String? = null

    private val _uiState = MutableStateFlow(
        GarageUiState(
            user = authRepo.currentUser,
            apUsesSystemDialog = apConnector.usesSystemDialog
        )
    )
    val uiState: StateFlow<GarageUiState> = _uiState.asStateFlow()

    private val retryTrigger = MutableStateFlow(0)

    private val presence = DevicePresence()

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
                        activeTab = if (user == null) MainTab.DOORS else it.activeTab,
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
                val nowMs = System.currentTimeMillis()
                for (d in devices) presence.observe(d.id, d.pingId, d.pongId, nowMs)
                refreshPresence(nowMs)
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
                if (selfState is SelfAccessState.Allowed) {
                    firebaseSource.observeAndroidAppConfig()
                } else {
                    flowOf(null)
                }
            }.collect { cfg ->
                _uiState.update { it.copy(androidAppConfig = cfg) }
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

    /**
     * Called every 2 s while the dashboard is in the foreground: pings each cloud device that is due (no
     * ping or pong from anyone within this viewer's randomized interval, so viewers share one ping), then
     * refreshes presence so an unanswered ping (ours or anyone's) flips to Offline. Fire-and-forget: a
     * ping has its own RTDB slot, so it never waits on or holds up a toggle.
     */
    fun presenceTick() {
        val state = _uiState.value
        val nowMs = System.currentTimeMillis()
        if (state.user == null || state.offlineLanMode) {
            if (state.presenceByDevice.isNotEmpty()) {
                presence.clear()
                _uiState.update { it.copy(presenceByDevice = emptyMap()) }
            }
            return
        }
        for (device in state.devices) {
            if (!device.inCloud || !presence.isDue(device.id, nowMs)) continue
            val pingId = UUID.randomUUID().toString()
            presence.noteSent(device.id, pingId, nowMs)
            viewModelScope.launch {
                // No rights or no connection: let the heartbeat decide rather than show a false "offline".
                firebaseSource.sendPing(device.id, pingId)
                    .onFailure { presence.forget(device.id, System.currentTimeMillis()) }
            }
        }
        refreshPresence(nowMs)
    }

    private fun refreshPresence(nowMs: Long) {
        _uiState.update { state ->
            val map = state.devices.filter { it.inCloud }.associate { d ->
                d.id to presence.presence(d.id, d.isOnline(nowMs / 1000L), d.pongId != null, nowMs)
            }
            if (map == state.presenceByDevice) state else state.copy(presenceByDevice = map)
        }
    }

    override fun onCleared() {
        super.onCleared()
        apConnector.release()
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
                    authError = result.exceptionOrNull()?.let(GoogleSignInErrors::message)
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
     * Drops cached LAN keys for devices the signed-in user can no longer see. Admins see every
     * device, so nothing is pruned for them; a key the device revokes is dropped by the repository.
     */
    private fun pruneSecretsForAccess(access: SelfAccessState) {
        when (access) {
            is SelfAccessState.Allowed -> if (!access.access.isAdmin) {
                repo.pruneUserKeys(access.access.devices.filterValues { it.canView }.keys)
            }
            // Only when actually signed in: a signed-out emission is handled by signOut().
            is SelfAccessState.NotAllowlisted -> if (authRepo.currentUser != null) {
                repo.pruneUserKeys(emptySet())
            }
            is SelfAccessState.Loading, is SelfAccessState.Error -> Unit
        }
    }

    /**
     * After a user's access is reduced, sends lan_recheck to every device where their level went
     * down, so the device revokes or downgrades their LAN key now. Returns a status suffix.
     * Mirrors `recheckLanAfterAccessChange` in web/src/main.ts.
     */
    private suspend fun recheckLanAfterAccessChange(
        before: UserAccessRecord?,
        after: UserAccessRecord?
    ): String {
        if (before == null) return ""
        val state = _uiState.value
        val allIds = (state.devices.map { it.id } + state.deviceDirectory.map { it.id }).toSet()
        val recheckIds = AccessChange.devicesNeedingLanRecheck(before, after, allIds)
        val recheckFailed = recheckIds.filter { firebaseSource.sendCommand(it, DeviceAction.LAN_RECHECK).isFailure }
        return if (recheckFailed.isEmpty()) "" else
            " · LAN key re-check FAILED on ${recheckFailed.joinToString()} (the door catches up within an hour)"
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
            val recheckNote = if (res.isSuccess && existingUser != null) {
                recheckLanAfterAccessChange(
                    existingUser,
                    AccessChange.afterGrantEdit(existingUser, role, deviceGrants, removeOnNone = false)
                )
            } else ""
            _uiState.update {
                it.copy(
                    isUserActionBusy = false,
                    statusMessage = res.fold(
                        onSuccess = { "Approved ${req.displayName.ifBlank { req.email }}$recheckNote" },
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
            val recheckNote = if (res.isSuccess && existing != null) {
                recheckLanAfterAccessChange(
                    existing,
                    AccessChange.afterGrantEdit(existing, role, deviceGrants, removeOnNone = true)
                )
            } else ""
            _uiState.update {
                it.copy(
                    isUserActionBusy = false,
                    statusMessage = res.fold(
                        onSuccess = { "Saved user access$recheckNote" },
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
            val recheckNote = if (res.isSuccess) {
                recheckLanAfterAccessChange(before, before?.copy(role = newRole))
            } else ""
            _uiState.update {
                it.copy(
                    isUserActionBusy = false,
                    statusMessage = res.fold(
                        onSuccess = { "Updated role to ${newRole.wireValue}$recheckNote" },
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
            val recheckNote = if (res.isSuccess) {
                recheckLanAfterAccessChange(
                    before,
                    before?.copy(
                        devices = AccessChange.applyGrants(before.devices, mapOf(deviceId to level), removeOnNone = true)
                    )
                )
            } else ""
            _uiState.update {
                it.copy(
                    isUserActionBusy = false,
                    statusMessage = res.fold(
                        onSuccess = { "Updated access level to ${level.label}$recheckNote" },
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
            val recheckNote = if (res.isSuccess) recheckLanAfterAccessChange(before, null) else ""
            _uiState.update {
                it.copy(
                    isUserActionBusy = false,
                    statusMessage = res.fold(
                        onSuccess = { "User removed$recheckNote" },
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
            val state = _uiState.value
            val allowCloud = !state.offlineLanMode && state.user != null
            val cloudOnline = state.presenceByDevice[device.id]?.online
                ?: (device.updatedAtSec != null && ((System.currentTimeMillis() / 1000L) - device.updatedAtSec) <= 600L)
            when (val outcome = repo.toggleDoor(device, allowCloudFallback = allowCloud, cloudOnline = cloudOnline)) {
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
            if (action == DeviceAction.REBOOT) {
                val target = configTarget(device)
                val secret = device.lanCredential
                if (target != null && !secret.isNullOrBlank()) {
                    val (api, endpoint) = target
                    val viaAp = apRecoveryDeviceId == device.id
                    when (val lanRes = api.reboot(endpoint, secret)) {
                        is LocalCallResult.Success -> {
                            if (viaAp) disconnectFromDeviceAp()
                            _uiState.update {
                                it.copy(
                                    statusMessage = "${device.name}: Rebooting via ${if (viaAp) "Device AP" else "LAN"}"
                                )
                            }
                            return@launch
                        }
                        is LocalCallResult.Unauthorized,
                        is LocalCallResult.Cooldown,
                        is LocalCallResult.Error -> {
                            if (viaAp || _uiState.value.offlineLanMode) {
                                val msg = when (lanRes) {
                                    is LocalCallResult.Unauthorized -> lanRes.message
                                    is LocalCallResult.Cooldown -> "Device busy, try again"
                                    is LocalCallResult.Error -> lanRes.message
                                    else -> "Local reboot failed"
                                }
                                _uiState.update { it.copy(statusMessage = "${device.name}: $msg") }
                                return@launch
                            }
                            // Fall through to Cloud reboot (e.g. older firmware without /api/v1/reboot).
                        }
                    }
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
        disconnectFromDeviceAp()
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
        disconnectFromDeviceAp()
        _uiState.update { it.copy(selectedConfigDeviceId = null) }
    }

    private fun configTarget(device: GarageDevice): Pair<LocalGarageApi, LanEndpoint>? {
        val apClient = apRecoveryClient
        if (apRecoveryDeviceId == device.id && apClient != null) {
            return apClient to LanEndpoint("192.168.4.1")
        }
        val endpoint = device.lanEndpoint ?: return null
        return repo.localApi() to endpoint
    }

    fun connectToDeviceAp(device: GarageDevice, apPassword: String) {
        if (device.lanCredential == null) {
            _uiState.update {
                it.copy(
                    statusMessage = "No cached LAN key for ${device.name}. Factory-reset the device to re-adopt it."
                )
            }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isConfigBusy = true) }
            try {
                val expectedSsid = "${EnrollmentCredentials.SETUP_SSID_PREFIX}${device.id}"
                val network = apConnector.connect(apPassword.trim(), exactSsid = expectedSsid)
                val boundHttp = LocalApiClient.defaultOkHttpClient().newBuilder()
                    .socketFactory(network.socketFactory)
                    .readTimeout(15, TimeUnit.SECONDS)
                    .build()
                val client = LocalApiClient(httpClient = boundHttp)
                val endpoint = LanEndpoint("192.168.4.1")

                when (val infoRes = client.getInfo(endpoint)) {
                    is LocalCallResult.Success -> {
                        if (infoRes.value.deviceId != device.id) {
                            apConnector.release()
                            _uiState.update {
                                it.copy(
                                    isConfigBusy = false,
                                    statusMessage = "Connected to device ${infoRes.value.deviceId}, expected ${device.id}"
                                )
                            }
                            return@launch
                        }
                    }
                    is LocalCallResult.Error -> {
                        apConnector.release()
                        _uiState.update {
                            it.copy(isConfigBusy = false, statusMessage = "Device AP unreachable: ${infoRes.message}")
                        }
                        return@launch
                    }
                    is LocalCallResult.Unauthorized -> {
                        apConnector.release()
                        _uiState.update { it.copy(isConfigBusy = false, statusMessage = infoRes.message) }
                        return@launch
                    }
                    is LocalCallResult.Cooldown -> {
                        apConnector.release()
                        _uiState.update { it.copy(isConfigBusy = false, statusMessage = "Device busy, try again") }
                        return@launch
                    }
                }

                apRecoveryClient = client
                apRecoveryDeviceId = device.id
                _uiState.update {
                    it.copy(
                        isApRecoveryConnected = true,
                        statusMessage = "Connected to $expectedSsid (192.168.4.1)"
                    )
                }
                refreshDeviceConfig(device.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                apConnector.release()
                _uiState.update {
                    it.copy(
                        isConfigBusy = false,
                        statusMessage = e.message ?: "Could not connect to device AP"
                    )
                }
            }
        }
    }

    fun disconnectFromDeviceAp() {
        apConnector.release()
        apRecoveryClient = null
        apRecoveryDeviceId = null
        _uiState.update { it.copy(isApRecoveryConnected = false) }
    }

    fun refreshDeviceConfig(deviceId: String) {
        val device = _uiState.value.devices.firstOrNull { it.id == deviceId } ?: return
        val (api, endpoint) = configTarget(device) ?: return
        val secret = device.lanCredential ?: return

        viewModelScope.launch {
            _uiState.update { it.copy(isConfigBusy = true) }
            if (apRecoveryDeviceId != device.id) {
                repo.refreshLanStatus(device)
            }
            when (val nets = api.getWifiNetworks(endpoint, secret)) {
                is LocalCallResult.Success -> _uiState.update { it.copy(savedWifiNetworks = nets.value) }
                is LocalCallResult.Unauthorized -> _uiState.update { it.copy(statusMessage = nets.message) }
                is LocalCallResult.Error -> _uiState.update { it.copy(statusMessage = nets.message) }
                is LocalCallResult.Cooldown -> Unit
            }
            _uiState.update { it.copy(isConfigBusy = false) }
        }
    }

    fun scanWifi(device: GarageDevice) {
        val (api, endpoint) = configTarget(device) ?: return
        val secret = device.lanCredential ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isConfigBusy = true) }
            when (val res = api.scanWifi(endpoint, secret)) {
                is LocalCallResult.Success -> _uiState.update { it.copy(scannedWifiNetworks = res.value) }
                is LocalCallResult.Unauthorized -> _uiState.update { it.copy(statusMessage = res.message) }
                is LocalCallResult.Error -> _uiState.update { it.copy(statusMessage = res.message) }
                is LocalCallResult.Cooldown -> Unit
            }
            _uiState.update { it.copy(isConfigBusy = false) }
        }
    }

    fun saveWifiNetwork(device: GarageDevice, ssid: String, password: String, enabled: Boolean) {
        val (api, endpoint) = configTarget(device) ?: return
        val secret = device.lanCredential ?: return
        val viaAp = apRecoveryDeviceId == device.id
        viewModelScope.launch {
            _uiState.update { it.copy(isConfigBusy = true) }
            when (val res = api.saveWifiNetwork(endpoint, secret, ssid, password, enabled)) {
                is LocalCallResult.Success -> {
                    if (viaAp && enabled) {
                        disconnectFromDeviceAp()
                        _uiState.update {
                            it.copy(
                                statusMessage = "Saved WiFi network '$ssid'. The device is reconnecting to WiFi."
                            )
                        }
                    } else {
                        _uiState.update { it.copy(statusMessage = "Saved WiFi network '$ssid'") }
                        refreshDeviceConfig(device.id)
                    }
                }
                is LocalCallResult.Unauthorized -> _uiState.update { it.copy(statusMessage = res.message) }
                is LocalCallResult.Error -> _uiState.update { it.copy(statusMessage = res.message) }
                is LocalCallResult.Cooldown -> Unit
            }
            _uiState.update { it.copy(isConfigBusy = false) }
        }
    }

    fun deleteWifiNetwork(device: GarageDevice, ssid: String) {
        val (api, endpoint) = configTarget(device) ?: return
        val secret = device.lanCredential ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isConfigBusy = true) }
            when (val res = api.deleteWifiNetwork(endpoint, secret, ssid)) {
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

    fun selectTab(tab: MainTab) {
        _uiState.update { it.copy(activeTab = tab) }
    }

    fun updateDeviceUi(device: GarageDevice, color: DoorColor, icon: DoorIcon) {
        viewModelScope.launch {
            _uiState.update { it.copy(isConfigBusy = true) }
            val res = firebaseSource.updateDeviceUi(device.id, DoorUi(color = color, icon = icon))
            res.fold(
                onSuccess = { _uiState.update { it.copy(statusMessage = "Saved door appearance") } },
                onFailure = { e -> _uiState.update { it.copy(statusMessage = e.message ?: "Failed to save appearance") } }
            )
            _uiState.update { it.copy(isConfigBusy = false) }
        }
    }

    fun revokeAndRemoveDevice(device: GarageDevice) {
        viewModelScope.launch {
            _uiState.update { it.copy(isConfigBusy = true) }
            val res = firebaseSource.revokeAndRemoveDevice(device.id, _uiState.value.allUsers)
            res.fold(
                onSuccess = {
                    _uiState.update {
                        it.copy(
                            selectedConfigDeviceId = if (it.selectedConfigDeviceId == device.id) null else it.selectedConfigDeviceId,
                            statusMessage = "Revoked and removed ${device.name}"
                        )
                    }
                },
                onFailure = { e ->
                    _uiState.update { it.copy(statusMessage = e.message ?: "Failed to revoke device") }
                }
            )
            _uiState.update { it.copy(isConfigBusy = false) }
        }
    }

    fun updateDeviceSettings(device: GarageDevice, name: String, sensorInverted: Boolean) {
        val (api, endpoint) = configTarget(device) ?: return
        val secret = device.lanCredential ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isConfigBusy = true) }
            when (val res = api.updateDevice(endpoint, secret, name.trim(), sensorInverted)) {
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
