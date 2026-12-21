package dev.aura.assistant

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import java.util.Calendar
import java.util.Locale

/**
 * Routines (suggestion #5): small automations you switch on once and
 * forget about —
 *
 *  • Charge-full alert: battery 100% + plugged ho to AURA bolta hai
 *    "Battery full hai, charger nikaal lo" (TTS) + notification.
 *  • Night DND: roz 22:00 par Do Not Disturb ON, 07:00 par OFF.
 *  • Morning briefing: roz 08:00 par notification me aaj ka haal
 *    (battery, storage, health score, tip).
 *
 * Alarms are inexact daily alarms (no exact-alarm permission needed)
 * and are re-scheduled after reboot by [AuraReceiver]. DND routines
 * need Notification Policy access; without it AURA posts a friendly
 * notification instead of failing silently.
 */
object RoutineScheduler {

    const val CHANNEL_ID = "aura_routines"
    const val PREFS = "routines"

    const val KEY_CHARGE_FULL = "charge_full"
    const val KEY_NIGHT_DND = "night_dnd"
    const val KEY_MORNING_BRIEF = "morning_brief"
    const val KEY_CHARGE_NOTIFIED = "charge_notified"

    const val ACTION_ALARM = "dev.aura.assistant.ROUTINE_ALARM"
    const val EXTRA_MODE = "mode"
    const val MODE_DND_ON = "dnd_on"
    const val MODE_DND_OFF = "dnd_off"
    const val MODE_BRIEFING = "briefing"

    fun prefs(context: Context) = context.getSharedPreferences(
        PREFS,
        Context.MODE_PRIVATE
    )

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
            ?: return
        val channel = android.app.NotificationChannel(
            CHANNEL_ID,
            "AURA Routines",
            NotificationManager.IMPORTANCE_HIGH
        ).apply { description = "Charge full, Night DND aur Morning briefing alerts" }
        nm.createNotificationChannel(channel)
    }

    fun setNightDnd(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_NIGHT_DND, enabled).apply()
        if (enabled) {
            scheduleDaily(context, 2201, MODE_DND_ON, 22, 0)
            scheduleDaily(context, 2202, MODE_DND_OFF, 7, 0)
        } else {
            cancelAlarm(context, 2201, MODE_DND_ON)
            cancelAlarm(context, 2202, MODE_DND_OFF)
        }
    }

    fun setMorningBriefing(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_MORNING_BRIEF, enabled).apply()
        if (enabled) {
            scheduleDaily(context, 2203, MODE_BRIEFING, 8, 0)
        } else {
            cancelAlarm(context, 2203, MODE_BRIEFING)
        }
    }

    /** Re-arm every enabled routine (app start + after reboot). */
    fun rescheduleAll(context: Context) {
        ensureChannel(context)
        val p = prefs(context)
        if (p.getBoolean(KEY_NIGHT_DND, false)) {
            scheduleDaily(context, 2201, MODE_DND_ON, 22, 0)
            scheduleDaily(context, 2202, MODE_DND_OFF, 7, 0)
        }
        if (p.getBoolean(KEY_MORNING_BRIEF, false)) {
            scheduleDaily(context, 2203, MODE_BRIEFING, 8, 0)
        }
    }

    private fun nextOccurrence(hour: Int, minute: Int): Long {
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (cal.timeInMillis <= System.currentTimeMillis()) {
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        return cal.timeInMillis
    }

    private fun alarmPendingIntent(
        context: Context,
        requestCode: Int,
        mode: String
    ): PendingIntent {
        val intent = Intent(context, RoutineAlarmReceiver::class.java).apply {
            action = ACTION_ALARM
            putExtra(EXTRA_MODE, mode)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun scheduleDaily(
        context: Context,
        requestCode: Int,
        mode: String,
        hour: Int,
        minute: Int
    ) {
        val alarms = context.getSystemService(AlarmManager::class.java)
            ?: return
        alarms.setAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            nextOccurrence(hour, minute),
            alarmPendingIntent(context, requestCode, mode)
        )
    }

    private fun cancelAlarm(context: Context, requestCode: Int, mode: String) {
        val alarms = context.getSystemService(AlarmManager::class.java)
            ?: return
        alarms.cancel(alarmPendingIntent(context, requestCode, mode))
    }
}

/** Posts AURA routine notifications (charge full, DND, briefing). */
object RoutineNotifier {

    fun notifyText(
        context: Context,
        id: Int,
        title: String,
        text: String,
        openSettings: Boolean = false,
        speak: String? = null
    ) {
        RoutineScheduler.ensureChannel(context)

        val openIntent = if (openSettings) {
            Intent(android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
        } else {
            Intent(context, MainActivity::class.java)
        }
        val contentIntent = PendingIntent.getActivity(
            context,
            id,
            openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(
            context,
            RoutineScheduler.CHANNEL_ID
        )
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(id, notification)
        }

        if (speak != null) {
            speakAsync(context, speak)
        }
    }

    private fun speakAsync(context: Context, text: String) {
        var tts: TextToSpeech? = null
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.speak(
                    text,
                    TextToSpeech.QUEUE_FLUSH,
                    null,
                    "aura_routine"
                )
                Handler(Looper.getMainLooper()).postDelayed(
                    { runCatching { tts?.shutdown() } },
                    6000
                )
            } else {
                runCatching { tts?.shutdown() }
            }
        }
        // Agar TTS engine hang ho to 8 sec me khud band kar do.
        Handler(Looper.getMainLooper()).postDelayed(
            { runCatching { tts?.shutdown() } },
            8000
        )
    }
}

