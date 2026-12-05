package cc.ptoe.easytier.compose.ui

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cc.ptoe.easytier.compose.R
import cc.ptoe.easytier.compose.core.EasyTierRuntimeCoordinator
import cc.ptoe.easytier.compose.core.ProfileValidator
import cc.ptoe.easytier.compose.core.ValidationMessage
import cc.ptoe.easytier.compose.core.restoreConfiguredRoot
import cc.ptoe.easytier.compose.core.restoreRuntimeSafely
import cc.ptoe.easytier.compose.data.ConfigServerSettings
import cc.ptoe.easytier.compose.data.EasyTierProfile
import cc.ptoe.easytier.compose.data.GlobalSettings
import cc.ptoe.easytier.compose.data.GlobalSettingsRepository
import cc.ptoe.easytier.compose.data.ProfileRepository
import cc.ptoe.easytier.compose.data.RuntimeState
import cc.ptoe.easytier.compose.data.RuntimeStatus
import cc.ptoe.easytier.compose.data.TunMode
import cc.ptoe.easytier.compose.tile.TileAction
import cc.ptoe.easytier.compose.tile.TilePolicy
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class EasyTierUiState(
    val profiles: List<EasyTierProfile> = emptyList(),
    val selectedProfileId: String? = null,
    val draft: EasyTierProfile? = null,
    val runtime: RuntimeStatus = RuntimeStatus.Stopped,
    val fieldErrors: Map<String, ValidationMessage> = emptyMap(),
    val globalSettings: GlobalSettings = GlobalSettings(),
)

