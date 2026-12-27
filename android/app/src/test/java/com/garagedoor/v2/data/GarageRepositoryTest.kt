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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeLocalApi(
    var toggleResult: LocalCallResult<ToggleResponseDto> = LocalCallResult.Success(ToggleResponseDto("triggered", 500)),
    var statusResult: LocalCallResult<LocalStatusDto> = LocalCallResult.Success(LocalStatusDto())
) : LocalGarageApi {
    var toggleCalls = 0
    var rebootCalls = 0
    var lastToggleSecret: String? = null
    override suspend fun getInfo(endpoint: LanEndpoint) = LocalCallResult.Error("unused")
    override suspend fun getStatus(endpoint: LanEndpoint, secret: String) = statusResult
    override suspend fun toggle(endpoint: LanEndpoint, secret: String): LocalCallResult<ToggleResponseDto> {
        toggleCalls++
        lastToggleSecret = secret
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
    override suspend fun reboot(endpoint: LanEndpoint, secret: String): LocalCallResult<Unit> {
        rebootCalls++
        return LocalCallResult.Success(Unit)
    }
}

private class FakeCloudApi(
    var sendResult: Result<String> = Result.success("cmd-1"),
    var connected: Boolean = true,
    var sendDelayMs: Long = 0L
) : CloudGarageApi {
    var sendCalls = 0
    override fun isCloudConnected(): Boolean = connected
    override fun observeSelfAccess(): Flow<SelfAccessState> = flowOf(SelfAccessState.NotAllowlisted())
    override fun observeSelfAccessRequest(): Flow<AccessRequestRecord?> = flowOf(null)
    override fun observeDeviceDirectory(): Flow<List<DeviceDirectoryEntry>> = flowOf(emptyList())
    override fun observeDevicesForAccess(access: UserAccessRecord): Flow<CloudSyncState> = flowOf(CloudSyncState.Idle)
    override fun observeDevices(): Flow<CloudSyncState> = flowOf(CloudSyncState.Idle)
    override fun observeAllUsers(): Flow<List<UserAccessRecord>> = flowOf(emptyList())
    override fun observeAccessRequests(): Flow<List<AccessRequestRecord>> = flowOf(emptyList())
    override suspend fun syncDeviceDirectory(
        devices: List<DeviceDirectoryEntry>,
        existing: List<DeviceDirectoryEntry>
    ) = Result.success(Unit)
    override suspend fun sendCommand(deviceId: String, action: DeviceAction): Result<String> {
        sendCalls++
        if (sendDelayMs > 0L) delay(sendDelayMs)
        return sendResult
    }
    override suspend fun requestLanKey(deviceId: String) = Result.success(Unit)
    override suspend fun submitAccessRequest(
        displayName: String,
        note: String,
        requestedDeviceId: String?,
        requestedLevel: DeviceAccessLevel?
    ) = Result.success(Unit)
    override suspend fun cancelAccessRequest() = Result.success(Unit)
    override suspend fun denyAccessRequest(uid: String) = Result.success(Unit)
    override suspend fun approveAccessRequest(
        req: AccessRequestRecord,
        role: UserRole,
        deviceGrants: Map<String, DeviceAccessLevel>,
        existingUser: UserAccessRecord?
    ) = Result.success(Unit)
    override suspend fun upsertUserByUid(
        targetUid: String,
        email: String,
        displayName: String,
        role: UserRole,
        deviceGrants: Map<String, DeviceAccessLevel>,
        existingUser: UserAccessRecord?
    ) = Result.success(Unit)
    override suspend fun updateUserRole(targetUid: String, newRole: UserRole) = Result.success(Unit)
    override suspend fun updateUserDeviceLevel(
        targetUid: String,
        deviceId: String,
        level: DeviceAccessLevel
    ) = Result.success(Unit)
    override suspend fun removeUser(targetUid: String) = Result.success(Unit)
}

class GarageRepositoryTest {

    private val memberKey = com.garagedoor.v2.local.LanCredential.encodeUserKey("member-1", "a".repeat(64))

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
        lanUserKey = memberKey,
        inCloud = true
    )

    @Test
    fun prefersCloudWhenAvailable() = runTest {
        val local = FakeLocalApi()
        val cloud = FakeCloudApi()
        val repo = GarageRepository(local, cloud, MutableStateFlow(emptyMap()), InMemorySecretStore())

        val outcome = repo.toggleDoor(testDevice)
        assertEquals(ToggleOutcome.Success(ControlRoute.CLOUD_FIREBASE), outcome)
        assertEquals(0, local.toggleCalls)
        assertEquals(1, cloud.sendCalls)
    }

    @Test
    fun fallsBackToLanWhenCloudFails() = runTest {
        val local = FakeLocalApi()
        val cloud = FakeCloudApi(sendResult = Result.failure(RuntimeException("Offline")))
        val repo = GarageRepository(local, cloud, MutableStateFlow(emptyMap()), InMemorySecretStore())

        val outcome = repo.toggleDoor(testDevice)
        assertEquals(ToggleOutcome.Success(ControlRoute.LAN_DIRECT), outcome)
        assertEquals(1, cloud.sendCalls)
        assertEquals(1, local.toggleCalls)
    }

    @Test
    fun usesLanDirectInOfflineModeAndReportsUnconfirmedWhenOutcomeUnknown() = runTest {
        val local = FakeLocalApi(toggleResult = LocalCallResult.Error("read timeout", outcomeUnknown = true))
        val cloud = FakeCloudApi()
        val repo = GarageRepository(local, cloud, MutableStateFlow(emptyMap()), InMemorySecretStore())

        val outcome = repo.toggleDoor(testDevice, allowCloudFallback = false)
        assertTrue(outcome is ToggleOutcome.Unconfirmed)
        assertEquals(1, local.toggleCalls)
        assertEquals(0, cloud.sendCalls)
    }

    @Test
    fun returnsCloudErrorWhenCloudFailsAndLanUnavailable() = runTest {
        val local = FakeLocalApi()
        val cloud = FakeCloudApi(sendResult = Result.failure(RuntimeException("Network error")))
        val repo = GarageRepository(local, cloud, MutableStateFlow(emptyMap()), InMemorySecretStore())

        val outcome = repo.toggleDoor(testDevice.copy(lanEndpoint = null))
        assertEquals(ToggleOutcome.Error("Network error"), outcome)
        assertEquals(1, cloud.sendCalls)
        assertEquals(0, local.toggleCalls)
    }

    @Test
    fun skipsCloudAndUsesLanWhenRtdbDisconnected() = runTest {
        val local = FakeLocalApi()
        val cloud = FakeCloudApi(connected = false)
        val repo = GarageRepository(local, cloud, MutableStateFlow(emptyMap()), InMemorySecretStore())

        val outcome = repo.toggleDoor(testDevice)
        assertEquals(ToggleOutcome.Success(ControlRoute.LAN_DIRECT), outcome)
        assertEquals(0, cloud.sendCalls)
        assertEquals(1, local.toggleCalls)
    }

    @Test
    fun skipsCloudAndUsesLanWhenDeviceCloudPresenceIsOffline() = runTest {
        val local = FakeLocalApi()
        val cloud = FakeCloudApi(connected = true)
        val repo = GarageRepository(local, cloud, MutableStateFlow(emptyMap()), InMemorySecretStore())

        val outcome = repo.toggleDoor(testDevice, cloudOnline = false)
        assertEquals(ToggleOutcome.Success(ControlRoute.LAN_DIRECT), outcome)
        assertEquals(0, cloud.sendCalls)
        assertEquals(1, local.toggleCalls)
    }

    @Test
    fun fallsBackToLanWhenCloudTimesOut() = runTest {
        val local = FakeLocalApi()
        val cloud = FakeCloudApi(sendDelayMs = 5_000L)
        val repo = GarageRepository(
            local,
            cloud,
            MutableStateFlow(emptyMap()),
            InMemorySecretStore(),
            cloudToggleTimeoutMs = 100L
        )

        val outcome = repo.toggleDoor(testDevice)
        assertEquals(ToggleOutcome.Success(ControlRoute.LAN_DIRECT), outcome)
        assertEquals(1, cloud.sendCalls)
        assertEquals(1, local.toggleCalls)
    }

    @Test
    fun legacySharedSecretsAreDeletedAtStartupButUserKeysStay() {
        val store = InMemorySecretStore()
        store.saveCloudSecret("synced", "c".repeat(64))
        store.saveSecret("manual", "m".repeat(64))
        store.saveCloudSecret(userKeyStoreId("synced"), memberKey)

        GarageRepository(FakeLocalApi(), FakeCloudApi(), MutableStateFlow(emptyMap()), store)

        assertEquals(setOf(userKeyStoreId("synced")), store.allSecrets().keys)
    }

    @Test
    fun userLanKeyIsPreferredCachedAndDroppedWhenTheCloudRevokesIt() = runTest {
        val store = InMemorySecretStore()
        val userKey = com.garagedoor.v2.local.LanCredential.encodeUserKey("member-1", "c".repeat(64))
        val lanFlow = MutableStateFlow(
            mapOf(
                "8f55fa" to DiscoveredLanDevice(
                    deviceId = "8f55fa",
                    serviceName = "garage-8f55fa",
                    endpoint = LanEndpoint("192.168.1.120", 80),
                    firmwareVersion = "2.1.0"
                )
            )
        )
        val local = FakeLocalApi()
        val repo = GarageRepository(local, FakeCloudApi(), lanFlow, store)

        // A toggle-level member the device issued a key to.
        val withKey = CloudDeviceSnapshot(
            id = "8f55fa", accessLevel = DeviceAccessLevel.TOGGLE, lanUserKey = userKey
        )
        val (_, devices) = repo.observeMergedDevices(flowOf(CloudSyncState.Connected(listOf(withKey)))).first()
        assertTrue(devices[0].canUseLan)
        assertEquals(userKey, devices[0].lanCredential)
        assertEquals(userKey, store.getSecret(userKeyStoreId("8f55fa")))
        repo.toggleDoor(devices[0], allowCloudFallback = false)
        assertEquals(userKey, local.lastToggleSecret)

        // Offline: the cached key still works.
        val (_, offline) = repo.observeMergedDevices(flowOf(CloudSyncState.Error("offline"))).first()
        assertEquals(userKey, offline[0].lanCredential)

        // The device revoked it: the cloud shows no key, so the cache goes too.
        val revoked = withKey.copy(lanUserKey = null)
        val (_, after) = repo.observeMergedDevices(flowOf(CloudSyncState.Connected(listOf(revoked)))).first()
        assertNull(store.getSecret(userKeyStoreId("8f55fa")))
        assertNull(after[0].lanCredential)
        assertFalse(after[0].canUseLan)
    }

    @Test
    fun pruneKeepsUserKeysOnlyForDevicesStillVisible() {
        val store = InMemorySecretStore()
        store.saveCloudSecret(userKeyStoreId("kept"), "u:me:" + "k".repeat(64))
        store.saveCloudSecret(userKeyStoreId("gone"), "u:me:" + "g".repeat(64))
        val repo = GarageRepository(FakeLocalApi(), FakeCloudApi(), MutableStateFlow(emptyMap()), store)

        repo.pruneUserKeys(setOf("kept"))

        assertEquals(setOf(userKeyStoreId("kept")), store.allSecrets().keys)
    }

    @Test
    fun clearAllSecretsWipesEverything() {
        val store = InMemorySecretStore()
        store.saveCloudSecret(userKeyStoreId("a"), memberKey)
        store.saveSecret(userKeyStoreId("b"), memberKey)
        val repo = GarageRepository(FakeLocalApi(), FakeCloudApi(), MutableStateFlow(emptyMap()), store)

        repo.clearAllSecrets()

        assertTrue(store.allSecrets().isEmpty())
        assertTrue(store.cloudSyncedIds().isEmpty())
    }

    @Test
    fun lanCooldownReturnsCooldownInOfflineMode() = runTest {
        val local = FakeLocalApi(toggleResult = LocalCallResult.Cooldown(2500L))
        val cloud = FakeCloudApi()
        val repo = GarageRepository(local, cloud, MutableStateFlow(emptyMap()), InMemorySecretStore())

        val outcome = repo.toggleDoor(testDevice, allowCloudFallback = false)
        assertEquals(ToggleOutcome.Cooldown(2500L), outcome)
        assertEquals(1, local.toggleCalls)
        assertEquals(0, cloud.sendCalls)
    }

    @Test
    fun mergesCloudAndLanDevicesAndCachesUserKey() = runTest {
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
                        lanUserKey = memberKey
                    )
                )
            )
        )

        val repo = GarageRepository(FakeLocalApi(), FakeCloudApi(), lanFlow, secretStore)
        val (_, devices) = repo.observeMergedDevices(cloudFlow).first()
        assertEquals(1, devices.size)
        assertTrue(devices[0].canUseLan)
        assertEquals("Main Garage", devices[0].name)
        assertEquals(memberKey, secretStore.getSecret(userKeyStoreId("8f55fa")))
    }

    @Test
    fun newerCloudDoorStateOverridesOlderLanStatusCache() = runTest {
        val local = FakeLocalApi(
            statusResult = LocalCallResult.Success(LocalStatusDto(doorState = "closed", rssi = -60, ssid = "LanWifi"))
        )
        val lanFlow = MutableStateFlow(
            mapOf(
                "8f55fa" to DiscoveredLanDevice(
                    deviceId = "8f55fa",
                    serviceName = "garage-8f55fa",
                    endpoint = LanEndpoint("192.168.1.120", 80),
                    firmwareVersion = "2.0.0-alpha.7"
                )
            )
        )
        val cloudFlow = MutableStateFlow<CloudSyncState>(
            CloudSyncState.Connected(
                listOf(
                    CloudDeviceSnapshot(
                        id = "8f55fa",
                        name = "Main Garage",
                        doorState = DoorState.CLOSED,
                        updatedAtSec = 900L,
                        lanUserKey = memberKey
                    )
                )
            )
        )
        val repo = GarageRepository(local, FakeCloudApi(), lanFlow, InMemorySecretStore(), clockEpochSec = { 1000L })

        repo.refreshLanStatus(testDevice)

        cloudFlow.value = CloudSyncState.Connected(
            listOf(
                CloudDeviceSnapshot(
                    id = "8f55fa",
                    name = "Main Garage",
                    doorState = DoorState.OPEN,
                    updatedAtSec = 1005L,
                    rssi = -70,
                    ssid = "CloudWifi",
                    lanUserKey = memberKey
                )
            )
        )

        val (_, devices) = repo.observeMergedDevices(cloudFlow).first()
        assertEquals(DoorState.OPEN, devices[0].doorState)
        assertEquals(-70, devices[0].rssi)
        assertEquals("CloudWifi", devices[0].ssid)
        assertEquals(1005L, devices[0].updatedAtSec)
    }

    @Test
    fun staleLanStatusIgnoredWhenDeviceLeavesLan() = runTest {
        val local = FakeLocalApi(
            statusResult = LocalCallResult.Success(LocalStatusDto(doorState = "closed", rssi = -60, ssid = "LanWifi"))
        )
        val lanFlow = MutableStateFlow(
            mapOf(
                "8f55fa" to DiscoveredLanDevice(
                    deviceId = "8f55fa",
                    serviceName = "garage-8f55fa",
                    endpoint = LanEndpoint("192.168.1.120", 80),
                    firmwareVersion = "2.0.0-alpha.7"
                )
            )
        )
        val cloudFlow = MutableStateFlow<CloudSyncState>(
            CloudSyncState.Connected(
                listOf(
                    CloudDeviceSnapshot(
                        id = "8f55fa",
                        name = "Main Garage",
                        doorState = DoorState.OPEN,
                        updatedAtSec = 900L,
                        lanUserKey = memberKey
                    )
                )
            )
        )
        val repo = GarageRepository(local, FakeCloudApi(), lanFlow, InMemorySecretStore(), clockEpochSec = { 1000L })

        repo.refreshLanStatus(testDevice)
        lanFlow.value = emptyMap()

        val (_, devices) = repo.observeMergedDevices(cloudFlow).first()
        assertEquals(DoorState.OPEN, devices[0].doorState)
    }

    @Test
    fun freshLanStatusOverridesOlderCloudStateWhileOnLan() = runTest {
        val local = FakeLocalApi(
            statusResult = LocalCallResult.Success(LocalStatusDto(doorState = "open", rssi = -55, ssid = "HomeGarage5G"))
        )
        val lanFlow = MutableStateFlow(
            mapOf(
                "8f55fa" to DiscoveredLanDevice(
                    deviceId = "8f55fa",
                    serviceName = "garage-8f55fa",
                    endpoint = LanEndpoint("192.168.1.120", 80),
                    firmwareVersion = "2.0.0-alpha.7"
                )
            )
        )
        val cloudFlow = MutableStateFlow<CloudSyncState>(
            CloudSyncState.Connected(
                listOf(
                    CloudDeviceSnapshot(
                        id = "8f55fa",
                        name = "Main Garage",
                        doorState = DoorState.CLOSED,
                        updatedAtSec = 900L,
                        lanUserKey = memberKey
                    )
                )
            )
        )
        val repo = GarageRepository(local, FakeCloudApi(), lanFlow, InMemorySecretStore(), clockEpochSec = { 1000L })

        repo.refreshLanStatus(testDevice)

        val (_, devices) = repo.observeMergedDevices(cloudFlow).first()
        assertEquals(DoorState.OPEN, devices[0].doorState)
        assertEquals(-55, devices[0].rssi)
        assertEquals("HomeGarage5G", devices[0].ssid)
        assertEquals(1000L, devices[0].updatedAtSec)
    }

    @Test
    fun hierarchicalAccessLevelsPropagateAndBlockNoneToggle() = runTest {
        val local = FakeLocalApi()
        val cloud = FakeCloudApi()
        assertTrue(DeviceAccessLevel.MANAGE_USERS.canOtaReboot)
        assertTrue(DeviceAccessLevel.MANAGE_USERS.canToggle)
        assertTrue(DeviceAccessLevel.OTA_REBOOT.canToggle)
        assertEquals(false, DeviceAccessLevel.OTA_REBOOT.canManageUsers)
        assertEquals(false, DeviceAccessLevel.TOGGLE.canOtaReboot)

        val cloudFlow = flowOf(
            CloudSyncState.Connected(
                listOf(
                    CloudDeviceSnapshot(
                        id = "8f55fa",
                        name = "Main Garage",
                        doorState = DoorState.CLOSED,
                        accessLevel = DeviceAccessLevel.NONE
                    )
                )
            )
        )
        val repo = GarageRepository(local, cloud, MutableStateFlow(emptyMap()), InMemorySecretStore())
        val (_, devices) = repo.observeMergedDevices(cloudFlow).first()
        assertEquals(DeviceAccessLevel.NONE, devices[0].accessLevel)

        val outcome = repo.toggleDoor(devices[0], allowCloudFallback = true)
        assertTrue(outcome is ToggleOutcome.Error)
        assertEquals(0, local.toggleCalls)
        assertEquals(0, cloud.sendCalls)
    }

    @Test
    fun hidesUngrantedLanDevicesWhenCloudConnected() = runTest {
        val store = InMemorySecretStore()
        // Even if a stale cached key existed for an ungranted door, cloud grants are authoritative.
        store.saveCloudSecret(userKeyStoreId("9cba9d"), memberKey)
        val lanFlow = MutableStateFlow(
            mapOf(
                "8f55fa" to DiscoveredLanDevice(
                    deviceId = "8f55fa",
                    serviceName = "garage-8f55fa",
                    endpoint = LanEndpoint("192.168.1.120", 80),
                    firmwareVersion = "2.1.0"
                ),
                "9cba9d" to DiscoveredLanDevice(
                    deviceId = "9cba9d",
                    serviceName = "garage-9cba9d",
                    endpoint = LanEndpoint("192.168.1.121", 80),
                    firmwareVersion = "2.1.0"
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
                        accessLevel = DeviceAccessLevel.TOGGLE,
                        lanUserKey = memberKey
                    )
                )
            )
        )

        val repo = GarageRepository(FakeLocalApi(), FakeCloudApi(), lanFlow, store)
        val (_, devices) = repo.observeMergedDevices(cloudFlow).first()
        assertEquals(listOf("8f55fa"), devices.map { it.id })
        assertTrue(devices[0].canUseLan)
    }

    @Test
    fun offlineModeShowsOnlyLanDevicesWithCachedUserKey() = runTest {
        val store = InMemorySecretStore()
        store.saveCloudSecret(userKeyStoreId("8f55fa"), memberKey)
        val lanFlow = MutableStateFlow(
            mapOf(
                "8f55fa" to DiscoveredLanDevice(
                    deviceId = "8f55fa",
                    serviceName = "garage-8f55fa",
                    endpoint = LanEndpoint("192.168.1.120", 80),
                    firmwareVersion = "2.1.0"
                ),
                "9cba9d" to DiscoveredLanDevice(
                    deviceId = "9cba9d",
                    serviceName = "garage-9cba9d",
                    endpoint = LanEndpoint("192.168.1.121", 80),
                    firmwareVersion = "2.1.0"
                )
            )
        )

        val repo = GarageRepository(FakeLocalApi(), FakeCloudApi(), lanFlow, store)

        val (_, offlineDevices) = repo.observeMergedDevices(flowOf(CloudSyncState.Error("offline"))).first()
        assertEquals(listOf("8f55fa"), offlineDevices.map { it.id })

        val (_, idleDevices) = repo.observeMergedDevices(flowOf(CloudSyncState.Idle)).first()
        assertEquals(listOf("8f55fa"), idleDevices.map { it.id })

        val (_, deniedDevices) = repo.observeMergedDevices(flowOf(CloudSyncState.PermissionDenied)).first()
        assertTrue(deniedDevices.isEmpty())
    }

    @Test
    fun triggerLocalRebootCallsLocalApi() = runTest {
        val local = FakeLocalApi()
        val repo = GarageRepository(local, FakeCloudApi(), MutableStateFlow(emptyMap()), InMemorySecretStore())

        val result = repo.triggerLocalReboot(LanEndpoint("192.168.1.120", 80), memberKey)
        assertTrue(result is LocalCallResult.Success)
        assertEquals(1, local.rebootCalls)
    }
}
