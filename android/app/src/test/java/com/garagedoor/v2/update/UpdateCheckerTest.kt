package com.garagedoor.v2.update

import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {
    private val manifestUrl = "https://example.web.app/apk/latest.json".toHttpUrl()

    private val apkUrl = "https://github.com/owner/repo/releases/download/android-v2.1.0/rainbowgarage-2.1.0.apk"

    private fun manifest(versionCode: Any = 5, url: String = apkUrl, variant: String? = "release") =
        buildString {
            append("""{"versionName":"2.1.0","versionCode":$versionCode,"url":"$url","size":2589042""")
            append(""","sha256":"${"AB".repeat(32)}"""")
            if (variant != null) append(""","variant":"$variant"""")
            append("}")
        }

    @Test
    fun newerVersionIsOffered() {
        val update = UpdateChecker.parseManifest(manifest(), manifestUrl, 4, "release")!!
        assertEquals("2.1.0", update.versionName)
        assertEquals(5, update.versionCode)
        assertEquals(apkUrl, update.downloadUrl)
        assertFalse(update.requiresReinstall)
        assertEquals("ab".repeat(32), update.sha256)
        assertEquals(2589042L, update.sizeBytes)
    }

    @Test
    fun badChecksumIsDropped() {
        val json = manifest().replace("AB".repeat(32), "xyz")
        assertNull(UpdateChecker.parseManifest(json, manifestUrl, 1, "release")!!.sha256)
    }

    @Test
    fun sameOrOlderVersionIsIgnored() {
        assertNull(UpdateChecker.parseManifest(manifest(versionCode = 5), manifestUrl, 5, "release"))
        assertNull(UpdateChecker.parseManifest(manifest(versionCode = 3), manifestUrl, 5, "release"))
    }

    @Test
    fun differentBuildTypeNeedsReinstall() {
        val update = UpdateChecker.parseManifest(manifest(variant = "release"), manifestUrl, 1, "debug")!!
        assertTrue(update.requiresReinstall)
    }

    @Test
    fun missingVariantDoesNotWarn() {
        val update = UpdateChecker.parseManifest(manifest(variant = null), manifestUrl, 1, "debug")!!
        assertFalse(update.requiresReinstall)
    }

    @Test
    fun unsafeOrMalformedManifestsAreRejected() {
        assertNull(UpdateChecker.parseManifest(manifest(url = "https://evil.example/owner/repo/releases/download/t/x.apk"), manifestUrl, 1, "release"))
        assertNull(UpdateChecker.parseManifest(manifest(url = "http://github.com/owner/repo/releases/download/t/x.apk"), manifestUrl, 1, "release"))
        assertNull(UpdateChecker.parseManifest(manifest(url = "https://github.com.evil.example/o/r/releases/download/t/x.apk"), manifestUrl, 1, "release"))
        assertNull(UpdateChecker.parseManifest(manifest(url = "https://github.com/owner/repo/releases/download/t/x.zip"), manifestUrl, 1, "release"))
        assertNull(UpdateChecker.parseManifest(manifest(versionCode = "\"9\""), manifestUrl, 1, "release"))
        assertNull(UpdateChecker.parseManifest("not json", manifestUrl, 1, "release"))
        assertNull(UpdateChecker.parseManifest("[]", manifestUrl, 1, "release"))
    }

    @Test
    fun checkFetchesManifestAndToleratesHttpErrors() = runTest {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(manifest(versionCode = 7)))
            server.enqueue(MockResponse().setResponseCode(404))
            val checker = UpdateChecker(server.url("/apk/latest.json").toString(), 6, "release")

            assertEquals(7, checker.check()?.versionCode)
            assertNull(checker.check())
        }
    }
}
