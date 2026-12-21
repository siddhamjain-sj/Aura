package dev.aura.assistant

import java.util.Locale
import kotlin.random.Random

data class LocalStep(
    val call: ToolCall,
    val narration: String
)

data class LocalPlan(
    val acknowledgement: String,
    val steps: List<LocalStep> = emptyList(),
    val reply: String? = null
)

/**
 * Offline intent engine. Understands English + Hinglish and converts phrases
 * into tool calls the runtime can narrate and execute one by one.
 */
object LocalBrain {

    private val acknowledgements = listOf(
        "On it.",
        "Right away.",
        "Got it.",
        "Chalo, dekh raha hoon.",
        "Sure thing.",
        "Consider it done.",
        "Aye aye."
    )

    private val greetings = listOf(
        "Hello. AURA online. What can I do for you?",
        "Hey there. I'm listening.",
        "Namaste. Batao, kya karna hai?",
        "At your service. What do you need?"
    )

    private val capabilities =
        "I can open apps, control the torch and volume, play and pause music, " +
            "set timers and alarms, take notes, make calls and messages, " +
            "check battery and storage, scan for duplicate videos, search the web, " +
            "set alarms, navigate, and calculate. I also speak in English and Hindi."

    fun acknowledgement(): String = acknowledgements.random()

    fun unknown(): String =
        "I didn't catch a command in that. Try saying what you want me to do, " +
            "like open WhatsApp, torch on, or phone status. You can also connect " +
            "an AI brain in the Brain tab for free-form questions."

