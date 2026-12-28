package com.shadow.agent.offline

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.shadow.agent.language.NovaLanguage
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Offline speech-to-text (single-utterance push-to-talk).
 *
 * This is the input half of Nova's zero-quota offline loop:
 * offline STT -> [LocalCommandRouter] -> offline TTS
 * (NovaOfflineTtsEngine). It runs when Gemini Live is not
 * connected and either the phone is offline or no API key is
 * set (see [OfflineSttLogic.shouldUseOfflineStt]), so basic
 * commands keep working with no network and no quota burn.
 *
 * Recognition uses the system [SpeechRecognizer]: the
 * on-device recognizer on API 31+ when the device offers one,
 * otherwise the regular recognizer with EXTRA_PREFER_OFFLINE.
 * No audio is recorded to a file or saved by Nova; the
 * recognizer session exists only for one utterance and is
 * destroyed deterministically on result, error, [cancel] or
 * [NovaOfflineSttEngine.destroy] — exactly once per session,
 * even if several terminal callbacks fire.
 *
 * Honest fallback, zero fake: when no recognizer is available,
 * the offline Hindi voice pack is missing, or recognition
 * fails, the user gets a plain Hinglish message saying so and
 * is told to type the command instead. Nothing here ever
 * claims a command was heard when it was not.
 *
 * Pure decisions live in [OfflineSttLogic] (JVM-testable);
 * [NovaOfflineSttEngine] is the thin Android piece, mirroring
 * the offline TTS engine's shape.
 */

/** Which recognizer a listen attempt will use. */
enum class SttBranch {
    /** API 31+ on-device recognizer (fully offline). */
    ON_DEVICE,

    /** Regular recognizer asked to prefer offline recognition. */
    PREFER_OFFLINE,

    /** No recognizer on this device; type the command instead. */
    UNAVAILABLE
}

/** One push-to-talk listen request. */
data class SttRequest(
    val languageTag: String,
    val preferOffline: Boolean = true,
    val partialResults: Boolean = true
)

/** Pure STT decisions: branch, language, errors, transcripts. */
object OfflineSttLogic {

    /**
     * On-device only on API 31+ with an on-device recognizer
     * present; any other device with recognition available
     * gets the prefer-offline recognizer; otherwise the
     * honest unavailable path (no session is created).
     */
    fun branch(
        sdkInt: Int,
        onDeviceAvailable: Boolean,
        recognitionAvailable: Boolean
    ): SttBranch = when {
        sdkInt >= 31 && onDeviceAvailable -> SttBranch.ON_DEVICE
        recognitionAvailable -> SttBranch.PREFER_OFFLINE
        else -> SttBranch.UNAVAILABLE
    }

    /**
     * Hinglish and Hindi both listen with hi-IN (the Hindi
     * recognizer handles Roman-Hindi speech acceptably and is
     * the only Hindi voice pack Android ships); English uses
     * en-IN. Same mapping as the offline TTS voice.
     */
    fun languageTag(language: NovaLanguage): String =
        when (language) {
            NovaLanguage.ENGLISH -> "en-IN"
            NovaLanguage.HINGLISH, NovaLanguage.HINDI -> "hi-IN"
        }

    /**
     * Hinglish, honest message for a [SpeechRecognizer] error
     * code (numeric literals so this stays pure JVM logic):
     * 1 network timeout, 2 network, 3 audio, 4 server,
     * 5 client, 6 speech timeout, 7 no match, 8 recognizer
     * busy, 9 insufficient permissions, 10 too many requests,
     * 11 server disconnected, 12 language not supported,
     * 13 language unavailable. Every message ends in a real
     * next step (dobara bolo / type karo); none claims the
     * command was heard or done.
     */
    fun errorMessage(errorCode: Int): String = when (errorCode) {
        1 -> "Network timeout ho gaya, voice server tak " +
            "nahi pahunchi — dobara bolo ya type karo."
        2 -> "Network error aaya, voice recognize nahi " +
            "hui — dobara bolo ya type karo."
        3 -> "Mic se audio record nahi ho paya — " +
            "dobara bolo ya type karo."
        4 -> "Voice server se error aaya, command samajh " +
            "nahi aayi — dobara bolo ya type karo."
        5 -> "Voice recognition me gadbad ho gayi — " +
            "dobara bolo ya type karo."
        6 -> "Kuch sunai nahi diya — " +
            "dobara bolo ya type karo."
        7 -> "Command samajh nahi aayi — " +
            "dobara bolo ya type karo."
        8 -> "Voice recognizer abhi busy hai. Thodi der " +
            "baad dobara bolo ya type karo."
        9 -> "Mic permission nahi mili hai. Settings me " +
            "Nova ko mic permission do, ya type karke " +
            "command do."
        10 -> "Bahut zyada voice requests ho gayi hain. " +
            "Thodi der baad dobara bolo ya type karo."
        11 -> "Voice server se connection toot gaya — " +
            "dobara bolo ya type karo."
        12, 13 -> "Offline Hindi voice pack installed nahi " +
            "hai, isliye offline voice recognition kaam " +
            "nahi kar raha. Type karke command do, ya " +
            "Settings se Hindi voice pack download karke " +
            "dobara try karo."
        else -> "Voice recognition me error aaya " +
            "(code $errorCode) — dobara bolo ya type karo."
    }

