/*
 * Copyright (C) 2024-2025 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.data

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import org.lunaris.dolby.DolbyConstants
import org.lunaris.dolby.DolbyConstants.DsParam
import org.lunaris.dolby.R
import org.lunaris.dolby.audio.DolbyAudioEffect
import org.lunaris.dolby.domain.models.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt

class DolbyRepository private constructor(context: Context) {

    private val context: Context = context.applicationContext
    private val audioManager = this.context.getSystemService(AudioManager::class.java)
    private val effectLock = Any()
    private var dolbyEffect: DolbyAudioEffect? = null
    
    private val defaultPrefs = this.context.getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
    private val presetsPrefs = this.context.getSharedPreferences(DolbyConstants.PREF_FILE_PRESETS, Context.MODE_PRIVATE)
    
    private val _isOnSpeaker = MutableStateFlow(checkIsOnSpeaker())
    val isOnSpeaker: StateFlow<Boolean> = _isOnSpeaker.asStateFlow()
    
    private val _currentProfile = MutableStateFlow(readSavedProfile() ?: 0)
    val currentProfile: StateFlow<Int> = _currentProfile.asStateFlow()

    val stereoWideningSupported = this.context.resources.getBoolean(R.bool.dolby_stereo_widening_supported)
    val volumeLevelerSupported = this.context.resources.getBoolean(R.bool.dolby_volume_leveler_supported)
    
    private var cachedPresets: List<EqualizerPreset>? = null
    private val presetCacheLock = Any()

    private fun createDolbyEffect(): DolbyAudioEffect {
        return try {
            DolbyAudioEffect(EFFECT_PRIORITY, audioSession = 0)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Failed to create Dolby effect: ${e.message}")
            throw e
        }
    }

    private fun getOrCreateEffect(): DolbyAudioEffect {
        return dolbyEffect ?: createDolbyEffect().also { dolbyEffect = it }
    }

    private fun ensureEffectControl(rethrowErrors: Boolean = false): DolbyAudioEffect {
        var effect = getOrCreateEffect()
        try {
            if (!effect.hasControl()) {
                DolbyConstants.dlog(TAG, "Lost audio effect control, recreating")
                try {
                    effect.release()
                } catch (e: Exception) {
                    DolbyConstants.dlog(TAG, "Error releasing stale effect: ${e.message}")
                }
                dolbyEffect = null
                effect = createDolbyEffect()
                dolbyEffect = effect
                val runtimeEnabled = defaultPrefs.getBoolean(DolbyConstants.PREF_ENABLE, true) &&
                    !shouldBypassDolbyProcessing()
                effect.dsOn = runtimeEnabled
                if (runtimeEnabled) {
                    restoreSavedProfileIfNeeded(effect)
                }
            }
        } catch (e: RuntimeException) {
            DolbyConstants.dlog(TAG, "Error checking effect: ${e.message}")
            if (rethrowErrors) throw e
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error checking effect: ${e.message}")
        }
        return effect
    }

    private fun readSavedProfile(): Int? {
        return defaultPrefs.getString(DolbyConstants.PREF_PROFILE, null)
            ?.toIntOrNull()
    }

    private fun isCommunicationMode(mode: Int = audioManager.mode): Boolean {
        return mode == AudioManager.MODE_IN_COMMUNICATION ||
            mode == AudioManager.MODE_IN_CALL
    }

    private fun shouldBypassDolbyProcessing(): Boolean {
        return communicationBypassForced || isCommunicationMode()
    }

    fun setCommunicationBypassActive(active: Boolean) {
        communicationBypassForced = active
        DolbyConstants.dlog(TAG, "Communication bypass active: $active")
    }

    private fun restoreSavedProfileIfNeeded(effect: DolbyAudioEffect) {
        val savedProfile = readSavedProfile() ?: 0
        if (effect.profile != savedProfile) {
            effect.profile = savedProfile
        }
        restoreProfilePreset(effect, savedProfile)
        applyProfileSettings(effect, savedProfile)
    }

    private fun applyProfileSettings(effect: DolbyAudioEffect, profile: Int) {
        val prefs = getProfilePrefs(profile)
        var firstError: RuntimeException? = null

        fun applyParam(block: () -> Unit) {
            try {
                block()
            } catch (e: RuntimeException) {
                if (firstError == null) firstError = e
                DolbyConstants.dlog(TAG, "Failed to apply parameter for profile $profile: ${e.message}")
            }
        }

        prefs.getString(DolbyConstants.PREF_IEQ, null)?.toIntOrNull()?.let { ieqPreset ->
            applyParam { effect.setDapParameter(DsParam.IEQ_PRESET, ieqPreset, profile) }
        }

        if (prefs.contains(DolbyConstants.PREF_HP_VIRTUALIZER)) {
            applyParam {
                effect.setDapParameter(
                    DsParam.HEADPHONE_VIRTUALIZER,
                    prefs.getBoolean(DolbyConstants.PREF_HP_VIRTUALIZER, false),
                    profile
                )
            }
        }

        if (prefs.contains(DolbyConstants.PREF_SPK_VIRTUALIZER)) {
            applyParam {
                effect.setDapParameter(
                    DsParam.SPEAKER_VIRTUALIZER,
                    prefs.getBoolean(DolbyConstants.PREF_SPK_VIRTUALIZER, false),
                    profile
                )
            }
        }

        if (stereoWideningSupported && prefs.contains(DolbyConstants.PREF_STEREO_WIDENING)) {
            applyParam {
                effect.setDapParameter(
                    DsParam.STEREO_WIDENING_AMOUNT,
                    prefs.getInt(DolbyConstants.PREF_STEREO_WIDENING, 32),
                    profile
                )
            }
        }

        if (prefs.contains(DolbyConstants.PREF_DIALOGUE)) {
            applyParam {
                effect.setDapParameter(
                    DsParam.DIALOGUE_ENHANCER_ENABLE,
                    prefs.getBoolean(DolbyConstants.PREF_DIALOGUE, false),
                    profile
                )
            }
        }

        if (prefs.contains(DolbyConstants.PREF_DIALOGUE_AMOUNT)) {
            applyParam {
                effect.setDapParameter(
                    DsParam.DIALOGUE_ENHANCER_AMOUNT,
                    prefs.getInt(DolbyConstants.PREF_DIALOGUE_AMOUNT, 6),
                    profile
                )
            }
        }

        if (prefs.contains(DolbyConstants.PREF_BASS)) {
            applyParam {
                effect.setDapParameter(
                    DsParam.BASS_ENHANCER_ENABLE,
                    prefs.getBoolean(DolbyConstants.PREF_BASS, false),
                    profile
                )
            }
        }

        if (volumeLevelerSupported && prefs.contains(DolbyConstants.PREF_VOLUME)) {
            applyParam {
                effect.setDapParameter(
                    DsParam.VOLUME_LEVELER_ENABLE,
                    prefs.getBoolean(DolbyConstants.PREF_VOLUME, false),
                    profile
                )
            }
        }

        firstError?.let { throw it }
        DolbyConstants.dlog(TAG, "Successfully restored saved settings for profile $profile")
    }

    fun ensureSavedStateIfNeeded() {
        synchronized(effectLock) {
            val effect = dolbyEffect
            if (effect != null) {
                try {
                    if (effect.hasControl()) {
                        val savedEnabled = defaultPrefs.getBoolean(DolbyConstants.PREF_ENABLE, true)
                        val runtimeEnabled = savedEnabled && !shouldBypassDolbyProcessing()
                        val savedProfile = readSavedProfile() ?: 0
                        if (effect.dsOn == runtimeEnabled &&
                            (!runtimeEnabled || effect.profile == savedProfile)
                        ) {
                            return
                        }
                    }
                } catch (e: Exception) {
                    DolbyConstants.dlog(TAG, "State verification failed, re-applying: ${e.message}")
                }
            }
            applySavedState()
        }
    }

    fun applySavedState() {
        synchronized(effectLock) {
            try {
                applySavedStateInternal()
            } catch (e: RuntimeException) {
                // The effect may reject parameters if control was lost; recreate once.
                DolbyConstants.dlog(TAG, "Failed to apply saved state, recreating effect: ${e.message}")
                try {
                    dolbyEffect?.release()
                } catch (releaseError: Exception) {
                    DolbyConstants.dlog(TAG, "Error releasing stale effect: ${releaseError.message}")
                }
                dolbyEffect = null
                try {
                    applySavedStateInternal()
                } catch (e: RuntimeException) {
                    DolbyConstants.dlog(TAG, "Failed to apply saved state: ${e.message}")
                }
            }
        }
    }

    private fun applySavedStateInternal() {
        val effect = ensureEffectControl(rethrowErrors = true)
        val savedEnabled = defaultPrefs.getBoolean(DolbyConstants.PREF_ENABLE, true)
        val runtimeEnabled = savedEnabled && !shouldBypassDolbyProcessing()
        effect.dsOn = runtimeEnabled
        if (runtimeEnabled) {
            restoreSavedProfileIfNeeded(effect)
        } else if (savedEnabled) {
            DolbyConstants.dlog(TAG, "Deferring Dolby restore while communication bypass is active")
        }
    }

    private fun checkIsOnSpeaker(): Boolean {
        return try {
            val device = audioManager.getDevicesForAttributes(ATTRIBUTES_MEDIA).firstOrNull()
            device?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error checking speaker state: ${e.message}")
            false
        }
    }

    fun updateSpeakerState() {
        _isOnSpeaker.value = checkIsOnSpeaker()
    }

    fun getDolbyEnabled(): Boolean {
        if (shouldBypassDolbyProcessing()) {
            return defaultPrefs.getBoolean(DolbyConstants.PREF_ENABLE, true)
        }

        return synchronized(effectLock) {
            try {
                getOrCreateEffect().dsOn
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error getting Dolby enabled state: ${e.message}")
                false
            }
        }
    }

    fun setDolbyEnabled(enabled: Boolean) {
        defaultPrefs.edit().putBoolean(DolbyConstants.PREF_ENABLE, enabled).apply()

        synchronized(effectLock) {
            try {
                val effect = ensureEffectControl()
                val runtimeEnabled = enabled && !shouldBypassDolbyProcessing()
                effect.dsOn = runtimeEnabled
                if (enabled && !runtimeEnabled) {
                    DolbyConstants.dlog(TAG, "Dolby enable deferred while communication bypass is active")
                }
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting Dolby enabled: ${e.message}")
            }
        }
    }

    fun getCurrentProfile(): Int {
        if (shouldBypassDolbyProcessing()) {
            return readSavedProfile() ?: _currentProfile.value
        }

        return synchronized(effectLock) {
            try {
                ensureEffectControl().profile
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error getting current profile: ${e.message}")
                0
            }
        }
    }

    fun setCurrentProfile(profile: Int) {
        defaultPrefs.edit().putString(DolbyConstants.PREF_PROFILE, profile.toString()).apply()
        _currentProfile.value = profile

        if (shouldBypassDolbyProcessing()) {
            DolbyConstants.dlog(TAG, "Profile $profile saved and deferred until communication bypass ends")
            return
        }

        synchronized(effectLock) {
            try {
                val effect = ensureEffectControl()
                effect.profile = profile
                if (!verifyProfileSaved(profile)) {
                    DolbyConstants.dlog(TAG, "WARNING: Profile may not have been saved correctly!")
                }
                restoreProfilePreset(effect, profile)
                applyProfileSettings(effect, profile)
                DolbyConstants.dlog(TAG, "Profile set to: $profile")
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting current profile: ${e.message}")
            }
        }
    }

    private fun tenthDbToDapQ4(tenthDb: Int): Int =
        (tenthDb * DAP_Q4_PER_TENTH_DB).roundToInt().coerceIn(-DAP_GEQ_MAX_Q4, DAP_GEQ_MAX_Q4)

    private fun dapQ4ToTenthDb(q4: Int): Int =
        (q4 / DAP_Q4_PER_TENTH_DB).roundToInt().coerceIn(-150, 150)

    private fun readBaseGains(profile: Int): IntArray {
        val savedPresetGains = getProfilePrefs(profile).getString(DolbyConstants.PREF_PRESET, null)
        if (savedPresetGains != null) {
            val gains = savedPresetGains.split(",").mapNotNull { it.trim().toIntOrNull() }.toIntArray()
            if (gains.size == 20) {
                return gains
            }
        }
        return try {
            val rawQ4 = getOrCreateEffect().getDapParameter(DsParam.GEQ_BAND_GAINS, profile)
            if (rawQ4.size == 20) {
                IntArray(20) { i -> dapQ4ToTenthDb(rawQ4[i]) }
            } else {
                IntArray(20) { 0 }
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error reading base gains for profile $profile: ${e.message}")
            IntArray(20) { 0 }
        }
    }

    private fun computeEffectiveGains(
        profile: Int,
        baseGains: IntArray,
        bassLevel: Int = getBassLevel(profile),
        bassCurve: Int = getBassCurve(profile),
        midLevel: Int = getMidLevel(profile),
        trebleLevel: Int = getTrebleLevel(profile)
    ): IntArray {
        val result = baseGains.copyOf(20)
        if (bassLevel > 0) {
            applyBassCurve(result, bassLevel, bassCurve, 1)
        }
        if (midLevel > 0) {
            val midGain = (midLevel * MID_GAIN_MULTIPLIER).toInt()
            for (i in 5..13) {
                result[i] = (result[i] + midGain).coerceIn(-150, 150)
            }
        }
        if (trebleLevel > 0) {
            val trebleGain = (trebleLevel * TREBLE_GAIN_MULTIPLIER).toInt()
            for (i in 14..19) {
                result[i] = (result[i] + trebleGain).coerceIn(-150, 150)
            }
        }
        return result
    }

    private fun applyEffectiveGains(
        effect: DolbyAudioEffect,
        profile: Int,
        baseGains: IntArray,
        bassLevel: Int = getBassLevel(profile),
        bassCurve: Int = getBassCurve(profile),
        midLevel: Int = getMidLevel(profile),
        trebleLevel: Int = getTrebleLevel(profile)
    ) {
        val effective = computeEffectiveGains(profile, baseGains, bassLevel, bassCurve, midLevel, trebleLevel)
        val dapQ4Gains = IntArray(20) { i -> tenthDbToDapQ4(effective[i]) }
        effect.setDapParameter(DsParam.GEQ_BAND_GAINS, dapQ4Gains, profile)
    }

    private fun restoreProfilePreset(effect: DolbyAudioEffect, profile: Int) {
        val prefs = getProfilePrefs(profile)
        val hasBase = prefs.contains(DolbyConstants.PREF_PRESET)
        val hasEnhancers = prefs.getInt(DolbyConstants.PREF_BASS_LEVEL, 0) > 0 ||
            prefs.getInt(DolbyConstants.PREF_MID_LEVEL, 0) > 0 ||
            prefs.getInt(DolbyConstants.PREF_TREBLE_LEVEL, 0) > 0
        if (hasBase || hasEnhancers) {
            val baseGains = readBaseGains(profile)
            applyEffectiveGains(effect, profile, baseGains)
            DolbyConstants.dlog(TAG, "Restored preset for profile $profile")
        }
    }

    fun verifyProfileSaved(profile: Int): Boolean {
        val prefs = defaultPrefs.getString(DolbyConstants.PREF_PROFILE, "0")?.toIntOrNull()
        val saved = prefs == profile
        DolbyConstants.dlog(TAG, "Profile verification: requested=$profile, saved=$prefs, match=$saved")
        return saved
    }

    private fun getProfilePrefs(profile: Int): SharedPreferences {
        return context.getSharedPreferences("profile_$profile", Context.MODE_PRIVATE)
    }

    fun getBandMode(): BandMode {
        val mode = defaultPrefs.getString(DolbyConstants.PREF_BAND_MODE, "20")
        return when (mode) {
            "10" -> BandMode.TEN_BAND
            "15" -> BandMode.FIFTEEN_BAND
            "20" -> BandMode.TWENTY_BAND
            else -> BandMode.TWENTY_BAND
        }
    }

    fun setBandMode(mode: BandMode) {
        defaultPrefs.edit().putString(DolbyConstants.PREF_BAND_MODE, mode.value).apply()
    }

    fun getBassEnhancerEnabled(profile: Int): Boolean {
        val p = getProfilePrefs(profile)
        if (p.contains(DolbyConstants.PREF_BASS)) return p.getBoolean(DolbyConstants.PREF_BASS, false)
        return synchronized(effectLock) {
            try {
                getOrCreateEffect().getDapParameterBool(DsParam.BASS_ENHANCER_ENABLE, profile)
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error getting bass enhancer: ${e.message}")
                false
            }
        }
    }

    fun setBassEnhancerEnabled(profile: Int, enabled: Boolean) {
        synchronized(effectLock) {
            try {
                ensureEffectControl().setDapParameter(DsParam.BASS_ENHANCER_ENABLE, enabled, profile)
                getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_BASS, enabled).apply()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting bass enhancer: ${e.message}")
            }
        }
    }

    fun getBassLevel(profile: Int): Int {
        val prefs = getProfilePrefs(profile)
        return prefs.getInt(DolbyConstants.PREF_BASS_LEVEL, 0)
    }

    fun getBassCurve(profile: Int): Int {
        val prefs = getProfilePrefs(profile)
        return prefs.getInt(DolbyConstants.PREF_BASS_CURVE, 0)
    }

    fun setBassCurve(profile: Int, curve: Int) {
        synchronized(effectLock) {
            try {
                val prefs = getProfilePrefs(profile)
                val previousCurve = prefs.getInt(DolbyConstants.PREF_BASS_CURVE, 0)
                val level = prefs.getInt(DolbyConstants.PREF_BASS_LEVEL, 0)
                if (previousCurve == curve) return

                if (level > 0) {
                    val effect = ensureEffectControl()
                    val baseGains = readBaseGains(profile)
                    applyEffectiveGains(effect, profile, baseGains, bassLevel = level, bassCurve = curve)
                }

                prefs.edit().putInt(DolbyConstants.PREF_BASS_CURVE, curve).apply()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting bass curve: ${e.message}")
                throw e
            }
        }
    }

    private fun applyBassCurve(gains: IntArray, level: Int, curve: Int, direction: Int) {
        val weights = BASS_CURVES.getOrElse(curve) { BASS_CURVES[0] }
        val baseGain = level * BASS_GAIN_MULTIPLIER
        for (i in weights.indices) {
            if (i >= gains.size) break
            val weightedGain = (baseGain * weights[i] * direction).toInt()
            gains[i] = (gains[i] + weightedGain).coerceIn(-150, 150)
        }
    }

    fun setBassLevel(profile: Int, level: Int) {
        DolbyConstants.dlog(TAG, "setBassLevel: profile=$profile level=$level")

        if (level !in 0..100) {
            DolbyConstants.dlog(TAG, "setBassLevel: invalid level $level")
            throw IllegalArgumentException("Bass level must be between 0 and 100")
        }

        synchronized(effectLock) {
            try {
                val prefs = getProfilePrefs(profile)
                val effect = ensureEffectControl()
                val bassEnabled = level > 0
                effect.setDapParameter(DsParam.BASS_ENHANCER_ENABLE, bassEnabled, profile)

                val baseGains = readBaseGains(profile)
                applyEffectiveGains(effect, profile, baseGains, bassLevel = level)

                prefs.edit()
                    .putInt(DolbyConstants.PREF_BASS_LEVEL, level)
                    .putBoolean(DolbyConstants.PREF_BASS, bassEnabled)
                    .apply()

                DolbyConstants.dlog(TAG, "setBassLevel: success")
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "setBassLevel: unexpected error - ${e.message}")
                throw e
            }
        }
    }

    fun getTrebleEnhancerEnabled(profile: Int): Boolean {
        val prefs = getProfilePrefs(profile)
        return prefs.getBoolean(DolbyConstants.PREF_TREBLE, false)
    }

    fun setTrebleEnhancerEnabled(profile: Int, enabled: Boolean) {
        getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_TREBLE, enabled).apply()
    }

    fun getTrebleLevel(profile: Int): Int {
        val prefs = getProfilePrefs(profile)
        return prefs.getInt(DolbyConstants.PREF_TREBLE_LEVEL, 0)
    }

    fun setTrebleLevel(profile: Int, level: Int) {
        DolbyConstants.dlog(TAG, "setTrebleLevel: profile=$profile level=$level")

        if (level !in 0..100) {
            DolbyConstants.dlog(TAG, "setTrebleLevel: invalid level $level")
            throw IllegalArgumentException("Treble level must be between 0 and 100")
        }

        synchronized(effectLock) {
            try {
                val prefs = getProfilePrefs(profile)
                val effect = ensureEffectControl()
                val baseGains = readBaseGains(profile)
                applyEffectiveGains(effect, profile, baseGains, trebleLevel = level)

                prefs.edit()
                    .putInt(DolbyConstants.PREF_TREBLE_LEVEL, level)
                    .putBoolean(DolbyConstants.PREF_TREBLE, level > 0)
                    .apply()

                DolbyConstants.dlog(TAG, "setTrebleLevel: success")
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "setTrebleLevel: unexpected error - ${e.message}")
                throw e
            }
        }
    }

    fun getVolumeLevelerEnabled(profile: Int): Boolean {
        if (!volumeLevelerSupported) return false
        val p = getProfilePrefs(profile)
        if (p.contains(DolbyConstants.PREF_VOLUME)) return p.getBoolean(DolbyConstants.PREF_VOLUME, false)
        return synchronized(effectLock) {
            try {
                getOrCreateEffect().getDapParameterBool(DsParam.VOLUME_LEVELER_ENABLE, profile)
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error getting volume leveler: ${e.message}")
                false
            }
        }
    }

    fun setVolumeLevelerEnabled(profile: Int, enabled: Boolean) {
        if (!volumeLevelerSupported) return
        
        synchronized(effectLock) {
            try {
                ensureEffectControl().setDapParameter(DsParam.VOLUME_LEVELER_ENABLE, enabled, profile)
                getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_VOLUME, enabled).apply()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting volume leveler: ${e.message}")
            }
        }
    }

    fun getIeqPreset(profile: Int): Int {
        val p = getProfilePrefs(profile)
        p.getString(DolbyConstants.PREF_IEQ, null)?.toIntOrNull()?.let { return it }
        return synchronized(effectLock) {
            try {
                getOrCreateEffect().getDapParameterInt(DsParam.IEQ_PRESET, profile)
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error getting IEQ preset: ${e.message}")
                0
            }
        }
    }

    fun setIeqPreset(profile: Int, preset: Int) {
        synchronized(effectLock) {
            try {
                ensureEffectControl().setDapParameter(DsParam.IEQ_PRESET, preset, profile)
                getProfilePrefs(profile).edit().putString(DolbyConstants.PREF_IEQ, preset.toString()).apply()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting IEQ preset: ${e.message}")
            }
        }
    }

    fun getHeadphoneVirtualizerEnabled(profile: Int): Boolean {
        val p = getProfilePrefs(profile)
        if (p.contains(DolbyConstants.PREF_HP_VIRTUALIZER)) return p.getBoolean(DolbyConstants.PREF_HP_VIRTUALIZER, false)
        return synchronized(effectLock) {
            try {
                getOrCreateEffect().getDapParameterBool(DsParam.HEADPHONE_VIRTUALIZER, profile)
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error getting headphone virtualizer: ${e.message}")
                false
            }
        }
    }

    fun setHeadphoneVirtualizerEnabled(profile: Int, enabled: Boolean) {
        synchronized(effectLock) {
            try {
                ensureEffectControl().setDapParameter(DsParam.HEADPHONE_VIRTUALIZER, enabled, profile)
                getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_HP_VIRTUALIZER, enabled).apply()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting headphone virtualizer: ${e.message}")
            }
        }
    }

    fun getSpeakerVirtualizerEnabled(profile: Int): Boolean {
        val p = getProfilePrefs(profile)
        if (p.contains(DolbyConstants.PREF_SPK_VIRTUALIZER)) return p.getBoolean(DolbyConstants.PREF_SPK_VIRTUALIZER, false)
        return synchronized(effectLock) {
            try {
                getOrCreateEffect().getDapParameterBool(DsParam.SPEAKER_VIRTUALIZER, profile)
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error getting speaker virtualizer: ${e.message}")
                false
            }
        }
    }

    fun setSpeakerVirtualizerEnabled(profile: Int, enabled: Boolean) {
        synchronized(effectLock) {
            try {
                ensureEffectControl().setDapParameter(DsParam.SPEAKER_VIRTUALIZER, enabled, profile)
                getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_SPK_VIRTUALIZER, enabled).apply()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting speaker virtualizer: ${e.message}")
            }
        }
    }

    fun getStereoWideningAmount(profile: Int): Int {
        if (!stereoWideningSupported) return 0
        val p = getProfilePrefs(profile)
        if (p.contains(DolbyConstants.PREF_STEREO_WIDENING)) return p.getInt(DolbyConstants.PREF_STEREO_WIDENING, 32)
        return synchronized(effectLock) {
            try {
                val amount = getOrCreateEffect().getDapParameterInt(DsParam.STEREO_WIDENING_AMOUNT, profile)
                if (amount <= 0) 32 else amount.coerceAtLeast(4)
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error getting stereo widening: ${e.message}")
                32
            }
        }
    }

    fun setStereoWideningAmount(profile: Int, amount: Int) {
        if (!stereoWideningSupported) return
        
        synchronized(effectLock) {
            try {
                ensureEffectControl().setDapParameter(DsParam.STEREO_WIDENING_AMOUNT, amount, profile)
                getProfilePrefs(profile).edit().putInt(DolbyConstants.PREF_STEREO_WIDENING, amount).apply()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting stereo widening: ${e.message}")
            }
        }
    }

    fun getDialogueEnhancerEnabled(profile: Int): Boolean {
        val p = getProfilePrefs(profile)
        if (p.contains(DolbyConstants.PREF_DIALOGUE)) return p.getBoolean(DolbyConstants.PREF_DIALOGUE, false)
        return synchronized(effectLock) {
            try {
                getOrCreateEffect().getDapParameterBool(DsParam.DIALOGUE_ENHANCER_ENABLE, profile)
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error getting dialogue enhancer: ${e.message}")
                false
            }
        }
    }

    fun setDialogueEnhancerEnabled(profile: Int, enabled: Boolean) {
        synchronized(effectLock) {
            try {
                ensureEffectControl().setDapParameter(DsParam.DIALOGUE_ENHANCER_ENABLE, enabled, profile)
                getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_DIALOGUE, enabled).apply()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting dialogue enhancer: ${e.message}")
            }
        }
    }

    fun getDialogueEnhancerAmount(profile: Int): Int {
        val p = getProfilePrefs(profile)
        if (p.contains(DolbyConstants.PREF_DIALOGUE_AMOUNT)) return p.getInt(DolbyConstants.PREF_DIALOGUE_AMOUNT, 6)
        return synchronized(effectLock) {
            try {
                getOrCreateEffect().getDapParameterInt(DsParam.DIALOGUE_ENHANCER_AMOUNT, profile)
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error getting dialogue enhancer amount: ${e.message}")
                6
            }
        }
    }

    fun setDialogueEnhancerAmount(profile: Int, amount: Int) {
        synchronized(effectLock) {
            try {
                ensureEffectControl().setDapParameter(DsParam.DIALOGUE_ENHANCER_AMOUNT, amount, profile)
                getProfilePrefs(profile).edit().putInt(DolbyConstants.PREF_DIALOGUE_AMOUNT, amount).apply()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting dialogue enhancer amount: ${e.message}")
            }
        }
    }

    fun getEqualizerGains(profile: Int, bandMode: BandMode): List<BandGain> {
        return synchronized(effectLock) {
            try {
                val gains = readBaseGains(profile)
                deserializeGains(gains, bandMode)
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error getting equalizer gains: ${e.message}")
                val frequencies = when (bandMode) {
                    BandMode.TEN_BAND -> BAND_FREQUENCIES_10
                    BandMode.FIFTEEN_BAND -> BAND_FREQUENCIES_15
                    BandMode.TWENTY_BAND -> BAND_FREQUENCIES_20
                }
                frequencies.map { BandGain(frequency = it, gain = 0) }
            }
        }
    }

    fun setEqualizerGains(profile: Int, bandGains: List<BandGain>, bandMode: BandMode) {
        synchronized(effectLock) {
            try {
                val effect = ensureEffectControl()
                val baseGains = serializeGains(bandGains, bandMode)
                applyEffectiveGains(effect, profile, baseGains)
                val gainsString = baseGains.joinToString(",")
                getProfilePrefs(profile).edit().putString(DolbyConstants.PREF_PRESET, gainsString).apply()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting equalizer gains: ${e.message}")
            }
        }
    }

    fun getProfileIds(): List<Int> {
        return context.resources.getStringArray(R.array.dolby_profile_values)
            .mapNotNull { it.toIntOrNull() }
    }

    fun setEqualizerGainsAllProfiles(bandGains: List<BandGain>, bandMode: BandMode) {
        synchronized(effectLock) {
            try {
                val effect = ensureEffectControl()
                val baseGains = serializeGains(bandGains, bandMode)
                val gainsString = baseGains.joinToString(",")
                getProfileIds().forEach { profile ->
                    applyEffectiveGains(effect, profile, baseGains)
                    getProfilePrefs(profile).edit().putString(DolbyConstants.PREF_PRESET, gainsString).apply()
                }
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error setting equalizer gains for all profiles: ${e.message}")
            }
        }
    }

    fun resetEqualizerGainsAllProfiles() {
        synchronized(effectLock) {
            try {
                val effect = ensureEffectControl()
                val flatGains = IntArray(20) { 0 }
                getProfileIds().forEach { profile ->
                    applyEffectiveGains(effect, profile, flatGains)
                    getProfilePrefs(profile).edit().remove(DolbyConstants.PREF_PRESET).apply()
                }
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error resetting equalizer gains for all profiles: ${e.message}")
            }
        }
    }

    fun applyBuiltInPresetToAllProfiles(presetResId: Int): Boolean {
        return try {
            val names = context.resources.getStringArray(R.array.dolby_preset_entries)
            val values = context.resources.getStringArray(R.array.dolby_preset_values)
            val presetName = context.getString(presetResId)
            val index = names.indexOf(presetName)
            if (index < 0) return false
            val rawGains = values[index].split(",").mapNotNull { it.trim().toIntOrNull() }.toIntArray()
            if (rawGains.size != 20) return false
            val baseGains = convertPresetGainsToBandMode(rawGains, getBandMode())
            synchronized(effectLock) {
                val effect = ensureEffectControl()
                val gainsString = baseGains.joinToString(",")
                getProfileIds().forEach { profile ->
                    applyEffectiveGains(effect, profile, baseGains)
                    getProfilePrefs(profile).edit().putString(DolbyConstants.PREF_PRESET, gainsString).apply()
                }
            }
            true
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error applying built-in preset $presetResId: ${e.message}")
            false
        }
    }

    fun getAutoPresetResId(device: AudioDeviceInfo?): Int? =
        if (device?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
            R.string.dolby_preset_rubyx
        } else {
            null
        }

    fun exportProfilePrefs(profile: Int): Map<String, Any?> {
        return getProfilePrefs(profile).all.toMap()
    }

    fun importProfilePrefs(profile: Int, entries: Map<String, Any?>) {
        val editor = getProfilePrefs(profile).edit().clear()
        entries.forEach { (key, value) ->
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is String -> editor.putString(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
            }
        }
        editor.apply()
    }

    fun applyRestoredSnapshotState(enabled: Boolean, profile: Int) {
        defaultPrefs.edit()
            .putBoolean(DolbyConstants.PREF_ENABLE, enabled)
            .putString(DolbyConstants.PREF_PROFILE, profile.toString())
            .apply()
        _currentProfile.value = profile

        synchronized(effectLock) {
            try {
                val effect = ensureEffectControl()
                getProfileIds().forEach { p ->
                    effect.resetProfileSpecificSettings(p)
                }
                val runtimeEnabled = enabled && !shouldBypassDolbyProcessing()
                effect.dsOn = runtimeEnabled
                if (runtimeEnabled) {
                    if (effect.profile != profile) {
                        effect.profile = profile
                    }
                    restoreProfilePreset(effect, profile)
                    applyProfileSettings(effect, profile)
                }
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error applying restored snapshot state: ${e.message}")
            }
        }
    }

    fun getPresetName(profile: Int): String {
        return try {
            val gains = synchronized(effectLock) {
                readBaseGains(profile)
            }
            val currentGainsString = gains.joinToString(",")
            val currentTenBandString = gains.filterIndexed { index, _ -> index % 2 == 0 }.joinToString(",")

            val bandMode = getBandMode()
            val presetValues = context.resources.getStringArray(R.array.dolby_preset_values)
            val presetNames = context.resources.getStringArray(R.array.dolby_preset_entries)

            presetValues.forEachIndexed { index, preset ->
                val rawPreset = preset.split(",").mapNotNull { it.trim().toIntOrNull() }.toIntArray()
                val expected = if (rawPreset.size == 20) {
                    convertPresetGainsToBandMode(rawPreset, bandMode).joinToString(",")
                } else {
                    preset
                }
                if (gainsMatch(expected, currentGainsString)) {
                    return presetNames[index]
                }
            }

            presetsPrefs.all.forEach { (name, value) ->
                val rawGains = value?.toString()?.substringBefore("|") ?: return@forEach
                val parsedCount = rawGains.split(",").size
                val matches = if (parsedCount == 10) {
                    gainsMatch(rawGains, currentTenBandString)
                } else {
                    gainsMatch(rawGains, currentGainsString)
                }
                if (matches) {
                    return name
                }
            }

            context.getString(R.string.dolby_preset_custom)
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error getting preset name: ${e.message}")
            context.getString(R.string.dolby_preset_custom)
        }
    }

    private fun convertPresetGainsToBandMode(presetGains: IntArray, bandMode: BandMode): IntArray {
        if (bandMode == BandMode.TWENTY_BAND) return presetGains.copyOf()
        if (presetGains.size != BAND_FREQUENCIES_20.size) return IntArray(20) { 0 }

        val frequencies = when (bandMode) {
            BandMode.TEN_BAND -> BAND_FREQUENCIES_10
            BandMode.FIFTEEN_BAND -> BAND_FREQUENCIES_15
            BandMode.TWENTY_BAND -> BAND_FREQUENCIES_20
        }
        val indices = when (bandMode) {
            BandMode.TEN_BAND -> TEN_BAND_INDICES
            BandMode.FIFTEEN_BAND -> FIFTEEN_BAND_INDICES
            BandMode.TWENTY_BAND -> (0..19).toList()
        }
        val bandGains = frequencies.mapIndexed { i, freq ->
            BandGain(frequency = freq, gain = presetGains.getOrElse(indices.getOrElse(i) { i }) { 0 })
        }
        return serializeGains(bandGains, bandMode)
    }

    private fun gainsMatch(gains1: String, gains2: String): Boolean {
        val g1 = gains1.split(",").map { it.trim().toIntOrNull() ?: 0 }
        val g2 = gains2.split(",").map { it.trim().toIntOrNull() ?: 0 }
        
        if (g1.size != g2.size) return false
        
        return g1.zip(g2).all { (a, b) -> kotlin.math.abs(a - b) <= 1 }
    }

    fun getUserPresets(): List<EqualizerPreset> {
        synchronized(presetCacheLock) {
            cachedPresets?.let { return it }
            
            val bandMode = getBandMode()
            val presets = presetsPrefs.all.mapNotNull { (name, value) ->
                try {
                    val valueStr = value as? String ?: return@mapNotNull null
                    parsePreset(name, valueStr)
                } catch (e: Exception) {
                    DolbyConstants.dlog(TAG, "Error parsing preset $name: ${e.message}")
                    null
                }
            }
            
            cachedPresets = presets
            return presets
        }
    }

    private fun parsePreset(name: String, valueStr: String): EqualizerPreset? {
        return try {
            if (valueStr.contains("|")) {
                val parts = valueStr.split("|")
                val presetBandMode = BandMode.fromValue(parts[1])
                val gains = parts[0].split(",").map { it.toInt() }.toIntArray()
                EqualizerPreset(
                    name = name,
                    bandGains = deserializeGains(gains, presetBandMode),
                    isUserDefined = true,
                    bandMode = presetBandMode
                )
            } else {
                val gains = valueStr.split(",").map { it.toInt() }.toIntArray()
                EqualizerPreset(
                    name = name,
                    bandGains = deserializeGains(gains, BandMode.TEN_BAND),
                    isUserDefined = true,
                    bandMode = BandMode.TEN_BAND
                )
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error parsing preset value: ${e.message}")
            null
        }
    }

    fun addUserPreset(name: String, bandGains: List<BandGain>, bandMode: BandMode) {
        try {
            val gains = serializeGains(bandGains, bandMode).joinToString(",")
            val value = "$gains|${bandMode.value}"
            presetsPrefs.edit().putString(name, value).apply()
            
            synchronized(presetCacheLock) {
                cachedPresets = null
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error adding user preset: ${e.message}")
        }
    }

    fun deleteUserPreset(name: String) {
        try {
            presetsPrefs.edit().remove(name).apply()
            
            synchronized(presetCacheLock) {
                cachedPresets = null
            }
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error deleting user preset: ${e.message}")
        }
    }

    fun resetProfile(profile: Int) {
        synchronized(effectLock) {
            try {
                ensureEffectControl().resetProfileSpecificSettings(profile)
                context.deleteSharedPreferences("profile_$profile")
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error resetting profile: ${e.message}")
            }
        }
    }

    fun resetAllProfiles() {
        synchronized(effectLock) {
            try {
                ensureEffectControl()
                getProfileIds().forEach { resetProfile(it) }
                setCurrentProfile(0)
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error resetting all profiles: ${e.message}")
            }
        }
    }

    private fun deserializeGains(gains: IntArray, bandMode: BandMode): List<BandGain> {
        val frequencies = when (bandMode) {
            BandMode.TEN_BAND -> BAND_FREQUENCIES_10
            BandMode.FIFTEEN_BAND -> BAND_FREQUENCIES_15
            BandMode.TWENTY_BAND -> BAND_FREQUENCIES_20
        }
        
        val indices = when (bandMode) {
            BandMode.TEN_BAND -> TEN_BAND_INDICES
            BandMode.FIFTEEN_BAND -> FIFTEEN_BAND_INDICES
            BandMode.TWENTY_BAND -> (0..19).toList()
        }
        
        return frequencies.mapIndexed { index, freq ->
            val gainIndex = indices.getOrNull(index) ?: index
            BandGain(frequency = freq, gain = gains.getOrElse(gainIndex) { 0 })
        }
    }

    private fun serializeGains(bandGains: List<BandGain>, bandMode: BandMode): IntArray {
        val result = IntArray(20) { 0 }
        
        when (bandMode) {
            BandMode.TEN_BAND -> {
                TEN_BAND_INDICES.forEachIndexed { index, targetIndex ->
                    if (index < bandGains.size && targetIndex < 20) {
                        result[targetIndex] = bandGains[index].gain
                    }
                }
                for (i in 0 until 19 step 2) {
                    if (i + 2 < 20) {
                        result[i + 1] = (result[i] + result[i + 2]) / 2
                    }
                }   
                result[19] = result[18]
            }
            BandMode.FIFTEEN_BAND -> {
                FIFTEEN_BAND_INDICES.forEachIndexed { index, targetIndex ->
                    if (index < bandGains.size && targetIndex < 20) {
                        result[targetIndex] = bandGains[index].gain
                    }
                }
                val missing = (0..19).filter { it !in FIFTEEN_BAND_INDICES }
                missing.forEach { idx ->
                    val prev = FIFTEEN_BAND_INDICES.filter { it < idx }.maxOrNull() ?: 0
                    val next = FIFTEEN_BAND_INDICES.filter { it > idx }.minOrNull() ?: 19
                    
                    if (prev < idx && next > idx && prev < 20 && next < 20) {
                        val prevValue = result[prev]
                        val nextValue = result[next]
                        val ratio = (idx - prev).toFloat() / (next - prev)
                        result[idx] = (prevValue + ratio * (nextValue - prevValue)).toInt()
                    } else if (prev < 20) {
                        result[idx] = result[prev]
                    }
                }
            }
            BandMode.TWENTY_BAND -> {
                bandGains.forEachIndexed { index, bandGain ->
                    if (index < 20) {
                        result[index] = bandGain.gain
                    }
                }
            }
        }
        
        return result
    }

    fun getMidEnhancerEnabled(profile: Int): Boolean {
        val prefs = getProfilePrefs(profile)
        return prefs.getBoolean(DolbyConstants.PREF_MID, false)
    }

    fun setMidEnhancerEnabled(profile: Int, enabled: Boolean) {
        getProfilePrefs(profile).edit().putBoolean(DolbyConstants.PREF_MID, enabled).apply()
    }

    fun getMidLevel(profile: Int): Int {
        val prefs = getProfilePrefs(profile)
        return prefs.getInt(DolbyConstants.PREF_MID_LEVEL, 0)
    }

    fun setMidLevel(profile: Int, level: Int) {
        DolbyConstants.dlog(TAG, "setMidLevel: profile=$profile level=$level")

        if (level !in 0..100) {
            DolbyConstants.dlog(TAG, "setMidLevel: invalid level $level")
            throw IllegalArgumentException("Mid level must be between 0 and 100")
        }

        synchronized(effectLock) {
            try {
                val prefs = getProfilePrefs(profile)
                val effect = ensureEffectControl()
                val baseGains = readBaseGains(profile)
                applyEffectiveGains(effect, profile, baseGains, midLevel = level)

                prefs.edit()
                    .putInt(DolbyConstants.PREF_MID_LEVEL, level)
                    .putBoolean(DolbyConstants.PREF_MID, level > 0)
                    .apply()

                DolbyConstants.dlog(TAG, "setMidLevel: success")
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "setMidLevel: unexpected error - ${e.message}")
                throw e
            }
        }
    }

    companion object {
        private const val TAG = "DolbyRepository"
        private const val EFFECT_PRIORITY = 100
        private const val DAP_Q4_PER_TENTH_DB = 1.6f
        private const val DAP_GEQ_MAX_Q4 = 576

        @Volatile
        private var instance: DolbyRepository? = null

        fun getInstance(context: Context): DolbyRepository {
            return instance ?: synchronized(this) {
                instance ?: DolbyRepository(context.applicationContext).also { instance = it }
            }
        }

        @Volatile
        private var communicationBypassForced = false
        
        private const val BASS_GAIN_MULTIPLIER = 1.4f
        private const val MID_GAIN_MULTIPLIER = 1.3f
        private const val TREBLE_GAIN_MULTIPLIER = 1.5f
        
        private val ATTRIBUTES_MEDIA = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .build()

        val BAND_FREQUENCIES_20 = listOf(
            47, 141, 234, 328, 469, 656, 844, 1031, 1313, 1688,
            2250, 3000, 3750, 4688, 5813, 7125, 9000, 11250, 13875, 19688
        )

        internal val TEN_BAND_INDICES = listOf(0, 2, 4, 6, 8, 10, 12, 14, 16, 18)

        internal val FIFTEEN_BAND_INDICES = listOf(0, 1, 2, 3, 4, 5, 6, 8, 11, 12, 14, 15, 17, 18, 19)

        val BAND_FREQUENCIES_10 = TEN_BAND_INDICES.map { BAND_FREQUENCIES_20[it] }

        val BAND_FREQUENCIES_15 = FIFTEEN_BAND_INDICES.map { BAND_FREQUENCIES_20[it] }
        
        private val BASS_CURVES = listOf(
            floatArrayOf(
                1.00f, 1.00f, 0.95f, 0.90f, 0.80f, 0.70f, 0.55f, 0.40f, 0.25f, 0.15f,
                0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f
            ),
            floatArrayOf(
                1.20f, 1.15f, 1.05f, 0.90f, 0.70f, 0.55f, 0.40f, 0.25f, 0.10f, 0.05f,
                0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f
            ),
            floatArrayOf(
                0.90f, 0.95f, 1.00f, 1.00f, 0.90f, 0.75f, 0.60f, 0.45f, 0.30f, 0.20f,
                0.10f, 0.05f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f, 0.00f
            )
        )
    }
}
