package com.voidnullvalue.icseelocal.storage

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.appSettingsDataStore by preferencesDataStore(name = "app_settings")

/**
 * App-wide (not per-camera) preferences. Nothing sensitive here -- plain
 * DataStore booleans, same policy as the non-sensitive camera fields.
 */
class AppSettingsStore(private val context: Context) {

    val pipEnabled: Flow<Boolean> = context.appSettingsDataStore.data
        .map { it[PIP_ENABLED_KEY] ?: true }

    suspend fun setPipEnabled(enabled: Boolean) {
        context.appSettingsDataStore.edit { it[PIP_ENABLED_KEY] = enabled }
    }

    private companion object {
        val PIP_ENABLED_KEY = booleanPreferencesKey("pip_enabled")
    }
}
