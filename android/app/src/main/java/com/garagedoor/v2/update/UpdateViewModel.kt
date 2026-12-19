package com.garagedoor.v2.update

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.garagedoor.v2.BuildConfig
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

sealed interface UpdateUiState {
    data object Hidden : UpdateUiState
    data class Offer(val update: AvailableUpdate) : UpdateUiState
    data class Downloading(val update: AvailableUpdate, val progress: Float) : UpdateUiState
    data class NeedsPermission(val update: AvailableUpdate, val apk: File) : UpdateUiState
    data class Installing(val update: AvailableUpdate) : UpdateUiState
    data class Failed(val update: AvailableUpdate, val message: String) : UpdateUiState
}

/** Checks for an update once per app process and runs the download/install flow. */
class UpdateViewModel(app: Application) : AndroidViewModel(app) {
    private val installer = UpdateInstaller(app)
    private val _state = MutableStateFlow<UpdateUiState>(UpdateUiState.Hidden)
    val state: StateFlow<UpdateUiState> = _state.asStateFlow()
    private var downloadJob: Job? = null

    init {
        if (BuildConfig.SELF_UPDATE) viewModelScope.launch {
            val update = UpdateChecker(
                manifestUrl = BuildConfig.UPDATE_MANIFEST_URL,
                installedVersionCode = BuildConfig.VERSION_CODE,
                installedVariant = BuildConfig.BUILD_TYPE,
            ).check()
            if (update != null) _state.value = UpdateUiState.Offer(update)
        }
        viewModelScope.launch {
            InstallResultReceiver.installError.collect { error ->
                val current = _state.value
                if (error == null || current !is UpdateUiState.Installing) return@collect
                InstallResultReceiver.clearError()
                _state.value = if (error == InstallResultReceiver.INSTALL_CANCELLED) {
                    UpdateUiState.Offer(current.update)
                } else {
                    UpdateUiState.Failed(current.update, error)
                }
            }
        }
    }

    /** True when the update can be installed from inside the app (else: download in the browser). */
    fun canInstallInApp(update: AvailableUpdate): Boolean = update.sha256 != null && !update.requiresReinstall

    fun dismiss() {
        downloadJob?.cancel()
        _state.value = UpdateUiState.Hidden
    }

    fun startUpdate(update: AvailableUpdate) {
        if (downloadJob?.isActive == true) return
        downloadJob = viewModelScope.launch {
            _state.value = UpdateUiState.Downloading(update, 0f)
            val apk = try {
                installer.download(update) { p ->
                    val current = _state.value
                    if (current is UpdateUiState.Downloading) _state.value = current.copy(progress = p)
                }
            } catch (e: java.io.IOException) {
                _state.value = UpdateUiState.Failed(update, e.message ?: "Download failed")
                return@launch
            }
            if (installer.canInstall()) {
                install(update, apk)
            } else {
                _state.value = UpdateUiState.NeedsPermission(update, apk)
            }
        }
    }

    fun openPermissionSettings() = installer.openInstallPermissionSettings()

    /** Called when the app comes back to the foreground, e.g. from the permission screen. */
    fun onResume() {
        val current = _state.value
        if (current is UpdateUiState.NeedsPermission && installer.canInstall()) {
            viewModelScope.launch { install(current.update, current.apk) }
        }
    }

    private suspend fun install(update: AvailableUpdate, apk: File) {
        InstallResultReceiver.clearError()
        _state.value = UpdateUiState.Installing(update)
        try {
            installer.install(apk)
        } catch (e: java.io.IOException) {
            _state.value = UpdateUiState.Failed(update, e.message ?: "Install failed")
        }
    }
}
