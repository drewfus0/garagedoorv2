package com.garagedoor.v2.data

import com.garagedoor.v2.local.DiscoveredLanDevice
import com.garagedoor.v2.local.LanEndpoint
import com.garagedoor.v2.local.LocalCallResult
import com.garagedoor.v2.local.LocalGarageApi
import com.garagedoor.v2.local.LocalStatusDto
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

interface LocalSecretStore {
    fun getSecret(deviceId: String): String?
    /** Saves a secret without the cloud-synced mark (only legacy entries have it; see [GarageRepository]). */
    fun saveSecret(deviceId: String, secret: String)
    /** Saves a secret received from RTDB and marks it cloud-synced (removed when access is lost). */
    fun saveCloudSecret(deviceId: String, secret: String)
    fun allSecrets(): Map<String, String>
    fun cloudSyncedIds(): Set<String>
    fun removeSecret(deviceId: String)
    fun clearAll()
}

class InMemorySecretStore : LocalSecretStore {
    private val map = mutableMapOf<String, String>()
    private val cloudIds = mutableSetOf<String>()
    override fun getSecret(deviceId: String): String? = map[deviceId]
    override fun saveSecret(deviceId: String, secret: String) {
        map[deviceId] = secret
        cloudIds.remove(deviceId)
    }
    override fun saveCloudSecret(deviceId: String, secret: String) {
        map[deviceId] = secret
        cloudIds.add(deviceId)
    }
    override fun allSecrets(): Map<String, String> = map.toMap()
    override fun cloudSyncedIds(): Set<String> = cloudIds.toSet()
    override fun removeSecret(deviceId: String) {
        map.remove(deviceId)
        cloudIds.remove(deviceId)
    }
    override fun clearAll() {
        map.clear()
        cloudIds.clear()
    }
}

/** Secret-store id of this user's own LAN key for a device. */
fun userKeyStoreId(deviceId: String): String = "$deviceId#user"

/** Secret-store id of a device's cached AP recovery password. */
fun apPasswordStoreId(deviceId: String): String = "$deviceId#ap"

/** Store entries from before per-user keys: shared secrets saved under the bare device id. */
private fun isLegacySharedSecretId(storeId: String): Boolean =
    !storeId.endsWith("#user") && !storeId.endsWith("#ap")

/**
 * Hybrid Cloud-first, LAN-fallback repository.
 * - Merges Firebase RTDB devices with mDNS-discovered LAN devices.
 * - Prefers Firebase RTDB for door toggles when online; falls back to direct LAN HMAC calls
 *   when cloud fails, when a device is LAN-only, or in Offline LAN mode.
 */
interface DoorUiCache {
    fun get(deviceId: String): DoorUi?
    fun save(deviceId: String, ui: DoorUi)
    fun clearAll()
}

class InMemoryDoorUiCache : DoorUiCache {
    private val map = mutableMapOf<String, DoorUi>()
    override fun get(deviceId: String): DoorUi? = map[deviceId]
    override fun save(deviceId: String, ui: DoorUi) {
        map[deviceId] = ui
    }
    override fun clearAll() = map.clear()
}

