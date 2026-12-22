package com.garagedoor.v2.data

import com.garagedoor.v2.local.LanCredential
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.DatabaseReference
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.database.ServerValue
import com.google.firebase.database.ValueEventListener
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.tasks.await
import java.util.UUID

interface CloudGarageApi {
    fun observeSelfAccess(): Flow<SelfAccessState>
    fun observeSelfAccessRequest(): Flow<AccessRequestRecord?>
    fun observeDeviceDirectory(): Flow<List<DeviceDirectoryEntry>>
    fun observeDevicesForAccess(access: UserAccessRecord): Flow<CloudSyncState>
    fun observeDevices(): Flow<CloudSyncState>
    fun observeAllUsers(): Flow<List<UserAccessRecord>>
    fun observeAccessRequests(): Flow<List<AccessRequestRecord>>
    fun observeAndroidAppConfig(): Flow<AndroidAppConfig?> = flowOf(null)
    /** False only when Firebase RTDB has explicitly reported `.info/connected == false`. */
    fun isCloudConnected(): Boolean = true
    suspend fun syncDeviceDirectory(
        devices: List<DeviceDirectoryEntry>,
        existing: List<DeviceDirectoryEntry>
    ): Result<Unit>
    suspend fun sendCommand(deviceId: String, action: DeviceAction): Result<String>
    /**
     * Presence ping: `/devices/<id>/ping`, a slot of its own next to `command`, so it never replaces
     * or delays a toggle. The device answers on `/devices/<id>/pong`.
     */
    suspend fun sendPing(deviceId: String, pingId: String): Result<Unit> =
        Result.failure(UnsupportedOperationException("ping not supported"))
    /** Asks the device for this user's LAN key (it checks the grant, then publishes the key). */
    suspend fun requestLanKey(deviceId: String): Result<Unit>
    suspend fun updateDeviceUi(deviceId: String, ui: DoorUi): Result<Unit> =
        Result.failure(UnsupportedOperationException("updateDeviceUi not supported"))
    suspend fun revokeAndRemoveDevice(deviceId: String, users: List<UserAccessRecord>): Result<Unit> =
        Result.failure(UnsupportedOperationException("revokeAndRemoveDevice not supported"))
    suspend fun submitAccessRequest(
        displayName: String,
        note: String,
        requestedDeviceId: String? = null,
        requestedLevel: DeviceAccessLevel? = null
    ): Result<Unit>
    suspend fun cancelAccessRequest(): Result<Unit>
    suspend fun denyAccessRequest(uid: String): Result<Unit>
    suspend fun approveAccessRequest(
        req: AccessRequestRecord,
        role: UserRole,
        deviceGrants: Map<String, DeviceAccessLevel>,
        existingUser: UserAccessRecord? = null
    ): Result<Unit>
    suspend fun upsertUserByUid(
        targetUid: String,
        email: String,
        displayName: String,
        role: UserRole,
        deviceGrants: Map<String, DeviceAccessLevel>,
        existingUser: UserAccessRecord?
    ): Result<Unit>
    suspend fun updateUserRole(targetUid: String, newRole: UserRole): Result<Unit>
    suspend fun updateUserDeviceLevel(
        targetUid: String,
        deviceId: String,
        level: DeviceAccessLevel
    ): Result<Unit>
    suspend fun removeUser(targetUid: String): Result<Unit>
}

