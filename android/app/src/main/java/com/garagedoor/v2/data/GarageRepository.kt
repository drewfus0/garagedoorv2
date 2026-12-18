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

interface LocalSecretStore {
    fun getSecret(deviceId: String): String?
    /** Saves a secret the user typed in. Clears any cloud-synced mark for the device. */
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

/** Secret-store id of this user's own LAN key for a device (kept apart from the shared secret). */
fun userKeyStoreId(deviceId: String): String = "$deviceId#user"

/**
 * Hybrid LAN-first, Cloud-fallback repository.
 * - Merges Firebase RTDB devices with mDNS-discovered LAN devices.
 * - Prefers LAN HMAC direct calls when on home WiFi for instant offline-capable actuation.
 * - Automatically falls back to Firebase RTDB when remote or if LAN call is unreachable.
 */
class GarageRepository(
    private val localApi: LocalGarageApi,
    private val cloudApi: CloudGarageApi,
    private val discoveredLanFlow: StateFlow<Map<String, DiscoveredLanDevice>>,
    private val secretStore: LocalSecretStore,
    private val clockEpochSec: () -> Long = { System.currentTimeMillis() / 1000L }
) {
    private data class CachedLanStatus(
        val dto: LocalStatusDto,
        val fetchedAtEpochSec: Long
    )

    private val manualSecretsFlow = MutableStateFlow(secretStore.allSecrets())
    private val lanStatusCache = MutableStateFlow<Map<String, CachedLanStatus>>(emptyMap())

    fun observeMergedDevices(cloudFlow: Flow<CloudSyncState>): Flow<Pair<CloudSyncState, List<GarageDevice>>> =
        combine(cloudFlow, discoveredLanFlow, manualSecretsFlow, lanStatusCache) { cloudState, lanMap, manualSecrets, lanStatuses ->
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
                }
            }

            // Cache any Firebase-synced localSecret locally so LAN control works even if internet drops later.
            for (cloudDev in cloudList) {
                val secret = cloudDev.localSecret
                if (!secret.isNullOrBlank() &&
                    (secretStore.getSecret(cloudDev.id) != secret || cloudDev.id !in secretStore.cloudSyncedIds())
                ) {
                    secretStore.saveCloudSecret(cloudDev.id, secret)
                }
            }

