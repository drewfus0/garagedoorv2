package com.garagedoor.v2.car

import android.content.Intent
import android.content.pm.ApplicationInfo
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.model.Action
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.validation.HostValidator
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.garagedoor.v2.BuildConfig
import com.garagedoor.v2.GarageApp
import com.garagedoor.v2.data.CloudSyncState
import com.garagedoor.v2.data.ControlRoute
import com.garagedoor.v2.data.DoorState
import com.garagedoor.v2.data.GarageDevice
import com.garagedoor.v2.data.ToggleOutcome
import com.garagedoor.v2.ui.drawableRes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

/**
 * Android Auto CarAppService with strict HostValidator allowlist in release builds.
 */
class GarageCarAppService : CarAppService() {

    override fun createHostValidator(): HostValidator {
        val isDebuggable = BuildConfig.DEBUG &&
            (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        return if (isDebuggable) {
            HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
        } else {
            HostValidator.Builder(applicationContext)
                .addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample)
                .build()
        }
    }

    override fun onCreateSession(): Session = GarageCarSession()
}

class GarageCarSession : Session() {
    override fun onCreateScreen(intent: Intent): Screen = GarageCarScreen(carContext)
}

class GarageCarScreen(carContext: CarContext) : Screen(carContext), DefaultLifecycleObserver {
    private val app = carContext.applicationContext as GarageApp
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var cloudState: CloudSyncState = CloudSyncState.Loading
    private var devices: List<GarageDevice> = emptyList()
    private var observeJob: Job? = null
    private var nsdAcquired = false

    init {
        lifecycle.addObserver(this)
    }

    override fun onStart(owner: LifecycleOwner) {
        if (!nsdAcquired) {
            app.nsdDiscovery.start()
            nsdAcquired = true
        }
        val cloudFlow = if (app.authRepository.currentUser != null) {
            app.firebaseDataSource.observeDevices()
        } else {
            flowOf(CloudSyncState.Idle)
        }
        observeJob?.cancel()
        observeJob = scope.launch {
            app.garageRepository.observeMergedDevices(cloudFlow).collect { (state, list) ->
                cloudState = state
                devices = list
                invalidate()
            }
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        observeJob?.cancel()
        observeJob = null
        if (nsdAcquired) {
            app.nsdDiscovery.stop()
            nsdAcquired = false
        }
    }

    override fun onDestroy(owner: LifecycleOwner) {
        observeJob?.cancel()
        observeJob = null
        scope.cancel()
        if (nsdAcquired) {
            app.nsdDiscovery.stop()
            nsdAcquired = false
        }
    }

    override fun onGetTemplate(): Template {
        // Android Auto requires a signed-in phone. Sign-out also deletes stored LAN secrets.
        if (app.authRepository.currentUser == null) {
            return MessageTemplate.Builder("Sign in on your phone to control your garage doors.")
                .setTitle("RainbowGarage v2")
                .setHeaderAction(Action.APP_ICON)
                .build()
        }

        if (cloudState is CloudSyncState.PermissionDenied && devices.isEmpty()) {
            return MessageTemplate.Builder("Account not yet allowlisted. Open the phone app to view your UID.")
                .setTitle("RainbowGarage v2")
                .setHeaderAction(Action.APP_ICON)
                .build()
        }

        val listBuilder = ItemList.Builder()
            .setNoItemsMessage("No garage doors discovered yet")

        for (device in devices.take(6)) {
            val stateLabel = when (device.doorState) {
                DoorState.OPEN -> "OPEN"
                DoorState.CLOSED -> "CLOSED"
                DoorState.UNKNOWN -> "UNKNOWN"
            }
            val online = device.canUseLan || device.isOnline()
            val statusLine = if (online) {
                val routeLabel = if (device.canUseLan) "Local" else "Cloud"
                "$stateLabel · $routeLabel"
            } else {
                "Offline · Last: $stateLabel"
            }
            val canToggle = device.accessLevel.canToggle
            val tint = CarColor.createCustom(device.ui.color.lightArgb, device.ui.color.darkArgb)
            val carIcon = CarIcon.Builder(
                IconCompat.createWithResource(carContext, device.ui.icon.drawableRes())
            ).setTint(tint).build()

            val rowBuilder = Row.Builder()
                .setTitle(device.name)
                .setImage(carIcon, Row.IMAGE_TYPE_ICON)
                .addText(statusLine + if (canToggle) "" else " · View only")
            if (canToggle) {
                rowBuilder.setOnClickListener { triggerToggle(device) }
            }
            listBuilder.addItem(rowBuilder.build())
        }

        return ListTemplate.Builder()
            .setTitle("Doors")
            .setHeaderAction(Action.APP_ICON)
            .setSingleList(listBuilder.build())
            .build()
    }

    private fun triggerToggle(device: GarageDevice) {
        scope.launch {
            val msg = when (val outcome = app.garageRepository.toggleDoor(device)) {
                is ToggleOutcome.Success -> {
                    val via = if (outcome.route == ControlRoute.LAN_DIRECT) "LAN" else "Cloud"
                    "${device.name}: Toggled ($via)"
                }
                is ToggleOutcome.Cooldown -> "${device.name}: Cooling down"
                is ToggleOutcome.Error -> "${device.name}: ${outcome.message}"
                is ToggleOutcome.Unconfirmed -> "${device.name}: No confirmation, door may have moved"
            }
            CarToast.makeText(carContext, msg, CarToast.LENGTH_SHORT).show()
        }
    }
}
