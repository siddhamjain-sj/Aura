package dev.aura.assistant

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class GeminiException(message: String, val code: Int = 0) : Exception(message)

/**
 * Fast Gemini client tuned for speed and reliability:
 *
 *  - Streaming (`streamGenerateContent?alt=sse`) — first words appear
 *    in well under a second instead of waiting for the full answer.
 *  - `thinkingBudget = 0` on Gemini 2.5 models — no hidden reasoning
 *    delay, which is the #1 cause of "AI is very slow" on 2.5 models.
 *  - Small `maxOutputTokens` + a tight system prompt — less to generate.
 *  - One shared OkHttp client with connection pooling + HTTP/2 —
 *    TLS handshake is reused across questions.
 *  - Short timeouts and ONE automatic fallback to a second model on
 *    429/500/503/network errors — fails fast instead of hanging.
 *
 * The API key comes from the on-device settings (System tab) first,
 * then from the optional build-time GEMINI_API_KEY. The base URL is
 * configurable so a compatible proxy endpoint (e.g. a Helium-style
 * gateway) can be pasted in the System tab without recompiling.
 */
class GeminiClient(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(
        "settings",
        Context.MODE_PRIVATE
    )

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
            .dispatcher(Dispatcher().apply { maxRequestsPerHost = 4 })
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .build()
    }

    fun apiKey(): String {
        val saved = prefs.getString("gemini_key", "")?.trim().orEmpty()
        return saved.ifEmpty { BuildConfig.GEMINI_API_KEY.trim() }
    }

    fun hasKey(): Boolean = apiKey().isNotBlank()

    fun model(): String {
        val saved = prefs.getString("gemini_model", "")?.trim().orEmpty()
        return saved.ifEmpty { DEFAULT_MODEL }
    }

    fun baseUrl(): String {
        val saved = prefs.getString("gemini_base", "")?.trim().orEmpty()
        var raw = saved.ifEmpty { DEFAULT_BASE }.replace(" ", "")
        if (!raw.startsWith("http://") && !raw.startsWith("https://")) {
            raw = "https://$raw"
        }
        val modelsIdx = raw.indexOf("/models/")
        if (modelsIdx > 0) raw = raw.substring(0, modelsIdx)
        return raw.trimEnd('/')
            .removeSuffix("/v1beta")
            .trimEnd('/')
    }

    /**
     * Streams an answer for [input] given prior [history]
     * (role, text) pairs. [onPartial] receives the growing answer
     * text as tokens arrive. Returns the complete answer.
     *
     * Throws [GeminiException] with a friendly Hinglish message when
     * every model attempt fails.
     */
    suspend fun chat(
        history: List<Pair<String, String>>,
        input: String,
        onPartial: (String) -> Unit = {}
    ): String {
        if (!hasKey()) {
            throw GeminiException("Gemini API key missing hai.")
        }

        var lastMessage = "AI jawab nahi de paya."
        var lastCode = 0
        val tried = mutableListOf<String>()

        suspend fun attempt(modelName: String): String? {
            if (modelName.isBlank() || modelName in tried) return null
            tried.add(modelName)
            return try {
                val text = withContext(Dispatchers.IO) {
                    streamOnce(modelName, history, input, onPartial)
                }
                if (text.isNotBlank()) {
                    text
                } else {
                    lastMessage = "AI se khali jawab aaya."
                    null
                }
            } catch (e: GeminiException) {
                lastMessage = e.message ?: lastMessage
                lastCode = e.code
                null
            } catch (e: IOException) {
                lastMessage = "Network slow hai ya internet nahi hai."
                lastCode = 0
                null
            }
        }

        val initial = listOf(
            model(),
            prefs.getString("gemini_detected_model", "")?.trim().orEmpty(),
            FALLBACK_MODEL
        ).filter { it.isNotBlank() }.distinct()

        for (name in initial) {
            attempt(name)?.let { return it }
            if (lastCode !in setOf(0, 404, 429, 500, 503)) {
                throw GeminiException(lastMessage, lastCode)
            }
        }

        // 404 wala khaas case: chuna hua model retire ho gaya ho sakta
        // hai (purane Gemini models band ho jate hain). Key ke
        // available models list karke sabse tez wala auto-chuno.
        if (lastCode == 404) {
            val detected = withContext(Dispatchers.IO) {
                runCatching { detectBestModel() }.getOrNull()
            }
            if (detected != null) {
                attempt(detected)?.let { return it }
            }
            for (guess in GUESSES) {
                attempt(guess)?.let { return it }
                if (lastCode != 404) break
            }
        }

        throw GeminiException(lastMessage, lastCode)
    }

    /**
     * "Save & Test" ke liye smart test: pehle chune hue model ko try
     * karo, 404 aaye to key ke available models se sabse tez
     * auto-detect karke use karo aur save kar do. Returns
     * (workingModel, replyText).
     */
    suspend fun testSmart(): Pair<String, String> {
        if (!hasKey()) {
            throw GeminiException(
                "Pehle API key daalo (System tab me). Key ke bina AI nahi chalega \u2014 local commands chalte rahenge."
            )
        }

        var lastMessage = "Gemini se jawab nahi mila."
        var lastCode = 0

        val detected = withContext(Dispatchers.IO) {
            runCatching { detectBestModel() }.getOrNull()
        }

        val candidates = (listOfNotNull(model(), detected, FALLBACK_MODEL) +
            GUESSES).distinct().take(7)

        for (name in candidates) {
            try {
                val reply = withContext(Dispatchers.IO) {
                    generateOnce(name, emptyList(), "Reply with exactly: OK", 8)
                }
                if (reply.isBlank()) continue
                prefs.edit().putString("gemini_model", name).apply()
                return name to reply.trim()
            } catch (e: GeminiException) {
                lastMessage = e.message ?: lastMessage
                lastCode = e.code
                if (e.code !in setOf(0, 404, 429, 500, 503)) break
            } catch (e: IOException) {
                lastMessage = "Network slow hai ya internet nahi hai."
                lastCode = 0
            }
        }
        throw GeminiException(lastMessage, lastCode)
    }

    /** Legacy tiny test kept for compatibility. */
    suspend fun ping(): String = testSmart().second

    /**
     * Lists models available to this API key via GET /v1beta/models
     * and picks the fastest text model (flash-lite > flash, newest
     * version first). Saves it as gemini_detected_model.
     * Blocking IO call.
     */
    private fun detectBestModel(): String? {
        val models = listModels() ?: return null
        var bestName: String? = null
        var bestScore = Int.MIN_VALUE
        for ((name, methods) in models) {
            val score = rankModel(name, methods) ?: continue
            if (score > bestScore) {
                bestScore = score
                bestName = name
            }
        }
        if (bestName != null) {
            prefs.edit()
                .putString("gemini_detected_model", bestName)
                .apply()
        }
        return bestName
    }

    private fun listModels(): List<Pair<String, List<String>>>? {
        val url = "${baseUrl()}/v1beta/models"
        val request = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey())
            .get()
            .build()
        http.newCall(request).execute().use { response ->
            val body = runCatching { response.body?.string() }
                .getOrNull().orEmpty()
            if (!response.isSuccessful) {
                throw GeminiException(
                    friendlyError(response.code, body),
                    response.code
                )
            }
            val arr = JSONObject(body).optJSONArray("models")
                ?: return emptyList()
            val out = mutableListOf<Pair<String, List<String>>>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val simple = obj.optString("name", "")
                    .removePrefix("models/")
                if (simple.isBlank()) continue
                val methods = mutableListOf<String>()
                val mArr = obj.optJSONArray("supportedGenerationMethods")
                if (mArr != null) {
                    for (j in 0 until mArr.length()) {
                        methods.add(mArr.optString(j, ""))
                    }
                }
                out.add(simple to methods)
            }
            return out
        }
    }

    private fun rankModel(simple: String, methods: List<String>): Int? {
        val n = simple.lowercase()
        if (methods.isNotEmpty() && methods.none {
                it.equals("generateContent", true) ||
                    it.equals("streamGenerateContent", true)
            }
        ) {
            return null
        }
        val blocked = listOf(
            "embedding", "imagen", "veo", "tts", "audio",
            "robotics", "aqua", "image"
        )
        if (blocked.any { n.contains(it) }) return null

        var score = when {
            n.contains("flash-lite") -> 300
            n.contains("flash") -> 200
            n.contains("pro") -> 50
            else -> 100
        }
        val m = Regex("""gemini-(\d+)(?:\.(\d+))?""").find(n)
        if (m != null) {
            score += (m.groupValues[1].toIntOrNull() ?: 0) * 20
            score += m.groupValues.getOrNull(2)?.toIntOrNull() ?: 0
        }
        if (n.contains("nano")) score -= 50
        if (n.contains("preview") || n.contains("exp")) score -= 30
        return score
    }

    private fun systemPrompt(): String {
        val info = runCatching { deviceInfo(appContext) }.getOrNull()
        val sb = StringBuilder()
        sb.append(
            "You are AURA, a fast assistant inside an Android app on the user's own Samsung phone. " +
                "Reply in the same language style as the user (mix of Hindi/Hinglish and English is fine). " +
                "Be SHORT and practical: max 6-8 short lines, no long essays, no markdown tables. " +
                "Give exact Samsung/Android steps (Settings paths). " +
                "You CANNOT change system settings automatically — you only advise. " +
                "If opening one specific settings page would help most, end your reply with exactly one token like [OPEN:storage] or [OPEN:battery] or [OPEN:devicecare] or [OPEN:apps] or [OPEN:display] or [OPEN:myfiles] or [OPEN:wifi]. Use a token only when truly relevant.\n"
        )
        if (info != null) {
            sb.append("\nLive phone readings right now: ")
                .append("model ").append(android.os.Build.MODEL)
                .append(", Android ").append(android.os.Build.VERSION.RELEASE)
                .append(", battery ")
                .append(if (info.battery >= 0) "${info.battery}%" else "unknown")
                .append(", battery temperature ").append(info.temperature)
                .append(", thermal ").append(info.thermal)
                .append(", storage free ").append(humanBytes(info.free))
                .append(" of ").append(humanBytes(info.total))
            if (info.charging) sb.append(", currently charging")
            sb.append(". Use these numbers in your advice instead of generic text.")
        }
        return sb.toString()
    }

    private fun buildBody(
        modelName: String,
        history: List<Pair<String, String>>,
        input: String,
        maxOutputTokens: Int
    ): JSONObject {
        val contents = org.json.JSONArray()
        for ((role, text) in history) {
            val part = JSONObject().put("text", text)
            val content = JSONObject()
                .put("role", if (role == "model") "model" else "user")
                .put("parts", org.json.JSONArray().put(part))
            contents.put(content)
        }
        val userContent = JSONObject()
            .put("role", "user")
            .put(
                "parts",
                org.json.JSONArray().put(JSONObject().put("text", input))
            )
        contents.put(userContent)

        val generationConfig = JSONObject()
            .put("temperature", 0.3)
            .put("topP", 0.9)
            .put("maxOutputTokens", maxOutputTokens)
        // Gemini 2.5 models think by default — that thinking is the
        // biggest source of multi-second delays. Turn it fully off.
        if (modelName.startsWith("gemini-2.5")) {
            generationConfig.put(
                "thinkingConfig",
                JSONObject().put("thinkingBudget", 0)
            )
        }

        return JSONObject()
            .put("contents", contents)
            .put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    org.json.JSONArray().put(
                        JSONObject().put("text", systemPrompt())
                    )
                )
            )
            .put("generationConfig", generationConfig)
    }

    private fun extractText(json: String): String {
        return try {
            val root = JSONObject(json)
            val candidates = root.optJSONArray("candidates")
                ?: return ""
            if (candidates.length() == 0) return ""
            val first = candidates.optJSONObject(0) ?: return ""
            val content = first.optJSONObject("content") ?: return ""
            val parts = content.optJSONArray("parts") ?: return ""
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                sb.append(part.optString("text", ""))
            }
            sb.toString()
        } catch (e: Exception) {
            ""
        }
    }

    private fun friendlyError(code: Int, body: String): String {
        val detail = body.replace(Regex("\\s+"), " ").trim().take(140)
        return when (code) {
            400 -> "Gemini ne request reject ki (400). Model ya key check karo. $detail"
            401, 403 ->
                "API key sahi nahi lag rahi (HTTP $code). System tab me key dobara check karo."
            404 -> "Ye model is key par available nahi (404) \u2014 puraana model retire ho gaya hoga. Save & Test dabao, AURA available models me se sabse tez auto-chun lega."
            429 -> "Gemini free quota/limit abhi full hai (429). Thodi der ruko ya chhota model use karo — local tips turant milte rahenge."
            500, 503 -> "Gemini server abhi thoda busy hai (HTTP $code). Dobara try karo."
            else -> "Gemini error (HTTP $code). $detail"
        }
    }

    private fun newRequest(url: String, body: JSONObject): Request {
        return Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey())
            .header("Content-Type", "application/json")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
    }

    private fun streamOnce(
        modelName: String,
        history: List<Pair<String, String>>,
        input: String,
        onPartial: (String) -> Unit
    ): String {
        val url = "${baseUrl()}/v1beta/models/$modelName:streamGenerateContent?alt=sse"
        val request = newRequest(url, buildBody(modelName, history, input, 420))

        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val errBody = runCatching { response.body?.string() }
                    .getOrNull().orEmpty()
                throw GeminiException(
                    friendlyError(response.code, errBody),
                    response.code
                )
            }
            val stream = response.body?.byteStream()
                ?: throw GeminiException("Gemini se khali jawab aaya.", response.code)

            val accumulated = StringBuilder()
            stream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    val trimmed = line.trim()
                    val payload = when {
                        trimmed.startsWith("data:") ->
                            trimmed.removePrefix("data:").trim()
                        trimmed.startsWith("{") -> trimmed
                        else -> continue
                    }
                    if (payload == "[DONE]" || payload.isEmpty()) continue
                    val text = extractText(payload)
                    if (text.isNotEmpty()) {
                        accumulated.append(text)
                        onPartial(accumulated.toString())
                    }
                }
            }
            return accumulated.toString()
        }
    }

    private fun generateOnce(
        modelName: String,
        history: List<Pair<String, String>>,
        input: String,
        maxOutputTokens: Int
    ): String {
        val url = "${baseUrl()}/v1beta/models/$modelName:generateContent"
        val request = newRequest(
            url,
            buildBody(modelName, history, input, maxOutputTokens)
        )
        http.newCall(request).execute().use { response ->
            val body = runCatching { response.body?.string() }
                .getOrNull().orEmpty()
            if (!response.isSuccessful) {
                throw GeminiException(
                    friendlyError(response.code, body),
                    response.code
                )
            }
            return extractText(body)
        }
    }

    companion object {
        const val DEFAULT_MODEL = "gemini-2.5-flash-lite"
        const val FALLBACK_MODEL = "gemini-2.5-flash"
        val GUESSES = listOf(
            "gemini-3-flash-lite",
            "gemini-3.0-flash-lite",
            "gemini-3-flash",
            "gemini-2.5-flash-lite",
            "gemini-2.5-flash"
        )
        const val DEFAULT_BASE = "https://generativelanguage.googleapis.com"
        val MODELS = listOf(
            "gemini-2.5-flash-lite" to "Fastest",
            "gemini-2.5-flash" to "Balanced",
            "gemini-2.0-flash-lite" to "Quota saver"
        )
    }
}
