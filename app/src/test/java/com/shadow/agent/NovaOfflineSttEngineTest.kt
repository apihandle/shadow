package com.shadow.agent

import android.speech.RecognitionListener
import com.shadow.agent.language.NovaLanguage
import com.shadow.agent.offline.NovaOfflineSttEngine
import com.shadow.agent.offline.OfflineSttLogic
import com.shadow.agent.offline.SttBranch
import com.shadow.agent.offline.SttRequest
import com.shadow.agent.offline.SttSession
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Offline STT pure logic: branch choice, language tag, honest
 * Hinglish errors, transcript picking, offline takeover rule.
 * Plain JUnit — no Android, no Bundle.
 */
class NovaOfflineSttLogicTest {

    @Test
    fun `branch matrix on-device prefer-offline unavailable`() {
        // API 31+ with on-device recognizer wins.
        assertEquals(
            SttBranch.ON_DEVICE,
            OfflineSttLogic.branch(31, true, true)
        )
        assertEquals(
            SttBranch.ON_DEVICE,
            OfflineSttLogic.branch(35, true, false)
        )
        // API 31+ without on-device falls back if recognition
        // exists at all.
        assertEquals(
            SttBranch.PREFER_OFFLINE,
            OfflineSttLogic.branch(31, false, true)
        )
        // Pre-31 never gets on-device, even if claimed.
        assertEquals(
            SttBranch.PREFER_OFFLINE,
            OfflineSttLogic.branch(30, true, true)
        )
        assertEquals(
            SttBranch.PREFER_OFFLINE,
            OfflineSttLogic.branch(26, false, true)
        )
        // Nothing available: honest unavailable.
        assertEquals(
            SttBranch.UNAVAILABLE,
            OfflineSttLogic.branch(35, false, false)
        )
        assertEquals(
            SttBranch.UNAVAILABLE,
            OfflineSttLogic.branch(26, false, false)
        )
    }

    @Test
    fun `language tag hinglish hindi hi-IN english en-IN`() {
        assertEquals(
            "hi-IN",
            OfflineSttLogic.languageTag(NovaLanguage.HINGLISH)
        )
        assertEquals(
            "hi-IN",
            OfflineSttLogic.languageTag(NovaLanguage.HINDI)
        )
        assertEquals(
            "en-IN",
            OfflineSttLogic.languageTag(NovaLanguage.ENGLISH)
        )
    }

    @Test
    fun `language pack errors name missing pack and typing`() {
        for (code in listOf(12, 13)) {
            val message = OfflineSttLogic.errorMessage(code)
            assertTrue(
                message,
                message.contains(
                    "offline Hindi voice pack installed nahi hai",
                    ignoreCase = true
                )
            )
            assertTrue(
                message,
                message.contains(
                    "type karke command do",
                    ignoreCase = true
                )
            )
        }
    }

    @Test
    fun `no-match timeout and permission messages are honest`() {
        for (code in listOf(6, 7)) {
            val message = OfflineSttLogic.errorMessage(code)
            assertTrue(
                message,
                message.contains(
                    "dobara bolo ya type karo",
                    ignoreCase = true
                )
            )
        }
        val permission = OfflineSttLogic.errorMessage(9)
        assertTrue(
            permission,
            permission.contains("mic permission", ignoreCase = true)
        )
        // Every known code (and unknown ones) says something
        // actionable; none is blank.
        for (code in 1..13) {
            assertTrue(
                "code $code",
                OfflineSttLogic.errorMessage(code).isNotBlank()
            )
        }
        assertTrue(OfflineSttLogic.errorMessage(999).isNotBlank())
        assertTrue(OfflineSttLogic.errorMessage(0).isNotBlank())
    }

    @Test
    fun `pickBest uses highest confidence when usable`() {
        assertEquals(
            "torch on karo",
            OfflineSttLogic.pickBestTranscript(
                listOf("torch band karo", "torch on karo"),
                floatArrayOf(0.2f, 0.9f)
            )
        )
        assertEquals(
            "pehla",
            OfflineSttLogic.pickBestTranscript(
                listOf("pehla", "dusra"),
                floatArrayOf(0.9f, 0.2f)
            )
        )
    }

