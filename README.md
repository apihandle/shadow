# Shadow

**Shadow** (`com.shadow.agent`) is a 100% offline Android AI agent. It listens
for a wake word, understands English, Hindi and Hinglish commands, reads the
screen through an AccessibilityService, reasons with a local GGUF language
model (llama.cpp), and acts with a refined monochrome micro-pointer — all on
the phone, with zero cloud calls. It works in Airplane Mode after the model
and voice pack are downloaded.

- **Voice:** Alpha Cephei Vosk, two-stage pipeline (grammar-restricted wake
  word → full command recognizer with 1.5s silence endpointing)
- **Brain:** Qwen2.5 1.5B / 3B or Llama-3.2-3B GGUF via llama.cpp JNI, with a
  GBNF grammar that forces exactly one valid JSON action per step
- **Safety:** deterministic `SafetyGate` before every action — password and
  OTP/PIN entry, factory reset and device-admin activation are blocked;
  payments, deletions, sending and permission grants need explicit
  confirmation. Double Volume-Down is an instant hardware kill switch.
- **Privacy:** password fields are redacted to `[REDACTED_PASSWORD]` before
  anything reaches the model. No audio, screen content or transcript ever
  leaves the device.
- **Design:** matte monochrome (`#09090B` background, `#141416` cards,
  `#26262A` hairline borders), micro-pointer cursor themes (Minimal White,
  Frosted Glass, Obsidian Chrome, Precision Reticle).

## Architecture

```mermaid
flowchart TD
    A[Wake word - Vosk grammar recognizer] --> B[Command - Vosk full recognizer]
    B --> C[AgentOrchestrator]
    C --> D[UiTreeSerializer - redacted screen snapshot]
    D --> E[PromptBuilder - ChatML / Llama-3 template]
    E --> F[LlamaBridge - llama.cpp JNI + GBNF grammar]
    F --> G[ActionParser - strict validation]
    G --> H[SafetyGate]
    H -->|BLOCKED| I[Stop with reason]
    H -->|CONFIRM_REQUIRED| J[ConfirmationOverlay]
    H -->|SAFE| K[ActionExecutor]
    J -->|Approved| K
    K --> L[Accessibility gestures + micro-pointer cursor]
    L --> C
```

## Prerequisites

- Android Studio (latest stable) or the command-line SDK tools
- JDK 17
- Android SDK platform 35, build-tools 35.0.0
- NDK r26 (`26.3.11579264`)
- CMake 3.22.1
- A physical arm64 Android phone for voice/accessibility testing

## Clone and build

```bash
git clone https://github.com/apihandle/shadow.git
cd shadow

# llama.cpp is pinned to a known-good commit. Clone it into the NDK
# source tree and check out the exact revision Shadow is built against:
git clone https://github.com/ggml-org/llama.cpp.git app/src/main/cpp/llama.cpp
git -C app/src/main/cpp/llama.cpp checkout 5090ef2882aa8c665218b633b840ef48afd186c0
```

Equivalent submodule form, if you prefer submodules:

```bash
git submodule add https://github.com/ggml-org/llama.cpp app/src/main/cpp/llama.cpp
git -C app/src/main/cpp/llama.cpp checkout 5090ef2882aa8c665218b633b840ef48afd186c0
```

Then run the tests and build the debug APK:

```bash
./gradlew testDebugUnitTest
./gradlew assembleDebug
```

The debug APK is written to:

```text
app/build/outputs/apk/debug/app-debug.apk
```

Install it on a connected phone with:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## GitHub Actions CI

`.github/workflows/android-ci.yml` runs on every push to `main`: it checks
out the repo, clones llama.cpp at commit `5090ef2`, sets up JDK 17 plus the
Android SDK/NDK/CMake 3.22.1, runs `./gradlew testDebugUnitTest` and
`./gradlew assembleDebug`, and uploads `app-debug.apk` as a downloadable
workflow artifact named `app-debug`.

## Release APK signing and checksum

Create a release keystore once and keep it backed up safely — losing it
means you can never update the app under the same identity:

```bash
keytool -genkeypair -v \
  -keystore shadow-release.jks \
  -alias shadow \
  -keyalg RSA -keysize 2048 -validity 10000
```

Configure signing in `app/build.gradle.kts` (read passwords from environment
variables or `local.properties`, never commit them), then build:

```bash
./gradlew assembleRelease
```

The release APK is written to `app/build/outputs/apk/release/`. Publish its
SHA-256 checksum alongside the download so users can verify integrity:

```bash
sha256sum app/build/outputs/apk/release/app-release.apk
# macOS: shasum -a 256 app/build/outputs/apk/release/app-release.apk
```

## Airplane-Mode end-to-end test checklist

On a physical phone:

1. Install the APK and finish onboarding: hardware profile, download the
   recommended LLM and a Vosk voice pack, grant Microphone, Notifications
   and Accessibility (use the Restricted Settings helper if Android greys
   the toggle out), pick a cursor style.
2. Open Settings and run **Airplane-Mode Self-Check** — LLM, voice pack and
   accessibility must all read Ready.
3. Turn on **Airplane Mode**.
4. Tap the waveform button (or the Shadow Quick Settings tile) and say
   "Hey Shadow", then a command such as "YouTube kholo" or "Settings me jao".
5. Watch the micro-pointer glide and tap; the Activity card records each
   step with its Safe / Confirm / Blocked tag.
6. Ask for something sensitive, e.g. opening a payment app — the
   confirmation card must appear before anything happens.
7. Press **Volume Down twice** mid-task — the agent, cursor and Stop pill
   must disappear immediately.
8. Open a login screen and confirm Shadow refuses to touch the password
   field.

## Project layout

```text
app/src/main/java/com/shadow/agent/
  accessibility/  UiTreeSerializer, AppLauncherResolver, ActionExecutor,
                  ShadowAccessibilityService
  agent/          AgentOrchestrator, AgentState, StepHistory
  core/           HardwareProfiler, ModelRegistry, TurboDownloader,
                  IntegrityGuard, PreferencesStore
  llm/            LlamaBridge (JNI), AgentGrammar (GBNF), PromptBuilder,
                  ActionParser, InferenceConfig
  overlay/        CursorTheme, CursorRendererView, CursorOverlayManager
  safety/         RiskLevel, SafetyGate, ConfirmationOverlay
  tile/           ShadowQuickTileService
  ui/             theme, onboarding, dashboard, models, settings
  voice/          VoskVoiceEngine, WakeWordDetector, ShadowVoiceService
app/src/main/cpp/ CMakeLists.txt, llama_jni.cpp, llama.cpp/ (pinned clone)
app/src/test/     JVM unit tests (JUnit + Robolectric)
```

## Safety model

Every planned action passes `SafetyGate` before the executor touches the
screen. Blocked actions never execute. Confirm-required actions wait for the
user on an overlay card and auto-cancel after 60 seconds. The cursor overlay
is non-touchable, so it can never block Shadow's own gestures, and all
overlays are removed when the accessibility service unbinds or is destroyed.
