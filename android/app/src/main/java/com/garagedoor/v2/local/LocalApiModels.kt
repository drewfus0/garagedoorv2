package com.garagedoor.v2.local

import androidx.annotation.Keep
import com.google.gson.annotations.SerializedName

@Keep
data class DeviceInfoDto(
    @SerializedName("deviceId") val deviceId: String = "",
    @SerializedName("name") val name: String = "",
    @SerializedName("firmwareVersion") val firmwareVersion: String = "",
    @SerializedName("apiVersion") val apiVersion: Int = 1,
    @SerializedName("mode") val mode: String = "sta",
    // Firmware 2.1.0-alpha.3+: true once the device holds a Firebase login. Older firmware omits it.
    @SerializedName("enrolled") val enrolled: Boolean? = null
)

/** `GET /api/v1/setup/secret`: only served to setup-network clients of an unenrolled device. */
@Keep
data class SetupSecretDto(
    @SerializedName("deviceId") val deviceId: String = "",
    @SerializedName("localSecret") val localSecret: String = ""
)

/** `POST /api/v1/device` fields that give the device its name and Firebase login (Gson omits nulls). */
@Keep
data class CloudConfigRequestDto(
    @SerializedName("name") val name: String? = null,
    @SerializedName("firebaseApiKey") val firebaseApiKey: String,
    @SerializedName("firebaseDbUrl") val firebaseDbUrl: String,
    @SerializedName("firebaseEmail") val firebaseEmail: String,
    @SerializedName("firebasePassword") val firebasePassword: String
)

@Keep
data class ChallengeDto(
    @SerializedName("nonce") val nonce: String = "",
    @SerializedName("expiresInSec") val expiresInSec: Int = 15
)

@Keep
data class LocalStatusDto(
    @SerializedName("doorState") val doorState: String = "unknown",
    @SerializedName("uptimeSec") val uptimeSec: Long = 0,
    @SerializedName("freeHeap") val freeHeap: Long = 0,
    @SerializedName("rssi") val rssi: Int = 0,
    @SerializedName("ssid") val ssid: String? = null,
    @SerializedName("ip") val ip: String = "",
    @SerializedName("firebaseConnected") val firebaseConnected: Boolean = false,
    @SerializedName("sensorInverted") val sensorInverted: Boolean = false,
    @SerializedName("relayActive") val relayActive: Boolean = false,
    @SerializedName("cooldownRemainingMs") val cooldownRemainingMs: Long = 0
)

@Keep
data class ToggleResponseDto(
    @SerializedName("status") val status: String? = null,
    @SerializedName("pulseMs") val pulseMs: Int? = null,
    @SerializedName("error") val error: String? = null,
    @SerializedName("cooldownRemainingMs") val cooldownRemainingMs: Long? = null
)

@Keep
data class SavedWifiNetworkDto(
    @SerializedName("ssid") val ssid: String = "",
    @SerializedName("enabled") val enabled: Boolean = true
)

@Keep
data class WifiNetworksResponseDto(
    @SerializedName("networks") val networks: List<SavedWifiNetworkDto> = emptyList()
)

@Keep
data class ScannedWifiNetworkDto(
    @SerializedName("ssid") val ssid: String = "",
    @SerializedName("rssi") val rssi: Int = 0,
    @SerializedName("channel") val channel: Int = 0,
    @SerializedName("encryption") val encryption: String = "unknown"
)

@Keep
data class WifiScanResponseDto(
    @SerializedName("networks") val networks: List<ScannedWifiNetworkDto> = emptyList()
)

@Keep
data class WifiUpsertRequestDto(
    @SerializedName("ssid") val ssid: String,
    @SerializedName("password") val password: String,
    @SerializedName("enabled") val enabled: Boolean = true
)

@Keep
data class WifiDeleteRequestDto(
    @SerializedName("ssid") val ssid: String
)

@Keep
data class DeviceUpdateRequestDto(
    @SerializedName("name") val name: String? = null,
    @SerializedName("sensorInverted") val sensorInverted: Boolean? = null
)

@Keep
data class SimpleStatusDto(
    @SerializedName("status") val status: String = "",
    @SerializedName("error") val error: String? = null,
    @SerializedName("message") val message: String? = null
)

data class LanEndpoint(
    val host: String,
    val port: Int = 80
)