            val allIds = (cloudById.keys + lanMap.keys).sorted()
            val merged = allIds.map { id ->
                val cloud = cloudById[id]
                val lan = lanMap[id]
                val cachedLan = lanStatuses[id]
                val activeLanStatus = if (lan != null) cachedLan else null
                val cloudUpdatedAt = cloud?.updatedAtSec
                val useLanStatus = activeLanStatus != null &&
                    (cloudUpdatedAt == null || activeLanStatus.fetchedAtEpochSec > cloudUpdatedAt)
                val resolvedSecret = cloud?.localSecret?.takeIf { it.isNotBlank() }
                    ?: manualSecrets[id]?.takeIf { it.isNotBlank() }
                    ?: secretStore.getSecret(id)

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
                    localSecret = resolvedSecret,
                    lanUserKey = cloud?.lanUserKey?.takeIf { it.isNotBlank() }
                        ?: secretStore.getSecret(userKeyStoreId(id)),
                    sensorInverted = cachedLan?.dto?.sensorInverted ?: false,
                    accessLevel = cloud?.accessLevel ?: DeviceAccessLevel.MANAGE_USERS,
                    lastAckAtSec = cloud?.lastAckAtSec,
                    lastAckId = cloud?.lastAckId,
                    lastCommandId = cloud?.lastCommandId,
                    lastCommandBy = cloud?.lastCommandBy,
                    localToggle = cloud?.localToggle
                )
            }.sortedBy { it.name.lowercase() }

            cloudState to merged
        }

    /**
     * Deletes cloud-synced secrets for devices the user can no longer read the secret of, so a
     * revoked user keeps no working LAN credential. Manually entered secrets are left alone.
     */
    fun pruneCloudSecrets(keepDeviceIds: Set<String>) {
        pruneCloudSecretsInternal(keepDeviceIds)
    }

    /**
     * Like [pruneCloudSecrets], but also keeps this user's own LAN keys for [userKeyDeviceIds]
     * (every device the user can still see) and drops the rest.
     */
    fun pruneCloudSecrets(keepDeviceIds: Set<String>, userKeyDeviceIds: Set<String>) {
        pruneCloudSecretsInternal(keepDeviceIds + userKeyDeviceIds.map { userKeyStoreId(it) })
    }

    private fun pruneCloudSecretsInternal(keepDeviceIds: Set<String>) {
        val removed = secretStore.cloudSyncedIds() - keepDeviceIds
        if (removed.isEmpty()) return
        removed.forEach { secretStore.removeSecret(it) }
        manualSecretsFlow.update { it - removed }
        lanStatusCache.update { it - removed }
    }

    /** Deletes every stored secret (sign-out). */
    fun clearAllSecrets() {
        secretStore.clearAll()
        manualSecretsFlow.value = emptyMap()
        lanStatusCache.value = emptyMap()
    }

    fun saveManualSecret(deviceId: String, secret: String) {
        val trimmed = secret.trim()
        secretStore.saveSecret(deviceId, trimmed)
        manualSecretsFlow.update { it + (deviceId to trimmed) }
    }

    /**
     * Drops a secret saved by hand or during enrollment, e.g. after that secret was rotated. A copy
     * synced from Firebase stays; it is replaced by the new value through the cloud listener.
     */
    fun forgetManualSecret(deviceId: String) {
        if (deviceId !in secretStore.cloudSyncedIds()) {
            secretStore.removeSecret(deviceId)
        }
        manualSecretsFlow.update { it - deviceId }
    }

    suspend fun refreshLanStatus(device: GarageDevice): LocalCallResult<LocalStatusDto> {
        val endpoint = device.lanEndpoint
            ?: return LocalCallResult.Error("Device not discovered on LAN")
        val secret = device.lanCredential
            ?: return LocalCallResult.Unauthorized("Missing localSecret")
        val result = localApi.getStatus(endpoint, secret)
        if (result is LocalCallResult.Success) {
            lanStatusCache.update {
                it + (device.id to CachedLanStatus(dto = result.value, fetchedAtEpochSec = clockEpochSec()))
            }
        }
        return result
    }

    suspend fun toggleDoor(device: GarageDevice, allowCloudFallback: Boolean = true): ToggleOutcome {
        if (allowCloudFallback && !device.accessLevel.canToggle) {
            return ToggleOutcome.Error("No permission to toggle this door")
        }

        val endpoint = device.lanEndpoint
        val secret = device.lanCredential

        // 1. Prefer direct LAN HMAC call when discovered on local WiFi with a known secret.
        if (endpoint != null && !secret.isNullOrBlank()) {
            val lanResult = localApi.toggle(endpoint, secret)
            if (lanResult is LocalCallResult.Error && lanResult.outcomeUnknown) {
                // The device may already have pulsed the relay. A cloud retry would press the
                // button a second time and stop or reverse the door, so stop here.
                return ToggleOutcome.Unconfirmed(
                    "No confirmation from the door over LAN; it may have moved. Check the door before trying again."
                )
            }
            when (lanResult) {
                is LocalCallResult.Success -> return ToggleOutcome.Success(ControlRoute.LAN_DIRECT)
                is LocalCallResult.Cooldown -> return ToggleOutcome.Cooldown(lanResult.remainingMs)
                is LocalCallResult.Unauthorized, is LocalCallResult.Error -> {
                    if (!allowCloudFallback) {
                        val msg = when (lanResult) {
                            is LocalCallResult.Unauthorized -> lanResult.message
                            is LocalCallResult.Error -> lanResult.message
                            else -> "LAN toggle failed"
                        }
                        return ToggleOutcome.Error(msg)
                    }
                    // Fall through to Firebase RTDB fallback when LAN is unreachable or secret rotated.
                }
            }
        }

        if (!allowCloudFallback) {
            return ToggleOutcome.Error("Device not reachable on LAN and offline mode is active")
        }

        // 2. Fallback to Firebase Realtime Database command channel.
        val cloudResult = cloudApi.sendCommand(device.id, DeviceAction.TOGGLE)
        return cloudResult.fold(
            onSuccess = { ToggleOutcome.Success(ControlRoute.CLOUD_FIREBASE) },
            onFailure = { ToggleOutcome.Error(it.message ?: "Cloud toggle failed") }
        )
    }

    suspend fun sendCloudAction(deviceId: String, action: DeviceAction): Result<String> =
        cloudApi.sendCommand(deviceId, action)

    suspend fun triggerLocalOta(endpoint: LanEndpoint, secret: String): LocalCallResult<Unit> =
        localApi.triggerOta(endpoint, secret)

    fun localApi(): LocalGarageApi = localApi
}
