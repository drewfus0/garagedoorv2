package com.garagedoor.v2.update

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** A newer APK announced by the website's `/apk/latest.json` (written by scripts/release-android.sh). */
data class AvailableUpdate(
    val versionName: String,
    val versionCode: Int,
    val downloadUrl: String,
    /** Lower-case hex SHA-256 of the APK, or null if the manifest has none (then no in-app install). */
    val sha256: String?,
    /** APK size in bytes from the manifest, or null. */
    val sizeBytes: Long?,
    /** True when the published APK is a different build type (debug vs release) than the installed one.
     *  Those are signed with different keys, so Android refuses to install it over this app. */
    val requiresReinstall: Boolean,
)

class UpdateChecker(
    private val manifestUrl: String,
    private val installedVersionCode: Int,
    private val installedVariant: String,
    private val httpClient: OkHttpClient = defaultClient(),
) {
    /** Returns the update if a newer version is published, or null if up to date or the check failed. */
    suspend fun check(): AvailableUpdate? = withContext(Dispatchers.IO) {
        val url = manifestUrl.toHttpUrlOrNull() ?: return@withContext null
        runCatching {
            val request = Request.Builder().url(url).header("Cache-Control", "no-cache").build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = response.body?.string() ?: return@use null
                parseManifest(body, url, installedVersionCode, installedVariant)
            }
        }.getOrNull()
    }

    companion object {
        // APKs are GitHub release assets (Firebase Hosting on the Spark plan refuses .apk files).
        private val APK_URL = Regex(
            "^https://github\\.com/[A-Za-z0-9._-]+/[A-Za-z0-9._-]+/releases/download/[A-Za-z0-9._-]+/[A-Za-z0-9._-]+\\.apk$"
        )

        private val SHA256_HEX = Regex("^[0-9a-fA-F]{64}$")

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

        internal fun parseManifest(
            json: String,
            manifestUrl: HttpUrl,
            installedVersionCode: Int,
            installedVariant: String,
        ): AvailableUpdate? {
            val obj = runCatching { JsonParser.parseString(json) }.getOrNull() as? JsonObject ?: return null
            val versionCode = obj.intOrNull("versionCode") ?: return null
            val downloadUrl = obj.stringOrNull("url")?.takeIf { APK_URL.matches(it) } ?: return null
            if (versionCode <= installedVersionCode) return null
            val variant = obj.stringOrNull("variant")
            return AvailableUpdate(
                versionName = obj.stringOrNull("versionName").orEmpty(),
                versionCode = versionCode,
                downloadUrl = downloadUrl,
                sha256 = obj.stringOrNull("sha256")?.takeIf { SHA256_HEX.matches(it) }?.lowercase(),
                sizeBytes = obj.intOrNull("size")?.toLong()?.takeIf { it > 0 },
                requiresReinstall = variant != null && variant != installedVariant,
            )
        }

        private fun JsonObject.stringOrNull(key: String): String? =
            get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

        private fun JsonObject.intOrNull(key: String): Int? =
            get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                ?.let { runCatching { it.asInt }.getOrNull() }
    }
}
