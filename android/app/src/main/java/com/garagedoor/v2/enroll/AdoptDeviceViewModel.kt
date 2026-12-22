package com.garagedoor.v2.enroll

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Proof check of one pending record against the sticker password typed for its device. */
enum class ProofState { UNKNOWN, VERIFIED, MISMATCH }

data class AdoptionRow(
    val deviceId: String,
    val invite: AdoptionInvite?,
    val pending: PendingAdoption?,
    val proof: ProofState
)

data class AdoptDeviceUiState(
    val rows: List<AdoptionRow> = emptyList(),
    val busy: Boolean = false,
    val message: String? = null,
    val error: String? = null
)

/**
 * Admin screen for self-registering adoption (design phase 3). Sticker passwords live only in this
 * view model's memory; a resumed adoption (other phone, web) asks for it again.
 */
class AdoptDeviceViewModel(
    private val repo: AdoptionRepository = AdoptionRepository()
) : ViewModel() {
    companion object {
        val WINDOWS = listOf(15 to "15 minutes", 60 to "1 hour", 240 to "4 hours", 1440 to "24 hours")
        const val DEFAULT_WINDOW_MINUTES = 60
    }

    private val _state = MutableStateFlow(AdoptDeviceUiState())
    val state: StateFlow<AdoptDeviceUiState> = _state.asStateFlow()

    private val passwords = mutableMapOf<String, String>()
    private var latest = AdoptionSnapshot(emptyList(), emptyList())
    private var cleanedUp = false

    init {
        viewModelScope.launch {
            repo.observe().collect { result ->
                result.onSuccess { snap ->
                    latest = snap
                    if (!cleanedUp) {
                        cleanedUp = true
                        launch { repo.cleanup(snap) }
                    }
                    rebuild()
                }.onFailure { e -> _state.update { it.copy(error = e.message) } }
            }
        }
    }

    private fun rebuild() {
        val ids = (latest.invites.map { it.deviceId } + latest.pending.map { it.deviceId }).toSortedSet()
        val rows = ids.map { id ->
            val pending = latest.pending.firstOrNull { it.deviceId == id }
            val password = passwords[id]
            val proof = when {
                pending == null || password == null -> ProofState.UNKNOWN
                AdoptionProof.matches(password, id, pending.uid, pending.proof) -> ProofState.VERIFIED
                else -> ProofState.MISMATCH
            }
            AdoptionRow(id, latest.invites.firstOrNull { it.deviceId == id }, pending, proof)
        }
        _state.update { it.copy(rows = rows) }
    }

    fun clearMessages() = _state.update { it.copy(message = null, error = null) }

    private fun run(block: suspend () -> Unit) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(error = e.message ?: e.javaClass.simpleName) }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    fun openWindow(deviceId: String, setupPassword: String, minutes: Int) {
        val id = deviceId.trim().lowercase()
        val pw = setupPassword.trim().lowercase()
        when {
            !AdoptionProof.isValidDeviceId(id) ->
                _state.update { it.copy(error = "The device ID is 6 hex characters (0-9, a-f), as on the sticker.") }
            pw.isNotEmpty() && !AdoptionProof.isValidSetupPassword(pw) ->
                _state.update { it.copy(error = "If provided, the setup WiFi password must be 16 hex characters (0-9, a-f).") }
            else -> run {
                repo.openInvite(id, minutes)
                if (pw.isNotEmpty()) passwords[id] = pw else passwords.remove(id)
                rebuild()
                _state.update { it.copy(message = "Adoption window open for $id.") }
            }
        }
    }

    fun verify(deviceId: String, setupPassword: String) {
        val pw = setupPassword.trim().lowercase()
        if (!AdoptionProof.isValidSetupPassword(pw)) {
            _state.update { it.copy(error = "The setup WiFi password is 16 hex characters (0-9, a-f).") }
            return
        }
        passwords[deviceId] = pw
        rebuild()
    }

    fun approve(row: AdoptionRow, name: String) {
        val pending = row.pending ?: return
        if (row.proof == ProofState.MISMATCH) return
        run {
            repo.approve(pending, name)
            passwords.remove(row.deviceId)
            _state.update {
                it.copy(message = "Adopted ${name.trim().ifEmpty { row.deviceId }}. It comes online within about 15 seconds.")
            }
        }
    }

    fun close(deviceId: String) = run {
        repo.close(deviceId)
        passwords.remove(deviceId)
    }
}
