<p align="center">
  <img src="docs/icon.png" width="120" alt="Koe Icon" />
</p>

# Koe (声)

A personal Wispr Flow-style voice dictation & rewrite overlay for Android that works on top of Gboard (or any keyboard).

## Features
- **Floating Mic Pill:** Draggable overlay that auto-shows when a text box is focused (or stays always-on), with a live audio waveform.
- **Hardware Trigger:** Long-press **Volume Down** (0.4s) in any text field to start dictating; tap Volume Down to stop.
- **Single-Step Gemini Audio Pipeline:** Streams 16kHz WAV audio directly to **Gemini 3.8 Flash** (`thinkingLevel: MINIMAL`) for fast filler removal, punctuation, self-correction resolution, and tone matching.
- **Screen Context Awareness:** Reads the active app name and visible screen text (skipping password fields) to improve spelling of names/jargon and match tone.
- **Command / Rewrite Mode:** Automatically detects voice editing commands (e.g., *"make this shorter"*, *"make it more polite"*) or force it by long-pressing the pill / tapping ✨.
- **Custom Dictionary & History:** Personal vocabulary list + recent dictation history with one-tap copy.

## Build
```bash
./gradlew assembleDebug
```
The debug APK is generated at `app/build/outputs/apk/debug/app-debug.apk`.
