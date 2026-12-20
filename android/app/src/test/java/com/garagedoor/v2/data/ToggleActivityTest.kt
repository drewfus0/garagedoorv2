package com.garagedoor.v2.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToggleActivityTest {
    private val me = "uid-me"
    private val other = "uid-anna"

    private fun device(
        ackStatus: String? = null,
        ackId: String? = null,
        ackAtSec: Long? = null,
        commandId: String? = null,
        commandBy: String? = null,
        local: LocalToggleRecord? = null,
        last: LastToggleRecord? = null
    ) = GarageDevice(
        id = "9cba9d",
        name = "Garage",
        doorState = DoorState.CLOSED,
        firmwareVersion = null,
        lanEndpoint = null,
        ip = null,
        rssi = null,
        updatedAtSec = null,
        lastAckStatus = ackStatus,
        lastAckAtSec = ackAtSec,
        lastAckId = ackId,
        lastCommandId = commandId,
        lastCommandBy = commandBy,
        localToggle = local,
        lastToggle = last
    )

    @Test
    fun cloudToggleByMeOrSomeoneElse() {
        val mine = ToggleActivity.latest(device("executed", "c1", 1000, "c1", me), me, null)!!
        assertEquals(ToggleSource.YOU_CLOUD, mine.source)
        assertEquals("Toggled by you", mine.label)

        val theirs = ToggleActivity.latest(device("executed", "c1", 1000, "c1", other), me, null, mapOf(other to "Anna"))!!
        assertEquals(ToggleSource.OTHER_USER, theirs.source)
        assertEquals("Toggled by Anna", theirs.label)

        val unnamed = ToggleActivity.latest(device("executed", "c1", 1000, "c1", other), me, null)!!
        assertEquals("Toggled by another user", unnamed.label)
    }

    @Test
    fun senderUnknownWhenCommandNodeHoldsANewerCommand() {
        val e = ToggleActivity.latest(device("executed", "c1", 1000, "c2", me), me, null)!!
        assertEquals(ToggleSource.OTHER_USER, e.source)
    }

    @Test
    fun ignoresCooldownAndOtherAckStatuses() {
        for (status in listOf("cooldown", "ignored_stale", "ota_scheduled", "rebooting", null)) {
            assertNull(status, ToggleActivity.latest(device(status, "c1", 1000, "c1", me), me, null))
        }
        assertNull(ToggleActivity.latest(device(local = LocalToggleRecord("cooldown", "192.168.1.5", 1000)), me, null))
    }

    @Test
    fun lanToggleIsMineOnlyNearMyOwnLanToggle() {
        val lt = LocalToggleRecord("executed", "192.168.1.124", 1000)
        val mine = ToggleActivity.latest(device(local = lt), me, ownLanToggleAtMs = 1_000_800L)!!
        assertEquals(ToggleSource.YOU_LOCAL, mine.source)
        assertEquals("Toggled by you (local)", mine.label)

        val someone = ToggleActivity.latest(device(local = lt), me, ownLanToggleAtMs = 990_000L)!!
        assertEquals(ToggleSource.LOCAL, someone.source)
        assertEquals("Toggled locally (192.168.1.124)", someone.label)
    }

    @Test
    fun picksTheMostRecentOfCloudAndLan() {
        val d = device("executed", "c1", 1000, "c1", other, LocalToggleRecord("executed", "192.168.1.9", 1005))
        assertEquals(ToggleSource.LOCAL, ToggleActivity.latest(d, me, null)!!.source)
        val d2 = device("executed", "c1", 1010, "c1", other, LocalToggleRecord("executed", "192.168.1.9", 1005))
        assertEquals(ToggleSource.OTHER_USER, ToggleActivity.latest(d2, me, null)!!.source)
    }

    @Test
    fun freshnessUsesTheEventTime() {
        val e = ToggleEvent("k", atSec = 1000, source = ToggleSource.LOCAL)
        assertTrue(ToggleActivity.isFresh(e, nowMs = 1_010_000L))
        assertFalse(ToggleActivity.isFresh(e, nowMs = 1_016_000L))
    }

    @Test
    fun lastToggleSummaryPrefersTheDeviceRecord() {
        val names = mapOf(other to "Anna")
        val d = device("executed", "c1", 2000, "c1", me, last = LastToggleRecord(1000, "lan", other, "192.168.1.9"))
        assertEquals(ToggleActivity.LastToggleSummary(1000, "Anna", "LAN"), ToggleActivity.lastToggleSummary(d, me, names))
        val mine = device(last = LastToggleRecord(3000, "cloud", me))
        assertEquals(ToggleActivity.LastToggleSummary(3000, "you", "app"), ToggleActivity.lastToggleSummary(mine, me))
    }

    @Test
    fun lastToggleSummaryFallsBackOnOlderFirmware() {
        val d = device("executed", "c1", 2000, "c1", me, LocalToggleRecord("executed", "192.168.1.9", 1500))
        assertEquals(ToggleActivity.LastToggleSummary(2000, "you", "app"), ToggleActivity.lastToggleSummary(d, me))
        assertNull(ToggleActivity.lastToggleSummary(device(), me))
        assertNull(ToggleActivity.lastToggleSummary(device("lan_rechecked", "c2", 9), me))
    }
}
