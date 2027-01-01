# Shadow

**Nova by Dark Shadow** (`com.shadow.agent`) v1.5.27 is a real-time voice AI agent for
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
- **Device tools (20):** indexed element map (`[1]`, `[2]`, ...),
  `see_screen` vision (Android 11+, SafetyGate-blocked on
  password/OTP/payment screens), `tap_coordinates`, `long_press`,
  `swipe_gesture`, native `system_action` / `set_alarm` /
  `set_timer` / `open_url`, fuzzy `open_app`, plus the v1.4.0 set —
  every call passes the
  deterministic `SafetyGate` first: password/OTP entry, factory reset
  and device-admin are blocked; payments, deletions, sending and
  permission grants need your confirmation and are never auto-executed.
  Double Volume-Down is an instant kill switch (disconnects Live).
- **Design:** soft-3D obsidian (`#0A0A0D`, warm amber `#F5A623`
  accents, 22-28dp soft surfaces, no harsh borders), micro-pointer
  cursor themes.

## v1.5.3 — Instant invocation

- Optional system default assistant (VoiceInteractionService +
  ACTION_ASSIST Mini Orb sheet over any app; opt-in in
  Settings → Voice & Launch) and an "Ask Nova" Quick Settings
  tile (API 34+ PendingIntent, API 26-33 Intent fallback).
- "Hey Nova" wake word is OFF by default and no trained model is
  bundled yet, so no background mic ever runs; Zero-Harm guards
  (battery <15% unplugged, Battery Saver, calls, screen-off
  unplugged) and the VAD gate are implemented and unit-tested
  ready for a future model.

## v1.5.4 — Text selection, share sheet & offline resilience

- "Ask Nova" appears beside Copy/Paste on highlighted text in any
  app (ACTION_PROCESS_TEXT): Explain / Translate / Fact-check in a
  translucent Mini Orb sheet, plus Rewrite for editable fields that
  returns text only after you tap "Use this text". Input is capped
  at 4,000 chars with OTP/card redaction.
- Share -> Nova accepts text/URLs, homework photos and PDFs.
  Content is streamed in RAM only (image max 720px JPEG 60, PDF max
  10 pages), zero files copied, zero storage permission; photos and
  PDFs open in Study Mode.
- Offline local commands (flashlight, volume, alarm, timer,
  battery, open app/panel — Hinglish + English) run on-device with
  zero cloud round-trip, and Gemini Live reconnects after network
  drops with jittered backoff (1s/2s/4s/8s, max 4), pausing while
  offline and flushing stale audio.

## v1.5.5 — Glance widget, shortcuts & Bluetooth earbuds

- Zero-polling Jetpack Glance home widget (2x1 / 4x1,
  updatePeriodMillis=0): Talk, Study and your top routine in one
  tap, Light/Dark adaptive, vector icons only.
- Four dynamic launcher shortcuts (Talk, Study Tutor, Morning
  Brief, Quick Ask) plus "Pin to Home" for any routine from the
  Tools tab.
- Gemini Live sessions route mic/TTS to connected Bluetooth
  earbuds (LE Audio / SCO on API 31+, SCO fallback on API 26-30)
  with idempotent teardown back to phone audio; optional
  Bluetooth permission in Settings, graceful phone fallback.

## v1.5.6 — Camera vision tutor, biometric vault & SM-2 flashcards

- Camera lens (Study Mode + Mini Orb, `see_camera_frame` UI action,
  not a model tool): CameraX Preview + ImageAnalysis, explicit
  shutter only, RAM-only <=720px JPEG into Gemini Live, 60s idle
  auto-unbind + ON_STOP unbind, zero disk/Gallery writes.
- Gemini API key in a hardware-backed AndroidKeyStore AES/GCM
  vault (DataStore ciphertext, legacy EncryptedSharedPreferences
  fallback/migration) plus an opt-in BiometricPrompt lock for
  API-key view and Tier-2 confirmed actions (API 26-35 branching).