    @Test
    fun `pickBest falls back to first non-blank or null`() {
        // No confidences: first non-blank, trimmed.
        assertEquals(
            "hello",
            OfflineSttLogic.pickBestTranscript(
                listOf("", "  ", "  hello  ", "world"), null
            )
        )
        // Mismatched confidence size: ignored.
        assertEquals(
            "hello",
            OfflineSttLogic.pickBestTranscript(
                listOf("hello", "world"), floatArrayOf(0.1f)
            )
        )
        // All-zero confidences: ignored.
        assertEquals(
            "hello",
            OfflineSttLogic.pickBestTranscript(
                listOf("hello", "world"),
                floatArrayOf(0f, 0f)
            )
        )
        // Nothing usable: null, never a fake transcript.
        assertNull(
            OfflineSttLogic.pickBestTranscript(emptyList(), null)
        )
        assertNull(
            OfflineSttLogic.pickBestTranscript(
                listOf("", "   "), floatArrayOf(0.5f, 0.9f)
            )
        )
    }

    @Test
    fun `shouldUseOfflineStt truth table key rows`() {
        // Live connected always wins.
        assertFalse(
            OfflineSttLogic.shouldUseOfflineStt(
                isOnline = false,
                liveConnected = true,
                hasApiKey = false
            )
        )
        assertFalse(
            OfflineSttLogic.shouldUseOfflineStt(
                isOnline = true,
                liveConnected = true,
                hasApiKey = true
            )
        )
        // Offline and not connected: offline STT, key or not.
        assertTrue(
            OfflineSttLogic.shouldUseOfflineStt(
                isOnline = false,
                liveConnected = false,
                hasApiKey = true
            )
        )
        assertTrue(
            OfflineSttLogic.shouldUseOfflineStt(
                isOnline = false,
                liveConnected = false,
                hasApiKey = false
            )
        )
        // Online, not connected, no key: offline STT.
        assertTrue(
            OfflineSttLogic.shouldUseOfflineStt(
                isOnline = true,
                liveConnected = false,
                hasApiKey = false
            )
        )
        // Online with a key: Live path, not offline STT.
        assertFalse(
            OfflineSttLogic.shouldUseOfflineStt(
                isOnline = true,
                liveConnected = false,
                hasApiKey = true
            )
        )
    }
}

/** Recording fake session: no recognizer, no Bundle. */
private class FakeSttSession : SttSession {
    var listener: RecognitionListener? = null
    val requests = mutableListOf<SttRequest>()
    var cancelCount = 0
    var destroyCount = 0

    override fun setRecognitionListener(
        listener: RecognitionListener
    ) {
        this.listener = listener
    }

    override fun startListening(request: SttRequest) {
        requests += request
    }

    override fun cancel() {
        cancelCount++
    }

    override fun destroy() {
        destroyCount++
    }
}

/** Records engine callbacks for assertions. */
private class CallbackRecorder {
    val partials = mutableListOf<String>()
    val finals = mutableListOf<String>()
    val errors = mutableListOf<String>()
    var readyCount = 0

    fun start(engine: NovaOfflineSttEngine) =
        engine.start(
            onPartial = { partials += it },
            onFinal = { finals += it },
            onError = { errors += it },
            onReady = { readyCount++ }
        )
}

/**
 * Engine wiring with fake sessions/factory and an Unconfined
 * dispatcher (inline dispatch, like Main.immediate on the
 * main thread). Robolectric only supplies the Context
 * instance; the engine never touches it on fake paths.
 */
@RunWith(RobolectricTestRunner::class)
class NovaOfflineSttEngineTest {

    private class Harness(
        val engine: NovaOfflineSttEngine,
        val sessions: MutableList<FakeSttSession>,
        val branches: MutableList<SttBranch>
    )