    private fun clean(input: String): String {
        return input.trim()
            .replace(Regex("\\s+"), " ")
            .replace(Regex("^aura[,\\s]+", RegexOption.IGNORE_CASE), "")
            .replace(Regex("^hey aura[,\\s]+", RegexOption.IGNORE_CASE), "")
            .replace(Regex("^ok aura[,\\s]+", RegexOption.IGNORE_CASE), "")
            .replace(Regex("^jarvis[,\\s]+", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    fun hasWakeWord(input: String): Boolean {
        val lower = input.lowercase(Locale.ROOT)
        return lower.startsWith("aura") ||
            lower.startsWith("hey aura") ||
            lower.startsWith("ok aura") ||
            lower.startsWith("jarvis")
    }

    fun plan(input: String, agent: Agent): LocalPlan? {
        val text = clean(input)
        if (text.isBlank()) return null

        val parts = splitCommands(text)
        if (parts.size > 1) {
            val steps = mutableListOf<LocalStep>()
            for (part in parts.take(5)) {
                val sub = planSingle(part, agent) ?: return null
                if (sub.steps.isEmpty()) return null
                steps.addAll(sub.steps)
            }
            return LocalPlan(acknowledgement(), steps)
        }

        return planSingle(text, agent)
    }

    private fun splitCommands(text: String): List<String> {
        val separators = listOf(";", " and then ", " then ", " phir ", " uske baad ")
        for (separator in separators) {
            if (text.contains(separator, ignoreCase = true)) {
                return text.split(separator, ignoreCase = true)
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
            }
        }

        // "volume 50 aur torch on" — split on "aur" only if both halves parse.
        val aur = Regex("\\s+aur\\s+", RegexOption.IGNORE_CASE)
        if (aur.containsMatchIn(text)) {
            val pieces = text.split(aur).map { it.trim() }.filter { it.isNotBlank() }
            if (pieces.size in 2..5) {
                val allParse = pieces.all { piece ->
                    quickRecognizable(piece)
                }
                if (allParse) return pieces
            }
        }

        return listOf(text)
    }

    private fun quickRecognizable(text: String): Boolean {
        val lower = text.lowercase(Locale.ROOT)
        val hints = listOf(
            "open", "kholo", "khol", "chalu", "launch", "start", "torch", "flashlight",
            "volume", "timer", "alarm", "play", "pause", "next", "previous", "song",
            "youtube", "search", "google", "navigate", "directions", "maps", "note",
            "remember", "yaad", "call", "dial", "message", "sms", "text", "email",
            "camera", "settings", "wifi", "wi-fi", "bluetooth", "brightness", "scan",
            "status", "battery", "storage", "calculate", "what is", "time", "date"
        )
        return hints.any { lower.contains(it) }
    }

    private fun step(
        name: String,
        args: Map<String, Any?>,
        narration: String
    ): LocalStep {
        return LocalStep(
            ToolCall(id = "local-${Random.nextInt(100000, 999999)}", name = name, arguments = Json.stringify(args)),
            narration = narration
        )
    }

    private fun planSingle(raw: String, agent: Agent): LocalPlan? {
        val text = raw.replace(Regex("\\s+"), " ").trim()
        val lower = text.lowercase(Locale.ROOT)
        val ack = acknowledgement()

        // Small talk / identity
        if (lower in listOf(
            "hello", "hi", "hey", "namaste", "namaskar", "salaam", "yo", "hi aura"
        )) {
            return LocalPlan(greetings.random(), reply = greetings.random())
        }

        if (lower.contains("who are you") || lower.contains("tum kaun") ||
            lower.contains("tumhara naam") || lower.contains("your name")
        ) {
            return LocalPlan(
                "I'm AURA, your personal device assistant.",
                reply = "I'm AURA — a fast, private assistant that lives on your phone. I can control your device, remember things for you, answer questions, and talk in English or Hindi."
            )
        }

        if (lower.contains("what can you do") || lower.contains("what do you do") ||
            lower.contains("kya kar sakte") || lower == "help" || lower == "capabilities"
        ) {
            return LocalPlan("Here's what I can do.", reply = capabilities)
        }

        if (lower in listOf("thanks", "thank you", "shukriya", "dhanyavad", "thnx", "ty")) {
            return LocalPlan("Anytime. Anything else?", reply = "Anytime. Anything else?")
        }

        if (lower in listOf("bye", "goodbye", "good night", "shab ba khair")) {
            return LocalPlan("Goodbye. I'll be here.", reply = "Goodbye. I'll be here when you need me.")
        }

        // Time/date
        if (lower == "time" || lower.contains("what time") || lower.contains("time kya") ||
            lower.contains("kitne baje") || lower.contains("samay kya")
        ) {
            return LocalPlan(ack, reply = agent.deviceStatus())
        }

        // Device status
        if (lower in listOf(
            "phone status", "phone check karo", "battery", "storage", "status",
            "phone kaisa hai", "device status", "battery check", "battery kaisi hai",
            "kitni battery hai", "battery kitni hai", "system status"
        ) || lower.contains("phone ka status") || lower.contains("battery status")
        ) {
            return LocalPlan(
                ack,
                listOf(step("device_status", emptyMap(), "Checking your phone."))
            )
        }

        // Duplicate video scan
        if (lower in listOf(
            "scan storage", "scan videos", "duplicate scan", "safai karo",
            "duplicate videos", "clean storage", "storage scan", "find duplicates",
            "video scan", "safai", "clean karo"
        ) || (lower.contains("duplicate") && lower.contains("video")) ||
            lower.contains("safai karo") || lower.contains("scan karo")
        ) {
            return LocalPlan(
                ack,
                listOf(step("scan_videos", emptyMap(), "Starting the duplicate video scan."))
            )
        }

        // Torch
        if (Regex("(?:torch|flashlight|light)\\s*(?:on|chalu|jalao|jal|start|karo on)").containsMatchIn(lower) ||
            lower in listOf("torch on", "torch on karo", "torch chalu karo", "flashlight on", "light on")
        ) {
            return LocalPlan(ack, listOf(step("set_torch", mapOf("on" to true), "Switching the flashlight on.")))
        }

        if (Regex("(?:torch|flashlight|light)\\s*(?:off|band|bujha|bujhao|hatao|close)").containsMatchIn(lower) ||
            lower in listOf("torch off", "torch off karo", "torch band karo", "flashlight off", "light off")
        ) {
            return LocalPlan(ack, listOf(step("set_torch", mapOf("on" to false), "Switching the flashlight off.")))
        }

        // Volume
        val volumeNumber = Regex("(?:volume|vol|awaaz|aawaz)\\s*(?:to|set|kar|karo|ko|par|pe)?\\s*(\\d{1,3})")
            .find(lower)
        if (volumeNumber != null) {
            val percent = volumeNumber.groupValues[1].toIntOrNull()
            if (percent != null) {
                return LocalPlan(ack, listOf(step("set_volume", mapOf("percent" to percent), "Setting the volume to $percent.")))
            }
        }

        if (lower.contains("volume up") || lower.contains("volume badhao") ||
            lower.contains("volume badha") || lower.contains("louder") ||
            lower.contains("aawaz badhao") || lower.contains("awaaz badhao")
        ) {
            return LocalPlan(ack, listOf(step("set_volume", mapOf("delta" to 15), "Turning the volume up.")))
        }

        if (lower.contains("volume down") || lower.contains("volume kam") ||
            lower.contains("volume ghatao") || lower.contains("quieter") ||
            lower.contains("aawaz kam") || lower.contains("awaaz kam")
        ) {
            return LocalPlan(ack, listOf(step("set_volume", mapOf("delta" to -15), "Turning the volume down.")))
        }

        if (lower.contains("mute") || lower.contains("silent") || lower.contains("chup karo")) {
            return LocalPlan(ack, listOf(step("set_volume", mapOf("percent" to 0), "Muting the media volume.")))
        }

        // Media control
        if (lower in listOf("pause", "pause music", "pause song", "music pause", "gaana roko", "roko", "रोको") ||
            lower.contains("pause music") || lower.contains("pause song") ||
            lower.contains("music pause") || lower.contains("gaana roko")
        ) {
            return LocalPlan(ack, listOf(step("media_control", mapOf("action" to "pause"), "Pausing playback.")))
        }

        if (lower in listOf("resume", "resume music", "play music", "continue music", "gaana chalao") ||
            lower.contains("resume music") || lower.contains("continue music")
        ) {
            return LocalPlan(ack, listOf(step("media_control", mapOf("action" to "toggle"), "Resuming playback.")))
        }

        if (lower.contains("next song") || lower.contains("next track") ||
            lower.contains("agla gaana") || lower.contains("agli song") ||
            lower == "next" || lower == "skip" || lower == "skip song"
        ) {
            return LocalPlan(ack, listOf(step("media_control", mapOf("action" to "next"), "Skipping to the next track.")))
        }

        if (lower.contains("previous song") || lower.contains("prev song") ||
            lower.contains("previous track") || lower.contains("pichla gaana") ||
            lower == "previous" || lower == "go back song"
        ) {
            return LocalPlan(ack, listOf(step("media_control", mapOf("action" to "previous"), "Going back a track.")))
        }

        // Camera
        if (lower in listOf("camera", "open camera", "camera kholo", "take photo", "take a photo", "selfie")) {
            return LocalPlan(ack, listOf(step("open_camera", emptyMap(), "Opening the camera.")))
        }

        // Settings panels
        val panels = mapOf(
            "wifi" to "wifi", "wi-fi" to "wifi", "wi fi" to "wifi", "hotspot" to "wifi",
            "bluetooth" to "bluetooth", "display" to "display", "sound" to "sound",
            "battery saver" to "battery", "location" to "location", "gps" to "location",
            "storage settings" to "storage", "notifications" to "notifications"
        )
        if (lower.contains("settings") || lower.contains("setting kholo") ||
            lower == "open settings" || lower == "settings kholo" ||
            lower in listOf("wifi", "wi-fi", "bluetooth", "wifi kholo", "wi-fi kholo", "bluetooth kholo")
        ) {
            val panel = panels.entries.firstOrNull { lower.contains(it.key) }?.value ?: "main"
            val narration = if (panel == "main") "Opening settings." else "Opening $panel settings."
            return LocalPlan(ack, listOf(step("open_settings_panel", mapOf("panel" to panel), narration)))
        }

        // Brightness
        val brightness = Regex("brightness\\s*(?:to|set|kar|karo|ko|par|pe)?\\s*(\\d{1,3})").find(lower)
        if (brightness != null) {
            val percent = brightness.groupValues[1].toIntOrNull() ?: 50
            return LocalPlan(ack, listOf(step("set_brightness", mapOf("percent" to percent), "Setting brightness to $percent percent.")))
        }
        if (lower.contains("brightness up") || lower.contains("brightness badhao") || lower.contains("brighter")) {
            return LocalPlan(ack, listOf(step("set_brightness", mapOf("percent" to 90), "Brightening the screen.")))
        }
        if (lower.contains("brightness down") || lower.contains("brightness kam") || lower.contains("dim")) {
            return LocalPlan(ack, listOf(step("set_brightness", mapOf("percent" to 25), "Dimming the screen.")))
        }

        // Timer
        val timer = Regex("(\\d+)\\s*(?:minute|minutes|min|mins|mint|मिनट)\\s*(?:ka|ke|for)?\\s*(?:timer|टाइमर)?")
            .find(lower)
        if (timer != null && (lower.contains("timer") || lower.contains("मिनट") || lower.contains("minute"))) {
            val minutes = timer.groupValues[1].toIntOrNull()
            if (minutes != null) {
                return LocalPlan(ack, listOf(step("set_timer", mapOf("minutes" to minutes), "Setting a $minutes minute timer.")))
            }
        }
        if (lower == "timer" || lower.startsWith("timer ")) {
            val only = Regex("(\\d+)").find(lower)?.value?.toIntOrNull()
            if (only != null) {
                return LocalPlan(ack, listOf(step("set_timer", mapOf("minutes" to only), "Setting a $only minute timer.")))
            }
        }

        // Alarm
        val alarm = Regex("alarm\\s*(?:for|at|lagao|set karo|set)?\\s*(\\d{1,2})[:. ](\\d{2})\\s*(am|pm|baje)?")
            .find(lower)
        if (alarm != null) {
            var hour = alarm.groupValues[1].toIntOrNull() ?: 7
            val minute = alarm.groupValues[2].toIntOrNull() ?: 0
            val meridiem = alarm.groupValues[3]
            if (meridiem == "pm" && hour < 12) hour += 12
            if (meridiem == "am" && hour == 12) hour = 0
            if (hour !in 0..23) hour = 7
            return LocalPlan(
                ack,
                listOf(
                    step(
                        "set_alarm",
                        mapOf("hour" to hour, "minute" to minute, "label" to "AURA alarm"),
                        "Setting an alarm for ${String.format(Locale.US, "%02d:%02d", hour, minute)}."
                    )
                )
            )
        }

        // Notes (read before write so "notes dikhao" isn't parsed as a note)
        if (lower in listOf(
            "notes", "my notes", "show notes", "list notes", "notes dikhao",
            "notes batao", "meri notes", "notes sunao", "notes"
        ) || lower.contains("show my notes") || lower.contains("read my notes")) {
            return LocalPlan(ack, listOf(step("list_notes", emptyMap(), "Pulling up your notes.")))
        }

        val addNote = Regex(
            "^(?:save note|add note|note|remember|yaad rakho|yaad rakhna|note banao|note bana)" +
                "(?:\\s*[:\\-]\\s*|\\s+)(.+)$",
            RegexOption.IGNORE_CASE
        ).find(text)
        if (addNote != null) {
            val note = addNote.groupValues[1].trim()
            if (note.isNotBlank()) {
                return LocalPlan(ack, listOf(step("add_note", mapOf("text" to note), "Saving that note.")))
            }
        }

        // Call
        val callName = Regex("^(?:call|dial|phone|फ़ोन|phone karo)\\s+(.+)$", RegexOption.IGNORE_CASE)
            .find(text)
        if (callName != null) {
            val target = callName.groupValues[1]
                .replace(Regex("\\s+ko\\s+call\\s+karo$", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\s+ko\\s+call$", RegexOption.IGNORE_CASE), "")
                .replace(Regex("^ko\\s+call\\s+karo\\s+", RegexOption.IGNORE_CASE), "")
                .trim()

            val digits = Regex("[0-9+ ]{6,}").find(target)?.value?.replace(" ", "")
            if (digits != null) {
                return LocalPlan(ack, listOf(step("call_contact", mapOf("number" to digits), "Dialling $digits.")))
            }
            if (target.isNotBlank()) {
                return LocalPlan(ack, listOf(step("call_contact", mapOf("name" to target), "Calling $target.")))
            }
        }

        val callHinglish = Regex("^(.+?)\\s+ko\\s+call\\s+(?:karo|kar|lagao|milao)$", RegexOption.IGNORE_CASE)
            .find(text)
        if (callHinglish != null) {
            val target = callHinglish.groupValues[1].trim()
            return LocalPlan(ack, listOf(step("call_contact", mapOf("name" to target), "Calling $target.")))
        }

        // SMS
        val sms = Regex(
            "^(?:message|text|sms|send (?:a )?(?:sms|message|text) to)\\s+(.+?)(?:\\s+(?:saying|that|ki|:)\\s+(.+))?$",
            RegexOption.IGNORE_CASE
        ).find(text)
        if (sms != null) {
            val to = sms.groupValues[1].trim()
            val body = sms.groupValues[2].trim()
            if (to.isNotBlank()) {
                return LocalPlan(ack, listOf(step("send_sms", mapOf("to" to to, "message" to body), "Opening a message to $to.")))
            }
        }

        // Email
        val email = Regex(
            "^(?:email|mail|send (?:an )?email to)\\s+(\\S+@\\S+)(?:\\s+(?:about|subject|regarding)\\s+(.+))?$",
            RegexOption.IGNORE_CASE
        ).find(text)
        if (email != null) {
            val to = email.groupValues[1]
            val subject = email.groupValues[2].trim()
            return LocalPlan(ack, listOf(step("compose_email", mapOf("to" to to, "subject" to subject), "Drafting an email to $to.")))
        }

        // Navigation
        val navigate = Regex(
            "^(?:navigate to|directions to|take me to|maps to|route to|raasta batao|rasta batao)\\s+(.+)$",
            RegexOption.IGNORE_CASE
        ).find(text)
        if (navigate != null) {
            val destination = navigate.groupValues[1].trim()
            return LocalPlan(ack, listOf(step("navigate", mapOf("destination" to destination), "Finding directions to $destination.")))
        }

        val kahanHai = Regex("^(.+?)\\s+(?:kahan hai|kaha hai|kitna door hai)$", RegexOption.IGNORE_CASE)
            .find(text)
        if (kahanHai != null) {
            val destination = kahanHai.groupValues[1].trim()
            return LocalPlan(ack, listOf(step("navigate", mapOf("destination" to destination), "Locating $destination on the map.")))
        }

        // YouTube
        val youtube = Regex("^(?:youtube|yt)\\s+(?:pe |mein |par |on )?(.+)$", RegexOption.IGNORE_CASE)
            .find(text)
        if (youtube != null) {
            val query = youtube.groupValues[1]
                .replace(Regex("\\s+(?:pe |mein |par )?search karo$", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\s+(?:pe |mein |par )?play karo$", RegexOption.IGNORE_CASE), "")
                .trim()
            if (query.isNotBlank()) {
                return LocalPlan(ack, listOf(step("search_youtube", mapOf("query" to query), "Searching YouTube for $query.")))
            }
        }

        val playOnYoutube = Regex(
            "^(?:play|chalao|bajao)\\s+(.+?)\\s+(?:on|pe|mein|par)\\s+youtube$",
            RegexOption.IGNORE_CASE
        ).find(text)
        if (playOnYoutube != null) {
            val query = playOnYoutube.groupValues[1].trim()
            return LocalPlan(ack, listOf(step("search_youtube", mapOf("query" to query), "Finding $query on YouTube.")))
        }

        // Music playback with app target
        val player = Regex(
            "^(.+?)\\s+(?:mein|me|pe|par|on)\\s+(.+?)\\s+(?:play karo|chalao|lagao|bajao|play)$",
            RegexOption.IGNORE_CASE
        ).find(text)
        if (player != null) {
            val app = player.groupValues[1].trim()
            val song = player.groupValues[2].trim()
            return LocalPlan(
                ack,
                listOf(step("play_media", mapOf("query" to song, "app" to app), "Trying to play $song on $app."))
            )
        }

        // "play <song> on <app>" — route to that music app.
        val playOnApp = Regex(
            "^(?:play|chalao|bajao|gaana chalao|song chalao)\\s+(.+?)\\s+(?:on|pe|mein|par)\\s+(.+)$",
            RegexOption.IGNORE_CASE
        ).find(text)
        if (playOnApp != null) {
            val song = playOnApp.groupValues[1].trim()
            val app = playOnApp.groupValues[2].trim()
            if (song.isNotBlank() && app.isNotBlank() &&
                !app.contains("youtube", ignoreCase = true)
            ) {
                return LocalPlan(
                    ack,
                    listOf(step("play_media", mapOf("query" to song, "app" to app), "Trying to play $song on $app."))
                )
            }
        }

        val playSong = Regex(
            "^(?:play|gaana|song)\\s+(?:song\\s+|music\\s+)?(.+?)(?:\\s+(?:gaana|song))?$",
            RegexOption.IGNORE_CASE
        ).find(text)
        if (playSong != null) {
            val query = playSong.groupValues[1]
                .replace(Regex("\\s+(?:chalao|bajao|play karo|play)$", RegexOption.IGNORE_CASE), "")
                .trim()
            if (query.isNotBlank() &&
                query.lowercase(Locale.ROOT) !in listOf("music", "song", "gaana")
            ) {
                return LocalPlan(ack, listOf(step("play_media", mapOf("query" to query), "Playing $query.")))
            }
        }

        val songHinglish = Regex(
            "^(.+?)\\s+(?:gaana|song)\\s+(?:chalao|bajao|play karo|lagao)$",
            RegexOption.IGNORE_CASE
        ).find(text)
        if (songHinglish != null) {
            val query = songHinglish.groupValues[1].trim()
            return LocalPlan(ack, listOf(step("play_media", mapOf("query" to query), "Playing $query.")))
        }

        // Web search
        val search = Regex("^(?:search|google|look up|find|search karo|dhundo)\\s+(.+)$", RegexOption.IGNORE_CASE)
            .find(text)
        if (search != null) {
            val query = search.groupValues[1]
                .replace(Regex("\\s+(?:search karo|karo)$", RegexOption.IGNORE_CASE), "")
                .trim()
            if (query.isNotBlank()) {
                return LocalPlan(ack, listOf(step("search_web", mapOf("query" to query), "Searching for $query.")))
            }
        }

        val searchHinglish = Regex("^(.+?)\\s+(?:search karo|google karo|dhundo)$", RegexOption.IGNORE_CASE)
            .find(text)
        if (searchHinglish != null) {
            val query = searchHinglish.groupValues[1].trim()
            return LocalPlan(ack, listOf(step("search_web", mapOf("query" to query), "Searching for $query.")))
        }

        // Open URLs
        val url = Regex("^(?:open|go to|visit)\\s+((?:https?://)?[a-z0-9-]+\\.[a-z]{2,}(?:/\\S*)?)$", RegexOption.IGNORE_CASE)
            .find(text)
        if (url != null) {
            return LocalPlan(ack, listOf(step("open_url", mapOf("url" to url.groupValues[1]), "Opening that site.")))
        }

        // Open app
        val open = Regex("^(?:open|launch|start|run)\\s+(.+)$", RegexOption.IGNORE_CASE).find(text)
        if (open != null) {
            val app = open.groupValues[1]
                .replace(Regex("\\s+(?:app|application)$", RegexOption.IGNORE_CASE), "")
                .trim()
            return LocalPlan(ack, listOf(step("open_app", mapOf("app" to app), "Opening $app.")))
        }

        val kholo = Regex("^(.+?)\\s+(?:kholo|khol do|open karo|chalu karo|start karo|chala do)$", RegexOption.IGNORE_CASE)
            .find(text)
        if (kholo != null) {
            val app = kholo.groupValues[1].replace(Regex("^(?:please|mera|meri)\\s+", RegexOption.IGNORE_CASE), "").trim()
            return LocalPlan(ack, listOf(step("open_app", mapOf("app" to app), "Opening $app.")))
        }

        // List apps
        if (lower.contains("which apps") || lower.contains("list apps") ||
            lower.contains("installed apps") || lower.contains("kitne apps") ||
            lower.contains("apps list")
        ) {
            return LocalPlan(ack, listOf(step("list_apps", mapOf("filter" to ""), "Checking installed apps.")))
        }

        // Calculator
        val calc = Regex("^(?:calculate|calc|compute|what is|what's|how much is|kitna hai|kitna)\\s+(.+)$", RegexOption.IGNORE_CASE)
            .find(text)
        if (calc != null) {
            val expression = calc.groupValues[1].trim()
            val value = Calc.evaluate(expression)
            if (value != null) {
                return LocalPlan(ack, listOf(step("calculate", mapOf("expression" to expression), "Calculating that.")))
            }
        }

        if (Regex("[0-9]").containsMatchIn(lower) && Calc.evaluate(lower) != null &&
            (lower.contains("+") || lower.contains("-") || lower.contains("*") ||
                lower.contains("/") || lower.contains("%") || lower.contains("plus") ||
                lower.contains("minus") || lower.contains("times") || lower.contains("into") ||
                lower.contains("divided"))
        ) {
            return LocalPlan(ack, listOf(step("calculate", mapOf("expression" to lower), "Calculating that.")))
        }

        return null
    }
}
