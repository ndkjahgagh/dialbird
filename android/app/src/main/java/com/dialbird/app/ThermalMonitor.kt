package com.dialbird.app

import android.app.Activity
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.dialbird.app.player.IptvPlayerPool

/**
 * Registers and unregisters the Android thermal status listener and relays thermal headroom
 * changes to [IptvPlayerPool] (APP-P3-1).
 */
internal class ThermalMonitor(
    private val activity: Activity,
) {
    private var thermalListenerRegistered = false

    private val thermalStatusListener = PowerManager.OnThermalStatusChangedListener { status ->
        runCatching { IptvPlayerPool.notifyThermalStatus(status) }
    }

    fun register() {
        if (thermalListenerRegistered) return
        runCatching {
            val pm = activity.getSystemService(PowerManager::class.java) ?: return
            pm.addThermalStatusListener(ContextCompat.getMainExecutor(activity), thermalStatusListener)
            thermalListenerRegistered = true
            IptvPlayerPool.notifyThermalStatus(pm.currentThermalStatus)
        }
    }

    fun unregister() {
        if (!thermalListenerRegistered) return
        runCatching {
            activity.getSystemService(PowerManager::class.java)?.removeThermalStatusListener(thermalStatusListener)
        }
        thermalListenerRegistered = false
    }
}
