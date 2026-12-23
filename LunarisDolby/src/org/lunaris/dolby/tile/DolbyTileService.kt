/*
 * Copyright (C) 2024-2025 Lunaris AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lunaris.dolby.tile

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import org.lunaris.dolby.DolbyConstants
import org.lunaris.dolby.R
import org.lunaris.dolby.data.DolbyRepository
import org.lunaris.dolby.service.DolbyEffectService
import java.util.concurrent.Executors

class DolbyTileService : TileService() {

    private val repository by lazy { DolbyRepository.getInstance(applicationContext) }
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onStartListening() {
        super.onStartListening()
        executor.execute { updateTileInternal() }
    }

    override fun onClick() {
        super.onClick()
        executor.execute {
            val newEnabled = !repository.getDolbyEnabled()
            repository.setDolbyEnabled(newEnabled)
            val prefs = applicationContext.getSharedPreferences("dolby_prefs", Context.MODE_PRIVATE)
            val isDeviceMemory = prefs.getBoolean(
                DolbyConstants.PREF_DEVICE_STATE_MEMORY,
                !prefs.getBoolean("app_profile_monitoring_enabled", false)
            )
            if (newEnabled || isDeviceMemory) {
                DolbyEffectService.start(applicationContext, skipSnapshotRestore = true)
            } else {
                DolbyEffectService.stop(applicationContext)
            }
            updateTileInternal()
        }
    }

    override fun onDestroy() {
        executor.shutdownNow()
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun updateTileInternal() {
        val enabled = repository.getDolbyEnabled()
        val subtitleText = getProfileName()
        val stateDesc = getString(
            if (enabled) R.string.dolby_tile_state_on else R.string.dolby_tile_state_off
        )
        mainHandler.post {
            qsTile?.apply {
                state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
                subtitle = subtitleText
                stateDescription = stateDesc
                updateTile()
            }
        }
    }

    private fun getProfileName(): String {
        val profile = repository.getCurrentProfile()
        val profiles = resources.getStringArray(R.array.dolby_profile_entries)
        val profileValues = resources.getStringArray(R.array.dolby_profile_values)

        return try {
            val index = profileValues.indexOf(profile.toString())
            if (index != -1) profiles[index] else getString(R.string.dolby_unknown)
        } catch (e: Exception) {
            getString(R.string.dolby_unknown)
        }
    }
}
