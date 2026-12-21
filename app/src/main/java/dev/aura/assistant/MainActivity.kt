package dev.aura.assistant

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.text.DateFormat
import java.util.Date
import java.util.Locale

private val Background = Color(0xFF05070B)
private val SurfaceColor = Color(0xFF111720)
private val Cyan = Color(0xFF70E4FF)
private val Mint = Color(0xFF68EDBA)
private val Muted = Color(0xFFA6B2C3)
private val Violet = Color(0xFFB7A4FF)

/** One chat bubble. meta == "streaming" marks the live AI bubble. */
data class ChatMessage(
    val fromUser: Boolean,
    val text: String,
    val meta: String = "",
    val openAction: String? = null
)

private object ScanState {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val mainHandler = Handler(Looper.getMainLooper())
    var message by mutableStateOf("No active scan.")
    var scanning by mutableStateOf(false)
    var report by mutableStateOf<ScanReport?>(null)
    var version by mutableIntStateOf(0)
    var job: Job? = null
}

class MainActivity : ComponentActivity() {

    private lateinit var agent: Agent

    private lateinit var brain: AuraBrain

    private var tts: TextToSpeech? = null

    @Volatile
    private var speechReady = false

    private var answer by mutableStateOf(
        "Ready. Ask me to open an app or check your phone."
    )

    /** Small line under the answer: how it was produced, and how fast. */
    private var answerMeta by mutableStateOf("")

    /** True while a (streaming) AI answer is on its way. */
    private var isThinking by mutableStateOf(false)

    /** SettingsNavigator token from the last answer, if any. */
    private var pendingOpen by mutableStateOf<String?>(null)

    /** Chat history (suggestion #3) — user + assistant bubbles. */
    private var chat by mutableStateOf<List<ChatMessage>>(emptyList())

    private fun pushUserMessage(text: String) {
        chat = (chat + ChatMessage(true, text)).takeLast(60)
    }

    private fun pushAssistantMessage(
        text: String,
        meta: String = "",
        openAction: String? = null
    ) {
        chat = (chat + ChatMessage(false, text, meta, openAction))
            .takeLast(60)
    }

    /** Live streaming bubble: update the trailing "streaming" msg. */
    private fun updateStreamingMessage(text: String) {
        val last = chat.lastOrNull()
        chat = if (last != null && !last.fromUser &&
            last.meta == "streaming"
        ) {
            chat.dropLast(1) +
                ChatMessage(false, text, "streaming", null)
        } else {
            chat + ChatMessage(false, text, "streaming", null)
        }
    }

    private fun finishStreamingMessage(
        text: String,
        meta: String,
        openAction: String?
    ) {
        val last = chat.lastOrNull()
        chat = if (last != null && !last.fromUser &&
            last.meta == "streaming"
        ) {
            chat.dropLast(1) +
                ChatMessage(false, text, meta, openAction)
        } else {
            chat + ChatMessage(false, text, meta, openAction)
        }
    }

    private var command by mutableStateOf("")
    private var tab by mutableIntStateOf(0)
    private var refresh by mutableIntStateOf(0)

    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { _, _ ->
            runOnUiThread { refresh++ }
        }

