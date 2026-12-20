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
    REBOOT("reboot"),
    /** Asks the device to re-check every per-user LAN key now (sent after someone's access is reduced). */
    LAN_RECHECK("lan_recheck")
}

enum class ControlRoute {
    LAN_DIRECT,
    CLOUD_FIREBASE
}

enum class DeviceAccessLevel(val wireValue: String?, val label: String) {
    NONE(null, "None"),
    TOGGLE("toggle", "Toggle"),
    OTA_REBOOT("ota_reboot", "OTA / Reboot"),
    MANAGE_USERS("manage_users", "Manage Users");

    val canView: Boolean get() = this != NONE
    val canToggle: Boolean get() = ordinal >= TOGGLE.ordinal
    val canOtaReboot: Boolean get() = ordinal >= OTA_REBOOT.ordinal
    val canManageUsers: Boolean get() = this == MANAGE_USERS

    companion object {
        fun fromWire(value: String?): DeviceAccessLevel = when (value) {
            "toggle" -> TOGGLE
            "ota_reboot" -> OTA_REBOOT
            "manage_users" -> MANAGE_USERS
            else -> NONE
        }
    }
}

enum class UserRole(val wireValue: String) {
    ADMIN("admin"),
    MEMBER("member")
}

data class UserAccessRecord(
    val uid: String,
    val role: UserRole,
    val email: String = "",
    val displayName: String = "",
    val addedAtMs: Long? = null,
    val addedBy: String? = null,
    val devices: Map<String, DeviceAccessLevel> = emptyMap()
) {
    val isAdmin: Boolean get() = role == UserRole.ADMIN
    val canManageAnyUsers: Boolean get() = isAdmin || devices.values.any { it.canManageUsers }
}

data class DeviceDirectoryEntry(
    val id: String,
    val name: String
)

data class AccessRequestRecord(
    val uid: String,
    val email: String,
    val displayName: String,
    val requestedDeviceId: String? = null,
    val requestedLevel: DeviceAccessLevel? = null,
    val note: String? = null,
    val requestedAtMs: Long? = null
)

sealed class SelfAccessState {
    data object Loading : SelfAccessState()
    data class NotAllowlisted(val pendingRequest: AccessRequestRecord? = null) : SelfAccessState()
    data class Allowed(val access: UserAccessRecord) : SelfAccessState()
    data class Error(val message: String) : SelfAccessState()
}

/** `/devices/{id}/localToggle`: the latest toggle the device received over its LAN API. */
data class LocalToggleRecord(
    val status: String,
    val from: String,
    val atSec: Long
)

/** `/devices/{id}/lastToggle`: the latest relay pulse that really happened, from either path. */
data class LastToggleRecord(
    val atSec: Long,
    /** "cloud" or "lan". */
    val source: String,
    val uid: String? = null,
    val from: String? = null
)

data class CloudDeviceSnapshot(
    val id: String,
    val name: String? = null,
    val firmwareVersion: String? = null,
    /** OTA channel from meta/board; absent on current firmware (all lolin_d32_pro). */
    val board: String? = null,
    val ip: String? = null,
    val doorState: DoorState = DoorState.UNKNOWN,
    val updatedAtSec: Long? = null,
    val rssi: Int? = null,
    val ssid: String? = null,
    val lastAckStatus: String? = null,
    val lastAckAtSec: Long? = null,
    val lastAckId: String? = null,
    val lastCommandId: String? = null,
    val lastCommandBy: String? = null,
    val localToggle: LocalToggleRecord? = null,
    val lastToggle: LastToggleRecord? = null,
    /** `/devices/{id}/ping/id`: the latest presence ping from any viewer (see DevicePresence). */
    val pingId: String? = null,
    /** `/devices/{id}/pong/id`: the device's answer to the latest presence ping. */
    val pongId: String? = null,
    /** This user's per-device LAN key from /devices/<id>/lanKeys/<uid>, encoded by [com.garagedoor.v2.local.LanCredential]. */
    val lanUserKey: String? = null,
    val accessLevel: DeviceAccessLevel = DeviceAccessLevel.MANAGE_USERS
)

data class GarageDevice(
    val id: String,
    val name: String,
    val doorState: DoorState,
    val firmwareVersion: String?,
    val lanEndpoint: LanEndpoint?,
    /** OTA channel; null means FirmwareVersions.DEFAULT_OTA_BOARD. */
    val board: String? = null,
    val ip: String?,
    val rssi: Int?,
    val ssid: String? = null,
    val updatedAtSec: Long?,
    val lastAckStatus: String?,
    /** This user's own LAN key (LAN API v2), encoded by [com.garagedoor.v2.local.LanCredential]. */
    val lanUserKey: String? = null,
    val sensorInverted: Boolean = false,
    val accessLevel: DeviceAccessLevel = DeviceAccessLevel.MANAGE_USERS,
    val lastAckAtSec: Long? = null,
    val lastAckId: String? = null,
    val lastCommandId: String? = null,
    val lastCommandBy: String? = null,
    val localToggle: LocalToggleRecord? = null,
    val lastToggle: LastToggleRecord? = null,
    val pingId: String? = null,
    val pongId: String? = null,
    /** Known to Firebase (not only seen on the LAN), so it can be pinged. */
    val inCloud: Boolean = false
) {
    /** What LAN requests are signed with: the user's own key, once the device issued one. */
    val lanCredential: String? get() = lanUserKey?.takeIf { it.isNotBlank() }

    val canUseLan: Boolean get() = lanEndpoint != null && lanCredential != null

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

    /** The LAN toggle was sent but never confirmed; the door may have moved. Never auto-retried. */
    data class Unconfirmed(val message: String) : ToggleOutcome()
}

sealed class CloudSyncState {
    data object Idle : CloudSyncState()
    data object Loading : CloudSyncState()
    data class Connected(val devices: List<CloudDeviceSnapshot>) : CloudSyncState()
    data object PermissionDenied : CloudSyncState()
    data class Error(val message: String) : CloudSyncState()
}
