package com.example.data.repository

import android.content.Context
import android.os.Build
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.core.model.EnginePreferences
import com.example.core.model.SpeedUnit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.enginePrefsDataStore: DataStore<Preferences> by preferencesDataStore(name = "cipherbeam_prefs")

class PreferencesRepository(private val context: Context) {

    private object Keys {
        val DEVICE_NAME = stringPreferencesKey("device_name")
        val LISTEN_PORT = intPreferencesKey("listen_port")
        val SPEED_UNIT = stringPreferencesKey("speed_unit")
        val CHUNK_SIZE_KB = intPreferencesKey("chunk_size_kb")
        val SOCKET_BUFFER_KB = intPreferencesKey("socket_buffer_kb")
        val PARALLEL_LANES = intPreferencesKey("parallel_lanes")
        val AUTO_ACCEPT = booleanPreferencesKey("auto_accept")
        val DARK_THEME = booleanPreferencesKey("dark_theme")
    }

    private val defaultName: String = Build.MODEL?.takeIf { it.isNotBlank() }?.take(24) ?: "Android Device"

    val preferencesFlow: Flow<EnginePreferences> = context.enginePrefsDataStore.data.map { prefs ->
        val unitName = prefs[Keys.SPEED_UNIT] ?: SpeedUnit.MB_PER_SEC.name
        val speedUnit = SpeedUnit.entries.firstOrNull { it.name == unitName } ?: SpeedUnit.MB_PER_SEC
        EnginePreferences(
            deviceName = prefs[Keys.DEVICE_NAME] ?: defaultName,
            listenPort = prefs[Keys.LISTEN_PORT] ?: 42880,
            speedUnit = speedUnit,
            chunkSizeKb = prefs[Keys.CHUNK_SIZE_KB] ?: 1024,
            socketBufferKb = prefs[Keys.SOCKET_BUFFER_KB] ?: 4096,
            parallelLanes = prefs[Keys.PARALLEL_LANES] ?: 4,
            autoAcceptTransfers = prefs[Keys.AUTO_ACCEPT] ?: false,
            darkThemeEnabled = prefs[Keys.DARK_THEME] ?: true
        )
    }

    suspend fun updateDeviceName(name: String) {
        val cleaned = name.trim().take(28).ifBlank { defaultName }
        context.enginePrefsDataStore.edit { it[Keys.DEVICE_NAME] = cleaned }
    }

    suspend fun updateListenPort(port: Int) {
        val clamped = port.coerceIn(1024, 65535)
        context.enginePrefsDataStore.edit { it[Keys.LISTEN_PORT] = clamped }
    }

    suspend fun updateSpeedUnit(unit: SpeedUnit) {
        context.enginePrefsDataStore.edit { it[Keys.SPEED_UNIT] = unit.name }
    }

    suspend fun updateChunkSizeKb(chunkKb: Int) {
        context.enginePrefsDataStore.edit { it[Keys.CHUNK_SIZE_KB] = chunkKb.coerceIn(64, 2048) }
    }

    suspend fun updateSocketBufferKb(bufferKb: Int) {
        context.enginePrefsDataStore.edit { it[Keys.SOCKET_BUFFER_KB] = bufferKb.coerceIn(256, 8192) }
    }

    suspend fun updateParallelLanes(lanes: Int) {
        context.enginePrefsDataStore.edit { it[Keys.PARALLEL_LANES] = lanes.coerceIn(1, 8) }
    }

    suspend fun updateAutoAccept(enabled: Boolean) {
        context.enginePrefsDataStore.edit { it[Keys.AUTO_ACCEPT] = enabled }
    }

    suspend fun updateDarkTheme(enabled: Boolean) {
        context.enginePrefsDataStore.edit { it[Keys.DARK_THEME] = enabled }
    }
}
