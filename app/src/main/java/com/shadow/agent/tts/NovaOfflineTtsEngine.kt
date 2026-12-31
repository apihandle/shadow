package com.shadow.agent.tts

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.shadow.agent.language.NovaLanguage
import com.shadow.agent.superassistant.AudioDucker
import com.shadow.agent.superassistant.SuperAssistantLogic
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Offline on-device TTS fallback (v1.5.10 Feature 3).
 *
 * Wraps the system [TextToSpeech] engine (zero APK bloat, zero
 * quota): lazy-initialised on the first utterance only, speaks
 * LocalCommandRouter confirmations when Gemini Live is not
 * connected, and powers the hands-free SM-2 Audio Flashcard Quiz.
 *
 * Zero-Harm rules honoured here:
 * - Locale syncs with v1.5.8 per-app language (hi-IN / en-IN).
 * - AudioAttributes USAGE_ASSISTANT + CONTENT_TYPE_SPEECH, and
 *   AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK via the existing
 *   [AudioDucker], acquired around utterances and abandoned when
 *   the last one finishes / on stop.
 * - [TtsSpeechSanitizer] refuses OTP / card / password utterances
 *   outright and redacts other sensitive spans — secrets are
 *   never vocalised.
 * - [stop] is immediate and idempotent (barge-in, double
 *   Volume-Down emergency stop, quiz stop); [shutdown] tears the
 *   engine down deterministically and the next [speak] lazily
 *   re-initialises.
 * - No system TTS voice installed = graceful text-only fallback:
 *   [speak] reports [SpeakResult.UNAVAILABLE], callers keep their
 *   on-screen text, nothing crashes or hangs.
 *
 * Pure decision logic ([TtsLocaleLogic], [TtsSpeechSanitizer],
 * [TtsLifecycle], [UtteranceFocusTracker]) is JVM-testable; this
 * class is the only Android piece.
 */

/** NovaLanguage / per-app locale -> TTS locale mapping (pure). */
object TtsLocaleLogic {

    const val HINDI_TAG = "hi-IN"
    const val ENGLISH_TAG = "en-IN"

    /**
     * Hinglish and Hindi both speak with the hi-IN voice (Roman
     * Hindi is read acceptably by it, and it is the only Hindi
     * voice Android ships); English uses en-IN.
     */
    fun localeTagFor(language: NovaLanguage): String =
        when (language) {
            NovaLanguage.ENGLISH -> ENGLISH_TAG
            NovaLanguage.HINGLISH, NovaLanguage.HINDI -> HINDI_TAG
        }

    fun localeFor(language: NovaLanguage): Locale =
        Locale.forLanguageTag(localeTagFor(language))

    /**
     * Ordered voices to try when the exact locale is missing on
     * the device: exact, then any voice for the language.
     */
    fun fallbackTags(language: NovaLanguage): List<String> =
        when (language) {
            NovaLanguage.ENGLISH ->
                listOf(ENGLISH_TAG, "en-US", "en")
            NovaLanguage.HINGLISH, NovaLanguage.HINDI ->
                listOf(HINDI_TAG, "hi")
        }

    /**
     * Maps the applied per-app locale tag (AppCompat
     * `toLanguageTags()`, e.g. "hi-Latn", "hi", "en") to a TTS
     * locale tag. Unknown/blank falls back to hi-IN, Nova's
     * default audience language.
     */
    fun localeTagForAppliedTag(appliedTag: String?): String {
        val first = appliedTag
            ?.substringBefore(',')
            ?.trim()
            ?.lowercase()
            .orEmpty()
        return if (first.startsWith("en")) ENGLISH_TAG else HINDI_TAG
    }
}

/**
 * Decides what may be spoken aloud (pure).
 *
 * Hard refusal (whole utterance dropped) for labelled OTP / PIN /
 * CVV / verification codes, labelled passwords, and card numbers
 * — speaking even the surrounding sentence risks leaking context.
 * Other sensitive spans (UPI id, account number, masked tail,
 * banking amount) are redacted via the existing
 * [SuperAssistantLogic.redactNotificationText] and the rest is
 * spoken with a "hidden" placeholder. Ordinary study/command
 * text — including years, amounts with no banking context, and
 * the word "password" with no value — passes untouched.
 */
object TtsSpeechSanitizer {

