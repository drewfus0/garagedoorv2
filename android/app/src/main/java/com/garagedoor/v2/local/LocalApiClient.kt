package com.garagedoor.v2.local

import com.google.gson.Gson
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

sealed class LocalCallResult<out T> {
    data class Success<T>(val value: T) : LocalCallResult<T>()
    data class Cooldown(val remainingMs: Long) : LocalCallResult<Nothing>()
    data class Unauthorized(val message: String) : LocalCallResult<Nothing>()
    /**
     * @param outcomeUnknown true when the signed request was (or may have been) sent to the device but no
     * usable response came back (read timeout, connection reset, unparseable reply). For a toggle this
     * means the relay may already have pulsed, so callers must NOT retry over another route.
     */
    data class Error(val message: String, val outcomeUnknown: Boolean = false) : LocalCallResult<Nothing>()
}

interface LocalGarageApi {
    suspend fun getInfo(endpoint: LanEndpoint): LocalCallResult<DeviceInfoDto>
    suspend fun getStatus(endpoint: LanEndpoint, secret: String): LocalCallResult<LocalStatusDto>
    suspend fun toggle(endpoint: LanEndpoint, secret: String): LocalCallResult<ToggleResponseDto>
    suspend fun getWifiNetworks(endpoint: LanEndpoint, secret: String): LocalCallResult<List<SavedWifiNetworkDto>>
    suspend fun scanWifi(endpoint: LanEndpoint, secret: String): LocalCallResult<List<ScannedWifiNetworkDto>>
    suspend fun saveWifiNetwork(
        endpoint: LanEndpoint,
        secret: String,
        ssid: String,
        password: String,
        enabled: Boolean
    ): LocalCallResult<Unit>
    suspend fun deleteWifiNetwork(endpoint: LanEndpoint, secret: String, ssid: String): LocalCallResult<Unit>
    suspend fun updateDevice(
        endpoint: LanEndpoint,
        secret: String,
        name: String? = null,
        sensorInverted: Boolean? = null
    ): LocalCallResult<Unit>
    suspend fun triggerOta(endpoint: LanEndpoint, secret: String): LocalCallResult<Unit>
    suspend fun reboot(endpoint: LanEndpoint, secret: String): LocalCallResult<Unit>
}