    private val permissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refresh++
    }

    private val speech = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val text = result.data?.getStringArrayListExtra(
                RecognizerIntent.EXTRA_RESULTS
            )?.firstOrNull()

            if (!text.isNullOrBlank()) {
                command = text
                runCommand()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (savedInstanceState != null) {
            command = savedInstanceState.getString("command", "")
            tab = savedInstanceState.getInt("tab", 0)
            answer = savedInstanceState.getString(
                "answer",
                answer
            )
        }

        agent = Agent(applicationContext)
        brain = AuraBrain(applicationContext, agent)

        // Routines dobara arm karo (reboot ke baad bhi alarms lagte rahe)
        runCatching {
            RoutineScheduler.rescheduleAll(applicationContext)
        }

        // Chat history rotation par bachi rahe (size capped hai)
        if (savedInstanceState != null) {
            val count = savedInstanceState.getInt("chat_count", 0)
            if (count > 0) {
                val restored = mutableListOf<ChatMessage>()
                for (i in 0 until count) {
                    restored.add(
                        ChatMessage(
                            fromUser = savedInstanceState.getBoolean(
                                "chat_$i-user",
                                false
                            ),
                            text = savedInstanceState.getString(
                                "chat_$i-text",
                                ""
                            ) ?: "",
                            meta = savedInstanceState.getString(
                                "chat_$i-meta",
                                ""
                            ) ?: "",
                            openAction = savedInstanceState.getString(
                                "chat_$i-open"
                            )
                        )
                    )
                }
                chat = restored.takeLast(60)
            }
        }

        runCatching {
            Shizuku.addRequestPermissionResultListener(
                shizukuPermissionListener
            )
        }

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.forLanguageTag("en-IN")
                speechReady = true
            }
        }

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Cyan,
                    secondary = Violet,
                    background = Background,
                    surface = SurfaceColor,
                    onPrimary = Color.Black,
                    onSurface = Color.White,
                    onBackground = Color.White
                )
            ) {
                Dashboard()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("command", command)
        outState.putInt("tab", tab)
        outState.putString("answer", answer)
        val snapshot = chat.takeLast(60)
        outState.putInt("chat_count", snapshot.size)
        snapshot.forEachIndexed { index, msg ->
            outState.putBoolean("chat_$index-user", msg.fromUser)
            outState.putString("chat_$index-text", msg.text.take(4000))
            outState.putString("chat_$index-meta", msg.meta)
            outState.putString("chat_$index-open", msg.openAction)
        }
    }

    override fun onResume() {
        super.onResume()
        refresh++
        // Home-screen widget bhi fresh ho jaye
        AuraWidgetProvider.refreshAll(applicationContext)
    }

    override fun onDestroy() {
        runCatching {
            Shizuku.removeRequestPermissionResultListener(
                shizukuPermissionListener
            )
        }
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }

    private fun voiceInput() {
        val intent = Intent(
            RecognizerIntent.ACTION_RECOGNIZE_SPEECH
        ).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE,
                "en-IN"
            )
            putExtra(
                RecognizerIntent.EXTRA_PREFER_OFFLINE,
                true
            )
            putExtra(
                RecognizerIntent.EXTRA_PROMPT,
                "Speak to AURA"
            )
        }

        try {
            speech.launch(intent)
        } catch (e: Exception) {
            answer = "No compatible speech recognizer available."
        }
    }

    private fun runCommand() {
        val current = command.trim()
        if (current.isBlank() || isThinking) return

        val preferences = getSharedPreferences(
            "settings",
            MODE_PRIVATE
        )

        isThinking = true
        pendingOpen = null
        answerMeta = ""
        answer = "Thinking…"

        pushUserMessage(current)
        command = ""

        val mainHandler = Handler(Looper.getMainLooper())

        lifecycleScope.launch {
            try {
                // Local commands/coach answer instantly; anything
                // else streams from Gemini token-by-token into a
                // live chat bubble (posted to the main thread).
                val result = brain.respond(
                    current,
                    onPartial = { partial ->
                        mainHandler.post {
                            if (partial.isNotBlank()) {
                                answer = partial
                                updateStreamingMessage(partial)
                            }
                        }
                    }
                )

                answer = result.text
                answerMeta = result.source
                if (result.openAction != null) {
                    pendingOpen = result.openAction
                }
                finishStreamingMessage(
                    result.text,
                    result.source,
                    result.openAction
                )

                if (result.tabRequest >= 0) {
                    tab = result.tabRequest
                }

                if (result.scanRequested) {
                    tab = 1
                    startScan()
                } else if (speechReady &&
                    preferences.getBoolean("voice", true)
                ) {
                    tts?.speak(
                        result.text.take(350),
                        TextToSpeech.QUEUE_FLUSH,
                        null,
                        "aura_response"
                    )
                }
            } catch (e: CancellationException) {
                finishStreamingMessage("Cancelled.", "Error", null)
                answer = "Cancelled."
                throw e
            } catch (e: Exception) {
                val msg = "Something failed: ${e.message}. " +
                    "Local commands try karo: storage, cool karo, " +
                    "phone status — ye hamesha turant chalte hain."
                answer = msg
                answerMeta = "Error"
                finishStreamingMessage(msg, "Error", null)
            } finally {
                isThinking = false
            }
        }
    }

    private fun startScan() {
        if (ScanState.scanning) return

        if (!videoAccess(this)) {
            val access = if (Build.VERSION.SDK_INT >= 34) {
                arrayOf(
                    Manifest.permission.READ_MEDIA_VIDEO,
                    Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
                )
            } else {
                arrayOf(
                    Manifest.permission.READ_MEDIA_VIDEO
                )
            }

            permissions.launch(access)
            ScanState.message = "Grant video access, then start scan."
            return
        }

        val appContext = applicationContext
        ScanState.scanning = true
        ScanState.report = null
        ScanState.message = "Preparing scan…"

        ScanState.job = ScanState.scope.launch {
            try {
                val result = StorageEngine.scan(
                    appContext
                ) { update ->
                    ScanState.mainHandler.post {
                        ScanState.message = update
                    }
                }

                ScanState.report = result
                ScanState.message =
                    "${result.count} eligible videos • " +
                    "${result.groups.size} duplicate groups • " +
                    "${result.skipped} skipped"

                ScanState.version++
            } catch (e: ThermalPause) {
                ScanState.message = "Stopped: elevated thermal pressure."
            } catch (e: CancellationException) {
                ScanState.message = "Scan cancelled."
                throw e
            } catch (e: Exception) {
                ScanState.message = "Scan failed: ${e.message}"
            } finally {
                ScanState.scanning = false
            }
        }
    }

    @Composable
    private fun Dashboard() {
        var info by remember {
            mutableStateOf(
                DeviceInfo(
                    free = 0L,
                    total = 0L,
                    temperature = "Loading…",
                    battery = -1,
                    thermal = "Loading…",
                    charging = false,
                    shizuku = "Checking…"
                )
            )
        }

        LaunchedEffect(refresh, tab, ScanState.version) {
            info = withContext(Dispatchers.IO) {
                deviceInfo(applicationContext)
            }
        }

        LaunchedEffect(Unit) {
            while (true) {
                delay(30000)
                if (lifecycle.currentState.isAtLeast(
                    Lifecycle.State.RESUMED
                )) {
                    info = withContext(Dispatchers.IO) {
                        deviceInfo(applicationContext)
                    }
                }
            }
        }

        Scaffold(
            containerColor = Background,
            bottomBar = {
                NavigationBar(
                    containerColor = SurfaceColor
                ) {
                    listOf(
                        "AURA",
                        "Storage",
                        "Memory",
                        "Routines",
                        "System"
                    ).forEachIndexed { index, label ->
                        NavigationBarItem(
                            selected = tab == index,
                            onClick = { tab = index },
                            icon = {
                                Text(
                                    listOf(
                                        "◉", "▤", "◇", "↻", "⚙"
                                    )[index],
                                    fontSize = 21.sp
                                )
                            },
                            label = {
                                Text(label)
                            }
                        )
                    }
                }
            }
        ) { padding ->
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                Color(0xFF070B14),
                                Background,
                                Color(0xFF0B0714)
                            )
                        )
                    )
                    .padding(padding)
                    .padding(horizontal = 18.dp)
            ) {
                when (tab) {
                    0 -> Assistant(info)
                    1 -> Storage(info)
                    2 -> Memory()
                    3 -> RoutinesPage(info)
                    4 -> SystemPage(info)
                }
            }
        }
    }

    @Composable
    private fun Heading(
        title: String,
        description: String
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Text(
                title,
                fontSize = 31.sp,
                fontWeight = FontWeight.Bold
            )

            Text(
                description,
                color = Muted,
                fontSize = 14.sp
            )
        }
    }

    @Composable
    private fun Panel(
        content: @Composable ColumnScope.() -> Unit
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(
                containerColor = SurfaceColor
            )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                content = content
            )
        }
    }

    @Composable
    private fun Metric(
        label: String,
        value: String,
        color: Color = Color.White
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                label,
                color = Muted,
                modifier = Modifier.weight(1f)
            )

            Text(
                value,
                color = color,
                fontWeight = FontWeight.Medium
            )
        }
    }

    @Composable
    private fun Assistant(info: DeviceInfo) {
        LazyColumn(
            contentPadding = PaddingValues(vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(15.dp)
        ) {
            item {
                Heading(
                    "A U R A",
                    "PERSONAL DEVICE ASSISTANT"
                )
            }

            item {
                // Animated orb: normally breathing slow, tezi se pulse
                // karta hai jab AURA soch raha ho (AI streaming).
                val transition = rememberInfiniteTransition(
                    label = "aura-orb"
                )
                val pulse by transition.animateFloat(
                    initialValue = if (isThinking) 0.92f else 1f,
                    targetValue = if (isThinking) 1.18f else 1.08f,
                    animationSpec = infiniteRepeatable(
                        animation = tween(
                            durationMillis = if (isThinking) 450 else 1600
                        ),
                        repeatMode = RepeatMode.Reverse
                    ),
                    label = "orb-pulse"
                )

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(160.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(150.dp)
                            .scale(pulse)
                            .background(
                                Brush.radialGradient(
                                    listOf(
                                        Cyan.copy(alpha = 0.65f),
                                        Violet.copy(alpha = 0.28f),
                                        Color.Transparent
                                    )
                                ),
                                CircleShape
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            Modifier
                                .size(84.dp)
                                .background(
                                    Brush.linearGradient(
                                        listOf(Cyan, Mint, Violet)
                                    ),
                                    CircleShape
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                "A",
                                fontSize = 39.sp,
                                fontWeight = FontWeight.Bold,
                                color = Background
                            )
                        }
                    }

                    Text(
                        if (isThinking) "AURA soch raha hai…" else "Tap Speak ya likho, main sun raha hoon",
                        color = Muted,
                        fontSize = 12.sp,
                        modifier = Modifier.align(Alignment.BottomCenter)
                    )
                }
            }

            item {
                Panel {
                    Text(
                        "CHAT 💬",
                        color = Cyan,
                        fontSize = 12.sp
                    )

                    // ---- Chat bubbles (suggestion #3) ----
                    if (chat.isEmpty()) {
                        Text(
                            answer,
                            fontSize = 16.sp,
                            lineHeight = 24.sp
                        )
                    } else {
                        Column(
                            verticalArrangement =
                                Arrangement.spacedBy(10.dp)
                        ) {
                            chat.forEach { message ->
                                ChatBubbleView(
                                    message = message,
                                    onOpenSettings = { token ->
                                        val opened =
                                            SettingsNavigator.open(
                                                this@MainActivity,
                                                token
                                            )
                                        Toast.makeText(
                                            this@MainActivity,
                                            if (opened) {
                                                "Settings khul gaya hai"
                                            } else {
                                                "Settings auto nahi khula"
                                            },
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    },
                                    onSpeak = { textToSpeak ->
                                        if (speechReady) {
                                            tts?.speak(
                                                textToSpeak.take(350),
                                                TextToSpeech.QUEUE_FLUSH,
                                                null,
                                                "aura_bubble"
                                            )
                                        } else {
                                            Toast.makeText(
                                                this@MainActivity,
                                                "Voice abhi ready nahi hai",
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        }
                                    }
                                )
                            }
                        }

                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement =
                                Arrangement.End
                        ) {
                            TextButton(
                                onClick = {
                                    chat = emptyList()
                                    answer = "Chat saaf ho gayi. " +
                                        "Naya sawal likho!"
                                    answerMeta = ""
                                }
                            ) {
                                Text("Clear chat", color = Muted)
                            }
                        }
                    }

                    if (isThinking) {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    OutlinedTextField(
                        value = command,
                        onValueChange = {
                            command = it.take(400)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = {
                            Text("AURA, phone check karo")
                        },
                        maxLines = 4,
                        shape = RoundedCornerShape(16.dp)
                    )

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement =
                            Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = { voiceInput() },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Speak")
                        }

                                Button(
                                    onClick = { runCommand() },
                                    enabled = !isThinking,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(
                                        if (isThinking) "Thinking…" else "Execute"
                                    )
                                }
                    }
                }
            }

            item {
                Panel {
                    Text(
                        "DEVICE SNAPSHOT",
                        color = Cyan,
                        fontSize = 12.sp
                    )

                    Metric(
                        "Storage free",
                        gb(info.free),
                        Mint
                    )

                    Metric(
                        "Battery",
                        if (info.battery >= 0) {
                            "${info.battery}%"
                        } else {
                            "Unknown"
                        }
                    )

                    Metric(
                        "Battery temperature",
                        info.temperature
                    )

                    Metric(
                        "Thermal state",
                        info.thermal
                    )

                    val healthScore = CoolFeatures.healthScore(info)
                    Metric(
                        "Phone Health",
                        "$healthScore/100 • ${
                            CoolFeatures.healthLabel(healthScore)
                        }",
                        if (healthScore >= 75) Mint else Violet
                    )
                    LinearProgressIndicator(
                        progress = { healthScore / 100f },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                    )

                    Text(
                        CoolFeatures.healthTip(info),
                        color = Muted,
                        fontSize = 13.sp
                    )

                    Button(
                        onClick = { refresh++ },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Refresh readings")
                    }
                }
            }

            item {
                Panel {
                    Text("Tap to run — fast help", color = Violet)

                    listOf(
                        "Phone ko cool banane ki tips do 😎",
                        "Briefing do",
                        "Routines kholo",
                        "Ek cool tip do",
                        "Phone details batao",
                        "Aaj ka usage batao",
                        "Phone health score batao",
                        "Storage full hai, jagah banao",
                        "Phone garam hai, cool karo",
                        "Phone slow hai, fast karo",
                        "Cache saaf karne me help karo",
                        "Phone check karo",
                        "Battery saver kholo",
                        "Device care kholo",
                        "Scan storage",
                        "Open Calculator",
                        "Volume 40",
                        "Timer 5 minutes"
                    ).forEach { example ->
                        TextButton(
                            onClick = {
                                command = example
                                runCommand()
                            }
                        ) {
                            Text(example)
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun Storage(info: DeviceInfo) {
        val saved = getSharedPreferences(
            "maintenance",
            MODE_PRIVATE
        )

        val settings = getSharedPreferences(
            "settings",
            MODE_PRIVATE
        )

        var automatic by remember {
            mutableStateOf(
                settings.getBoolean("autopilot", false)
            )
        }

        val scan = ScanState.report
        val lastTimestamp = remember(refresh, ScanState.version) {
            saved.getLong("last_scan", 0L)
        }
        val lastPotential = remember(refresh, ScanState.version) {
            saved.getLong("potential", 0L)
        }

        var breakdown by remember {
            mutableStateOf<List<StorageCategory>>(emptyList())
        }
        var breakdownState by remember {
            mutableStateOf("Storage breakdown load ho raha hai…")
        }
        var coachTip by remember { mutableStateOf("") }

        LaunchedEffect(Unit) {
            val loaded = withContext(Dispatchers.IO) {
                try {
                    val list = StorageEngine.breakdown(applicationContext)
                    val msg = if (list.isEmpty()) {
                        "Breakdown nahi mila — video/photo permission deke dobara kholo."
                    } else if (!videoAccess(applicationContext) &&
                        !imageAccess(applicationContext)
                    ) {
                        "Media permission do to pura breakdown dikhega."
                    } else {
                        "Jagah kahan ja rahi hai — sabse bade hisse:"
                    }
                    val tip = runCatching {
                        PhoneCoach.storageTip(
                            applicationContext,
                            deviceInfo(applicationContext)
                        )
                    }.getOrDefault("")
                    Triple(list, msg, tip)
                } catch (e: Exception) {
                    Triple(
                        emptyList<StorageCategory>(),
                        "Breakdown nahi mila: ${e.message}",
                        ""
                    )
                }
            }
            breakdown = loaded.first
            breakdownState = loaded.second
            coachTip = loaded.third
        }

        LazyColumn(
            contentPadding = PaddingValues(vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(15.dp)
        ) {
            item {
                Heading(
                    "Storage",
                    "Verified duplicates • Read-only analysis"
                )
            }

            item {
                Panel {
                    Text(
                        gb(info.free),
                        fontSize = 34.sp,
                        fontWeight = FontWeight.Bold
                    )

                    Text("Available space", color = Muted)

                    val used = if (info.total > 0) {
                        1f - info.free.toDouble()
                            .div(info.total.toDouble()).toFloat()
                    } else {
                        0f
                    }

                    LinearProgressIndicator(
                        progress = {
                            used.coerceIn(0f, 1f)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                    )

                    Text(
                        if (
                            hasPermission(
                                this@MainActivity,
                                Manifest.permission.READ_MEDIA_VIDEO
                            )
                        ) {
                            "Video access granted"
                        } else if (
                            videoAccess(this@MainActivity)
                        ) {
                            "Selected videos only"
                        } else {
                            "Video access required"
                        },
                        color = Muted
                    )
                }
            }

                    item {
                        Panel {
                            Text(
                                "STORAGE COACH",
                                color = Cyan
                            )

                            Text(breakdownState, color = Muted)

                            val maxBytes = breakdown.firstOrNull()?.bytes ?: 1L
                            breakdown.take(5).forEach { category ->
                                Metric(
                                    category.label,
                                    "${humanBytes(category.bytes)} • ${category.count} files"
                                )
                                LinearProgressIndicator(
                                    progress = {
                                        (category.bytes.toDouble() /
                                            maxBytes.toDouble())
                                            .toFloat()
                                            .coerceIn(0f, 1f)
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                )
                            }

                            if (coachTip.isNotBlank()) {
                                Text(coachTip, color = Mint)
                            }

                            Button(
                                onClick = {
                                    command =
                                        "Storage full hai, jagah banao"
                                    tab = 0
                                    runCommand()
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Aura se storage plan lao")
                            }

                            Row(
                                horizontalArrangement =
                                    Arrangement.spacedBy(10.dp)
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        SettingsNavigator.open(
                                            this@MainActivity,
                                            "storage"
                                        )
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Storage settings")
                                }

                                OutlinedButton(
                                    onClick = {
                                        SettingsNavigator.open(
                                            this@MainActivity,
                                            "myfiles"
                                        )
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("My Files")
                                }
                            }
                        }
                    }

                    item {
                        Panel {
                            Text(
                                "DUPLICATE ENGINE",
                                color = Cyan
                            )

                    Text(ScanState.message)

                    if (ScanState.scanning) {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth()
                        )

                        OutlinedButton(
                            onClick = {
                                ScanState.job?.cancel()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Cancel scan")
                        }
                    } else {
                        Button(
                            onClick = { startScan() },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Find duplicate videos")
                        }
                    }

                    Text(
                        "Checks eligible Downloads, Movies and " +
                            "WhatsApp videos. No files are deleted.",
                        color = Muted,
                        fontSize = 13.sp
                    )
                }
            }

            item {
                Panel {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement =
                            Arrangement.SpaceBetween,
                        verticalAlignment =
                            Alignment.CenterVertically
                    ) {
                        Text("Autopilot")

                        Switch(
                            checked = automatic,
                            onCheckedChange = { enabled ->
                                automatic = enabled

                                settings.edit()
                                    .putBoolean(
                                        "autopilot",
                                        enabled
                                    ).apply()

                                setMaintenance(
                                    applicationContext,
                                    enabled
                                )
                            }
                        )
                    }

                    Text(
                        "Daily duplicate checks when charging " +
                            "and Android allows background work.",
                        color = Muted
                    )

                    if (lastTimestamp > 0) {
                        Text(
                            "Last completed scan: " +
                                DateFormat.getDateTimeInstance()
                                    .format(Date(lastTimestamp)),
                            color = Muted
                        )

                        Metric(
                            "Potential duplicates",
                            gb(lastPotential),
                            Mint
                        )
                    }
                }
            }

            if (scan != null) {
                item {
                    Panel {
                        Text("Potential duplicate size", color = Muted)

                        Text(
                            gb(scan.potential),
                            fontSize = 29.sp,
                            color = Mint
                        )

                        Text(
                            "This is not reclaimed storage.",
                            color = Muted
                        )
                    }
                }

                items(
                    items = scan.groups,
                    key = { group -> group.files.first().uri.toString() }
                ) { group ->
                    Panel {
                        Text(
                            "${group.files.size} identical videos",
                            color = Cyan
                        )

                        Text(
                            "Extra copies: ${gb(group.potential)}"
                        )

                        group.files.forEach { file ->
                            Text(
                                "${file.path}${file.name}",
                                fontSize = 13.sp,
                                color = Muted
                            )

                            TextButton(
                                onClick = {
                                    val intent = Intent(
                                        Intent.ACTION_VIEW
                                    ).apply {
                                        setDataAndType(
                                            file.uri,
                                            "video/*"
                                        )
                                        addFlags(
                                            Intent.FLAG_GRANT_READ_URI_PERMISSION
                                        )
                                    }

                                    runCatching {
                                        startActivity(intent)
                                    }.onFailure {
                                        ScanState.message =
                                            "No video viewer available."
                                    }
                                }
                            ) {
                                Text("Preview")
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun Memory() {
        var phrase by remember {
            mutableStateOf("")
        }

        var action by remember {
            mutableStateOf("")
        }

        var saved by remember {
            mutableStateOf(agent.shortcuts())
        }

        var message by remember {
            mutableStateOf("")
        }

        LazyColumn(
            contentPadding = PaddingValues(vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(15.dp)
        ) {
            item {
                Heading(
                    "Memory",
                    "Teach AURA your own command phrases"
                )
            }

            item {
                Panel {
                    Text(
                        "CREATE SHORTCUT",
                        color = Cyan
                    )

                    OutlinedTextField(
                        value = phrase,
                        onValueChange = {
                            phrase = it.take(100)
                        },
                        label = {
                            Text("When I say")
                        },
                        placeholder = {
                            Text("Music time")
                        },
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = action,
                        onValueChange = {
                            action = it.take(400)
                        },
                        label = {
                            Text("Run these commands")
                        },
                        placeholder = {
                            Text("Volume 35; Open Echo")
                        },
                        modifier = Modifier.fillMaxWidth()
                    )

                    Text(
                        "Separate actions with a semicolon. " +
                            "Up to five actions.",
                        color = Muted
                    )

                    Button(
                        onClick = {
                            if (agent.remember(phrase, action)) {
                                saved = agent.shortcuts()
                                message = "Shortcut saved."
                                phrase = ""
                                action = ""
                            } else {
                                message = "Enter a valid phrase and command."
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Teach AURA")
                    }

                    if (message.isNotBlank()) {
                        Text(message, color = Mint)
                    }
                }
            }

            items(
                items = saved.toList(),
                key = { it.first }
            ) { entry ->
                Panel {
                    Text(
                        entry.first,
                        color = Cyan,
                        fontSize = 18.sp
                    )

                    Text(
                        entry.second,
                        color = Muted
                    )

                    Row {
                        TextButton(
                            onClick = {
                                command = entry.first
                                tab = 0
                            }
                        ) {
                            Text("Use")
                        }

                        TextButton(
                            onClick = {
                                agent.forget(entry.first)
                                saved = agent.shortcuts()
                            }
                        ) {
                            Text("Forget")
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun RoutinesPage(info: DeviceInfo) {
        val routinePrefs = RoutineScheduler.prefs(applicationContext)

        var chargeFull by remember {
            mutableStateOf(
                routinePrefs.getBoolean(
                    RoutineScheduler.KEY_CHARGE_FULL,
                    false
                )
            )
        }
        var nightDnd by remember {
            mutableStateOf(
                routinePrefs.getBoolean(
                    RoutineScheduler.KEY_NIGHT_DND,
                    false
                )
            )
        }
        var morningBrief by remember {
            mutableStateOf(
                routinePrefs.getBoolean(
                    RoutineScheduler.KEY_MORNING_BRIEF,
                    false
                )
            )
        }
        var testMessage by remember { mutableStateOf("") }

        fun askNotifications() {
            if (Build.VERSION.SDK_INT >= 33 &&
                !hasPermission(
                    this@MainActivity,
                    Manifest.permission.POST_NOTIFICATIONS
                )
            ) {
                permissions.launch(
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS)
                )
            }
        }

        val policyGranted = remember(refresh) {
            runCatching {
                val nm = getSystemService(
                    android.app.NotificationManager::class.java
                )
                nm?.isNotificationPolicyAccessGranted ?: false
            }.getOrDefault(false)
        }

        LazyColumn(
            contentPadding = PaddingValues(vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(15.dp)
        ) {
            item {
                Heading(
                    "Routines",
                    "Ek baar ON karo — AURA khud dhyaan rakhega, " +
                        "reboot ke baad bhi"
                )
            }

            item {
                Panel {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement =
                            Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("🔋 Charge-full alert")

                        Switch(
                            checked = chargeFull,
                            onCheckedChange = { enabled ->
                                chargeFull = enabled
                                routinePrefs.edit()
                                    .putBoolean(
                                        RoutineScheduler.KEY_CHARGE_FULL,
                                        enabled
                                    ).apply()
                                if (enabled) {
                                    RoutineScheduler.ensureChannel(
                                        applicationContext
                                    )
                                    askNotifications()
                                }
                            }
                        )
                    }

                    Text(
                        "Battery 100% + charging ho to AURA bolega " +
                            "\"Battery full hai\" aur notification bhejega. " +
                            "Battery: ${info.battery}%",
                        color = Muted
                    )

                    OutlinedButton(
                        onClick = {
                            RoutineNotifier.notifyText(
                                applicationContext,
                                3101,
                                "Battery full hai 🔋",
                                "Ye test alert hai — battery 100% hone par " +
                                    "bilkul aisa hi bolega.",
                                speak = "Battery full ho gayi hai. " +
                                    "Charger nikaal lo."
                            )
                            testMessage =
                                "Test alert bhej diya — notification aur awaaz check karo."
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Abhi test karo")
                    }
                }
            }

            item {
                Panel {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement =
                            Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("🌙 Night DND")

                        Switch(
                            checked = nightDnd,
                            onCheckedChange = { enabled ->
                                nightDnd = enabled
                                RoutineScheduler.setNightDnd(
                                    applicationContext,
                                    enabled
                                )
                                if (enabled) askNotifications()
                            }
                        )
                    }

                    Text(
                        "Roz raat 10:00 baje Do Not Disturb ON, " +
                            "subah 7:00 baje auto OFF. Neend bina " +
                            "pareshani ke 😴",
                        color = Muted
                    )

                    if (!policyGranted) {
                        Text(
                            "DND ke liye ek permission chahiye — " +
                                "neeche button se page khulega, " +
                                "wahan AURA ko ON karo.",
                            color = Violet
                        )

                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    startActivity(
                                        Intent(
                                            "android.settings." +
                                                "NOTIFICATION_POLICY_ACCESS_SETTINGS"
                                        )
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("DND permission kholo")
                        }
                    }

                    OutlinedButton(
                        onClick = {
                            lifecycleScope.launch {
                                testMessage =
                                    withContext(Dispatchers.IO) {
                                        CoolFeatures.doNotDisturb(
                                            applicationContext,
                                            true
                                        )
                                    }
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Abhi DND on karke dekho")
                    }
                }
            }

            item {
                Panel {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement =
                            Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("☀️ Morning briefing")

                        Switch(
                            checked = morningBrief,
                            onCheckedChange = { enabled ->
                                morningBrief = enabled
                                RoutineScheduler.setMorningBriefing(
                                    applicationContext,
                                    enabled
                                )
                                if (enabled) askNotifications()
                            }
                        )
                    }

                    Text(
                        "Roz subah 8:00 baje notification me aaj ka " +
                            "haal: battery, storage, health score " +
                            "aur cool tip.",
                        color = Muted
                    )

                    OutlinedButton(
                        onClick = {
                            runCatching {
                                RoutineAlarmReceiver()
                                    .sendBriefing(applicationContext)
                            }
                            testMessage =
                                "Briefing bhej di — notification check karo."
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Abhi briefing bhejo (test)")
                    }
                }
            }

            item {
                Panel {
                    Text("🏠 HOME-SCREEN WIDGET", color = Cyan)

                    Text(
                        "Health score, storage aur battery seedha home " +
                            "screen par — app khole bina. Widget pin karne " +
                            "ka button neeche hai; launcher poochhe to " +
                            "confirm kar dena.",
                        color = Muted
                    )

                    Text(
                        "Manual tareeka (agar button kaam na kare): " +
                            "home screen khaali jagah long-press → " +
                            "Widgets → AURA → AURA Health drag karo.",
                        color = Muted,
                        fontSize = 12.sp
                    )

                    Button(
                        onClick = {
                            val awm = android.appwidget.AppWidgetManager
                                .getInstance(applicationContext)
                            val supported = runCatching {
                                awm.isRequestPinAppWidgetSupported
                            }.getOrDefault(false)
                            val pinned = if (supported) {
                                runCatching {
                                    awm.requestPinAppWidget(
                                        android.content.ComponentName(
                                            applicationContext,
                                            AuraWidgetProvider::class.java
                                        ),
                                        null,
                                        null
                                    )
                                }.getOrDefault(false)
                            } else {
                                false
                            }
                            testMessage = if (pinned) {
                                "Widget pin request bhej di — " +
                                    "home screen par Add dabao."
                            } else {
                                "Manual tareeka: Home screen par khaali " +
                                    "jagah 2 second long-press karo → " +
                                    "neeche 'Widgets' dabao → list me " +
                                    "'AURA' dhoondho → 'AURA Health' ko " +
                                    "home par drag karo. (Widget ab " +
                                    "update me sahi register hua hai.)"
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Widget home screen par lagao")
                    }
                }
            }

            if (testMessage.isNotBlank()) {
                item {
                    Panel {
                        Text(testMessage, color = Mint)
                    }
                }
            }
        }
    }

    @Composable
    private fun SystemPage(info: DeviceInfo) {
        val preferences = getSharedPreferences(
            "settings",
            MODE_PRIVATE
        )

        var voice by remember {
            mutableStateOf(
                preferences.getBoolean("voice", true)
            )
        }

        var message by remember {
            mutableStateOf("")
        }

        var showApps by remember {
            mutableStateOf(false)
        }

        var applications by remember {
            mutableStateOf<List<InstalledApp>>(emptyList())
        }

        var geminiKey by remember {
            mutableStateOf(preferences.getString("gemini_key", "") ?: "")
        }
        var geminiBase by remember {
            mutableStateOf(preferences.getString("gemini_base", "") ?: "")
        }
        var geminiModel by remember {
            mutableStateOf(
                preferences.getString(
                    "gemini_model",
                    GeminiClient.DEFAULT_MODEL
                ) ?: GeminiClient.DEFAULT_MODEL
            )
        }
        var aiEnabled by remember {
            mutableStateOf(preferences.getBoolean("ai_enabled", true))
        }
        var aiMessage by remember { mutableStateOf("") }

        LaunchedEffect(showApps) {
            applications = if (showApps) {
                withContext(Dispatchers.IO) {
                    agent.installedApps()
                }
            } else {
                emptyList()
            }
        }

        LazyColumn(
            contentPadding = PaddingValues(vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(15.dp)
        ) {
            item {
                Heading(
                    "System",
                    "Permissions, integrations and device status"
                )
            }

                    item {
                        Panel {
                            Text("GEMINI AI — FAST", color = Cyan)

                            Text(
                                if (brain.hasAiKey()) {
                                    "Key saved hai. Model: ${brain.aiModel()}. " +
                                        "Local commands pehle bhi turant chalenge; " +
                                        "baaki sawal streaming me aayenge."
                                } else {
                                    "Abhi koi key nahi hai — AURA sirf local instant commands + storage/cooling tips dega, wo bhi turant. " +
                                        "Universal sawalon ke liye free key daalo: aistudio.google.com > Get API key."
                                },
                                color = Muted,
                                fontSize = 13.sp
                            )

                            OutlinedTextField(
                                value = geminiKey,
                                onValueChange = { geminiKey = it.trim() },
                                label = { Text("Gemini API key") },
                                placeholder = {
                                    Text("AI Studio se mili key yahan paste karo")
                                },
                                visualTransformation =
                                    PasswordVisualTransformation(),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )

                            Text("Model (Flash-Lite = sabse tez)", color = Muted)

                            Row(
                                horizontalArrangement =
                                    Arrangement.spacedBy(8.dp)
                            ) {
                                GeminiClient.MODELS.forEach { (modelId, caption) ->
                                    if (geminiModel == modelId) {
                                        Button(
                                            onClick = { geminiModel = modelId },
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text(caption, fontSize = 12.sp)
                                        }
                                    } else {
                                        OutlinedButton(
                                            onClick = { geminiModel = modelId },
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text(caption, fontSize = 12.sp)
                                        }
                                    }
                                }
                            }

                            OutlinedTextField(
                                value = geminiBase,
                                onValueChange = { geminiBase = it.trim() },
                                label = { Text("Base URL (optional)") },
                                placeholder = {
                                    Text(GeminiClient.DEFAULT_BASE)
                                },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )

                            Text(
                                "Base URL khali chhodo = seedha Google Gemini. " +
                                    "Helium/proxy gateway use karte ho to uska https base URL yahan daal do.",
                                color = Muted,
                                fontSize = 12.sp
                            )

                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement =
                                    Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Fast AI (streaming)")
                                Switch(
                                    checked = aiEnabled,
                                    onCheckedChange = {
                                        aiEnabled = it
                                        preferences.edit()
                                            .putBoolean("ai_enabled", it)
                                            .apply()
                                    }
                                )
                            }

                            Button(
                                onClick = {
                                    preferences.edit()
                                        .putString("gemini_key", geminiKey.trim())
                                        .putString("gemini_base", geminiBase.trim())
                                        .putString("gemini_model", geminiModel)
                                        .apply()
                                    aiMessage =
                                        "Testing… (404 aaye to best model auto-dhoondhega)"
                                    lifecycleScope.launch {
                                        aiMessage =
                                            withContext(Dispatchers.IO) {
                                                brain.testConnection()
                                            }
                                        // Auto-detected model prefs me save
                                        // hua hoga — naam UI me refresh karo
                                        geminiModel = brain.aiModel()
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Save & Test Gemini")
                            }

                            if (aiMessage.isNotBlank()) {
                                Text(
                                    aiMessage,
                                    color = if (aiMessage.startsWith("Connected")) {
                                        Mint
                                    } else {
                                        Muted
                                    }
                                )
                            }

                            Text(
                                "Key sirf is phone me save hoti hai, repo/GitHub me kabhi nahi jaati. " +
                                    "429 quota ya puraana model (404) ho to AURA " +
                                        "key ke available models me se sabse tez auto-chun lega.",
                                color = Muted,
                                fontSize = 12.sp
                            )
                        }
                    }

                    item {
                        Panel {
                            Text("SHIZUKU", color = Cyan)

                    Text(info.shizuku)

                    Button(
                        onClick = {
                            message = runCatching {
                                if (!Shizuku.pingBinder()) {
                                    "Start Shizuku first."
                                } else if (
                                    Shizuku.checkSelfPermission() ==
                                    PackageManager.PERMISSION_GRANTED
                                ) {
                                    "Shizuku already authorized."
                                } else {
                                    Shizuku.requestPermission(101)
                                    "Permission requested."
                                }
                            }.getOrElse {
                                "Shizuku unavailable."
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Connect Shizuku")
                    }

                    OutlinedButton(
                        onClick = { refresh++ },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Refresh connection")
                    }

                    Text(
                        "This build checks connection and identity only.",
                        color = Muted
                    )

                    if (message.isNotBlank()) {
                        Text(message, color = Mint)
                    }
                }
            }

            item {
                Panel {
                    Text("DEVICE", color = Cyan)

                    Metric("Model", Build.MODEL)
                    Metric("Android", Build.VERSION.RELEASE)
                    Metric("Thermal", info.thermal)
                    Metric(
                        "Battery temperature",
                        info.temperature
                    )

                            Metric(
                                "Charging",
                                if (info.charging) "Yes" else "No"
                            )

                            Metric(
                                "Usage access",
                                if (hasUsageAccess(this@MainActivity)) {
                                    "On"
                                } else {
                                    "Off"
                                }
                            )

                            Text(
                                "Usage access ON ho to AURA bata payega " +
                                    "kaunsi app phone garam kar rahi hai.",
                                color = Muted,
                                fontSize = 12.sp
                            )

                            Row(
                                horizontalArrangement =
                                    Arrangement.spacedBy(10.dp)
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        command =
                                            "Phone garam hai, cool karo"
                                        tab = 0
                                        runCommand()
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Cool-down plan")
                                }

                                OutlinedButton(
                                    onClick = {
                                        SettingsNavigator.open(
                                            this@MainActivity,
                                            "devicecare"
                                        )
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Device Care")
                                }
                            }

                            OutlinedButton(
                                onClick = {
                                    SettingsNavigator.open(
                                        this@MainActivity,
                                        "usage"
                                    )
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Usage access settings kholo")
                            }
                        }
                    }

            item {
                Panel {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement =
                            Arrangement.SpaceBetween,
                        verticalAlignment =
                            Alignment.CenterVertically
                    ) {
                        Text("Voice responses")

                        Switch(
                            checked = voice,
                            onCheckedChange = {
                                voice = it
                                preferences.edit()
                                    .putBoolean("voice", it)
                                    .apply()

                                if (!it) {
                                    tts?.stop()
                                }
                            }
                        )
                    }

                    Text(
                        "Speech recognition prefers offline mode. " +
                            "The installed speech provider decides " +
                            "whether offline recognition is available.",
                        color = Muted
                    )
                }
            }

            item {
                Panel {
                    Text("APPLICATIONS", color = Cyan)

                    Button(
                        onClick = {
                            showApps = !showApps
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            if (showApps) {
                                "Hide applications"
                            } else {
                                "Show launchable applications"
                            }
                        )
                    }

                    if (showApps) {
                        Text(
                            "${applications.size} launcher apps visible.",
                            color = Muted
                        )
                    }
                }
            }

            if (showApps) {
                items(
                    items = applications,
                    key = { it.packageName }
                ) { app ->
                    Panel {
                        Text(app.label)

                        Text(
                            app.packageName,
                            color = Muted,
                            fontSize = 12.sp
                        )

                        TextButton(
                            onClick = {
                                lifecycleScope.launch {
                                    message = withContext(Dispatchers.IO) {
                                        agent.openApp(app.label)
                                    }
                                }
                            }
                        ) {
                            Text("Open")
                        }
                    }
                }
            }

            item {
                Text(
                            "AURA 1.1 Fast • Local engine + Gemini streaming (optional)",
                    color = Muted,
                    fontSize = 13.sp
                )
            }
        }
    }
}
