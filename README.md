# TinyASR Flow

An offline, on-device **Wispr Flow**-style voice dictation app & system-wide keyboard for Android, powered by [TinyASR](https://github.com/dkaraush/tinyasr) (quantized INT4 Zipformer RNN-T + Silero VAD + TinyPar).

## Features
- **Works in Every App**:
  - **Floating Flow Pill** (`SYSTEM_ALERT_WINDOW` + `AccessibilityService`): Tap or hold anywhere on screen to dictate into WhatsApp, Telegram, Gmail, ChatGPT, Notes, etc.
  - **Flow Voice Keyboard** (`InputMethodService`): Dedicated one-tap/hold-to-talk voice keyboard with live streaming preview, tone switcher, undo, and quick keys.
  - **System Speech Engine** (`RecognitionService`): Offline Android speech recognition provider.
- **Wispr Flow Intelligence (100% On-Device)**:
  - **Filler Word & Stutter Removal**: Automatically strips *um, uh, uhm, erm, you know, sort of, kind of*, and repeated stutters.
  - **Real-Time Self-Corrections**: Handles *"scratch that"*, *"actually make it..."*, *"no wait"*, *"I mean"*.
  - **Spoken Formatting**: Converts *"new line"*, *"new paragraph"*, *"bullet point"*, *"comma"*, *"period"*, and numbered lists.
  - **Personal Dictionary & Context Biasing**: Custom spellings, spoken aliases, and TinyASR BPE context biasing.
  - **Voice Snippets**: Expand trigger phrases into full text templates.
  - **Adaptive Tone**: Automatically switches between Casual (chat apps) and Formal (email/docs), or manual Clean/Raw modes.
- **75 Languages**: Download any ~30–38 MiB TinyASR language pack directly from `TelegramMessenger/TinyASR` inside the app.
- **Audio File Transcription**: Import MP3, WAV, M4A, OGG, FLAC, or 3GP files and transcribe offline.

## Download APK
Grab the latest `app-debug.apk` from [**Releases**](https://github.com/anujkeal/TinyASR/releases) or the **Actions** workflow artifacts.
