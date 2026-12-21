import dev.aura.assistant.*
import java.io.File

/**
 * Desktop harness that exercises AURA's pure-Kotlin logic (JSON, calculator,
 * streaming sentence splitter, local NLU) without Android. Run with:
 *   kotlinc <repo>/tools/logic-test/LogicTest.kt <sources...> -include-runtime -d test.jar
 *   java -cp test.jar LogicTestKt
 */

private var failures = 0
private var checks = 0

private fun check(name: String, condition: Boolean, detail: String = "") {
    checks++
    if (!condition) {
        failures++
        println("FAIL: $name ${if (detail.isNotEmpty()) "→ $detail" else ""}")
    }
}

private fun checkEq(name: String, actual: Any?, expected: Any?) {
    check(name, actual == expected, "expected <$expected> got <$actual>")
}

private fun jsonRoundTrip() {
    val input = """{"a":1,"b":"two","c":[true,false,null,3.5,-2],"d":{"e":"x\ny"},"u":"\u0915"}"""
    val parsed = Json.parse(input)
    check("json parses object", parsed is Map<*, *>)
    val map = parsed as Map<*, *>
    checkEq("json number int", (map["a"] as Number).toInt(), 1)
    checkEq("json string", map["b"], "two")
    val list = map["c"] as List<*>
    checkEq("json array bool", list[0], true)
    checkEq("json array null", list[2], null)
    check("json array double", (list[3] as Number).toDouble() == 3.5)
    check("json array negative", (list[4] as Number).toInt() == -2)
    checkEq("json nested newline", (map["d"] as Map<*, *>)["e"], "x\ny")
    checkEq("json unicode escape", map["u"], "\u0915")

    val out = Json.stringify(map)
    val reparsed = Json.parse(out) as Map<*, *>
    checkEq("json round trip b", reparsed["b"], "two")
    checkEq("json round trip size", reparsed.size, map.size)

    val tricky = Json.stringify(Json.obj("q" to "he said \"hi\"\\n\nline"))
    val trickyBack = Json.parse(tricky) as Map<*, *>
    checkEq("json escapes round trip", trickyBack["q"], "he said \"hi\"\\n\nline")

    check("json invalid returns null-ish", Json.parse("not json") == null)
    check("json empty string", Json.parse("").let { it == null })
    check("json broken object", Json.parse("{\"a\":}") == null)
    check("json truncated array", Json.parse("[1,2,") == null)
    check("json bare literal", Json.parse("true") == true)
    check("json string value", Json.parse("\"hello\"") == "hello")

    val numbers = Json.stringify(Json.obj("d" to 2.5, "i" to 3L, "n" to Double.NaN))
    val numbersBack = Json.parse(numbers) as Map<*, *>
    check("json float", (numbersBack["d"] as Number).toDouble() == 2.5)
    check("json long", (numbersBack["i"] as Number).toLong() == 3L)
}

private fun calcTests() {
    fun eval(s: String) = Calc.evaluate(s)?.let { Calc.format(it) }
    checkEq("calc plus", eval("what is 2+3"), "5")
    checkEq("calc precedence", eval("calculate 2+3*4"), "14")
    checkEq("calc parens", eval("(2+3)*4"), "20")
    checkEq("calc percent of", eval("15% of 200"), "30")
    checkEq("calc decimal", eval("2.5 * 4"), "10")
    checkEq("calc divide", eval("10 / 4"), "2.5")
    checkEq("calc word ops", eval("12 plus 8"), "20")
    checkEq("calc power", eval("2^10"), "1024")
    checkEq("calc negative", eval("-5 + 8"), "3")
    checkEq("calc percent of kitna", eval("what is 10 percent of 50"), "5")
    checkEq("calc unparseable", eval("hello"), null)
    checkEq("calc div by zero", eval("1/0"), null)
    checkEq("calc empty", eval(""), null)
}

private fun sentenceTests() {
    val spoken = mutableListOf<String>()
    val stream = SentenceStream { spoken.add(it) }
    stream.feed("On it. Opening ")
    checkEq("sentence emitted early", spoken, listOf("On it."))
    stream.feed("WhatsApp now!")
    checkEq("sentence completes on punctuation", spoken, listOf("On it.", "Opening WhatsApp now!"))
    stream.feed(" How are ")
    stream.feed("you?")
    stream.finish()
    checkEq("sentence split", spoken, listOf("On it.", "Opening WhatsApp now!", "How are you?"))

    val noPunct = mutableListOf<String>()
    val long = SentenceStream { noPunct.add(it) }
    long.feed("x".repeat(230))
    checkEq("sentence overflow chunk", noPunct.size, 1)
    long.finish()
    check("sentence overflow drained", noPunct.size <= 2)
}

private fun similarTests() {
    check("similar exact", similarSpeech("Torch on.", "torch on"))
    check("similar contains", similarSpeech("Opening WhatsApp now.", "Opening WhatsApp."))
    check("similar different", !similarSpeech("Torch off.", "Torch on."))
    check("similar blank", !similarSpeech("", "hello"))
}

private fun argTests() {
    val args = parseToolArguments("""{"app":"WhatsApp","on":true,"percent":40}""")
    checkEq("args app", args["app"], "WhatsApp")
    checkEq("args on", args["on"], true)
    check("args percent", (args["percent"] as Number).toInt() == 40)
    check("args invalid", parseToolArguments("not-json").isEmpty())
    check("args blank", parseToolArguments("").isEmpty())
    val described = Narrator.describe("open_app", args)
    checkEq("narrator open_app", described, "Opening WhatsApp.")
    checkEq("narrator torch", Narrator.describe("set_torch", mapOf("on" to false)), "Switching the flashlight off.")
    checkEq(
        "narrator alarm",
        Narrator.describe("set_alarm", mapOf("hour" to 7, "minute" to 5)),
        "Setting an alarm for 07:05."
    )
}

