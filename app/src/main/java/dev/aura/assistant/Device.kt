package dev.aura.assistant

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.Process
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
    val shizuku: String,
    /** Raw battery temperature in °C, -1 when the device does not report it. */
    val tempCelsius: Float = -1f,
    /** PowerManager thermal status constant, -1 when unknown. */
    val thermalLevel: Int = -1,
    val plugged: Boolean = false
) {
    /** 0..100, how full the internal storage is (-1 when unknown). */
    val usedPercent: Int
        get() = if (total > 0) {
            ((total - free) * 100 / total).toInt().coerceIn(0, 100)
        } else {
            -1
        }

    val isHot: Boolean
        get() = (tempCelsius >= 38f) ||
            thermalLevel >= PowerManager.THERMAL_STATUS_MODERATE
}

fun gb(bytes: Long): String =
    String.format(
        Locale.US,
        "%.2f GB",
        bytes / 1_000_000_000.0
    )

/** Human friendly size: B / KB / MB / GB. */
fun humanBytes(bytes: Long): String = when {
    bytes < 0 -> "?"
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    bytes < 1024L * 1024L * 1024L ->
        String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
}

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

fun imageAccess(context: Context): Boolean {
    return hasPermission(
        context,
        Manifest.permission.READ_MEDIA_IMAGES
    ) || (
        Build.VERSION.SDK_INT >= 34 &&
        hasPermission(
            context,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        )
    )
}

/**
 * True when the user has granted "Usage access" (Settings > Apps >
 * Special app access > Usage data access). Lets AURA see which apps
 * were in the foreground recently, so cooling tips can name the culprit.
 */
fun hasUsageAccess(context: Context): Boolean {
    return try {
        val ops = context.getSystemService(AppOpsManager::class.java)
            ?: return false
        ops.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName
        ) == AppOpsManager.MODE_ALLOWED
    } catch (e: Exception) {
        false
    }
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

    val temperatureTenths = battery?.getIntExtra(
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

    val plugged = (battery?.getIntExtra(
        BatteryManager.EXTRA_PLUGGED,
        0
    ) ?: 0) != 0

    val power = context.getSystemService(
        PowerManager::class.java
    )

    val thermalLevel = power?.currentThermalStatus ?: -1

    val thermal = when (thermalLevel) {
        PowerManager.THERMAL_STATUS_NONE -> "Normal"
        PowerManager.THERMAL_STATUS_LIGHT -> "Light"
        PowerManager.THERMAL_STATUS_MODERATE -> "Moderate"
        PowerManager.THERMAL_STATUS_SEVERE -> "Severe"
        PowerManager.THERMAL_STATUS_CRITICAL -> "Critical"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "Emergency"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "Shutdown"
        else -> "Unknown"
    }

    val tempCelsius = if (temperatureTenths >= 0) {
        temperatureTenths / 10f
    } else {
        -1f
    }

    return DeviceInfo(
        free = storage.availableBytes,
        total = storage.totalBytes,
        temperature = if (tempCelsius >= 0f) {
            String.format(Locale.US, "%.1f°C", tempCelsius)
        } else {
            "Unavailable"
        },
        battery = percentage,
        thermal = thermal,
        charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL,
        shizuku = shizukuStatus(),
        tempCelsius = tempCelsius,
        thermalLevel = thermalLevel,
        plugged = plugged
    )
}
