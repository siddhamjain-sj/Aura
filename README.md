# AURA 2.0 — JARVIS-style personal assistant for Android

AURA is a private, fast Android assistant that listens, talks and controls your
phone. Ask it for something and it **starts talking immediately** — acknowledging
your request, narrating each action as it happens, streaming answers live
sentence-by-sentence (like Sky / ChatGPT voice mode), and allowing you to
interrupt it mid-sentence.

It runs two brains:

| Brain | What it does | Needs internet? |
| --- | --- | --- |
| **Local engine** | Understands English + Hinglish and drives 20+ device tools, notes, timers, apps, calculator, storage scan | No |
| **Cloud brain** *(optional)* | Streams answers from any OpenAI-compatible API (OpenAI, Groq, Gemini, OpenRouter) with function-calling tools and reasoning display | Yes |

## Highlights

- **Streaming voice runtime** — instant acknowledgement, live captions, TTS
  starts on the first sentence while the rest is still streaming.
- **Agentic tool loop** — in cloud mode the model calls tools such as
  `open_app`, `set_torch`, `set_volume`, `play_media`, `navigate`, `add_note`,
  `call_contact`, `send_sms`, `compose_email`, `set_alarm`, `set_timer`,
  `calculate`, `scan_videos` and more, with each step narrated aloud.
- **Barge-in** — tap **Stop** (or say another command with hands-free mode) to
  cut AURA off instantly.
- **Hands-free conversation** — continuous self-healing speech recognition with
  partial results and an optional "Aura" wake word.
- **Reactive orb UI** — animated orb that changes colour by phase
  (listening / thinking / acting / speaking), live transcript, reasoning panel.
- **Bring your own key** — configure provider, base URL, key and model in the
  **Brain** tab; keys stay on-device. A one-tap "Test connection" checks setup.
- **Private by default** — nothing leaves the phone unless you connect a cloud
  brain. Notes and shortcuts are stored locally.
- **Existing tools kept** — duplicate-video storage scan (read-only), autopilot
  background checks, Shizuku status, permissions.

## Project layout

```
app/src/main/java/dev/aura/assistant/
  MainActivity.kt   Compose UI, orb, conversation, Brain/Storage/Memory/System tabs
  Session.kt        One conversational turn: streaming, TTS, tool loop, barge-in
  LlmClient.kt      OpenAI-compatible SSE streaming client with tool calls
  LocalBrain.kt     Offline English + Hinglish intent engine
  Agent.kt          Tool implementations (device control, apps, notes, comms…)
  Voice.kt          Speaker (queued TTS) and Listener (self-healing recognizer)
  Streaming.kt      Sentence streamer + tool narration
  Models.kt         Shared data models and speech matching helpers
  Json.kt           Dependency-free JSON parser/serializer
  Calc.kt           Safe arithmetic evaluator
  Device.kt         Device status helpers
  StorageEngine.kt  Duplicate-video engine and background worker
  Theme.kt          Colours
tools/logic-test/   Desktop JVM tests for the Android-free logic
.github/workflows/  CI: logic tests + APK build
```

## Voice commands (work offline)

- `Aura, phone check karo` / `phone status` / `battery`
- `torch on` / `torch band karo`
- `volume 40` / `volume up` / `mute`
- `pause music` / `next song` / `previous song` / `play <song> on Spotify`
- `WhatsApp kholo` / `open Calculator`
- `timer 5 minutes` / `alarm 7:30` / `alarm 7:30 am`
- `Note: buy milk` / `notes dikhao` / `yaad rakho kal meeting hai`
- `call mom` / `call 9876543210` / `message 9876543210 saying hello`
- `navigate to airport` / `airport kahan hai`
- `search best phones 2026` / `youtube relaxing music`
- `scan storage` / `safai karo`
- `calculate 12% of 500`
- `volume 50 aur torch on` (multi-step)
- `hello`, `who are you`, `what can you do`

Teach your own phrases in the **Memory** tab; they are matched before any other
intent.

## Connecting a cloud brain (optional)

1. Open the **Brain** tab and pick a preset (OpenAI, Groq, Gemini, OpenRouter).
2. Paste your API key and optionally change the model.
3. Tap **Save & connect**, then **Test connection**.

The client speaks the standard OpenAI chat-completions streaming protocol
(`/v1/chat/completions`, `stream: true`, SSE deltas) with function/tool calling.
Responses from models that return plain JSON instead of SSE are also handled.

## Build

CI (`.github/workflows/build.yml`) runs on push to `main` and `arena/**` and on
manual dispatch. It has two jobs:

- **logic-tests** — compiles the Android-free Kotlin sources with `kotlinc` and
  runs `tools/logic-test/run.sh` (JSON, calculator, sentence streaming,
  Hinglish intent engine).
- **build** — builds `app-debug.apk` with Gradle 8.11.1 / Android SDK 36 and
  uploads it as the `AURA-2.0-Jarvis-APK` artifact.

To run the logic tests locally you need a JDK + `kotlinc`:

```bash
./tools/logic-test/run.sh
```