class EasyTierViewModel(
    private val repository: ProfileRepository,
    private val coordinator: EasyTierRuntimeCoordinator,
    private val globalSettingsRepository: GlobalSettingsRepository,
) : ViewModel() {
    private val selectedId = MutableStateFlow<String?>(null)
    private val draft = MutableStateFlow<EasyTierProfile?>(null)
    private val errors = MutableStateFlow<Map<String, ValidationMessage>>(emptyMap())
    private val globalSettings = MutableStateFlow(GlobalSettings())
    private val connectionCommand = Mutex()
    private val restoration: Job
    private data class ProfileInputs(
        val profiles: List<EasyTierProfile>,
        val persistedSelection: String?,
        val localSelection: String?,
        val editing: EasyTierProfile?,
    )

    private val profileInputs = combine(
        repository.profiles,
        repository.selectedProfileId,
        selectedId,
        draft,
    ) { profiles, persistedSelection, localSelection, editing ->
        ProfileInputs(profiles, persistedSelection, localSelection, editing)
    }

    val state: StateFlow<EasyTierUiState> = combine(
        profileInputs,
        coordinator.status,
        errors,
        globalSettings,
    ) { inputs, runtime, fieldErrors, settings ->
        EasyTierUiState(
            profiles = inputs.profiles,
            selectedProfileId = inputs.localSelection
                ?: inputs.persistedSelection
                ?: inputs.profiles.firstOrNull()?.id,
            draft = inputs.editing,
            runtime = runtime,
            fieldErrors = fieldErrors,
            globalSettings = settings,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), EasyTierUiState())


    init {
        viewModelScope.launch {
            globalSettingsRepository.settings.collect { globalSettings.value = it }
        }
        // On app launch, try to adopt an EasyTier instance left running by a previous
        // process or BootCompletedReceiver. Two attach paths:
        //  1. attachRunningInstance: in-process EasyTier core (VPN_SERVICE / no_tun mode
        //     started by BootCompletedReceiver while the app process was still alive).
        //  2. attachOrphanRoot: reconnect to a ROOT_TUN daemon and query its runtime.
        //     libsu may request root/start a helper; observation never starts a tunnel.
        //     Skip root binding entirely when no Root configuration is saved.
        // Wait for saved profiles/settings before reconciling the actual instance.
        restoration = viewModelScope.launch {
            restoreRuntimeSafely(onFailure = { Log.w("EasyTierViewModel", "Runtime restoration unavailable", it) }) {
                val profiles = repository.profiles.first()
                val settings = globalSettingsRepository.settings.first()
                coordinator.attachRunningInstance(settings) { id -> profiles.firstOrNull { it.id == id } }
                restoreConfiguredRoot(profiles) {
                    coordinator.attachOrphanRoot { id -> profiles.firstOrNull { it.id == id } }
                }
            }
        }
    }

    fun selectProfile(id: String?) = viewModelScope.launch { selectedId.value = id; repository.select(id) }
    fun beginCreate() { draft.value = repository.newProfile(); errors.value = emptyMap() }
    fun beginCreateConfigServer() {
        draft.value = repository.newProfile().copy(configServer = ConfigServerSettings())
        errors.value = emptyMap()
    }
    fun beginEdit(profile: EasyTierProfile) { draft.value = profile; errors.value = emptyMap() }
    fun discardDraft() { draft.value = null; errors.value = emptyMap() }
    fun updateDraft(transform: (EasyTierProfile) -> EasyTierProfile) { draft.value = draft.value?.let(transform) }

    fun saveDraft() = viewModelScope.launch {
        val value = draft.value ?: return@launch
        val settings = globalSettings.value
        val validation = withContext(Dispatchers.IO) {
            ProfileValidator().validate(value, settings)
        }
        // Validation suspends: never save or report errors for a replaced draft.
        if (draft.value !== value || globalSettings.value != settings) return@launch
        if (state.value.runtime.profileId == value.id && state.value.runtime.state in setOf(RuntimeState.STARTING, RuntimeState.RUNNING)) {
            errors.value = mapOf("form" to ValidationMessage.Resource(R.string.error_disconnect_before_save))
            return@launch
        }
        if (validation.isNotEmpty()) { errors.value = validation; return@launch }
        repository.save(value)
        selectedId.value = value.id
        repository.select(value.id)
        draft.value = null
        errors.value = emptyMap()
    }

    fun delete(profile: EasyTierProfile) = viewModelScope.launch {
        if (state.value.runtime.profileId == profile.id && state.value.runtime.state != RuntimeState.STOPPED) return@launch
        repository.delete(profile.id)
    }

    fun updateTunMode(mode: TunMode) = viewModelScope.launch {
        val profile = selectedProfile() ?: return@launch
        if (state.value.runtime.state in setOf(RuntimeState.STARTING, RuntimeState.RUNNING)) return@launch
        val updated = profile.copy(tunMode = mode)
        repository.save(updated)
        draft.value = draft.value?.takeIf { it.id == updated.id }?.copy(tunMode = mode)
    }

    fun updateStartOnBoot(enabled: Boolean) = viewModelScope.launch {
        val profile = selectedProfile() ?: return@launch
        val updated = profile.copy(startOnBoot = enabled)
        repository.save(updated)
        draft.value = draft.value?.takeIf { it.id == updated.id }?.copy(startOnBoot = enabled)
    }

    fun updateGlobalSettings(settings: GlobalSettings) = viewModelScope.launch {
        Log.d(TAG, "updateGlobalSettings: $settings")
        // Optimistic update: reflect the change immediately so toggles respond
        // without waiting for the DataStore write round-trip. The repository
        // collector then stays in sync with the persisted value.
        globalSettings.value = settings
        globalSettingsRepository.update(settings)
    }

    fun connect() = viewModelScope.launch { performTileAction(TileAction.CONNECT) }

    internal fun launchTileAction(command: TileAction, onMissingProfile: () -> Unit) = viewModelScope.launch {
        if (!performTileAction(command)) onMissingProfile()
    }

    /** False means no saved profile; duplicate or obsolete commands are harmless. */
    internal suspend fun performTileAction(command: TileAction): Boolean {
        if (!connectionCommand.tryLock()) return true
        try {
            restoration.join()
            if (!TilePolicy.accept(command, coordinator.status.value.state)) return true
            val resolved = if (command == TileAction.RECOVER_AND_TOGGLE)
                TilePolicy.action(coordinator.status.value.state) else command
            if (resolved == TileAction.DISCONNECT) {
                coordinator.stop()
            } else {
                val profiles = repository.profiles.first()
                val id = selectedId.value ?: repository.selectedProfileId.first()
                val profile = TilePolicy.selectedProfile(profiles, id) ?: return false
                coordinator.start(profile, globalSettingsRepository.settings.first())
            }
            return true
        } finally {
            connectionCommand.unlock()
        }
    }
    fun disconnect() = viewModelScope.launch { coordinator.stop() }
    fun resetProfiles() = viewModelScope.launch { coordinator.stop(); repository.reset(); selectedId.value = null }
    private fun selectedProfile() = state.value.profiles.firstOrNull { it.id == state.value.selectedProfileId }

    companion object {
        private const val TAG = "EasyTierSettings"
    }
}
