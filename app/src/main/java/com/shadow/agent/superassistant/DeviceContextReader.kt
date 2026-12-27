package com.shadow.agent.superassistant

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import com.shadow.agent.accessibility.ShadowAccessibilityService

/**
 * Reads a one-shot [SuperAssistantLogic.DeviceContext] snapshot:
 * battery/charging from the sticky battery broadcast, connectivity
 * from [ConnectivityManager] capabilities, and the foreground app
 * from the accessibility service when it is running.
 *
 * Zero polling: every value is read synchronously on demand, no
 * receivers or callbacks are registered.
 */
class DeviceContextReader(context: Context) {

    private val appContext = context.applicationContext

    fun read(): SuperAssistantLogic.DeviceContext {
        val (percent, charging) = readBattery()
        return SuperAssistantLogic.DeviceContext(
            batteryPercent = percent,
            charging = charging,
            connectivity = readConnectivity(),
            foregroundPackage = readForegroundPackage()
        )
    }

    /** Convenience: [read] rendered as one model-friendly line. */
    fun readFormatted(): String =
        SuperAssistantLogic.formatDeviceContext(read())

    private fun readBattery(): Pair<Int?, Boolean> {
        // Sticky broadcast: registerReceiver(null, ...) returns the
        // last battery intent immediately without registering.
        val intent = runCatching {
            appContext.registerReceiver(
                null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            )
        }.getOrNull() ?: return null to false
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val percent = if (level >= 0 && scale > 0) {
            (level * 100 / scale).coerceIn(0, 100)
        } else {
            null
        }
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        return percent to charging
    }

    private fun readConnectivity(): String {
        val manager = appContext.getSystemService(
            Context.CONNECTIVITY_SERVICE
        ) as? ConnectivityManager ?: return "unknown"
        val network = runCatching { manager.activeNetwork }
            .getOrNull() ?: return "offline"
        val capabilities = runCatching {
            manager.getNetworkCapabilities(network)
        }.getOrNull() ?: return "offline"
        val transport = when {
            capabilities.hasTransport(
                NetworkCapabilities.TRANSPORT_WIFI
            ) -> "wifi"
            capabilities.hasTransport(
                NetworkCapabilities.TRANSPORT_CELLULAR
            ) -> "mobile data"
            capabilities.hasTransport(
                NetworkCapabilities.TRANSPORT_ETHERNET
            ) -> "ethernet"
            capabilities.hasTransport(
                NetworkCapabilities.TRANSPORT_VPN
            ) -> "vpn"
            else -> "connected"
        }
        val online = capabilities.hasCapability(
            NetworkCapabilities.NET_CAPABILITY_INTERNET
        ) && capabilities.hasCapability(
            NetworkCapabilities.NET_CAPABILITY_VALIDATED
        )
        return if (online) "$transport (online)" else "$transport (no internet)"
    }

    private fun readForegroundPackage(): String? {
        val service = ShadowAccessibilityService.instance ?: return null
        val tracked = ShadowAccessibilityService.foregroundPackage.value
            .trim().takeIf { it.isNotEmpty() }
        if (tracked != null) return tracked
        val root = runCatching { service.rootInActiveWindow }
            .getOrNull() ?: return null
        return try {
            root.packageName?.toString()?.trim()
                ?.takeIf { it.isNotEmpty() }
        } finally {
            @Suppress("DEPRECATION")
            runCatching { root.recycle() }
        }
    }
}
