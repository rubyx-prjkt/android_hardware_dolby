/*
 * Copyright (C) 2026 tranQuila-Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.data

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioDeviceInfo
import org.lunaris.dolby.DolbyConstants

class DeviceStateManager(private val context: Context) {

    fun deviceKey(device: AudioDeviceInfo): String {
        return when (device.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_BLE_BROADCAST -> {
                val addr = device.address?.takeIf { it.isNotBlank() } ?: "unknown"
                "bt_${addr.replace(":", "_")}"
            }
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired_headphones"
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE -> "usb_dac"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "builtin_speaker"
            else -> "device_type_${device.type}"
        }
    }

    fun deviceDisplayName(device: AudioDeviceInfo): String {
        val productName = device.productName?.toString()?.takeIf { it.isNotBlank() }
        return when (device.type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Phone Speaker"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> productName ?: "Wired Headphones"
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE -> productName ?: "USB Audio"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_BLE_BROADCAST -> productName ?: "Bluetooth Device"
            else -> productName ?: "Audio Device"
        }
    }

    fun saveSnapshot(deviceKey: String, repository: DolbyRepository) {
        val profile = repository.getCurrentProfile()
        val profiles = repository.getProfileIds()
        val editor = getDevicePrefs(deviceKey).edit().clear()

        editor.putInt(KEY_VERSION, SNAPSHOT_VERSION)
        editor.putBoolean(KEY_DOLBY_ENABLED, repository.getDolbyEnabled())
        editor.putInt(KEY_PROFILE, profile)
        editor.putString(KEY_PROFILES, profiles.joinToString(","))

        profiles.forEach { p ->
            val prefix = profilePrefix(p)
            repository.exportProfilePrefs(p).forEach { (key, value) ->
                val fullKey = "$prefix$key"
                when (value) {
                    is Boolean -> editor.putBoolean(fullKey, value)
                    is Int -> editor.putInt(fullKey, value)
                    is String -> editor.putString(fullKey, value)
                    is Long -> editor.putLong(fullKey, value)
                    is Float -> editor.putFloat(fullKey, value)
                }
            }
        }

        editor.apply()
        DolbyConstants.dlog(
            TAG,
            "Snapshot saved for device=$deviceKey profile=$profile profiles=${profiles.size} v=$SNAPSHOT_VERSION"
        )
    }

    fun restoreSnapshot(deviceKey: String, repository: DolbyRepository): Boolean {
        val prefs = getDevicePrefs(deviceKey)

        if (!prefs.contains(KEY_VERSION)) {
            DolbyConstants.dlog(TAG, "No snapshot for device=$deviceKey")
            return false
        }

        val storedVersion = prefs.getInt(KEY_VERSION, -1)
        if (storedVersion != SNAPSHOT_VERSION) {
            DolbyConstants.dlog(
                TAG,
                "Snapshot version mismatch for $deviceKey: stored=$storedVersion current=$SNAPSHOT_VERSION — discarding"
            )
            clearSnapshot(deviceKey)
            return false
        }

        return try {
            val enabled = prefs.getBoolean(KEY_DOLBY_ENABLED, true)
            val profile = prefs.getInt(KEY_PROFILE, 0)
            val profiles = prefs.getString(KEY_PROFILES, null)
                ?.split(",")
                ?.mapNotNull { it.toIntOrNull() }
                ?.takeIf { it.isNotEmpty() }
                ?: repository.getProfileIds()

            val allEntries = prefs.all
            profiles.forEach { p ->
                val prefix = profilePrefix(p)
                val profileEntries = mutableMapOf<String, Any?>()
                allEntries.forEach { (fullKey, value) ->
                    if (fullKey.startsWith(prefix)) {
                        profileEntries[fullKey.removePrefix(prefix)] = value
                    }
                }
                repository.importProfilePrefs(p, profileEntries)
            }

            repository.applyRestoredSnapshotState(enabled, profile)

            DolbyConstants.dlog(
                TAG,
                "Snapshot restored for device=$deviceKey profile=$profile profiles=${profiles.size} v=$storedVersion"
            )
            true
        } catch (e: Exception) {
            DolbyConstants.dlog(
                TAG,
                "Failed to restore snapshot for $deviceKey: ${e.message} — discarding"
            )
            clearSnapshot(deviceKey)
            false
        }
    }

    fun hasSnapshot(deviceKey: String): Boolean {
        val prefs = getDevicePrefs(deviceKey)
        return prefs.contains(KEY_VERSION) &&
            prefs.getInt(KEY_VERSION, -1) == SNAPSHOT_VERSION
    }

    fun clearSnapshot(deviceKey: String) {
        context.deleteSharedPreferences("device_state_$deviceKey")
        DolbyConstants.dlog(TAG, "Snapshot cleared for device=$deviceKey")
    }

    fun getAllDeviceKeys(): List<String> {
        val dir = context.filesDir.parentFile?.let {
            java.io.File(it, "shared_prefs")
        } ?: return emptyList()
        return dir.listFiles()
            ?.filter { it.name.startsWith("device_state_") && it.name.endsWith(".xml") }
            ?.map { it.name.removePrefix("device_state_").removeSuffix(".xml") }
            ?: emptyList()
    }

    fun clearAllSnapshots(): Int {
        val keys = getAllDeviceKeys()
        keys.forEach { clearSnapshot(it) }
        return keys.size
    }

    private fun getDevicePrefs(deviceKey: String): SharedPreferences =
        context.getSharedPreferences("device_state_$deviceKey", Context.MODE_PRIVATE)

    private fun profilePrefix(profile: Int): String = "p${profile}_"

    companion object {
        private const val TAG = "DeviceStateManager"

        const val SNAPSHOT_VERSION = 3

        private const val KEY_VERSION = "snapshot_version"
        private const val KEY_DOLBY_ENABLED = "enabled"
        private const val KEY_PROFILE = "profile"
        private const val KEY_PROFILES = "profiles"
    }
}
