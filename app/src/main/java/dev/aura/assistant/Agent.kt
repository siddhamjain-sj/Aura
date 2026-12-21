package dev.aura.assistant

import android.Manifest
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class InstalledApp(
    val label: String,
    val packageName: String
)

data class ToolSpec(
    val name: String,
    val description: String,
    val parameters: Map<String, Any?>
) {
    fun toLlm(): Map<String, Any?> = Json.obj(
        "type" to "function",
        "function" to Json.obj(
            "name" to name,
            "description" to description,
            "parameters" to parameters
        )
    )
}

data class ToolResult(
    val spoken: String,
    val display: String = spoken,
    val triggersScan: Boolean = false,
    val needsPermission: String? = null
)

class Agent(private val context: Context) {

    private val memory = context.getSharedPreferences(
        "aura_memory",
        Context.MODE_PRIVATE
    )

    private val notesStore = context.getSharedPreferences(
        "aura_notes",
        Context.MODE_PRIVATE
    )

    private val main = Handler(Looper.getMainLooper())

    private val appAliases = mapOf(
        "whatsapp" to "com.whatsapp",
        "instagram" to "com.instagram.android",
        "youtube" to "com.google.android.youtube",
        "chrome" to "com.android.chrome",
        "calculator" to "com.google.android.calculator",
        "camera" to "com.sec.android.app.camera",
        "gallery" to "com.sec.android.gallery3d",
        "phone" to "com.android.dialer",
        "dialer" to "com.android.dialer",
        "messages" to "com.google.android.apps.messaging",
        "sms" to "com.google.android.apps.messaging",
        "spotify" to "com.spotify.music",
        "maps" to "com.google.android.apps.maps",
        "gmail" to "com.google.android.gm",
        "clock" to "com.google.android.deskclock",
        "play store" to "com.android.vending",
        "telegram" to "org.telegram.messenger",
        "facebook" to "com.facebook.katana",
        "snapchat" to "com.snapchat.android",
        "netflix" to "com.netflix.mediaclient",
        "settings" to "com.android.settings",
        "files" to "com.google.android.documentsui"
    )

    // ---------- tools ----------

