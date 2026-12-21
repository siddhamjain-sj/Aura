package dev.aura.assistant

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Home-screen widget (suggestion #1): Phone Health score, storage,
 * battery + temperature — bina app khole Samsung home screen par.
 *
 * Refresh hota hai: system updatePeriod par (30 min), app khulne par
 * ([refreshAll] MainActivity onResume se), aur reboot par.
 * Poora widget tap karne se AURA khulta hai.
 */
class AuraWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (id in appWidgetIds) {
            appWidgetManager.updateAppWidget(id, buildViews(context))
        }
    }

    companion object {

        fun buildViews(context: Context): RemoteViews {
            val info = deviceInfo(context.applicationContext)
            val score = CoolFeatures.healthScore(info)

            val views = RemoteViews(
                context.packageName,
                R.layout.widget_aura
            )

            views.setTextViewText(
                R.id.widget_health,
                "$score"
            )
            views.setTextViewText(
                R.id.widget_health_label,
                "Phone Health • ${CoolFeatures.healthLabel(score)}"
            )
            views.setProgressBar(
                R.id.widget_health_bar,
                100,
                score,
                false
            )
            views.setTextViewText(
                R.id.widget_meta,
                "💾 ${humanBytes(info.free)} free  •  " +
                    "🔋 ${if (info.battery >= 0) "${info.battery}%" else "?"}  •  " +
                    "🌡️ ${info.temperature}"
            )
            views.setTextViewText(
                R.id.widget_title,
                "AURA"
            )
            val time = SimpleDateFormat(
                "h:mm a",
                Locale("en", "IN")
            ).format(Date())
            views.setTextViewText(
                R.id.widget_updated,
                "Updated $time • dekhne ke liye tap karo"
            )

            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TASK
            }
            val pending = PendingIntent.getActivity(
                context,
                0,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_root, pending)
            return views
        }

        /** App se (onResume) saare widgets turant refresh karo. */
        fun refreshAll(context: Context) {
            runCatching {
                val manager = AppWidgetManager.getInstance(context)
                val ids = manager.getAppWidgetIds(
                    ComponentName(
                        context,
                        AuraWidgetProvider::class.java
                    )
                )
                val views = buildViews(context)
                for (id in ids) {
                    manager.updateAppWidget(id, views)
                }
            }
        }
    }
}