    private fun harness(
        sdkInt: Int = 34,
        onDevice: Boolean = true,
        recognition: Boolean = true,
        language: NovaLanguage = NovaLanguage.HINGLISH,
        factoryReturnsNull: Boolean = false
    ): Harness {
        val sessions = mutableListOf<FakeSttSession>()
        val branches = mutableListOf<SttBranch>()
        val engine = NovaOfflineSttEngine(
            context = RuntimeEnvironment.getApplication(),
            languageProvider = { language },
            dispatcher = Dispatchers.Unconfined,
            sdkInt = sdkInt,
            onDeviceAvailable = { onDevice },
            recognitionAvailable = { recognition },
            sessionFactory = { branch ->
                branches += branch
                if (factoryReturnsNull) {
                    null
                } else {
                    FakeSttSession().also { sessions += it }
                }
            }
        )
        return Harness(engine, sessions, branches)
    }

    @Test
    fun `final transcript tears down exactly once`() {
        val h = harness()
        val cb = CallbackRecorder()
        val outcome = cb.start(h.engine)

        assertEquals(
            NovaOfflineSttEngine.StartOutcome.STARTED, outcome
        )
        assertEquals(listOf(SttBranch.ON_DEVICE), h.branches)
        assertEquals(1, h.sessions.size)
        val session = h.sessions.single()
        assertTrue(session.listener != null)
        assertEquals(1, session.requests.size)
        assertEquals("hi-IN", session.requests.single().languageTag)
        assertTrue(session.requests.single().preferOffline)
        assertTrue(session.requests.single().partialResults)
        assertTrue(h.engine.isListening.value)

        h.engine.handleResults(
            listOf("torch band karo", "torch on karo"),
            floatArrayOf(0.2f, 0.9f)
        )
        assertEquals(listOf("torch on karo"), cb.finals)
        assertTrue(cb.errors.isEmpty())
        assertEquals(1, session.destroyCount)
        assertEquals(0, session.cancelCount)
        assertFalse(h.engine.isListening.value)

        // Second terminal callbacks neither re-destroy nor
        // re-fire.
        h.engine.handleResults(listOf("dobara"), null)
        h.engine.handleError(7)
        assertEquals(listOf("torch on karo"), cb.finals)
        assertTrue(cb.errors.isEmpty())
        assertEquals(1, session.destroyCount)
    }

    @Test
    fun `error tears down once and reports hinglish message`() {
        val h = harness()
        val cb = CallbackRecorder()
        assertEquals(
            NovaOfflineSttEngine.StartOutcome.STARTED,
            cb.start(h.engine)
        )

        h.engine.handleError(7)

        assertTrue(cb.finals.isEmpty())
        assertEquals(1, cb.errors.size)
        assertTrue(
            cb.errors.single().contains(
                "dobara bolo ya type karo", ignoreCase = true
            )
        )
        assertEquals(1, h.sessions.single().destroyCount)
        assertFalse(h.engine.isListening.value)

        h.engine.handleError(7)
        assertEquals(1, cb.errors.size)
        assertEquals(1, h.sessions.single().destroyCount)
    }

    @Test
    fun `blank results become no-match error not fake final`() {
        val h = harness()
        val cb = CallbackRecorder()
        cb.start(h.engine)

        h.engine.handleResults(listOf("", "  "), null)

        assertTrue(cb.finals.isEmpty())
        assertEquals(1, cb.errors.size)
        assertEquals(
            OfflineSttLogic.errorMessage(7), cb.errors.single()
        )
        assertEquals(1, h.sessions.single().destroyCount)
        assertFalse(h.engine.isListening.value)
    }

    @Test
    fun `cancel cancels and destroys with no callbacks after`() {
        val h = harness()
        val cb = CallbackRecorder()
        cb.start(h.engine)
        assertTrue(h.engine.isListening.value)

        h.engine.cancel()

        val session = h.sessions.single()
        assertEquals(1, session.cancelCount)
        assertEquals(1, session.destroyCount)
        assertFalse(h.engine.isListening.value)

        // Late recognizer callbacks after cancel stay silent.
        h.engine.handleResults(listOf("torch on karo"), null)
        h.engine.handleError(7)
        h.engine.handlePartial(listOf("torch"), null)
        assertTrue(cb.finals.isEmpty())
        assertTrue(cb.errors.isEmpty())
        assertTrue(cb.partials.isEmpty())

        // Idempotent: second cancel/destroy add nothing.
        h.engine.cancel()
        h.engine.destroy()
        assertEquals(1, session.cancelCount)
        assertEquals(1, session.destroyCount)
    }

