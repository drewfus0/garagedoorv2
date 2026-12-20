package com.garagedoor.v2.data

import com.garagedoor.v2.data.DevicePresence.Companion.PING_INTERVAL_MS
import com.garagedoor.v2.data.DevicePresence.Companion.PING_TIMEOUT_MS
import com.garagedoor.v2.data.DevicePresence.Presence
import com.garagedoor.v2.data.DevicePresence.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Mirrors web/tests/presence.test.ts. */
class DevicePresenceTest {
    @Test
    fun noPingYetHeartbeatDecides() {
        val p = DevicePresence()
        assertEquals(Presence(true, false, Source.HEARTBEAT), p.presence("d", true, true, 0))
        assertTrue(p.isDue("d", 0))
    }

    @Test
    fun anyNewPongAfterThePingMarksOnline() {
        val p = DevicePresence()
        p.noteSent("d", "old", 1_000)
        assertTrue(p.presence("d", false, true, 2_000).checking)
        assertFalse("baseline pong is not a reply", p.observe("d", "old", 2_000))
        assertTrue("a pong for someone else's ping counts", p.observe("d", "other", 3_000))
        assertEquals(Presence(true, false, Source.PING), p.presence("d", false, true, 3_000))
    }

    @Test
    fun noReplyWithinTimeoutIsOfflineEvenWithFreshHeartbeat() {
        val p = DevicePresence()
        p.noteSent("d", "old", 0)
        assertEquals(Presence(false, false, Source.PING), p.presence("d", true, true, PING_TIMEOUT_MS))
        assertTrue("a late reply still counts", p.observe("d", "new", PING_TIMEOUT_MS + 5_000))
        assertTrue(p.presence("d", false, true, PING_TIMEOUT_MS + 5_000).online)
    }

    @Test
    fun firstPongEverIsAReply() {
        val p = DevicePresence()
        p.noteSent("d", null, 0)
        assertTrue(p.observe("d", "first", 100))
    }

    @Test
    fun firmwareThatNeverPongedFallsBackToHeartbeat() {
        val p = DevicePresence()
        p.noteSent("d", null, 0)
        assertEquals(Presence(true, false, Source.HEARTBEAT), p.presence("d", true, false, PING_TIMEOUT_MS * 3))
    }

    @Test
    fun previousOutcomeIsKeptWhileReping() {
        val p = DevicePresence()
        p.noteSent("d", "a", 0)
        p.observe("d", "b", 500)
        assertFalse(p.isDue("d", PING_INTERVAL_MS - 1))
        assertTrue(p.isDue("d", PING_INTERVAL_MS))
        p.noteSent("d", "b", PING_INTERVAL_MS)
        assertEquals(Presence(true, true, Source.PING), p.presence("d", false, true, PING_INTERVAL_MS + 100))
        p.noteSent("d", "b", PING_INTERVAL_MS + PING_TIMEOUT_MS + 1)
        assertFalse(p.presence("d", true, true, PING_INTERVAL_MS + PING_TIMEOUT_MS + 2).online)
    }
}
