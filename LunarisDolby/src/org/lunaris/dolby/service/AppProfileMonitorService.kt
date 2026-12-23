/*
 * Copyright (C) 2024-2025 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.service

import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import org.lunaris.dolby.DolbyConstants
import org.lunaris.dolby.R
import org.lunaris.dolby.data.AppProfileManager
import org.lunaris.dolby.data.DolbyRepository
import org.lunaris.dolby.utils.ToastHelper
import java.util.concurrent.atomic.AtomicReference

class AppProfileMonitorService : Service() {

    private lateinit var workerThread: HandlerThread
    private lateinit var handler: Handler
    private lateinit var appProfileManager: AppProfileManager
    private lateinit var dolbyRepository: DolbyRepository
    private lateinit var audioManager: AudioManager
    private val powerManager: PowerManager by lazy {
        getSystemService(Context.POWER_SERVICE) as PowerManager
    }
    private val lastPackageName = AtomicReference<String?>(null)
    private var originalProfile: Int = -1
    private var isMonitoring = false
    private var pendingSwitchRunnable: Runnable? = null
    private var hasOriginalProfile = false
    private var isAppProfileApplied = false
    private var needsWideLookback = true

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    handler.post {
                        handler.removeCallbacks(checkForegroundAppRunnable)
                        pendingSwitchRunnable?.let { handler.removeCallbacks(it) }
                        pendingSwitchRunnable = null
                    }
                }
                Intent.ACTION_SCREEN_ON -> {
                    handler.post {
                        if (isMonitoring) {
                            needsWideLookback = true
                            handler.removeCallbacks(checkForegroundAppRunnable)
                            handler.post(checkForegroundAppRunnable)
                        }
                    }
                }
            }
        }
    }

    private val checkForegroundAppRunnable = object : Runnable {
        override fun run() {
            checkForegroundApp()
            if (isMonitoring && powerManager.isInteractive) {
                handler.postDelayed(this, CHECK_INTERVAL)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        workerThread = HandlerThread("AppProfileMonitor").apply { start() }
        handler = Handler(workerThread.looper)
        appProfileManager = AppProfileManager(this)
        dolbyRepository = DolbyRepository.getInstance(this)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        val screenFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        registerReceiver(screenStateReceiver, screenFilter, Context.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        handler.post {
            when (action) {
                ACTION_START_MONITORING -> {
                    captureOriginalProfile()
                    startMonitoring()
                }
                ACTION_STOP_MONITORING -> stopMonitoring()
                else -> {
                    val prefs = getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
                    if (prefs.getBoolean(PREF_MONITORING_ENABLED, false)) {
                        captureOriginalProfile()
                        startMonitoring()
                    } else {
                        stopSelf()
                    }
                }
            }
        }
        return START_STICKY
    }

    private fun captureOriginalProfile() {
        if (hasOriginalProfile) return

        val prefs = getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
        val persisted = prefs.getInt(PREF_ORIGINAL_PROFILE, -1)
        if (persisted >= 0) {
            originalProfile = persisted
            isAppProfileApplied = prefs.getBoolean(PREF_APP_PROFILE_APPLIED, false)
            DolbyConstants.dlog(
                TAG,
                "Recovered original profile from prefs: $originalProfile (applied: $isAppProfileApplied)"
            )
        } else {
            originalProfile = prefs.getString(DolbyConstants.PREF_PROFILE, "0")?.toIntOrNull() ?: 0
            isAppProfileApplied = false
            prefs.edit()
                .putInt(PREF_ORIGINAL_PROFILE, originalProfile)
                .putBoolean(PREF_APP_PROFILE_APPLIED, false)
                .apply()
            DolbyConstants.dlog(TAG, "Captured original profile: $originalProfile")
        }
        hasOriginalProfile = true
    }

    private fun startMonitoring() {
        if (!isMonitoring) {
            isMonitoring = true
            needsWideLookback = true
            DolbyConstants.dlog(TAG, "Started monitoring foreground app (original profile: $originalProfile)")
            if (powerManager.isInteractive) {
                handler.removeCallbacks(checkForegroundAppRunnable)
                handler.post(checkForegroundAppRunnable)
            }
        }
    }

    private fun restoreOriginalProfileIfNeeded(reason: String) {
        if (!isAppProfileApplied || !hasOriginalProfile || originalProfile < 0) {
            DolbyConstants.dlog(
                TAG,
                "No app profile active to restore ($reason, applied=$isAppProfileApplied, hasOriginal=$hasOriginalProfile, profile=$originalProfile)"
            )
            return
        }

        val prefs = getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
        val currentProfile = prefs.getString(DolbyConstants.PREF_PROFILE, "0")?.toIntOrNull() ?: 0
        if (currentProfile != originalProfile) {
            DolbyConstants.dlog(TAG, "Restoring original profile $originalProfile ($reason, current: $currentProfile)")
            dolbyRepository.setCurrentProfile(originalProfile)
        } else {
            DolbyConstants.dlog(TAG, "Already on original profile $originalProfile ($reason)")
        }

        isAppProfileApplied = false
        prefs.edit().putBoolean(PREF_APP_PROFILE_APPLIED, false).apply()
    }

    private fun stopMonitoring(stopService: Boolean = true) {
        if (isMonitoring) {
            isMonitoring = false
            handler.removeCallbacks(checkForegroundAppRunnable)
            pendingSwitchRunnable?.let { handler.removeCallbacks(it) }
            pendingSwitchRunnable = null
            DolbyConstants.dlog(TAG, "Stopped monitoring foreground app")
        }

        if (stopService) {
            restoreOriginalProfileIfNeeded("monitoring stopped")
            getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
                .edit()
                .remove(PREF_ORIGINAL_PROFILE)
                .putBoolean(PREF_APP_PROFILE_APPLIED, false)
                .apply()
            hasOriginalProfile = false
            isAppProfileApplied = false
            stopSelf()
        }
    }

    private fun isHeadphoneConnected(): Boolean {
        return try {
            val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            devices.any { device ->
                device.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    device.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    device.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    device.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                    device.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    device.type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                    device.type == AudioDeviceInfo.TYPE_BLE_BROADCAST
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error checking headphone connection", e)
            false
        }
    }

    private fun checkForegroundApp() {
        try {
            val prefs = getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
            val headphoneOnlyMode = prefs.getBoolean("app_profile_headphone_only", false)

            if (headphoneOnlyMode && !isHeadphoneConnected()) {
                if (isAppProfileApplied) {
                    DolbyConstants.dlog(TAG, "Headphones disconnected, restoring original profile")
                    restoreOriginalProfileIfNeeded("headphones disconnected")
                } else {
                    DolbyConstants.dlog(
                        TAG,
                        "Headphone-only mode enabled but no headphones connected, skipping profile switch"
                    )
                }
                lastPackageName.set(null)
                needsWideLookback = true
                pendingSwitchRunnable?.let { handler.removeCallbacks(it) }
                pendingSwitchRunnable = null
                return
            }

            if (!powerManager.isInteractive) {
                return
            }

            val windowMs = if (needsWideLookback) INITIAL_EVENT_QUERY_WINDOW else EVENT_QUERY_WINDOW
            needsWideLookback = false
            val packageName = getForegroundPackage(windowMs) ?: return

            val previousPackage = lastPackageName.getAndSet(packageName)
            if (packageName == previousPackage) {
                return
            }

            DolbyConstants.dlog(TAG, "Foreground app changed: $previousPackage -> $packageName")

            pendingSwitchRunnable?.let { handler.removeCallbacks(it) }
            pendingSwitchRunnable = Runnable {
                try {
                    val headphoneOnly = prefs.getBoolean("app_profile_headphone_only", false)
                    if (headphoneOnly && !isHeadphoneConnected()) {
                        DolbyConstants.dlog(TAG, "Headphones disconnected, aborting profile switch")
                        lastPackageName.set(null)
                        needsWideLookback = true
                        restoreOriginalProfileIfNeeded("headphones disconnected")
                        return@Runnable
                    }

                    val assignedProfile = appProfileManager.getAppProfile(packageName)
                    val showToasts = prefs.getBoolean("app_profile_show_toasts", true)

                    if (assignedProfile >= 0) {
                        if (!isAppProfileApplied) {
                            originalProfile = prefs.getString(DolbyConstants.PREF_PROFILE, "0")?.toIntOrNull() ?: 0
                            prefs.edit()
                                .putInt(PREF_ORIGINAL_PROFILE, originalProfile)
                                .putBoolean(PREF_APP_PROFILE_APPLIED, true)
                                .apply()
                            hasOriginalProfile = true
                            isAppProfileApplied = true
                        }
                        DolbyConstants.dlog(TAG, "Switching to profile $assignedProfile for $packageName")
                        dolbyRepository.setCurrentProfile(assignedProfile)
                        DolbyConstants.dlog(TAG, "App profile active - original profile remains: $originalProfile")

                        if (showToasts) {
                            val profileName = getProfileName(assignedProfile)
                            val appName = getAppName(packageName)
                            ToastHelper.showToast(
                                this@AppProfileMonitorService,
                                "Dolby: $profileName ($appName)"
                            )
                        }
                    } else {
                        restoreOriginalProfileIfNeeded("foreground app $packageName")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error switching profile", e)
                } finally {
                    pendingSwitchRunnable = null
                }
            }

            handler.postDelayed(pendingSwitchRunnable!!, SWITCH_DELAY)
        } catch (e: Exception) {
            Log.e(TAG, "Error checking foreground app", e)
        }
    }

    private fun getForegroundPackage(windowMs: Long): String? {
        val usageStatsManager = getSystemService(UsageStatsManager::class.java) ?: return null
        val currentTime = System.currentTimeMillis()

        val usageEvents = usageStatsManager.queryEvents(currentTime - windowMs, currentTime) ?: return null
        val event = UsageEvents.Event()

        var lastPackage: String? = null

        while (usageEvents.hasNextEvent()) {
            usageEvents.getNextEvent(event)
            if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED) {
                val resumedPackage = event.packageName
                if (!resumedPackage.isNullOrEmpty()) {
                    lastPackage = resumedPackage
                }
            }
        }

        return lastPackage
    }

    private fun getProfileName(profile: Int): String {
        val profiles = resources.getStringArray(R.array.dolby_profile_entries)
        val profileValues = resources.getStringArray(R.array.dolby_profile_values)

        return try {
            val index = profileValues.indexOfFirst { it.toInt() == profile }
            if (index >= 0) profiles[index] else "Unknown"
        } catch (e: Exception) {
            "Unknown"
        }
    }

    private fun getAppName(packageName: String): String {
        return try {
            val appInfo = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(appInfo).toString()
        } catch (e: Exception) {
            packageName
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        DolbyConstants.dlog(TAG, "Service destroyed")
        try {
            unregisterReceiver(screenStateReceiver)
        } catch (_: IllegalArgumentException) {
        }
        isMonitoring = false
        handler.removeCallbacksAndMessages(null)
        pendingSwitchRunnable = null
        hasOriginalProfile = false
        isAppProfileApplied = false
        workerThread.quitSafely()
    }

    companion object {
        private const val TAG = "AppProfileMonitor"
        private const val CHECK_INTERVAL = 2000L
        private const val EVENT_QUERY_WINDOW = 4000L
        private const val INITIAL_EVENT_QUERY_WINDOW = 60_000L
        private const val SWITCH_DELAY = 300L

        private const val PREF_MONITORING_ENABLED = "app_profile_monitoring_enabled"
        private const val PREF_ORIGINAL_PROFILE = "app_profile_original_profile"
        private const val PREF_APP_PROFILE_APPLIED = "app_profile_applied"

        const val ACTION_START_MONITORING = "org.lunaris.dolby.START_MONITORING"
        const val ACTION_STOP_MONITORING = "org.lunaris.dolby.STOP_MONITORING"

        fun startMonitoring(context: Context) {
            val intent = Intent(context, AppProfileMonitorService::class.java).apply {
                action = ACTION_START_MONITORING
            }
            context.startService(intent)
        }

        fun stopMonitoring(context: Context) {
            val intent = Intent(context, AppProfileMonitorService::class.java).apply {
                action = ACTION_STOP_MONITORING
            }
            context.startService(intent)
        }
    }
}
