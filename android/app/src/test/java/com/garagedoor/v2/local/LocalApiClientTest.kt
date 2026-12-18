package com.garagedoor.v2.local

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.util.concurrent.TimeUnit
import org.junit.Before
import org.junit.Test

class LocalApiClientTest {
    private lateinit var server: MockWebServer
    private lateinit var client: LocalApiClient
    private lateinit var endpoint: LanEndpoint
    private val secret = "a".repeat(64)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = LocalApiClient()
        endpoint = LanEndpoint(host = server.hostName, port = server.port)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun getInfoParsesDto() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"deviceId":"8f55fa","name":"Main Garage","firmwareVersion":"2.0.0","apiVersion":1,"mode":"sta"}""")
        )

        val result = client.getInfo(endpoint)
        assertTrue(result is LocalCallResult.Success)
        val info = (result as LocalCallResult.Success).value
        assertEquals("8f55fa", info.deviceId)
        assertEquals("Main Garage", info.name)
        assertEquals("2.0.0", info.firmwareVersion)
    }

    @Test
    fun togglePerformsChallengeResponseWithValidHmacHeaders() = runTest {
        val nonce = "0123456789abcdef0123456789abcdef"
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"nonce":"$nonce","expiresInSec":15}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"status":"triggered","pulseMs":500}""")
        )

        val result = client.toggle(endpoint, secret)
        assertTrue(result is LocalCallResult.Success)
        assertEquals("triggered", (result as LocalCallResult.Success).value.status)

        val challengeReq = server.takeRequest()
        assertEquals("GET", challengeReq.method)
        assertEquals("/api/v1/challenge", challengeReq.path)

        val toggleReq = server.takeRequest()
        assertEquals("POST", toggleReq.method)
        assertEquals("/api/v1/toggle", toggleReq.path)
        assertEquals(nonce, toggleReq.getHeader("X-Nonce"))
        val sentBody = toggleReq.body.readUtf8()
        val expectedSig = HmacSigner.signRequest(secret, "POST", "/api/v1/toggle", nonce, sentBody)
        assertEquals(expectedSig, toggleReq.getHeader("X-Signature"))
    }

    @Test
    fun toggleReturnsCooldownOn429() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"nonce":"${"1".repeat(32)}","expiresInSec":15}"""))
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":"cooldown","cooldownRemainingMs":2400}"""))

        val result = client.toggle(endpoint, secret)
        assertTrue(result is LocalCallResult.Cooldown)
        assertEquals(2400L, (result as LocalCallResult.Cooldown).remainingMs)
    }

    @Test
    fun toggleReadTimeoutAfterSendIsOutcomeUnknown() = runTest {
        val fastClient = LocalApiClient(
            httpClient = OkHttpClient.Builder().readTimeout(300, TimeUnit.MILLISECONDS).build()
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"nonce":"${"4".repeat(32)}","expiresInSec":15}"""))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

        val result = fastClient.toggle(endpoint, secret)
        assertTrue(result is LocalCallResult.Error)
        assertTrue((result as LocalCallResult.Error).outcomeUnknown)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun toggleIsNeverSilentlyResentAfterDisconnect() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"nonce":"${"5".repeat(32)}","expiresInSec":15}"""))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        // If OkHttp retried the POST, the device would reject the reused nonce with 401 and the caller
        // would mistake it for a clean failure.
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"unauthorized"}"""))

        val result = client.toggle(endpoint, secret)
        assertTrue(result is LocalCallResult.Error)
        assertTrue((result as LocalCallResult.Error).outcomeUnknown)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun toggleMalformedSuccessBodyIsOutcomeUnknown() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"nonce":"${"6".repeat(32)}","expiresInSec":15}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("not json"))

        val result = client.toggle(endpoint, secret)
        assertTrue(result is LocalCallResult.Error)
        assertTrue((result as LocalCallResult.Error).outcomeUnknown)
    }

    @Test
    fun toggleConnectFailureIsSafeToRetry() = runTest {
        val deadEndpoint = LanEndpoint(host = server.hostName, port = server.port)
        server.shutdown()

        val result = client.toggle(deadEndpoint, secret)
        assertTrue(result is LocalCallResult.Error)
        assertFalse((result as LocalCallResult.Error).outcomeUnknown)
    }

    @Test
    fun wifiListAndScanParseCorrectly() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"nonce":"${"2".repeat(32)}","expiresInSec":15}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"networks":[{"ssid":"Home","enabled":true}]}"""))

        val listRes = client.getWifiNetworks(endpoint, secret)
        assertTrue(listRes is LocalCallResult.Success)
        assertEquals(1, (listRes as LocalCallResult.Success).value.size)
        assertEquals("Home", listRes.value[0].ssid)

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"nonce":"${"3".repeat(32)}","expiresInSec":15}"""))
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"networks":[{"ssid":"Home","rssi":-65,"channel":6,"encryption":"wpa2"}]}""")
        )
        val scanRes = client.scanWifi(endpoint, secret)
        assertTrue(scanRes is LocalCallResult.Success)
        assertEquals(-65, (scanRes as LocalCallResult.Success).value[0].rssi)
    }

    @Test
    fun getInfoParsesEnrolledFlagAndToleratesOlderFirmware() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"deviceId":"9cba9d","mode":"ap","enrolled":false}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"deviceId":"8f55fa","mode":"sta"}"""))
        assertEquals(false, (client.getInfo(endpoint) as LocalCallResult.Success).value.enrolled)
        assertEquals(null, (client.getInfo(endpoint) as LocalCallResult.Success).value.enrolled)
    }

    @Test
    fun getSetupSecretIsUnsignedAndReportsNotInSetup() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"deviceId":"9cba9d","localSecret":"$secret"}""")
        )
        server.enqueue(
            MockResponse().setResponseCode(403)
                .setBody("""{"error":"not_in_setup","message":"The secret is only shown to setup-network clients"}""")
        )

        val ok = client.getSetupSecret(endpoint)
        assertTrue(ok is LocalCallResult.Success)
        assertEquals(secret, (ok as LocalCallResult.Success).value.localSecret)
        val req = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/api/v1/setup/secret", req.path)
        assertEquals(null, req.getHeader("X-Signature"))

        val refused = client.getSetupSecret(endpoint)
        assertTrue(refused is LocalCallResult.Error)
        assertTrue((refused as LocalCallResult.Error).message.contains("setup-network"))
    }

    @Test
    fun configureCloudSignsTheLoginPayloadAndOmitsNullName() = runTest {
        val nonce = "4".repeat(32)
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"nonce":"$nonce","expiresInSec":15}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"updated"}"""))

        val res = client.configureCloud(
            endpoint,
            secret,
            CloudConfigRequestDto(
                firebaseApiKey = "key",
                firebaseDbUrl = "https://db.example",
                firebaseEmail = "garage-9cba9d-abcdef@devices.p.firebaseapp.com",
                firebasePassword = "pw"
            )
        )
        assertTrue(res is LocalCallResult.Success)
        server.takeRequest(1, TimeUnit.SECONDS)  // challenge
        val post = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("POST", post.method)
        assertEquals("/api/v1/device", post.path)
        val body = post.body.readUtf8()
        assertFalse(body.contains("\"name\""))
        assertTrue(body.contains("\"firebaseEmail\":\"garage-9cba9d-abcdef@devices.p.firebaseapp.com\""))
        val expected = HmacSigner.signRequest(secret, "POST", "/api/v1/device", nonce, body)
        assertEquals(expected, post.getHeader("X-Signature"))
    }
}