/** Receives boot + charging events, re-arms routines. */
class AuraReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                RoutineScheduler.rescheduleAll(context)
                AuraWidgetProvider.refreshAll(context)
            }
            Intent.ACTION_POWER_CONNECTED -> {
                // Nayi charging session — full alert dobara allowed.
                RoutineScheduler.prefs(context).edit()
                    .putBoolean(RoutineScheduler.KEY_CHARGE_NOTIFIED, false)
                    .apply()
            }
            Intent.ACTION_BATTERY_CHANGED -> {
                val p = RoutineScheduler.prefs(context)
                if (!p.getBoolean(RoutineScheduler.KEY_CHARGE_FULL, false)) {
                    return
                }
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
                if (level < 0 || scale <= 0) return
                val percent = level * 100 / scale

                if (percent < 90) {
                    p.edit()
                        .putBoolean(
                            RoutineScheduler.KEY_CHARGE_NOTIFIED,
                            false
                        ).apply()
                    return
                }

                if (percent >= 100 && plugged != 0 &&
                    !p.getBoolean(
                        RoutineScheduler.KEY_CHARGE_NOTIFIED,
                        false
                    )
                ) {
                    p.edit()
                        .putBoolean(
                            RoutineScheduler.KEY_CHARGE_NOTIFIED,
                            true
                        ).apply()
                    RoutineNotifier.notifyText(
                        context,
                        3101,
                        "Battery full hai 🔋",
                        "Battery 100% ho gayi — charger nikaal lo, " +
                            "battery zyada healthy rahegi.",
                        speak = "Battery full ho gayi hai. Charger nikaal lo."
                    )
                }
            }
        }
    }
}

/** Handles daily routine alarms (Night DND + Morning briefing). */
class RoutineAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getStringExtra(RoutineScheduler.EXTRA_MODE)) {
            RoutineScheduler.MODE_DND_ON -> setDnd(context, true)
            RoutineScheduler.MODE_DND_OFF -> setDnd(context, false)
            RoutineScheduler.MODE_BRIEFING -> sendBriefing(context)
        }
        // Kal ke liye dobara schedule karo.
        RoutineScheduler.rescheduleAll(context)
    }

    fun setDnd(context: Context, on: Boolean) {
        val nm = context.getSystemService(NotificationManager::class.java)
            ?: return
        if (!nm.isNotificationPolicyAccessGranted) {
            RoutineNotifier.notifyText(
                context,
                3102,
                if (on) "Night DND ready hai 🌙" else "DND band karna hai",
                "DND ke liye ek permission chahiye. " +
                    "Notification tap karke AURA ko ON karo, " +
                    "phir routine chal jayega.",
                openSettings = true
            )
            return
        }
        runCatching {
            nm.setInterruptionFilter(
                if (on) {
                    NotificationManager.INTERRUPTION_FILTER_PRIORITY
                } else {
                    NotificationManager.INTERRUPTION_FILTER_ALL
                }
            )
        }
        if (on) {
            RoutineNotifier.notifyText(
                context,
                3103,
                "Night DND ON 🌙",
                "Good night! Subah 7 baje DND auto band ho jayega."
            )
        }
    }

    fun sendBriefing(context: Context) {
        val info = deviceInfo(context.applicationContext)
        val score = CoolFeatures.healthScore(info)
        val text = String.format(
            Locale.US,
            "Battery %s • Storage %s free • Temp %s • Health %d/100. %s",
            if (info.battery >= 0) "${info.battery}%" else "?",
            humanBytes(info.free),
            info.temperature,
            score,
            CoolFeatures.tipOfDay()
        )
        RoutineNotifier.notifyText(
            context,
            3104,
            "Good morning ☀️ Aaj ka haal",
            text,
            speak = "Good morning. Battery ${info.battery} percent, " +
                "storage ${humanBytes(info.free)} free hai."
        )
    }
}
