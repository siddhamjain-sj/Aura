package dev.aura.assistant

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

private fun hasDevanagari(text: String): Boolean {
    return text.any { it.code in 0x0900..0x097F }
}

/**
 * Jarvis-style speaker: queues sentences, switches to Hindi when the text is
 * Devanagari, and reports back when the queue drains so the assistant can go
 * back to listening.
 */
class Speaker(context: Context) {

    private var tts: TextToSpeech? = null
    private val pending = ArrayDeque<String>()
    private val main = Handler(Looper.getMainLooper())
    private var utteranceCounter = 0
    private var generation = 0
    private var active = 0
    private var failed = false
    private var appliedLocale: String? = null

    @Volatile
    private var ready = false

    @Volatile
    var enabled: Boolean = true

    @Volatile
    private var rate: Float = 1.05f

    var onIdle: (() -> Unit)? = null

    val isBusy: Boolean
        get() = failed || !ready || active > 0 || pending.isNotEmpty()

    private val appContext = context.applicationContext

    init {
        tts = TextToSpeech(appContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val engine = tts
                if (engine == null) {
                    failed = true
                    notifyIdle()
                    return@TextToSpeech
                }
                runCatching {
                    engine.setSpeechRate(rate)
                    engine.setPitch(0.98f)
                }
                engine.setOnUtteranceProgressListener(
                    object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) = Unit

                        override fun onDone(utteranceId: String?) {
                            main.post { handleFinished(utteranceId) }
                        }

                        override fun onStop(utteranceId: String?, interrupted: Boolean) {
                            main.post { handleFinished(utteranceId) }
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            main.post { handleFinished(utteranceId) }
                        }

                        override fun onError(utteranceId: String?, errorCode: Int) {
                            main.post { handleFinished(utteranceId) }
                        }
                    }
                )
                ready = true
                while (pending.isNotEmpty()) {
                    speakNow(pending.removeFirst())
                }
            } else {
                failed = true
                notifyIdle()
            }
        }
    }

    fun setRate(value: Float) {
        rate = value
        main.post {
            runCatching { tts?.setSpeechRate(value) }
        }
    }

    /** Speak immediately (further sentences queue behind it). */
    fun speak(text: String, flush: Boolean = false) {
        val clean = text.trim()
        if (clean.isEmpty() || !enabled) return
        main.post { enqueue(clean, flush) }
    }

    fun stop() {
        main.post {
            generation++
            pending.clear()
            active = 0
            runCatching { tts?.stop() }
        }
    }

    private fun enqueue(text: String, flush: Boolean) {
        if (failed) {
            notifyIdle()
            return
        }
        if (!ready) {
            if (flush) pending.clear()
            pending.addLast(text)
            return
        }
        if (flush) {
            generation++
            runCatching { tts?.stop() }
            active = 0
        }
        for (chunk in chunks(text)) {
            speakNow(chunk)
        }
    }

    private fun speakNow(chunk: String) {
        val engine = tts ?: return
        val tag = if (hasDevanagari(chunk)) "hi-IN" else "en-IN"
        if (appliedLocale != tag) {
            val locale = Locale.forLanguageTag(tag)
            runCatching {
                if (engine.isLanguageAvailable(locale) >=
                    TextToSpeech.LANG_AVAILABLE
                ) {
                    engine.language = locale
                    appliedLocale = tag
                }
            }
        }
        val id = "aura-$generation-${utteranceCounter++}"
        active++
        val result = runCatching {
            engine.speak(chunk, TextToSpeech.QUEUE_ADD, null, id)
        }.getOrDefault(TextToSpeech.ERROR)
        if (result != TextToSpeech.SUCCESS) {
            active = (active - 1).coerceAtLeast(0)
            notifyIdle()
        }
    }

    private fun handleFinished(utteranceId: String? = null) {
        val gen = utteranceId?.split('-')?.getOrNull(1)?.toIntOrNull()
        if (gen != null && gen != generation) return
        active = (active - 1).coerceAtLeast(0)
        if (active == 0) notifyIdle()
    }

    private fun notifyIdle() {
        onIdle?.invoke()
    }

    private fun chunks(text: String): List<String> {
        if (text.length <= 450) return listOf(text)
        val out = mutableListOf<String>()
        val builder = StringBuilder()
        for (sentence in text.split(Regex("(?<=[.!?।])\\s+"))) {
            if (builder.isNotEmpty() &&
                builder.length + sentence.length > 450
            ) {
                out.add(builder.toString())
                builder.clear()
            }
            if (builder.isNotEmpty()) builder.append(' ')
            builder.append(sentence)
        }
        if (builder.isNotEmpty()) out.add(builder.toString())
        return out.ifEmpty { listOf(text.take(450)) }
    }
}

/**
 * Wraps Android's SpeechRecognizer in a self-healing loop with partial
 * results, so AURA can show live captions and keep listening hands-free.
 */
class Listener(context: Context) {

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null

    var onPartial: ((String) -> Unit)? = null
    var onFinal: ((String) -> Unit)? = null
    var onError: ((String) -> Unit)? = null
    var onActive: ((Boolean) -> Unit)? = null

    private var want = false
    private var active = false

    private val callback = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onError(error: Int) {
            active = false
            onActive?.invoke(false)
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> scheduleRestart(180)

                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                    destroy()
                    scheduleRestart(700)
                }

                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    want = false
                    onError?.invoke("Microphone permission is needed for voice.")
                }

                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> {
                    onError?.invoke("Speech service needs a connection.")
                    scheduleRestart(1500)
                }

                SpeechRecognizer.ERROR_AUDIO -> scheduleRestart(600)
                SpeechRecognizer.ERROR_SERVER -> scheduleRestart(900)
                else -> scheduleRestart(350)
            }
        }

        override fun onResults(results: Bundle?) {
            active = false
            onActive?.invoke(false)
            val text = results?.getStringArrayList(
                SpeechRecognizer.RESULTS_RECOGNITION
            )?.firstOrNull()
            if (!text.isNullOrBlank()) onFinal?.invoke(text.trim())
            scheduleRestart(240)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults?.getStringArrayList(
                SpeechRecognizer.RESULTS_RECOGNITION
            )?.firstOrNull()
            if (!text.isNullOrBlank()) onPartial?.invoke(text)
        }
    }

    fun start() {
        main.post {
            if (want && active) return@post
            want = true
            launch()
        }
    }

    fun stop() {
        main.post {
            want = false
            if (active) {
                active = false
                runCatching { recognizer?.cancel() }
                onActive?.invoke(false)
            }
        }
    }

    fun release() {
        main.post {
            want = false
            destroy()
        }
    }

    private fun destroy() {
        runCatching { recognizer?.destroy() }
        recognizer = null
        active = false
    }

    private fun launch() {
        if (!want || active) return

        if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
            want = false
            onError?.invoke("Speech recognition is unavailable on this device.")
            return
        }

        if (recognizer == null) {
            recognizer = runCatching {
                SpeechRecognizer.createSpeechRecognizer(appContext)
            }.getOrNull()
            recognizer?.setRecognitionListener(callback)
            if (recognizer == null) {
                want = false
                onError?.invoke("Speech recognizer could not start.")
                return
            }
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak to AURA")
        }

        try {
            recognizer?.startListening(intent)
            active = true
            onActive?.invoke(true)
        } catch (e: Exception) {
            active = false
            onActive?.invoke(false)
            scheduleRestart(800)
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        if (!want) return
        main.postDelayed({
            if (want && !active) launch()
        }, delayMs)
    }
}
