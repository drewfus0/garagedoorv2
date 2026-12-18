package com.garagedoor.v2.update

/**
 * Port of ota_compare_semver() in firmware/src/command_guard.c: devices install an OTA image only when
 * it says the image is newer, so the "update available" hint must order versions exactly the same way.
 * Keep the web copy (web/src/semver.ts) and both test suites in sync with the firmware.
 */
object FirmwareVersions {
    /** OTA channel of devices whose meta has no "board" field (all current devices: LOLIN D32 PRO). */
    const val DEFAULT_OTA_BOARD = "lolin_d32_pro"

    private data class SemVer(val major: Long, val minor: Long, val patch: Long, val prerelease: String?)

    private val SEMVER = Regex("^[vV]?(\\d+)\\.(\\d+)\\.(\\d+)(?:-([^+]+))?(?:\\+.*)?$")
    private val DIGITS = Regex("^\\d+$")

    private fun parse(s: String?): SemVer? {
        val m = s?.let { SEMVER.matchEntire(it) } ?: return null
        val (major, minor, patch) = m.destructured
        return SemVer(
            major.toLongOrNull() ?: return null,
            minor.toLongOrNull() ?: return null,
            patch.toLongOrNull() ?: return null,
            m.groups[4]?.value,
        )
    }

    private fun compareNumeric(a: String, b: String): Int {
        val x = a.trimStart('0').ifEmpty { "0" }
        val y = b.trimStart('0').ifEmpty { "0" }
        if (x.length != y.length) return if (x.length < y.length) -1 else 1
        return x.compareTo(y).coerceIn(-1, 1)
    }

    private fun comparePrerelease(a: String, b: String): Int {
        val aParts = a.split('.')
        val bParts = b.split('.')
        for (i in 0 until minOf(aParts.size, bParts.size)) {
            val aNum = DIGITS.matches(aParts[i])
            val bNum = DIGITS.matches(bParts[i])
            val cmp = when {
                aNum && bNum -> compareNumeric(aParts[i], bParts[i])
                aNum != bNum -> if (aNum) -1 else 1 // numeric identifiers rank below alphanumeric ones
                else -> aParts[i].compareTo(bParts[i]).coerceIn(-1, 1)
            }
            if (cmp != 0) return cmp
        }
        return aParts.size.compareTo(bParts.size).coerceIn(-1, 1)
    }

    /** -1, 0 or 1. Unparseable versions sort below parseable ones, as on the device. */
    fun compare(a: String?, b: String?): Int {
        val va = parse(a)
        val vb = parse(b)
        if (va == null && vb == null) return 0
        if (va == null) return -1
        if (vb == null) return 1
        if (va.major != vb.major) return if (va.major < vb.major) -1 else 1
        if (va.minor != vb.minor) return if (va.minor < vb.minor) -1 else 1
        if (va.patch != vb.patch) return if (va.patch < vb.patch) -1 else 1
        if (va.prerelease == null && vb.prerelease == null) return 0
        if (va.prerelease == null) return 1
        if (vb.prerelease == null) return -1
        return comparePrerelease(va.prerelease, vb.prerelease)
    }

    /** The newer published version if the device would install it on an OTA check, else null. */
    fun availableUpdate(installed: String?, latest: String?): String? {
        if (installed.isNullOrBlank() || latest.isNullOrBlank()) return null
        return if (compare(latest, installed) > 0) latest else null
    }
}