- On-device SM-2 flashcards (<=500 cards, <200KB, mastered-oldest
  pruning): `save_study_flashcard` + `start_revision_quiz` voice
  tools (38 tools total), Study-tab flip/grade quiz, SAF JSON/CSV
  export, zero background alarms.

## v1.5.7 — On-device Hindi/English OCR, Focus Insights & .novabak backup

- `extract_text_from_image(source=screen|camera|shared,
  script=latin|devanagari)`: unbundled Play Services ML Kit Text
  Recognition v2 (Latin 19.0.2 + Devanagari 16.0.2, models in Play
  Services, ~260KB/script APK overhead), RAM-only with bitmap
  recycle in finally, SafetyGate password/payment block like
  `see_screen`, OTP/card/UPI/password redaction on extracted text,
  vision-JPEG fallback until the model downloads. Camera/shared OCR
  the one-shot RAM frame from the lens/share flow (5-min expiry).
- `get_focus_stats` (42 tools total since v1.5.8): opt-in UsageStats
  INTERVAL_DAILY from local midnight, AppOps-verified
  (unsafeCheckOpNoThrow API 29+ / checkOpNoThrow 26-28, never
  checkSelfPermission), Settings -> Focus Insights opt-in row,
  top-apps summary + Study Time suggestion, zero polling/DB.
- Settings -> Data & Backup: `.novabak` export/restore via SAF
  CreateDocument/OpenDocument (schemaVersion 1, study profile +
  flashcards + custom routines + safe prefs only; API keys,
  keystore material and notification/clipboard data never read or
  exported), 1MB import cap, validate-before-commit with atomic
  rollback on malformed files.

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

## v1.5.8 — QR scanner, per-app language & diagnostics

- `scan_qr_code` (42 tools total): Google Play Services code
  scanner, zero CAMERA permission. URLs explained first
  (raw-IP/punycode flagged), UPI merchant + amount read out
  before a confirmed Tier-2 handoff to the user's UPI app
  (never auto-pay/PIN), Wi-Fi SSID only — password stripped,
  panel opened for manual connect.
- Per-app language Hinglish / Hindi / English
  (`set_nova_language` + Settings → Language & Voice) via
  AppCompatDelegate (generateLocaleConfig API 33+,
  AppLocalesMetadataHolderService API 26-32); Gemini reply
  instruction follows the same choice. System language
  untouched.
- Zero-telemetry crash ring: last 3 sanitized traces
  (< 20 KB, local only) with Copy/Clear in
  Settings → Diagnostics; profileinstaller + curated
  baseline-prof.txt for cold start / Home / Mini Orb.

## v1.5.9 — Echo cancellation, Study DND & edge-to-edge

- Hardware AEC + NoiseSuppressor on the Gemini Live mic
  (VOICE_COMMUNICATION, plain MIC fallback only if an OEM fails
  to initialise it), released idempotently in finally on every
  teardown. Settings -> Voice & Launch toggle (default ON) shows
  honest hardware availability; unavailable HAL = graceful no-op.
