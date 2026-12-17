/*
 * Copyright (C) 2024-2025 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.data

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.lunaris.dolby.domain.models.BandGain
import org.lunaris.dolby.domain.models.BandMode
import org.lunaris.dolby.domain.models.EqualizerPreset
import java.io.*

class PresetExportManager(private val context: Context) {

    companion object {
        private const val MIN_PRESET_FILE_VERSION = 1
        private const val PRESET_FILE_VERSION = 2
        private const val MAX_PRESET_NAME_LENGTH = 50
        private const val MAX_PRESET_JSON_CHARS = 64 * 1024
        private const val MAX_MULTI_PRESET_FILE_CHARS = 4 * 1024 * 1024
        private const val MAX_PRESETS_PER_FILE = 1000
        private const val FILE_EXTENSION = ".ldp"
        private const val MIME_TYPE = "application/json"
    }

    suspend fun exportPresetToJson(preset: EqualizerPreset): String = withContext(Dispatchers.IO) {
        val json = JSONObject().apply {
            put("version", PRESET_FILE_VERSION)
            put("name", preset.name)
            put("timestamp", System.currentTimeMillis())
            put("createdBy", "Lunaris Dolby Manager")
            put("bandMode", preset.bandMode.value)
            put("bandCount", preset.bandMode.bandCount)
            val gainsArray = JSONArray()
            preset.bandGains.forEach { bandGain ->
                gainsArray.put(JSONObject().apply {
                    put("frequency", bandGain.frequency)
                    put("gain", bandGain.gain)
                })
            }
            put("bandGains", gainsArray)
        }
        json.toString(2)
    }

    suspend fun importPresetFromJson(jsonString: String): EqualizerPreset = withContext(Dispatchers.IO) {
        if (jsonString.length > MAX_PRESET_JSON_CHARS) {
            throw IllegalArgumentException("Preset JSON is too large")
        }
        parsePresetJson(JSONObject(jsonString))
    }

    private fun parsePresetJson(json: JSONObject): EqualizerPreset {
        validateVersion(json)
        val name = json.getString("name").trim()
        if (name.isEmpty()) {
            throw IllegalArgumentException("Preset name cannot be empty")
        }
        if (name.length > MAX_PRESET_NAME_LENGTH) {
            throw IllegalArgumentException("Preset name is too long")
        }
        val bandMode = if (json.has("bandMode")) {
            val bandModeValue = json.getString("bandMode")
            BandMode.values().firstOrNull { it.value == bandModeValue }
                ?: throw IllegalArgumentException("Unsupported band mode: $bandModeValue")
        } else {
            BandMode.TEN_BAND
        }
        if (json.has("bandCount") && json.getInt("bandCount") != bandMode.bandCount) {
            throw IllegalArgumentException(
                "Band count metadata mismatch: expected ${bandMode.bandCount}, got ${json.getInt("bandCount")}"
            )
        }
        
        val gainsArray = json.getJSONArray("bandGains")
        val expectedFrequencies = expectedFrequenciesFor(bandMode)
        val expectedCount = expectedFrequencies.size
        if (gainsArray.length() != expectedCount) {
            throw IllegalArgumentException(
                "Band count mismatch: expected $expectedCount, got ${gainsArray.length()}"
            )
        }
        
        val bandGains = mutableListOf<BandGain>()
        for (i in 0 until expectedCount) {
            val gainObj = gainsArray.getJSONObject(i)
            if (gainObj.isNull("frequency") || gainObj.isNull("gain")) {
                throw IllegalArgumentException("Band $i is missing frequency or gain")
            }
            val frequency = gainObj.getInt("frequency")
            val expectedFrequency = expectedFrequencies[i]
            if (frequency != expectedFrequency) {
                throw IllegalArgumentException(
                    "Band $i frequency mismatch: expected $expectedFrequency, got $frequency"
                )
            }
            bandGains.add(BandGain(
                frequency = frequency,
                gain = gainObj.getInt("gain").coerceIn(-150, 150)
            ))
        }
        
        return EqualizerPreset(
            name = name,
            bandGains = bandGains,
            isUserDefined = true,
            bandMode = bandMode
        )
    }

    private fun validateVersion(json: JSONObject) {
        val version = if (json.has("version")) json.getInt("version") else MIN_PRESET_FILE_VERSION
        if (version < MIN_PRESET_FILE_VERSION || version > PRESET_FILE_VERSION) {
            throw IllegalArgumentException("Preset version not supported")
        }
    }

    private fun expectedFrequenciesFor(bandMode: BandMode): List<Int> {
        return when (bandMode) {
            BandMode.TEN_BAND -> DolbyRepository.BAND_FREQUENCIES_10
            BandMode.FIFTEEN_BAND -> DolbyRepository.BAND_FREQUENCIES_15
            BandMode.TWENTY_BAND -> DolbyRepository.BAND_FREQUENCIES_20
        }
    }

    private fun readLimitedText(reader: BufferedReader, maxChars: Int): String {
        val builder = StringBuilder()
        val buffer = CharArray(4096)
        while (true) {
            val count = reader.read(buffer)
            if (count < 0) break
            if (builder.length + count > maxChars) {
                throw IllegalArgumentException("Preset file is too large")
            }
            builder.append(buffer, 0, count)
        }
        return builder.toString()
    }

    suspend fun exportPresetToFile(preset: EqualizerPreset, uri: Uri): Result<Unit> = 
        withContext(Dispatchers.IO) {
            try {
                val json = exportPresetToJson(preset)
                val outputStream = context.contentResolver.openOutputStream(uri)
                    ?: throw IOException("Cannot open file for writing")
                outputStream.use { stream ->
                    BufferedWriter(OutputStreamWriter(stream, Charsets.UTF_8)).use { writer ->
                        writer.write(json)
                    }
                }
                Result.success(Unit)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun importPresetFromFile(uri: Uri): Result<EqualizerPreset> = 
        withContext(Dispatchers.IO) {
            try {
                val json = context.contentResolver.openInputStream(uri)?.use { inputStream ->
                    BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8)).use { reader ->
                        readLimitedText(reader, MAX_PRESET_JSON_CHARS)
                    }
                } ?: throw IOException("Cannot open file")
                val preset = importPresetFromJson(json)
                Result.success(preset)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun exportMultiplePresets(
        presets: List<EqualizerPreset>,
        uri: Uri
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val json = JSONObject().apply {
                put("version", PRESET_FILE_VERSION)
                put("count", presets.size)
                put("timestamp", System.currentTimeMillis())
                put("supportsBandModes", true)
                
                val presetsArray = JSONArray()
                presets.forEach { preset ->
                    presetsArray.put(JSONObject(exportPresetToJson(preset)))
                }
                put("presets", presetsArray)
            }
            val outputStream = context.contentResolver.openOutputStream(uri)
                ?: throw IOException("Cannot open file for writing")
            outputStream.use { stream ->
                BufferedWriter(OutputStreamWriter(stream, Charsets.UTF_8)).use { writer ->
                    writer.write(json.toString(2))
                }
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun importMultiplePresets(uri: Uri): Result<List<EqualizerPreset>> = 
        withContext(Dispatchers.IO) {
            try {
                val json = context.contentResolver.openInputStream(uri)?.use { inputStream ->
                    BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8)).use { reader ->
                        readLimitedText(reader, MAX_MULTI_PRESET_FILE_CHARS)
                    }
                } ?: throw IOException("Cannot open file")
                val jsonObject = JSONObject(json)
                validateVersion(jsonObject)
                val presetsArray = jsonObject.getJSONArray("presets")
                if (presetsArray.length() > MAX_PRESETS_PER_FILE) {
                    throw IllegalArgumentException("Preset file contains too many presets")
                }
                if (jsonObject.has("count") && jsonObject.getInt("count") != presetsArray.length()) {
                    throw IllegalArgumentException(
                        "Preset count mismatch: expected ${jsonObject.getInt("count")}, got ${presetsArray.length()}"
                    )
                }
                val presets = mutableListOf<EqualizerPreset>()
                for (i in 0 until presetsArray.length()) {
                    val presetJson = presetsArray.getJSONObject(i).toString()
                    presets.add(importPresetFromJson(presetJson))
                }
                Result.success(presets)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun createShareIntent(preset: EqualizerPreset): Result<android.content.Intent> = 
        withContext(Dispatchers.IO) {
            try {
                val json = exportPresetToJson(preset)
                val safeName = preset.name.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "preset" }
                val fileName = "${safeName}_${preset.bandMode.value}band$FILE_EXTENSION"
                val cacheDir = File(context.cacheDir, "shared_presets")
                cacheDir.mkdirs()
                val file = File(cacheDir, fileName)
                
                FileOutputStream(file).use { fos ->
                    BufferedWriter(OutputStreamWriter(fos, Charsets.UTF_8)).use { writer ->
                        writer.write(json)
                    }
                }
                val uri = androidx.core.content.FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    file
                )
                val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = MIME_TYPE
                    putExtra(android.content.Intent.EXTRA_STREAM, uri)
                    putExtra(android.content.Intent.EXTRA_SUBJECT, 
                        "Dolby Preset: ${preset.name} (${preset.bandMode.displayName})")
                    putExtra(android.content.Intent.EXTRA_TEXT, 
                        "Check out this custom Dolby ${preset.bandMode.displayName} audio preset!")
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                Result.success(android.content.Intent.createChooser(intent, "Share Preset"))
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun copyPresetToClipboard(preset: EqualizerPreset): Result<Unit> {
        return try {
            val json = exportPresetToJson(preset)
            withContext(Dispatchers.Main) {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) 
                    as android.content.ClipboardManager
                val clip = android.content.ClipData.newPlainText(
                    "Dolby Preset: ${preset.name} (${preset.bandMode.displayName})", 
                    json
                )
                clipboard.setPrimaryClip(clip)
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun importPresetFromClipboard(): Result<EqualizerPreset> {
        return try {
            val text = withContext(Dispatchers.Main) {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) 
                    as android.content.ClipboardManager
                val clip = clipboard.primaryClip
                if (clip != null && clip.itemCount > 0) {
                    clip.getItemAt(0).coerceToText(context)?.toString()
                } else {
                    null
                }
            }
            if (!text.isNullOrBlank()) {
                val preset = importPresetFromJson(text)
                Result.success(preset)
            } else {
                Result.failure(IllegalStateException("No data in clipboard"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
