package com.garagedoor.v2.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts and decrypts secret strings with AES-256-GCM (`enc:v1:<base64(iv || ciphertext+tag)>`).
 * Factored out so the cipher logic can be unit-tested on the JVM without Android Keystore.
 */
internal object AesGcmSecretCipher {
    const val PREFIX = "enc:v1:"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BITS = 128

    fun isEncrypted(stored: String): Boolean = stored.startsWith(PREFIX)

    fun encrypt(plaintext: String, key: SecretKey): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        require(iv.size == GCM_IV_BYTES) { "Unexpected GCM IV length: ${iv.size}" }
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
        return PREFIX + Base64.getEncoder().encodeToString(combined)
    }

    fun decrypt(stored: String, key: SecretKey): String {
        require(isEncrypted(stored)) { "Value is not encrypted with $PREFIX" }
        val combined = Base64.getDecoder().decode(stored.removePrefix(PREFIX))
        require(combined.size > GCM_IV_BYTES) { "Encrypted payload too short" }
        val iv = combined.copyOfRange(0, GCM_IV_BYTES)
        val ciphertext = combined.copyOfRange(GCM_IV_BYTES, combined.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        val plainBytes = cipher.doFinal(ciphertext)
        return String(plainBytes, Charsets.UTF_8)
    }
}

/**
 * SharedPreferences-backed [LocalSecretStore] protected with an Android Keystore AES-256-GCM key.
 * Transparently migrates any legacy plaintext entries to encrypted form on read.
 */
class PrefsSecretStore(context: Context) : LocalSecretStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val keyLock = Any()

    override fun getSecret(deviceId: String): String? {
        val raw = prefs.getString(KEY_PREFIX + deviceId, null)?.takeIf { it.isNotBlank() } ?: return null
        return decodeAndMigrate(deviceId, raw)
    }

    override fun saveSecret(deviceId: String, secret: String) = store(deviceId, secret, fromCloud = false)

    override fun saveCloudSecret(deviceId: String, secret: String) = store(deviceId, secret, fromCloud = true)

    private fun store(deviceId: String, secret: String, fromCloud: Boolean) {
        val trimmed = secret.trim()
        if (trimmed.isEmpty()) {
            removeSecret(deviceId)
            return
        }
        val encoded = runCatching { AesGcmSecretCipher.encrypt(trimmed, getOrCreateKey()) }
            .onFailure { Log.e(TAG, "Failed to encrypt localSecret for $deviceId", it) }
            .getOrNull() ?: return
        val ids = cloudSyncedIds().toMutableSet()
        if (fromCloud) ids.add(deviceId) else ids.remove(deviceId)
        prefs.edit()
            .putString(KEY_PREFIX + deviceId, encoded)
            .putStringSet(KEY_CLOUD_SYNCED_IDS, ids)
            .apply()
    }

    override fun cloudSyncedIds(): Set<String> =
        prefs.getStringSet(KEY_CLOUD_SYNCED_IDS, emptySet())?.toSet() ?: emptySet()

    override fun removeSecret(deviceId: String) {
        prefs.edit()
            .remove(KEY_PREFIX + deviceId)
            .putStringSet(KEY_CLOUD_SYNCED_IDS, cloudSyncedIds() - deviceId)
            .apply()
    }

    override fun clearAll() {
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith(KEY_PREFIX) }.forEach { editor.remove(it) }
        editor.remove(KEY_CLOUD_SYNCED_IDS).apply()
    }

    override fun allSecrets(): Map<String, String> {
        val out = mutableMapOf<String, String>()
        for ((k, v) in prefs.all.entries) {
            if (!k.startsWith(KEY_PREFIX) || v !is String || v.isBlank()) continue
            val deviceId = k.removePrefix(KEY_PREFIX)
            val decoded = decodeAndMigrate(deviceId, v)
            if (!decoded.isNullOrBlank()) {
                out[deviceId] = decoded
            }
        }
        return out
    }

    private fun decodeAndMigrate(deviceId: String, raw: String): String? {
        if (!AesGcmSecretCipher.isEncrypted(raw)) {
            // Legacy plaintext entry: transparently re-encrypt in place.
            store(deviceId, raw, fromCloud = deviceId in cloudSyncedIds())
            return raw.trim().takeIf { it.isNotBlank() }
        }
        return runCatching { AesGcmSecretCipher.decrypt(raw, getOrCreateKey()) }
            .onFailure { Log.w(TAG, "Failed to decrypt localSecret for $deviceId; discarding unreadable entry", it) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    private fun getOrCreateKey(): SecretKey = synchronized(keyLock) {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        generator.generateKey()
    }

    companion object {
        private const val TAG = "PrefsSecretStore"
        private const val PREFS_NAME = "garagedoor_local_secrets"
        private const val KEY_PREFIX = "secret_"
        private const val KEY_CLOUD_SYNCED_IDS = "cloud_synced_ids"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "garagedoor_local_secrets_aes_key"
    }
}