    /** Utterances are capped; confirmations/cards are short. */
    const val MAX_SPEAK_CHARS = 1_200

    const val REASON_EMPTY = "empty"
    const val REASON_SENSITIVE = "sensitive"

    data class Result(
        /** Text safe to speak, or null when refused. */
        val textToSpeak: String?,
        /** [REASON_EMPTY] / [REASON_SENSITIVE] when refused. */
        val refusedReason: String? = null
    ) {
        val isRefused: Boolean get() = textToSpeak == null
    }

    // "OTP is 482910", "verification code: 123456", "UPI PIN 4321",
    // "CVV 123". Bare "pin" excludes "PIN code 110001" (postal).
    private val labelledCode = Regex(
        """(?i)\b(otp|one[\s-]?time\s+(?:password|code|pin)|""" +
            """verification\s+code|2fa|two[\s-]?factor(?:\s+code)?|""" +
            """authentication\s+code|security\s+code|login\s+code|""" +
            """upi\s+pin|mpin|cvv|cvc|pin(?!\s*code))\b""" +
            """[^\d\n]{0,30}?\d{3,8}\b"""
    )

    // "482910 is your OTP", "123456 - do not share this code"
    private val codeBeforeLabel = Regex(
        """\b\d{4,8}\b(?=[^\n]{0,40}\b(?:otp|one[\s-]?time|""" +
            """verification|2fa|authentication|security\s+code|""" +
            """do\s+not\s+share)\b)""",
        RegexOption.IGNORE_CASE
    )

    // "password: hunter2" / "pwd=secret" always refuse;
    // "password is hunter2" refuses only when the value looks
    // like a credential (digit/symbol), so a flashcard saying
    // "password is important" still speaks.
    private val labelledPassword = Regex(
        """(?i)\b(password|passwd|pwd)\b""" +
            """(?:\s*(?::|=)\s*\S+|\s+is\s+(?=\S*[\d@#$%*])\S+)"""
    )

    // Grouped card numbers and bare 13-19 digit runs.
    private val groupedCard = Regex("""\b\d{4}(?:[\s-]\d{4}){2,4}\b""")
    private val bareLongDigits = Regex("""\b\d{13,19}\b""")

    private val refusalPatterns = listOf(
        labelledCode, codeBeforeLabel, labelledPassword,
        groupedCard, bareLongDigits
    )

