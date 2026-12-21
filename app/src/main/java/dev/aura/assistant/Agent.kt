package dev.aura.assistant

import android.app.DownloadManager
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import java.util.Locale

data class InstalledApp(
    val label: String,
    val packageName: String
)

class Agent(private val context: Context) {

    companion object {
        /** Returned (as prefix) when no local rule matched. The brain
         *  uses this to decide whether to ask Gemini instead. */
        const val UNMATCHED_PREFIX = "I could not match that command yet."
    }

    @Volatile
    private var appCache: List<InstalledApp>? = null

    private val memory = context.getSharedPreferences(
        "aura_memory",
        Context.MODE_PRIVATE
    )

    private fun stripWakeWord(value: String): String {
        return value.trim()
            .replace(Regex("^aura\\s+", RegexOption.IGNORE_CASE), "")
    }

    private fun normalize(value: String): String {
        return value.lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
    }

    fun installedApps(): List<InstalledApp> {
        // Querying PackageManager on every command is slow; the
        // launcher app list barely changes during a session.
        appCache?.let { return it }

        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }

        val result = context.packageManager.queryIntentActivities(
            intent,
            PackageManager.ResolveInfoFlags.of(0L)
                ).map {
                    InstalledApp(
                        it.loadLabel(context.packageManager).toString(),
                        it.activityInfo.packageName
                    )
                }.distinctBy { it.packageName }
                    .sortedBy { it.label.lowercase(Locale.ROOT) }

