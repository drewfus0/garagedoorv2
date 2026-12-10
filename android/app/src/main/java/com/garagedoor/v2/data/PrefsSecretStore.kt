package com.garagedoor.v2.data

import android.content.Context

class PrefsSecretStore(context: Context) : LocalSecretStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun getSecret(deviceId: String): String? =
        prefs.getString(KEY_PREFIX + deviceId, null)?.takeIf { it.isNotBlank() }

    override fun saveSecret(deviceId: String, secret: String) {
        prefs.edit().putString(KEY_PREFIX + deviceId, secret.trim()).apply()
    }

    override fun allSecrets(): Map<String, String> =
        prefs.all.entries
            .filter { it.key.startsWith(KEY_PREFIX) && it.value is String }
            .associate { (k, v) -> k.removePrefix(KEY_PREFIX) to (v as String) }

    companion object {
        private const val PREFS_NAME = "garagedoor_local_secrets"
        private const val KEY_PREFIX = "secret_"
    }
}
