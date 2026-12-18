package com.garagedoor.v2.update

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.security.MessageDigest

class UpdateInstallerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val client = OkHttpClient()
    private val payload = ByteArray(200_000) { (it % 251).toByte() }
    private val payloadSha = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }

    @Test
    fun downloadsAndVerifiesChecksum() = runTest {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(Buffer().write(payload)))
            val target = tmp.newFile("update.apk")
            val progress = mutableListOf<Float>()

            UpdateInstaller.downloadVerified(client, server.url("/a.apk").toString(), payloadSha.uppercase(), null, target) {
                progress += it
            }

            assertArrayEquals(payload, target.readBytes())
            assertEquals(1f, progress.last())
        }
    }

    @Test
    fun checksumMismatchDeletesFile() = runTest {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(Buffer().write(payload)))
            val target = tmp.newFile("update.apk")

            assertThrowsIo {
                UpdateInstaller.downloadVerified(client, server.url("/a.apk").toString(), "0".repeat(64), null, target) {}
            }
            assertFalse(target.exists())
        }
    }

    @Test
    fun httpErrorFails() = runTest {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(404))
            val target = tmp.newFile("update.apk")

            assertThrowsIo {
                UpdateInstaller.downloadVerified(client, server.url("/a.apk").toString(), payloadSha, null, target) {}
            }
            assertFalse(target.exists())
        }
    }

    private suspend fun assertThrowsIo(block: suspend () -> Unit) {
        try {
            block()
            fail("Expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().isNotEmpty())
        }
    }
}