    /**
     * Best transcript from recognizer alternatives: the
     * highest-confidence result when [confidences] is present,
     * the same size as [results], and its maximum is > 0;
     * otherwise the first non-blank result. Null when there is
     * no non-blank result at all. Returned text is trimmed.
     */
    fun pickBestTranscript(
        results: List<String>,
        confidences: FloatArray?
    ): String? {
        if (confidences != null &&
            confidences.size == results.size &&
            results.isNotEmpty()
        ) {
            val bestIndex = results.indices
                .maxByOrNull { confidences[it] }
            if (bestIndex != null &&
                confidences[bestIndex] > 0f &&
                results[bestIndex].isNotBlank()
            ) {
                return results[bestIndex].trim()
            }
        }
        return results.firstOrNull { it.isNotBlank() }?.trim()
    }

    /**
     * Offline STT takes over only when Gemini Live is not
     * connected AND (the phone is offline OR no API key is
     * set). A connected Live session always wins; online with
     * a key goes to Live, not here.
     */
    fun shouldUseOfflineStt(
        isOnline: Boolean,
        liveConnected: Boolean,
        hasApiKey: Boolean
    ): Boolean = !liveConnected && (!isOnline || !hasApiKey)
}

/**
 * One recognizer session, abstracted so the engine is
 * unit-testable with a fake. The real implementation wraps
 * [SpeechRecognizer]; see [createDefaultSttSession].
 */
interface SttSession {
    fun setRecognitionListener(listener: RecognitionListener)
    fun startListening(request: SttRequest)
    fun cancel()
    fun destroy()
}

/**
 * The Android engine. Constructing it creates no recognizer
 * and does not touch [context] — the context is only read by
 * the default availability/factory lambdas when a listen
 * actually starts (so tests can inject fakes throughout).
 *
 * All recognizer/session calls are dispatched on [dispatcher]
 * (Main.immediate in production, as [SpeechRecognizer]
 * requires the main thread). [start] must therefore be called
 * from the main thread: immediate dispatch then runs inline
 * and the returned [StartOutcome] is synchronous.
 */
