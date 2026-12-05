package com.gemeli.app.core.security

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

private val Context.gemeliDataStore: DataStore<Preferences> by preferencesDataStore(name = "gemeli_vault")

enum class ThemeMode {
    SYSTEM,
    LIGHT,
    DARK
}

data class RouterProfile(
    val routerKey: String,
    val gatewayIp: String,
    val modelName: String,
    val driverId: String,
    val username: String,
    val password: String,
    val savedAt: Long
)

data class AppPreferences(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val biometricEnabled: Boolean = false,
    val skippedUpdateVersion: String = ""
)

/**
 * Stores router credentials encrypted via AndroidKeyStore AES-256-GCM inside DataStore.
 * Zero plaintext passwords are ever written to disk.
 */
class EncryptedCredentialStore(private val context: Context) {

    private object Keys {
        val PROFILES_JSON = stringPreferencesKey("router_profiles_v1")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val BIOMETRIC_ENABLED = booleanPreferencesKey("biometric_enabled")
        val SKIPPED_UPDATE_VERSION = stringPreferencesKey("skipped_update_version")
    }

    val preferencesFlow: Flow<AppPreferences> = context.gemeliDataStore.data.map { prefs ->
        val theme = prefs[Keys.THEME_MODE]?.let {
            runCatching { ThemeMode.valueOf(it) }.getOrNull()
        } ?: ThemeMode.SYSTEM
        AppPreferences(
            themeMode = theme,
            biometricEnabled = prefs[Keys.BIOMETRIC_ENABLED] ?: false,
            skippedUpdateVersion = prefs[Keys.SKIPPED_UPDATE_VERSION] ?: ""
        )
    }

    val savedProfilesFlow: Flow<List<RouterProfile>> = context.gemeliDataStore.data.map { prefs ->
        parseProfiles(prefs[Keys.PROFILES_JSON])
    }

    suspend fun getProfile(routerKey: String): RouterProfile? {
        val prefs = context.gemeliDataStore.data.first()
        return parseProfiles(prefs[Keys.PROFILES_JSON]).firstOrNull { it.routerKey == routerKey }
    }

    suspend fun saveProfile(profile: RouterProfile) {
        val encryptedPass = CryptoManager.encrypt(profile.password)
        context.gemeliDataStore.edit { prefs ->
            val current = parseProfilesRaw(prefs[Keys.PROFILES_JSON])
                .filterNot { it.optString("routerKey") == profile.routerKey }
                .toMutableList()

            val obj = JSONObject().apply {
                put("routerKey", profile.routerKey)
                put("gatewayIp", profile.gatewayIp)
                put("modelName", profile.modelName)
                put("driverId", profile.driverId)
                put("username", profile.username)
                put("encryptedPassword", encryptedPass)
                put("savedAt", profile.savedAt)
            }
            current.add(0, obj)
            val array = JSONArray()
            current.forEach { array.put(it) }
            prefs[Keys.PROFILES_JSON] = array.toString()
        }
    }

    suspend fun deleteProfile(routerKey: String) {
        context.gemeliDataStore.edit { prefs ->
            val filtered = parseProfilesRaw(prefs[Keys.PROFILES_JSON])
                .filterNot { it.optString("routerKey") == routerKey }
            val array = JSONArray()
            filtered.forEach { array.put(it) }
            prefs[Keys.PROFILES_JSON] = array.toString()
        }
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.gemeliDataStore.edit { prefs ->
            prefs[Keys.THEME_MODE] = mode.name
        }
    }

    suspend fun setBiometricEnabled(enabled: Boolean) {
        context.gemeliDataStore.edit { prefs ->
            prefs[Keys.BIOMETRIC_ENABLED] = enabled
        }
    }

    suspend fun setSkippedUpdateVersion(versionName: String) {
        context.gemeliDataStore.edit { prefs ->
            prefs[Keys.SKIPPED_UPDATE_VERSION] = versionName
        }
    }

    private fun parseProfilesRaw(raw: String?): List<JSONObject> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    add(array.getJSONObject(i))
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun parseProfiles(raw: String?): List<RouterProfile> {
        return parseProfilesRaw(raw).mapNotNull { obj ->
            runCatching {
                val encPass = obj.optString("encryptedPassword", "")
                val decrypted = if (encPass.isNotEmpty()) CryptoManager.decrypt(encPass) else ""
                RouterProfile(
                    routerKey = obj.getString("routerKey"),
                    gatewayIp = obj.getString("gatewayIp"),
                    modelName = obj.optString("modelName", "راوتر محلي"),
                    driverId = obj.optString("driverId", "fallback_webview"),
                    username = obj.getString("username"),
                    password = decrypted,
                    savedAt = obj.optLong("savedAt", 0L)
                )
            }.getOrNull()
        }
    }
}
