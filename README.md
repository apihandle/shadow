# Shadow

**Shadow** (`com.shadow.agent`) v1.3.1 is a real-time voice AI agent for
Android powered by **Google Gemini Live** (`BidiGenerateContent`
WebSocket). Talk or type in Hindi, Hinglish, or English; Shadow replies
with native spoken audio and can control the phone through its
AccessibilityService.

- **Universal & lightweight:** no native libraries, no model downloads —
  installs on 32-bit and 64-bit phones, Android 8.0+ (`minSdk 26`).
- **Voice:** 16 kHz PCM mic streaming up, 24 kHz native TTS playback
  down, with echo cancellation, barge-in (interrupt Shadow mid-reply),
  and live transcription bubbles for both sides.
- **Model:** `gemini-4-live` free-tier by default (Google AI Studio
  keys work out of the box), selectable `gemini-live-1` paid-tier and
  voice presets in onboarding and Settings.
- **Experience (v1.2.0):** splash with smart routing, 2-step onboarding
  (live API-key verification with Skip, then one-by-one Mic /
  Notifications / Accessibility permissions with live Verified checks),
  companion Home with living amber orb reacting to voice, quick pills,
  real status cards, transcript sheet and 5-slot dock with raised mic.
- **API key:** bring your own Gemini key (Google AI Studio). Stored in
  EncryptedSharedPreferences (Android Keystore), never hardcoded.
- **Device tools:** `open_app`, `go_home`, `go_back`, `scroll`,
  `tap_element`, `type_text`, `open_settings` — every call passes the
  deterministic `SafetyGate` first: password/OTP entry, factory reset
  and device-admin are blocked; payments, deletions, sending and
  permission grants need your confirmation and are never auto-executed.
  Double Volume-Down is an instant kill switch (disconnects Live).
- **Design:** soft-3D obsidian (`#0A0A0D`, warm amber `#F5A623`
  accents, 22-28dp soft surfaces, no harsh borders), micro-pointer
  cursor themes.

## Build

```bash
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

Requires JDK 17 and Android SDK 35. No NDK/CMake needed.

## Setup

1. Install the APK, open Shadow.
2. Paste your Gemini API key, allow the microphone, and enable the
   Shadow Accessibility Service (Android 13+: if greyed out, Settings →
   Apps → Shadow → ⋮ → Allow restricted settings).
3. Tap **Tap to Connect**, then the mic — or just type.

Sessions auto-disconnect after 120 seconds idle; tap the pill to
reconnect. Website: https://shadowx-seven.vercel.app