class NovaOfflineSttEngine(
    context: Context,
    private val languageProvider: () -> NovaLanguage,
    private val dispatcher: CoroutineDispatcher =
        Dispatchers.Main.immediate,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    private val onDeviceAvailable: () -> Boolean = {
        runCatching {
            sdkInt >= 31 &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                SpeechRecognizer
                    .isOnDeviceRecognitionAvailable(context)
        }.getOrDefault(false)
    },
    private val recognitionAvailable: () -> Boolean = {
        runCatching {
            SpeechRecognizer.isRecognitionAvailable(context)
        }.getOrDefault(false)
    },
    private val sessionFactory: (SttBranch) -> SttSession? = {
        branch -> createDefaultSttSession(context, sdkInt, branch)
    }
) {

    enum class StartOutcome {
        /** Listening now; exactly one terminal callback follows. */
        STARTED,

        /** A session is already active; nothing new was started. */
        ALREADY_LISTENING,

        /** No recognizer; onError already fired, type instead. */
        UNAVAILABLE
    }

    private data class Callbacks(
        val onPartial: (String) -> Unit,
        val onFinal: (String) -> Unit,
        val onError: (String) -> Unit,
        val onReady: () -> Unit
    )

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    @Volatile
    private var activeSession: SttSession? = null

    @Volatile
    private var callbacks: Callbacks? = null

    /**
     * Starts one push-to-talk utterance. Call from the main
     * thread (see class KDoc). [onPartial] may fire several
     * times; exactly one of [onFinal]/[onError] fires unless
     * [cancel]/[destroy] ends the session first, in which
     * case neither fires. On the unavailable path no session
     * is created and [onError] fires before this returns.
     */
    fun start(
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit,
        onReady: () -> Unit = {}
    ): StartOutcome {
        var outcome = StartOutcome.UNAVAILABLE
        dispatch {
            outcome = startOnDispatcher(
                Callbacks(onPartial, onFinal, onError, onReady)
            )
        }
        return outcome
    }

    private fun startOnDispatcher(
        newCallbacks: Callbacks
    ): StartOutcome {
        if (activeSession != null) {
            return StartOutcome.ALREADY_LISTENING
        }
        val branch = OfflineSttLogic.branch(
            sdkInt = sdkInt,
            onDeviceAvailable = runCatching { onDeviceAvailable() }
                .getOrDefault(false),
            recognitionAvailable =
                runCatching { recognitionAvailable() }
                    .getOrDefault(false)
        )
        if (branch == SttBranch.UNAVAILABLE) {
            newCallbacks.onError(UNAVAILABLE_MESSAGE)
            return StartOutcome.UNAVAILABLE
        }
        val session = runCatching { sessionFactory(branch) }
            .getOrNull()
        if (session == null) {
            newCallbacks.onError(UNAVAILABLE_MESSAGE)
            return StartOutcome.UNAVAILABLE
        }
        callbacks = newCallbacks
        activeSession = session
        _isListening.value = true
        val started = runCatching {
            session.setRecognitionListener(listenerFor(session))
            session.startListening(
                SttRequest(
                    languageTag = OfflineSttLogic
                        .languageTag(languageProvider()),
                    preferOffline = true,
                    partialResults = true
                )
            )
        }.isSuccess
        if (!started) {
            // Recognizer died on start: tear down once and say
            // so honestly instead of pretending to listen.
            teardownActive(cancelFirst = false)
            newCallbacks.onError(OfflineSttLogic.errorMessage(5))
            return StartOutcome.UNAVAILABLE
        }
        return StartOutcome.STARTED
    }

    /**
     * Cancels the active utterance: session cancel + destroy,
     * [isListening] false, and no onFinal/onError afterwards.
     * Idempotent; safe when idle.
     */
    fun cancel() {
        teardownActive(cancelFirst = true)
    }

    /**
     * Deterministic teardown, same as [cancel]: the active
     * session (if any) is cancelled and destroyed exactly
     * once. Idempotent; the engine can [start] again after.
     */
    fun destroy() {
        teardownActive(cancelFirst = true)
    }

    /**
     * Captures and clears the active session/callbacks so
     * teardown happens exactly once however many terminal
     * callbacks, cancels or destroys race. Session calls are
     * dispatched; state clears synchronously so no callback
     * can fire after cancel/destroy returns. Returns the
     * captured callbacks, or null when already idle.
     */
    private fun teardownActive(cancelFirst: Boolean): Callbacks? {
        val session = activeSession
        val captured = callbacks
        activeSession = null
        callbacks = null
        _isListening.value = false
        if (session != null) {
            dispatch {
                if (cancelFirst) {
                    runCatching { session.cancel() }
                }
                runCatching { session.destroy() }
            }
        }
        return captured
    }

    private fun dispatch(block: () -> Unit) {
        // launch (not dispatcher.dispatch) so Main.immediate
        // on the main thread / Unconfined in tests runs inline.
        CoroutineScope(dispatcher).launch { block() }
    }

    // ---- RecognitionListener plumbing -------------------------
    // Internal handlers take plain lists so tests never need
    // to construct a Bundle; the listener only extracts and
    // delegates. A stale session's listener is ignored once a
    // newer session is active.

    internal fun handleReady() {
        if (activeSession == null) return
        callbacks?.onReady?.invoke()
    }

    internal fun handlePartial(
        results: List<String>,
        confidences: FloatArray?
    ) {
        if (activeSession == null) return
        val transcript = OfflineSttLogic
            .pickBestTranscript(results, confidences) ?: return
        callbacks?.onPartial?.invoke(transcript)
    }

    internal fun handleResults(
        results: List<String>,
        confidences: FloatArray?
    ) {
        if (activeSession == null) return
        val transcript = OfflineSttLogic
            .pickBestTranscript(results, confidences)
        val captured = teardownActive(cancelFirst = false)
            ?: return
        if (transcript.isNullOrBlank()) {
            captured.onError(OfflineSttLogic.errorMessage(7))
        } else {
            captured.onFinal(transcript)
        }
    }

    internal fun handleError(code: Int) {
        if (activeSession == null) return
        val captured = teardownActive(cancelFirst = false)
            ?: return
        captured.onError(OfflineSttLogic.errorMessage(code))
    }

    private fun listenerFor(session: SttSession) =
        object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (activeSession === session) handleReady()
            }

            override fun onBeginningOfSpeech() = Unit

            override fun onRmsChanged(rmsdB: Float) = Unit

            override fun onBufferReceived(buffer: ByteArray?) =
                Unit

            override fun onEndOfSpeech() = Unit

            override fun onError(error: Int) {
                if (activeSession === session) handleError(error)
            }

            override fun onResults(results: Bundle?) {
                if (activeSession !== session) return
                handleResults(
                    extractResults(results),
                    extractConfidences(results)
                )
            }

            override fun onPartialResults(
                partialResults: Bundle?
            ) {
                if (activeSession !== session) return
                handlePartial(
                    extractResults(partialResults),
                    extractConfidences(partialResults)
                )
            }

            override fun onEvent(
                eventType: Int,
                params: Bundle?
            ) = Unit
        }

    private fun extractResults(bundle: Bundle?): List<String> =
        bundle?.getStringArrayList(
            SpeechRecognizer.RESULTS_RECOGNITION
        ) ?: emptyList()

    private fun extractConfidences(
        bundle: Bundle?
    ): FloatArray? = bundle?.getFloatArray(
        SpeechRecognizer.CONFIDENCE_SCORES
    )

    private companion object {
        const val UNAVAILABLE_MESSAGE =
            "Is phone par offline voice recognition " +
                "available nahi hai. Type karke command do."
    }
}

