package com.garagedoor.v2.data

import com.garagedoor.v2.data.DevicePresence.Companion.PING_INTERVAL_MS
import com.garagedoor.v2.data.DevicePresence.Companion.PING_JITTER_MS
import com.garagedoor.v2.data.DevicePresence.Companion.PING_TIMEOUT_MS
import com.garagedoor.v2.data.DevicePresence.Presence
import com.garagedoor.v2.data.DevicePresence.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Mirrors web/tests/presence.test.ts. */
class DevicePresenceTest {
    private fun fixed(r: Double) = DevicePresence { r }

    @Test
    fun newDeviceIsDueAtOnceAndHeartbeatDecides() {
        val t = fixed(0.0)
        assertTrue(t.isDue("d", 0))
        assertEquals(Presence(true, false, Source.HEARTBEAT), t.presence("d", true, true, 0))
    }

    @Test
    fun firstSnapshotIsHistory() {
        val t = fixed(0.0)
        t.observe("d", "old-ping", "old-pong", 0)
        assertTrue(t.isDue("d", 0))
        assertEquals(Source.HEARTBEAT, t.presence("d", false, true, 0).source)
    }

    @Test
    fun ourPingAnsweredOrTimedOut() {
        val t = fixed(0.0)
        t.observe("d", "p0", "q0", 0)
        t.noteSent("d", "mine", 1_000)
        t.observe("d", "mine", "q0", 1_200)
        assertTrue(t.presence("d", false, true, 2_000).checking)
        t.observe("d", "mine", "q1", 2_000)
        assertEquals(Presence(true, false, Source.PING), t.presence("d", false, true, 2_000))

        val u = fixed(0.0)
        u.observe("d", "p0", "q0", 0)
        u.noteSent("d", "mine", 0)
        assertEquals(Presence(false, false, Source.PING), u.presence("d", true, true, PING_TIMEOUT_MS))
        u.observe("d", "mine", "late", PING_TIMEOUT_MS + 3_000)
        assertTrue(u.presence("d", false, true, PING_TIMEOUT_MS + 3_000).online)
    }

    @Test
    fun someoneElsesPingAndPongSuppressOurs() {
        val t = fixed(0.5)
        t.observe("d", "p0", "q0", 0)
        t.observe("d", "theirs", "q0", 5_000)
        assertFalse(t.isDue("d", 5_000))
        assertTrue(t.presence("d", false, true, 6_000).checking)
        t.observe("d", "theirs", "q1", 6_000)
        assertTrue(t.presence("d", false, true, 6_000).online)
        val due = 6_000 + PING_INTERVAL_MS + PING_JITTER_MS / 2
        assertFalse(t.isDue("d", due - 1))
        assertTrue(t.isDue("d", due))
    }

    @Test
    fun someoneElsesUnansweredPingMeansOfflineWithoutOurOwn() {
        val t = fixed(0.0)
        t.observe("d", "p0", "q0", 0)
        t.observe("d", "theirs", "q0", 1_000)
        assertEquals(Presence(false, false, Source.PING), t.presence("d", true, true, 1_000 + PING_TIMEOUT_MS))
        assertFalse(t.isDue("d", 1_000 + PING_TIMEOUT_MS))
    }

    @Test
    fun jitterSpreadsViewers() {
        val early = fixed(0.0)
        val late = fixed(0.99)
        for (t in listOf(early, late)) {
            t.observe("d", "p0", "q0", 0)
            t.noteSent("d", "x", 0)
        }
        assertTrue(early.isDue("d", PING_INTERVAL_MS))
        assertFalse(late.isDue("d", PING_INTERVAL_MS))
    }

    @Test
    fun firmwareThatNeverPongedFallsBackToHeartbeat() {
        val t = fixed(0.0)
        t.observe("d", null, null, 0)
        t.noteSent("d", "x", 0)
        assertEquals(Presence(true, false, Source.HEARTBEAT), t.presence("d", true, false, PING_TIMEOUT_MS * 3))
    }

    @Test
    fun previousOutcomeShownWhileNewProbeIsOut() {
        val t = fixed(0.0)
        t.observe("d", "p0", "q0", 0)
        t.noteSent("d", "a", 0)
        t.observe("d", "a", "q1", 500)
        t.noteSent("d", "b", PING_INTERVAL_MS)
        assertEquals(Presence(true, true, Source.PING), t.presence("d", false, true, PING_INTERVAL_MS + 100))
    }

    @Test
    fun failedSendFallsBackAndWaitsAFullInterval() {
        val t = fixed(0.0)
        t.noteSent("d", "a", 0)
        t.forget("d", 0)
        assertEquals(Source.HEARTBEAT, t.presence("d", true, true, PING_TIMEOUT_MS).source)
        assertFalse(t.isDue("d", PING_INTERVAL_MS - 1))
    }
}
