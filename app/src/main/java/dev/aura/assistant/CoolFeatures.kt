package dev.aura.assistant

import android.app.ActivityManager
import android.app.NotificationManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * The "cool" stuff — not thanda, AURA ko awesome banane wale features:
 * morning briefing, phone health score, full device details, today's
 * app-usage report, brightness + Do-Not-Disturb control, and a
 * rotating cool Samsung tip of the day. Sab local aur instant hai.
 */
object CoolFeatures {

    // ---------- Phone Health Score (0-100) ----------

    fun healthScore(info: DeviceInfo): Int {
        var score = 100
        val used = info.usedPercent
        if (used >= 0) {
            score -= when {
                used >= 90 -> 30
                used >= 85 -> 22
                used >= 70 -> 12
                used >= 50 -> 5
                else -> 0
            }
        }
        if (info.tempCelsius >= 38f) score -= 20
        else if (info.tempCelsius >= 35f) score -= 8
        if (info.thermalLevel >= PowerManager.THERMAL_STATUS_SEVERE) {
            score -= 25
        } else if (info.thermalLevel >= PowerManager.THERMAL_STATUS_MODERATE) {
            score -= 15
        } else if (info.thermalLevel == PowerManager.THERMAL_STATUS_LIGHT) {
            score -= 5
        }
        if (info.battery in 0..15) score -= 5
        return score.coerceIn(5, 100)
    }

    fun healthLabel(score: Int): String = when {
        score >= 90 -> "Excellent 🔥"
        score >= 75 -> "Good 👍"
        score >= 55 -> "Thik hai, thoda dhyan do"
        else -> "Sudhar chahiye ⚠"
    }

    fun healthTip(info: DeviceInfo): String {
        val score = healthScore(info)
        val tip = when {
            info.usedPercent >= 85 ->
                "Storage zyada bhara hai — \"storage full hai\" bolo, plan dunga."
            info.isHot ->
                "Phone garam hai — \"phone garam hai, cool karo\" bolo."
            info.battery in 0..20 ->
                "Battery kam hai — charger lagao ya battery saver ON karo."
            score >= 90 ->
                "Sab badhiya hai! Aaj ka cool tip neeche tap karke dekho."
            else ->
                "Device Care > Optimize now dabao, score aur badhega."
        }
        return "Phone Health: $score/100 — ${healthLabel(score)}\n$tip"
    }

    // ---------- Morning briefing ----------

    fun briefing(context: Context, info: DeviceInfo): String {
        val now = Calendar.getInstance()
        val hour = now.get(Calendar.HOUR_OF_DAY)
        val greeting = when {
            hour < 5 -> "Aadhi raat ho gayi 🌙"
            hour < 12 -> "Good morning ☀️"
            hour < 17 -> "Good afternoon 🌤️"
            hour < 21 -> "Good evening 🌇"
            else -> "Good night 🌙"
        }
        val dateText = SimpleDateFormat(
            "EEEE, d MMMM yyyy",
            Locale("en", "IN")
        ).format(now.time)
        val timeText = SimpleDateFormat(
            "h:mm a",
            Locale("en", "IN")
        ).format(now.time)

        val score = healthScore(info)
        val topApp = PhoneCoach.topForegroundApps(context, 1).firstOrNull()

        val sb = StringBuilder()
        sb.append(greeting).append(" Aaj ka haal:\n\n")
        sb.append("📅 ").append(dateText).append(" • ").append(timeText).append("\n")
        sb.append("🔋 Battery: ")
            .append(if (info.battery >= 0) "${info.battery}%" else "?")
        if (info.charging) sb.append(" (charging)")
        sb.append("\n💾 Storage: ").append(humanBytes(info.free))
            .append(" free hai")
        if (info.usedPercent >= 0) {
            sb.append(" (").append(info.usedPercent).append("% bhara)")
        }
        sb.append("\n🌡️ Temperature: ").append(info.temperature)
            .append(" • Thermal: ").append(info.thermal)
        sb.append("\n💚 Phone Health: ").append(score).append("/100 — ")
            .append(healthLabel(score))
        if (topApp != null) {
            sb.append("\n📱 Sabse zyada use: ").append(topApp)
        }
        sb.append("\n\n💡 Aaj ka cool tip: ").append(tipOfDay())
        return sb.toString()
    }

    // ---------- Full device details ----------

