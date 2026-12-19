package com.garagedoor.v2.data

import org.junit.Assert.assertEquals
import org.junit.Test

class AccessChangeTest {
    private val all = listOf("a", "b", "c")

    private fun member(vararg grants: Pair<String, DeviceAccessLevel>) =
        UserAccessRecord(uid = "u1", role = UserRole.MEMBER, devices = mapOf(*grants))

    @Test
    fun `approve skips NONE while upsert removes on NONE`() {
        val existing = member("a" to DeviceAccessLevel.OTA_REBOOT)
        val grants = mapOf("a" to DeviceAccessLevel.NONE)
        val approved = AccessChange.afterGrantEdit(existing, UserRole.MEMBER, grants, removeOnNone = false)
        val upserted = AccessChange.afterGrantEdit(existing, UserRole.MEMBER, grants, removeOnNone = true)
        assertEquals(emptyList<String>(), AccessChange.devicesNeedingLanRecheck(existing, approved, all))
        assertEquals(listOf("a"), AccessChange.devicesNeedingLanRecheck(existing, upserted, all))
    }

    @Test
    fun `lan recheck goes to devices where the level dropped, not where it rose`() {
        val before = member("a" to DeviceAccessLevel.OTA_REBOOT, "b" to DeviceAccessLevel.TOGGLE)
        val after = member("a" to DeviceAccessLevel.TOGGLE, "b" to DeviceAccessLevel.MANAGE_USERS)
        assertEquals(listOf("a"), AccessChange.devicesNeedingLanRecheck(before, after, all))
    }

    @Test
    fun `lan recheck covers toggle-only members, removals, and admin demotions`() {
        val toggleOnly = member("b" to DeviceAccessLevel.TOGGLE)
        assertEquals(listOf("b"), AccessChange.devicesNeedingLanRecheck(toggleOnly, null, all))
        assertEquals(listOf("b"), AccessChange.devicesNeedingLanRecheck(toggleOnly, member(), all))

        val admin = UserAccessRecord(uid = "u1", role = UserRole.ADMIN, devices = mapOf("a" to DeviceAccessLevel.MANAGE_USERS))
        val demoted = admin.copy(role = UserRole.MEMBER)
        // Admin outranks manage_users, so even the device they still manage is re-checked.
        assertEquals(listOf("a", "b", "c"), AccessChange.devicesNeedingLanRecheck(admin, demoted, all))
        assertEquals(emptyList<String>(), AccessChange.devicesNeedingLanRecheck(null, admin, all))
        assertEquals(emptyList<String>(), AccessChange.devicesNeedingLanRecheck(demoted, admin, all))
    }
}
