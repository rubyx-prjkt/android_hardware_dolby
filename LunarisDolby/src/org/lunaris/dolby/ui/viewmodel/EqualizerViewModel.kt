/*
 * Copyright (C) 2024-2026 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.ui.viewmodel

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import org.lunaris.dolby.DolbyConstants
import org.lunaris.dolby.R
import org.lunaris.dolby.data.DolbyRepository
import org.lunaris.dolby.data.autoeq.*
import org.lunaris.dolby.domain.models.*
import org.lunaris.dolby.utils.ToastHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.ln
import kotlin.math.roundToInt

class EqualizerViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = DolbyRepository.getInstance(application)
    private val context = application
    
    private val prefs: SharedPreferences = application.getSharedPreferences("autoeq_prefs", Context.MODE_PRIVATE)

    private val _uiState = MutableStateFlow<EqualizerUiState>(EqualizerUiState.Loading)
    val uiState: StateFlow<EqualizerUiState> = _uiState.asStateFlow()

    @Volatile private var currentProfile = 0
    @Volatile private var currentBandMode = BandMode.TWENTY_BAND
    private var profileChangeJob: Job? = null
    private var loadJob: Job? = null
    private val eqMutex = Mutex()
    @Volatile private var isCleared = false

    private lateinit var autoEqRepository: AutoEqRepository

    private val _searchQuery = MutableStateFlow("")
    val searchQuery = _searchQuery.asStateFlow()

    private val _currentAppliedAutoEqId = MutableStateFlow(prefs.getString("last_applied_id", "") ?: "")
    val currentAppliedAutoEqId: StateFlow<String> = _currentAppliedAutoEqId.asStateFlow()

    private val _isSearchLoading = MutableStateFlow(false)
    val isSearchLoading = _isSearchLoading.asStateFlow()

    private val _autoEqReady = MutableStateFlow(false)

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    val filteredAutoEqList: StateFlow<List<IndexEntry>> =
        combine(_searchQuery.debounce(250L), _autoEqReady) { query, ready -> query to ready }
            .map { (query, ready) ->
                if (ready && ::autoEqRepository.isInitialized) {
                    try {
                        autoEqRepository.search(query)
                    } catch (e: Exception) {
                        DolbyConstants.dlog(TAG, "AutoEQ search failed: ${e.message}")
                        emptyList()
                    }
                } else {
                    emptyList()
                }
            }
            .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    init {
        DolbyConstants.dlog(TAG, "ViewModel initialized")
        loadEqualizer()
        observeProfileChanges()
    }
    
    private fun observeProfileChanges() {
        profileChangeJob?.cancel()
        profileChangeJob = viewModelScope.launch {
            repository.currentProfile.drop(1).collect {
                if (!isCleared) {
                    DolbyConstants.dlog(TAG, "Profile changed, reloading equalizer")
                    loadEqualizer()
                }
            }
        }
    }

    fun loadEqualizer() {
        if (isCleared) return

        loadJob?.cancel()
        loadJob = viewModelScope.launch(Dispatchers.IO) {
            eqMutex.withLock {
                loadEqualizerInternal()
            }
        }
    }

    private fun loadEqualizerInternal() {
        try {
            currentProfile = repository.getCurrentProfile()
            currentBandMode = repository.getBandMode()
            val bandGains = repository.getEqualizerGains(currentProfile, currentBandMode)

            val builtInPresets = getBuiltInPresets(currentBandMode)
            val userPresets = repository.getUserPresets()
            val allPresets = userPresets + builtInPresets

            val currentPresetName = repository.getPresetName(currentProfile)

            if (currentPresetName.contains("AutoEQ", ignoreCase = true)) {
                _currentAppliedAutoEqId.value = prefs.getString("last_applied_id", "") ?: ""
            } else {
                _currentAppliedAutoEqId.value = ""
                prefs.edit().putString("last_applied_id", "").commit()
            }

            val currentPreset = allPresets.find { it.name == currentPresetName }
                ?: EqualizerPreset(
                    name = context.getString(R.string.dolby_preset_custom),
                    bandGains = bandGains,
                    isCustom = true,
                    bandMode = currentBandMode
                )

            if (!isCleared) {
                _uiState.value = EqualizerUiState.Success(
                    presets = allPresets,
                    currentPreset = currentPreset,
                    bandGains = bandGains,
                    bandMode = currentBandMode
                )
            }
        } catch (e: Exception) {
            if (!isCleared) _uiState.value = EqualizerUiState.Error(e.message ?: "Unknown error")
        }
    }

    fun initAutoEq(ctx: Context) {
        if (!::autoEqRepository.isInitialized) {
            autoEqRepository = AutoEqRepository(ctx.applicationContext)
        }
        viewModelScope.launch(Dispatchers.IO) {
            _isSearchLoading.value = true
            try {
                autoEqRepository.initialize()
                _autoEqReady.value = true
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error initializing AutoEQ: ${e.message}")
                ToastHelper.showToast(ctx, "Failed to load AutoEQ profiles")
            } finally {
                _isSearchLoading.value = false
            }
        }
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun applyAutoEqProfileNetwork(ctx: Context, entry: IndexEntry) {
        viewModelScope.launch(Dispatchers.IO) {
            _isSearchLoading.value = true
            try {
                val profile = autoEqRepository.getProfile(entry.id)

                if (profile != null) {
                    val applied = eqMutex.withLock {
                        applyAutoEqProfileInternal(profile.name, profile.graphicEq, profile.preamp).also { ok ->
                            if (ok) {
                                prefs.edit().putString("last_applied_id", entry.id).commit()
                                _currentAppliedAutoEqId.value = entry.id
                                loadEqualizerInternal()
                            }
                        }
                    }
                    if (!applied) {
                        ToastHelper.showToast(ctx, "Failed to apply profile for ${entry.name}")
                    }
                } else {
                    ToastHelper.showToast(ctx, "Failed to download profile for ${entry.name}")
                }
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error downloading AutoEQ profile: ${e.message}")
                ToastHelper.showToast(ctx, "Failed to download profile for ${entry.name}")
            } finally {
                _isSearchLoading.value = false
            }
        }
    }

    fun applyAutoEqProfile(headphoneName: String, autoEqString: String) {
        viewModelScope.launch(Dispatchers.IO) {
            eqMutex.withLock {
                if (applyAutoEqProfileInternal(headphoneName, autoEqString)) {
                    loadEqualizerInternal()
                }
            }
        }
    }

    private fun applyAutoEqProfileInternal(
        headphoneName: String,
        autoEqString: String,
        preamp: Float? = null
    ): Boolean {
        val state = _uiState.value
        if (state !is EqualizerUiState.Success) return false

        return try {
            val parsedAutoEq = parseAutoEqString(autoEqString)
            if (parsedAutoEq.isEmpty()) {
                DolbyConstants.dlog(TAG, "Failed to parse AutoEQ string")
                return false
            }

            val targetFreqs = when (currentBandMode) {
                BandMode.TEN_BAND -> DolbyRepository.BAND_FREQUENCIES_10
                BandMode.FIFTEEN_BAND -> DolbyRepository.BAND_FREQUENCIES_15
                BandMode.TWENTY_BAND -> DolbyRepository.BAND_FREQUENCIES_20
            }

            val rawDbs = targetFreqs.map { targetHz ->
                interpolateGainDbForFrequency(targetHz, parsedAutoEq)
            }
            val maxRawDb = rawDbs.maxOrNull() ?: 0.0
            val offsetDb = when {
                preamp != null && preamp < 0f -> preamp.toDouble()
                maxRawDb > 0.0 -> -maxRawDb
                else -> 0.0
            }

            val newBandGains = targetFreqs.zip(rawDbs).map { (targetHz, db) ->
                val tenthDb = ((db + offsetDb) * 10.0).roundToInt().coerceIn(-150, 150)
                BandGain(frequency = targetHz, gain = tenthDb)
            }

            val presetName = context.getString(R.string.dolby_autoeq_preset_name, headphoneName)

            state.presets
                .firstOrNull { it.isUserDefined && it.name.equals(presetName, ignoreCase = true) }
                ?.let { repository.deleteUserPreset(it.name) }

            repository.addUserPreset(presetName, newBandGains, currentBandMode)
            repository.setIeqPreset(currentProfile, 0)
            repository.setEqualizerGainsAllProfiles(newBandGains, currentBandMode)

            ToastHelper.showToast(context, context.getString(R.string.dolby_autoeq_applied, headphoneName))
            true
        } catch (e: Exception) {
            DolbyConstants.dlog(TAG, "Error applying AutoEQ profile: ${e.message}")
            false
        }
    }
    
    private fun parseAutoEqString(eqString: String): Map<Double, Double> {
        val map = mutableMapOf<Double, Double>()
        val cleanString = eqString.removePrefix("GraphicEQ:").trim()
        val pairs = cleanString.split(";")
        
        for (pair in pairs) {
            val parts = pair.trim().split(Regex("\\s+"))
            if (parts.size == 2) {
                val hz = parts[0].toDoubleOrNull()
                val db = parts[1].toDoubleOrNull()
                if (hz != null && hz > 0.0 && db != null) {
                    map[hz] = db
                }
            }
        }
        return map
    }

    private fun interpolateGainDbForFrequency(targetHz: Int, autoEqData: Map<Double, Double>): Double {
        val target = targetHz.toDouble()
        autoEqData[target]?.let { return it }

        val sortedFreqs = autoEqData.keys.sorted()
        val lowerHz = sortedFreqs.lastOrNull { it < target }
        val upperHz = sortedFreqs.firstOrNull { it > target }

        if (lowerHz == null) return autoEqData[upperHz] ?: 0.0
        if (upperHz == null) return autoEqData[lowerHz] ?: 0.0

        val lowerGain = autoEqData[lowerHz]!!
        val upperGain = autoEqData[upperHz]!!

        val ratio = (ln(target) - ln(lowerHz)) / (ln(upperHz) - ln(lowerHz))
        return lowerGain + ratio * (upperGain - lowerGain)
    }

    private fun getBuiltInPresets(bandMode: BandMode): List<EqualizerPreset> {
        val names = context.resources.getStringArray(R.array.dolby_preset_entries)
        val values = context.resources.getStringArray(R.array.dolby_preset_values)
        
        return names.mapIndexed { index, name ->
            val gains = values[index].split(",").map { it.toInt() }
            
            val frequencies = when (bandMode) {
                BandMode.TEN_BAND -> DolbyRepository.BAND_FREQUENCIES_10
                BandMode.FIFTEEN_BAND -> DolbyRepository.BAND_FREQUENCIES_15
                BandMode.TWENTY_BAND -> DolbyRepository.BAND_FREQUENCIES_20
            }
            
            val targetGains = when (bandMode) {
                BandMode.TEN_BAND -> DolbyRepository.TEN_BAND_INDICES.map { gains.getOrElse(it) { 0 } }
                BandMode.FIFTEEN_BAND -> DolbyRepository.FIFTEEN_BAND_INDICES.map { gains.getOrElse(it) { 0 } }
                BandMode.TWENTY_BAND -> gains
            }
            
            EqualizerPreset(
                name = name,
                bandGains = frequencies.mapIndexed { i, freq ->
                    BandGain(frequency = freq, gain = targetGains.getOrElse(i) { 0 })
                },
                bandMode = bandMode
            )
        }
    }

    fun setBandMode(mode: BandMode) {
        viewModelScope.launch(Dispatchers.IO) {
            eqMutex.withLock {
                try {
                    repository.setBandMode(mode)
                    currentBandMode = mode
                    loadEqualizerInternal()
                } catch (e: Exception) {
                    DolbyConstants.dlog(TAG, "Error setting band mode: ${e.message}")
                }
            }
        }
    }

    fun setPreset(preset: EqualizerPreset) {
        viewModelScope.launch(Dispatchers.IO) {
            eqMutex.withLock {
                try {
                    if (preset.bandGains.size != preset.bandMode.bandCount) {
                        DolbyConstants.dlog(TAG,
                            "Preset band count mismatch: expected ${preset.bandMode.bandCount}, got ${preset.bandGains.size}")
                        return@withLock
                    }
                    val targetGains = if (preset.bandMode != currentBandMode) {
                        convertPresetToBandMode(preset, currentBandMode)
                    } else {
                        preset.bandGains
                    }

                    repository.setEqualizerGainsAllProfiles(targetGains, currentBandMode)
                    loadEqualizerInternal()
                } catch (e: Exception) {
                    DolbyConstants.dlog(TAG, "Error setting preset: ${e.message}")
                }
            }
        }
    }

    private fun convertPresetToBandMode(preset: EqualizerPreset, targetMode: BandMode): List<BandGain> {
        val sourceFreqs = when (preset.bandMode) {
            BandMode.TEN_BAND -> DolbyRepository.BAND_FREQUENCIES_10
            BandMode.FIFTEEN_BAND -> DolbyRepository.BAND_FREQUENCIES_15
            BandMode.TWENTY_BAND -> DolbyRepository.BAND_FREQUENCIES_20
        }
        
        val targetFreqs = when (targetMode) {
            BandMode.TEN_BAND -> DolbyRepository.BAND_FREQUENCIES_10
            BandMode.FIFTEEN_BAND -> DolbyRepository.BAND_FREQUENCIES_15
            BandMode.TWENTY_BAND -> DolbyRepository.BAND_FREQUENCIES_20
        }
        
        if (preset.bandGains.size != sourceFreqs.size) {
            DolbyConstants.dlog(TAG, 
                "Preset band count mismatch: expected ${sourceFreqs.size}, got ${preset.bandGains.size}")
            return targetFreqs.map { BandGain(frequency = it, gain = 0) }
        }

        return targetFreqs.map { targetFreq ->
            val closestIdx = sourceFreqs.indexOfFirst { it >= targetFreq }
            val gain = when {
                closestIdx == -1 -> {
                    preset.bandGains.lastOrNull()?.gain ?: 0
                }
                closestIdx == 0 -> {
                    preset.bandGains.firstOrNull()?.gain ?: 0
                }
                else -> {
                    val prevFreq = sourceFreqs[closestIdx - 1]
                    val nextFreq = sourceFreqs[closestIdx]
                    val prevGain = preset.bandGains.getOrNull(closestIdx - 1)?.gain ?: 0
                    val nextGain = preset.bandGains.getOrNull(closestIdx)?.gain ?: 0
                    
                    val ratio = (targetFreq - prevFreq).toFloat() / (nextFreq - prevFreq)
                    (prevGain + ratio * (nextGain - prevGain)).toInt()
                }
            }
            BandGain(frequency = targetFreq, gain = gain)
        }
    }

    fun canEditCurrentPreset(): Boolean {
        val state = _uiState.value
        if (state is EqualizerUiState.Success) {
            return state.currentPreset.bandMode == currentBandMode
        }
        return false
    }

    fun getCurrentPresetBandMode(): BandMode? {
        val state = _uiState.value
        if (state is EqualizerUiState.Success) {
            return state.currentPreset.bandMode
        }
        return null
    }

    fun setBandGain(index: Int, gain: Int) {
        val state = _uiState.value as? EqualizerUiState.Success ?: return
        if (index !in state.bandGains.indices) {
            DolbyConstants.dlog(TAG, "Ignoring out-of-bounds band index: $index")
            return
        }
        val isFlatPreset = state.currentPreset.name == context.getString(R.string.dolby_preset_default)
        if (!isFlatPreset && state.currentPreset.bandMode != currentBandMode) {
            ToastHelper.showToast(
                context,
                "Cannot edit ${state.currentPreset.bandMode.displayName} preset in ${currentBandMode.displayName} mode. " +
                "Switch to ${state.currentPreset.bandMode.displayName} or select a different preset."
            )
            return
        }
        val newBandGains = state.bandGains.toMutableList()
        newBandGains[index] = newBandGains[index].copy(gain = gain)
        _uiState.value = state.copy(bandGains = newBandGains)

        viewModelScope.launch(Dispatchers.IO) {
            eqMutex.withLock {
                try {
                    repository.setEqualizerGainsAllProfiles(newBandGains, currentBandMode)
                    loadEqualizerInternal()
                } catch (e: Exception) {
                    DolbyConstants.dlog(TAG, "Error setting band gain: ${e.message}")
                }
            }
        }
    }

    private fun validatePresetName(name: String): String? {
        if (name.isEmpty()) return "Preset name cannot be empty"
        if (name.length > MAX_PRESET_NAME_LENGTH) {
            return context.getString(R.string.dolby_geq_preset_name_too_long)
        }
        return null
    }

    fun savePreset(name: String): String? {
        val state = _uiState.value
        if (state !is EqualizerUiState.Success) return "Invalid state"
        
        val trimmedName = name.trim()
        validatePresetName(trimmedName)?.let { return it }
        
        if (state.presets.any { it.name.equals(trimmedName, ignoreCase = true) }) {
            return context.getString(R.string.dolby_geq_preset_name_exists)
        }
        
        if (state.bandGains.size != currentBandMode.bandCount) {
            return "Invalid band count"
        }
        
        viewModelScope.launch(Dispatchers.IO) {
            try {
                repository.addUserPreset(trimmedName, state.bandGains, currentBandMode)
                loadEqualizer()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error saving preset: ${e.message}")
            }
        }
        
        return null
    }

    fun deletePreset(preset: EqualizerPreset) {
        if (!preset.isUserDefined) return
        
        viewModelScope.launch(Dispatchers.IO) {
            try {
                repository.deleteUserPreset(preset.name)
                loadEqualizer()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error deleting preset: ${e.message}")
            }
        }
    }

    fun saveImportedPreset(preset: EqualizerPreset): String? {
        val state = _uiState.value
        if (state !is EqualizerUiState.Success) return "Invalid state"
        
        val trimmedName = preset.name.trim()
        validatePresetName(trimmedName)?.let { return it }
        
        if (state.presets.any { it.name.equals(trimmedName, ignoreCase = true) }) {
            return context.getString(R.string.dolby_geq_preset_name_exists)
        }
        
        if (preset.bandGains.size != preset.bandMode.bandCount) {
            return "Invalid band count"
        }
        
        viewModelScope.launch(Dispatchers.IO) {
            try {
                repository.addUserPreset(
                    trimmedName, 
                    preset.bandGains, 
                    preset.bandMode
                )
                loadEqualizer()
            } catch (e: Exception) {
                DolbyConstants.dlog(TAG, "Error saving imported preset: ${e.message}")
            }
        }
        
        return null
    }

    fun resetGains() {
        viewModelScope.launch(Dispatchers.IO) {
            eqMutex.withLock {
                try {
                    val flatPreset = getBuiltInPresets(currentBandMode).first()
                    repository.setEqualizerGainsAllProfiles(flatPreset.bandGains, currentBandMode)
                    loadEqualizerInternal()
                } catch (e: Exception) {
                    DolbyConstants.dlog(TAG, "Error resetting gains: ${e.message}")
                }
            }
        }
    }

    override fun onCleared() {
        isCleared = true
        loadJob?.cancel()
        loadJob = null
        viewModelScope.coroutineContext.cancelChildren()
        profileChangeJob?.cancel()
        profileChangeJob = null
        super.onCleared()
    }
    
    companion object {
        private const val TAG = "EqualizerViewModel"
        private const val MAX_PRESET_NAME_LENGTH = 50
    }
}
