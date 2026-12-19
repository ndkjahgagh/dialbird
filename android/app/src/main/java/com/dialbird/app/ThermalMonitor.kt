package com.dialbird.app

import android.app.Activity
import android.os.Build
import android.os.PowerManager
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.dialbird.app.player.IptvPlayerPool

/**
 * Registers and unregisters the Android thermal status listener and relays thermal headroom
 * changes to [IptvPlayerPool] (APP-P3-1).
 */
internal class ThermalMonitor(
    private val activity: Activity,
) {
    // Keep the API 29 listener type out of fields initialized when the activity starts on Pie.
    private var removeListener: (() -> Unit)? = null

    fun register() {
        if (Build.VERSION.SDK_INT < 29 || removeListener != null) return
        removeListener = runCatching { Api29.register(activity) }.getOrNull()
    }

    // Isolate the listener class itself. The Pie verifier resolves synthetic lambdas even
    // when the method containing their creation is guarded by an SDK check.
    @RequiresApi(29)
    private object Api29 {
        fun register(activity: Activity): (() -> Unit)? {
            val pm = activity.getSystemService(PowerManager::class.java) ?: return null
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                runCatching { IptvPlayerPool.notifyThermalStatus(status) }
            }
            pm.addThermalStatusListener(ContextCompat.getMainExecutor(activity), listener)
            runCatching { IptvPlayerPool.notifyThermalStatus(pm.currentThermalStatus) }
            return { pm.removeThermalStatusListener(listener) }
        }
    }

    fun unregister() {
        val remove = removeListener ?: return
        removeListener = null
        runCatching(remove)
    }
}
