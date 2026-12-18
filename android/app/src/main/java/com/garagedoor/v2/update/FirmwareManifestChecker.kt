package com.garagedoor.v2.update

import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Looks up the latest published firmware version per OTA board from `<otaBaseUrl>/<board>/version.json`
 * (written by scripts/release-firmware.sh). Only used for the "update available" hint: the device itself
 * re-checks the manifest, size, SHA-256 and signature when asked to update.
 */
class FirmwareManifestChecker(
    private val otaBaseUrl: String,
    private val httpClient: OkHttpClient = UpdateChecker.defaultClient(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class Cached(val atMs: Long, val version: String?)

    private val cache = mutableMapOf<String, Cached>()

    /** Latest version for [board], or null if none is published or it can't be read. Cached for [RECHECK_MS]. */
    suspend fun latestVersion(board: String): String? {
        if (!BOARD.matches(board)) return null
        synchronized(cache) {
            cache[board]?.takeIf { clock() - it.atMs < RECHECK_MS }?.let { return it.version }
        }
        val version = fetch(board)
        synchronized(cache) { cache[board] = Cached(clock(), version) }
        return version
    }

    private suspend fun fetch(board: String): String? = withContext(Dispatchers.IO) {
        val url = "${otaBaseUrl.trimEnd('/')}/$board/version.json".toHttpUrlOrNull() ?: return@withContext null
        runCatching {
            val request = Request.Builder().url(url).header("Cache-Control", "no-cache").build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                parseVersion(response.body?.string() ?: return@use null, board)
            }
        }.getOrNull()
    }

    companion object {
        const val RECHECK_MS = 30 * 60_000L
        private val BOARD = Regex("^[a-z0-9_]+$")

        /** The manifest's version, if it is for [board] (devices ignore manifests for other boards). */
        internal fun parseVersion(json: String, board: String): String? = runCatching {
            val obj = JsonParser.parseString(json).asJsonObject
            val manifestBoard = obj.get("board")?.takeIf { it.isJsonPrimitive }?.asString
            val version = obj.get("version")?.takeIf { it.isJsonPrimitive }?.asString
            version?.takeIf { manifestBoard == board && it.isNotBlank() }
        }.getOrNull()
    }
}
