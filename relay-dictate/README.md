# Relay Dictate

A Wispr Flow–style floating mic for Android that transcribes on **another computer you own**,
using the T3 Code servers you already run. No new server: it calls the same speech endpoints
the T3 Code phone app uses, so you get the same model (e.g. Parakeet via transcribe.cpp) and
the same AI cleanup.

## How it works

1. An accessibility service shows a bubble while the keyboard is open.
2. Tap it → it records 16 kHz mono audio (it also asks the server to load its model now).
3. Tap ✓ → `POST /api/voice/transcribe` on the first enabled server that answers
   (2.5 s connect timeout, then the next one, so you can list `home LAN → Tailscale → …`).
4. If cleanup is on → `POST /api/voice/post-process` with the text already in the field as
   context (same prompt as T3 Code: punctuation, "Tuesday, sorry, Wednesday" → "Wednesday", lists).
   If cleanup fails, the raw transcript is used.
5. The text is inserted at the cursor (`ACTION_SET_TEXT`, falling back to paste); if no field
   is focused it goes to the clipboard.

OpenAI-compatible servers (`/v1/audio/transcriptions`: whisper.cpp server, faster-whisper-server,
Groq…) also work, without cleanup.

## T3 Code wire format (reverse-engineered from T3 Code nightly, Dec 2026)

`POST /api/voice/transcribe`, `Authorization: Bearer <token>`, body:
`u32 LE len | options JSON | float32 LE PCM, 16 kHz mono (≤300 s)` → `{"text": "..."}`.
Options: `speechLanguage, speechTranslateToEnglish, speechCustomWords[{term,aliases}],
speechRemoveFillerWords, speechSilenceFiltering`.
The token needs the `orchestration:operate` scope. This is an internal T3 API and may change.

## Setup

1. Install: download the APK from the
   [latest release](https://github.com/shouryadixitisverycool/relay-dictate/releases/latest)
   and open it on the phone, or `adb install relay-dictate-<version>.apk`. It's signed with a
   debug key, so Android warns about an unknown developer.
2. In the app: allow the microphone and notifications, then turn on the accessibility service.
3. On each computer running T3 Code: `./pair-t3.sh` (or `--lan`, `--url`, `--name`), then scan
   the QR code with the phone camera and tap the link. T3 Code must listen beyond loopback.

Build from source: `./gradlew assembleRelease` (JDK 17+, Android SDK 36). The APK lands in
`app/build/outputs/apk/release/`.
