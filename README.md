# AURA — Fast Personal Device Assistant (Android)

AURA is a Samsung/Android assistant that answers **instantly on-device**
for everyday phone jobs and uses **fast streaming Gemini AI** only for
open questions. It is built to help with the three things users ask
most: *storage full hai*, *phone garam hai*, *phone slow hai*.

## Why was the AI slow/failing before — and what changed in 1.1

The old build had **no network/AI code at all**: no `INTERNET`
permission, no Gemini client — only exact-match offline commands, so
anything unexpected ended in "I could not match that command yet".

1.1 fixes speed at every layer:

| Problem | Fix |
|---|---|
| Every question waited for a network round-trip | **Local-first brain** (`AuraBrain`): known commands + storage/cooling/speed coach answer on-device in milliseconds, offline, and can never "fail". Gemini is called only when local rules don't match. |
| Gemini 2.5 "thinking" delay | `thinkingBudget = 0` + **Flash-Lite** default model + small answers (`maxOutputTokens`) |
| Waiting for the whole answer | **Streaming** (`streamGenerateContent?alt=sse`) — words appear as they are generated, with a live timing badge under the answer |
| Slow/failing requests hanging | Short timeouts (8s connect / 20s read), one automatic fallback to a second model on 429/500/503/network errors, friendly Hinglish error + offline tips instead of a blank screen |
| Repeated slow app lookups | Installed-apps list is cached for the session |
| Duplicate scan taking minutes | Two-stage scan: quick 768 KB partial hash first, full SHA-256 only for likely duplicates |

## Storage help (new)

Type **"storage full hai, jagah banao"** (or tap the chip) and AURA
gives a Samsung-specific plan using your *live* numbers:

- Exact free/total space and % full
- **Storage breakdown** — where the space actually is (WhatsApp media,
  Downloads, Camera, Movies…) from MediaStore, shown in the Storage tab
- Step-by-step: duplicate-video scan → per-app **Clear cache** (never
  Clear data) → WhatsApp *Manage storage* → My Files *Large files* →
  empty Gallery Trash / Recycle bin → backup old camera videos
- A one-tap **"Open in Settings"** button that opens the exact
  storage/app settings page

## Cooling help (new)

Type **"phone garam hai, cool karo"** and AURA reads the real battery
temperature + thermal status, then gives:

- Emergency steps when thermal is Moderate+ / temp ≥ 38 °C (stop
  charging, remove case, flat surface, no fridge/freezer)
- Samsung steps: Background usage limits → Sleep/Deep sleeping apps,
  60 Hz + brightness while hot, Protect battery 85%, Device Care →
  Optimize now
- With Usage access granted, it names the apps you actually used most
  in the last 24 h — usually the ones heating the phone
- One-tap buttons to Battery settings / Samsung Device Care

## Fast suggestions

- **"phone slow hai, fast karo"** → Device Care Optimize, cache,
  background limits, restart/update, optional animation-scale trick
- **"cache saaf karne me help karo"** → safe Clear-cache guidance
- **"battery saver kholo" / "device care kholo"** → opens the real
  Samsung pages directly

## Cool features (1.2 — design + smart commands) ✨

"Cool" here means awesome features and design — not temperature:

- **Animated AURA orb** — a breathing gradient orb that pulses fast
  while AI is thinking/streaming; gradient backdrop and glassy cards
- **Phone Health Score (0–100)** — live score from storage %,
  temperature, thermal state and battery, shown in the snapshot card
  with a progress bar and a one-line fix tip
- **"Briefing do"** — time-aware greeting (Good morning ☀️ …) with
  date, battery, storage, temperature, health score and today's tip
