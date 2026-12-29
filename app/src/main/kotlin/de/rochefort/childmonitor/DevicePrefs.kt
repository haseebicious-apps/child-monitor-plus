/*
 * This file is part of Child Monitor (v2.0 fork).
 * Modified 2026: Added persistent device identity, custom naming, 4-digit PIN
 * storage, trusted parent device list, and recent child device cache.
 *
 * Child Monitor is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Child Monitor is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Child Monitor. If not, see <http://www.gnu.org/licenses/>.
 */
package de.rochefort.childmonitor

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class TrustedParent(
    val id: String,
    val name: String,
    val token: String,
    val pairedAt: Long
)

data class RecentChild(
    val childId: String,
    val name: String,
    val address: String,
    val port: Int,
    val pinRequired: Boolean
)

class DevicePrefs(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val deviceId: String
        get() {
            var id = prefs.getString(KEY_DEVICE_ID, null)
            if (id.isNullOrBlank()) {
                id = UUID.randomUUID().toString()
                prefs.edit().putString(KEY_DEVICE_ID, id).apply()
            }
            return id
        }

    var deviceName: String
        get() {
            val saved = prefs.getString(KEY_DEVICE_NAME, null)
            return if (!saved.isNullOrBlank()) saved else defaultDeviceName()
        }
        set(value) {
            val cleaned = value.trim().take(40)
            if (cleaned.isEmpty()) {
                prefs.edit().remove(KEY_DEVICE_NAME).apply()
            } else {
                prefs.edit().putString(KEY_DEVICE_NAME, cleaned).apply()
            }
        }

    var childPin: String?
        get() = prefs.getString(KEY_CHILD_PIN, null)?.takeIf { it.length == 4 && it.all { c -> c.isDigit() } }
        set(value) {
            if (value.isNullOrEmpty()) {
                prefs.edit().remove(KEY_CHILD_PIN).apply()
            } else {
                prefs.edit().putString(KEY_CHILD_PIN, value).apply()
            }
        }

    fun isPinEnabled(): Boolean = childPin != null

    // --- Child device: trusted parents ---

    @Synchronized
    fun getTrustedParents(): List<TrustedParent> {
        val raw = prefs.getString(KEY_TRUSTED_PARENTS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = ArrayList<TrustedParent>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "")
                val name = obj.optString("name", "Parent Device")
                val token = obj.optString("token", "")
                val pairedAt = obj.optLong("pairedAt", 0L)
                if (id.isNotEmpty() && token.isNotEmpty()) {
                    list.add(TrustedParent(id, name, token, pairedAt))
                }
            }
            list
        } catch (e: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun verifyTrustedParent(clientId: String, token: String?, updatedName: String): TrustedParent? {
        if (clientId.isBlank() || token.isNullOrBlank()) return null
        val list = getTrustedParents()
        val match = list.firstOrNull { it.id == clientId && Protocol.constantTimeEquals(it.token, token) }
            ?: return null
        if (match.name != updatedName && updatedName.isNotBlank()) {
            addOrUpdateTrustedParent(clientId, updatedName, match.token)
            return match.copy(name = updatedName)
        }
        return match
    }

    @Synchronized
    fun addOrUpdateTrustedParent(clientId: String, name: String, token: String) {
        val current = getTrustedParents().filterNot { it.id == clientId }.toMutableList()
        current.add(0, TrustedParent(clientId, name.ifBlank { "Parent Device" }, token, System.currentTimeMillis()))
        saveTrustedParents(current)
    }

    @Synchronized
    fun removeTrustedParent(clientId: String) {
        val current = getTrustedParents().filterNot { it.id == clientId }
        saveTrustedParents(current)
    }

    @Synchronized
    fun clearAllTrustedParents() {
        prefs.edit().remove(KEY_TRUSTED_PARENTS).apply()
    }

    private fun saveTrustedParents(list: List<TrustedParent>) {
        val arr = JSONArray()
        for (item in list) {
            arr.put(
                JSONObject()
                    .put("id", item.id)
                    .put("name", item.name)
                    .put("token", item.token)
                    .put("pairedAt", item.pairedAt)
            )
        }
        prefs.edit().putString(KEY_TRUSTED_PARENTS, arr.toString()).apply()
    }

    // --- Parent device: saved auth tokens per childId ---

    fun getAuthTokenForChild(childId: String): String? {
        if (childId.isBlank()) return null
        return prefs.getString(KEY_CHILD_TOKEN_PREFIX + childId, null)
    }

    fun saveAuthTokenForChild(childId: String, token: String) {
        if (childId.isBlank() || token.isBlank()) return
        prefs.edit().putString(KEY_CHILD_TOKEN_PREFIX + childId, token).apply()
    }

    fun clearAuthTokenForChild(childId: String) {
        if (childId.isBlank()) return
        prefs.edit().remove(KEY_CHILD_TOKEN_PREFIX + childId).apply()
    }

    // --- Parent device: recent child device for instant reconnect ---

    var recentChild: RecentChild?
        get() {
            val raw = prefs.getString(KEY_RECENT_CHILD, null) ?: return null
            return try {
                val obj = JSONObject(raw)
                val address = obj.optString("address", "")
                val port = obj.optInt("port", Protocol.DEFAULT_STREAM_PORT)
                if (address.isBlank() || port <= 0) return null
                RecentChild(
                    childId = obj.optString("childId", ""),
                    name = obj.optString("name", address),
                    address = address,
                    port = port,
                    pinRequired = obj.optBoolean("pinRequired", false)
                )
            } catch (e: Exception) {
                null
            }
        }
        set(value) {
            if (value == null) {
                prefs.edit().remove(KEY_RECENT_CHILD).apply()
            } else {
                val obj = JSONObject()
                    .put("childId", value.childId)
                    .put("name", value.name)
                    .put("address", value.address)
                    .put("port", value.port)
                    .put("pinRequired", value.pinRequired)
                prefs.edit().putString(KEY_RECENT_CHILD, obj.toString()).apply()
            }
        }

    var lastManualAddress: String
        get() = prefs.getString(KEY_MANUAL_ADDRESS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_MANUAL_ADDRESS, value.trim()).apply()

    var lastManualPort: Int
        get() = prefs.getInt(KEY_MANUAL_PORT, Protocol.DEFAULT_STREAM_PORT)
        set(value) = prefs.edit().putInt(KEY_MANUAL_PORT, value).apply()

    // --- Theme settings ---

    var themeMode: String
        get() = prefs.getString(KEY_THEME_MODE, THEME_SYSTEM) ?: THEME_SYSTEM
        set(value) = prefs.edit().putString(KEY_THEME_MODE, value).apply()

    var childAlwaysDark: Boolean
        get() = prefs.getBoolean(KEY_CHILD_ALWAYS_DARK, true)
        set(value) = prefs.edit().putBoolean(KEY_CHILD_ALWAYS_DARK, value).apply()

    var remoteCameraEnabled: Boolean
        get() = prefs.getBoolean(KEY_REMOTE_CAMERA_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_REMOTE_CAMERA_ENABLED, value).apply()

    // Opt-in rear flash for tripod + red filter setups (OFF by default; requires safety test on child device)
    var remoteFlashEnabled: Boolean
        get() = prefs.getBoolean(KEY_REMOTE_FLASH_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_REMOTE_FLASH_ENABLED, value).apply()

    var hasPromptedStartupPermissions: Boolean
        get() = prefs.getBoolean(KEY_PROMPTED_PERMISSIONS, false)
        set(value) = prefs.edit().putBoolean(KEY_PROMPTED_PERMISSIONS, value).apply()

    var preferredVideoQuality: String
        get() = prefs.getString(KEY_PREFERRED_VIDEO_QUALITY, Protocol.QUALITY_AUTO) ?: Protocol.QUALITY_AUTO
        set(value) = prefs.edit().putString(KEY_PREFERRED_VIDEO_QUALITY, value).apply()

    // --- Parent device: Smart Auto-Volume Boost on cry/sound detection ---

    var autoBoostEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_BOOST_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_BOOST_ENABLED, value).apply()

    var autoBoostSensitivity: String
        get() = prefs.getString(KEY_AUTO_BOOST_SENSITIVITY, SoundSpikeDetector.Sensitivity.HIGH.id)
            ?: SoundSpikeDetector.Sensitivity.HIGH.id
        set(value) = prefs.edit().putString(KEY_AUTO_BOOST_SENSITIVITY, value).apply()

    var autoBoostTargetPercent: Int
        get() = prefs.getInt(KEY_AUTO_BOOST_TARGET_PCT, 85).coerceIn(50, 100)
        set(value) = prefs.edit().putInt(KEY_AUTO_BOOST_TARGET_PCT, value.coerceIn(50, 100)).apply()

    var autoBoostAutoRestore: Boolean
        get() = prefs.getBoolean(KEY_AUTO_BOOST_AUTO_RESTORE, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_BOOST_AUTO_RESTORE, value).apply()

    fun themeModeToNightMode(): Int {
        return when (themeMode) {
            THEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
            THEME_DARK -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
    }

    companion object {
        private const val PREFS_NAME = "child_monitor_v2_prefs"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_CHILD_PIN = "child_pin"
        private const val KEY_TRUSTED_PARENTS = "trusted_parents"
        private const val KEY_CHILD_TOKEN_PREFIX = "child_token_"
        private const val KEY_RECENT_CHILD = "recent_child"
        private const val KEY_MANUAL_ADDRESS = "manual_address"
        private const val KEY_MANUAL_PORT = "manual_port"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_CHILD_ALWAYS_DARK = "child_always_dark"
        private const val KEY_REMOTE_CAMERA_ENABLED = "remote_camera_enabled"
        private const val KEY_REMOTE_FLASH_ENABLED = "remote_flash_enabled"
        private const val KEY_PROMPTED_PERMISSIONS = "prompted_startup_permissions"
        private const val KEY_PREFERRED_VIDEO_QUALITY = "preferred_video_quality"
        private const val KEY_AUTO_BOOST_ENABLED = "auto_boost_enabled"
        private const val KEY_AUTO_BOOST_SENSITIVITY = "auto_boost_sensitivity"
        private const val KEY_AUTO_BOOST_TARGET_PCT = "auto_boost_target_pct"
        private const val KEY_AUTO_BOOST_AUTO_RESTORE = "auto_boost_auto_restore"

        const val THEME_SYSTEM = "system"
        const val THEME_LIGHT = "light"
        const val THEME_DARK = "dark"

        fun defaultDeviceName(): String {
            val model = Build.MODEL?.trim().orEmpty()
            return if (model.isNotEmpty()) model else "Android Device"
        }
    }
}