    fun tools(): List<ToolSpec> {
        fun schema(
            properties: Map<String, Any?>,
            required: List<String> = emptyList()
        ): Map<String, Any?> = Json.obj(
            "type" to "object",
            "properties" to properties,
            "required" to required
        )

        fun prop(type: String, description: String): Map<String, Any?> = Json.obj(
            "type" to type,
            "description" to description
        )

        return listOf(
            ToolSpec(
                "device_status",
                "Get the phone's current battery level, charging state, battery temperature, thermal status, free storage, and current time and date.",
                schema(emptyMap())
            ),
            ToolSpec(
                "open_app",
                "Open an installed app by name or package, e.g. WhatsApp, Calculator, Settings, YouTube.",
                schema(
                    mapOf("app" to prop("string", "App name or package")),
                    listOf("app")
                )
            ),
            ToolSpec(
                "list_apps",
                "List installed launchable applications, optionally filtered by a name fragment.",
                schema(mapOf("filter" to prop("string", "Optional name filter")))
            ),
            ToolSpec(
                "set_torch",
                "Turn the phone flashlight/torch on or off.",
                schema(
                    mapOf("on" to prop("boolean", "true to turn on, false to turn off")),
                    listOf("on")
                )
            ),
            ToolSpec(
                "set_volume",
                "Set the media volume to an absolute percentage, or change it with a delta.",
                schema(
                    mapOf(
                        "percent" to prop("integer", "Target volume 0-100"),
                        "delta" to prop("integer", "Change volume by this amount, e.g. 10 or -10")
                    )
                )
            ),
            ToolSpec(
                "media_control",
                "Control music playback: play, pause, next, previous, or toggle play/pause.",
                schema(
                    mapOf("action" to prop("string", "play | pause | toggle | next | previous")),
                    listOf("action")
                )
            ),
            ToolSpec(
                "play_media",
                "Ask the music app to play a song, artist or playlist matching a query.",
                schema(
                    mapOf(
                        "query" to prop("string", "Song, artist or playlist"),
                        "app" to prop("string", "Optional music app name")
                    ),
                    listOf("query")
                )
            ),
            ToolSpec(
                "search_web",
                "Open a Google search in the browser.",
                schema(
                    mapOf("query" to prop("string", "Search query")),
                    listOf("query")
                )
            ),
            ToolSpec(
                "search_youtube",
                "Open YouTube search results for a query.",
                schema(
                    mapOf("query" to prop("string", "YouTube search query")),
                    listOf("query")
                )
            ),
            ToolSpec(
                "open_url",
                "Open an https URL in the browser.",
                schema(
                    mapOf("url" to prop("string", "Full URL")),
                    listOf("url")
                )
            ),
            ToolSpec(
                "navigate",
                "Open map directions to a destination.",
                schema(
                    mapOf("destination" to prop("string", "Place or address")),
                    listOf("destination")
                )
            ),
            ToolSpec(
                "set_timer",
                "Start a countdown timer for the given number of minutes.",
                schema(
                    mapOf("minutes" to prop("integer", "Timer length in minutes")),
                    listOf("minutes")
                )
            ),
            ToolSpec(
                "set_alarm",
                "Set an alarm for the given 24-hour time.",
                schema(
                    mapOf(
                        "hour" to prop("integer", "Hour 0-23"),
                        "minute" to prop("integer", "Minute 0-59"),
                        "label" to prop("string", "Optional alarm label")
                    ),
                    listOf("hour", "minute")
                )
            ),
            ToolSpec(
                "add_note",
                "Save a short note or reminder on the device.",
                schema(
                    mapOf("text" to prop("string", "Note content")),
                    listOf("text")
                )
            ),
            ToolSpec(
                "list_notes",
                "List saved notes.",
                schema(emptyMap())
            ),
            ToolSpec(
                "call_contact",
                "Open the dialer to call a contact by name, or dial a number.",
                schema(
                    mapOf(
                        "name" to prop("string", "Contact name"),
                        "number" to prop("string", "Phone number")
                    )
                )
            ),
            ToolSpec(
                "send_sms",
                "Open the messaging app with a pre-filled SMS to a number.",
                schema(
                    mapOf(
                        "to" to prop("string", "Recipient phone number"),
                        "message" to prop("string", "Message text")
                    ),
                    listOf("to")
                )
            ),
            ToolSpec(
                "compose_email",
                "Open an email composer with recipient, subject and body.",
                schema(
                    mapOf(
                        "to" to prop("string", "Recipient email"),
                        "subject" to prop("string", "Subject"),
                        "body" to prop("string", "Body")
                    ),
                    listOf("to")
                )
            ),
            ToolSpec(
                "open_camera",
                "Open the camera app to take a photo.",
                schema(emptyMap())
            ),
            ToolSpec(
                "open_settings_panel",
                "Open a settings panel: wifi, bluetooth, display, sound, battery, data, location or main.",
                schema(mapOf("panel" to prop("string", "Panel name")), listOf("panel"))
            ),
            ToolSpec(
                "set_brightness",
                "Set screen brightness percentage, or open the brightness permission screen if needed.",
                schema(
                    mapOf("percent" to prop("integer", "Brightness 0-100")),
                    listOf("percent")
                )
            ),
            ToolSpec(
                "calculate",
                "Evaluate a math expression such as '12% of 500' or '(24*7)+3'.",
                schema(
                    mapOf("expression" to prop("string", "Math expression")),
                    listOf("expression")
                )
            ),
            ToolSpec(
                "scan_videos",
                "Start the duplicate video storage scan that finds identical videos in Downloads, Movies and WhatsApp folders.",
                schema(emptyMap())
            )
        )
    }

    fun llmTools(): List<Map<String, Any?>> = tools().map { it.toLlm() }

