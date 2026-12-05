package com.mychat.app.data.local

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import java.security.MessageDigest
import java.security.SecureRandom

private val Context.dataStore by preferencesDataStore(name = "mychat_prefs")

class TokenManager(private val context: Context) {

    companion object {
        val TOKEN_KEY = stringPreferencesKey("auth_token")
        val USER_ID_KEY = stringPreferencesKey("user_id")
        val USERNAME_KEY = stringPreferencesKey("username")
        val SERVER_URL_KEY = stringPreferencesKey("server_url")
        val SCREENSHOT_BLOCK_KEY = booleanPreferencesKey("screenshot_block")
        val SHAKE_TO_DELETE_KEY = booleanPreferencesKey("shake_to_delete")
        val SHAKE_DELETE_MODE_KEY = stringPreferencesKey("shake_delete_mode")
        val SHAKE_SENSITIVITY_KEY = stringPreferencesKey("shake_sensitivity")
        val SHAKE_SELECTED_USERS_KEY = stringPreferencesKey("shake_selected_users")
        val APP_LOCK_KEY = booleanPreferencesKey("app_lock_enabled")
        val APP_LOCK_PIN_KEY = stringPreferencesKey("app_lock_pin") // legacy raw key, migrated on save
        val APP_LOCK_PIN_HASH_KEY = stringPreferencesKey("app_lock_pin_hash")
        val APP_LOCK_PIN_SALT_KEY = stringPreferencesKey("app_lock_pin_salt")
        val PINNED_CHATS_KEY = stringPreferencesKey("pinned_chats")
        val ARCHIVED_CHATS_KEY = stringPreferencesKey("archived_chats")
        val INCOGNITO_KEYBOARD_KEY = booleanPreferencesKey("incognito_keyboard")
        val CACHED_SETTINGS_KEY = stringPreferencesKey("cached_user_settings")
    }

    val tokenFlow: Flow<String?> = context.dataStore.data.map { prefs ->
        prefs[TOKEN_KEY]
    }

    val userIdFlow: Flow<String?> = context.dataStore.data.map { prefs ->
        prefs[USER_ID_KEY]
    }

    val usernameFlow: Flow<String?> = context.dataStore.data.map { prefs ->
        prefs[USERNAME_KEY]
    }

    val serverUrlFlow: Flow<String?> = context.dataStore.data.map { prefs ->
        prefs[SERVER_URL_KEY]
    }

