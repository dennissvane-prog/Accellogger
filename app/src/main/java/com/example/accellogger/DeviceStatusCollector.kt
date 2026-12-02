package com.example.accellogger

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build

data class DeviceEmailStatus(
    val batterySummary: String,
    val connectionSummary: String,
)

class DeviceStatusCollector(context: Context) {
    private val appContext = context.applicationContext

    fun collect(): DeviceEmailStatus {
        return DeviceEmailStatus(
            batterySummary = collectBatterySummary(),
            connectionSummary = collectConnectionSummary(),
        )
    }

    private fun collectBatterySummary(): String {
        val batteryIntent = appContext.registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
        )
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val percentage = if (level >= 0 && scale > 0) {
            ((level.toLong() * 100L) / scale).toInt().coerceIn(0, 100)
        } else {
            val batteryManager =
                appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                ?.takeIf { it in 0..100 }
        }
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val plugged = batteryIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0

        return formatBatterySummary(percentage, status, plugged)
    }

    private fun collectConnectionSummary(): String {
        val connectivityManager =
            appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val activeNetwork = connectivityManager?.activeNetwork
            ?: return formatConnectionSummary(isAvailable = false)
        val capabilities = connectivityManager.getNetworkCapabilities(activeNetwork)
            ?: return formatConnectionSummary(isAvailable = false)

        val hasVpn = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        val isWifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val ssid = if (isWifi) resolveWifiSsid(capabilities) else null

        return formatConnectionSummary(
            isAvailable = true,
            isWifi = isWifi,
            ssid = ssid,
            isCellular = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
            isEthernet = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
            hasVpn = hasVpn,
        )
    }

    private fun resolveWifiSsid(capabilities: NetworkCapabilities): String? {
        val capabilitySsid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                normalizeWifiSsid((capabilities.transportInfo as? WifiInfo)?.ssid)
            } catch (_: SecurityException) {
                null
            }
        } else {
            null
        }
        if (capabilitySsid != null) {
            return capabilitySsid
        }

        return legacyWifiSsid()?.let { normalizeWifiSsid(it) }
    }

    @Suppress("DEPRECATION")
    private fun legacyWifiSsid(): String? {
        return try {
            val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wifiManager?.connectionInfo?.ssid
        } catch (_: SecurityException) {
            null
        }
    }

    companion object {
        fun normalizeWifiSsid(ssid: String?): String? {
            val trimmed = ssid?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val normalized = if (
                trimmed.length >= 2 && trimmed.startsWith('"') && trimmed.endsWith('"')
            ) {
                trimmed.substring(1, trimmed.length - 1).trim()
            } else {
                trimmed
            }
            if (
                normalized.isBlank() ||
                normalized.equals("<unknown ssid>", ignoreCase = true) ||
                normalized.equals("0x", ignoreCase = true)
            ) {
                return null
            }
            return normalized
        }

        fun formatBatterySummary(percentage: Int?, status: Int, plugged: Int): String {
            val safePercentage = percentage?.coerceIn(0, 100) ?: return "Unavailable"
            val details = mutableListOf<String>()
            when (status) {
                BatteryManager.BATTERY_STATUS_CHARGING -> details.add("Charging")
                BatteryManager.BATTERY_STATUS_FULL -> details.add("Full")
                BatteryManager.BATTERY_STATUS_DISCHARGING -> details.add("Discharging")
                BatteryManager.BATTERY_STATUS_NOT_CHARGING -> details.add("Not charging")
            }
            when (plugged) {
                BatteryManager.BATTERY_PLUGGED_AC -> details.add("AC")
                BatteryManager.BATTERY_PLUGGED_USB -> details.add("USB")
                BatteryManager.BATTERY_PLUGGED_WIRELESS -> details.add("Wireless")
            }
            return if (details.isEmpty()) {
                "$safePercentage%"
            } else {
                "$safePercentage% (${details.joinToString(", ")})"
            }
        }

        fun formatConnectionSummary(
            isAvailable: Boolean,
            isWifi: Boolean = false,
            ssid: String? = null,
            isCellular: Boolean = false,
            isEthernet: Boolean = false,
            hasVpn: Boolean = false,
        ): String {
            if (!isAvailable) {
                return "Unavailable"
            }
            val vpnSuffix = if (hasVpn) " (VPN)" else ""
            return when {
                isWifi -> {
                    val normalizedSsid = normalizeWifiSsid(ssid)
                    val ssidLabel = normalizedSsid?.let { "SSID: $it" } ?: "SSID unavailable"
                    val vpnLabel = if (hasVpn) ", VPN" else ""
                    "Wi-Fi ($ssidLabel$vpnLabel)"
                }
                isCellular -> "Mobile$vpnSuffix"
                isEthernet -> "Ethernet$vpnSuffix"
                hasVpn -> "VPN"
                else -> "Other"
            }
        }
    }
}