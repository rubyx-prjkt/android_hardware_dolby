/*
 * SPDX-FileCopyrightText: 2026 kenway214
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Log
import org.lunaris.dolby.DolbyConstants
import org.lunaris.dolby.data.DeviceStateManager
import org.lunaris.dolby.data.DolbyRepository
import java.util.concurrent.Executor

class DolbyEffectService : Service() {

    private val audioManager by lazy { getSystemService(AudioManager::class.java) }
    private val dolbyPrefs: SharedPreferences by lazy {
        getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
    }
    private val isDeviceStateMemoryEnabled: Boolean
        get() = dolbyPrefs.getBoolean(
            DolbyConstants.PREF_DEVICE_STATE_MEMORY,
            !dolbyPrefs.getBoolean("app_profile_monitoring_enabled", false)
        )
    private val isAutoPresetEnabled: Boolean
        get() = dolbyPrefs.getBoolean(DolbyConstants.PREF_AUTO_PRESET, true)

    private lateinit var workerThread: HandlerThread
    private lateinit var workerHandler: Handler
    private lateinit var workerExecutor: Executor
    private lateinit var repository: DolbyRepository
    private lateinit var deviceStateManager: DeviceStateManager
    private var previousActiveDevice: AudioDeviceInfo? = null
    private var hadActivePlayback = false
    private var communicationBypassActive = false
    private var initialized = false

    private val restoreAfterCommunication = object : Runnable {
        override fun run() {
            if (!communicationBypassActive) return

            if (audioManager.mode != AudioManager.MODE_NORMAL) {
                Log.d(TAG, "Audio mode is ${audioManager.mode}, delaying Dolby restore")
                workerHandler.postDelayed(this, COMMUNICATION_RESTORE_RETRY_MS)
                return
            }

            Log.d(TAG, "Communication route settle window ended, restoring Dolby state")
            repository.setCommunicationBypassActive(false)
            communicationBypassActive = false

            val currentDevice = getCurrentOutputDevice()
            if (currentDevice?.id != previousActiveDevice?.id) {
                handleDeviceChange()
            } else {
                repository.updateSpeakerState()
                repository.applySavedState()
            }
        }
    }

    private val modeChangedListener = AudioManager.OnModeChangedListener { mode ->
        Log.d(TAG, "Audio mode changed: $mode")
        workerHandler.removeCallbacks(restoreAfterCommunication)

        if (isCommunicationMode(mode)) {
            enterCommunicationBypass()
        } else if (mode == AudioManager.MODE_NORMAL && communicationBypassActive) {
            Log.d(
                TAG,
                "Communication ended, keeping Dolby bypassed for ${COMMUNICATION_RESTORE_DELAY_MS}ms"
            )
            workerHandler.postDelayed(restoreAfterCommunication, COMMUNICATION_RESTORE_DELAY_MS)
        }
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) {
            Log.d(TAG, "Devices added: ${addedDevices.map { it.debugString() }}")
            if (communicationBypassActive) {
                Log.d(TAG, "Deferring device state change while communication bypass is active")
                return
            }
            handleDeviceChange()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) {
            Log.d(TAG, "Devices removed: ${removedDevices.map { it.debugString() }}")
            if (communicationBypassActive) {
                Log.d(TAG, "Skipping device snapshot while communication bypass is active")
                return
            }
            handleDeviceChange()
        }
    }

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            if (communicationBypassActive) {
                Log.d(TAG, "Skipping playback-triggered Dolby restore during communication bypass")
                return
            }

            val isActive = configs?.any { it.isActive } == true
            val playbackStarted = isActive && !hadActivePlayback
            hadActivePlayback = isActive
            if (getCurrentOutputDevice()?.id != previousActiveDevice?.id) {
                handleDeviceChange()
            } else if (playbackStarted) {
                repository.ensureSavedStateIfNeeded()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        workerThread = HandlerThread("DolbyEffectService").apply { start() }
        workerHandler = Handler(workerThread.looper)
        workerExecutor = Executor { runnable -> workerHandler.post(runnable) }
        repository = DolbyRepository.getInstance(this)
        deviceStateManager = DeviceStateManager(this)

        communicationBypassActive = isCommunicationMode(audioManager.mode)
        repository.setCommunicationBypassActive(communicationBypassActive)
        previousActiveDevice = getCurrentOutputDevice()

        audioManager.registerAudioDeviceCallback(audioDeviceCallback, workerHandler)
        audioManager.registerAudioPlaybackCallback(playbackCallback, workerHandler)
        audioManager.addOnModeChangedListener(workerExecutor, modeChangedListener)
        Log.d(TAG, "Dolby effect service created")
    }

    private fun enterCommunicationBypass() {
        if (!communicationBypassActive) {
            Log.d(TAG, "Entering communication mode, bypassing Dolby without changing user state")
        }

        communicationBypassActive = true
        repository.setCommunicationBypassActive(true)
        repository.applySavedState()
    }

    private fun isCommunicationMode(mode: Int): Boolean {
        return mode == AudioManager.MODE_IN_COMMUNICATION ||
            mode == AudioManager.MODE_IN_CALL
    }

    private fun initializeCurrentDevice() {
        initialized = true
        if (communicationBypassActive) {
            Log.d(TAG, "Service started in communication mode, bypassing Dolby")
            repository.applySavedState()
            return
        }

        val currentDevice = getCurrentOutputDevice()
        previousActiveDevice = currentDevice
        repository.updateSpeakerState()

        if (currentDevice != null && isDeviceStateMemoryEnabled) {
            val key = deviceStateManager.deviceKey(currentDevice)
            Log.d(TAG, "Initializing device state for: $key")
            val restored = deviceStateManager.restoreSnapshot(key, repository)
            if (!restored) {
                if (isAutoPresetEnabled) {
                    repository.getAutoPresetResId(currentDevice)?.let { presetResId ->
                        repository.applyBuiltInPresetToAllProfiles(presetResId)
                    }
                }
                repository.applySavedState()
                deviceStateManager.saveSnapshot(key, repository)
            }
        } else {
            repository.applySavedState()
        }
    }

    private fun handleDeviceChange() {
        if (communicationBypassActive) {
            Log.d(TAG, "Deferring device change while communication bypass is active")
            return
        }

        val newDevice = getCurrentOutputDevice()
        val oldDevice = previousActiveDevice

        if (oldDevice?.id == newDevice?.id) {
            repository.updateSpeakerState()
            return
        }

        if (oldDevice != null && isDeviceStateMemoryEnabled) {
            val oldKey = deviceStateManager.deviceKey(oldDevice)
            Log.d(TAG, "Saving snapshot for previous device: $oldKey")
            deviceStateManager.saveSnapshot(oldKey, repository)
        }

        repository.updateSpeakerState()

        if (newDevice != null) {
            val newKey = deviceStateManager.deviceKey(newDevice)
            if (isDeviceStateMemoryEnabled) {
                Log.d(TAG, "Restoring snapshot for new device: $newKey")
                val restored = deviceStateManager.restoreSnapshot(newKey, repository)
                if (!restored) {
                    Log.d(TAG, "First time device, applying default state")
                    val autoPresetResId = if (isAutoPresetEnabled) {
                        repository.getAutoPresetResId(newDevice)
                    } else {
                        null
                    }
                    if (autoPresetResId != null) {
                        repository.applyBuiltInPresetToAllProfiles(autoPresetResId)
                    } else if (oldDevice != null) {
                        repository.resetEqualizerGainsAllProfiles()
                    }
                    repository.applySavedState()
                    deviceStateManager.saveSnapshot(newKey, repository)
                }
            } else {
                Log.d(TAG, "Device state memory disabled, applying saved state")
                repository.applySavedState()
            }
            previousActiveDevice = newDevice
        } else {
            repository.applySavedState()
            previousActiveDevice = null
        }
    }

    private fun getCurrentOutputDevice(): AudioDeviceInfo? {
        val routedDevice = try {
            audioManager
                .getDevicesForAttributes(ATTRIBUTES_MEDIA)
                .firstOrNull()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to get active media route", e)
            null
        } ?: return null

        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val routedAddress = routedDevice.address.orEmpty()

        return outputs.firstOrNull { device ->
            device.isSink &&
                device.type == routedDevice.type &&
                (routedAddress.isEmpty() || device.address == routedAddress)
        } ?: outputs.firstOrNull { device ->
            device.isSink && device.type == routedDevice.type
        }.also { device ->
            if (device == null) {
                Log.w(
                    TAG,
                    "Unable to map active media route: " +
                        "type=${routedDevice.type}, address=${routedDevice.address}"
                )
            }
        }
    }

    private fun AudioDeviceInfo.debugString(): String =
        "name=$productName,type=$type,id=$id,address=$address,isSink=$isSink"

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val skipSnapshotRestore = intent?.getBooleanExtra(EXTRA_SKIP_SNAPSHOT_RESTORE, false) == true
        workerHandler.post {
            if (isCommunicationMode(audioManager.mode)) {
                initialized = true
                enterCommunicationBypass()
            } else if (skipSnapshotRestore) {
                initialized = true
                val currentDevice = getCurrentOutputDevice()
                previousActiveDevice = currentDevice
                repository.updateSpeakerState()
                repository.applySavedState()
                if (currentDevice != null && isDeviceStateMemoryEnabled) {
                    deviceStateManager.saveSnapshot(deviceStateManager.deviceKey(currentDevice), repository)
                }
            } else if (!initialized) {
                initializeCurrentDevice()
            } else if (!communicationBypassActive) {
                repository.applySavedState()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        audioManager.removeOnModeChangedListener(modeChangedListener)
        audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
        audioManager.unregisterAudioPlaybackCallback(playbackCallback)

        workerHandler.removeCallbacksAndMessages(null)
        if (!communicationBypassActive && isDeviceStateMemoryEnabled) {
            previousActiveDevice?.let { device ->
                val key = deviceStateManager.deviceKey(device)
                deviceStateManager.saveSnapshot(key, repository)
            }
        }
        repository.setCommunicationBypassActive(false)
        workerThread.quitSafely()
        Log.d(TAG, "Dolby effect service destroyed")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "DolbyEffectService"
        private const val COMMUNICATION_RESTORE_DELAY_MS = 8_000L
        private const val COMMUNICATION_RESTORE_RETRY_MS = 1_000L
        private const val EXTRA_SKIP_SNAPSHOT_RESTORE = "skip_snapshot_restore"

        private val ATTRIBUTES_MEDIA = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        fun start(context: Context, skipSnapshotRestore: Boolean = false) {
            val intent = Intent(context, DolbyEffectService::class.java).apply {
                putExtra(EXTRA_SKIP_SNAPSHOT_RESTORE, skipSnapshotRestore)
            }
            context.startService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, DolbyEffectService::class.java)
            context.stopService(intent)
        }
    }
}
