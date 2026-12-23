package com.roadcapture.app.record

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs

data class PhoneStats(
    val batteryPct: Int,
    val tempC: Float?,
    val thermalStatus: Int,
    val thermalName: String,
    val freeBytes: Long,
    val locationEnabled: Boolean,
)

fun readPhoneStats(context: Context): PhoneStats {
    val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
    val sticky = if (Build.VERSION.SDK_INT >= 33) {
        context.registerReceiver(null, filter, Context.RECEIVER_NOT_EXPORTED)
    } else {
        context.registerReceiver(null, filter)
    }
    val level = sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
    val scale = sticky?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
    val pct = if (level >= 0 && scale > 0) (level * 100f / scale).toInt() else -1
    val rawTemp = sticky?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
    val tempC = if (rawTemp == Int.MIN_VALUE) null else rawTemp / 10f
    val thermal = context.getSystemService(PowerManager::class.java).currentThermalStatus
    val dir = context.getExternalFilesDir(null) ?: context.filesDir
    val stat = StatFs(dir.absolutePath)
    val free = stat.availableBlocksLong * stat.blockSizeLong
    val locationEnabled = context.getSystemService(LocationManager::class.java).isLocationEnabled
    return PhoneStats(pct, tempC, thermal, thermalName(thermal), free, locationEnabled)
}

fun thermalName(status: Int): String = when (status) {
    PowerManager.THERMAL_STATUS_NONE -> "none"
    PowerManager.THERMAL_STATUS_LIGHT -> "light"
    PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
    PowerManager.THERMAL_STATUS_SEVERE -> "severe"
    PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
    PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
    PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
    else -> "unknown"
}

fun tooHot(stats: PhoneStats): Boolean {
    if (stats.thermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL) return true
    val temp = stats.tempC ?: return false
    return temp >= 47f
}
