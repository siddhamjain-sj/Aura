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
- Download **AURA-1.1-Fast-APK** from the workflow artifacts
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