    fun deviceDetails(context: Context, info: DeviceInfo): String {
        val am = context.getSystemService(ActivityManager::class.java)
        val mem = ActivityManager.MemoryInfo()
        val ramText = if (am != null) {
            runCatching {
                am.getMemoryInfo(mem)
                "${humanBytes(mem.totalMem)} total • " +
                    "${humanBytes(mem.availMem)} free abhi"
            }.getOrDefault("pata nahi")
        } else {
            "pata nahi"
        }

        val metrics = context.resources.displayMetrics
        val screenText = "${metrics.widthPixels} × ${metrics.heightPixels} px"

        val uptimeMinutes = SystemClock.elapsedRealtime() / 60000L
        val uptimeText = when {
            uptimeMinutes < 60 -> "$uptimeMinutes minute"
            uptimeMinutes < 60 * 24 ->
                "${uptimeMinutes / 60} ghante ${uptimeMinutes % 60} minute"
            else ->
                "${uptimeMinutes / (60 * 24)} din " +
                    "${(uptimeMinutes % (60 * 24)) / 60} ghante"
        }

        return "📱 Tumhara phone:\n\n" +
            "• Brand/Model: ${Build.MANUFACTURER} ${Build.MODEL}\n" +
            "• Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n" +
            "• RAM: $ramText\n" +
            "• Screen: $screenText • density ${metrics.density}\n" +
            "• Storage: ${humanBytes(info.free)} free / ${humanBytes(info.total)}\n" +
            "• Battery: ${if (info.battery >= 0) "${info.battery}%" else "?"} " +
            "• ${info.temperature} • Thermal ${info.thermal}\n" +
            "• Shizuku: ${info.shizuku}\n" +
            "• Phone kab se ON hai: $uptimeText (restart karne se aksar slow/phone hang theek hota hai)"
    }

    // ---------- Today's usage report ----------

    fun usageReport(context: Context): String {
        if (!hasUsageAccess(context)) {
            return "Usage report ke liye pehle permission do:\n\n" +
                "Settings > Special app access > Usage data access > AURA ON.\n\n" +
                "Phir main bata dunga pichle 24 ghante me kaunsi app kitni der chali — battery aur garam hone ki asli wajah bhi wahin se pata chalti hai.\n" +
                "[OPEN:usage]"
        }

        return try {
            val usm = context.getSystemService(UsageStatsManager::class.java)
                ?: return "Usage service nahi mila."
            val end = System.currentTimeMillis()
            val begin = end - 24L * 60L * 60L * 1000L
            val stats = usm.queryUsageStats(
                UsageStatsManager.INTERVAL_DAILY,
                begin,
                end
            ) ?: return "Pichle 24 ghante ka usage data nahi mila. Thodi der phone use karke phir try karo."
            if (stats.isEmpty()) {
                return "Pichle 24 ghante ka usage data nahi mila. Thodi der phone use karke phir try karo."
            }

            val byPackage = stats
                .filter { it.totalTimeInForeground > 0 }
                .groupBy { it.packageName }
                .mapValues { entry ->
                    entry.value.sumOf { it.totalTimeInForeground }
                }
                .entries
                .sortedByDescending { it.value }
                .take(5)

            if (byPackage.isEmpty()) {
                return "Pichle 24 ghante me koi app-use data nahi mila."
            }

            val pm = context.packageManager
            val sb = StringBuilder("📊 Pichle 24 ghante ka usage:\n\n")
            byPackage.forEachIndexed { index, entry ->
                val label = runCatching {
                    pm.getApplicationLabel(
                        pm.getApplicationInfo(
                            entry.key,
                            PackageManager.ApplicationInfoFlags.of(0L)
                        )
                    ).toString()
                }.getOrDefault(entry.key)
                val minutes = entry.value / 60000L
                val timeText = if (minutes >= 60) {
                    "${minutes / 60}h ${minutes % 60}m"
                } else {
                    "$minutes min"
                }
                sb.append("${index + 1}. $label — $timeText\n")
            }
            sb.append("\nZyada time wali app hi aksar battery/garam ki wajah hoti hai. " +
                "Use kam karni hai to App timer lagao: Digital Wellbeing > App timers.")
            sb.toString()
        } catch (e: Exception) {
            "Usage report nahi ban paya: ${e.message}"
        }
    }

    // ---------- Brightness control ----------