/**
 * Default real session factory. ON_DEVICE uses the API 31+
 * on-device recognizer (guarded on both the injected sdkInt
 * and the real platform level), PREFER_OFFLINE the regular
 * recognizer. Any failure returns null, which the engine
 * turns into the honest unavailable path.
 */
private fun createDefaultSttSession(
    context: Context,
    sdkInt: Int,
    branch: SttBranch
): SttSession? = runCatching {
    val appContext = runCatching { context.applicationContext }
        .getOrNull() ?: context
    val recognizer: SpeechRecognizer = when (branch) {
        SttBranch.ON_DEVICE -> {
            if (sdkInt < 31 ||
                Build.VERSION.SDK_INT < Build.VERSION_CODES.S
            ) {
                return@runCatching null
            }
            SpeechRecognizer
                .createOnDeviceSpeechRecognizer(appContext)
        }
        SttBranch.PREFER_OFFLINE ->
            SpeechRecognizer.createSpeechRecognizer(appContext)
        SttBranch.UNAVAILABLE -> return@runCatching null
    } ?: return@runCatching null
    SpeechRecognizerSession(recognizer, appContext.packageName)
}.getOrNull()

/** [SttSession] backed by a real [SpeechRecognizer]. */
private class SpeechRecognizerSession(
    private val recognizer: SpeechRecognizer,
    private val callingPackage: String
) : SttSession {

    override fun setRecognitionListener(
        listener: RecognitionListener
    ) {
        recognizer.setRecognitionListener(listener)
    }

    override fun startListening(request: SttRequest) {
        val intent = Intent(
            RecognizerIntent.ACTION_RECOGNIZE_SPEECH
        ).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE,
                request.languageTag
            )
            putExtra(
                RecognizerIntent.EXTRA_PARTIAL_RESULTS,
                request.partialResults
            )
            putExtra(
                RecognizerIntent.EXTRA_PREFER_OFFLINE,
                request.preferOffline
            )
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(
                RecognizerIntent.EXTRA_CALLING_PACKAGE,
                callingPackage
            )
        }
        recognizer.startListening(intent)
    }

    override fun cancel() {
        recognizer.cancel()
    }

    override fun destroy() {
        recognizer.destroy()
    }
}
