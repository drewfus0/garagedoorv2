package com.garagedoor.v2.enroll

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.database.FirebaseDatabase
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeout

/** Firebase-side enrollment steps, run by a signed-in admin. */
class DeviceAccountCreator(private val context: Context) {
    private val primary: FirebaseApp get() = FirebaseApp.getInstance()

    val apiKey: String get() = primary.options.apiKey
    val databaseUrl: String get() = primary.options.databaseUrl.orEmpty()
    val projectId: String get() = primary.options.projectId.orEmpty()

    /**
     * Creates the device's email/password account and returns its uid. It runs in a throwaway
     * secondary FirebaseApp, because creating a user signs that user in, and the admin must stay
     * signed in on the primary app.
     */
    suspend fun createAccount(credentials: DeviceAccountCredentials): String {
        val secondary = FirebaseApp.initializeApp(
            context,
            primary.options,
            "device-enroll-${System.currentTimeMillis()}"
        )
        try {
            val auth = FirebaseAuth.getInstance(secondary)
            val result = withTimeout(30_000) {
                auth.createUserWithEmailAndPassword(credentials.email, credentials.password).await()
            }
            val uid = result.user?.uid ?: error("Firebase returned no uid for the new device account")
            auth.signOut()
            return uid
        } finally {
            runCatching { secondary.delete() }
        }
    }

    /**
     * Maps the account to the device (the rules let admins create a mapping, never repoint one) and
     * lists the device for user management.
     */
    suspend fun mapAccountToDevice(uid: String, deviceId: String, name: String) {
        val db = FirebaseDatabase.getInstance()
        withTimeout(20_000) {
            db.getReference("accessControl/devices").child(uid).setValue(deviceId).await()
            db.getReference("deviceDirectory").child(deviceId).setValue(mapOf("name" to name)).await()
        }
    }
}