class LocalApiClient(
    private val httpClient: OkHttpClient = defaultOkHttpClient(),
    private val gson: Gson = Gson(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : LocalGarageApi {

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(6000, TimeUnit.MILLISECONDS)
            .writeTimeout(4000, TimeUnit.MILLISECONDS)
            .build()
    }

    private fun buildUrl(endpoint: LanEndpoint, pathSegments: List<String>): HttpUrl {
        val builder = HttpUrl.Builder()
            .scheme("http")
            .host(endpoint.host)
            .port(endpoint.port)
        for (segment in pathSegments) {
            builder.addPathSegment(segment)
        }
        return builder.build()
    }

    private fun fetchChallenge(endpoint: LanEndpoint): ChallengeDto {
        val url = buildUrl(endpoint, listOf("api", "v1", "challenge"))
        val req = Request.Builder().url(url).get().build()
        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("Challenge failed with HTTP ${resp.code}")
            }
            val parsed = gson.fromJson(raw, ChallengeDto::class.java)
            if (parsed == null || parsed.nonce.isBlank()) {
                throw IOException("Invalid challenge payload")
            }
            return parsed
        }
    }

    private suspend fun <T> executeSigned(
        endpoint: LanEndpoint,
        secret: String,
        method: String,
        pathSegments: List<String>,
        bodyObj: Any? = null,
        parser: (String) -> T
    ): LocalCallResult<T> = withContext(ioDispatcher) {
        if (secret.isBlank()) {
            return@withContext LocalCallResult.Unauthorized("Local secret is not configured")
        }
        // Set once OkHttp has a live connection and starts writing the signed request. Network
        // interceptors run only after connecting, so connect failures leave this false.
        val requestDispatched = AtomicBoolean(false)
        try {
            val challenge = fetchChallenge(endpoint)
            val url = buildUrl(endpoint, pathSegments)
            val canonicalPath = url.encodedPath
            val bodyJson = if (bodyObj != null) gson.toJson(bodyObj) else ""
            val credential = LanCredential.decode(secret)
            val signature = HmacSigner.signRequest(
                secret = credential.key,
                method = method,
                path = canonicalPath,
                nonce = challenge.nonce,
                body = bodyJson,
                uid = credential.uid
            )

            val reqBuilder = Request.Builder()
                .url(url)
                .header("X-Nonce", challenge.nonce)
                .header("X-Signature", signature)
            credential.uid?.let { reqBuilder.header("X-User", it) }

            when (method.uppercase()) {
                "GET" -> reqBuilder.get()
                "POST" -> reqBuilder.post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
                "DELETE" -> reqBuilder.delete(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
                else -> throw IllegalArgumentException("Unsupported method $method")
            }

            // Never let OkHttp silently resend a signed request: a resend after the device already acted
            // would come back 401 (nonce consumed) and look like a clean failure.
            val signedClient = httpClient.newBuilder()
                .retryOnConnectionFailure(false)
                .addNetworkInterceptor { chain ->
                    requestDispatched.set(true)
                    chain.proceed(chain.request())
                }
                .build()

            signedClient.newCall(reqBuilder.build()).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                when (resp.code) {
                    in 200..299 -> {
                        // The device acted; a malformed body must not be reported as a retryable failure.
                        val parsed = runCatching { parser(raw) }.getOrElse {
                            return@withContext LocalCallResult.Error(
                                "Device accepted the request but sent an unreadable reply",
                                outcomeUnknown = true
                            )
                        }
                        LocalCallResult.Success(parsed)
                    }
                    401 -> LocalCallResult.Unauthorized("HMAC authentication rejected")
                    429 -> {
                        val dto = runCatching { gson.fromJson(raw, ToggleResponseDto::class.java) }.getOrNull()
                        LocalCallResult.Cooldown(dto?.cooldownRemainingMs ?: 300L)
                    }
                    else -> {
                        val err = runCatching { gson.fromJson(raw, SimpleStatusDto::class.java) }.getOrNull()
                        LocalCallResult.Error(err?.message ?: err?.error ?: "HTTP ${resp.code}")
                    }
                }
            }
        } catch (e: Exception) {
            if (requestDispatched.get()) {
                LocalCallResult.Error(
                    "No reply from device (${e.message ?: e.javaClass.simpleName})",
                    outcomeUnknown = true
                )
            } else {
                LocalCallResult.Error(e.message ?: "Local network error")
            }
        }
    }

    override suspend fun getInfo(endpoint: LanEndpoint): LocalCallResult<DeviceInfoDto> =
        withContext(ioDispatcher) {
            try {
                val url = buildUrl(endpoint, listOf("api", "v1", "info"))
                val req = Request.Builder().url(url).get().build()
                httpClient.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        return@withContext LocalCallResult.Error("HTTP ${resp.code}")
                    }
                    val dto = gson.fromJson(raw, DeviceInfoDto::class.java)
                        ?: return@withContext LocalCallResult.Error("Empty info response")
                    LocalCallResult.Success(dto)
                }
            } catch (e: Exception) {
                LocalCallResult.Error(e.message ?: "Network error")
            }
        }

    override suspend fun getStatus(endpoint: LanEndpoint, secret: String): LocalCallResult<LocalStatusDto> =
        executeSigned(endpoint, secret, "GET", listOf("api", "v1", "status")) { raw ->
            gson.fromJson(raw, LocalStatusDto::class.java)
        }

    override suspend fun toggle(endpoint: LanEndpoint, secret: String): LocalCallResult<ToggleResponseDto> =
        executeSigned(endpoint, secret, "POST", listOf("api", "v1", "toggle"), emptyMap<String, String>()) { raw ->
            gson.fromJson(raw, ToggleResponseDto::class.java)
        }

    override suspend fun getWifiNetworks(
        endpoint: LanEndpoint,
        secret: String
    ): LocalCallResult<List<SavedWifiNetworkDto>> =
        executeSigned(endpoint, secret, "GET", listOf("api", "v1", "wifi", "networks")) { raw ->
            gson.fromJson(raw, WifiNetworksResponseDto::class.java)?.networks ?: emptyList()
        }

    override suspend fun scanWifi(
        endpoint: LanEndpoint,
        secret: String
    ): LocalCallResult<List<ScannedWifiNetworkDto>> =
        executeSigned(endpoint, secret, "GET", listOf("api", "v1", "wifi", "scan")) { raw ->
            gson.fromJson(raw, WifiScanResponseDto::class.java)?.networks ?: emptyList()
        }

    override suspend fun saveWifiNetwork(
        endpoint: LanEndpoint,
        secret: String,
        ssid: String,
        password: String,
        enabled: Boolean
    ): LocalCallResult<Unit> =
        executeSigned(
            endpoint,
            secret,
            "POST",
            listOf("api", "v1", "wifi", "networks"),
            WifiUpsertRequestDto(ssid = ssid, password = password, enabled = enabled)
        ) { }

    override suspend fun deleteWifiNetwork(
        endpoint: LanEndpoint,
        secret: String,
        ssid: String
    ): LocalCallResult<Unit> =
        executeSigned(
            endpoint,
            secret,
            "DELETE",
            listOf("api", "v1", "wifi", "networks"),
            WifiDeleteRequestDto(ssid = ssid)
        ) { }

    override suspend fun updateDevice(
        endpoint: LanEndpoint,
        secret: String,
        name: String?,
        sensorInverted: Boolean?
    ): LocalCallResult<Unit> =
        executeSigned(
            endpoint,
            secret,
            "POST",
            listOf("api", "v1", "device"),
            DeviceUpdateRequestDto(name = name, sensorInverted = sensorInverted)
        ) { }

    /**
     * Reads the LAN secret of an unenrolled device from its setup network (unsigned). The device
     * answers 403 `not_in_setup` on the home LAN or once it is enrolled.
     */
    suspend fun getSetupSecret(endpoint: LanEndpoint): LocalCallResult<SetupSecretDto> =
        withContext(ioDispatcher) {
            try {
                val url = buildUrl(endpoint, listOf("api", "v1", "setup", "secret"))
                val req = Request.Builder().url(url).get().build()
                httpClient.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val err = runCatching { gson.fromJson(raw, SimpleStatusDto::class.java) }.getOrNull()
                        return@withContext LocalCallResult.Error(err?.message ?: err?.error ?: "HTTP ${resp.code}")
                    }
                    val dto = gson.fromJson(raw, SetupSecretDto::class.java)
                        ?: return@withContext LocalCallResult.Error("Empty setup response")
                    LocalCallResult.Success(dto)
                }
            } catch (e: Exception) {
                LocalCallResult.Error(e.message ?: "Network error")
            }
        }

    /** Gives the device its name and Firebase login. Idempotent, so a retry after a lost reply is safe. */
    suspend fun configureCloud(
        endpoint: LanEndpoint,
        secret: String,
        request: CloudConfigRequestDto
    ): LocalCallResult<Unit> =
        executeSigned(endpoint, secret, "POST", listOf("api", "v1", "device"), request) { }

    override suspend fun triggerOta(endpoint: LanEndpoint, secret: String): LocalCallResult<Unit> =
        executeSigned(endpoint, secret, "POST", listOf("api", "v1", "ota", "update"), emptyMap<String, String>()) { }

    override suspend fun reboot(endpoint: LanEndpoint, secret: String): LocalCallResult<Unit> =
        executeSigned(endpoint, secret, "POST", listOf("api", "v1", "reboot"), emptyMap<String, String>()) { }
}
