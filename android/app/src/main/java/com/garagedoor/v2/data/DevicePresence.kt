package com.garagedoor.v2.data

/**
 * Presence pings, shared by everyone watching a device. An app writes `/devices/<id>/ping` (a slot of
 * its own, so it never replaces or delays a toggle in `command`) and the device answers on `/pong`.
 *
 * Suppression: every viewer sees every ping and pong. Any new one resets each viewer's timer to
 * [PING_INTERVAL_MS] plus a random 0..[PING_JITTER_MS], so whoever's timer runs out first pings for
 * everyone and the rest just listen: about one ping per interval however many people are watching.
 * Someone else's unanswered ping marks the device offline for every viewer, with no ping of their own.
 *
 * Port of web/src/presence.ts; keep the two in sync. Not thread-safe: use from the main thread.
 *
 * @param random returns [0, 1); injectable for tests.
 */
class DevicePresence(private val random: () -> Double = Math::random) {
    enum class Source { PING, HEARTBEAT }

    data class Presence(val online: Boolean, val checking: Boolean, val source: Source)

    private class Probe(val sentAtMs: Long, var repliedAtMs: Long? = null)

    private class Track {
        /** Ids already seen, so a snapshot repeating them isn't a new ping or pong. */
        var seenPingId: String? = null
        var seenPongId: String? = null
        /** The first snapshot is history from before this session: recorded, not acted on. */
        var primed = false
        var probe: Probe? = null
        /** Outcome of the previous probe, shown while the current one is still out. */
        var previousOnline: Boolean? = null
        var nextDueAtMs = 0L // a newly seen device is pinged right away
    }

    private val devices = mutableMapOf<String, Track>()

    private fun track(deviceId: String) = devices.getOrPut(deviceId) { Track() }

    private fun outcome(probe: Probe?, nowMs: Long): Boolean? = when {
        probe == null -> null
        probe.repliedAtMs != null -> true
        nowMs - probe.sentAtMs >= PING_TIMEOUT_MS -> false
        else -> null
    }

    private fun resetTimer(t: Track, nowMs: Long) {
        t.nextDueAtMs = nowMs + PING_INTERVAL_MS + (random() * PING_JITTER_MS).toLong()
    }

    private fun startProbe(t: Track, nowMs: Long) {
        t.previousOnline = outcome(t.probe, nowMs) ?: t.previousOnline
        t.probe = Probe(nowMs)
        resetTimer(t, nowMs)
    }

    /**
     * Feeds the device's current ping and pong ids (from every RTDB update). The first call per device
     * only records them. After that, a new ping id (someone else's, or ours echoing back) starts or
     * joins a probe, and a new pong id answers it. Either one resets this viewer's timer.
     */
    fun observe(deviceId: String, pingId: String?, pongId: String?, nowMs: Long) {
        val t = track(deviceId)
        if (!t.primed) {
            t.primed = true
            t.seenPingId = pingId
            t.seenPongId = pongId
            return
        }
        if (!pingId.isNullOrEmpty() && pingId != t.seenPingId) {
            t.seenPingId = pingId
            val p = t.probe
            val ownOutstanding = p != null && p.repliedAtMs == null && nowMs - p.sentAtMs < PING_TIMEOUT_MS
            if (!ownOutstanding) startProbe(t, nowMs)
        }
        if (!pongId.isNullOrEmpty() && pongId != t.seenPongId) {
            t.seenPongId = pongId
            val p = t.probe
            if (p == null || p.repliedAtMs != null) {
                // A pong with no ping we saw: still proof of life.
                t.previousOnline = outcome(p, nowMs) ?: t.previousOnline
                t.probe = Probe(nowMs, repliedAtMs = nowMs)
            } else {
                p.repliedAtMs = nowMs
            }
            resetTimer(t, nowMs)
        }
    }

    /** Records our own ping, written at [nowMs] with id [pingId]. */
    fun noteSent(deviceId: String, pingId: String, nowMs: Long) {
        val t = track(deviceId)
        t.primed = true
        t.seenPingId = pingId
        startProbe(t, nowMs)
    }

    /** Whether this viewer should ping now: nobody pinged or answered within its randomized interval. */
    fun isDue(deviceId: String, nowMs: Long): Boolean = nowMs >= track(deviceId).nextDueAtMs

    /** Our ping failed to send: undo it so the heartbeat decides, and retry after a full interval. */
    fun forget(deviceId: String, nowMs: Long) {
        val t = track(deviceId)
        t.probe = null
        t.previousOnline = null
        resetTimer(t, nowMs)
    }

    fun clear() = devices.clear()

    /**
     * Presence from the latest probe (ours or anyone's), falling back to the heartbeat when there is
     * none yet, or when the device has never answered a ping ([everPonged] false: older firmware).
     */
    fun presence(deviceId: String, heartbeatOnline: Boolean, everPonged: Boolean, nowMs: Long): Presence {
        val t = devices[deviceId]
        val probe = t?.probe
        if (t == null || probe == null || !everPonged) return Presence(heartbeatOnline, false, Source.HEARTBEAT)
        outcome(probe, nowMs)?.let { return Presence(it, false, Source.PING) }
        t.previousOnline?.let { return Presence(it, true, Source.PING) }
        return Presence(heartbeatOnline, true, Source.HEARTBEAT)
    }

    companion object {
        /** No new pong this long after a ping: the device is offline. */
        const val PING_TIMEOUT_MS = 10_000L
        /** Base time between pings for a device, shared by all its viewers. */
        const val PING_INTERVAL_MS = 60_000L
        /** Random extra wait on top of the interval, so viewers' timers don't fire together. */
        const val PING_JITTER_MS = 20_000L
    }
}
