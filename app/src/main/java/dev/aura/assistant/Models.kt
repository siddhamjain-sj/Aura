package dev.aura.assistant

import java.util.Locale

data class ChatMessage(
    val role: String,
    val content: String = "",
    val toolCalls: List<ToolCall> = emptyList(),
    val toolCallId: String = ""
)

data class ToolCall(
    val id: String,
    val name: String,
    val arguments: String
)

data class LlmConfig(
    val enabled: Boolean = false,
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = "",
    val locale: String = "en-IN",
    val verbose: Boolean = false,
    val history: List<ChatMessage> = emptyList()
)

internal fun normalizeSpeech(value: String): String {
    return value.lowercase(Locale.ROOT)
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .trim()
}

internal fun similarSpeech(first: String, second: String): Boolean {
    val a = normalizeSpeech(first)
    val b = normalizeSpeech(second)
    if (a.isBlank() || b.isBlank()) return false
    return a == b || a.contains(b) || b.contains(a)
}

fun parseToolArguments(raw: String): Map<String, Any?> {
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
