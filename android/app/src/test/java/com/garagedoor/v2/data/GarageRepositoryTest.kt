package com.garagedoor.v2.data

import com.garagedoor.v2.local.DeviceInfoDto
import com.garagedoor.v2.local.DiscoveredLanDevice
import com.garagedoor.v2.local.LanEndpoint
import com.garagedoor.v2.local.LocalCallResult
import com.garagedoor.v2.local.LocalGarageApi
import com.garagedoor.v2.local.LocalStatusDto
import com.garagedoor.v2.local.SavedWifiNetworkDto
import com.garagedoor.v2.local.ScannedWifiNetworkDto
import com.garagedoor.v2.local.ToggleResponseDto
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeLocalApi(
    var toggleResult: LocalCallResult<ToggleResponseDto> = LocalCallResult.Success(ToggleResponseDto("triggered", 500))
) : LocalGarageApi {
    var toggleCalls = 0
    override suspend fun getInfo(endpoint: LanEndpoint) = LocalCallResult.Error("unused")
    override suspend fun getStatus(endpoint: LanEndpoint, secret: String) = LocalCallResult.Success(LocalStatusDto())
    override suspend fun toggle(endpoint: LanEndpoint, secret: String): LocalCallResult<ToggleResponseDto> {
        toggleCalls++
        return toggleResult
    }
    override suspend fun getWifiNetworks(endpoint: LanEndpoint, secret: String) =
        LocalCallResult.Success(emptyList<SavedWifiNetworkDto>())
    override suspend fun scanWifi(endpoint: LanEndpoint, secret: String) =
        LocalCallResult.Success(emptyList<ScannedWifiNetworkDto>())
    override suspend fun saveWifiNetwork(endpoint: LanEndpoint, secret: String, ssid: String, password: String, enabled: Boolean) =
        LocalCallResult.Success(Unit)
    override suspend fun deleteWifiNetwork(endpoint: LanEndpoint, secret: String, ssid: String) =
        LocalCallResult.Success(Unit)
    override suspend fun updateDevice(endpoint: LanEndpoint, secret: String, name: String?, sensorInverted: Boolean?) =
        LocalCallResult.Success(Unit)
    override suspend fun triggerOta(endpoint: LanEndpoint, secret: String) = LocalCallResult.Success(Unit)
}

private class FakeCloudApi(
    var sendResult: Result<String> = Result.success("cmd-1")
) : CloudGarageApi {
    var sendCalls = 0
    override fun observeDevices(): Flow<CloudSyncState> = flowOf(CloudSyncState.Idle)
    override suspend fun sendCommand(deviceId: String, action: DeviceAction): Result<String> {
        sendCalls++
        return sendResult
    }
}

class GarageRepositoryTest {

    private val testDevice = GarageDevice(
        id = "8f55fa",
        name = "Main Garage",
        doorState = DoorState.CLOSED,
        firmwareVersion = "2.0.0",
        lanEndpoint = LanEndpoint("192.168.1.120", 80),
        ip = "192.168.1.120",
        rssi = -68,
        updatedAtSec = 1796945000,
        lastAckStatus = "executed",
        localSecret = "a".repeat(64)
    )

    @Test
    fun prefersLanDirectWhenAvailable() = runTest {
        val local = FakeLocalApi()
        val cloud = FakeCloudApi()
        val repo = GarageRepository(local, cloud, MutableStateFlow(emptyMap()), InMemorySecretStore())

        val outcome = repo.toggleDoor(testDevice)
        assertEquals(ToggleOutcome.Success(ControlRoute.LAN_DIRECT), outcome)
        assertEquals(1, local.toggleCalls)
        assertEquals(0, cloud.sendCalls)
    }

    @Test
    fun fallsBackToCloudWhenLanUnreachable() = runTest {
        val local = FakeLocalApi(toggleResult = LocalCallResult.Error("timeout"))
        val cloud = FakeCloudApi()
        val repo = GarageRepository(local, cloud, MutableStateFlow(emptyMap()), InMemorySecretStore())

        val outcome = repo.toggleDoor(testDevice)
        assertEquals(ToggleOutcome.Success(ControlRoute.CLOUD_FIREBASE), outcome)
        assertEquals(1, local.toggleCalls)
        assertEquals(1, cloud.sendCalls)
    }

    @Test
    fun lanCooldownDoesNotFallBackToCloud() = runTest {
        val local = FakeLocalApi(toggleResult = LocalCallResult.Cooldown(2500L))
        val cloud = FakeCloudApi()
        val repo = GarageRepository(local, cloud, MutableStateFlow(emptyMap()), InMemorySecretStore())

        val outcome = repo.toggleDoor(testDevice)
        assertEquals(ToggleOutcome.Cooldown(2500L), outcome)
        assertEquals(1, local.toggleCalls)
        assertEquals(0, cloud.sendCalls)
    }

    @Test
    fun mergesCloudAndLanDevicesAndCachesSecret() = runTest {
        val secretStore = InMemorySecretStore()
        val lanFlow = MutableStateFlow(
            mapOf(
                "8f55fa" to DiscoveredLanDevice(
                    deviceId = "8f55fa",
                    serviceName = "garage-8f55fa",
                    endpoint = LanEndpoint("192.168.1.120", 80),
                    firmwareVersion = "2.0.0-alpha.4"
                )
            )
        )
        val cloudFlow = flowOf(
            CloudSyncState.Connected(
                listOf(
                    CloudDeviceSnapshot(
                        id = "8f55fa",
                        name = "Main Garage",
                        doorState = DoorState.CLOSED,
                        localSecret = "b".repeat(64)
                    )
                )
            )
        )

        val repo = GarageRepository(FakeLocalApi(), FakeCloudApi(), lanFlow, secretStore)
        val (_, devices) = repo.observeMergedDevices(cloudFlow).first()
        assertEquals(1, devices.size)
        assertTrue(devices[0].canUseLan)
        assertEquals("Main Garage", devices[0].name)
        assertEquals("b".repeat(64), secretStore.getSecret("8f55fa"))
    }
}
