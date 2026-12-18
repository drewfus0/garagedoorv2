package com.garagedoor.v2.enroll

import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.database.ValueEventListener
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await

/** An admin-opened adoption window (/adoptionInvites/<deviceId>). */
data class AdoptionInvite(val deviceId: String, val expiresAtMs: Long)

/** A record a self-registered device posted (/pendingAdoptions/<deviceId>). */
data class PendingAdoption(
    val deviceId: String,
    val uid: String,
    val proof: String,
    val createdAtMs: Long,
    val ip: String? = null,
    val firmwareVersion: String? = null
)

data class AdoptionSnapshot(val invites: List<AdoptionInvite>, val pending: List<PendingAdoption>)

/** Firebase side of self-registering adoption. Mirrors web/src/adoption.ts. */
class AdoptionRepository(
    private val database: FirebaseDatabase = FirebaseDatabase.getInstance(),
    private val auth: FirebaseAuth = FirebaseAuth.getInstance()
) {
    fun observe(): Flow<Result<AdoptionSnapshot>> = callbackFlow {
        var invites: List<AdoptionInvite>? = null
        var pending: List<PendingAdoption>? = null
        fun emit() {
            val i = invites ?: return
            val p = pending ?: return
            trySend(Result.success(AdoptionSnapshot(i, p)))
        }
        val invitesRef = database.getReference("adoptionInvites")
        val pendingRef = database.getReference("pendingAdoptions")
        val invitesListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                invites = snapshot.children.mapNotNull { c ->
                    val id = c.key ?: return@mapNotNull null
                    val exp = c.child("expiresAtMs").getValue(Long::class.java) ?: return@mapNotNull null
                    AdoptionInvite(id, exp)
                }
                emit()
            }
            override fun onCancelled(error: DatabaseError) {
                trySend(Result.failure(error.toException()))
            }
        }
        val pendingListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                pending = snapshot.children.mapNotNull { c ->
                    val id = c.key ?: return@mapNotNull null
                    val uid = c.child("uid").getValue(String::class.java) ?: return@mapNotNull null
                    val proof = c.child("proof").getValue(String::class.java) ?: return@mapNotNull null
                    PendingAdoption(
                        deviceId = id,
                        uid = uid,
                        proof = proof,
                        createdAtMs = c.child("createdAtMs").getValue(Long::class.java) ?: 0L,
                        ip = c.child("ip").getValue(String::class.java),
                        firmwareVersion = c.child("firmwareVersion").getValue(String::class.java)
                    )
                }
                emit()
            }
            override fun onCancelled(error: DatabaseError) {
                trySend(Result.failure(error.toException()))
            }
        }
        invitesRef.addValueEventListener(invitesListener)
        pendingRef.addValueEventListener(pendingListener)
        awaitClose {
            invitesRef.removeEventListener(invitesListener)
            pendingRef.removeEventListener(pendingListener)
        }
    }

    suspend fun openInvite(deviceId: String, minutes: Int) {
        val uid = auth.currentUser?.uid ?: error("Not signed in")
        database.getReference("adoptionInvites").child(deviceId).setValue(
            mapOf("expiresAtMs" to System.currentTimeMillis() + minutes * 60_000L, "createdBy" to uid)
        ).await()
    }

    /** Closes the window and drops any record the device posted (reject / cancel). */
    suspend fun close(deviceId: String) {
        database.reference.updateChildren(
            mapOf("adoptionInvites/$deviceId" to null, "pendingAdoptions/$deviceId" to null)
        ).await()
    }

    /**
     * Adopts a verified record in one update: mapping + owner (replacing a previous account for the
     * same board), directory name, and the invite and record cleared.
     */
    suspend fun approve(pending: PendingAdoption, name: String) {
        val owner = database.getReference("accessControl/deviceOwners").child(pending.deviceId).get().await()
            .getValue(String::class.java)
        val cleanName = name.trim().take(64).ifEmpty { "Garage Door" }
        val updates = mutableMapOf<String, Any?>(
            "deviceDirectory/${pending.deviceId}" to mapOf("name" to cleanName),
            // Read by the device once adopted; admin apps copy the device's old reported name back
            // into deviceDirectory before it goes live, so the directory alone can't carry it.
            "devices/${pending.deviceId}/adoptedName" to cleanName,
            "adoptionInvites/${pending.deviceId}" to null,
            "pendingAdoptions/${pending.deviceId}" to null
        )
        if (owner != pending.uid) {
            updates["accessControl/devices/${pending.uid}"] = pending.deviceId
            updates["accessControl/deviceOwners/${pending.deviceId}"] = pending.uid
            if (owner != null) updates["accessControl/devices/$owner"] = null
        }
        database.reference.updateChildren(updates).await()
    }

    /** Admin housekeeping (no Cloud Functions on Spark): expired invites, records over a day old. */
    suspend fun cleanup(snapshot: AdoptionSnapshot) {
        val now = System.currentTimeMillis()
        for (inv in snapshot.invites) {
            if (inv.expiresAtMs < now && snapshot.pending.none { it.deviceId == inv.deviceId }) {
                runCatching { database.getReference("adoptionInvites").child(inv.deviceId).removeValue().await() }
            }
        }
        for (p in snapshot.pending) {
            if (p.createdAtMs > 0 && now - p.createdAtMs > 24 * 60 * 60 * 1000L) runCatching { close(p.deviceId) }
        }
    }
}
