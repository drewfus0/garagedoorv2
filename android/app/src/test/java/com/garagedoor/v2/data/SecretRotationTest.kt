package com.garagedoor.v2.data

import org.junit.Assert.assertEquals
import org.junit.Test

class SecretRotationTest {
    private val all = listOf("a", "b", "c")

    private fun member(vararg grants: Pair<String, DeviceAccessLevel>) =
        UserAccessRecord(uid = "u1", role = UserRole.MEMBER, devices = mapOf(*grants))

    @Test
    fun `removing an ota_reboot member rotates only their secret-holding devices`() {
        val before = member("a" to DeviceAccessLevel.OTA_REBOOT, "b" to DeviceAccessLevel.TOGGLE)
        assertEquals(listOf("a"), SecretRotation.devicesNeedingRotation(before, null, all))
    }

    @Test
    fun `lowering manage_users to toggle rotates, raising does not`() {
        val before = member("a" to DeviceAccessLevel.MANAGE_USERS)
        val lowered = before.copy(devices = mapOf("a" to DeviceAccessLevel.TOGGLE))
        assertEquals(listOf("a"), SecretRotation.devicesNeedingRotation(before, lowered, all))
        assertEquals(emptyList<String>(), SecretRotation.devicesNeedingRotation(lowered, before, all))
    }

    @Test
    fun `toggle-only members never trigger rotation`() {
        val before = member("a" to DeviceAccessLevel.TOGGLE, "b" to DeviceAccessLevel.TOGGLE)
        assertEquals(emptyList<String>(), SecretRotation.devicesNeedingRotation(before, null, all))
    }

    @Test
    fun `demoting an admin rotates every device except their remaining ota grants`() {
        val admin = UserAccessRecord(
            uid = "u1",
            role = UserRole.ADMIN,
            devices = mapOf("b" to DeviceAccessLevel.OTA_REBOOT)
        )
        val demoted = admin.copy(role = UserRole.MEMBER)
        assertEquals(listOf("a", "c"), SecretRotation.devicesNeedingRotation(admin, demoted, all))
    }

    @Test
    fun `approve skips NONE while upsert removes on NONE`() {
        val existing = member("a" to DeviceAccessLevel.OTA_REBOOT)
        val grants = mapOf("a" to DeviceAccessLevel.NONE)
        val approved = SecretRotation.afterGrantEdit(existing, UserRole.MEMBER, grants, removeOnNone = false)
        val upserted = SecretRotation.afterGrantEdit(existing, UserRole.MEMBER, grants, removeOnNone = true)
        assertEquals(emptyList<String>(), SecretRotation.devicesNeedingRotation(existing, approved, all))
        assertEquals(listOf("a"), SecretRotation.devicesNeedingRotation(existing, upserted, all))
    }

    @Test
    fun `lan recheck goes to devices where the level dropped, not where it rose`() {
        val before = member("a" to DeviceAccessLevel.OTA_REBOOT, "b" to DeviceAccessLevel.TOGGLE)
        val after = member("a" to DeviceAccessLevel.TOGGLE, "b" to DeviceAccessLevel.MANAGE_USERS)
        assertEquals(listOf("a"), SecretRotation.devicesNeedingLanRecheck(before, after, all))
    }

    @Test
    fun `lan recheck covers toggle-only members, removals, and admin demotions`() {
        val toggleOnly = member("b" to DeviceAccessLevel.TOGGLE)
        assertEquals(listOf("b"), SecretRotation.devicesNeedingLanRecheck(toggleOnly, null, all))
        assertEquals(listOf("b"), SecretRotation.devicesNeedingLanRecheck(toggleOnly, member(), all))

        val admin = UserAccessRecord(uid = "u1", role = UserRole.ADMIN, devices = mapOf("a" to DeviceAccessLevel.MANAGE_USERS))
        val demoted = admin.copy(role = UserRole.MEMBER)
        // Admin outranks manage_users, so even the device they still manage is re-checked.
        assertEquals(listOf("a", "b", "c"), SecretRotation.devicesNeedingLanRecheck(admin, demoted, all))
        assertEquals(emptyList<String>(), SecretRotation.devicesNeedingLanRecheck(null, admin, all))
        assertEquals(emptyList<String>(), SecretRotation.devicesNeedingLanRecheck(demoted, admin, all))
    }
}
