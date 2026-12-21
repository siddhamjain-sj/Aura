package dev.aura.assistant

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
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

private data class Entry(
    val id: Long,
    val role: String,
    val text: String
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
    private lateinit var speaker: Speaker
    private lateinit var listener: Listener
    private lateinit var session: Session

    private val main = Handler(Looper.getMainLooper())

    private var answer by mutableStateOf(
        "Ready when you are. Tap the orb or say something."
    )
    private var entries by mutableStateOf<List<Entry>>(emptyList())
    private var activeEntryId by mutableLongStateOf(-1L)
    private var phase by mutableStateOf(Phase.Idle)
    private var listeningActive by mutableStateOf(false)
    private var liveText by mutableStateOf("")
    private var reasoning by mutableStateOf("")
    private var pendingPermission by mutableStateOf<String?>(null)

    private var command by mutableStateOf("")
    private var tab by mutableIntStateOf(0)
    private var refresh by mutableIntStateOf(0)

    private var nextEntryId = 1L
    private var lastAssistantText = ""
    private var suppressListening = false
    private val history = mutableListOf<ChatMessage>()

    private val settings by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private val brainPrefs by lazy { getSharedPreferences("brain", MODE_PRIVATE) }

    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { _, _ ->
            runOnUiThread { refresh++ }
        }

    private val permissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        refresh++
        if (grants.values.any { it } && pendingPermission != null) {
            pendingPermission = null
        }
    }

    private val microphonePermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            if (phase == Phase.Idle) listener.start()
            if (settings.getBoolean("hands_free", false)) maybeResumeListening()
        } else {
            answer = "Microphone permission is needed for voice input."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (savedInstanceState != null) {
            command = savedInstanceState.getString("command", "")
            tab = savedInstanceState.getInt("tab", 0)
        }

        agent = Agent(applicationContext)
        speaker = Speaker(applicationContext)
        speaker.enabled = settings.getBoolean("voice", true)
        speaker.setRate(settings.getFloat("rate", 1.05f))

        listener = Listener(applicationContext)
        listener.onPartial = { text ->
            liveText = text
        }
        listener.onFinal = { text ->
            liveText = ""
            handleHeard(text)
        }
        listener.onError = { message ->
            liveText = ""
            listeningActive = false
            if (phase == Phase.Idle) {
                answer = message
            }
        }
        listener.onActive = { active ->
            listeningActive = active
        }

        runCatching {
            Shizuku.addRequestPermissionResultListener(
                shizukuPermissionListener
            )
        }

        session = Session(agent, speaker, object : Session.Callbacks {
            override fun onAnswer(text: String) {
                answer = text
                if (activeEntryId == -1L) {
                    val id = nextEntryId++
                    activeEntryId = id
                    entries = entries + Entry(id, "assistant", text)
                } else {
                    val id = activeEntryId
                    entries = entries.map {
                        if (it.id == id) it.copy(text = text) else it
                    }
                }
            }

            override fun onReasoning(delta: String) {
                reasoning = (reasoning + delta).takeLast(1500)
            }

            override fun onStep(text: String) {
                entries = entries + Entry(nextEntryId++, "action", text)
            }

            override fun onPhase(updated: Phase) {
                phase = updated
                maybeResumeListening()
            }

            override fun onDone(results: List<ToolResult>) {
                activeEntryId = -1L
                val finalAnswer = (entries.lastOrNull { it.role == "assistant" }?.text ?: answer)
                if (finalAnswer.isNotBlank()) {
                    lastAssistantText = finalAnswer
                }
                val last = history.lastOrNull()
                if (finalAnswer.isNotBlank() &&
                    (last == null || last.role != "assistant" || last.content != finalAnswer.take(1200))
                ) {
                    history += ChatMessage("assistant", finalAnswer.take(1200))
                    while (history.size > 24) history.removeAt(0)
                }

                val permission = results.firstNotNullOfOrNull { it.needsPermission }
                if (permission != null) {
                    pendingPermission = permission
                }

                if (results.any { it.triggersScan }) {
                    tab = 1
                    startScan()
                }

                maybeResumeListening()
            }
        })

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

        if (settings.getBoolean("hands_free", false)) {
            maybeResumeListening()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("command", command)
        outState.putInt("tab", tab)
    }

    override fun onResume() {
        super.onResume()
        refresh++
        if (settings.getBoolean("hands_free", false)) {
            maybeResumeListening()
        }
    }

    override fun onPause() {
        super.onPause()
        listener.stop()
        session.cancel()
    }

    override fun onDestroy() {
        runCatching {
            Shizuku.removeRequestPermissionResultListener(
                shizukuPermissionListener
            )
        }
        listener.release()
        session.close()
        super.onDestroy()
    }

    private fun maybeResumeListening() {
        if (suppressListening) return
        if (phase == Phase.Idle &&
            settings.getBoolean("hands_free", false) &&
            !isFinishing
        ) {
            main.postDelayed({
                if (phase == Phase.Idle &&
                    settings.getBoolean("hands_free", false) &&
                    !isFinishing &&
                    hasPermission(this, Manifest.permission.RECORD_AUDIO)
                ) {
                    listener.start()
                }
            }, 350)
        }
    }

    private fun handleHeard(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return

        if (phase != Phase.Idle) return

        // Ignore our own voice bleeding back into the microphone.
        if (lastAssistantText.isNotBlank() &&
            similarSpeech(clean, lastAssistantText)
        ) {
            maybeResumeListening()
            return
        }

        if (settings.getBoolean("wake_word", false) &&
            !LocalBrain.hasWakeWord(clean)
        ) {
            maybeResumeListening()
            return
        }

        submit(clean)
    }

    private fun startListening() {
        suppressListening = false
        if (!hasPermission(this, Manifest.permission.RECORD_AUDIO)) {
            microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        speaker.enabled = settings.getBoolean("voice", true)
        listener.start()
    }

    private fun currentConfig(): LlmConfig {
        val enabled = brainPrefs.getBoolean("enabled", false)
        val locale = java.util.Locale.getDefault().toLanguageTag()
        return LlmConfig(
            enabled = enabled,
            baseUrl = brainPrefs.getString("base_url", "https://api.openai.com/v1") ?: "",
            apiKey = brainPrefs.getString("api_key", "") ?: "",
            model = brainPrefs.getString("model", "gpt-4o-mini") ?: "gpt-4o-mini",
            locale = locale,
            verbose = brainPrefs.getBoolean("verbose", false),
            history = history.toList()
        )
    }

    private fun submit(rawInput: String) {
        val input = rawInput.trim()
        if (input.isEmpty()) return

        suppressListening = false
        listener.stop()
        liveText = ""
        speaker.enabled = settings.getBoolean("voice", true)
        speaker.setRate(settings.getFloat("rate", 1.05f))

        entries = entries + Entry(nextEntryId++, "user", input)
        activeEntryId = -1L
        reasoning = ""
        history += ChatMessage("user", input.take(500))
        while (history.size > 24) history.removeAt(0)

        session.run(input, currentConfig())
    }

    private fun runCommand() {
        val text = command.trim()
        if (text.isEmpty()) return
        command = ""
        submit(text)
    }

    private fun stopEverything() {
        suppressListening = true
        session.cancel()
        listener.stop()
        liveText = ""
        activeEntryId = -1L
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
                arrayOf(Manifest.permission.READ_MEDIA_VIDEO)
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
                val result = StorageEngine.scan(appContext) { update ->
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

                if (speaker.enabled) {
                    val summary = if (result.groups.isEmpty()) {
                        "Scan finished. No duplicate videos found."
                    } else {
                        "Scan finished. I found ${result.groups.size} duplicate groups, " +
                            "about ${gb(result.potential)} of extra copies."
                    }
                    entries = entries + Entry(nextEntryId++, "assistant", summary)
                    speaker.speak(summary)
                }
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

    private fun requestPermission(permission: String) {
        if (permission == Settings.ACTION_MANAGE_WRITE_SETTINGS ||
            permission == Manifest.permission.WRITE_SETTINGS
        ) {
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_WRITE_SETTINGS,
                        Uri.parse("package:$packageName")
                    )
                )
            }
            pendingPermission = null
            return
        }

        permissions.launch(arrayOf(permission))
    }

    // ---------- UI ----------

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
                    )
                ) {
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
                        "Brain",
                        "Memory",
                        "System"
                    ).forEachIndexed { index, label ->
                        NavigationBarItem(
                            selected = tab == index,
                            onClick = { tab = index },
                            icon = {
                                Text(
                                    listOf(
                                        "◉", "▤", "✦", "◇", "⚙"
                                    )[index],
                                    fontSize = 20.sp
                                )
                            },
                            label = {
                                Text(label, fontSize = 11.sp)
                            }
                        )
                    }
                }
            }
        ) { padding ->
            Box(
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 16.dp)
            ) {
                when (tab) {
                    0 -> Assistant(info)
                    1 -> Storage(info)
                    2 -> Brain()
                    3 -> Memory()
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
    private fun Orb(
        phase: Phase,
        listening: Boolean,
        modifier: Modifier = Modifier
    ) {
        val transition = rememberInfiniteTransition(label = "orb")
        val pulse by transition.animateFloat(
            initialValue = 0.94f,
            targetValue = 1.06f,
            animationSpec = infiniteRepeatable(
                animation = tween(1400, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "pulse"
        )
        val spin by transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(9000, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "spin"
        )

        val primary = when {
            listening -> Mint
            phase == Phase.Thinking -> Violet
            phase == Phase.Acting -> Mint
            phase == Phase.Speaking -> Cyan
            else -> Cyan
        }
        val secondary = if (phase == Phase.Thinking) Cyan else Violet
        val speaking = phase == Phase.Speaking || phase == Phase.Acting

        Box(
            modifier = modifier
                .fillMaxWidth()
                .height(186.dp),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .size(186.dp)
                    .graphicsLayer {
                        scaleX = if (speaking || listening) pulse else 0.97f
                        scaleY = if (speaking || listening) pulse else 0.97f
                    },
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val center = this.center
                    val radius = size.minDimension / 2f

                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                primary.copy(alpha = 0.42f),
                                secondary.copy(alpha = 0.18f),
                                Color.Transparent
                            ),
                            center = center,
                            radius = radius
                        ),
                        radius = radius,
                        center = center
                    )

                    val ringInset = 22.dp.toPx()
                    drawArc(
                        color = primary.copy(alpha = 0.9f),
                        startAngle = spin,
                        sweepAngle = 116f,
                        useCenter = false,
                        topLeft = Offset(ringInset, ringInset),
                        size = Size(
                            size.width - ringInset * 2,
                            size.height - ringInset * 2
                        ),
                        style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
                    )

                    val secondInset = 36.dp.toPx()
                    drawArc(
                        color = secondary.copy(alpha = 0.55f),
                        startAngle = -spin * 1.35f,
                        sweepAngle = 72f,
                        useCenter = false,
                        topLeft = Offset(secondInset, secondInset),
                        size = Size(
                            size.width - secondInset * 2,
                            size.height - secondInset * 2
                        ),
                        style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
                    )
                }

                Box(
                    modifier = Modifier
                        .size(84.dp)
                        .background(
                            Brush.linearGradient(listOf(primary, secondary)),
                            CircleShape
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        if (listening) "●" else "A",
                        fontSize = if (listening) 26.sp else 38.sp,
                        fontWeight = FontWeight.Bold,
                        color = Background
                    )
                }
            }
        }
    }

    private fun statusLine(): String {
        return when {
            listeningActive && liveText.isNotBlank() -> "Listening: $liveText"
            listeningActive -> "Listening…"
            phase == Phase.Thinking -> "Thinking…"
            phase == Phase.Acting -> "Acting on your phone…"
            phase == Phase.Speaking -> "Speaking…"
            else -> "Ready • tap the orb to speak"
        }
    }

    @Composable
    private fun Assistant(info: DeviceInfo) {
        val listState = rememberLazyListState()

        LaunchedEffect(entries.size, phase) {
            if (entries.isNotEmpty()) {
                val total = listState.layoutInfo.totalItemsCount
                if (total > 0) {
                    runCatching {
                        val target = (total - 4).coerceIn(0, total - 1)
                        listState.animateScrollToItem(target)
                    }
                }
            }
        }

        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(top = 16.dp, bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(13.dp)
        ) {
            item {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column {
                        Text(
                            "A U R A",
                            fontSize = 25.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            "PERSONAL AI ASSISTANT",
                            color = Muted,
                            fontSize = 11.sp,
                            letterSpacing = 1.5.sp
                        )
                    }

                    val brainOn = brainPrefs.getBoolean("enabled", false)
                    Text(
                        if (brainOn) "AI • ${phase.name}" else "LOCAL • ${phase.name}",
                        color = if (brainOn) Mint else Muted,
                        fontSize = 12.sp
                    )
                }
            }

            item {
                Orb(phase = phase, listening = listeningActive)
            }

            item {
                Text(
                    statusLine(),
                    color = if (listeningActive) Mint else Muted,
                    fontSize = 14.sp,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
            }

            item {
                Panel {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = {
                                if (listeningActive) {
                                    listener.stop()
                                } else {
                                    startListening()
                                }
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Text(
                                if (listeningActive) "Stop listening" else "Tap to speak"
                            )
                        }

                        OutlinedButton(
                            onClick = { stopEverything() },
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            Text("Stop")
                        }
                    }

                    val pending = pendingPermission
                    if (pending != null) {
                        Text(
                            if (pending == Manifest.permission.READ_CONTACTS) {
                                "Contacts access lets AURA find and call people by name."
                            } else {
                                "AURA needs permission: $pending"
                            },
                            color = Violet
                        )
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                onClick = { requestPermission(pending) },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Allow")
                            }
                            OutlinedButton(
                                onClick = { pendingPermission = null },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Not now")
                            }
                        }
                    }
                }
            }

            if (entries.isNotEmpty()) {
                item {
                    Panel {
                        Text(
                            "CONVERSATION",
                            color = Cyan,
                            fontSize = 12.sp
                        )

                        if (entries.size <= 40) {
                            entries.forEach { entry ->
                                EntryRow(entry)
                            }
                        } else {
                            entries.takeLast(40).forEach { entry ->
                                EntryRow(entry)
                            }
                        }
                    }
                }
            } else {
                item {
                    Panel {
                        Text(
                            "ASSISTANT",
                            color = Cyan,
                            fontSize = 12.sp
                        )

                        Text(
                            answer,
                            fontSize = 17.sp,
                            lineHeight = 25.sp
                        )
                    }
                }
            }

            if (reasoning.isNotBlank()) {
                item {
                    Panel {
                        Text("THINKING", color = Violet, fontSize = 12.sp)
                        Text(
                            reasoning,
                            color = Muted,
                            fontSize = 13.sp,
                            lineHeight = 19.sp
                        )
                    }
                }
            }

            item {
                Panel {
                    OutlinedTextField(
                        value = command,
                        onValueChange = {
                            command = it.take(400)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = {
                            Text("Ask AURA anything…")
                        },
                        maxLines = 4,
                        shape = RoundedCornerShape(16.dp),
                        keyboardOptions = KeyboardOptions(
                            imeAction = ImeAction.Send
                        ),
                        keyboardActions = KeyboardActions(
                            onSend = { runCommand() }
                        )
                    )

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement =
                            Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                if (listeningActive) {
                                    listener.stop()
                                } else {
                                    startListening()
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Speak")
                        }

                        Button(
                            onClick = { runCommand() },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Send")
                        }
                    }
                }
            }

            item {
                Panel {
                    Text("Try saying", color = Violet)

                    listOf(
                        "Aura, phone check karo",
                        "Torch on",
                        "Volume 40",
                        "WhatsApp kholo",
                        "Play relaxing music on Spotify",
                        "Note: buy milk",
                        "Timer 5 minutes",
                        "Scan storage"
                    ).forEach { example ->
                        TextButton(
                            onClick = {
                                submit(example)
                            }
                        ) {
                            Text(example)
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

                    Metric("Storage free", gb(info.free), Mint)
                    Metric(
                        "Battery",
                        if (info.battery >= 0) "${info.battery}%" else "Unknown"
                    )
                    Metric("Battery temperature", info.temperature)
                    Metric("Thermal state", info.thermal)

                    Button(
                        onClick = { refresh++ },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Refresh readings")
                    }
                }
            }
        }
    }

    @Composable
    private fun EntryRow(entry: Entry) {
        when (entry.role) {
            "user" -> Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                Text(
                    entry.text,
                    color = Color.White,
                    fontSize = 15.sp,
                    lineHeight = 21.sp,
                    modifier = Modifier
                        .background(
                            PanelHigh,
                            RoundedCornerShape(16.dp)
                        )
                        .padding(horizontal = 13.dp, vertical = 9.dp)
                        .widthIn(max = 300.dp)
                )
            }

            "action" -> Text(
                "› ${entry.text}",
                color = Mint,
                fontSize = 13.sp
            )

            else -> Text(
                entry.text,
                color = Color.White,
                fontSize = 16.sp,
                lineHeight = 23.sp
            )
        }
    }

    @Composable
    private fun Brain() {
        val prefs = brainPrefs
        var enabled by remember {
            mutableStateOf(prefs.getBoolean("enabled", false))
        }
        var baseUrl by remember {
            mutableStateOf(
                prefs.getString("base_url", "https://api.openai.com/v1")
                    ?: "https://api.openai.com/v1"
            )
        }
        var apiKey by remember {
            mutableStateOf(prefs.getString("api_key", "") ?: "")
        }
        var model by remember {
            mutableStateOf(
                prefs.getString("model", "gpt-4o-mini") ?: "gpt-4o-mini"
            )
        }
        var verbose by remember {
            mutableStateOf(prefs.getBoolean("verbose", false))
        }
        var apiKeyHidden by remember { mutableStateOf(true) }
        var status by remember { mutableStateOf("") }
        var testing by remember { mutableStateOf(false) }

        val presets = listOf(
            Triple(
                "OpenAI",
                "https://api.openai.com/v1",
                "gpt-4o-mini"
            ),
            Triple(
                "Groq (free tier)",
                "https://api.groq.com/openai/v1",
                "llama-3.3-70b-versatile"
            ),
            Triple(
                "Gemini (free tier)",
                "https://generativelanguage.googleapis.com/v1beta/openai",
                "gemini-2.5-flash"
            ),
            Triple(
                "OpenRouter",
                "https://openrouter.ai/api/v1",
                "openai/gpt-4o-mini"
            )
        )

        LazyColumn(
            contentPadding = PaddingValues(vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(15.dp)
        ) {
            item {
                Heading(
                    "Brain",
                    "Connect a cloud AI for open-ended conversation"
                )
            }

            item {
                Panel {
                    Text("AI BRAIN", color = Cyan, fontSize = 12.sp)

                    Text(
                        if (enabled) {
                            "Connected. AURA streams answers and uses tools while it talks."
                        } else {
                            "Local engine active. Commands, control and memory work offline. Add a key for free-form questions and reasoning."
                        },
                        color = Muted
                    )

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Use cloud brain")
                        Switch(
                            checked = enabled,
                            onCheckedChange = { value ->
                                enabled = value
                                prefs.edit()
                                    .putBoolean("enabled", value)
                                    .putString("base_url", baseUrl.trim())
                                    .putString("api_key", apiKey.trim())
                                    .putString("model", model.trim())
                                    .apply()
                                status = if (value) {
                                    "Cloud brain enabled."
                                } else {
                                    "Using local engine."
                                }
                            }
                        )
                    }
                }
            }

            item {
                Panel {
                    Text("PROVIDER PRESETS", color = Violet, fontSize = 12.sp)

                    presets.forEach { (name, url, presetModel) ->
                        TextButton(
                            onClick = {
                                baseUrl = url
                                model = presetModel
                                status =
                                    "$name preset loaded. Paste your API key, then save."
                            }
                        ) {
                            Text(name)
                        }
                    }
                }
            }

            item {
                Panel {
                    OutlinedTextField(
                        value = baseUrl,
                        onValueChange = { baseUrl = it.take(300) },
                        label = { Text("Base URL") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp)
                    )

                    OutlinedTextField(
                        value = apiKey,
                        onValueChange = { apiKey = it.take(400) },
                        label = { Text("API key") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        visualTransformation = if (apiKeyHidden) {
                            PasswordVisualTransformation()
                        } else {
                            androidx.compose.ui.text.input.VisualTransformation.None
                        },
                        trailingIcon = {
                            TextButton(
                                onClick = { apiKeyHidden = !apiKeyHidden }
                            ) {
                                Text(
                                    if (apiKeyHidden) "Show" else "Hide",
                                    fontSize = 11.sp
                                )
                            }
                        }
                    )

                    OutlinedTextField(
                        value = model,
                        onValueChange = { model = it.take(120) },
                        label = { Text("Model") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp)
                    )

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Show reasoning (think longer)")
                        Switch(
                            checked = verbose,
                            onCheckedChange = { value ->
                                verbose = value
                                prefs.edit()
                                    .putBoolean("verbose", value)
                                    .apply()
                            }
                        )
                    }

                    Button(
                        onClick = {
                            enabled = true
                            prefs.edit()
                                .putBoolean("enabled", true)
                                .putString("base_url", baseUrl.trim())
                                .putString("api_key", apiKey.trim())
                                .putString("model", model.trim())
                                .putBoolean("verbose", verbose)
                                .apply()
                            status = "Saved. AURA will now stream from $model."
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Save & connect")
                    }

                    OutlinedButton(
                        onClick = {
                            if (testing) return@OutlinedButton
                            testing = true
                            status = "Testing…"
                            val probe = LlmConfig(
                                enabled = true,
                                baseUrl = baseUrl.trim(),
                                apiKey = apiKey.trim(),
                                model = model.trim(),
                                verbose = false,
                                history = emptyList()
                            )
                            lifecycleScope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    runCatching {
                                        val response = LlmClient.chat(
                                            config = probe,
                                            messages = listOf(
                                                ChatMessage(
                                                    "system",
                                                    "Reply with a short greeting."
                                                ),
                                                ChatMessage("user", "Hello AURA")
                                            ),
                                            tools = emptyList(),
                                            reasoningEffort = "low",
                                            onDelta = {},
                                            onReasoning = {}
                                        )
                                        response.content
                                    }
                                }
                                testing = false
                                status = result.fold(
                                    onSuccess = { content ->
                                        "Connected. Reply: ${content.ifBlank { "OK" }.take(90)}"
                                    },
                                    onFailure = { error ->
                                        "Connection failed: ${error.message?.take(120)}"
                                    }
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (testing) "Testing…" else "Test connection")
                    }

                    if (status.isNotBlank()) {
                        Text(status, color = Mint, fontSize = 13.sp)
                    }

                    Text(
                        "Keys are stored only on this device. Requests go directly from your phone to the provider you choose.",
                        color = Muted,
                        fontSize = 12.sp
                    )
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

        val settingsPrefs = getSharedPreferences(
            "settings",
            MODE_PRIVATE
        )

        var automatic by remember {
            mutableStateOf(
                settingsPrefs.getBoolean("autopilot", false)
            )
        }

        val scan = ScanState.report
        val lastTimestamp = remember(refresh, ScanState.version) {
            saved.getLong("last_scan", 0L)
        }
        val lastPotential = remember(refresh, ScanState.version) {
            saved.getLong("potential", 0L)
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

                                settingsPrefs.edit()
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

        var notes by remember {
            mutableStateOf(agent.notes())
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
                    "Notes and taught commands"
                )
            }

            item {
                Panel {
                    Text("NOTES", color = Cyan, fontSize = 12.sp)

                    if (notes.isEmpty()) {
                        Text(
                            "Nothing yet. Say \"Note: buy milk\" and AURA saves it here.",
                            color = Muted
                        )
                    } else {
                        notes.forEach { note ->
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement =
                                    Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    note,
                                    modifier = Modifier.weight(1f)
                                )

                                TextButton(
                                    onClick = {
                                        agent.deleteNote(note)
                                        notes = agent.notes()
                                    }
                                ) {
                                    Text("Done")
                                }
                            }
                        }
                    }
                }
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
                            Text("Volume 35; Open WhatsApp")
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
                                tab = 0
                                submit(entry.first)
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
    private fun SystemPage(info: DeviceInfo) {
        val preferences = getSharedPreferences(
            "settings",
            MODE_PRIVATE
        )

        var voice by remember {
            mutableStateOf(preferences.getBoolean("voice", true))
        }
        var handsFree by remember {
            mutableStateOf(preferences.getBoolean("hands_free", false))
        }
        var wakeWord by remember {
            mutableStateOf(preferences.getBoolean("wake_word", false))
        }
        var rate by remember {
            mutableStateOf(preferences.getFloat("rate", 1.05f))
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
                    "Voice, permissions, integrations and device status"
                )
            }

            item {
                Panel {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Voice responses")
                        Switch(
                            checked = voice,
                            onCheckedChange = {
                                voice = it
                                speaker.enabled = it
                                preferences.edit()
                                    .putBoolean("voice", it)
                                    .apply()
                                if (!it) speaker.stop()
                            }
                        )
                    }

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Hands-free conversation")
                        Switch(
                            checked = handsFree,
                            onCheckedChange = {
                                handsFree = it
                                preferences.edit()
                                    .putBoolean("hands_free", it)
                                    .apply()
                                if (it) {
                                    maybeResumeListening()
                                } else {
                                    listener.stop()
                                }
                            }
                        )
                    }

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Require wake word \"Aura\"")
                        Switch(
                            checked = wakeWord,
                            onCheckedChange = {
                                wakeWord = it
                                preferences.edit()
                                    .putBoolean("wake_word", it)
                                    .apply()
                            }
                        )
                    }

                    Text(
                        "Speech speed ${String.format(java.util.Locale.US, "%.2f", rate)}x",
                        color = Muted
                    )
                    Slider(
                        value = rate,
                        onValueChange = {
                            rate = it
                            speaker.setRate(it)
                        },
                        onValueChangeFinished = {
                            preferences.edit()
                                .putFloat("rate", rate)
                                .apply()
                        },
                        valueRange = 0.7f..1.5f
                    )

                    Text(
                        "Hands-free keeps the microphone open between turns. " +
                            "Recognition prefers offline mode; the installed speech provider decides availability.",
                        color = Muted,
                        fontSize = 13.sp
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
                    "AURA 2.0 • Streaming assistant • Local + cloud brain",
                    color = Muted,
                    fontSize = 13.sp
                )
            }
        }
    }
}
