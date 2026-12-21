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
    private var generation = 0
    private var completed = true
    private var awaitingIdle = false
    private val toolResults = mutableListOf<ToolResult>()

    @Volatile
    private var contentSeen = false

    init {
        speaker.onIdle = {
            main.post {
                if (awaitingIdle && !completed) {
                    awaitingIdle = false
                    completeTurn(generation)
                }
            }
        }
    }

    fun run(rawInput: String, config: LlmConfig) {
        val text = rawInput.trim()
        if (text.isEmpty()) return

        job?.cancel()
        speaker.stop()

        val gen = ++generation
        completed = false
        awaitingIdle = false
        contentSeen = false
        toolResults.clear()

        job = scope.launch {
            try {
                emitPhase(gen, Phase.Thinking)

                val shortcut = agent.shortcutFor(text)
                val plan = when {
                    shortcut != null -> LocalBrain.plan(shortcut, agent)
                    config.enabled -> null
                    else -> LocalBrain.plan(text, agent)
                }

                if (gen != generation) return@launch

                when {
                    shortcut != null -> {
                        if (plan != null) {
                            runLocalPlan(gen, plan)
                        } else {
                            fallbackReply(gen, "I couldn't run that shortcut: $shortcut")
                        }
                    }
                    config.enabled -> llmTurn(gen, text, config)
                    plan != null -> runLocalPlan(gen, plan)
                    else -> fallbackReply(gen, LocalBrain.unknown())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fallbackReply(gen, "Something went wrong: ${e.message ?: "unknown error"}")
            }
            finishTurn(gen)
        }
    }

    /** Barge-in: stop speaking, drop the current turn. */
    fun cancel() {
        completed = true
        generation++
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

    private fun finishTurn(gen: Int) {
        if (completed || gen != generation) return
        if (speaker.enabled && speaker.isBusy) {
            awaitingIdle = true
            main.postDelayed({
                if (gen == generation && !completed && awaitingIdle) {
                    awaitingIdle = false
                    completeTurn(gen)
                }
            }, 20000)
        } else {
            completeTurn(gen)
        }
    }

    private fun completeTurn(gen: Int) {
        if (completed || gen != generation) return
        completed = true
        awaitingIdle = false
        callbacks.onPhase(Phase.Idle)
        callbacks.onDone(toolResults.toList())
    }

    // ---------- scoped emitters ----------

    private fun emitPhase(gen: Int, phase: Phase) {
        if (gen != generation) return
        main.post { if (gen == generation) callbacks.onPhase(phase) }
    }

    private fun emitAnswer(gen: Int, text: String) {
        if (gen != generation) return
        main.post { if (gen == generation) callbacks.onAnswer(text) }
    }

    private fun emitStep(gen: Int, text: String) {
        if (gen != generation) return
        main.post { if (gen == generation) callbacks.onStep(text) }
    }

    private fun emitReasoning(gen: Int, delta: String) {
        if (gen != generation) return
        main.post { if (gen == generation) callbacks.onReasoning(delta) }
    }

    // ---------- speech ----------

    private fun speakText(gen: Int, text: String) {
        val stream = SentenceStream { sentence ->
            if (gen == generation) speaker.speak(sentence)
        }
        stream.feed(text)
        stream.finish()
    }

    private fun fallbackReply(gen: Int, text: String) {
        if (gen != generation) return
        emitPhase(gen, Phase.Speaking)
        emitAnswer(gen, text)
        speakText(gen, text)
    }

    // ---------- local brain ----------

    private suspend fun runLocalPlan(gen: Int, plan: LocalPlan) {
        if (plan.steps.isEmpty()) {
            val reply = plan.reply ?: LocalBrain.unknown()
            fallbackReply(gen, reply)
            return
        }

        val steps = plan.steps
        val display = mutableListOf<String>()
        val firstLine = "${plan.acknowledgement} ${steps.first().narration}"
        emitPhase(gen, Phase.Speaking)
        emitAnswer(gen, firstLine)
        speaker.speak(firstLine)

        for ((index, step) in steps.withIndex()) {
            if (gen != generation) return
            emitPhase(gen, Phase.Acting)

            val narration = step.narration
            if (index > 0) {
                emitStep(gen, narration)
                speaker.speak(narration)
            } else {
                emitStep(gen, narration)
            }

            val args = parseToolArguments(step.call.arguments)
            val result = withContext(Dispatchers.IO) {
                agent.runTool(step.call.name, args)
            }
            if (gen != generation) return

            toolResults.add(result)
            display.add(result.display)
            if (!similarSpeech(result.display, narration)) {
                emitStep(gen, result.display)
            }
            emitAnswer(gen, (listOf(firstLine) + display).joinToString("\n\n"))

            if (result.spoken.isNotBlank() &&
                !similarSpeech(result.spoken, narration) &&
                !similarSpeech(result.spoken, result.display)
            ) {
                speaker.speak(result.spoken)
            }
        }

        emitPhase(gen, Phase.Speaking)
    }

    // ---------- streaming cloud brain ----------

    private suspend fun llmTurn(gen: Int, text: String, config: LlmConfig) {
        val messages = mutableListOf(
            ChatMessage("system", LlmClient.systemPrompt(config.locale, config.history)),
            ChatMessage("user", LlmClient.userPrompt(text, config.verbose))
        )
        val effort = if (config.verbose) "medium" else "low"

        var rounds = 0
        var finalText = ""
        var failure: Exception? = null

        while (rounds < MAX_ROUNDS) {
            if (gen != generation) return
            rounds++

            if (rounds == 1) {
                val ack = if (config.verbose) {
                    "Let me think about that."
                } else {
                    LocalBrain.acknowledgement()
                }
                speaker.speak(ack, flush = true)
            }

            emitPhase(gen, Phase.Thinking)

            val stream = SentenceStream { sentence ->
                if (gen == generation) speaker.speak(sentence)
            }
            val full = StringBuilder()
            var roundContent = false

            val assistant = try {
                withContext(Dispatchers.IO) {
                    LlmClient.chat(
                        config = config,
                        messages = messages,
                        tools = agent.llmTools(),
                        reasoningEffort = effort,
                        onDelta = { delta ->
                            if (gen == generation) {
                                full.append(delta)
                                roundContent = true
                                contentSeen = true
                                emitAnswer(gen, full.toString())
                                emitPhase(gen, Phase.Speaking)
                                stream.feed(delta)
                            }
                        },
                        onReasoning = { delta ->
                            if (config.verbose) emitReasoning(gen, delta)
                        }
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e
                break
            }

            if (gen != generation) return
            stream.finish()

            if (roundContent) contentSeen = true

            val content = full.toString().trim()
            if (content.isNotEmpty()) finalText = content

            val calls = assistant.toolCalls
            if (calls.isEmpty()) {
                if (content.isEmpty() && finalText.isEmpty()) {
                    val plan = LocalBrain.plan(text, agent)
                    if (plan != null) {
                        runLocalPlan(gen, plan)
                        return
                    }
                    fallbackReply(gen, "I'm here, but I didn't get a reply. Say that again?")
                    return
                }
                break
            }

            messages.add(assistant)

            for (call in calls) {
                if (gen != generation) return
                val args = parseToolArguments(call.arguments)
                val narration = Narrator.describe(call.name, args)

                emitPhase(gen, Phase.Acting)
                emitStep(gen, narration)
                if (!roundContent) {
                    speaker.speak(narration)
                    roundContent = true
                }

                val result = withContext(Dispatchers.IO) {
                    agent.runTool(call.name, args)
                }
                if (gen != generation) return

                toolResults.add(result)
                if (!similarSpeech(result.display, narration)) {
                    emitStep(gen, result.display)
                }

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
                emitAnswer(gen, display)
            }
        }

        if (gen != generation) return

        if (failure != null) {
            val plan = LocalBrain.plan(text, agent)
            if (plan != null) {
                runLocalPlan(gen, plan)
                return
            }
            val reason = shortError(failure)
            fallbackReply(
                gen,
                "I couldn't reach my cloud brain right now ($reason). " +
                    "Local commands still work."
            )
            return
        }

        if (finalText.isBlank() && toolResults.isNotEmpty()) {
            finalText = toolResults.last().spoken
        }

        if (finalText.isNotBlank()) emitAnswer(gen, finalText)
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
    }
}
