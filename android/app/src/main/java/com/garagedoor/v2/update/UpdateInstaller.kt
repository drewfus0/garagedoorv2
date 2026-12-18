package com.garagedoor.v2.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * Downloads an update APK into the app's cache, checks it against the manifest's SHA-256, and hands
 * it to Android's [PackageInstaller]. Android still shows its own confirmation screen and refuses
 * APKs signed with a different key than the installed app.
 */
class UpdateInstaller(
    private val context: Context,
    private val httpClient: OkHttpClient = defaultClient(),
) {
    private val updatesDir get() = File(context.cacheDir, "updates")

    /** Whether the user has allowed this app to install apps ("Install unknown apps"). */
    fun canInstall(): Boolean = context.packageManager.canRequestPackageInstalls()

    /** Opens the system screen where the user allows this app to install apps. */
    fun openInstallPermissionSettings() {
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    /**
     * Downloads [update] and verifies its SHA-256. [onProgress] gets 0..1, or -1 when the size is unknown.
     * Throws [IOException] on network errors or a checksum mismatch.
     */
    suspend fun download(update: AvailableUpdate, onProgress: (Float) -> Unit): File {
        val expectedSha = update.sha256 ?: throw IOException("The release has no checksum")
        return withContext(Dispatchers.IO) {
            updatesDir.deleteRecursively()
            updatesDir.mkdirs()
            val target = File(updatesDir, "update-${update.versionCode}.apk")
            downloadVerified(httpClient, update.downloadUrl, expectedSha, update.sizeBytes, target, onProgress)
            target
        }
    }

    /**
     * Starts the system install of [apk]. The result (including the confirmation prompt Android
     * shows the user) arrives in [InstallResultReceiver].
     */
    suspend fun install(apk: File) = withContext(Dispatchers.IO) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setInstallReason(android.content.pm.PackageManager.INSTALL_REASON_USER)
        }
        val sessionId = installer.createSession(params)
        try {
            installer.openSession(sessionId).use { session ->
                apk.inputStream().use { input ->
                    session.openWrite("base.apk", 0, apk.length()).use { output ->
                        input.copyTo(output)
                        session.fsync(output)
                    }
                }
                val callback = PendingIntent.getBroadcast(
                    context,
                    sessionId,
                    Intent(context, InstallResultReceiver::class.java).setPackage(context.packageName),
                    // Mutable: PackageInstaller adds the status extras to this intent.
                    PendingIntent.FLAG_UPDATE_CURRENT or
                        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0),
                )
                session.commit(callback.intentSender)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(sessionId) }
            throw IOException("Could not start the install: ${e.message}", e)
        }
    }

    companion object {
        internal const val MAX_APK_BYTES = 200L * 1024 * 1024

        /** Streams [url] into [target], deleting it and throwing [IOException] unless its SHA-256 matches. */
        internal suspend fun downloadVerified(
            httpClient: OkHttpClient,
            url: String,
            expectedSha: String,
            expectedSize: Long?,
            target: File,
            onProgress: (Float) -> Unit,
        ) {
            try {
                httpClient.newCall(Request.Builder().url(url).build()).execute().use { response ->
                    if (!response.isSuccessful) throw IOException("Download failed (HTTP ${response.code})")
                    val body = response.body ?: throw IOException("Empty download")
                    val total = body.contentLength().takeIf { it > 0 } ?: expectedSize ?: -1L
                    if (total > MAX_APK_BYTES) throw IOException("Download is unexpectedly large")

                    val digest = MessageDigest.getInstance("SHA-256")
                    var read = 0L
                    body.byteStream().use { input ->
                        target.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                coroutineContext.ensureActive()
                                val n = input.read(buffer)
                                if (n < 0) break
                                read += n
                                if (read > MAX_APK_BYTES) throw IOException("Download is unexpectedly large")
                                digest.update(buffer, 0, n)
                                output.write(buffer, 0, n)
                                onProgress(if (total > 0) (read.toFloat() / total).coerceAtMost(1f) else -1f)
                            }
                        }
                    }
                    val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                        throw IOException("Checksum mismatch; the download was not installed")
                    }
                }
            } catch (e: Throwable) {
                target.delete()
                throw e
            }
        }

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}