- `set_study_dnd` (43 tools total) + offline router ("study dnd
  on", "focus mode chalu/band karo", "disturb mat karo") +
  Settings -> Study Focus DND opt-in. Sets
  INTERRUPTION_FILTER_PRIORITY only (never NONE; alarms and
  priority calls still ring), snapshots the exact prior filter
  in DataStore (`nova_prior_dnd_filter`), restores it on Study
  exit / toggle off / startup recovery after a kill. Policy
  access is requested only on explicit user action.
- Edge-to-edge: enableEdgeToEdge + adjustResize, root display
  cutout + IME insets (per-screen system-bar padding retained),
  `enableOnBackInvokedCallback="true"` with PredictiveBackHandler
  for Settings/Study sub-screens.
- 16 KB page-size readiness: CI must gate the release APK with
  `zipalign -c -P 16 -v 4 Nova-v1.5.9-universal.apk` (workflow
  files are edited via the GitHub web UI, not from this repo
  checkout — add the step to android-ci/release workflows and
  verify bundled arm64-v8a .so alignment there).

## v1.5.10 — Study PDF tutor, privacy shield & offline TTS

RAM-only SAF Study PDF page reader (one page mutex, API35 text/OCR/vision fallback, Explain/Make Flashcards), route-scoped FLAG_SECURE + overlay guard + Android 15 screen-recording detection pausing see_screen, and offline system TTS (locale-synced, ducking, secret-refusing) powering local-command voice and hands-free SM-2 audio quiz.

## v1.5.11 — Offline STT, thermal/memory throttler & study notes exporter

On-device offline speech-to-text (API 31+ createOnDeviceSpeechRecognizer, API 26-30 EXTRA_PREFER_OFFLINE; single-utterance push-to-talk only when offline/disconnected, transcript -> LocalCommandRouter -> offline TTS, graceful text fallback when no offline language pack), event-driven thermal/memory adaptive throttler (PowerManager thermal listener API 29+ + onTrimMemory, zero polling: moderate caps vision at 480px, doubles screenshot cooldown, pauses wake word; severe unbinds CameraX, torch off, text-first Study, non-blocking banner; trim flushes RAM caches and trims study notes), and zero-bloat Study Session Notes exporter (RAM ring buffer max 50 turns / <120 KB, Markdown via SAF CreateDocument + Share, SafetyGate secret redaction before export, Clear Session purge).

## v1.5.12 — Material You, Pomodoro & semantic haptics

- Opt-in Material You dynamic color (API 31+, Settings ->
  Appearance & Accessibility; fixed Dark Shadow palette on
  API 26-30) with SafetyGate red/amber always fixed.
  NavigationRail on medium/expanded widths; compact split-screen
  height collapses non-essential banners.
- Zero-WakeLock Study Pomodoro (`pomodoro_timer`, 44 tools):
  25/5, 50/10 or custom, monotonic elapsedRealtime, one OS
  chronometer countdown notification per phase (zero per-second
  notify), route-scoped FLAG_KEEP_SCREEN_ON only, optional
  Study DND + offline TTS break cue. No WAKE_LOCK permission.
- Permission-free semantic haptics (default ON):
  performHapticFeedback CONFIRM/REJECT (API 30+),
  TOGGLE_ON/OFF (API 34+), CLOCK_TICK/LONG_PRESS fallbacks;
  mic/Tier-2/emergency/flashcard cues. No VIBRATE permission,
  system Touch Feedback setting always honoured.

## v1.5.13 — "Hey Nova" wake word (trained model bundled)

On-device wake word trained locally from the user's own voice
recordings (30 "Hey Nova" utterances + 92s negative speech):
DS-CNN (8,642 params) on 40-bin log-mel (74x40), INT8 TFLite
(22KB) in assets, threshold 0.85, 2 consecutive hits + 2.5s
cooldown, RMS silence gate. Held-out test accuracy/precision/
recall 1.0; sliding-window on the original recordings: 17
triggers on the positive file, 0 false triggers on the
negative file (max score 0.223). Foreground microphone
service starts only on Settings opt-in (persistent
notification with Stop), pauses on thermal pressure / screen
off / battery saver / call / low battery, stops on opt-out
and emergency stop. Wake opens the Mini Orb and starts the
Gemini Live session. 100% offline inference, zero API quota,
no audio stored.

## v1.5.15 — Wake-word no-trigger fix (parity-proven)

Phone report: mic ran and Home showed Listening, but saying
"Hey Nova" never triggered. Local parity proof (Kotlin
preprocessing replicated exactly in Python, real training
WAVs, both models): INT8 positive max 0.996 (106 windows
>= 0.85), negative max 0.223 with round quantization
(0.281 with the old truncation — fixed to roundToInt);
FP16 positive 0.9998 but negative max 0.394, so INT8 stays.
Preprocessing was NOT the bug; phone-mic gain was: at
-18 dB only 4 windows reach 0.85 because log-mel has no
level invariance and training augmentation was +/-6 dB.
Fixes: per-window RMS normalization toward training level
(target 0.06, boost capped +18 dB; -18 dB then yields 83
windows >= 0.85, negative max 0.41), default threshold
0.70 (slider 0.50-0.95), RMS gate 0.008, one strong hit
>= 0.85 OR two consecutive >= threshold, MIC audio source
first (VOICE_RECOGNITION DSP alters level/spectrum),
inference errors counted and shown in Settings, wake
fires haptic + chime + orb pulse, wake during Gemini
Error auto-retries and queues the mic, Home Voice card
reads Listening with a Hey Nova detail (no clipping).
Instrumented parity test feeds real positive/negative
training windows through the exact Kotlin path and asserts
>= 0.80 / < 0.30.

## v1.5.14 — Wake-word start fix + live test meter

Phone report: wake word never started (no mic indicator, Home
stuck on Standby). Root causes fixed: Settings toggle never
requested RECORD_AUDIO, so the microphone-type foreground
service died silently on API 34+; every failure path swallowed
its reason; Home Voice card showed Gemini state only. Now the
toggle requests mic permission first, the service checks
permission before starting and publishes the exact failure
reason (permission / model / AudioRecord / battery / saver /
call / screen-off / thermal) to Home + Settings, Home shows
Listening ("Hey Nova") only while the engine truly runs, the
engine falls back VOICE_RECOGNITION -> MIC and openFd mmap ->
byte-buffer model load, and Settings has a live test meter
(mic RMS, confidence, 0.60-0.95 threshold slider persisted)
that pauses the service engine while testing. Log-mel parity
with the Python training pipeline is unit-tested against
numpy-computed values; real TFLite load + silence inference
is an instrumented test.

## v1.5.16 — Speed, control reliability, permission onboarding

First-launch permission checklist (mic, notifications API 33+,
overlay, accessibility + restricted-settings note; optional
write-settings/DND) with live Granted/Required/Optional badges
refreshed on resume, reachable from Home Control card and
Settings; screen-control pre-flight guard opens Accessibility
Settings instead of failing silently. Default live model is
now gemini-live-1 (fast, MINIMAL thinking; Study MEDIUM;
gemini-4-live remains the free-tier option; implicit caching
is automatic on gemini-live-1, no client field). Compact
pruned indexed UI tree (60-node / 4800-char caps) with delta
snapshots and full fallback on index shift. New compound
tools type_and_submit + open_app_and_wait (46 tools total).
Event-driven settle wait (180ms debounce, 1000ms cap) replaces
fixed sleeps; 3-tier verified click (node/ancestor/gesture
with IME-occlusion + SafetyGate region checks,
SCREEN_CHANGED vs NO_EFFECT), verified text injection
(SET_TEXT -> focus+PASTE, clipboard save/restore),
scroll_and_find duplicate-hash stop, 250ms tap indicator.
SafetyGate hard blocks preserved and extended to blind
coordinate taps.

## v1.5.17 — Wake Word v2 (energy gate, one-breath handoff)

100 ms capture step (1,600 samples, was 250 ms) behind a
4-frame energy gate with an adaptive noise floor: short
spikes are flushed and never reach inference, steady room
noise raises the floor until the gate closes, and an 800 ms
hangover keeps the gate open across the "Hey … Nova" pause.
Trigger is two consecutive hits >= threshold (default 0.80,
slider 0.55-0.95; no single-hit path), 3.5 s cooldown, haptic + chime +
orb pulse on detection. A 3 s RAM-only PCM ring buffer keeps
the trailing audio, so a one-breath command ("Hey Nova, kal
alarm lagao") spoken during detection lag is streamed into
Gemini Live through the same realtimeInput audio path as the
live mic — immediately if connected, otherwise buffered
(3 s cap, 15 s TTL) and flushed on setupComplete, including
after the existing Error-state auto-reconnect; speech after
engine stop that was never in the buffer is not captured.
Battery guard: listening pauses at/below 15% (checked on
start and on every ACTION_BATTERY_CHANGED while listening,
no polling) with the reason shown, and resumes above 15%.
Settings test meter (only while the screen is open) shows
energy-gate Closed/Open X/4 and trigger badges, mic RMS,
confidence with peak hold, and the threshold slider. Home
Voice card reads Listening with a clean, unclipped Hey Nova
tag. 46 tools unchanged; model asset untouched by this
release's code changes.

## v1.5.18 — Live session & audio reliability audit

Gemini Live / mic / playback hardening only; model, voice and
thinking defaults, the one-breath wake-audio queue and the tool
dispatch contract are unchanged. Every WebSocket session now
carries a generation, so stale callbacks from a replaced socket
(rapid connect/disconnect/mode-switch) can no longer complete
setup, play audio, run tools or kill the new session, and
lifecycle transitions are serialized so a second socket can
never leak over a live one. A send the socket rejects is never
reported as success: typed text and wake audio are re-queued
for the next setup, and setup/tool-response failures surface
in the UI with a structured log event. Tool calls dispatch one
at a time in arrival order behind a bounded queue. Setup
timeout, transport failure and a server-ended session all
enter the same jittered exponential-backoff auto-reconnect
(1s/2s/4s/8s, max 4, paused offline); when backoff is
exhausted, a network return starts a fresh capped cycle
instead of waiting for a manual Retry. Mic start/stop are
serialized with a per-session generation (no leaked or
resurrected AudioRecord, no dying capture loop releasing the
new session's AEC/NS), capture read errors surface instead of
leaving a fake Listening state, and TTS playback moves to a
bounded queue with a single writer coroutine so the WebSocket
thread never blocks in a streaming write and barge-in flush
never waits behind one. Message, pending-text and playback
queues are all capped; native effect/record/track handles are
released exactly once on every path.

## v1.5.20 — Control tools (65 tools)

Nine new tools (56 -> 65), each SafetyMatrix-classified before
execution (existing SafetyGate still applies inside it; the matrix
can only escalate) and returning verified receipts
(`VERIFIED_SUCCESS`, `ALREADY_IN_DESIRED_STATE`,
`NEEDS_USER_CONFIRMATION`, `FAILED_NO_EFFECT`,
`BLOCKED_BY_SAFETY_GATE`, `PERMISSION_MISSING`):

- `device_settings` — settings deep links, read-before-toggle
  switches/QS tiles (already-desired = no tap), volume/brightness/
  ringer read-back, battery/storage/RAM health.
- `alarm_control` — set/list/next/toggle/delete/dismiss/snooze
  alarms, timers, stopwatch; list parsed from the clock app and
  re-read after toggle/delete.
- `contacts_comms` — contact resolve with disambiguation (never
  guesses a recipient), call/dial, SMS composer draft (never sent),
  contact editor draft (user saves), masked call log, in-call
  speaker/mute/end/answer. Optional on-demand permissions:
  `READ_CONTACTS`, `READ_CALL_LOG`, `CALL_PHONE`,
  `ANSWER_PHONE_CALLS` (checklist rows, never blocking).
  `READ_SMS`/`SEND_SMS`/`WRITE_CONTACTS` are deliberately not
  declared.
- `notification_control` — grouped summary/list, open, reply,
  dismiss/mark-read via the notification listener, share text,
  explicit clipboard read with secret refusal.
- `social_control` — WhatsApp/Telegram/Instagram/Facebook/
  Messenger open/tab/search, header-verified draft/send,
  explicit-only engagement, WhatsApp/Telegram draft links.
- `browser_control` — open/search, tabs/navigation, find in page,
  read page, verified-page click and form fill (password/OTP
  fields and submit never touched).
- `everyday_control` — YouTube/music search-play, playback
  (incl. skip-ad only when visible), Maps navigate/search,
  calendar editor drafts + confirmed delete, note drafts, file
  open/share/delete/rename on accessible paths, shopping search
  with a hard stop at checkout/payment/OTP — final order taps are
  always the user's.
- `edit_text` / `select_text` — precision whole-word/sentence
  editing and selection on the focused field with undo/redo,
  copy/cut, long-press and multi-select; password fields refused;
  every edit verified by re-read.

Offline router gained exact phrases only: alarm list/next,
notification summary, wifi/bluetooth on/off. Draft-only flows
(SMS, contact/calendar/note editors, share sheet) never claim
sent/saved; success is claimed only on verified read-back,
foreground or state proof.

## v1.5.21 — UI cleanup

- Home: Apps/Focus chips, Voice/Listening and Control/Setup/
  Hands-free cards, the Tools card and raw tools list screen,
  and the duplicate bottom text input are removed (all 65
  tools stay in the engine, run by voice/chat). Top bar is
  Nova branding + Live Ready/Listening/Sleeping status pill +
  settings gear; centre orb with dynamic status text; a
  single Study Mode pill below the orb; a tiny dismissible
  1-line warning pill only while accessibility is OFF, which
  opens Accessibility Settings.
- Chat: no mic icon in the composer and no centre Mic FAB on
  the Chat tab (flat 4-tab bar); one "+" attach button with a
  Photo/Gallery, PDF/Document, Audio menu; wide expandable
  rounded input + Send; sent photos show as a RAM-only
  thumbnail chip instead of placeholder attachment text.
- Camera: large vertical 4:3 viewfinder, at most one tiny
  badge, no FPS selector buttons (frame rate now lives in
  Settings -> Gemini API & Voice -> Live Vision Frame Rate),
  Flip/Flash/Freeze row + Start Live Vision/Stop primary.
- Study Mode Exit button is single-line (maxLines=1,
  softWrap=false).

## v1.5.23 — Persona & GF Mode

- Settings -> Persona & GF Mode: Normal / GF mode toggle, GF name,
  user nickname, separate GF Live voice (+preview/test), vibe chips
  (Sweet & Caring / Funny & Teasing / Playful / Emotional & Cute
  Drama), GF language (Hinglish/Hindi/English), auto-remember ON,
  "Allow phone control in GF Mode" OFF by default, biometric protect
  GF chat, Clear GF Chat & Memory (GF only, confirmed).
- GF persona: caring close dost-companion, natural Hinglish, happy/
  sad/funny/majak emotional range, mood matching + continuity,
  remembers likes/dislikes. Hard limit: affectionate companionship
  only — no sexual/intimate/adult content; such talk is deflected.
- Full separation: chat history and voice logs are Room-partitioned
  by personaMode (encrypted at rest); Brain memories carry
  personaScope SHARED_PREFS / NORMAL_ONLY / GF_ONLY — GF memories
  (auto-learned in batches via gemini-3.5-flash-lite) inject only
  in GF mode, never Normal. Brain tab is scoped to the active mode.
- Bidirectional voice/text switching ("gf mode me switch ho jao",
  "jaan mode" / "simple mode me switch ho jao", "normal mode me
  aa jao", ...): Live reconnects with the mode prompt/voice/tools,
  chat thread swaps, persona confirms + greets. GF pill + warm
  accent in UI. GF tools disabled by default (setup omits tool
  declarations and execution is gated) unless phone control is on.

## v1.5.24 — Wake-word reliability

- Settings permission rows recheck on resume (mic,
  notifications, Bluetooth, battery whitelist, usage access,
  DND policy); the wake test meter has its own mic-permission
  request and never silently opts in or starts the persistent
  wake service. Toggling wake off during a test, or a failed
  test start, clears the test state.
- Wake opt-in now asks for notification permission (API 33+)
  and prompts for the battery whitelist, with a persistent
  inline row while opted in and not whitelisted.
- Wake diagnostics are honest: atomic runtime updates, peak /
  last-error reset on start and restart, heartbeat age,
  failure/pause reason pill, correct energy-gate
  badge, test-meter mic ownership labelled as such.
- Threshold slider writes DataStore debounced/on release (not
  per tick); NaN/Infinity thresholds fall back to the default;
  a corrupt DataStore file degrades to defaults (wake OFF)
  instead of crashing collectors. 65 tools and GF mode
  unchanged.

## v1.5.25 — Wake model shape + Settings theme hotfix

- Wake model loader accepts every standard log-mel layout:
  2D [74, 40], 3D [1, 74, 40] and 4D NHWC [1, 74, 40, 1]
  (the actual bundled hey_nova_int8.tflite shape, which
  v1.5.24 rejected on device so AudioRecord never started).
  Output [1, 1] single-score and [1, 2] pair both read the
  positive class safely. Transposed/wrong grids still fail
  loudly at load.
- Settings Hub and all sub-screens follow the selected
  Light/Dark app theme (no forced dark, no hardcoded dark
  palette constants); FLAG_SECURE only on Phone Lock &
  Security (PIN/Pattern) and Gemini API key entry.

## v1.5.26 — Overlay guard, wake re-arm, Brain learning, GF avatar

- External dark overlay hard-blocked while MainActivity is
  foreground (started or resumed); wake hard-paused through
  Live/TTS speech + 1200ms echo cooldown; constant-level
  fan/TV hits never trigger; Live never auto-starts on
  launch/resume.
- Manual mic stop follows the voice-sleep path: stops Live
  only and re-arms the wake service (green mic dot stays);
  only the Settings wake toggle stops it.
- "Normal Mode" pill removed from Home/Brain/Chat headers;
  settings gear fixed 44dp circle. Wake sensitivity is a
  3-level Low/Balanced/High selector; GF mood presets
  removed (natural emotion adaptation, hard safety limit
  unchanged).
- PIN/Pattern save confirmation + persistent status card.
  Permission checklist minimal (Mic/Notifications/
  Accessibility); optional permissions on-demand only.
- Nova Brain auto-learns from Chat and Live turns in both
  modes (flash-lite extraction, dedupe, scope-isolated),
  explicit "yaad rakhna" saves instantly with confirmation.
- GF Mode Home shows a portrait character stage (breathing,
  speaking aura, listening ring) with a Settings photo
  picker stored app-private as filesDir/gf_avatar.png.

## v1.5.27 — Persona switch + GF phone control (66 tools)

- Deterministic mode-switch intercept before/alongside the LLM in
  both Live voice transcription and Chat text: "normal mode",
  "simple mode", "assistant mode", "normal me switch", "simple me
  switch", "gf mode band", "gf band karo", "exit gf" (plus the
  older "simple mode me switch ho jao" / "normal mode me aa jao" /
  "switch to normal mode" / "exit gf mode") switch GF -> Normal;
  "gf mode", "girlfriend mode", "gf me switch", "girlfriend me
  switch" (plus "gf mode me switch ho jao" / "girlfriend mode on
  karo" / "switch to gf mode" / "jaan mode") switch Normal -> GF.
  A switch persists NovaPersonaMode in DataStore, updates the
  StateFlow, tears down and reconnects the Live WebSocket with the
  new prompt/voice/tools, and swaps the Home UI + chat thread
  immediately. Sentences merely mentioning a mode never switch.
- New tool #66 `switch_persona_mode(mode=NORMAL|GF)`, declared in
  both modes (even with GF phone control toggled off, it is the
  one declaration still sent, so GF is never a trap). It takes no
  `confirmed` argument; execution runs the same switch path as
  the intercept. Total declared tools: 66.
- GF phone control ON by default (`allowPhoneControlInGfMode`):
  a saved OFF auto-migrates to ON once (migration flag), after
  which the Settings toggle can turn it off again and it sticks.
  GF mode exposes the full 66 tools and executes them in her GF
  tone — never "khud open kar lo" while enabled. Chat history and
  GF memory stay strictly separate from Normal mode.
