package com.garagedoor.v2.data

/**
 * Decides which devices need a new localSecret after a user's access changes.
 * Mirrors `secretHolderDeviceIds` / `devicesNeedingSecretRotation` in web/src/users.ts and the
 * `localSecret` read rule in firebase/database.rules.json.
 */
object SecretRotation {

    /** Devices whose localSecret this user can read: every device for admins, else ota_reboot+ grants. */
    fun secretHolderDeviceIds(user: UserAccessRecord?, allDeviceIds: Collection<String>): Set<String> {
        if (user == null) return emptySet()
        if (user.isAdmin) return allDeviceIds.toSet()
        return user.devices.filterValues { it.canOtaReboot }.keys
    }

    /** Devices the user could read the secret of before the change but not after it, sorted. */
    fun devicesNeedingRotation(
        before: UserAccessRecord?,
        after: UserAccessRecord?,
        allDeviceIds: Collection<String>
    ): List<String> {
        val had = secretHolderDeviceIds(before, allDeviceIds)
        val has = secretHolderDeviceIds(after, allDeviceIds)
        return (had - has).sorted()
    }

    /** The user's effective level on one device for LAN keys: admins rank above every grant. */
    fun lanRank(user: UserAccessRecord?, deviceId: String): Int = when {
        user == null -> 0
        user.isAdmin -> DeviceAccessLevel.entries.size
        else -> (user.devices[deviceId] ?: DeviceAccessLevel.NONE).ordinal
    }

    /**
     * Devices where the user's level went down (including to no access, or losing admin), sorted.
     * Each gets a lan_recheck command so the device revokes or downgrades that user's LAN key now.
     * Mirrors `devicesNeedingLanRecheck` in web/src/users.ts.
     */
    fun devicesNeedingLanRecheck(
        before: UserAccessRecord?,
        after: UserAccessRecord?,
        allDeviceIds: Collection<String>
    ): List<String> {
        if (before == null) return emptyList()
        val candidates = allDeviceIds.toSet() + before.devices.keys
        return candidates.filter { lanRank(after, it) < lanRank(before, it) }.sorted()
    }

    /**
     * Applies a user-management grant edit. [removeOnNone] matches the data source: upserts remove a
     * device on NONE, while approving a request skips NONE entries.
     */
    fun applyGrants(
        devices: Map<String, DeviceAccessLevel>,
        grants: Map<String, DeviceAccessLevel>,
        removeOnNone: Boolean
    ): Map<String, DeviceAccessLevel> {
        val next = devices.toMutableMap()
        for ((deviceId, level) in grants) {
            if (level == DeviceAccessLevel.NONE) {
                if (removeOnNone) next.remove(deviceId)
            } else {
                next[deviceId] = level
            }
        }
        return next
    }

    /** The record as it will look after an upsert/approve with [role] and [grants]. */
    fun afterGrantEdit(
        existing: UserAccessRecord,
        role: UserRole,
        grants: Map<String, DeviceAccessLevel>,
        removeOnNone: Boolean
    ): UserAccessRecord =
        if (role == UserRole.ADMIN) {
            existing.copy(role = UserRole.ADMIN)
        } else {
            // Member edits never demote an existing admin; only device grants change.
            existing.copy(devices = applyGrants(existing.devices, grants, removeOnNone))
        }
}
