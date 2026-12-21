package dev.aura.assistant

import android.app.DownloadManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings

/**
 * Opens the exact Android / Samsung settings page for a short token
 * such as "storage", "battery" or "devicecare".
 *
 * Every token falls back gracefully: Samsung-specific pages first
 * (Device Care, My Files), then the standard AOSP settings page, and
 * finally the main Settings screen — so [open] basically always works
 * and AURA can honestly say "Settings khul gaya".
 */
object SettingsNavigator {

    private fun actionIntent(action: String): Intent = Intent(action)

    private fun launchIntentsForPackages(
        context: Context,
        packages: List<String>
    ): List<Intent> {
        val pm = context.packageManager
        return packages.mapNotNull { pkg ->
            runCatching { pm.getLaunchIntentForPackage(pkg) }.getOrNull()
        }
    }

    private fun intentsFor(context: Context, token: String): List<Intent> =
        when (token) {
            "storage" -> listOf(
                actionIntent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS),
                actionIntent(Settings.ACTION_SETTINGS)
            )
            "apps", "appstorage" -> listOf(
                actionIntent(Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS),
                actionIntent(Settings.ACTION_APPLICATION_SETTINGS)
            )
            "battery" -> listOf(
                actionIntent("android.settings.BATTERY_SAVER_SETTINGS"),
                actionIntent(Settings.ACTION_SETTINGS)
            )
            "powersaving" -> listOf(
                actionIntent("android.settings.BATTERY_SAVER_SETTINGS"),
                actionIntent(Settings.ACTION_SETTINGS)
            )
            "devicecare" -> launchIntentsForPackages(
                context,
                listOf(
                    "com.samsung.android.lool",
                    "com.samsung.android.sm_cn",
                    "com.samsung.android.sm"
                )
            ) + listOf(
                actionIntent("android.settings.BATTERY_SAVER_SETTINGS"),
                actionIntent(Settings.ACTION_SETTINGS)
            )
            "display" -> listOf(
                actionIntent(Settings.ACTION_DISPLAY_SETTINGS),
                actionIntent(Settings.ACTION_SETTINGS)
            )
            "usage" -> listOf(
                actionIntent(Settings.ACTION_USAGE_ACCESS_SETTINGS),
                actionIntent(Settings.ACTION_SETTINGS)
            )
            "myfiles" -> launchIntentsForPackages(
                context,
                listOf(
                    "com.sec.android.app.myfiles",
                    "com.google.android.documentsui"
                )
            ) + listOf(
                actionIntent(DownloadManager.ACTION_VIEW_DOWNLOADS),
                actionIntent(Settings.ACTION_SETTINGS)
            )
            "downloads" -> listOf(
                actionIntent(DownloadManager.ACTION_VIEW_DOWNLOADS),
                actionIntent(Settings.ACTION_SETTINGS)
            )
            "wifi" -> listOf(
                actionIntent(Settings.ACTION_WIFI_SETTINGS),
                actionIntent(Settings.ACTION_SETTINGS)
            )
            "bluetooth" -> listOf(
                actionIntent(Settings.ACTION_BLUETOOTH_SETTINGS),
                actionIntent(Settings.ACTION_SETTINGS)
            )
            "security" -> listOf(
                actionIntent(Settings.ACTION_SECURITY_SETTINGS),
                actionIntent(Settings.ACTION_SETTINGS)
            )
            else -> listOf(actionIntent(Settings.ACTION_SETTINGS))
        }

    private fun tryLaunch(context: Context, intent: Intent): Boolean {
        return runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    /** Returns true when some settings page was actually opened. */
    fun open(context: Context, token: String): Boolean {
        for (intent in intentsFor(context, token)) {
            if (tryLaunch(context, intent)) return true
        }
        return tryLaunch(context, Intent(Settings.ACTION_SETTINGS))
    }

    fun label(token: String): String = when (token) {
        "storage" -> "Storage settings"
        "apps", "appstorage" -> "App settings — cache saaf karo"
        "battery" -> "Battery settings"
        "powersaving" -> "Power saving"
        "devicecare" -> "Samsung Device Care"
        "display" -> "Display settings"
        "usage" -> "Usage access permission"
        "myfiles" -> "Samsung My Files"
        "downloads" -> "Downloads"
        "wifi" -> "Wi-Fi settings"
        "bluetooth" -> "Bluetooth settings"
        "security" -> "Security settings"
        else -> "Settings"
    }

    fun buttonLabel(token: String): String = "Open in Settings: ${label(token)}"
}

/**
 * Internal helper used by the Samsung-only component shortcuts.
 * Kept separate so the common paths stay simple intent actions.
 */
internal fun samsungComponentIntent(pkg: String, cls: String): Intent =
    Intent().setComponent(ComponentName(pkg, cls))