- **"Ek cool tip do"** — a rotating Samsung trick of the day
  (Good Lock, Modes & Routines, double-tap power, split screen,
  *#0* test menu…)
- **"Phone details batao"** — brand/model, Android version, RAM,
  screen, storage, battery, uptime since last restart
- **"Aaj ka usage batao"** — top-5 apps of the last 24 h with time
  spent (needs Usage access; Aura opens that settings page for you)
- **"Brightness 40"** — sets screen brightness (one-time permission
  page opens automatically the first time)
- **"Do not disturb on/off karo"** — real DND toggle (one-time
  permission likewise)
- **"Torch blink karo" / SOS** — torch blinks 3 times

## Fixes in 1.3.1 🛠

- **Gemini 404 fix**: chosen models (`gemini-2.5-*`) get retired over
  time; AURA now lists the models available to your key
  (`GET /v1beta/models`), auto-picks the fastest (flash-lite first,
  newest first), and retries automatically on 404 — in chat and in
  the Save & Test flow. Base URL field is also normalized
  (scheme/trailing path tolerant).
- **Widget missing fix**: the widget/routine receivers were missing
  from the manifest in 1.3 (dropped edit), so no widget appeared in
  the picker and routine alarms couldn't fire. All receivers are
  now registered, the widget provider is `exported=true` with a
  preview image, and the Routines tab has Samsung manual steps.
- **"Cool tips" routing fix**: "phone ko cool banane ki tips do"
  was matching the temperature advice. Cool now correctly means
  features/design tips (`coolTips()`), and only real heat words
  (garam/heat/thanda/temperature) trigger the cooling plan.

## Widgets, Chat & Routines (1.3) ✨

- **Home-screen widget (#1)** — Phone Health score with progress
  bar, free storage, battery and temperature on your Samsung home
  screen; tap to open AURA. Pin it from the Routines tab button or
  long-press home screen → Widgets → AURA. Refreshes every 30 min,
  on app open, and after reboot.
- **Chat bubbles (#3)** — the Assistant tab is now a real chat:
  your messages on the right (cyan→violet), AURA replies on the
  left with source/time meta, live streaming into the bubble, and
  **Copy / Share / Speak** buttons plus the Open-in-Settings button
  on every reply. History survives rotation; Clear chat resets it.
- **Routines (#5)** — new Routines tab (also by voice/text:
  *"charge full alert on karo"*, *"raat ko dnd lagao"*,
  *"subah briefing lagao"*, *"routines kholo"*):
  - 🔋 **Charge-full alert** — at 100% plugged, AURA speaks
    "Battery full hai" + sends a notification
  - 🌙 **Night DND** — daily 22:00 ON / 07:00 OFF (one-time DND
    permission; AURA opens that page and reminds you via
    notification if it's missing)
  - ☀️ **Morning briefing** — daily 08:00 notification with
    battery/storage/health/tip, spoken when possible
  Daily alarms re-arm after reboot (boot receiver). Each routine
  has an instant **test button** in the Routines tab.

## Suggestions roadmap (next cool upgrades)

1. ✅ ~~Home-screen widget~~ (done in 1.3)
2. **Floating bubble** — a small Aura orb overlay you can tap from
   any app (needs "Display over other apps" permission)
3. ✅ ~~Chat bubbles~~ (done in 1.3)
4. **Gemini Vision** — "ye kya hai" camera scan: photo lo, AI batayega
5. ✅ ~~Routines~~ (done in 1.3)
6. **Gaming mode** — brightness/DND saver preset in one tap
7. **App shortcuts grid** — favourite apps as big tap cards on home tab

Plus all previous commands: open apps, torch, volume, camera, Wi-Fi /
Bluetooth / Downloads settings, YouTube & Google search, timers,
alarms, music, taught shortcuts (Memory tab), and the verified
duplicate-video scan (Storage tab, nothing is ever auto-deleted).

## Connecting Gemini (optional, recommended)

No key? Everything above still works instantly. For universal
questions (study, writing, plans, explanations):

1. Get a free key: **aistudio.google.com → Get API key**
2. In AURA open the **System** tab → **GEMINI AI — FAST**
3. Paste the key, pick a model (**Fastest** = `gemini-2.5-flash-lite`),
   tap **Save & Test Gemini**
4. Optionally set **Base URL**: leave empty for direct Google Gemini.
   If you use a Helium-style proxy/gateway, paste its `https://…`
   base URL there — no rebuild needed.

Your key is stored only in the app's private preferences on your
phone. It is never committed to this repo. (Maintainers may instead
set a `GEMINI_API_KEY` GitHub secret to bake a key into CI builds.)

## Build

Sources are now checked in — the GitHub Actions workflow
(`.github/workflows/build.yml`) builds them directly:

- Push to `main` (or run **Actions → Build AURA Android** manually)
- Download **AURA-1.3.1-Fix-APK** from the workflow artifacts
- Install on your Samsung phone (allow install from browser/files)

Local build (needs JDK 17 + Android SDK 36):

```bash
gradle wrapper --gradle-version 8.11.1
./gradlew assembleDebug
# optional build-time key:
./gradlew assembleDebug -PgeminiApiKey=YOUR_KEY
```

## Privacy / safety

- Duplicate scan is read-only; it never deletes or moves files.
- AURA never clears app *data* — only guides you to Clear *cache*.
- AI keys stay on-device; local commands work fully offline.