    fun brightness(context: Context, percent: Int?): String {
        if (percent == null) {
            return try {
                val current = Settings.System.getInt(
                    context.contentResolver,
                    Settings.System.SCREEN_BRIGHTNESS
                )
                val pct = current * 100 / 255
                "Abhi brightness $pct% hai. Badalna hai to bolo: \"brightness 40\""
            } catch (e: Exception) {
                "Brightness abhi nahi padh paya. Set karne ke liye bolo: \"brightness 40\""
            }
        }

        if (percent !in 0..100) return "Brightness 0 se 100 ke beech do."

        if (!Settings.System.canWrite(context)) {
            // Permission page khol do — ek baar ON karne se hamesha kaam karega.
            runCatching {
                val intent = Intent(
                    Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            }
            return "Brightness badalne ke liye ek chhoti permission chahiye. " +
                "Jo page khula hai usme AURA ko ON karke wapas aao, phir \"brightness $percent\" dobara bolo — ho jayega."
        }

        return try {
            Settings.System.putInt(
                context.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            )
            Settings.System.putInt(
                context.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS,
                percent * 255 / 100
            )
            "Brightness $percent% kar di ✅"
        } catch (e: Exception) {
            "Brightness set nahi ho paya: ${e.message}"
        }
    }

    // ---------- Do Not Disturb ----------

    fun doNotDisturb(context: Context, on: Boolean): String {
        val nm = context.getSystemService(NotificationManager::class.java)
            ?: return "Notification service nahi mila."

        if (!nm.isNotificationPolicyAccessGranted) {
            runCatching {
                val intent = Intent(
                    Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            }
            return "DND toggle ke liye ek permission chahiye. " +
                "Jo page khula hai usme AURA ko ON karke wapas aao, " +
                "phir dobara bolo \"do not disturb ${if (on) "on" else "off"} karo\"."
        }

        return try {
            nm.setInterruptionFilter(
                if (on) {
                    NotificationManager.INTERRUPTION_FILTER_PRIORITY
                } else {
                    NotificationManager.INTERRUPTION_FILTER_ALL
                }
            )
            if (on) {
                "Do Not Disturb ON 🔕 — ab calls/notifications pareshan nahi karenge (sirf important wale aayenge)."
            } else {
                "Do Not Disturb OFF 🔔 — sab notifications wapas chalenge."
            }
        } catch (e: Exception) {
            "DND set nahi ho paya: ${e.message}"
        }
    }

    // ---------- Tip of the day ----------

    private val tips = listOf(
        "Samsung me double-tap se screen ON/OFF hota hai: Settings > Advanced features > Motions and gestures.",
        "Quick panel neeche swipe karo — wahan built-in Screen Recorder hai, koi app nahi chahiye.",
        "Good Lock app (Galaxy Store) se One UI ko apne style me badal sakte ho — icons, clock, sab.",
        "Recent apps me kisi app ko upar swipe karke split screen lagao — ek saath 2 apps chalao.",
        "Modes and Routines: charging par auto DND, raat ko Bedtime mode — Settings > Modes and Routines se banao.",
        "Camera jaldi kholne ke liye power button double-tap karo (Settings > Advanced features > Side button).",
        "Secure Folder me private photos/chats rakho — fingerprint lock ke saath.",
        "Battery > Background usage limits me purani apps ko Deep sleeping me daalo, battery zyada chalegi.",
        "Link to Windows se phone ki photos/notifications laptop par milte hain — Quick Panel me tile hai.",
        "Edge Panels: screen kinare se swipe karke apni favourite apps/contacts turant kholo.",
        "Digital Wellbeing me App timer lagao — Instagram/YouTube par daily limit set ho jayega.",
        "Private Share / Quick Share se file bina internet ke pause-free bhej sakte ho paas wale phone par.",
        "Samsung ka secret test: dialer me *#0* dial karo — screen, speaker, sensors sab test hota hai.",
        "Protect Battery ON karke limit 85% rakho — battery saalon tak healthy rahegi."
    )

    fun tipOfDay(): String {
        val day = Calendar.getInstance().get(Calendar.DAY_OF_YEAR)
        return tips[day % tips.size]
    }

    /**
     * "Phone ko cool banane ki tips do 😎" — cool matlab AWESOME
     * (features + design), thanda NAHI. Ye list temperature wale
     * cooling plan se alag hai.
     */
    fun coolTips(): String {
        return "😎 Phone ko cool banane ki tips (features + design):\n\n" +
            "🎨 Design badlo: Galaxy Themes se wallpaper + icons + clock style; Good Lock app (Galaxy Store) se One UI poora apne style me customize karo.\n" +
            "⚡ Rocket feel: Display > Motion smoothness 120Hz rakho; Developer options me animation scale 0.5x kar do — phone turant tez lagega.\n" +
            "🪟 Multitask cool: Recent apps me app ko upar swipe karo = split screen; Edge Panels me favourite apps/contacts pin karo.\n" +
            "🤖 Automation: Modes and Routines me rules banao — charge par DND, raat ko Bedtime mode, ghar pahuchte hi Wi-Fi ON.\n" +
            "🎮 Gaming mode: Game Booster me performance mode ON karo — heat aur DND auto-manage hoga.\n" +
            "📸 Camera pro: power button double-tap = turant camera; night shots ke liye Expert RAW try karo.\n" +
            "🔐 Private cool: Secure Folder me secrets; Quick Share se bina internet file bhejo.\n" +
            "🔋 Style + thanda: Protect Battery 85% ON + unused apps Deep sleeping me — battery bhi smooth, phone bhi cool.\n\n" +
            "💡 Aaj ka ek aur tip: " + tipOfDay()
    }

    fun tipText(): String =
        "💡 Cool tip:\n\n${tipOfDay()}\n\n" +
            "Roz ek naya tip milega — kal phir \"ek cool tip do\" bolna."
}
