package com.garagedoor.v2.data

import kotlin.math.abs

/** Who triggered the most recent successful toggle of a door. */
enum class ToggleSource {
    /** This user, through Firebase (`command.requestedBy` is this uid). */
    YOU_CLOUD,
    /** This phone, over the LAN API. */
    YOU_LOCAL,
    /** Another signed-in user, through Firebase. */
    OTHER_USER,
    /** Someone on the LAN (another phone, the device's own setup page, or a script). */
    LOCAL
}

/**
 * @param key identifies the event, so the UI shows each one once.
 * @param detail the other user's name (when the viewer may see it) or the LAN requester's IP.
 */
data class ToggleEvent(
    val key: String,
    val atSec: Long,
    val source: ToggleSource,
    val detail: String? = null
) {
    val label: String
        get() = when (source) {
            ToggleSource.YOU_CLOUD -> "Toggled by you"
            ToggleSource.YOU_LOCAL -> "Toggled by you (local)"
            ToggleSource.OTHER_USER -> "Toggled by ${detail ?: "another user"}"
            ToggleSource.LOCAL -> "Toggled locally" + (detail?.let { " ($it)" } ?: "")
        }
}

object ToggleActivity {
    /** How long the status stays visible after a toggle. */
    const val SHOW_MS = 3_000L

    /** Events older than this (by the device's NTP clock) are history, not "just now". */
    const val FRESH_WINDOW_SEC = 15L

    /** A LAN toggle within this long of this phone's own successful LAN toggle is ours. */
    const val OWN_LAN_MATCH_MS = 5_000L

    /**
     * The latest successful toggle of [device], from its cloud `commandAck` (+ `command.requestedBy`)
     * and its `localToggle` feed. Cooldown refusals and other ack statuses are ignored.
     *
     * @param ownLanToggleAtMs when this phone last toggled the device over the LAN, if ever.
     * @param userNames uid -> display name, for users the viewer is allowed to list (admins, managers).
     */
    fun latest(
        device: GarageDevice,
        myUid: String?,
        ownLanToggleAtMs: Long?,
        userNames: Map<String, String> = emptyMap()
    ): ToggleEvent? {
        val cloud = run {
            val ackId = device.lastAckId ?: return@run null
            val atSec = device.lastAckAtSec ?: return@run null
            if (device.lastAckStatus != "executed") return@run null
            // The command node may already hold a newer, not-yet-handled command; then the sender is unknown.
            val by = if (device.lastCommandId == ackId) device.lastCommandBy else null
            val mine = by != null && by == myUid
            ToggleEvent(
                key = "cloud:$ackId",
                atSec = atSec,
                source = if (mine) ToggleSource.YOU_CLOUD else ToggleSource.OTHER_USER,
                detail = if (mine) null else by?.let { userNames[it] }
            )
        }
        val local = device.localToggle?.takeIf { it.status == "executed" }?.let { lt ->
            val mine = ownLanToggleAtMs != null && abs(lt.atSec * 1000L - ownLanToggleAtMs) <= OWN_LAN_MATCH_MS
            ToggleEvent(
                key = "lan:${lt.atSec}:${lt.from}",
                atSec = lt.atSec,
                source = if (mine) ToggleSource.YOU_LOCAL else ToggleSource.LOCAL,
                detail = if (mine) null else lt.from
            )
        }
        return listOfNotNull(cloud, local).maxByOrNull { it.atSec }
    }

    /** The most recent relay pulse, for the "Last toggled" line. */
    data class LastToggleSummary(
        val atSec: Long,
        /** "you", a user's name, "another user", or null when the device didn't record who. */
        val by: String?,
        /** "app" or "LAN". */
        val via: String
    )

    /**
     * The device's `lastToggle` record, or on firmware that doesn't write one yet, the newest of
     * `commandAck` "executed" and `localToggle`. Port of lastToggleSummary() in web/src/toggleActivity.ts.
     */
    fun lastToggleSummary(
        device: GarageDevice,
        myUid: String?,
        userNames: Map<String, String> = emptyMap()
    ): LastToggleSummary? {
        fun name(uid: String?): String? = when {
            uid.isNullOrEmpty() -> null
            uid == myUid -> "you"
            else -> userNames[uid] ?: "another user"
        }
        device.lastToggle?.takeIf { it.atSec > 0 }?.let { lt ->
            return LastToggleSummary(lt.atSec, name(lt.uid), if (lt.source == "lan") "LAN" else "app")
        }
        val cloud = if (device.lastAckStatus == "executed" && device.lastAckAtSec != null) {
            val by = if (device.lastCommandId == device.lastAckId) device.lastCommandBy else null
            LastToggleSummary(device.lastAckAtSec, name(by), "app")
        } else null
        val local = device.localToggle?.takeIf { it.status == "executed" }?.let {
            LastToggleSummary(it.atSec, null, "LAN")
        }
        return listOfNotNull(cloud, local).maxByOrNull { it.atSec }
    }

    /** True when [event] happened "just now", so opening the app doesn't flash an old toggle. */
    fun isFresh(event: ToggleEvent, nowMs: Long = System.currentTimeMillis()): Boolean =
        abs(nowMs / 1000L - event.atSec) <= FRESH_WINDOW_SEC
}
