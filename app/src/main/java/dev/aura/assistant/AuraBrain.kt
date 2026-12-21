package dev.aura.assistant

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

data class BrainResult(
    val text: String,
    /** SettingsNavigator token like "storage", or null. */
    val openAction: String? = null,
    /** Shown under the answer, e.g. "⚡ Local • instant". */
    val source: String = "",
    val scanRequested: Boolean = false,
    /** Tab index the UI should switch to (4 = Routines), -1 = stay. */
    val tabRequest: Int = -1
)

/**
 * The brain behind the Assistant tab. Speed strategy:
 *
 *  1. LOCAL FIRST — known commands and the storage / cooling / speed
 *     coach answer instantly on-device (no network, never fails).
 *  2. ONLY when the local engine cannot match the request do we call
 *     Gemini — streamed, thinking-off, small answers, short timeouts,
 *     automatic fallback model. Streaming partials are pushed to the
 *     UI callback the moment they arrive.
 *  3. If AI is off, has no key, or fails after retries, the user gets
 *     the offline coaching answer plus a clear reason — never a
 *     blank or endless "thinking" screen.
 */
class AuraBrain(
    context: Context,
    private val agent: Agent
) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(
        "settings",
        Context.MODE_PRIVATE
    )
    private val gemini = GeminiClient(appContext)

    /** (role, text) pairs, capped so prompts stay small and fast. */
    private val history = mutableListOf<Pair<String, String>>()

    fun hasAiKey(): Boolean = gemini.hasKey()

    fun aiModel(): String = gemini.model()

    suspend fun testConnection(): String {
        return try {
            val (usedModel, reply) = gemini.testSmart()
            "Connected ✓ — Gemini ne jawab diya: \"$reply\" " +
                "(model: $usedModel — auto-set ho gaya)"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "Not connected: ${e.message ?: "unknown error"}"
        }
    }

    suspend fun respond(
        input: String,
        onScanRequested: (() -> Unit)? = null,
        onPartial: (String) -> Unit = {},
        onTabRequested: ((Int) -> Unit)? = null
    ): BrainResult {
        val question = input.trim()
        if (question.isBlank()) {
            return BrainResult("Please enter a command.", null, "Local")
        }

        // ---- 1) Local engine first: instant, offline, reliable ----
        var scan = false
        var tabReq = -1
        val local = withContext(Dispatchers.IO) {
            runCatching {
                agent.tryExecute(
                    question,
                    onScanRequested = {
                        scan = true
                        onScanRequested?.invoke()
                    },
                    onTabRequested = { tabIndex ->
                        tabReq = tabIndex
                        onTabRequested?.invoke(tabIndex)
                    }
                )
            }.getOrNull()
        }
        if (local != null) {
            val (clean, action) = extractOpen(local)
            return BrainResult(
                clean,
                action,
                "⚡ Local • instant",
                scan,
                tabReq
            )
        }

        // ---- No (or disabled) AI: answer offline instead of failing ----
        if (!prefs.getBoolean("ai_enabled", true) || !gemini.hasKey()) {
            return hintResult(question, "Offline tips")
        }

        // ---- 2) Gemini streaming with automatic fallback model ----
        val startedAt = System.currentTimeMillis()
        return try {
            val snapshot = synchronized(history) { history.toList() }
            val full = gemini.chat(snapshot, question) { partial ->
                onPartial(partial.replace(Regex("\\[OPEN:[a-z_]*"), "").trim())
            }

            synchronized(history) {
                history.add("user" to question)
                history.add("model" to full)
                while (history.size > 12) {
                    history.removeAt(0)
                    if (history.isNotEmpty()) history.removeAt(0)
                }
            }

            val (clean, action) = extractOpen(full)
            val seconds = (System.currentTimeMillis() - startedAt) / 1000.0
            BrainResult(
                clean,
                action,
                "Gemini ${gemini.model()} • ${
                    String.format(Locale.US, "%.1f", seconds)
                }s • streaming",
                scan
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            hintResult(
                question,
                "Offline fallback",
                prefix = "⚠ AI abhi slow/fail hua (${e.message}). " +
                    "Neeche wale local tips turant kaam karenge — " +
                    "network theek karke phir try karo.\n\n"
            )
        }
    }

    private suspend fun hintResult(
        question: String,
        source: String,
        prefix: String = ""
    ): BrainResult {
        val raw = withContext(Dispatchers.IO) { offlineHint(question) }
        val (clean, action) = extractOpen(raw)
        val extra = if (!hasAiKey() && prefs.getBoolean("ai_enabled", true)) {
            "\n\n💡 Universal sawalon ke liye System tab me apni Gemini API key daalo (AI Studio se free milti hai). Upar wale local tips key ke bina bhi hamesha kaam karenge."
        } else {
            ""
        }
        return BrainResult(prefix + clean + extra, action, source, false)
    }

    /**
     * Best-effort offline answer for anything the local engine did
     * not match. Storage/cooling/slow/cache questions get the full
     * coach; everything else gets a helpful "what I can do" list so
     * the user is never stuck with a useless failure message.
     */
    private fun offlineHint(question: String): String {
        val info = deviceInfo(appContext)
        val n = question.lowercase(Locale.ROOT)
        return when {
            n.contains("storage") || n.contains("space") ||
                n.contains("jagah") || n.contains("safai") ->
                PhoneCoach.storageAdvice(appContext, info)
            n.contains("cool") && !n.contains("garam") &&
                !n.contains("heat") && !n.contains("thanda") &&
                !n.contains("hot") ||
                n.contains("awesome") || n.contains("amazing") ||
                n.contains("feature") || n.contains("suggestion") ->
                CoolFeatures.coolTips()
            n.contains("garam") || n.contains("heat") ||
                n.contains("thanda") || n.contains("temperature") ->
                PhoneCoach.coolingAdvice(appContext, info)
            n.contains("slow") || n.contains("lag") ||
                n.contains("fast") || n.contains("tez") ->
                PhoneCoach.speedAdvice(appContext, info)
            n.contains("cache") -> PhoneCoach.cacheAdvice()
            n.contains("briefing") || n.contains("good morning") ||
                n.contains("aaj ka haal") ->
                CoolFeatures.briefing(appContext, info) + "\n" +
                    CoolFeatures.healthTip(info)
            n.contains("tip") -> CoolFeatures.tipText()
            n.contains("usage") || n.contains("kaunsi app") ->
                CoolFeatures.usageReport(appContext)
            n.contains("details") || n.contains("jankari") ->
                CoolFeatures.deviceDetails(appContext, info)
            n.contains("health") -> CoolFeatures.healthTip(info)
            else ->
                "Iska local jawab mere paas nahi hai, lekin ye main turant kar sakta hoon:\n" +
                    "• \"phone check karo\" — battery, temperature, storage\n" +
                    "• \"storage full hai\" — Samsung storage plan (cache, WhatsApp, trash)\n" +
                    "• \"phone garam hai, cool karo\" — thanda karne ke steps\n" +
                    "• \"phone slow hai\" — fast karne ke steps\n" +
                    "• \"scan storage\" — duplicate videos dhoondhna\n" +
                    "• \"briefing do\" — subah ka pura haal + health score\n" +
                    "• \"ek cool tip do\" — roz naya Samsung trick\n" +
                    "• \"phone details batao\" / \"aaj ka usage batao\"\n" +
                    "• \"brightness 40\", \"do not disturb on karo\", \"torch blink karo\"\n" +
                    "• \"open camera\", \"torch on\", \"volume 40\", \"timer 5 minutes\", \"youtube music\"\n" +
                    "Universal sawal (padhai, likhna, plan banana) ke liye System tab me Gemini key daalo — jawab streaming me turant aayega."
        }
    }

    private fun extractOpen(text: String): Pair<String, String?> {
        val match = Regex("\\[OPEN:([a-z_]+)\\]").find(text)
        val clean = text
            .replace(Regex("\\[OPEN:[a-z_]+\\]"), "")
            .trim()
        return clean to match?.groupValues?.get(1)
    }
}