    val screenshotBlockFlow: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[SCREENSHOT_BLOCK_KEY] ?: true // Default to true for native security
    }

    val shakeToDeleteFlow: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[SHAKE_TO_DELETE_KEY] ?: true
    }

    val shakeDeleteModeFlow: Flow<String> = context.dataStore.data.map { prefs ->
        prefs[SHAKE_DELETE_MODE_KEY] ?: "current"
    }

    val shakeSensitivityFlow: Flow<String> = context.dataStore.data.map { prefs ->
        prefs[SHAKE_SENSITIVITY_KEY] ?: "medium"
    }

    val shakeSelectedUsersFlow: Flow<Set<String>> = context.dataStore.data.map { prefs ->
        prefs[SHAKE_SELECTED_USERS_KEY]?.split(",")?.filter { it.isNotBlank() }?.toSet() ?: emptySet()
    }

    val appLockFlow: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[APP_LOCK_KEY] ?: false
    }

    val hasAppLockPinFlow: Flow<Boolean> = context.dataStore.data.map { prefs ->
        !prefs[APP_LOCK_PIN_HASH_KEY].isNullOrBlank() || !prefs[APP_LOCK_PIN_KEY].isNullOrBlank()
    }

    val pinnedChatsFlow: Flow<Set<String>> = context.dataStore.data.map { prefs ->
        prefs[PINNED_CHATS_KEY]?.split(",")?.filter { it.isNotBlank() }?.toSet() ?: emptySet()
    }

    val archivedChatsFlow: Flow<Set<String>> = context.dataStore.data.map { prefs ->
        prefs[ARCHIVED_CHATS_KEY]?.split(",")?.filter { it.isNotBlank() }?.toSet() ?: emptySet()
    }

    val incognitoKeyboardFlow: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[INCOGNITO_KEYBOARD_KEY] ?: false
    }

    val cachedSettingsJsonFlow: Flow<String?> = context.dataStore.data.map { prefs ->
        prefs[CACHED_SETTINGS_KEY]
    }

    suspend fun saveCachedSettingsJson(json: String) {
        context.dataStore.edit { prefs ->
            prefs[CACHED_SETTINGS_KEY] = json
        }
    }

    suspend fun saveAppLock(enabled: Boolean, pin: String? = null) {
        context.dataStore.edit { prefs ->
            prefs[APP_LOCK_KEY] = enabled
            if (!pin.isNullOrBlank()) {
                val saltBytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
                val saltHex = saltBytes.joinToString("") { "%02x".format(it) }
                prefs[APP_LOCK_PIN_SALT_KEY] = saltHex
                prefs[APP_LOCK_PIN_HASH_KEY] = sha256Hex("$saltHex:$pin")
                prefs.remove(APP_LOCK_PIN_KEY)
            }
        }
    }

    suspend fun verifyAppLockPin(pin: String): Boolean {
        val prefs = context.dataStore.data.firstOrNull() ?: return false
        val storedHash = prefs[APP_LOCK_PIN_HASH_KEY]
        val storedSalt = prefs[APP_LOCK_PIN_SALT_KEY]
        if (!storedHash.isNullOrBlank() && !storedSalt.isNullOrBlank()) {
            return MessageDigest.isEqual(
                sha256Hex("$storedSalt:$pin").toByteArray(Charsets.UTF_8),
                storedHash.toByteArray(Charsets.UTF_8)
            )
        }
        val legacyPin = prefs[APP_LOCK_PIN_KEY]
        if (!legacyPin.isNullOrBlank() && legacyPin == pin) {
            saveAppLock(prefs[APP_LOCK_KEY] ?: true, pin)
            return true
        }
        return false
    }

    suspend fun togglePinnedChat(userId: String): Boolean {
        var nowPinned = false
        context.dataStore.edit { prefs ->
            val set = prefs[PINNED_CHATS_KEY]?.split(",")?.filter { it.isNotBlank() }?.toMutableSet() ?: mutableSetOf()
            if (set.contains(userId)) {
                set.remove(userId)
                nowPinned = false
            } else {
                set.add(userId)
                nowPinned = true
            }
            prefs[PINNED_CHATS_KEY] = set.joinToString(",")
        }
        return nowPinned
    }

    suspend fun toggleArchivedChat(userId: String): Boolean {
        var nowArchived = false
        context.dataStore.edit { prefs ->
            val set = prefs[ARCHIVED_CHATS_KEY]?.split(",")?.filter { it.isNotBlank() }?.toMutableSet() ?: mutableSetOf()
            if (set.contains(userId)) {
                set.remove(userId)
                nowArchived = false
            } else {
                set.add(userId)
                nowArchived = true
            }
            prefs[ARCHIVED_CHATS_KEY] = set.joinToString(",")
        }
        return nowArchived
    }

    suspend fun saveIncognitoKeyboard(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[INCOGNITO_KEYBOARD_KEY] = enabled
        }
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    suspend fun saveShakeSettings(
        enabled: Boolean,
        mode: String,
        sensitivity: String,
        selectedUsers: Set<String> = emptySet()
    ) {
        context.dataStore.edit { prefs ->
            prefs[SHAKE_TO_DELETE_KEY] = enabled
            prefs[SHAKE_DELETE_MODE_KEY] = mode
            prefs[SHAKE_SENSITIVITY_KEY] = sensitivity
            prefs[SHAKE_SELECTED_USERS_KEY] = selectedUsers.joinToString(",")
        }
    }

    suspend fun saveSession(token: String, userId: String, username: String) {
        context.dataStore.edit { prefs ->
            prefs[TOKEN_KEY] = token
            prefs[USER_ID_KEY] = userId
            prefs[USERNAME_KEY] = username
        }
    }

    suspend fun saveServerUrl(url: String) {
        context.dataStore.edit { prefs ->
            prefs[SERVER_URL_KEY] = url
        }
    }

    suspend fun saveScreenshotBlock(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[SCREENSHOT_BLOCK_KEY] = enabled
        }
    }

    suspend fun clearSession() {
        context.dataStore.edit { prefs ->
            prefs.remove(TOKEN_KEY)
            prefs.remove(USER_ID_KEY)
            prefs.remove(USERNAME_KEY)
            prefs.remove(CACHED_SETTINGS_KEY)
        }
    }
}
