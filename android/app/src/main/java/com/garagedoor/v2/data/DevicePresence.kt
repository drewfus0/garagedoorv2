package com.garagedoor.v2.data

/**
 * Presence pings. The app writes `/devices/<id>/ping` (a slot of its own, so it never replaces or
 * delays a toggle in `command`) and the device answers on `/devices/<id>/pong`. Any new pong after our
 * ping counts as a reply, even one answering someone else's newer ping, so two viewers pinging at once
 * don't mark each other's device offline, and device/phone clock skew doesn't matter.
 *
 * Port of web/src/presence.ts; keep the two in sync. Not thread-safe: use from the main thread.
 */
class DevicePresence {
    enum class Source { PING, HEARTBEAT }

    data class Presence(val online: Boolean, val checking: Boolean, val source: Source)

    private data class Probe(
        val sentAtMs: Long,
        val baselinePongId: String?,
        var repliedAtMs: Long? = null,
        /** Outcome of the previous ping, shown while this one is still out (null: none). */
        val previousOnline: Boolean? = null
    )

    private val probes = mutableMapOf<String, Probe>()

    /** Records a ping sent at [nowMs]; [currentPongId] is the pong already in RTDB (the baseline). */
    fun noteSent(deviceId: String, currentPongId: String?, nowMs: Long) {
        val previous = probes[deviceId]
        val previousOnline = when {
            previous == null -> null
            previous.repliedAtMs != null -> true
            nowMs - previous.sentAtMs >= PING_TIMEOUT_MS -> false
            else -> previous.previousOnline
        }
        probes[deviceId] = Probe(nowMs, currentPongId, previousOnline = previousOnline)
    }

    /** Feeds the device's current pong id; true if it is the reply to the outstanding ping. */
    fun observe(deviceId: String, pongId: String?, nowMs: Long): Boolean {
        val probe = probes[deviceId] ?: return false
        if (probe.repliedAtMs != null || pongId.isNullOrEmpty() || pongId == probe.baselinePongId) return false
        probe.repliedAtMs = nowMs
        return true
    }

    fun isDue(deviceId: String, nowMs: Long): Boolean {
        val probe = probes[deviceId] ?: return true
        return nowMs - probe.sentAtMs >= PING_INTERVAL_MS
    }

    fun forget(deviceId: String) {
        probes.remove(deviceId)
    }

    fun clear() = probes.clear()

    /**
     * Presence from the latest ping, falling back to the heartbeat when no ping has been sent, or when
     * the device has never answered one ([everPonged] false: firmware older than the ping feature).
     */
    fun presence(deviceId: String, heartbeatOnline: Boolean, everPonged: Boolean, nowMs: Long): Presence {
        val probe = probes[deviceId]
        if (probe == null || !everPonged) return Presence(heartbeatOnline, false, Source.HEARTBEAT)
        if (probe.repliedAtMs != null) return Presence(true, false, Source.PING)
        if (nowMs - probe.sentAtMs < PING_TIMEOUT_MS) {
            probe.previousOnline?.let { return Presence(it, true, Source.PING) }
            return Presence(heartbeatOnline, true, Source.HEARTBEAT)
        }
        return Presence(false, false, Source.PING)
    }

    companion object {
        /** No new pong this long after a ping: the device is offline. */
        const val PING_TIMEOUT_MS = 10_000L
        /** How often to re-ping while the app is in the foreground. */
        const val PING_INTERVAL_MS = 60_000L
    }
}
