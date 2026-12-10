package com.garagedoor.v2.data

import com.garagedoor.v2.local.LanEndpoint

enum class DoorState {
    OPEN,
    CLOSED,
    UNKNOWN;

    companion object {
        fun fromWire(value: String?): DoorState = when (value?.lowercase()) {
            "open" -> OPEN
            "closed" -> CLOSED
            else -> UNKNOWN
        }
    }
}

enum class DeviceAction(val wireValue: String) {
    TOGGLE("toggle"),
    OTA_UPDATE("ota_update"),
    REBOOT("reboot")
}

enum class ControlRoute {
    LAN_DIRECT,
    CLOUD_FIREBASE
}

data class CloudDeviceSnapshot(
    val id: String,
    val name: String? = null,
    val firmwareVersion: String? = null,
    val ip: String? = null,
    val doorState: DoorState = DoorState.UNKNOWN,
    val updatedAtSec: Long? = null,
    val rssi: Int? = null,
    val lastAckStatus: String? = null,
    val lastAckAtSec: Long? = null,
    val localSecret: String? = null
)

data class GarageDevice(
    val id: String,
    val name: String,
    val doorState: DoorState,
    val firmwareVersion: String?,
    val lanEndpoint: LanEndpoint?,
    val ip: String?,
    val rssi: Int?,
    val updatedAtSec: Long?,
    val lastAckStatus: String?,
    val localSecret: String?,
    val sensorInverted: Boolean = false
) {
    val canUseLan: Boolean get() = lanEndpoint != null && !localSecret.isNullOrBlank()

    fun isOnline(nowEpochSec: Long = System.currentTimeMillis() / 1000L): Boolean {
        if (lanEndpoint != null) return true
        val ts = updatedAtSec ?: return false
        return (nowEpochSec - ts) <= 600L
    }
}

sealed class ToggleOutcome {
    data class Success(val route: ControlRoute) : ToggleOutcome()
    data class Cooldown(val remainingMs: Long) : ToggleOutcome()
    data class Error(val message: String) : ToggleOutcome()
}

sealed class CloudSyncState {
    data object Idle : CloudSyncState()
    data object Loading : CloudSyncState()
    data class Connected(val devices: List<CloudDeviceSnapshot>) : CloudSyncState()
    data object PermissionDenied : CloudSyncState()
    data class Error(val message: String) : CloudSyncState()
}