    fun runTool(name: String, args: Map<String, Any?>): ToolResult {
        return try {
            when (name) {
                "device_status" -> ToolResult(deviceStatus())
                "open_app" -> ToolResult(openApp(str(args, "app")))
                "list_apps" -> listApps(str(args, "filter"))
                "set_torch" -> ToolResult(torch(bool(args, "on")))
                "set_volume" -> {
                    val percent = int(args, "percent")
                    val delta = int(args, "delta")
                    val result = when {
                        percent != null -> volumeAbsolute(percent)
                        delta != null -> volumeDelta(delta)
                        else -> "Tell me the volume percentage you want."
                    }
                    ToolResult(result)
                }
                "media_control" -> ToolResult(mediaControl(str(args, "action")))
                "play_media" -> ToolResult(playMedia(str(args, "query"), str(args, "app")))
                "search_web" -> ToolResult(searchWeb(str(args, "query")))
                "search_youtube" -> ToolResult(searchYoutube(str(args, "query")))
                "open_url" -> ToolResult(openUrl(str(args, "url")))
                "navigate" -> ToolResult(navigate(str(args, "destination")))
                "set_timer" -> ToolResult(
                    setTimer(int(args, "minutes") ?: 0)
                )
                "set_alarm" -> ToolResult(
                    setAlarm(
                        int(args, "hour"),
                        int(args, "minute"),
                        str(args, "label")
                    )
                )
                "add_note" -> ToolResult(addNote(str(args, "text")))
                "list_notes" -> ToolResult(listNotes())
                "call_contact" -> {
                    val result = callContact(str(args, "name"), str(args, "number"))
                    ToolResult(result.spoken, result.display, needsPermission = result.needsPermission)
                }
                "send_sms" -> ToolResult(sendSms(str(args, "to"), str(args, "message")))
                "compose_email" -> ToolResult(
                    composeEmail(str(args, "to"), str(args, "subject"), str(args, "body"))
                )
                "open_camera" -> ToolResult(
                    launch(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA), "Opening the camera.")
                )
                "open_settings_panel" -> ToolResult(openSettingsPanel(str(args, "panel")))
                "set_brightness" -> ToolResult(setBrightness(int(args, "percent") ?: 50))
                "calculate" -> ToolResult(calculate(str(args, "expression")))
                "scan_videos" -> ToolResult(
                    spoken = "Starting the duplicate video scan. I'll report what I find.",
                    display = "Duplicate video scan requested.",
                    triggersScan = true
                )
                else -> ToolResult("I don't have a tool called $name yet.")
            }
        } catch (e: Exception) {
            ToolResult("That action failed: ${e.message ?: "not available"}")
        }
    }

    private fun str(args: Map<String, Any?>, key: String): String {
        return when (val value = args[key]) {
            is String -> value.trim()
            is Number -> value.toString()
            is Boolean -> value.toString()
            else -> ""
        }
    }

    private fun int(args: Map<String, Any?>, key: String): Int? {
        return when (val value = args[key]) {
            is Number -> value.toInt()
            is String -> value.trim().toDoubleOrNull()?.toInt()
            is Boolean -> if (value) 1 else 0
            else -> null
        }
    }

    private fun bool(args: Map<String, Any?>, key: String, default: Boolean = true): Boolean {
        return when (val value = args[key]) {
            is Boolean -> value
            is Number -> value != 0
            is String -> value.equals("true", true) ||
                value.equals("on", true) || value == "1"
            else -> default
        }
    }

    // ---------- app discovery ----------

    fun installedApps(): List<InstalledApp> {
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }

        return context.packageManager.queryIntentActivities(
            intent,
            PackageManager.ResolveInfoFlags.of(0L)
        ).map {
            InstalledApp(
                it.loadLabel(context.packageManager).toString(),
                it.activityInfo.packageName
            )
        }.distinctBy { it.packageName }
            .sortedBy { it.label.lowercase(Locale.ROOT) }
    }

    fun findApp(name: String): InstalledApp? {
        val query = normalize(name)
        if (query.isBlank()) return null

        val apps = installedApps()

        val aliasPackage = appAliases[query]
        if (aliasPackage != null) {
            val aliasMatch = apps.firstOrNull { it.packageName == aliasPackage }
            if (aliasMatch != null) return aliasMatch
        }

        val exact = apps.filter { normalize(it.label) == query }
        if (exact.size == 1) return exact.first()

        val starts = apps.filter {
            normalize(it.label).startsWith(query) &&
                query.length >= 2
        }
        if (starts.size == 1) return starts.first()

        if (query.length < 3) return null

        val partial = apps.filter { normalize(it.label).contains(query) }
        if (partial.size == 1) return partial.first()

        val byAliasLabel = apps.firstOrNull {
            it.packageName == appAliases[query]
        }
        if (byAliasLabel != null) return byAliasLabel

        return apps.firstOrNull {
            normalize(it.packageName).contains(query)
        }
    }

    private fun launch(intent: Intent, message: String): String {
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            message
        } catch (e: Exception) {
            "No app on this phone can handle that."
        }
    }

    fun openApp(name: String): String {
        if (name.isBlank()) return "Which app should I open?"

        val app = findApp(name)
            ?: return "I couldn't find an app called $name."

        val intent = context.packageManager
            .getLaunchIntentForPackage(app.packageName)
            ?: return "I found ${app.label}, but it has no launch screen."

        return launch(intent, "Opening ${app.label}.")
    }

    private fun listApps(filter: String): ToolResult {
        val apps = installedApps()
        val filtered = if (filter.isBlank()) {
            apps
        } else {
            val q = normalize(filter)
            apps.filter {
                normalize(it.label).contains(q) || normalize(it.packageName).contains(q)
            }
        }
        if (filtered.isEmpty()) {
            return ToolResult("No installed apps match that.")
        }
        val names = filtered.take(30).joinToString(", ") { it.label }
        val text = if (filtered.size > 30) {
            "I found ${filtered.size} apps, including $names, and more."
        } else {
            "I found ${filtered.size} apps: $names."
        }
        return ToolResult(text, "${filtered.size} apps: $names")
    }

    // ---------- device controls ----------

    fun deviceStatus(): String {
        val info = deviceInfo(context)
        val time = SimpleDateFormat("h:mm a", Locale.US).format(Date())
        val date = SimpleDateFormat("EEEE, d MMMM", Locale.US).format(Date())
        val battery = if (info.battery >= 0) "${info.battery}%" else "unknown"
        val charging = if (info.charging) ", charging" else ""
        return "It's $time on $date. Battery is $battery$charging, " +
            "battery temperature ${info.temperature}, thermal status ${info.thermal}. " +
            "You have ${gb(info.free)} free out of ${gb(info.total)}."
    }

    private fun volumeAbsolute(percent: Int): String {
        if (percent !in 0..100) {
            return "Volume should be between 0 and 100."
        }

        val audio = context.getSystemService(
            AudioManager::class.java
        ) ?: return "Audio service is unavailable."

        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val target = kotlin.math.round(max * percent / 100.0).toInt()
            .coerceIn(0, max)

        audio.setStreamVolume(
            AudioManager.STREAM_MUSIC,
            target,
            AudioManager.FLAG_SHOW_UI
        )

        return "Media volume set to $percent percent."
    }

    private fun volumeDelta(delta: Int): String {
        val audio = context.getSystemService(
            AudioManager::class.java
        ) ?: return "Audio service is unavailable."

        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val current = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val target = (current + delta).coerceIn(0, max)

        audio.setStreamVolume(
            AudioManager.STREAM_MUSIC,
            target,
            AudioManager.FLAG_SHOW_UI
        )

        val percent = if (max > 0) kotlin.math.round(target * 100.0 / max).toInt() else 0
        return "Media volume changed to $percent percent."
    }

    private fun torch(enabled: Boolean): String {
        val camera = context.getSystemService(
            CameraManager::class.java
        ) ?: return "Camera service is unavailable."

        val rearId = camera.cameraIdList.firstOrNull {
            val info = camera.getCameraCharacteristics(it)
            info.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                info.get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        }

        val id = rearId ?: camera.cameraIdList.firstOrNull {
            val info = camera.getCameraCharacteristics(it)
            info.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: return "I couldn't find an accessible flashlight."

        camera.setTorchMode(id, enabled)

        return if (enabled) "Flashlight is on." else "Flashlight is off."
    }

    private fun mediaControl(action: String): String {
        val audio = context.getSystemService(
            AudioManager::class.java
        ) ?: return "Audio service is unavailable."

        val code = when (normalize(action)) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "toggle", "play pause", "playpause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next", "next song", "skip" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous", "prev", "previous song" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> -1
        }

        if (code == -1) return "I can play, pause, skip or go back on media."

        val down = KeyEvent(KeyEvent.ACTION_DOWN, code)
        val up = KeyEvent(KeyEvent.ACTION_UP, code)
        main.post {
            audio.dispatchMediaKeyEvent(down)
            audio.dispatchMediaKeyEvent(up)
        }

        return when (code) {
            KeyEvent.KEYCODE_MEDIA_PLAY -> "Resuming playback."
            KeyEvent.KEYCODE_MEDIA_PAUSE -> "Paused."
            KeyEvent.KEYCODE_MEDIA_NEXT -> "Next track."
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> "Previous track."
            else -> "Playback toggled."
        }
    }

    fun playMedia(query: String, target: String? = null): String {
        if (query.isBlank()) return "What should I play?"

        val intent = Intent(
            MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH
        ).apply {
            putExtra(SearchManager.QUERY, query)
        }

        if (!target.isNullOrBlank()) {
            val app = findApp(target)
                ?: return "I couldn't find the music app $target."

            intent.setPackage(app.packageName)

            if (intent.resolveActivity(context.packageManager) == null) {
                return openApp(target) +
                    " Direct song search isn't available there, so try playing $query inside it."
            }
        }

        return launch(
            intent,
            "Playing $query. I can't verify audio, so let me know if it's right."
        )
    }

    private fun searchWeb(query: String): String {
        if (query.isBlank()) return "What should I search for?"
        return launch(
            Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://www.google.com/search?q=" + Uri.encode(query))
            ),
            "Searching for $query."
        )
    }

    private fun searchYoutube(query: String): String {
        if (query.isBlank()) return "What should I look up on YouTube?"
        return launch(
            Intent(
                Intent.ACTION_VIEW,
                Uri.parse(
                    "https://www.youtube.com/results?search_query=" + Uri.encode(query)
                )
            ),
            "Searching YouTube for $query."
        )
    }

    private fun openUrl(url: String): String {
        if (url.isBlank()) return "Which website should I open?"
        val fixed = if (url.startsWith("http://") || url.startsWith("https://")) {
            url
        } else {
            "https://$url"
        }
        return launch(
            Intent(Intent.ACTION_VIEW, Uri.parse(fixed)),
            "Opening ${fixed.removePrefix("https://")}."
        )
    }

    private fun navigate(destination: String): String {
        if (destination.isBlank()) return "Where would you like to go?"
        val uri = Uri.parse("geo:0,0?q=" + Uri.encode(destination))
        return launch(
            Intent(Intent.ACTION_VIEW, uri),
            "Opening directions to $destination."
        )
    }

    private fun setTimer(minutes: Int): String {
        if (minutes !in 1..1440) {
            return "I can set a timer from 1 to 1440 minutes."
        }

        return launch(
            Intent(AlarmClock.ACTION_SET_TIMER).apply {
                putExtra(AlarmClock.EXTRA_LENGTH, minutes * 60)
                putExtra(AlarmClock.EXTRA_MESSAGE, "AURA timer")
                putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            },
            "Timer set for $minutes minute${if (minutes == 1) "" else "s"}."
        )
    }

    private fun setAlarm(hour: Int?, minute: Int?, label: String): String {
        if (hour == null || minute == null || hour !in 0..23 || minute !in 0..59) {
            return "Give me a valid alarm time, like 7:30."
        }

        val formatted = String.format(Locale.US, "%02d:%02d", hour, minute)

        return launch(
            Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, hour)
                putExtra(AlarmClock.EXTRA_MINUTES, minute)
                putExtra(
                    AlarmClock.EXTRA_MESSAGE,
                    label.ifBlank { "AURA alarm" }
                )
                putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            },
            "Alarm set for $formatted."
        )
    }

    private fun openSettingsPanel(panel: String): String {
        val action = when (normalize(panel)) {
            "wifi", "wi fi", "network", "internet" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "display", "screen", "brightness" -> Settings.ACTION_DISPLAY_SETTINGS
            "sound", "audio", "volume" -> Settings.ACTION_SOUND_SETTINGS
            "battery", "power", "battery saver" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            "data", "mobile data", "sim" -> Settings.ACTION_DATA_ROAMING_SETTINGS
            "location", "gps" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "apps", "applications" -> Settings.ACTION_APPLICATION_SETTINGS
            "storage" -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS
            "notifications" -> "android.settings.APP_NOTIFICATION_SETTINGS"
            else -> Settings.ACTION_SETTINGS
        }

        return launch(Intent(action), "Opening $panel settings.")
    }

    private fun setBrightness(percent: Int): String {
        val clamped = percent.coerceIn(0, 100)
        if (!Settings.System.canWrite(context)) {
            return launch(
                Intent(
                    Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    Uri.parse("package:${context.packageName}")
                ),
                "Brightness needs one-time permission. I've opened the toggle for you."
            )
        }

        val value = (255 * clamped / 100)
        runCatching {
            Settings.System.putInt(
                context.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            )
            Settings.System.putInt(
                context.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS,
                value
            )
        }

        return "Screen brightness set to $clamped percent."
    }

    // ---------- notes ----------

    private fun readNotes(): MutableList<String> {
        val raw = notesStore.getString("notes", "[]") ?: "[]"
        val parsed = runCatching { Json.parse(raw) as? List<*> }.getOrNull()
        return parsed?.mapNotNull { it as? String }?.toMutableList() ?: mutableListOf()
    }

    private fun writeNotes(notes: List<String>) {
        notesStore.edit().putString("notes", Json.stringify(notes)).apply()
    }

    private fun addNote(text: String): String {
        if (text.isBlank()) return "What should the note say?"
        val notes = readNotes()
        notes.add(0, text.trim())
        writeNotes(notes.take(50))
        return "Noted: $text"
    }

    private fun listNotes(): String {
        val notes = readNotes()
        if (notes.isEmpty()) return "You have no saved notes yet."
        val preview = notes.take(5).mapIndexed { index, note ->
            "${index + 1}. $note"
        }.joinToString(". ")
        val more = if (notes.size > 5) " And ${notes.size - 5} more." else ""
        return "Here are your notes. $preview$more"
    }

    fun notes(): List<String> = readNotes()

    fun deleteNote(note: String) {
        val notes = readNotes()
        notes.remove(note)
        writeNotes(notes)
    }

    // ---------- communication ----------

    private fun callContact(name: String, number: String): ToolResult {
        if (number.isNotBlank()) {
            return ToolResult(
                launch(
                    Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(number)}")),
                    "Opening the dialer for $number."
                )
            )
        }

        if (name.isBlank()) {
            return ToolResult("Who should I call?")
        }

        if (!hasPermission(context, Manifest.permission.READ_CONTACTS)) {
            return ToolResult(
                spoken = "I need contacts permission to look up $name. You can dial manually for now.",
                display = "Contacts permission needed",
                needsPermission = Manifest.permission.READ_CONTACTS
            )
        }

        val digits = runCatching { lookupNumber(name) }.getOrNull()?.firstOrNull()
        if (digits.isNullOrBlank()) {
            return ToolResult("I couldn't find $name in your contacts.")
        }

        return ToolResult(
            launch(
                Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(digits)}")),
                "Calling $name."
            )
        )
    }

    private fun lookupNumber(name: String): List<String> {
        val results = mutableListOf<String>()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        val selection =
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?"
        val args = arrayOf("%${name.trim()}%")

        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            projection,
            selection,
            args,
            null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val display = cursor.getString(0) ?: continue
                val number = cursor.getString(1) ?: continue
                if (normalize(display).contains(normalize(name))) {
                    results.add(number.replace(" ", ""))
                }
                if (results.size >= 5) break
            }
        }

        return results
    }

    private fun sendSms(to: String, message: String): String {
        if (to.isBlank()) return "Who should I message?"
        val uri = Uri.parse("smsto:" + Uri.encode(to))
        val intent = Intent(Intent.ACTION_SENDTO, uri).apply {
            if (message.isNotBlank()) {
                putExtra("sms_body", message)
            }
        }
        return launch(intent, "Opening a message to $to.")
    }

    private fun composeEmail(to: String, subject: String, body: String): String {
        if (to.isBlank()) return "Who should I email?"
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:" + Uri.encode(to)))
            .apply {
                if (subject.isNotBlank()) putExtra(Intent.EXTRA_SUBJECT, subject)
                if (body.isNotBlank()) putExtra(Intent.EXTRA_TEXT, body)
            }
        return launch(intent, "Opening an email to $to.")
    }

    private fun calculate(expression: String): String {
        val value = Calc.evaluate(expression)
            ?: return "I couldn't parse that calculation."
        return "$expression is ${Calc.format(value)}."
    }

    // ---------- shortcuts (legacy "Memory") ----------

    fun remember(phrase: String, action: String): Boolean {
        val key = normalize(stripWakeWord(phrase))

        if (key.length !in 2..100 || action.trim().length !in 2..400) {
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
            if (entry.key.startsWith("shortcut:") && value != null) {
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

    fun shortcutFor(phrase: String): String? {
        return memory.getString("shortcut:${normalize(phrase)}", null)
    }

    private fun stripWakeWord(value: String): String {
        return value.trim()
            .replace(Regex("^aura\\s+", RegexOption.IGNORE_CASE), "")
    }

    fun normalize(value: String): String {
        return value.lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
    }
}
