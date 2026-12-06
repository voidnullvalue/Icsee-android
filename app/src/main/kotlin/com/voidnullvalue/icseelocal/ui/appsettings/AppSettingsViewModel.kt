package com.voidnullvalue.icseelocal.ui.appsettings

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.voidnullvalue.icseelocal.storage.AppSettingsStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class AppSettingsUiState(
    val pipEnabled: Boolean = true,
)

class AppSettingsViewModel(application: Application) : AndroidViewModel(application) {
    private val store = AppSettingsStore(application)

    private val _state = MutableStateFlow(AppSettingsUiState())
    val state: StateFlow<AppSettingsUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            store.pipEnabled.collect { enabled ->
                _state.value = _state.value.copy(pipEnabled = enabled)
            }
        }
    }

    fun setPipEnabled(enabled: Boolean) {
        _state.value = _state.value.copy(pipEnabled = enabled)
        viewModelScope.launch { store.setPipEnabled(enabled) }
    }
}
