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
    fun saveSecret(deviceId: String, secret: String)
    fun allSecrets(): Map<String, String>
}

class InMemorySecretStore : LocalSecretStore {
    private val map = mutableMapOf<String, String>()
    override fun getSecret(deviceId: String): String? = map[deviceId]
    override fun saveSecret(deviceId: String, secret: String) {
        map[deviceId] = secret
    }
    override fun allSecrets(): Map<String, String> = map.toMap()
}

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
    private val secretStore: LocalSecretStore
) {
    private val manualSecretsFlow = MutableStateFlow(secretStore.allSecrets())
    private val lanStatusCache = MutableStateFlow<Map<String, LocalStatusDto>>(emptyMap())

    fun observeMergedDevices(cloudFlow: Flow<CloudSyncState>): Flow<Pair<CloudSyncState, List<GarageDevice>>> =
        combine(cloudFlow, discoveredLanFlow, manualSecretsFlow, lanStatusCache) { cloudState, lanMap, manualSecrets, lanStatuses ->
            val cloudList = (cloudState as? CloudSyncState.Connected)?.devices ?: emptyList()
            val cloudById = cloudList.associateBy { it.id }

            // Cache any Firebase-synced localSecret locally so LAN control works even if internet drops later.
            for (cloudDev in cloudList) {
                val secret = cloudDev.localSecret
                if (!secret.isNullOrBlank() && secretStore.getSecret(cloudDev.id) != secret) {
                    secretStore.saveSecret(cloudDev.id, secret)
                }
            }

            val allIds = (cloudById.keys + lanMap.keys).sorted()
            val merged = allIds.map { id ->
                val cloud = cloudById[id]
                val lan = lanMap[id]
                val lanStatus = lanStatuses[id]
                val resolvedSecret = cloud?.localSecret?.takeIf { it.isNotBlank() }
                    ?: manualSecrets[id]?.takeIf { it.isNotBlank() }
                    ?: secretStore.getSecret(id)

                GarageDevice(
                    id = id,
                    name = cloud?.name?.takeIf { it.isNotBlank() } ?: "Garage $id",
                    doorState = lanStatus?.let { DoorState.fromWire(it.doorState) }
                        ?: cloud?.doorState
                        ?: DoorState.UNKNOWN,
                    firmwareVersion = lan?.firmwareVersion ?: cloud?.firmwareVersion,
                    lanEndpoint = lan?.endpoint,
                    ip = lan?.endpoint?.host ?: lanStatus?.ip?.takeIf { it.isNotBlank() } ?: cloud?.ip,
                    rssi = lanStatus?.rssi ?: cloud?.rssi,
                    updatedAtSec = cloud?.updatedAtSec,
                    lastAckStatus = cloud?.lastAckStatus,
                    localSecret = resolvedSecret,
                    sensorInverted = lanStatus?.sensorInverted ?: false
                )
            }.sortedBy { it.name.lowercase() }

            cloudState to merged
        }

    fun saveManualSecret(deviceId: String, secret: String) {
        val trimmed = secret.trim()
        secretStore.saveSecret(deviceId, trimmed)
        manualSecretsFlow.update { it + (deviceId to trimmed) }
    }

    suspend fun refreshLanStatus(device: GarageDevice): LocalCallResult<LocalStatusDto> {
        val endpoint = device.lanEndpoint
            ?: return LocalCallResult.Error("Device not discovered on LAN")
        val secret = device.localSecret
            ?: return LocalCallResult.Unauthorized("Missing localSecret")
        val result = localApi.getStatus(endpoint, secret)
        if (result is LocalCallResult.Success) {
            lanStatusCache.update { it + (device.id to result.value) }
        }
        return result
    }

    suspend fun toggleDoor(device: GarageDevice, allowCloudFallback: Boolean = true): ToggleOutcome {
        val endpoint = device.lanEndpoint
        val secret = device.localSecret

        // 1. Prefer direct LAN HMAC call when discovered on local WiFi with a known secret.
        if (endpoint != null && !secret.isNullOrBlank()) {
            when (val lanResult = localApi.toggle(endpoint, secret)) {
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