private fun localBrainTests(agent: Agent) {
    fun plan(input: String) = LocalBrain.plan(input, agent)
    fun firstTool(input: String): String? = plan(input)?.steps?.firstOrNull()?.call?.name
    fun firstArgs(input: String) = plan(input)?.steps?.firstOrNull()?.call?.arguments

    checkEq("lb greet has reply", plan("hello")?.steps?.isEmpty(), true)
    check("lb greet reply", plan("hello")?.reply?.isNotBlank() == true)
    checkEq("lb status", firstTool("Aura, phone check karo"), "device_status")
    checkEq("lb torch on", firstTool("torch on"), "set_torch")
    checkEq("lb torch off hinglish", firstTool("torch band karo"), "set_torch")
    checkEq("lb volume", firstTool("volume 40"), "set_volume")
    check("lb volume arg", firstArgs("volume 40")?.contains("40") == true)
    checkEq("lb volume up", firstTool("volume up"), "set_volume")
    checkEq("lb timer", firstTool("timer 5 minutes"), "set_timer")
    check("lb timer arg", firstArgs("timer 5 minutes")?.contains("5") == true)
    checkEq("lb alarm", firstTool("alarm 7:30"), "set_alarm")
    checkEq("lb open app", firstTool("open WhatsApp"), "open_app")
    checkEq("lb open app hinglish", firstTool("whatsapp kholo"), "open_app")
    checkEq("lb youtube", firstTool("youtube relaxing music"), "search_youtube")
    checkEq("lb web search", firstTool("search best phones 2026"), "search_web")
    checkEq("lb note", firstTool("Note: buy milk"), "add_note")
    check("lb note text", firstArgs("Note: buy milk")?.contains("buy milk") == true)
    checkEq("lb list notes", firstTool("notes dikhao"), "list_notes")
    checkEq("lb list notes english", firstTool("show my notes"), "list_notes")
    checkEq("lb note hinglish", firstTool("yaad rakho kal meeting hai"), "add_note")
    check("lb note hinglish text", firstArgs("yaad rakho kal meeting hai")?.contains("kal meeting hai") == true)
    checkEq("lb play on app", firstTool("play shape of you on spotify"), "play_media")
    val appArgs = parseToolArguments(firstArgs("play shape of you on spotify") ?: "{}")
    checkEq("lb play on app name", appArgs["app"], "spotify")
    check("lb play on app song", (appArgs["query"] as? String)?.startsWith("shape of you") == true)
    checkEq("lb youtube play stays youtube", firstTool("play relaxing music on youtube"), "search_youtube")
    checkEq("lb call name", firstTool("call mom"), "call_contact")
    check("lb call number", firstArgs("call 9876543210")?.contains("9876543210") == true)
    checkEq("lb navigate", firstTool("navigate to airport"), "navigate")
    checkEq("lb kahan hai", firstTool("airport kahan hai"), "navigate")
    checkEq("lb settings", firstTool("wifi kholo"), "open_settings_panel")
    checkEq("lb brightness", firstTool("brightness 60"), "set_brightness")
    checkEq("lb play song", firstTool("play relaxing music"), "play_media")
    checkEq("lb play on spotify", firstTool("play relaxing music on Spotify"), "play_media")
    checkEq("lb pause", firstTool("pause music"), "media_control")
    checkEq("lb next", firstTool("next song"), "media_control")
    checkEq("lb camera", firstTool("camera kholo"), "open_camera")
    checkEq("lb scan", firstTool("scan storage"), "scan_videos")
    checkEq("lb calculate", firstTool("calculate 12% of 500"), "calculate")
    checkEq("lb sms", firstTool("message 9876543210 saying hello"), "send_sms")
    check("lb sms args", firstArgs("message 9876543210 saying hello")?.contains("hello") == true)
    checkEq("lb email", firstTool("email test@example.com about meeting"), "compose_email")
    checkEq("lb multi step", plan("volume 50 aur torch on")?.steps?.size, 2)
    checkEq("lb multi step semi", plan("torch on; volume 10")?.steps?.size, 2)
    check("lb unknown", plan("asdfghjkl qwertyuiop") == null)
    check("lb wake word", LocalBrain.hasWakeWord("Aura, do this"))
    check("lb wake word negative", !LocalBrain.hasWakeWord("do this"))
    checkEq("lb list apps", firstTool("installed apps list"), "list_apps")

    val playArgs = parseToolArguments(firstArgs("play relaxing music on Spotify") ?: "{}")
    checkEq("lb play app parsed", playArgs["app"], "Spotify")
    check("lb play query parsed", (playArgs["query"] as? String)?.contains("relaxing") == true)
}

fun main() {
    val repo = File(System.getProperty("user.dir"))
    println("Running AURA logic tests in $repo")

    jsonRoundTrip()
    calcTests()
    sentenceTests()
    similarTests()
    argTests()

    // LocalBrain needs an Agent; build a lightweight one through a fake Context.
    val agent = Agent(Context())
    localBrainTests(agent)

    println("$checks checks, $failures failures")
    if (failures > 0) {
        kotlin.system.exitProcess(1)
    }
}