class GarageRepository(
    private val localApi: LocalGarageApi,
    private val cloudApi: CloudGarageApi,
    private val discoveredLanFlow: StateFlow<Map<String, DiscoveredLanDevice>>,
    private val secretStore: LocalSecretStore,
    private val uiCache: DoorUiCache = InMemoryDoorUiCache(),
    private val clockEpochSec: () -> Long = { System.currentTimeMillis() / 1000L },
    private val cloudToggleTimeoutMs: Long = 2_500L
) {
    private data class CachedLanStatus(
        val dto: LocalStatusDto,
        val fetchedAtEpochSec: Long
    )

    private val lanStatusCache = MutableStateFlow<Map<String, CachedLanStatus>>(emptyMap())

    fun observeMergedDevices(cloudFlow: Flow<CloudSyncState>): Flow<Pair<CloudSyncState, List<GarageDevice>>> =
        combine(cloudFlow, discoveredLanFlow, lanStatusCache) { cloudState, lanMap, lanStatuses ->
            val cloudList = (cloudState as? CloudSyncState.Connected)?.devices ?: emptyList()
            val cloudById = cloudList.associateBy { it.id }

            // Cache this user's LAN key too. When the cloud is connected it is the truth: a key the
            // device revoked (lanKeys/<uid> deleted) is dropped from the cache as well.
            if (cloudState is CloudSyncState.Connected) {
                for (cloudDev in cloudList) {
                    val storeId = userKeyStoreId(cloudDev.id)
                    val userKey = cloudDev.lanUserKey
                    if (!userKey.isNullOrBlank()) {
                        if (secretStore.getSecret(storeId) != userKey || storeId !in secretStore.cloudSyncedIds()) {
                            secretStore.saveCloudSecret(storeId, userKey)
                        }
                    } else if (secretStore.getSecret(storeId) != null) {
                        secretStore.removeSecret(storeId)
                    }
                    val apStoreId = apPasswordStoreId(cloudDev.id)
                    val apPw = cloudDev.apPassword
                    if (!apPw.isNullOrBlank()) {
                        if (secretStore.getSecret(apStoreId) != apPw || apStoreId !in secretStore.cloudSyncedIds()) {
                            secretStore.saveCloudSecret(apStoreId, apPw)
                        }
                    } else if (secretStore.getSecret(apStoreId) != null) {
                        secretStore.removeSecret(apStoreId)
                    }
                    cloudDev.ui?.let { uiCache.save(cloudDev.id, it) }
                }
            }

            // Only show doors the user has access to:
            // - Cloud connected: Firebase grants are authoritative (LAN discovery still enriches them).
            // - Permission denied: show nothing.
            // - Offline / loading / error: only LAN-discovered doors with a cached per-user LAN key.
            val allIds = when (cloudState) {
                is CloudSyncState.Connected -> cloudById.keys.sorted()
                is CloudSyncState.PermissionDenied -> emptyList()
                is CloudSyncState.Idle,
                is CloudSyncState.Loading,
                is CloudSyncState.Error -> lanMap.keys
                    .filter { !secretStore.getSecret(userKeyStoreId(it)).isNullOrBlank() }
                    .sorted()
            }
            val merged = allIds.map { id ->
                val cloud = cloudById[id]
                val lan = lanMap[id]
                val cachedLan = lanStatuses[id]
                val activeLanStatus = if (lan != null) cachedLan else null
                val cloudUpdatedAt = cloud?.updatedAtSec
                val useLanStatus = activeLanStatus != null &&
                    (cloudUpdatedAt == null || activeLanStatus.fetchedAtEpochSec > cloudUpdatedAt)

                GarageDevice(
                    id = id,
                    name = cloud?.name?.takeIf { it.isNotBlank() } ?: "Garage $id",
                    doorState = (if (useLanStatus) DoorState.fromWire(activeLanStatus!!.dto.doorState) else null)
                        ?: cloud?.doorState
                        ?: DoorState.UNKNOWN,
                    firmwareVersion = lan?.firmwareVersion ?: cloud?.firmwareVersion,
                    lanEndpoint = lan?.endpoint,
                    board = cloud?.board,
                    ip = lan?.endpoint?.host
                        ?: (if (useLanStatus) activeLanStatus?.dto?.ip?.takeIf { it.isNotBlank() } else null)
                        ?: cloud?.ip,
                    rssi = (if (useLanStatus) activeLanStatus?.dto?.rssi else null) ?: cloud?.rssi,
                    ssid = (if (useLanStatus) activeLanStatus?.dto?.ssid?.takeIf { it.isNotBlank() } else null)
                        ?: cloud?.ssid?.takeIf { it.isNotBlank() },
                    updatedAtSec = if (useLanStatus) activeLanStatus?.fetchedAtEpochSec else cloudUpdatedAt,
                    lastAckStatus = cloud?.lastAckStatus,
                    lanUserKey = cloud?.lanUserKey?.takeIf { it.isNotBlank() }
                        ?: secretStore.getSecret(userKeyStoreId(id)),
                    apPassword = cloud?.apPassword?.takeIf { it.isNotBlank() }
                        ?: secretStore.getSecret(apPasswordStoreId(id)),
                    sensorInverted = cachedLan?.dto?.sensorInverted ?: false,
                    accessLevel = cloud?.accessLevel ?: DeviceAccessLevel.MANAGE_USERS,
                    lastAckAtSec = cloud?.lastAckAtSec,
                    lastAckId = cloud?.lastAckId,
                    lastCommandId = cloud?.lastCommandId,
                    lastCommandBy = cloud?.lastCommandBy,
                    localToggle = cloud?.localToggle,
                    lastToggle = cloud?.lastToggle,
                    pingId = cloud?.pingId,
                    pongId = cloud?.pongId,
                    ui = cloud?.ui ?: uiCache.get(id) ?: DoorUi(),
                    inCloud = cloud != null
                )
            }.sortedBy { it.name.lowercase() }

            cloudState to merged
        }

    init {
        // The shared LAN secret is gone (enrolled devices refuse it), so copies cached by older app
        // versions, from Firebase, typed in, or saved during enrollment, are useless: delete them.
        secretStore.allSecrets().keys.filter(::isLegacySharedSecretId).forEach { secretStore.removeSecret(it) }
    }

    /**
     * Keeps this user's cached LAN keys only for [userKeyDeviceIds] (every device the user can still
     * see) and drops the rest, so a revoked user keeps no working LAN credential.
     */
    fun pruneUserKeys(userKeyDeviceIds: Set<String>) {
        val keep = userKeyDeviceIds.flatMap { listOf(userKeyStoreId(it), apPasswordStoreId(it)) }.toSet()
        val removed = secretStore.allSecrets().keys - keep
        if (removed.isEmpty()) return
        removed.forEach { secretStore.removeSecret(it) }
    }

    /** Deletes every stored secret (sign-out). */
    fun clearAllSecrets() {
        secretStore.clearAll()
        lanStatusCache.value = emptyMap()
    }

    suspend fun refreshLanStatus(device: GarageDevice): LocalCallResult<LocalStatusDto> {
        val endpoint = device.lanEndpoint
            ?: return LocalCallResult.Error("Device not discovered on LAN")
        val secret = device.lanCredential
            ?: return LocalCallResult.Unauthorized("No LAN key from this device yet")
        val result = localApi.getStatus(endpoint, secret)
        if (result is LocalCallResult.Success) {
            lanStatusCache.update {
                it + (device.id to CachedLanStatus(dto = result.value, fetchedAtEpochSec = clockEpochSec()))
            }
        }
        return result
    }

    suspend fun toggleDoor(
        device: GarageDevice,
        allowCloudFallback: Boolean = true,
        cloudOnline: Boolean = true
    ): ToggleOutcome {
        if (allowCloudFallback && !device.accessLevel.canToggle) {
            return ToggleOutcome.Error("No permission to toggle this door")
        }

        val endpoint = device.lanEndpoint
        val secret = device.lanCredential
        val hasLanFallback = endpoint != null && !secret.isNullOrBlank()

        // 1. Prefer Firebase Realtime Database when signed in and the device is in cloud.
        //    If LAN is available, skip cloud immediately when RTDB is disconnected or the device's
        //    cloud presence is known offline, and bound the cloud write by cloudToggleTimeoutMs so
        //    an internet outage falls back to LAN instead of hanging in Firebase's offline queue.
        var cloudFailureMessage: String? = null
        val shouldTryCloud = allowCloudFallback && device.inCloud &&
            (!hasLanFallback || (cloudApi.isCloudConnected() && cloudOnline))
        if (shouldTryCloud) {
            val cloudResult = if (hasLanFallback) {
                withTimeoutOrNull(cloudToggleTimeoutMs) {
                    cloudApi.sendCommand(device.id, DeviceAction.TOGGLE)
                }
            } else {
                cloudApi.sendCommand(device.id, DeviceAction.TOGGLE)
            }
            if (cloudResult != null && cloudResult.isSuccess) {
                return ToggleOutcome.Success(ControlRoute.CLOUD_FIREBASE)
            }
            cloudFailureMessage = when {
                cloudResult == null -> "Cloud toggle timed out"
                else -> cloudResult.exceptionOrNull()?.message ?: "Cloud toggle failed"
            }
        }

        // 2. Fallback to direct LAN HMAC call (also primary path in Offline LAN mode or for LAN-only devices).
        if (hasLanFallback) {
            val lanResult = localApi.toggle(endpoint!!, secret!!)
            if (lanResult is LocalCallResult.Error && lanResult.outcomeUnknown) {
                return ToggleOutcome.Unconfirmed(
                    "No confirmation from the door over LAN; it may have moved. Check the door before trying again."
                )
            }
            return when (lanResult) {
                is LocalCallResult.Success -> ToggleOutcome.Success(ControlRoute.LAN_DIRECT)
                is LocalCallResult.Cooldown -> ToggleOutcome.Cooldown(lanResult.remainingMs)
                is LocalCallResult.Unauthorized -> ToggleOutcome.Error(lanResult.message)
                is LocalCallResult.Error -> ToggleOutcome.Error(lanResult.message)
            }
        }

        if (cloudFailureMessage != null) {
            return ToggleOutcome.Error(cloudFailureMessage)
        }
        return ToggleOutcome.Error(
            if (!allowCloudFallback) "Device not reachable on LAN and offline mode is active"
            else "Device not reachable via Cloud or LAN"
        )
    }

    suspend fun sendCloudAction(deviceId: String, action: DeviceAction): Result<String> =
        cloudApi.sendCommand(deviceId, action)

    suspend fun triggerLocalOta(endpoint: LanEndpoint, secret: String): LocalCallResult<Unit> =
        localApi.triggerOta(endpoint, secret)

    suspend fun triggerLocalReboot(endpoint: LanEndpoint, secret: String): LocalCallResult<Unit> =
        localApi.reboot(endpoint, secret)

    fun localApi(): LocalGarageApi = localApi
}
