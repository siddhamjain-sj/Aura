package dev.aura.assistant

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import rikka.shizuku.Shizuku
import java.util.Locale

data class DeviceInfo(
    val free: Long,
    val total: Long,
    val temperature: String,
    val battery: Int,
    val thermal: String,
    val charging: Boolean,
    val shizuku: String
)

fun gb(bytes: Long): String =
    String.format(
        Locale.US,
        "%.2f GB",
        bytes / 1_000_000_000.0
    )

fun hasPermission(context: Context, permission: String): Boolean {
    return context.checkSelfPermission(permission) ==
        PackageManager.PERMISSION_GRANTED
}

fun videoAccess(context: Context): Boolean {
    return hasPermission(
        context,
        Manifest.permission.READ_MEDIA_VIDEO
    ) || (
        Build.VERSION.SDK_INT >= 34 &&
        hasPermission(
            context,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        )
    )
}

fun shizukuStatus(): String {
    return runCatching {
        when {
            !Shizuku.pingBinder() -> "Disconnected"
            Shizuku.checkSelfPermission() ==
                PackageManager.PERMISSION_GRANTED ->
                    "Connected • UID ${Shizuku.getUid()}"
            else -> "Permission needed"
        }
    }.getOrDefault("Unavailable")
}

fun deviceInfo(context: Context): DeviceInfo {
    val storage = StatFs(
        Environment.getDataDirectory().absolutePath
    )

    val battery = context.registerReceiver(
        null,
        IntentFilter(Intent.ACTION_BATTERY_CHANGED)
    )

    val temperature = battery?.getIntExtra(
        BatteryManager.EXTRA_TEMPERATURE,
        -1
    ) ?: -1

    val level = battery?.getIntExtra(
        BatteryManager.EXTRA_LEVEL,
        -1
    ) ?: -1

    val scale = battery?.getIntExtra(
        BatteryManager.EXTRA_SCALE,
        100
    ) ?: 100

    val percentage = if (level >= 0 && scale > 0) {
        level * 100 / scale
    } else {
        -1
    }

    val status = battery?.getIntExtra(
        BatteryManager.EXTRA_STATUS,
        -1
    )

    val power = context.getSystemService(
        PowerManager::class.java
    )

    val thermal = when (power?.currentThermalStatus) {
        PowerManager.THERMAL_STATUS_NONE -> "Normal"
        PowerManager.THERMAL_STATUS_LIGHT -> "Light"
        PowerManager.THERMAL_STATUS_MODERATE -> "Moderate"
        PowerManager.THERMAL_STATUS_SEVERE -> "Severe"
        PowerManager.THERMAL_STATUS_CRITICAL -> "Critical"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "Emergency"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "Shutdown"
        else -> "Unknown"
    }

    return DeviceInfo(
        free = storage.availableBytes,
        total = storage.totalBytes,
        temperature = if (temperature >= 0) {
            "${temperature / 10.0}°C"
        } else {
            "Unavailable"
        },
        battery = percentage,
        thermal = thermal,
        charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL,
        shizuku = shizukuStatus()
    )
}