    @Test
    fun `destroy tears down active session idempotently`() {
        val h = harness()
        val cb = CallbackRecorder()
        cb.start(h.engine)

        h.engine.destroy()
        h.engine.destroy()

        val session = h.sessions.single()
        assertEquals(1, session.cancelCount)
        assertEquals(1, session.destroyCount)
        assertFalse(h.engine.isListening.value)
        assertTrue(cb.finals.isEmpty())
        assertTrue(cb.errors.isEmpty())
    }

    @Test
    fun `unavailable creates no session and errors honestly`() {
        val h = harness(onDevice = false, recognition = false)
        val cb = CallbackRecorder()

        val outcome = cb.start(h.engine)

        assertEquals(
            NovaOfflineSttEngine.StartOutcome.UNAVAILABLE, outcome
        )
        assertTrue(h.branches.isEmpty())
        assertTrue(h.sessions.isEmpty())
        assertEquals(1, cb.errors.size)
        assertTrue(
            cb.errors.single().contains(
                "type karke command do", ignoreCase = true
            )
        )
        assertTrue(cb.finals.isEmpty())
        assertFalse(h.engine.isListening.value)
    }

    @Test
    fun `factory returning null is the unavailable path`() {
        val h = harness(factoryReturnsNull = true)
        val cb = CallbackRecorder()

        val outcome = cb.start(h.engine)

        assertEquals(
            NovaOfflineSttEngine.StartOutcome.UNAVAILABLE, outcome
        )
        assertEquals(listOf(SttBranch.ON_DEVICE), h.branches)
        assertTrue(h.sessions.isEmpty())
        assertEquals(1, cb.errors.size)
        assertFalse(h.engine.isListening.value)
    }

    @Test
    fun `second start while listening is already listening`() {
        val h = harness()
        val first = CallbackRecorder()
        val second = CallbackRecorder()

        assertEquals(
            NovaOfflineSttEngine.StartOutcome.STARTED,
            first.start(h.engine)
        )
        assertEquals(
            NovaOfflineSttEngine.StartOutcome.ALREADY_LISTENING,
            second.start(h.engine)
        )
        assertEquals(1, h.sessions.size)
        assertEquals(1, h.branches.size)
        assertTrue(second.errors.isEmpty())
        assertTrue(h.engine.isListening.value)
    }

    @Test
    fun `partial and ready do not tear the session down`() {
        val h = harness()
        val cb = CallbackRecorder()
        cb.start(h.engine)

        h.engine.handleReady()
        h.engine.handlePartial(
            listOf("torch band", "torch on"),
            floatArrayOf(0.1f, 0.8f)
        )
        h.engine.handlePartial(listOf(""), null)

        assertEquals(1, cb.readyCount)
        assertEquals(listOf("torch on"), cb.partials)
        assertEquals(0, h.sessions.single().destroyCount)
        assertTrue(h.engine.isListening.value)
        assertTrue(cb.finals.isEmpty())
        assertTrue(cb.errors.isEmpty())
    }

    @Test
    fun `pre-31 english uses prefer-offline en-IN request`() {
        val h = harness(
            sdkInt = 30,
            onDevice = true,
            recognition = true,
            language = NovaLanguage.ENGLISH
        )
        val cb = CallbackRecorder()

        assertEquals(
            NovaOfflineSttEngine.StartOutcome.STARTED,
            cb.start(h.engine)
        )
        assertEquals(
            listOf(SttBranch.PREFER_OFFLINE), h.branches
        )
        assertEquals(
            "en-IN",
            h.sessions.single().requests.single().languageTag
        )
        assertTrue(
            h.sessions.single().requests.single().preferOffline
        )
    }
}
