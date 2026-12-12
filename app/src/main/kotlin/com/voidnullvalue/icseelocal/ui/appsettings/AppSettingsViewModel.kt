package com.voidnullvalue.icseelocal.ui.appsettings

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.voidnullvalue.icseelocal.config.DvrIpClient
import com.voidnullvalue.icseelocal.model.CameraDescriptor
import com.voidnullvalue.icseelocal.session.CameraCredentials
import com.voidnullvalue.icseelocal.storage.AppSettingsStore
import com.voidnullvalue.icseelocal.storage.CameraStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers

data class AppSettingsUiState(
    val pipEnabled: Boolean = true,
    val cameras: List<CameraDescriptor> = emptyList(),
    val selectedCameraId: String? = null,
    val clockBusy: Boolean = false,
    val clockStatus: String? = null,
)

class AppSettingsViewModel(application: Application) : AndroidViewModel(application) {
    private val settingsStore = AppSettingsStore(application)
    private val cameraStore = CameraStore(application)

    private val _state = MutableStateFlow(AppSettingsUiState())
    val state: StateFlow<AppSettingsUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            settingsStore.pipEnabled.collect { enabled ->
                _state.value = _state.value.copy(pipEnabled = enabled)
            }
        }
    }

    val cameras: StateFlow<List<CameraDescriptor>> = cameraStore.cameras
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun setPipEnabled(enabled: Boolean) {
        _state.value = _state.value.copy(pipEnabled = enabled)
        viewModelScope.launch { settingsStore.setPipEnabled(enabled) }
    }

    fun selectCamera(cameraId: String) {
        _state.value = _state.value.copy(selectedCameraId = cameraId, clockStatus = null)
    }

    /**
     * Sets the selected device's clock to the phone's current local time.
     * Explicit user action only (App settings → Set clock): overwriting an
     * NTP-managed NVR clock is a user-visible surprise, so this never runs
     * automatically.
     */
    fun setCameraClock() {
        val s = _state.value
        val camera = cameras.value.firstOrNull { it.id == s.selectedCameraId } ?: return
        if (s.clockBusy) return
        viewModelScope.launch {
            _state.value = s.copy(clockBusy = true, clockStatus = "Connecting to ${camera.host}…")
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val creds = cameraStore.credentialsFor(camera.id) ?: CameraCredentials("", "")
                    val client = DvrIpClient(camera.host, camera.dvripPort)
                    // Blank password is a real credential for the factory admin.
                    client.setDeviceTime(creds.username, creds.password)
                        ?: throw Exception("login or command failed")
                }
            }
            _state.value = _state.value.copy(
                clockBusy = false,
                clockStatus = result.fold(
                    onSuccess = { now -> "Clock set to $now on ${camera.displayName}" },
                    onFailure = { "Set clock failed: ${it.message ?: it.javaClass.simpleName}" },
                ),
            )
        }
    }
}