@OptIn(ExperimentalCoroutinesApi::class)
class FirebaseDataSource(
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
    private val database: FirebaseDatabase = FirebaseDatabase.getInstance()
) : CloudGarageApi {

    @Volatile
    private var rtdbConnected: Boolean? = null

    init {
        database.getReference(".info/connected").addValueEventListener(object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                rtdbConnected = snapshot.getValue(Boolean::class.java) ?: false
            }

            override fun onCancelled(error: DatabaseError) = Unit
        })
    }

    override fun isCloudConnected(): Boolean = rtdbConnected != false

    private fun parseUserRecord(uid: String, snapshot: DataSnapshot): UserAccessRecord? {
        val raw = snapshot.value ?: return null
        if (raw == true) {
            return UserAccessRecord(
                uid = uid,
                role = UserRole.ADMIN,
                displayName = "Admin"
            )
        }
        val roleStr = snapshot.child("role").getValue(String::class.java)
        val role = if (roleStr == UserRole.ADMIN.wireValue) UserRole.ADMIN else UserRole.MEMBER
        val email = snapshot.child("email").getValue(String::class.java).orEmpty()
        val displayName = snapshot.child("displayName").getValue(String::class.java).orEmpty()
        val addedAtMs = snapshot.child("addedAtMs").getValue(Long::class.java)
        val addedBy = snapshot.child("addedBy").getValue(String::class.java)

        val devicesMap = mutableMapOf<String, DeviceAccessLevel>()
        for (devSnap in snapshot.child("devices").children) {
            val devId = devSnap.key ?: continue
            val level = DeviceAccessLevel.fromWire(devSnap.getValue(String::class.java))
            if (level.canView) {
                devicesMap[devId] = level
            }
        }
        return UserAccessRecord(
            uid = uid,
            role = role,
            email = email,
            displayName = displayName,
            addedAtMs = addedAtMs,
            addedBy = addedBy,
            devices = devicesMap
        )
    }

    override fun observeSelfAccess(): Flow<SelfAccessState> {
        val user = auth.currentUser ?: return flowOf(SelfAccessState.NotAllowlisted(null))
        val uid = user.uid

        val rawAccessFlow = callbackFlow<Pair<UserAccessRecord?, String?>> {
            trySend(null to "__loading__")
            val userRef = database.getReference("accessControl/users").child(uid)
            val listener = object : ValueEventListener {
                override fun onDataChange(snapshot: DataSnapshot) {
                    if (snapshot.value == true) {
                        val upgraded = mapOf(
                            "role" to UserRole.ADMIN.wireValue,
                            "email" to (user.email ?: ""),
                            "displayName" to (user.displayName ?: user.email ?: "Admin"),
                            "addedAtMs" to ServerValue.TIMESTAMP,
                            "addedBy" to uid
                        )
                        userRef.setValue(upgraded)
                    }
                    trySend(parseUserRecord(uid, snapshot) to null)
                }

                override fun onCancelled(error: DatabaseError) {
                    trySend(null to error.message)
                }
            }
            userRef.addValueEventListener(listener)
            awaitClose { userRef.removeEventListener(listener) }
        }

        return rawAccessFlow.flatMapLatest { (record, err) ->
            when {
                err == "__loading__" -> flowOf(SelfAccessState.Loading)
                err != null -> flowOf(SelfAccessState.Error(err))
                record != null && (record.isAdmin || record.devices.isNotEmpty()) ->
                    flowOf(SelfAccessState.Allowed(record))
                else -> observeOwnAccessRequest(uid)
            }
        }
    }

    private fun parseAccessRequest(uid: String, snapshot: DataSnapshot): AccessRequestRecord? {
        val email = snapshot.child("email").getValue(String::class.java) ?: return null
        val rawLevel = DeviceAccessLevel.fromWire(snapshot.child("requestedLevel").getValue(String::class.java))
        return AccessRequestRecord(
            uid = uid,
            email = email,
            displayName = snapshot.child("displayName").getValue(String::class.java).orEmpty(),
            requestedDeviceId = snapshot.child("requestedDeviceId").getValue(String::class.java),
            requestedLevel = if (rawLevel.canView) rawLevel else null,
            note = snapshot.child("note").getValue(String::class.java),
            requestedAtMs = snapshot.child("requestedAtMs").getValue(Long::class.java)
        )
    }

    override fun observeSelfAccessRequest(): Flow<AccessRequestRecord?> {
        val uid = auth.currentUser?.uid ?: return flowOf(null)
        return callbackFlow {
            val reqRef = database.getReference("accessRequests").child(uid)
            val listener = object : ValueEventListener {
                override fun onDataChange(snapshot: DataSnapshot) {
                    trySend(if (snapshot.exists()) parseAccessRequest(uid, snapshot) else null)
                }

                override fun onCancelled(error: DatabaseError) {
                    trySend(null)
                }
            }
            reqRef.addValueEventListener(listener)
            awaitClose { reqRef.removeEventListener(listener) }
        }
    }

    override fun observeDeviceDirectory(): Flow<List<DeviceDirectoryEntry>> = callbackFlow {
        val dirRef = database.getReference("deviceDirectory")
        val listener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val list = snapshot.children.mapNotNull { child ->
                    val id = child.key ?: return@mapNotNull null
                    val name = child.child("name").getValue(String::class.java)?.takeIf { it.isNotBlank() }
                        ?: "Garage $id"
                    DeviceDirectoryEntry(id = id, name = name)
                }.sortedBy { it.name.lowercase() }
                trySend(list)
            }

            override fun onCancelled(error: DatabaseError) {
                trySend(emptyList())
            }
        }
        dirRef.addValueEventListener(listener)
        awaitClose { dirRef.removeEventListener(listener) }
    }

    override suspend fun syncDeviceDirectory(
        devices: List<DeviceDirectoryEntry>,
        existing: List<DeviceDirectoryEntry>
    ): Result<Unit> = runCatching {
        val existingMap = existing.associate { it.id to it.name }
        val updates = mutableMapOf<String, Any>()
        for (dev in devices) {
            val cleanName = dev.name.trim().ifBlank { "Garage ${dev.id}" }.take(64)
            if (existingMap[dev.id] != cleanName) {
                updates["deviceDirectory/${dev.id}"] = mapOf("name" to cleanName)
            }
        }
        if (updates.isNotEmpty()) {
            database.reference.updateChildren(updates).await()
        }
        Unit
    }

    private fun observeOwnAccessRequest(uid: String): Flow<SelfAccessState> = callbackFlow {
        val reqRef = database.getReference("accessRequests").child(uid)
        val listener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val req = if (snapshot.exists()) parseAccessRequest(uid, snapshot) else null
                trySend(SelfAccessState.NotAllowlisted(req))
            }

            override fun onCancelled(error: DatabaseError) {
                trySend(SelfAccessState.NotAllowlisted(null))
            }
        }
        reqRef.addValueEventListener(listener)
        awaitClose { reqRef.removeEventListener(listener) }
    }

    /** This user's LAN key on a device, encoded for LocalApiClient, or null. */
    private fun encodeLanKey(uid: String?, snapshot: DataSnapshot): String? {
        val key = snapshot.getValue(String::class.java) ?: return null
        return runCatching { LanCredential.encodeUserKey(uid ?: return null, key) }.getOrNull()
    }

    override fun observeDevicesForAccess(access: UserAccessRecord): Flow<CloudSyncState> {
        val myUid = auth.currentUser?.uid
        if (access.isAdmin) {
            return callbackFlow {
                trySend(CloudSyncState.Loading)
                val devicesRef = database.getReference("devices")
                val listener = object : ValueEventListener {
                    override fun onDataChange(snapshot: DataSnapshot) {
                        val list = snapshot.children.mapNotNull { child ->
                            val id = child.key ?: return@mapNotNull null
                            val meta = child.child("meta")
                            val state = child.child("state")
                            val ack = child.child("commandAck")
                            val command = child.child("command")
                            CloudDeviceSnapshot(
                                id = id,
                                name = meta.child("name").getValue(String::class.java),
                                firmwareVersion = meta.child("firmwareVersion").getValue(String::class.java),
                                board = meta.child("board").getValue(String::class.java),
                                ip = meta.child("ip").getValue(String::class.java),
                                doorState = DoorState.fromWire(state.child("door").getValue(String::class.java)),
                                updatedAtSec = state.child("updatedAtSec").getValue(Long::class.java),
                                rssi = state.child("rssi").getValue(Int::class.java),
                                ssid = state.child("ssid").getValue(String::class.java),
                                lastAckStatus = ack.child("status").getValue(String::class.java),
                                lastAckAtSec = ack.child("handledAtSec").getValue(Long::class.java),
                                lastAckId = ack.child("id").getValue(String::class.java),
                                lastCommandId = command.child("id").getValue(String::class.java),
                                lastCommandBy = command.child("requestedBy").getValue(String::class.java),
                                localToggle = parseLocalToggle(child.child("localToggle")),
                                lastToggle = parseLastToggle(child.child("lastToggle")),
                                pingId = child.child("ping").child("id").getValue(String::class.java),
                                pongId = child.child("pong").child("id").getValue(String::class.java),
                                lanUserKey = myUid?.let { encodeLanKey(it, child.child("lanKeys").child(it)) },
                                apPassword = child.child("apPassword").getValue(String::class.java)?.takeIf { it.length >= 8 },
                                ui = parseDoorUi(child.child("ui")),
                                accessLevel = DeviceAccessLevel.MANAGE_USERS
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
        }

        val granted = access.devices.filterValues { it.canView }
        if (granted.isEmpty()) {
            return flowOf(CloudSyncState.Connected(emptyList()))
        }

        return callbackFlow {
            trySend(CloudSyncState.Loading)
            val snapshots = mutableMapOf<String, CloudDeviceSnapshot>()
            val attached = mutableListOf<Pair<DatabaseReference, ValueEventListener>>()

            fun emitList() {
                trySend(CloudSyncState.Connected(snapshots.values.sortedBy { it.name ?: it.id }))
            }

            fun updateSnapshot(deviceId: String, level: DeviceAccessLevel, transform: (CloudDeviceSnapshot) -> CloudDeviceSnapshot) {
                val cur = snapshots[deviceId] ?: CloudDeviceSnapshot(id = deviceId, accessLevel = level)
                snapshots[deviceId] = transform(cur)
                emitList()
            }

            fun listenSubnode(ref: DatabaseReference, onSnap: (DataSnapshot) -> Unit) {
                val listener = object : ValueEventListener {
                    override fun onDataChange(snapshot: DataSnapshot) = onSnap(snapshot)
                    override fun onCancelled(error: DatabaseError) {
                        if (error.code == DatabaseError.PERMISSION_DENIED) {
                            trySend(CloudSyncState.PermissionDenied)
                        } else {
                            trySend(CloudSyncState.Error(error.message))
                        }
                    }
                }
                ref.addValueEventListener(listener)
                attached.add(ref to listener)
            }

            for ((deviceId, level) in granted) {
                snapshots[deviceId] = CloudDeviceSnapshot(id = deviceId, accessLevel = level)
                val baseRef = database.getReference("devices").child(deviceId)

                listenSubnode(baseRef.child("meta")) { meta ->
                    updateSnapshot(deviceId, level) { cur ->
                        cur.copy(
                            name = meta.child("name").getValue(String::class.java),
                            firmwareVersion = meta.child("firmwareVersion").getValue(String::class.java),
                            board = meta.child("board").getValue(String::class.java),
                            ip = meta.child("ip").getValue(String::class.java)
                        )
                    }
                }

                listenSubnode(baseRef.child("state")) { state ->
                    updateSnapshot(deviceId, level) { cur ->
                        cur.copy(
                            doorState = DoorState.fromWire(state.child("door").getValue(String::class.java)),
                            updatedAtSec = state.child("updatedAtSec").getValue(Long::class.java),
                            rssi = state.child("rssi").getValue(Int::class.java),
                            ssid = state.child("ssid").getValue(String::class.java)
                        )
                    }
                }

                listenSubnode(baseRef.child("commandAck")) { ack ->
                    updateSnapshot(deviceId, level) { cur ->
                        cur.copy(
                            lastAckStatus = ack.child("status").getValue(String::class.java),
                            lastAckAtSec = ack.child("handledAtSec").getValue(Long::class.java),
                            lastAckId = ack.child("id").getValue(String::class.java)
                        )
                    }
                }

                listenSubnode(baseRef.child("command")) { command ->
                    updateSnapshot(deviceId, level) { cur ->
                        cur.copy(
                            lastCommandId = command.child("id").getValue(String::class.java),
                            lastCommandBy = command.child("requestedBy").getValue(String::class.java)
                        )
                    }
                }

                listenSubnode(baseRef.child("localToggle")) { lt ->
                    updateSnapshot(deviceId, level) { cur -> cur.copy(localToggle = parseLocalToggle(lt)) }
                }

                listenSubnode(baseRef.child("lastToggle")) { lt ->
                    updateSnapshot(deviceId, level) { cur -> cur.copy(lastToggle = parseLastToggle(lt)) }
                }

                listenSubnode(baseRef.child("ping")) { ping ->
                    updateSnapshot(deviceId, level) { cur -> cur.copy(pingId = ping.child("id").getValue(String::class.java)) }
                }

                listenSubnode(baseRef.child("pong")) { pong ->
                    updateSnapshot(deviceId, level) { cur -> cur.copy(pongId = pong.child("id").getValue(String::class.java)) }
                }

                listenSubnode(baseRef.child("ui")) { uiSnap ->
                    updateSnapshot(deviceId, level) { cur -> cur.copy(ui = parseDoorUi(uiSnap)) }
                }

                if (level.canOtaReboot) {
                    val apRef = baseRef.child("apPassword")
                    val apListener = object : ValueEventListener {
                        override fun onDataChange(snapshot: DataSnapshot) {
                            val pw = snapshot.getValue(String::class.java)?.takeIf { it.length >= 8 }
                            updateSnapshot(deviceId, level) { cur -> cur.copy(apPassword = pw) }
                        }
                        override fun onCancelled(error: DatabaseError) = Unit
                    }
                    apRef.addValueEventListener(apListener)
                    attached.add(apRef to apListener)
                }

                if (myUid != null) {
                    // Errors are ignored here: an unreadable key only means no LAN key, never no device.
                    val keyRef = baseRef.child("lanKeys").child(myUid)
                    val keyListener = object : ValueEventListener {
                        override fun onDataChange(snapshot: DataSnapshot) {
                            updateSnapshot(deviceId, level) { cur -> cur.copy(lanUserKey = encodeLanKey(myUid, snapshot)) }
                        }
                        override fun onCancelled(error: DatabaseError) = Unit
                    }
                    keyRef.addValueEventListener(keyListener)
                    attached.add(keyRef to keyListener)
                }
            }

            awaitClose {
                for ((ref, listener) in attached) {
                    ref.removeEventListener(listener)
                }
                attached.clear()
            }
        }
    }

    override fun observeDevices(): Flow<CloudSyncState> =
        observeSelfAccess().flatMapLatest { selfState ->
            when (selfState) {
                is SelfAccessState.Loading -> flowOf(CloudSyncState.Loading)
                is SelfAccessState.NotAllowlisted -> flowOf(CloudSyncState.PermissionDenied)
                is SelfAccessState.Error -> flowOf(CloudSyncState.Error(selfState.message))
                is SelfAccessState.Allowed -> observeDevicesForAccess(selfState.access)
            }
        }

    override fun observeAndroidAppConfig(): Flow<AndroidAppConfig?> = callbackFlow {
        val cfgRef = database.getReference("appConfig/android")
        val listener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                if (!snapshot.exists()) {
                    trySend(null)
                    return
                }
                val rawUrl = snapshot.child("playStoreUrl").getValue(String::class.java)?.trim()
                val playStoreUrl = rawUrl?.takeIf { it.startsWith("https://play.google.com/") }
                val versionName = snapshot.child("versionName").getValue(String::class.java)?.trim()?.ifBlank { null }
                val versionCode = snapshot.child("versionCode").getValue(Int::class.java)
                val notes = snapshot.child("notes").getValue(String::class.java)?.trim()?.ifBlank { null }
                trySend(
                    AndroidAppConfig(
                        playStoreUrl = playStoreUrl,
                        versionName = versionName,
                        versionCode = versionCode,
                        notes = notes
                    )
                )
            }

            override fun onCancelled(error: DatabaseError) {
                trySend(null)
            }
        }
        cfgRef.addValueEventListener(listener)
        awaitClose { cfgRef.removeEventListener(listener) }
    }

    override fun observeAllUsers(): Flow<List<UserAccessRecord>> = callbackFlow {
        val usersRef = database.getReference("accessControl/users")
        val listener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val list = snapshot.children.mapNotNull { child ->
                    val uid = child.key ?: return@mapNotNull null
                    parseUserRecord(uid, child)
                }.sortedWith(
                    compareBy<UserAccessRecord> { if (it.isAdmin) 0 else 1 }
                        .thenBy { (it.displayName.ifBlank { it.email.ifBlank { it.uid } }).lowercase() }
                )
                trySend(list)
            }

            override fun onCancelled(error: DatabaseError) {
                trySend(emptyList())
            }
        }
        usersRef.addValueEventListener(listener)
        awaitClose { usersRef.removeEventListener(listener) }
    }

    override fun observeAccessRequests(): Flow<List<AccessRequestRecord>> = callbackFlow {
        val reqsRef = database.getReference("accessRequests")
        val listener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val list = snapshot.children.mapNotNull { child ->
                    val uid = child.key ?: return@mapNotNull null
                    parseAccessRequest(uid, child)
                }.sortedByDescending { it.requestedAtMs ?: 0L }
                trySend(list)
            }

            override fun onCancelled(error: DatabaseError) {
                trySend(emptyList())
            }
        }
        reqsRef.addValueEventListener(listener)
        awaitClose { reqsRef.removeEventListener(listener) }
    }

    override suspend fun sendPing(deviceId: String, pingId: String): Result<Unit> = runCatching {
        val uid = auth.currentUser?.uid ?: throw IllegalStateException("Not signed in to Firebase")
        database.getReference("devices").child(deviceId).child("ping").setValue(
            mapOf(
                "id" to pingId,
                "requestedAtMs" to ServerValue.TIMESTAMP,
                "requestedBy" to uid
            )
        ).await()
    }

    override suspend fun requestLanKey(deviceId: String): Result<Unit> = runCatching {
        val uid = auth.currentUser?.uid ?: throw IllegalStateException("Not signed in to Firebase")
        database.getReference("devices").child(deviceId).child("lanKeyRequests").child(uid)
            .setValue(ServerValue.TIMESTAMP).await()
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

    override suspend fun submitAccessRequest(
        displayName: String,
        note: String,
        requestedDeviceId: String?,
        requestedLevel: DeviceAccessLevel?
    ): Result<Unit> {
        val user = auth.currentUser
            ?: return Result.failure(IllegalStateException("Not signed in to Firebase"))
        val trimmedName = displayName.trim().take(64)
        require(trimmedName.isNotEmpty()) { "Name is required" }

        val payload = mutableMapOf<String, Any>(
            "email" to (user.email ?: "").take(128),
            "displayName" to trimmedName,
            "requestedAtMs" to ServerValue.TIMESTAMP
        )
        val trimmedDevice = requestedDeviceId?.trim()?.take(64)
        if (!trimmedDevice.isNullOrEmpty()) {
            payload["requestedDeviceId"] = trimmedDevice
        }
        val levelWire = requestedLevel?.wireValue
        if (levelWire != null) {
            payload["requestedLevel"] = levelWire
        }
        val trimmedNote = note.trim().take(200)
        if (trimmedNote.isNotEmpty()) {
            payload["note"] = trimmedNote
        }

        return runCatching {
            database.getReference("accessRequests")
                .child(user.uid)
                .setValue(payload)
                .await()
            Unit
        }
    }

    override suspend fun cancelAccessRequest(): Result<Unit> {
        val uid = auth.currentUser?.uid
            ?: return Result.failure(IllegalStateException("Not signed in to Firebase"))
        return runCatching {
            database.getReference("accessRequests").child(uid).removeValue().await()
            Unit
        }
    }

    override suspend fun denyAccessRequest(uid: String): Result<Unit> = runCatching {
        database.getReference("accessRequests").child(uid).removeValue().await()
        Unit
    }

    override suspend fun approveAccessRequest(
        req: AccessRequestRecord,
        role: UserRole,
        deviceGrants: Map<String, DeviceAccessLevel>,
        existingUser: UserAccessRecord?
    ): Result<Unit> {
        val actorUid = auth.currentUser?.uid
            ?: return Result.failure(IllegalStateException("Not signed in to Firebase"))
        return runCatching {
            val updates = mutableMapOf<String, Any?>()

            if (existingUser != null) {
                if (role == UserRole.ADMIN) {
                    updates["accessControl/users/${req.uid}/role"] = UserRole.ADMIN.wireValue
                    updates["accessControl/managers/${req.uid}"] = null
                } else {
                    var grantedCount = 0
                    for ((deviceId, level) in deviceGrants) {
                        val wire = level.wireValue ?: continue
                        grantedCount++
                        updates["accessControl/users/${req.uid}/devices/$deviceId"] = wire
                        updates["accessControl/managers/${req.uid}/$deviceId"] =
                            if (level.canManageUsers) true else null
                    }
                    require(grantedCount > 0) {
                        "Select an access level for at least one device when approving."
                    }
                }
            } else {
                val userObj = mutableMapOf<String, Any>(
                    "role" to role.wireValue,
                    "email" to req.email.take(128),
                    "displayName" to (req.displayName.ifBlank { req.email.ifBlank { req.uid } }).take(64),
                    "addedAtMs" to ServerValue.TIMESTAMP,
                    "addedBy" to actorUid
                )
                if (role == UserRole.ADMIN) {
                    updates["accessControl/users/${req.uid}"] = userObj
                    updates["accessControl/managers/${req.uid}"] = null
                } else {
                    val cleanDevices = mutableMapOf<String, String>()
                    for ((deviceId, level) in deviceGrants) {
                        val wire = level.wireValue ?: continue
                        cleanDevices[deviceId] = wire
                        if (level.canManageUsers) {
                            updates["accessControl/managers/${req.uid}/$deviceId"] = true
                        }
                    }
                    require(cleanDevices.isNotEmpty()) {
                        "Select an access level for at least one device when approving a member."
                    }
                    userObj["devices"] = cleanDevices
                    updates["accessControl/users/${req.uid}"] = userObj
                }
            }

            updates["accessRequests/${req.uid}"] = null
            database.reference.updateChildren(updates).await()
            Unit
        }
    }

    override suspend fun upsertUserByUid(
        targetUid: String,
        email: String,
        displayName: String,
        role: UserRole,
        deviceGrants: Map<String, DeviceAccessLevel>,
        existingUser: UserAccessRecord?
    ): Result<Unit> {
        val actorUid = auth.currentUser?.uid
            ?: return Result.failure(IllegalStateException("Not signed in to Firebase"))
        val uid = targetUid.trim()
        return runCatching {
            require(uid.isNotEmpty()) { "Firebase UID is required" }
            val updates = mutableMapOf<String, Any?>()

            if (existingUser == null) {
                val userObj = mutableMapOf<String, Any>(
                    "role" to role.wireValue,
                    "email" to email.trim().take(128),
                    "displayName" to (displayName.trim().ifBlank { email.trim().ifBlank { uid } }).take(64),
                    "addedAtMs" to ServerValue.TIMESTAMP,
                    "addedBy" to actorUid
                )
                if (role == UserRole.ADMIN) {
                    updates["accessControl/users/$uid"] = userObj
                    updates["accessControl/managers/$uid"] = null
                } else {
                    val cleanDevices = mutableMapOf<String, String>()
                    for ((deviceId, level) in deviceGrants) {
                        val wire = level.wireValue ?: continue
                        cleanDevices[deviceId] = wire
                        if (level.canManageUsers) {
                            updates["accessControl/managers/$uid/$deviceId"] = true
                        }
                    }
                    require(cleanDevices.isNotEmpty()) {
                        "Grant an access level on at least one device for a member."
                    }
                    userObj["devices"] = cleanDevices
                    updates["accessControl/users/$uid"] = userObj
                }
            } else {
                if (role == UserRole.ADMIN) {
                    updates["accessControl/users/$uid/role"] = UserRole.ADMIN.wireValue
                    updates["accessControl/managers/$uid"] = null
                } else {
                    for ((deviceId, level) in deviceGrants) {
                        updates["accessControl/users/$uid/devices/$deviceId"] = level.wireValue
                        updates["accessControl/managers/$uid/$deviceId"] =
                            if (level.canManageUsers) true else null
                    }
                }
                if (email.isNotBlank()) {
                    updates["accessControl/users/$uid/email"] = email.trim().take(128)
                }
                if (displayName.isNotBlank()) {
                    updates["accessControl/users/$uid/displayName"] = displayName.trim().take(64)
                }
            }

            updates["accessRequests/$uid"] = null
            database.reference.updateChildren(updates).await()
            Unit
        }
    }

    override suspend fun updateUserRole(targetUid: String, newRole: UserRole): Result<Unit> = runCatching {
        val updates = mutableMapOf<String, Any?>(
            "accessControl/users/$targetUid/role" to newRole.wireValue
        )
        if (newRole == UserRole.ADMIN) {
            updates["accessControl/managers/$targetUid"] = null
        }
        database.reference.updateChildren(updates).await()
        Unit
    }

    override suspend fun updateUserDeviceLevel(
        targetUid: String,
        deviceId: String,
        level: DeviceAccessLevel
    ): Result<Unit> = runCatching {
        val updates = mutableMapOf<String, Any?>(
            "accessControl/users/$targetUid/devices/$deviceId" to level.wireValue,
            "accessControl/managers/$targetUid/$deviceId" to if (level.canManageUsers) true else null
        )
        database.reference.updateChildren(updates).await()
        Unit
    }

    override suspend fun removeUser(targetUid: String): Result<Unit> = runCatching {
        val updates = mutableMapOf<String, Any?>(
            "accessControl/users/$targetUid" to null,
            "accessControl/managers/$targetUid" to null
        )
        database.reference.updateChildren(updates).await()
        Unit
    }

    private fun parseLocalToggle(snap: DataSnapshot): LocalToggleRecord? {
        val status = snap.child("status").getValue(String::class.java) ?: return null
        val from = snap.child("from").getValue(String::class.java) ?: return null
        val atSec = snap.child("atSec").getValue(Long::class.java) ?: return null
        return LocalToggleRecord(status = status, from = from, atSec = atSec)
    }

    private fun parseLastToggle(snap: DataSnapshot): LastToggleRecord? {
        val atSec = snap.child("atSec").getValue(Long::class.java) ?: return null
        val source = snap.child("source").getValue(String::class.java) ?: return null
        return LastToggleRecord(
            atSec = atSec,
            source = source,
            uid = snap.child("uid").getValue(String::class.java),
            from = snap.child("from").getValue(String::class.java)
        )
    }

    private fun parseDoorUi(snap: DataSnapshot): DoorUi? {
        if (!snap.exists()) return null
        val color = DoorColor.fromWire(snap.child("color").getValue(String::class.java))
        val icon = DoorIcon.fromWire(snap.child("icon").getValue(String::class.java))
        return DoorUi(color = color, icon = icon)
    }

    override suspend fun updateDeviceUi(deviceId: String, ui: DoorUi): Result<Unit> = runCatching {
        database.getReference("devices")
            .child(deviceId)
            .child("ui")
            .setValue(
                mapOf(
                    "color" to ui.color.wireValue,
                    "icon" to ui.icon.wireValue
                )
            )
            .await()
        Unit
    }

    override suspend fun revokeAndRemoveDevice(deviceId: String, users: List<UserAccessRecord>): Result<Unit> =
        runCatching {
            val ownerUid = database.getReference("accessControl/deviceOwners")
                .child(deviceId)
                .get()
                .await()
                .getValue(String::class.java)

            val updates = mutableMapOf<String, Any?>(
                "deviceDirectory/$deviceId" to null,
                "devices/$deviceId" to null,
                "adoptionInvites/$deviceId" to null,
                "pendingAdoptions/$deviceId" to null
            )
            if (!ownerUid.isNullOrBlank()) {
                updates["accessControl/devices/$ownerUid"] = null
                updates["accessControl/deviceOwners/$deviceId"] = null
            }
            for (u in users) {
                if (!u.isAdmin && u.devices.containsKey(deviceId)) {
                    updates["accessControl/users/${u.uid}/devices/$deviceId"] = null
                    updates["accessControl/managers/${u.uid}/$deviceId"] = null
                }
            }
            database.reference.updateChildren(updates).await()
            Unit
        }
}
