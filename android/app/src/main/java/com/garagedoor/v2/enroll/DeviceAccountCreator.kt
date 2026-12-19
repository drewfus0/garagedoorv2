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
     * Maps the account to the device and lists the device for user management. The mapping and its
     * `accessControl/deviceOwners/{deviceId}` entry are written in one update, so the rules can refuse
     * a second account for the same device ID. When the board was enrolled before (its flash was
     * erased or it was factory reset), the old account's mapping is removed in that same update.
     *
     * Returns the uid of the account it replaced, or null. Safe to call again after a lost response:
     * if the device is already owned by [uid], only the directory entry is written.
     */
    suspend fun mapAccountToDevice(uid: String, deviceId: String, name: String): String? {
        val db = FirebaseDatabase.getInstance()
        return withTimeout(20_000) {
            val owner = db.getReference("accessControl/deviceOwners").child(deviceId).get().await()
                .getValue(String::class.java)
            val replaced = owner?.takeIf { it != uid }
            if (owner != uid) {
                val updates = mutableMapOf<String, Any?>(
                    "accessControl/devices/$uid" to deviceId,
                    "accessControl/deviceOwners/$deviceId" to uid
                )
                if (replaced != null) updates["accessControl/devices/$replaced"] = null
                db.reference.updateChildren(updates).await()
            }
            db.getReference("deviceDirectory").child(deviceId).setValue(mapOf("name" to name)).await()
            replaced
        }
    }

    /** When the device last published `/devices/{id}/state`, or null if it never has (admin read). */
    suspend fun stateUpdatedAtSec(deviceId: String): Long? {
        val db = FirebaseDatabase.getInstance()
        return withTimeout(15_000) {
            db.getReference("devices").child(deviceId).child("state").child("updatedAtSec").get().await()
                .getValue(Long::class.java)
        }
    }
}
