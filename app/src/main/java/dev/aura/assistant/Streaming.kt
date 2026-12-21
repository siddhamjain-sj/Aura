package dev.aura.assistant

import java.util.Locale

/**
 * Splits streaming text into speakable sentences, so the assistant can start
 * talking before the whole answer has arrived.
 */
internal class SentenceStream(
    private val onSentence: (String) -> Unit
) {
    private val buffer = StringBuilder()

    fun feed(delta: String) {
        buffer.append(delta)
        while (true) {
            val boundary = findBoundary()
            if (boundary <= 0) break
            val sentence = buffer.substring(0, boundary).trim()
            buffer.delete(0, boundary)
            if (sentence.isNotEmpty()) onSentence(sentence)
        }
        if (buffer.length > 220) {
            val chunk = buffer.toString().trim()
            buffer.clear()
            if (chunk.isNotEmpty()) onSentence(chunk)
        }
    }

    fun finish() {
        val rest = buffer.toString().trim()
        buffer.clear()
        if (rest.isNotEmpty()) onSentence(rest)
    }

    private fun findBoundary(): Int {
        for (index in buffer.indices) {
            val ch = buffer[index]
            val isStop = ch == '.' || ch == '!' || ch == '?' || ch == '।' ||
                ch == '\n' || ch == ';' || ch == ':' || ch == '—'
            if (!isStop) continue
            val next = buffer.getOrNull(index + 1)
            if (next == null || next.isWhitespace()) {
                if (ch == ':' && next == null) continue
                return index + 1
            }
        }
        return -1
    }
}

/** Turns tool invocations into short, natural narration lines. */
internal object Narrator {

    fun describe(name: String, args: Map<String, Any?>): String {
        val app = text(args, "app")
        val query = text(args, "query")
        return when (name) {
            "device_status" -> "Checking your phone."
            "open_app" -> if (app.isBlank()) "Opening the app." else "Opening $app."
            "list_apps" -> "Checking installed apps."
            "set_torch" -> if (flag(args, "on")) {
                "Switching the flashlight on."
            } else {
                "Switching the flashlight off."
            }
            "set_volume" -> when {
                number(args, "percent") != null ->
                    "Setting the volume to ${number(args, "percent")}."
                number(args, "delta") != null -> {
                    val delta = number(args, "delta") ?: 0
                    if (delta >= 0) "Turning the volume up." else "Turning the volume down."
                }
                else -> "Adjusting the volume."
            }
            "media_control" -> when (text(args, "action").lowercase(Locale.ROOT)) {
                "play" -> "Resuming playback."
                "pause" -> "Pausing playback."
                "next" -> "Skipping ahead."
                "previous" -> "Going back a track."
                "stop" -> "Stopping playback."
                else -> "Toggling playback."
            }
            "play_media" -> if (query.isBlank()) "Opening your music app." else "Playing $query."
            "search_web" -> "Searching for $query."
            "search_youtube" -> "Searching YouTube for $query."
            "open_url" -> "Opening ${text(args, "url")}."
            "navigate" -> "Finding directions to ${text(args, "destination")}."
            "set_timer" -> "Setting a ${number(args, "minutes")} minute timer."
            "set_alarm" -> {
                val hour = number(args, "hour") ?: 7
                val minute = number(args, "minute") ?: 0
                "Setting an alarm for ${String.format(Locale.US, "%02d:%02d", hour, minute)}."
            }
            "add_note" -> "Noting that down."
            "list_notes" -> "Pulling up your notes."
            "call_contact" -> {
                val name = text(args, "name")
                val number = text(args, "number")
                when {
                    number.isNotBlank() -> "Dialling $number."
                    name.isNotBlank() -> "Calling $name."
                    else -> "Opening the dialer."
                }
            }
            "send_sms" -> "Opening a message to ${text(args, "to")}."
            "compose_email" -> "Drafting an email to ${text(args, "to")}."
            "open_camera" -> "Opening the camera."
            "open_settings_panel" -> {
                val panel = text(args, "panel")
                if (panel.isBlank() || panel == "main") "Opening settings." else "Opening $panel settings."
            }
            "set_brightness" -> "Setting brightness to ${number(args, "percent")} percent."
            "calculate" -> "Calculating that."
            "scan_videos" -> "Starting the duplicate video scan."
            else -> "Working on that."
        }
    }

    private fun text(args: Map<String, Any?>, key: String): String {
        return when (val value = args[key]) {
            is String -> value.trim()
            is Number -> value.toString()
            is Boolean -> value.toString()
            else -> ""
        }
    }

    private fun number(args: Map<String, Any?>, key: String): Int? {
        return when (val value = args[key]) {
            is Number -> value.toInt()
            is String -> value.trim().toDoubleOrNull()?.toInt()
            else -> null
        }
    }

    private fun flag(args: Map<String, Any?>, key: String): Boolean {
        return when (val value = args[key]) {
            is Boolean -> value
            is Number -> value != 0
            is String -> value.equals("true", true) || value.equals("on", true)
            else -> false
        }
    }
}
