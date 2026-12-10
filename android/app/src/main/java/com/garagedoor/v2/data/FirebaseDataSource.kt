package com.garagedoor.v2.data

import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.database.ServerValue
import com.google.firebase.database.ValueEventListener
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await
import java.util.UUID

interface CloudGarageApi {
    fun observeDevices(): Flow<CloudSyncState>
    suspend fun sendCommand(deviceId: String, action: DeviceAction): Result<String>
}

class FirebaseDataSource(
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
    private val database: FirebaseDatabase = FirebaseDatabase.getInstance()
) : CloudGarageApi {

    override fun observeDevices(): Flow<CloudSyncState> = callbackFlow {
        trySend(CloudSyncState.Loading)
        val devicesRef = database.getReference("devices")

        val listener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val list = snapshot.children.mapNotNull { child ->
                    val id = child.key ?: return@mapNotNull null
                    val meta = child.child("meta")
                    val state = child.child("state")
                    val ack = child.child("commandAck")
                    CloudDeviceSnapshot(
                        id = id,
                        name = meta.child("name").getValue(String::class.java),
                        firmwareVersion = meta.child("firmwareVersion").getValue(String::class.java),
                        ip = meta.child("ip").getValue(String::class.java),
                        doorState = DoorState.fromWire(state.child("door").getValue(String::class.java)),
                        updatedAtSec = state.child("updatedAtSec").getValue(Long::class.java),
                        rssi = state.child("rssi").getValue(Int::class.java),
                        lastAckStatus = ack.child("status").getValue(String::class.java),
                        lastAckAtSec = ack.child("handledAtSec").getValue(Long::class.java),
                        localSecret = child.child("localSecret").getValue(String::class.java)
                    )
                }
                trySend(CloudSyncState.Connected(list))
            }

            override fun onCancelled(error: DatabaseError) {
                if (error.code == DatabaseError.PERMISSION_DENIED) {
                    trySend(CloudSyncState.PermissionDenied)
                } else {
                    trySend(CloudSyncState.Error(error.message))
                }
            }
        }

        devicesRef.addValueEventListener(listener)
        awaitClose { devicesRef.removeEventListener(listener) }
    }

    override suspend fun sendCommand(deviceId: String, action: DeviceAction): Result<String> {
        val uid = auth.currentUser?.uid
            ?: return Result.failure(IllegalStateException("Not signed in to Firebase"))
        val commandId = UUID.randomUUID().toString()
        val payload = mapOf(
            "id" to commandId,
            "action" to action.wireValue,
            "requestedAtMs" to ServerValue.TIMESTAMP,
            "requestedBy" to uid
        )
        return runCatching {
            database.getReference("devices")
                .child(deviceId)
                .child("command")
                .setValue(payload)
                .await()
            commandId
        }
    }
}