    fun sanitize(raw: String?): Result {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return Result(null, REASON_EMPTY)
        if (refusalPatterns.any { it.containsMatchIn(trimmed) }) {
            return Result(null, REASON_SENSITIVE)
        }
        val redacted = SuperAssistantLogic
            .redactNotificationText(trimmed)
            .replace(SuperAssistantLogic.REDACTED, "hidden")
        // Strip markdown decoration TTS would read aloud.
        val cleaned = redacted
            .replace(Regex("""[*#`_]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (cleaned.isEmpty()) return Result(null, REASON_EMPTY)
        val capped = if (cleaned.length <= MAX_SPEAK_CHARS) {
            cleaned
        } else {
            cleaned.take(MAX_SPEAK_CHARS)
                .substringBeforeLast(' ', cleaned.take(MAX_SPEAK_CHARS))
                .trim()
        }
        return Result(capped)
    }
}

/**
 * Engine lifecycle state machine (pure).
 *
 * IDLE -> INITIALIZING -> READY / UNAVAILABLE; [shutdown] from
 * any state returns to IDLE so the next speak lazily
 * re-initialises. A generation counter makes stale init
 * callbacks (engine shut down / replaced mid-init) no-ops.
 * UNAVAILABLE retries at most once per [UNAVAILABLE_RETRY_MS]
 * so a missing voice never causes an init loop, but installing
 * one later is picked up without an app restart.
 */
class TtsLifecycle {

    enum class State { IDLE, INITIALIZING, READY, UNAVAILABLE }

    var state: State = State.IDLE
        private set

    var generation: Int = 0
        private set

    private var unavailableSinceMs: Long = 0L

    /**
     * Asks permission to start initialising. Returns the
     * generation the init callback must present, or null when
     * already initialising/ready, or unavailable within the
     * retry cooldown.
     */
    @Synchronized
    fun requestInit(nowMs: Long): Int? = when (state) {
        State.READY, State.INITIALIZING -> null
        State.UNAVAILABLE ->
            if (nowMs - unavailableSinceMs < UNAVAILABLE_RETRY_MS) {
                null
            } else {
                beginInit()
            }
        State.IDLE -> beginInit()
    }

    private fun beginInit(): Int {
        state = State.INITIALIZING
        generation++
        return generation
    }

    /**
     * Records an init callback. False when [gen] is stale
     * (shutdown/replaced while initialising) — caller must
     * discard that engine instance.
     */
    @Synchronized
    fun onInitResult(gen: Int, success: Boolean, nowMs: Long): Boolean {
        if (gen != generation || state != State.INITIALIZING) {
            return false
        }
        if (success) {
            state = State.READY
        } else {
            state = State.UNAVAILABLE
            unavailableSinceMs = nowMs
        }
        return true
    }

    /**
     * Init succeeded but no usable voice for the locale:
     * READY -> UNAVAILABLE (same cooldown as init failure).
     */
    @Synchronized
    fun markUnavailable(gen: Int, nowMs: Long): Boolean {
        if (gen != generation || state != State.READY) return false
        state = State.UNAVAILABLE
        unavailableSinceMs = nowMs
        return true
    }

    /**
     * Tears down to IDLE and invalidates any in-flight init
     * callback. True when there was something to tear down;
     * idempotent (second call returns false).
     */
    @Synchronized
    fun shutdown(): Boolean {
        if (state == State.IDLE) return false
        state = State.IDLE
        generation++
        return true
    }

    companion object {
        const val UNAVAILABLE_RETRY_MS = 60_000L
    }
}

/**
 * Tracks in-flight utterances so ducking focus is acquired once
 * for the first and abandoned only when the last finishes
 * (pure). Duplicate finish callbacks (done + error races) and
 * stop-when-idle never double-release.
 */
class UtteranceFocusTracker {

    private val active = mutableSetOf<String>()

    val activeCount: Int get() = active.size

    /** True when the caller must acquire audio focus now. */
    @Synchronized
    fun onUtteranceDispatched(id: String): Boolean {
        val wasEmpty = active.isEmpty()
        active.add(id)
        return wasEmpty
    }

    /** True when the caller must abandon audio focus now. */
    @Synchronized
    fun onUtteranceFinished(id: String): Boolean {
        if (!active.remove(id)) return false
        return active.isEmpty()
    }

    /** True when focus was held and must be abandoned. */
    @Synchronized
    fun onStopAll(): Boolean {
        val held = active.isNotEmpty()
        active.clear()
        return held
    }
}

/**
 * Speaking watchdog deadlines (v1.5.24, pure). A lost
 * onDone/onError used to leave isSpeaking=true forever,
 * hard-pausing wake word with no recovery (only
 * speakAndAwait had a timeout; plain speak() had none).
 * Generous per-character budget so a slow voice is never
 * cut, bounded so a stuck utterance always settles.
 */
object TtsWatchdogLogic {
    const val BASE_MS = 5_000L
    const val PER_CHAR_MS = 150L
    const val MAX_MS = 120_000L
    /** Engine-init callback deadline. */
    const val INIT_TIMEOUT_MS = 10_000L

    fun timeoutMs(textLength: Int): Long =
        (BASE_MS + textLength.coerceAtLeast(0) * PER_CHAR_MS)
            .coerceAtMost(MAX_MS)
}

/**
 * The Android engine. One instance lives in AppContainer;
 * constructing it does NOT create [TextToSpeech] — that happens
 * lazily on the first accepted utterance.
 */
class NovaOfflineTtsEngine(
    context: Context,
    private val languageProvider: () -> NovaLanguage =
        { NovaLanguage.DEFAULT }
) {

    enum class SpeakResult {
        /** Accepted (speaking now or queued behind init). */
        QUEUED,
        /** Sanitizer refused: OTP/card/password. Never spoken. */
        REFUSED_SENSITIVE,
        /** Blank after cleanup. */
        EMPTY,
        /** No system TTS voice; caller keeps text-only UI. */
        UNAVAILABLE
    }

    private val appContext = context.applicationContext
    private val ducker = AudioDucker(appContext)
    private val lifecycle = TtsLifecycle()
    private val focusTracker = UtteranceFocusTracker()

    private var tts: TextToSpeech? = null
    private var desiredLanguage: NovaLanguage? = null
    private var utteranceSeq: Long = 0L

    private data class Pending(
        val id: String,
        val text: String,
        val flush: Boolean,
        val waiter: CompletableDeferred<Boolean>?
    )

    /** Utterances waiting for engine init, FIFO, bounded. */
    private val pending = ArrayDeque<Pending>()

    /** Completion waiters for dispatched utterances. */
    private val waiters =
        mutableMapOf<String, CompletableDeferred<Boolean>>()

    private val watchdogHandler =
        Handler(Looper.getMainLooper())
    /** utterance id -> watchdog runnable (v1.5.24). */
    private val watchdogRunnables =
        mutableMapOf<String, Runnable>()
    /** utterance id -> text length, for queue deadlines. */
    private val activeTextLengths = mutableMapOf<String, Int>()
    private var initWatchdog: Runnable? = null

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    /** Null = not probed yet, false = no usable voice. */
    private val _available = MutableStateFlow<Boolean?>(null)
    val available: StateFlow<Boolean?> = _available.asStateFlow()

    val state: TtsLifecycle.State get() = lifecycle.state

    private fun currentLanguage(): NovaLanguage =
        desiredLanguage ?: languageProvider()

    /**
     * Speaks [text] after sanitising. [flush] interrupts any
     * current/queued utterance (confirmations); otherwise the
     * utterance queues behind earlier ones (quiz sequencing
     * normally uses [speakAndAwait] instead).
     */
    @Synchronized
    fun speak(text: String, flush: Boolean = false): SpeakResult =
        enqueueLocked(text, flush, waiter = null)

    /**
     * Speaks and suspends until the utterance finishes.
     * False when refused, unavailable, stopped (barge-in /
     * emergency stop / quiz stop), errored, or timed out — the
     * caller then falls back to on-screen text and never hangs.
     */
    suspend fun speakAndAwait(
        text: String,
        flush: Boolean = false
    ): Boolean {
        val waiter = CompletableDeferred<Boolean>()
        val result = synchronized(this) {
            enqueueLocked(text, flush, waiter)
        }
        if (result != SpeakResult.QUEUED) return false
        val timeoutMs = (5_000L + text.length * 120L)
            .coerceAtMost(90_000L)
        val spoken = withTimeoutOrNull(timeoutMs) { waiter.await() }
        if (spoken == null) {
            // Listener lost the utterance: stop rather than let
            // stale audio overlap the next card.
            stop()
            return false
        }
        return spoken
    }

    /** Caller must hold this object's monitor. */
    private fun enqueueLocked(
        text: String,
        flush: Boolean,
        waiter: CompletableDeferred<Boolean>?
    ): SpeakResult {
        val sanitized = TtsSpeechSanitizer.sanitize(text)
        val toSpeak = sanitized.textToSpeak ?: return when (
            sanitized.refusedReason
        ) {
            TtsSpeechSanitizer.REASON_SENSITIVE ->
                SpeakResult.REFUSED_SENSITIVE
            else -> SpeakResult.EMPTY
        }
        if (flush) stopLocked()
        val id = "nova-tts-${++utteranceSeq}"
        val item = Pending(id, toSpeak, flush, waiter)
        return when (lifecycle.state) {
            TtsLifecycle.State.READY -> {
                dispatchLocked(item)
                SpeakResult.QUEUED
            }
            TtsLifecycle.State.INITIALIZING -> {
                queuePendingLocked(item)
                SpeakResult.QUEUED
            }
            TtsLifecycle.State.IDLE,
            TtsLifecycle.State.UNAVAILABLE -> {
                val gen = lifecycle.requestInit(
                    System.currentTimeMillis()
                ) ?: return SpeakResult.UNAVAILABLE
                queuePendingLocked(item)
                startInitLocked(gen)
                SpeakResult.QUEUED
            }
        }
    }

    private fun queuePendingLocked(item: Pending) {
        // Bounded: drop the oldest stale confirmation rather
        // than speak a backlog after a slow engine init.
        while (pending.size >= MAX_PENDING) {
            pending.removeFirst().waiter?.complete(false)
        }
        pending.addLast(item)
    }

    private fun startInitLocked(gen: Int) {
        val holder = arrayOfNulls<TextToSpeech>(1)
        val created = runCatching {
            TextToSpeech(appContext) { status ->
                onInit(gen, holder[0], status)
            }
        }.getOrNull()
        if (created == null) {
            // No TTS service bound at all: graceful fallback.
            lifecycle.onInitResult(
                gen, success = false,
                nowMs = System.currentTimeMillis()
            )
            failPendingLocked()
            _available.value = false
            return
        }
        holder[0] = created
        tts = created
        // Init watchdog (v1.5.24): a lost init callback left
        // the engine INITIALIZING forever and every speak()
        // queued into nothing. Settle as unavailable instead.
        val runnable = Runnable {
            synchronized(this@NovaOfflineTtsEngine) {
                if (lifecycle.state ==
                    TtsLifecycle.State.INITIALIZING &&
                    lifecycle.onInitResult(
                        gen, success = false,
                        nowMs = System.currentTimeMillis()
                    )
                ) {
                    if (tts === created) tts = null
                    runCatching { created.shutdown() }
                    failPendingLocked()
                    _available.value = false
                }
            }
        }
        initWatchdog = runnable
        watchdogHandler.postDelayed(
            runnable, TtsWatchdogLogic.INIT_TIMEOUT_MS
        )
    }

    @Synchronized
    private fun onInit(gen: Int, engine: TextToSpeech?, status: Int) {
        initWatchdog?.let { watchdogHandler.removeCallbacks(it) }
        initWatchdog = null
        val success = status == TextToSpeech.SUCCESS && engine != null
        if (!lifecycle.onInitResult(
                gen, success, System.currentTimeMillis()
            )
        ) {
            // Shut down / replaced mid-init: discard this engine.
            runCatching { engine?.shutdown() }
            return
        }
        if (!success) {
            if (tts === engine) tts = null
            runCatching { engine?.shutdown() }
            failPendingLocked()
            _available.value = false
            return
        }
        val ready = engine!!
        runCatching {
            ready.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(
                        AudioAttributes.CONTENT_TYPE_SPEECH
                    )
                    .build()
            )
        }
        if (!applyLocaleLocked(ready)) {
            // Engine exists but no hi/en voice: text fallback.
            lifecycle.markUnavailable(
                gen, System.currentTimeMillis()
            )
            if (tts === ready) tts = null
            runCatching { ready.shutdown() }
            failPendingLocked()
            _available.value = false
            return
        }
        ready.setOnUtteranceProgressListener(
            object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    _isSpeaking.value = true
                    // Started: deadline is now this utterance's
                    // own budget, not the queue-wide one.
                    if (utteranceId != null) {
                        synchronized(this@NovaOfflineTtsEngine) {
                            val len =
                                activeTextLengths[utteranceId]
                            if (len != null) {
                                armWatchdogLocked(
                                    utteranceId,
                                    TtsWatchdogLogic
                                        .timeoutMs(len)
                                )
                            }
                        }
                    }
                }

                override fun onDone(utteranceId: String?) {
                    finishUtterance(utteranceId, spoken = true)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    finishUtterance(utteranceId, spoken = false)
                }

                override fun onError(
                    utteranceId: String?,
                    errorCode: Int
                ) {
                    finishUtterance(utteranceId, spoken = false)
                }
            }
        )
        _available.value = true
        val queued = pending.toList()
        pending.clear()
        queued.forEach { dispatchLocked(it) }
    }

    /**
     * Applies the synced locale, trying fallback voices.
     * True when some voice accepted the language.
     */
    private fun applyLocaleLocked(engine: TextToSpeech): Boolean {
        for (tag in TtsLocaleLogic.fallbackTags(currentLanguage())) {
            val result = runCatching {
                engine.setLanguage(Locale.forLanguageTag(tag))
            }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
            if (result >= TextToSpeech.LANG_AVAILABLE) return true
        }
        return false
    }

    /**
     * Per-app language changed (v1.5.8): remember it and, when
     * the engine is already up, switch voice immediately. Does
     * not initialise the engine just to change language.
     */
    @Synchronized
    fun syncLanguage(language: NovaLanguage) {
        desiredLanguage = language
        val engine = tts ?: return
        if (lifecycle.state == TtsLifecycle.State.READY) {
            // Failure keeps the previous voice; speech continues.
            applyLocaleLocked(engine)
        }
    }

    private fun dispatchLocked(item: Pending) {
        val engine = tts
        if (engine == null) {
            item.waiter?.complete(false)
            return
        }
        if (item.flush) {
            // Flushed utterances may never get onDone: settle
            // their waiters and reset focus accounting first.
            waiters.values.forEach { it.complete(false) }
            waiters.clear()
            clearWatchdogsLocked()
            activeTextLengths.clear()
            if (focusTracker.onStopAll()) ducker.release()
        }
        item.waiter?.let { waiters[item.id] = it }
        if (focusTracker.onUtteranceDispatched(item.id)) {
            // AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK (AudioDucker).
            ducker.acquire()
        }
        _isSpeaking.value = true
        activeTextLengths[item.id] = item.text.length
        // Watchdog (v1.5.24): deadline covers everything
        // queued ahead of this utterance; onStart re-arms
        // with its own budget. A lost callback settles the
        // utterance instead of pausing wake forever.
        armWatchdogLocked(
            item.id,
            activeTextLengths.values.sumOf {
                TtsWatchdogLogic.timeoutMs(it)
            }.coerceAtMost(
                TtsWatchdogLogic.MAX_MS *
                    activeTextLengths.size
            )
        )
        val result = runCatching {
            engine.speak(
                item.text,
                if (item.flush) {
                    TextToSpeech.QUEUE_FLUSH
                } else {
                    TextToSpeech.QUEUE_ADD
                },
                null,
                item.id
            )
        }.getOrDefault(TextToSpeech.ERROR)
        if (result == TextToSpeech.ERROR) {
            finishUtteranceLocked(item.id, spoken = false)
        }
    }

    @Synchronized
    private fun finishUtterance(id: String?, spoken: Boolean) {
        if (id == null) return
        finishUtteranceLocked(id, spoken)
    }

    private fun finishUtteranceLocked(id: String, spoken: Boolean) {
        watchdogRunnables.remove(id)?.let {
            watchdogHandler.removeCallbacks(it)
        }
        activeTextLengths.remove(id)
        waiters.remove(id)?.complete(spoken)
        if (focusTracker.onUtteranceFinished(id)) {
            ducker.release()
        }
        if (focusTracker.activeCount == 0 && pending.isEmpty()) {
            _isSpeaking.value = false
        }
    }

    /** Caller holds the monitor. */
    private fun armWatchdogLocked(id: String, delayMs: Long) {
        watchdogRunnables.remove(id)?.let {
            watchdogHandler.removeCallbacks(it)
        }
        val runnable = Runnable {
            synchronized(this@NovaOfflineTtsEngine) {
                if (id !in activeTextLengths) return@synchronized
                // Stuck utterance: it blocks the engine queue,
                // so stop the engine and settle everything —
                // isSpeaking must never stick true.
                runCatching { tts?.stop() }
                stopLocked()
            }
        }
        watchdogRunnables[id] = runnable
        watchdogHandler.postDelayed(runnable, delayMs)
    }

    /** Caller holds the monitor. */
    private fun clearWatchdogsLocked() {
        watchdogRunnables.values.forEach {
            watchdogHandler.removeCallbacks(it)
        }
        watchdogRunnables.clear()
    }

    private fun failPendingLocked() {
        pending.forEach { it.waiter?.complete(false) }
        pending.clear()
        _isSpeaking.value = false
    }

    /**
     * Immediate stop: barge-in, double Volume-Down emergency
     * stop, quiz stop, flush. Idempotent, safe before init;
     * the engine stays warm for the next utterance.
     */
    @Synchronized
    fun stop() = stopLocked()

    private fun stopLocked() {
        clearWatchdogsLocked()
        activeTextLengths.clear()
        failPendingLocked()
        waiters.values.forEach { it.complete(false) }
        waiters.clear()
        if (focusTracker.onStopAll()) ducker.release()
        runCatching { tts?.stop() }
        _isSpeaking.value = false
    }

    /**
     * Deterministic teardown (quiz/screen exit): stop +
     * TextToSpeech.shutdown + abandon focus. Idempotent; the
     * next [speak] lazily re-initialises a fresh engine.
     */
    @Synchronized
    fun shutdown() {
        stopLocked()
        runCatching { tts?.shutdown() }
        tts = null
        lifecycle.shutdown()
        _available.value = null
    }

    companion object {
        const val MAX_PENDING = 8
    }
}