        appCache = result
        return result
    }

    private fun findApp(name: String): InstalledApp? {
        val query = normalize(name)
        if (query.isBlank()) return null

        val apps = installedApps()
        val exact = apps.filter {
            normalize(it.label) == query
        }

        if (exact.size == 1) return exact.first()

        if (query.length < 3) return null

        return apps.filter {
            normalize(it.label).contains(query)
        }.singleOrNull()
    }

    private fun launch(
        intent: Intent,
        message: String
    ): String {
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            message
        } catch (e: Exception) {
            "This action is not supported by an available app."
        }
    }

    private fun openSettingsPage(token: String, message: String): String {
        return if (SettingsNavigator.open(context, token)) {
            message
        } else {
            "Settings auto nahi khula. $message"
        }
    }

    fun openApp(name: String): String {
        val app = findApp(name)
            ?: return "App not found or ambiguous: $name"

        val intent = context.packageManager
            .getLaunchIntentForPackage(app.packageName)
            ?: return "No launch activity available."

        return launch(
            intent,
            "Launch requested: ${app.label}"
        )
    }

    private fun volume(percent: Int): String {
        if (percent !in 0..100) {
            return "Volume should be between 0 and 100."
        }

        val audio = context.getSystemService(
            AudioManager::class.java
        ) ?: return "Audio service unavailable."

        val max = audio.getStreamMaxVolume(
            AudioManager.STREAM_MUSIC
        )

        val targetVolume = (max * percent / 100.0)
            .let { kotlin.math.round(it).toInt() }

        audio.setStreamVolume(
            AudioManager.STREAM_MUSIC,
            targetVolume,
            AudioManager.FLAG_SHOW_UI
        )

        val current = audio.getStreamVolume(
            AudioManager.STREAM_MUSIC
        )

        return "Media volume: $current of $max."
    }

    private fun torch(enabled: Boolean): String {
        val camera = context.getSystemService(
            CameraManager::class.java
        ) ?: return "Camera service unavailable."

        val rearId = camera.cameraIdList.firstOrNull {
            val info = camera.getCameraCharacteristics(it)
            info.get(
                CameraCharacteristics.FLASH_INFO_AVAILABLE
            ) == true &&
                info.get(
                    CameraCharacteristics.LENS_FACING
                ) == CameraCharacteristics.LENS_FACING_BACK
        }

        val id = rearId ?: camera.cameraIdList.firstOrNull {
            val info = camera.getCameraCharacteristics(it)
            info.get(
                CameraCharacteristics.FLASH_INFO_AVAILABLE
            ) == true
        } ?: return "No accessible flashlight found."

        camera.setTorchMode(id, enabled)

        return if (enabled) {
            "Torch on request sent."
        } else {
            "Torch off request sent."
        }
    }

    private fun music(
        query: String,
        target: String? = null
    ): String {
        val intent = Intent(
            MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH
        ).apply {
            putExtra(SearchManager.QUERY, query)
        }

        if (target != null) {
            val app = findApp(target)
                ?: return "Music application not found: $target"

            intent.setPackage(app.packageName)

            if (intent.resolveActivity(context.packageManager) == null) {
                return openApp(target) +
                    " Direct song search unavailable. Track: $query"
            }
        }

        return launch(
            intent,
            "Playback request sent for $query. Playback is not verified."
        )
    }

    fun remember(
        phrase: String,
        action: String
    ): Boolean {
        val key = normalize(stripWakeWord(phrase))

        if (key.length !in 2..100 ||
            action.trim().length !in 2..400
        ) {
            return false
        }

        memory.edit()
            .putString("shortcut:$key", action.trim())
            .apply()

        return true
    }

    fun shortcuts(): Map<String, String> {
        return memory.all.mapNotNull { entry ->
            val value = entry.value as? String
            if (entry.key.startsWith("shortcut:") &&
                value != null
            ) {
                entry.key.removePrefix("shortcut:") to value
            } else {
                null
            }
        }.toMap()
    }

    fun forget(phrase: String) {
        memory.edit()
            .remove("shortcut:${normalize(stripWakeWord(phrase))}")
            .apply()
    }

    private fun splitCommands(actual: String): List<String> {
        val queryPrefix = Regex(
            "^(?:search|google|youtube|play)\\s+",
            RegexOption.IGNORE_CASE
        )
        val connector = Regex(
            "\\s+aur\\s+|\\s+and then\\s+",
            RegexOption.IGNORE_CASE
        )

        return actual.split(Regex("\\s*;\\s*"))
            .flatMap { segment ->
                val trimmed = segment.trim()
                if (queryPrefix.containsMatchIn(trimmed)) {
                    listOf(trimmed)
                } else {
                    trimmed.split(connector)
                }
            }
            .map { it.trim() }
            .filter { it.isNotBlank() }
    }

    fun execute(
        input: String,
        onScanRequested: (() -> Unit)? = null,
        onTabRequested: ((Int) -> Unit)? = null
    ): String {
        val raw = stripWakeWord(input)

        val actual = memory.getString(
            "shortcut:${normalize(raw)}",
            null
        ) ?: raw

        val parts = splitCommands(actual)

        if (parts.isEmpty()) return "Please enter a command."
        if (parts.size > 5) return "Maximum five actions per command."

        return parts.joinToString("\n") { part ->
            runCatching {
                single(part, onScanRequested, onTabRequested)
            }.getOrElse {
                "Action failed: ${it.message ?: "Not available"}"
            }
        }
    }

    private fun single(
        raw: String,
        onScanRequested: (() -> Unit)?,
        onTabRequested: ((Int) -> Unit)? = null
    ): String {
        val cleaned = raw.replace(Regex("\\s+"), " ").trim()
        val text = cleaned.lowercase(Locale.ROOT)

        if (
            text == "phone status" ||
            text == "phone check karo" ||
            text == "battery" ||
            text == "storage" ||
            text == "phone kaisa hai"
        ) {
            val info = deviceInfo(context)

            val pctText = if (info.usedPercent >= 0) {
                " Storage ${info.usedPercent}% bhara hai " +
                    "(${humanBytes(info.free)} free)."
            } else {
                ""
            }
            val hotTip = if (info.isHot) {
                " Phone garam hai — \"cool karo\" bolo, turant plan dunga."
            } else {
                ""
            }

            return "Battery ${info.battery}%. " +
                "Battery temperature ${info.temperature}. " +
                "Thermal status ${info.thermal}. " +
                "Available storage ${gb(info.free)}.$pctText$hotTip"
        }

        if (text in listOf(
            "scan storage",
            "scan videos",
            "duplicate scan",
            "safai karo"
        )) {
            return if (onScanRequested != null) {
                onScanRequested()
                "Duplicate video scan requested."
            } else {
                "Open the Storage tab to start a duplicate scan."
            }
        }

        // ---- Coach: storage / cooling / speed (instant, offline) ----
        // Keyword based on the normalized text, so Hinglish questions
        // like "phone garam kyu hai" or "storage me jagah kaise banao"
        // get a real Samsung-specific plan immediately — no network,
        // no API key, never fails.
        val n = normalize(cleaned)
        val words = n.split(" ").filter { it.isNotEmpty() }

        // Cache advice (before storage: "storage cache saaf karo"
        // is really a cache question).
        if (n.contains("cache")) {
            return PhoneCoach.cacheAdvice()
        }

        // ---- Routines: charge-full alert, night DND, morning brief ----
        // Ye briefing block se PEHLE hai taaki "subah briefing lagao"
        // advice ki bajaye routine ON kare.
        val wantsOff = n.contains(" off") || n.contains("band karo") ||
            n.contains("band kar do")
        if (
            (n.contains("charge") && n.contains("full")) ||
            n.contains("charge full alert")
        ) {
            RoutineScheduler.prefs(context).edit()
                .putBoolean(
                    RoutineScheduler.KEY_CHARGE_FULL,
                    !wantsOff
                ).apply()
            if (!wantsOff) RoutineScheduler.ensureChannel(context)
            return if (wantsOff) {
                "Charge-full alert band kar diya. Battery 100% par ab nahi bolunga."
            } else {
                "Charge-full alert ON 🔋 — battery 100% hote hi bolunga " +
                    "\"Battery full hai\" + notification aayega. " +
                    "Notification permission maangega to Allow kar dena. " +
                    "Routines tab me test bhi kar sakte ho."
            }
        }

        if (n.contains("night dnd") || n.contains("raat ko dnd") ||
            (n.contains("raat") && n.contains("dnd")) ||
            n.contains("night mode lagao")
        ) {
            RoutineScheduler.setNightDnd(context, !wantsOff)
            return if (wantsOff) {
                "Night DND band kar diya 🌙"
            } else {
                "Night DND ON 🌙 — roz raat 10:00 baje DND lag jayega, " +
                    "subah 7:00 baje auto band. Pehli baar DND permission " +
                    "page aaye to AURA ko ON kar dena."
            }
        }

        if (
            (n.contains("briefing") && n.contains("lagao")) ||
            n.contains("morning briefing on") ||
            n.contains("subah briefing lagao")
        ) {
            RoutineScheduler.setMorningBriefing(context, !wantsOff)
            return if (wantsOff) {
                "Morning briefing band kar diya ☀️"
            } else {
                "Morning briefing ON ☀️ — roz subah 8:00 baje notification " +
                    "me aaj ka haal milega. Routines tab me test kar sakte ho."
            }
        }

        if (n.contains("routine") || n.contains("routines")) {
            onTabRequested?.invoke(3)
            return "Routines tab khol raha hoon ↻ — wahan 3 routines milenge: " +
                "Charge-full alert, Night DND, Morning briefing."
        }

        // ---- Cool = AWESOME (features/design tips), thanda NAHI ----
        // "phone ko cool banane ki tips do" yahan aana chahiye,
        // temperature wale cooling block me nahi. Isiliye ye block
        // cooling se PEHLE hai aur heat-words guard ke saath.
        val heatContext = n.contains("garam") || n.contains("heat") ||
            n.contains("thanda") || n.contains("temperature") ||
            n.contains("overheat") || n.contains("phone hot")
        if (!heatContext && (
                n.contains("cool") || n.contains("awesome") ||
                n.contains("amazing") || n.contains("feature") ||
                n.contains("suggestion") || n.contains("design") ||
                n.contains("idea")
            )
        ) {
            return CoolFeatures.coolTips()
        }

        // ---- Cool features (briefing, details, usage, tips...) ----
        if (n.contains("briefing") || n.contains("brief batao") ||
            n.contains("good morning") || n.contains("subah ki khabar") ||
            n.contains("aaj ka haal") || n.contains("din ka plan") ||
            n == "briefing do"
        ) {
            val infoNow = deviceInfo(context)
            return CoolFeatures.briefing(context, infoNow) + "\n" +
                CoolFeatures.healthTip(infoNow)
        }

        if (n.contains("phone details") || n.contains("device details") ||
            n.contains("device info") || n.contains("details batao") ||
            n.contains("mere phone ki details") ||
            n.contains("phone ki jankari") || n.contains("phone ki details")
        ) {
            return CoolFeatures.deviceDetails(context, deviceInfo(context))
        }

        if (n.contains("usage") || n.contains("kaunsi app zyada") ||
            n.contains("zyada use ki") || n.contains("zyada chalayi") ||
            n.contains("screen time")
        ) {
            return CoolFeatures.usageReport(context)
        }

        if (n.contains("cool tip") || n.contains("ek tip") ||
            n.contains("tip do") || n.contains("tip batao") ||
            n.contains("koi tip")
        ) {
            return CoolFeatures.tipText()
        }

        if (n.contains("health score") || n.contains("phone health") ||
            n.contains("health report")
        ) {
            return CoolFeatures.healthTip(deviceInfo(context))
        }

        if (n.contains("brightness")) {
            val number = Regex("\\d+").find(n)?.value?.toIntOrNull()
            return CoolFeatures.brightness(context, number)
        }

        if (n.contains("do not disturb") || n.contains("dont disturb") ||
            n.contains("disturb mat karo") || n == "dnd on" || n == "dnd off" ||
            n.contains("dnd on") || n.contains("dnd off")
        ) {
            val off = n.contains(" off") || n.contains("band karo")
            return CoolFeatures.doNotDisturb(context, !off)
        }

        if (n.contains("torch blink") || n.contains("blink karo") ||
            n == "sos" || n.contains("sos karo") ||
            n.contains("flash blink")
        ) {
            repeat(3) {
                torch(true)
                Thread.sleep(400)
                torch(false)
                Thread.sleep(300)
            }
            return "SOS blink kar diya ⚡ (3 baar torch blink)"
        }

        // Cooling (THANDA): sirf asli heat wale sawal yahan aate hain.
        // Bare "cool" yahan NAHI aata — cool matlab awesome, uska
        // block upar hai (coolTips). "garam hai cool karo" garam
        // word ki wajah se yahin pakda jata hai.
        if (
            words.any {
                it in setOf(
                    "garam", "overheat", "overheating", "thanda"
                )
            } ||
            n.contains("temperature") ||
            n.contains("phone hot") || n.contains("bahut heat") ||
            n.contains("heat karo") || n.contains("heat kam")
        ) {
            return PhoneCoach.coolingAdvice(context, deviceInfo(context))
        }

        // Direct settings shortcuts the coach points to.
        if (n.contains("storage settings") ||
            n.contains("internal storage")
        ) {
            return openSettingsPage(
                "storage",
                "Storage settings khul gaya hai. Upar se bade apps/files chuno — apps ke liye Settings > Apps me jaao."
            )
        }

        if (n.contains("battery saver") ||
            n.contains("power saving") ||
            n.contains("battery bachao")
        ) {
            return openSettingsPage(
                "powersaving",
                "Power saving (battery saver) khul gaya hai — ON kar do, phone thanda aur dheere chalega. Zyada garam ho to ye sabse tez help karega."
            )
        }

        if (n.contains("battery settings")) {
            return openSettingsPage(
                "battery",
                "Battery settings khul gaya hai. Background usage limits me unused apps ko Sleep me daal do — phone cool rahega."
            )
        }

        if (n.contains("device care") || n.contains("devicecare") ||
            n.contains("optimize now") || n.contains("phone optimize")
        ) {
            return openSettingsPage(
                "devicecare",
                "Samsung Device Care khul gaya hai. \"Optimize now\" dabao — RAM, cache aur battery ek saath saaf hoga."
            )
        }

        if (n == "my files" || n.contains("my files kholo") ||
            n.contains("files kholo")
        ) {
            return openSettingsPage(
                "myfiles",
                "My Files khul gaya hai. Categories > Large files se badi files hatao ya move karo."
            )
        }

        // Storage help: "storage full hai", "jagah banao", etc.
        val storageWords = listOf(
            "full", "bhar", "khatam", "help", "kaise", "tips",
            "suggest", "badhao", "badha", "clean", "saaf", "banao",
            "problem", "issue", "full hai"
        )
        if (
            (n.contains("storage") || n.contains("space") ||
                n.contains("jagah") || n.contains("memory full")) &&
            storageWords.any { n.contains(it) }
        ) {
            return PhoneCoach.storageAdvice(context, deviceInfo(context))
        }

        // Speed: "phone slow hai", "fast karo", "lag karta hai".
        if (
            words.any {
                it in setOf("slow", "lag", "hang", "hanging")
            } ||
            n.contains("fast karo") || n.contains("tez karo") ||
            n.contains("make it fast") || n.contains("phone slow")
        ) {
            return PhoneCoach.speedAdvice(context, deviceInfo(context))
        }

        if (text in listOf(
            "torch on",
            "torch on karo",
            "torch chalu karo",
            "flashlight on"
        )) {
            return torch(true)
        }

        if (text in listOf(
            "torch off",
            "torch off karo",
            "torch band karo",
            "flashlight off"
        )) {
            return torch(false)
        }

        if (text in listOf(
            "camera",
            "open camera",
            "camera kholo"
        )) {
            return launch(
                Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA),
                "Camera requested."
            )
        }

        if (text in listOf(
            "settings",
            "settings kholo",
            "open settings"
        )) {
            return launch(
                Intent(Settings.ACTION_SETTINGS),
                "Opening settings."
            )
        }

        if (text in listOf(
            "wifi",
            "wi-fi",
            "wifi settings",
            "wi-fi settings",
            "open wifi",
            "open wi-fi",
            "wifi kholo",
            "wi-fi kholo"
        )) {
            return launch(
                Intent(Settings.ACTION_WIFI_SETTINGS),
                "Opening Wi-Fi settings."
            )
        }

        if (text in listOf(
            "bluetooth",
            "bluetooth settings",
            "open bluetooth",
            "bluetooth kholo"
        )) {
            return launch(
                Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
                "Opening Bluetooth settings."
            )
        }

        if (text == "downloads" ||
            text == "downloads kholo"
        ) {
            return launch(
                Intent(DownloadManager.ACTION_VIEW_DOWNLOADS),
                "Opening downloads."
            )
        }

        val timer = Regex(
            "(?:timer\\s+)?(\\d+)\\s*(?:minute|minutes|min)" +
                "(?:\\s+ka)?\\s*(?:timer)?(?:\\s+lagao)?"
        ).matchEntire(text)

        if (timer != null) {
            val minutes = timer.groupValues[1].toIntOrNull()
                ?: return "Invalid timer."

            if (minutes !in 1..1440) {
                return "Timer allowed from 1 to 1440 minutes."
            }

            return launch(
                Intent(AlarmClock.ACTION_SET_TIMER).apply {
                    putExtra(
                        AlarmClock.EXTRA_LENGTH,
                        minutes * 60
                    )
                    putExtra(
                        AlarmClock.EXTRA_MESSAGE,
                        "AURA timer"
                    )
                },
                "Timer request: $minutes minutes."
            )
        }

        val alarm = Regex(
            "alarm\\s+(\\d{1,2}):(\\d{2})"
        ).matchEntire(text)

        if (alarm != null) {
            val hour = alarm.groupValues[1].toIntOrNull()
                ?: return "Invalid alarm time."
            val minute = alarm.groupValues[2].toIntOrNull()
                ?: return "Invalid alarm time."

            if (hour !in 0..23 || minute !in 0..59) {
                return "Invalid alarm time."
            }

            val formatted = String.format(
                Locale.US,
                "%02d:%02d",
                hour,
                minute
            )

            return launch(
                Intent(AlarmClock.ACTION_SET_ALARM).apply {
                    putExtra(AlarmClock.EXTRA_HOUR, hour)
                    putExtra(AlarmClock.EXTRA_MINUTES, minute)
                    putExtra(
                        AlarmClock.EXTRA_MESSAGE,
                        "AURA"
                    )
                },
                "Alarm requested for $formatted."
            )
        }

        val player = Regex(
            "^(.+?)\\s+(?:mein|pe|par)\\s+(.+?)" +
                "\\s+(?:play karo|chalao|lagao)$",
            RegexOption.IGNORE_CASE
        ).find(cleaned)

        if (player != null) {
            return music(
                player.groupValues[2].trim(),
                player.groupValues[1].trim()
            )
        }

        val youtube = Regex(
            "^youtube\\s+(?:pe |mein |par )?(.+)$",
            RegexOption.IGNORE_CASE
        ).find(cleaned)

        if (youtube != null) {
            val query = youtube.groupValues[1]
                .replace(
                    Regex(
                        "\\s+search karo$",
                        RegexOption.IGNORE_CASE
                    ),
                    ""
                )
                .trim()

            if (query.isBlank()) {
                return "Please provide a YouTube search query."
            }

            return launch(
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse(
                        "https://www.youtube.com/results?search_query=" +
                            Uri.encode(query)
                    )
                ),
                "YouTube search requested."
            )
        }

        val search = Regex(
            "^(?:search|google)\\s+(.+)$",
            RegexOption.IGNORE_CASE
        ).find(cleaned)

        if (search != null) {
            val query = search.groupValues[1].trim()
            if (query.isBlank()) {
                return "Please provide a search query."
            }

            return launch(
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse(
                        "https://www.google.com/search?q=" +
                            Uri.encode(query)
                    )
                ),
                "Search requested."
            )
        }

        if (text.startsWith("play ")) {
            val query = cleaned.replaceFirst(
                Regex("^play\\s+", RegexOption.IGNORE_CASE),
                ""
            ).trim()
            if (query.isNotBlank()) {
                return music(query)
            }
        }

        val open = Regex(
            "^open\\s+(.+)$",
            RegexOption.IGNORE_CASE
        ).find(cleaned)

        if (open != null) {
            return openApp(open.groupValues[1])
        }

        val kholo = Regex(
            "^(.+?)\\s+(?:kholo|open karo|chalu karo)$",
            RegexOption.IGNORE_CASE
        ).find(cleaned)

        if (kholo != null) {
            return openApp(kholo.groupValues[1])
        }

        if (text.contains("volume")) {
            val number = Regex("\\d+")
                .find(text)?.value?.toIntOrNull()

            if (number != null) return volume(number)
        }

        if (text.contains("wifi") ||
            text.contains("wi-fi")
        ) {
            return launch(
                Intent(Settings.ACTION_WIFI_SETTINGS),
                "Opening Wi-Fi settings."
            )
        }

        if (text.contains("bluetooth")) {
            return launch(
                Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
                "Opening Bluetooth settings."
            )
        }

        return UNMATCHED_PREFIX + " " +
            "You can teach me a shortcut in Memory."
    }

    /**
     * Like [execute], but returns null when nothing matched locally
     * so the caller (AuraBrain) can fall back to Gemini streaming.
     */
    fun tryExecute(
        input: String,
        onScanRequested: (() -> Unit)? = null,
        onTabRequested: ((Int) -> Unit)? = null
    ): String? {
        val result = execute(input, onScanRequested, onTabRequested)
        return if (result.contains(UNMATCHED_PREFIX)) null else result
    }
}
