/*
 * Copyright (C) 2024-2025 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import org.lunaris.dolby.service.AppProfileMonitorService
import org.lunaris.dolby.service.DolbyEffectService

class BootCompletedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        Log.d(TAG, "Received intent: ${intent.action}")
        when (intent.action) {
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_BOOT_COMPLETED -> {
                try {
                    val prefs = context.getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
                    val isDeviceMemory = prefs.getBoolean(
                        DolbyConstants.PREF_DEVICE_STATE_MEMORY,
                        !prefs.getBoolean("app_profile_monitoring_enabled", false)
                    )
                    if (prefs.getBoolean(DolbyConstants.PREF_ENABLE, true) || isDeviceMemory) {
                        DolbyEffectService.start(context)
                    }

                    if (prefs.getBoolean("app_profile_monitoring_enabled", false)) {
                        AppProfileMonitorService.startMonitoring(context)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to initialize Dolby", e)
                }
            }
        }
    }

    companion object {
        private const val TAG = "Dolby-Boot"
    }
}
