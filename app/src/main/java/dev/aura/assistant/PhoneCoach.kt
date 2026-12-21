package dev.aura.assistant

import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager
import java.util.Locale

/**
 * Instant, offline coaching for the three things users ask most:
 * "storage full hai", "phone garam hai" and "phone slow hai".
 *
 * These answers are built from the phone's LIVE readings (free space,
 * battery temperature, thermal status, biggest media folders, most
 * used apps) so they are correct even with no network and no API key,
 * and they finish with an [OPEN:<token>] marker that the UI turns
 * into a one-tap button opening the exact Samsung settings page.
 *
 * NOTE: call from a background (IO) thread — the storage breakdown
 * and usage-stats queries touch content providers.
 */
object PhoneCoach {

    private fun topBreakdown(context: Context): List<StorageCategory> {
        return try {
            if (videoAccess(context) || imageAccess(context)) {
                StorageEngine.breakdown(context)
            } else {
                emptyList()
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Top foreground apps of the last 24h (needs Usage access). */
    fun topForegroundApps(context: Context, limit: Int = 3): List<String> {
        if (!hasUsageAccess(context)) return emptyList()
        return try {
            val usm = context.getSystemService(UsageStatsManager::class.java)
                ?: return emptyList()
            val end = System.currentTimeMillis()
            val begin = end - 24L * 60L * 60L * 1000L
            val stats = usm.queryUsageStats(
                UsageStatsManager.INTERVAL_DAILY,
                begin,
                end
            ) ?: return emptyList()

            val byPackage = stats
                .filter { it.totalTimeInForeground > 0 }
                .groupBy { it.packageName }
                .mapValues { entry ->
                    entry.value.sumOf { it.totalTimeInForeground }
                }

            val pm = context.packageManager
            byPackage.entries
                .sortedByDescending { it.value }
                .take(limit)
                .mapNotNull { entry ->
                    runCatching {
                        pm.getApplicationLabel(
                            pm.getApplicationInfo(entry.key, 0)
                        ).toString()
                    }.getOrNull()
                }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun storageAdvice(context: Context, info: DeviceInfo): String {
        val pct = info.usedPercent
        val top = topBreakdown(context).take(3)

        val sb = StringBuilder()
        sb.append("Storage ka haal: ").append(humanBytes(info.free))
            .append(" free hai")
        if (pct >= 0) sb.append(" (").append(pct).append("% bhara hua)")
        sb.append(", total ").append(humanBytes(info.total)).append(".\n\n")

        if (top.isNotEmpty()) {
            sb.append("Sabse zyada jagah yahan hai:\n")
            top.forEach { cat ->
                sb.append("• ").append(cat.label).append(" — ")
                    .append(humanBytes(cat.bytes))
                    .append(" (").append(cat.count).append(" files)\n")
            }
            sb.append("\nPehle yahi saaf karo, sabse zyada jagah wapas milegi.\n\n")
        }

        sb.append("Samsung me storage banane ke steps:\n")
        sb.append("1) Duplicate videos: Storage tab me \"Find duplicate videos\" chalao — ye app bilkul same videos dhoondta hai, kuch delete nahi karta. Extra copies wala hissa dikhega.\n")
        sb.append("2) Bade apps ka CACHE: Settings > Apps > app chuno > Storage > Clear cache. (\"Clear data\" mat dabana — photos/chats/categories ud jayenge.)\n")
        val biggestIsWhatsApp = top.firstOrNull()?.label?.contains("WhatsApp") == true
        if (biggestIsWhatsApp) {
            sb.append("3) WhatsApp sabse bada hai: WhatsApp > Settings > Storage and data > Manage storage — forwarded videos/photos delete karo, chats delete nahi honge.\n")
        } else {
            sb.append("3) WhatsApp: WhatsApp > Settings > Storage and data > Manage storage — forwarded videos delete karo.\n")
        }
        sb.append("4) My Files > Categories > Large files aur Downloads — purane APK, ZIP, PDFs delete ya pen-drive/Google Drive me bhej do.\n")
        sb.append("5) Trash khali karo: Gallery > Trash aur My Files > Recycle bin — delete ki hui files 30 din tak jagah rokti hain.\n")
        sb.append("6) Camera ke purane videos Google Drive/SD card me daal ke phone se hatao. Apps ke liye: Settings > Apps > sort by size dekh ke unused apps hatao.\n")
        if (pct >= 85) {
            sb.append("\n⚠ Storage 85%+ bhar gaya hai — phone slow aur garam hone ki ek wajah yahi hai. Pehle upar wale 1–3 steps karo.")
        }
        sb.append("\n[OPEN:storage]")
        return sb.toString()
    }

    fun coolingAdvice(context: Context, info: DeviceInfo): String {
        val sb = StringBuilder()
        val tempText = if (info.tempCelsius >= 0f) {
            String.format(Locale.US, "%.1f°C", info.tempCelsius)
        } else {
            info.temperature
        }
        sb.append("Phone ka haal: battery ")
            .append(if (info.battery >= 0) "${info.battery}%" else "?")
            .append(", temperature ").append(tempText)
            .append(", thermal ").append(info.thermal)
        if (info.charging) sb.append(", charging chal rahi hai")
        sb.append(".\n\n")

        if (info.isHot) {
            sb.append("⚠ Phone zyada garam hai — abhi turant ye karo:\n")
            sb.append("• Heavy apps (game, camera, video) band karo aur charging roko.\n")
            sb.append("• Case utaar ke phone ko hawa me, sakht flat surface par rakho. Takiye/bistar par charge mat karo. Fridge/freezer me BILKUL mat rakhna.\n")
            sb.append("• 10–15 minute thanda hone do, phir normal use karo.\n\n")
        }

        val topApps = topForegroundApps(context)
        if (topApps.isNotEmpty()) {
            sb.append("Pichle 24 ghante me sabse zyada ye apps khule rahe — garam karne wale aksar yahi hote hain: ")
                .append(topApps.joinToString(", "))
                .append(".\n\n")
        } else if (!hasUsageAccess(context)) {
            sb.append("Tip: System tab / Settings > Special app access > Usage data access me AURA ko permission do, to main bata dunga kaunsi app sabse zyada garam kar rahi hai.\n\n")
        }

        sb.append("Phone thanda rakhne ke Samsung steps:\n")
        sb.append("1) Settings > Battery and device care > Battery > Background usage limits — jo apps use nahi karte unko \"Sleep\" ya \"Deep sleeping apps\" me daal do. Background me chalne wali apps garam karti hain.\n")
        sb.append("2) Din me 60Hz kar do (Display > Motion smoothness) aur brightness kam rakho — high refresh + full brightness sabse zyada heat karta hai.\n")
        sb.append("3) Garam hone par fast charging band karke normal charging karo. Battery > More battery settings > Protect battery ON karke limit 85% rakho — lambi umar + kam garam.\n")
        sb.append("4) Recent apps saaf rakho, aur Settings > Battery and device care > Optimize now dabao.\n")
        sb.append("5) 5G, hotspot aur live location garam hone par thodi der band karo.\n")

        val token = if (info.thermalLevel >= PowerManager.THERMAL_STATUS_MODERATE) {
            "battery"
        } else {
            "devicecare"
        }
        sb.append("\n[OPEN:").append(token).append("]")
        return sb.toString()
    }

    fun speedAdvice(context: Context, info: DeviceInfo): String {
        val sb = StringBuilder()
        sb.append("Phone tez karne ke steps (Samsung):\n")
        sb.append("1) Settings > Battery and device care > Optimize now — RAM, cache aur background apps saaf hote hain. Ye sabse tez asar karta hai.\n")
        sb.append("2) Settings > Apps — unused apps uninstall karo, bade apps ka Storage > Clear cache karo.\n")
        sb.append("3) Battery > Background usage limits — peeche chalne wali apps ko Sleep me daal do.\n")
        sb.append("4) Agar storage zyada bhara hai (abhi ")
            .append(humanBytes(info.free)).append(" free hai")
        if (info.usedPercent >= 85) {
            sb.append(" — 85%+ bhara hona khud slow karta hai, pehle 'storage' bolo, plan dunga")
        }
        sb.append(").\n")
        sb.append("5) Phone restart karo aur software update check karo (Settings > Software update).\n")
        sb.append("Optional tez trick: Developer options (About phone > Software > Build number 7 baar tap) me Window/Transition animation scale 0.5x kar do — phone turant tez lagega.\n")
        sb.append("\n[OPEN:devicecare]")
        return sb.toString()
    }

    fun cacheAdvice(): String {
        return "Cache matlab temporary files — inhe saaf karne se tumhari photos, chats ya data NAHI udta, sirf app dobara download karega. Bilkul safe hai.\n\n" +
            "Samsung tarika: Settings > Battery and device care > Storage > app chuno > Clear cache.\n" +
            "Ya: Settings > Apps > app > Storage > Clear cache.\n\n" +
            "Sabse bade cache aksar WhatsApp, Instagram, YouTube aur Chrome ke hote hain — pehle inka karo.\n" +
            "⚠ \"Clear data\" GALTI se bhi mat dabana — usse app ka saara data ud jayega.\n" +
            "[OPEN:apps]"
    }

    /**
     * Short one-line tip for the storage tab coach panel.
     */
    fun storageTip(context: Context, info: DeviceInfo): String {
        val top = topBreakdown(context).firstOrNull()
        val pct = info.usedPercent
        return when {
            top != null && top.label.contains("WhatsApp") ->
                "Sabse bada hissa WhatsApp media hai (${humanBytes(top.bytes)}). WhatsApp > Storage and data > Manage storage se forwarded videos saaf karo."
            top != null && top.label.contains("Download") ->
                "Sabse bada hissa Downloads hai (${humanBytes(top.bytes)}). My Files > Downloads me purane APK/files hatao."
            top != null ->
                "Sabse bada hissa: ${top.label} (${humanBytes(top.bytes)}, ${top.count} files). Pehle yahi saaf karo."
            pct >= 0 && pct < 70 ->
                "Storage mashallah shape me hai — ${humanBytes(info.free)} free hai. Duplicate videos ke liye neeche scan chalao."
            else ->
                "Pehle duplicate scan chalao, aur storage plan ke liye AURA tab me \"storage full hai\" likho."
        }
    }
}
