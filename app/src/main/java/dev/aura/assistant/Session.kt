package dev.aura.assistant

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Phase { Idle, Thinking, Acting, Speaking }

data class LlmConfig(
    val enabled: Boolean = false,
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = "",
    val locale: String = "en-IN",
    val verbose: Boolean = false,
    val history: List<ChatMessage> = emptyList()
)

/**
 * Splits streaming text into speakable sentences, so the assistant can start
 * talking before the full answer has arrived.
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
            "media_control" -> when (text(args, "action").lowercase()) {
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
                "Setting an alarm for ${String.format(java.util.Locale.US, "%02d:%02d", hour, minute)}."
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

/**
 * One conversational turn: stream tokens to the UI, speak sentences as they
 * form, call tools with live narration, and report when the turn is complete.
 */
class Session(
    private val agent: Agent,
    val speaker: Speaker,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onAnswer(text: String)
        fun onReasoning(delta: String)
        fun onStep(text: String)
        fun onPhase(phase: Phase)
        fun onDone(results: List<ToolResult>)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val main = Handler(Looper.getMainLooper())

    private var job: Job? = null
    private var completed = false
    private var awaitingIdle = false
    private var contentSeen = false
    private val toolResults = mutableListOf<ToolResult>()

    init {
        speaker.onIdle = {
            main.post {
                if (awaitingIdle && !completed) {
                    awaitingIdle = false
                    completeTurn()
                }
            }
        }
    }

    fun run(rawInput: String, config: LlmConfig) {
        val text = rawInput.trim()
        if (text.isEmpty()) return

        job?.cancel()
        speaker.stop()

        completed = false
        awaitingIdle = false
        contentSeen = false
        toolResults.clear()

        job = scope.launch {
            try {
                callbacks.onPhase(Phase.Thinking)

                val shortcut = agent.shortcutFor(text)
                val plan = when {
                    shortcut != null -> LocalBrain.plan(shortcut, agent)
                    config.enabled -> null
                    else -> LocalBrain.plan(text, agent)
                }

                when {
                    shortcut != null -> {
                        if (plan != null) {
                            runLocalPlan(plan)
                        } else {
                            fallbackReply("I couldn't run that shortcut: $shortcut")
                        }
                    }
                    config.enabled -> llmTurn(text, config)
                    plan != null -> runLocalPlan(plan)
                    else -> fallbackReply(LocalBrain.unknown())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fallbackReply("Something went wrong: ${e.message ?: "unknown error"}")
            }
            finishTurn()
        }
    }

    /** Barge-in: stop speaking, drop the current turn. */
    fun cancel() {
        completed = true
        job?.cancel()
        job = null
        awaitingIdle = false
        speaker.stop()
        callbacks.onPhase(Phase.Idle)
    }

    fun close() {
        cancel()
        scope.cancel()
    }

    // ---------- turn completion ----------

    private fun finishTurn() {
        if (completed) return
        if (speaker.enabled && speaker.isBusy) {
            awaitingIdle = true
            main.postDelayed({
                if (!completed) {
                    awaitingIdle = false
                    completeTurn()
                }
            }, 20000)
        } else {
            completeTurn()
        }
    }

    private fun completeTurn() {
        if (completed) return
        completed = true
        callbacks.onPhase(Phase.Idle)
        callbacks.onDone(toolResults.toList())
    }

    // ---------- callbacks ----------

    private fun setPhase(phase: Phase) {
        main.post { callbacks.onPhase(phase) }
    }

    private fun postAnswer(text: String) {
        main.post { callbacks.onAnswer(text) }
    }

    private fun postStep(text: String) {
        main.post { callbacks.onStep(text) }
    }

    private fun postReasoning(delta: String) {
        main.post { callbacks.onReasoning(delta) }
    }

    // ---------- speech ----------

    private fun speakSentence(sentence: String) {
        speaker.speak(sentence, flush = false)
    }

    private fun speakText(text: String) {
        val stream = SentenceStream { sentence -> speakSentence(sentence) }
        stream.feed(text)
        stream.finish()
    }

    private fun fallbackReply(text: String) {
        setPhase(Phase.Speaking)
        postAnswer(text)
        speakText(text)
    }

    // ---------- local brain ----------

    private suspend fun runLocalPlan(plan: LocalPlan) {
        if (plan.steps.isEmpty()) {
            val reply = plan.reply ?: LocalBrain.unknown()
            fallbackReply(reply)
            return
        }

        val steps = plan.steps
        val display = mutableListOf<String>()
        val firstLine = "${plan.acknowledgement} ${steps.first().narration}"
        setPhase(Phase.Speaking)
        postAnswer(firstLine)
        speakSentence(firstLine)

        for ((index, step) in steps.withIndex()) {
            setPhase(Phase.Acting)
            if (index > 0) {
                postStep(step.narration)
                speakSentence(step.narration)
            } else {
                postStep(step.narration)
            }

            val args = parseArguments(step.call.arguments)
            val result = withContext(Dispatchers.IO) {
                agent.runTool(step.call.name, args)
            }
            toolResults.add(result)
            display.add(result.display)
            postAnswer(display.joinToString("\n\n"))
            postStep(result.display)
        }
        setPhase(Phase.Speaking)
    }

    // ---------- streaming cloud brain ----------

    private suspend fun llmTurn(text: String, config: LlmConfig) {
        val messages = mutableListOf(
            ChatMessage("system", LlmClient.systemPrompt(config.locale, config.history)),
            ChatMessage("user", LlmClient.userPrompt(text, config.verbose))
        )
        val effort = if (config.verbose) "medium" else "low"

        var rounds = 0
        var finalText = ""
        var failure: Exception? = null

        while (rounds < MAX_ROUNDS) {
            rounds++
            if (rounds == 1) {
                val ack = if (config.verbose) {
                    "Let me think about that."
                } else {
                    LocalBrain.acknowledgement()
                }
                speaker.speak(ack, flush = true)
            }

            val stream = SentenceStream { sentence -> speakSentence(sentence) }
            val full = StringBuilder()

            val assistant = try {
                withContext(Dispatchers.IO) {
                    LlmClient.chat(
                        config = config,
                        messages = messages,
                        tools = agent.llmTools(),
                        reasoningEffort = effort,
                        onDelta = { delta ->
                            full.append(delta)
                            contentSeen = true
                            postAnswer(full.toString())
                            setPhase(Phase.Speaking)
                            stream.feed(delta)
                        },
                        onReasoning = { delta ->
                            if (config.verbose) postReasoning(delta)
                        }
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e
                break
            }

            stream.finish()

            val content = full.toString().trim()
            if (content.isNotEmpty()) finalText = content

            val calls = assistant.toolCalls
            if (calls.isEmpty()) {
                if (content.isEmpty() && finalText.isEmpty()) {
                    val plan = LocalBrain.plan(text, agent)
                    if (plan != null) {
                        runLocalPlan(plan)
                        return
                    }
                    val fallback = "I'm here, but I didn't get a reply. Say that again?"
                    fallbackReply(fallback)
                    return
                }
                break
            }

            messages.add(assistant)

            for (call in calls) {
                val args = parseArguments(call.arguments)
                val narration = Narrator.describe(call.name, args)

                setPhase(Phase.Acting)
                postStep(narration)
                if (!contentSeen) speakSentence(narration)

                val result = withContext(Dispatchers.IO) {
                    agent.runTool(call.name, args)
                }
                toolResults.add(result)
                postStep(result.display)

                messages.add(
                    ChatMessage(
                        role = "tool",
                        content = result.spoken,
                        toolCallId = call.id
                    )
                )

                val display = buildString {
                    if (finalText.isNotBlank()) {
                        append(finalText)
                        append("\n\n")
                    }
                    append(result.display)
                }
                postAnswer(display)
            }

            setPhase(Phase.Thinking)
        }

        if (failure != null) {
            val plan = LocalBrain.plan(text, agent)
            if (plan != null) {
                runLocalPlan(plan)
                return
            }
            val reason = shortError(failure!!)
            fallbackReply(
                "I couldn't reach my cloud brain right now ($reason). " +
                    "Local commands still work."
            )
            return
        }

        if (finalText.isBlank() && toolResults.isNotEmpty()) {
            finalText = toolResults.last().spoken
        }

        if (finalText.isNotBlank()) postAnswer(finalText)
    }

    private fun shortError(e: Exception): String {
        val message = e.message ?: "network error"
        return when {
            message.contains("HTTP 401") -> "API key rejected"
            message.contains("HTTP 429") -> "rate limited"
            message.contains("HTTP") -> message.substringBefore(":").take(40)
            message.contains("timeout", ignoreCase = true) -> "timed out"
            message.contains("Unable to resolve host", ignoreCase = true) -> "no connection"
            message.contains("Failed to connect", ignoreCase = true) -> "no connection"
            else -> message.take(60)
        }
    }

    companion object {
        private const val MAX_ROUNDS = 4

        fun parseArguments(raw: String): Map<String, Any?> {
            if (raw.isBlank()) return emptyMap()
            val parsed = runCatching { Json.parse(raw) }.getOrNull()
            if (parsed is Map<*, *>) {
                val out = LinkedHashMap<String, Any?>()
                for ((key, value) in parsed) {
                    val name = key as? String ?: continue
                    out[name] = value
                }
                return out
            }
            return emptyMap()
        }
    }
}
