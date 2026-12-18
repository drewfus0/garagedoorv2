package com.garagedoor.v2.update

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

// Cases mirror ota_compare_semver() in firmware/src/command_guard.c and web/tests/semver.test.ts.
class FirmwareVersionsTest {
    private val ascending = listOf(
        "2.0.0-alpha.8" to "2.0.0",
        "2.1.0-alpha.9" to "2.1.0-alpha.10",
        "2.1.0-alpha.6" to "2.1.0-alpha.7",
        "2.1.0-alpha.7" to "2.1.0-beta.1",
        "2.1.0-alpha" to "2.1.0-alpha.1",
        "2.1.0-1" to "2.1.0-alpha",
        "1.9.9" to "2.0.0",
        "2.0.9" to "2.1.0",
        "2.1.0" to "2.1.1",
        "2.1.0" to "10.0.0",
        "not-a-version" to "0.0.1",
    )

    @Test
    fun ordersVersionsLikeTheFirmware() {
        for ((lo, hi) in ascending) {
            assertEquals("$lo < $hi", -1, FirmwareVersions.compare(lo, hi))
            assertEquals("$hi > $lo", 1, FirmwareVersions.compare(hi, lo))
        }
    }

    @Test
    fun treatsEquivalentSpellingsAsEqual() {
        assertEquals(0, FirmwareVersions.compare("2.1.0", "v2.1.0"))
        assertEquals(0, FirmwareVersions.compare("2.1.0+build.5", "2.1.0"))
        assertEquals(0, FirmwareVersions.compare("2.1.0-alpha.07", "2.1.0-alpha.7"))
        assertEquals(0, FirmwareVersions.compare("junk", ""))
    }

    @Test
    fun rejectsMalformedVersions() {
        for (bad in listOf("2.1", "2.1.0-", "2.1.0-+x", "2.1.0x", "a.b.c", "")) {
            assertEquals(bad, -1, FirmwareVersions.compare(bad, "0.0.0"))
        }
    }

    @Test
    fun offersUpdateOnlyWhenPublishedVersionIsNewer() {
        assertEquals("2.1.0-alpha.7", FirmwareVersions.availableUpdate("2.1.0-alpha.6", "2.1.0-alpha.7"))
        assertNull(FirmwareVersions.availableUpdate("2.1.0-alpha.7", "2.1.0-alpha.7"))
        assertNull(FirmwareVersions.availableUpdate("2.1.0", "2.1.0-alpha.9"))
        assertNull(FirmwareVersions.availableUpdate(null, "2.1.0"))
        assertNull(FirmwareVersions.availableUpdate("2.1.0", null))
    }

    @Test
    fun manifestParsingRequiresMatchingBoard() {
        val json = """{"version":"2.1.0-alpha.7","board":"lolin_d32_pro","size":1,"sha256":"x","path":"f.bin"}"""
        assertEquals("2.1.0-alpha.7", FirmwareManifestChecker.parseVersion(json, "lolin_d32_pro"))
        assertNull(FirmwareManifestChecker.parseVersion(json, "other_board"))
        assertNull(FirmwareManifestChecker.parseVersion("""{"board":"lolin_d32_pro"}""", "lolin_d32_pro"))
        assertNull(FirmwareManifestChecker.parseVersion("<!doctype html>", "lolin_d32_pro"))
    }

    @Test
    fun checkerFetchesPerBoardAndCaches() = runTest {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"version":"2.1.0","board":"lolin_d32_pro"}"""))
            server.enqueue(MockResponse().setResponseCode(404))
            var now = 0L
            val checker = FirmwareManifestChecker(server.url("/ota/").toString(), clock = { now })

            assertEquals("2.1.0", checker.latestVersion("lolin_d32_pro"))
            assertEquals("/ota/lolin_d32_pro/version.json", server.takeRequest().path)
            assertEquals("2.1.0", checker.latestVersion("lolin_d32_pro")) // cached, no request
            assertEquals(1, server.requestCount)

            now += FirmwareManifestChecker.RECHECK_MS
            assertNull(checker.latestVersion("lolin_d32_pro")) // re-fetched; 404 means unknown
            assertEquals(2, server.requestCount)

            assertNull(checker.latestVersion("../etc")) // invalid board never hits the network
            assertEquals(2, server.requestCount)
        }
    }
}
