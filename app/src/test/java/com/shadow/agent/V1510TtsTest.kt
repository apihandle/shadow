package com.shadow.agent

import com.shadow.agent.language.NovaLanguage
import com.shadow.agent.study.AudioQuizLogic
import com.shadow.agent.tts.TtsLifecycle
import com.shadow.agent.tts.TtsLocaleLogic
import com.shadow.agent.tts.TtsSpeechSanitizer
import com.shadow.agent.tts.UtteranceFocusTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.10 Feature 3 logic: offline TTS locale mapping,
 * secret-speech sanitizer, engine lifecycle, ducking-focus
 * accounting, and Audio Quiz rating mapping. Pure JVM — the
 * Android TextToSpeech wrapper itself is device-verified.
 */
class V1510TtsTest {

    // ---- Locale mapping ------------------------------------------

    @Test
    fun `hinglish and hindi speak hi-IN english speaks en-IN`() {
        assertEquals(
            "hi-IN",
            TtsLocaleLogic.localeTagFor(NovaLanguage.HINGLISH)
        )
        assertEquals(
            "hi-IN",
            TtsLocaleLogic.localeTagFor(NovaLanguage.HINDI)
        )
        assertEquals(
            "en-IN",
            TtsLocaleLogic.localeTagFor(NovaLanguage.ENGLISH)
        )
        assertEquals(
            "hi",
            TtsLocaleLogic.localeFor(NovaLanguage.HINDI).language
        )
        assertEquals(
            "IN",
            TtsLocaleLogic.localeFor(NovaLanguage.ENGLISH).country
        )
    }

    @Test
    fun `locale fallbacks try exact voice then language`() {
        assertEquals(
            listOf("hi-IN", "hi"),
            TtsLocaleLogic.fallbackTags(NovaLanguage.HINGLISH)
        )
        assertEquals(
            listOf("en-IN", "en-US", "en"),
            TtsLocaleLogic.fallbackTags(NovaLanguage.ENGLISH)
        )
    }

    @Test
    fun `applied per-app locale tag maps to tts tag`() {
        assertEquals(
            "hi-IN", TtsLocaleLogic.localeTagForAppliedTag("hi-Latn")
        )
        assertEquals(
            "hi-IN", TtsLocaleLogic.localeTagForAppliedTag("hi")
        )
        assertEquals(
            "en-IN", TtsLocaleLogic.localeTagForAppliedTag("en")
        )
        assertEquals(
            "en-IN",
            TtsLocaleLogic.localeTagForAppliedTag("en-IN,hi")
        )
        // Unknown/blank: Nova default audience language.
        assertEquals(
            "hi-IN", TtsLocaleLogic.localeTagForAppliedTag(null)
        )
        assertEquals(
            "hi-IN", TtsLocaleLogic.localeTagForAppliedTag("")
        )
    }

    // ---- Sanitizer: refusal --------------------------------------

    @Test
    fun `otp utterances are refused outright`() {
        for (text in listOf(
            "Tumhara OTP is 482910",
            "482910 is your OTP, do not share",
            "Verification code: 123456",
            "UPI PIN 4321 hai",
            "CVV 123"
        )) {
            val result = TtsSpeechSanitizer.sanitize(text)
            assertTrue(text, result.isRefused)
            assertEquals(
                TtsSpeechSanitizer.REASON_SENSITIVE,
                result.refusedReason
            )
        }
    }

    @Test
    fun `password and card utterances are refused`() {
        for (text in listOf(
            "password is hunter2",
            "Password: correcthorsebatterystaple",
            "pwd=secret123",
            "Card 4111 1111 1111 1111 hai",
            "Number 4111111111111111"
        )) {
            assertTrue(
                text,
                TtsSpeechSanitizer.sanitize(text).isRefused
            )
        }
    }

    @Test
    fun `blank is refused as empty`() {
        assertEquals(
            TtsSpeechSanitizer.REASON_EMPTY,
            TtsSpeechSanitizer.sanitize("  ").refusedReason
        )
        assertTrue(TtsSpeechSanitizer.sanitize(null).isRefused)
    }

    // ---- Sanitizer: redaction + pass-through ---------------------

    @Test
    fun `upi id is redacted not refused`() {
        val result = TtsSpeechSanitizer.sanitize(
            "Payment vikash@okhdfcbank par bhejo"
        )
        assertFalse(result.isRefused)
        assertFalse(result.textToSpeak!!.contains("okhdfcbank"))
        assertTrue(result.textToSpeak.contains("hidden"))
    }

    @Test
    fun `ordinary study and command text passes untouched`() {
        for (text in listOf(
            "Torch on ho gaya.",
            "Battery 82 percent hai.",
            "Bharat 1947 me azaad hua.",
            "Photosynthesis me paudhe khana banate hain."
        )) {
            val result = TtsSpeechSanitizer.sanitize(text)
            assertFalse(text, result.isRefused)
            assertEquals(text, result.textToSpeak)
        }
        // Keyword with no credential value / postal PIN code:
        // never refused (shared redactor may mask the digits,
        // which is safe-side, but the card still speaks).
        for (text in listOf(
            "Password is important, kisi ko mat batao.",
            "PIN code 110001 Delhi ka hai."
        )) {
            assertFalse(
                text,
                TtsSpeechSanitizer.sanitize(text).isRefused
            )
        }
    }

    @Test
    fun `markdown stripped and long text capped`() {
        val result = TtsSpeechSanitizer.sanitize(
            "**Bold** #heading `code`"
        )
        assertEquals("Bold heading code", result.textToSpeak)

        val long = TtsSpeechSanitizer.sanitize(
            "shabd ".repeat(400)
        )
        assertFalse(long.isRefused)
        assertTrue(
            long.textToSpeak!!.length <=
                TtsSpeechSanitizer.MAX_SPEAK_CHARS
        )
    }

    // ---- Lifecycle -----------------------------------------------

    @Test
    fun `lifecycle inits once and becomes ready`() {
        val lifecycle = TtsLifecycle()
        assertEquals(TtsLifecycle.State.IDLE, lifecycle.state)
        val gen = lifecycle.requestInit(nowMs = 0L)
        assertTrue(gen != null)
        // Second request while initialising: no double init.
        assertNull(lifecycle.requestInit(nowMs = 1L))
        assertTrue(
            lifecycle.onInitResult(gen!!, success = true, nowMs = 2L)
        )
        assertEquals(TtsLifecycle.State.READY, lifecycle.state)
        assertNull(lifecycle.requestInit(nowMs = 3L))
    }

    @Test
    fun `init failure is unavailable with retry cooldown`() {
        val lifecycle = TtsLifecycle()
        val gen = lifecycle.requestInit(nowMs = 0L)!!
        assertTrue(
            lifecycle.onInitResult(gen, success = false, nowMs = 10L)
        )
        assertEquals(
            TtsLifecycle.State.UNAVAILABLE, lifecycle.state
        )
        // Within cooldown: graceful fallback, no init loop.
        assertNull(lifecycle.requestInit(nowMs = 1_000L))
        // After cooldown (voice may have been installed): retry.
        val retry = lifecycle.requestInit(
            nowMs = 10L + TtsLifecycle.UNAVAILABLE_RETRY_MS
        )
        assertTrue(retry != null)
        assertTrue(
            lifecycle.onInitResult(
                retry!!, success = true, nowMs = 70_000L
            )
        )
        assertEquals(TtsLifecycle.State.READY, lifecycle.state)
    }

    @Test
    fun `shutdown is idempotent and allows lazy re-init`() {
        val lifecycle = TtsLifecycle()
        assertFalse(lifecycle.shutdown()) // already idle
        val gen = lifecycle.requestInit(nowMs = 0L)!!
        lifecycle.onInitResult(gen, success = true, nowMs = 1L)
        assertTrue(lifecycle.shutdown())
        assertEquals(TtsLifecycle.State.IDLE, lifecycle.state)
        assertFalse(lifecycle.shutdown())
        // Next speak re-initialises with a fresh generation.
        val gen2 = lifecycle.requestInit(nowMs = 2L)
        assertTrue(gen2 != null && gen2 != gen)
    }

    @Test
    fun `stale init callback after shutdown is ignored`() {
        val lifecycle = TtsLifecycle()
        val gen = lifecycle.requestInit(nowMs = 0L)!!
        lifecycle.shutdown()
        assertFalse(
            lifecycle.onInitResult(gen, success = true, nowMs = 1L)
        )
        assertEquals(TtsLifecycle.State.IDLE, lifecycle.state)
    }

    @Test
    fun `ready engine with no voice marks unavailable`() {
        val lifecycle = TtsLifecycle()
        val gen = lifecycle.requestInit(nowMs = 0L)!!
        lifecycle.onInitResult(gen, success = true, nowMs = 1L)
        assertTrue(lifecycle.markUnavailable(gen, nowMs = 2L))
        assertEquals(
            TtsLifecycle.State.UNAVAILABLE, lifecycle.state
        )
        // Stale generation cannot mark a newer engine.
        assertFalse(lifecycle.markUnavailable(gen + 99, nowMs = 3L))
    }

    // ---- Focus accounting ----------------------------------------

    @Test
    fun `focus acquired for first released after last utterance`() {
        val tracker = UtteranceFocusTracker()
        assertTrue(tracker.onUtteranceDispatched("a"))
        assertFalse(tracker.onUtteranceDispatched("b"))
        assertEquals(2, tracker.activeCount)
        assertFalse(tracker.onUtteranceFinished("a"))
        assertTrue(tracker.onUtteranceFinished("b"))
        assertEquals(0, tracker.activeCount)
    }

    @Test
    fun `duplicate finish and idle stop never double release`() {
        val tracker = UtteranceFocusTracker()
        assertFalse(tracker.onStopAll())
        assertTrue(tracker.onUtteranceDispatched("a"))
        assertTrue(tracker.onUtteranceFinished("a"))
        // onDone + onError race for the same utterance.
        assertFalse(tracker.onUtteranceFinished("a"))
        assertFalse(tracker.onStopAll())
    }

    @Test
    fun `stop all releases held focus exactly once`() {
        val tracker = UtteranceFocusTracker()
        tracker.onUtteranceDispatched("a")
        tracker.onUtteranceDispatched("b")
        assertTrue(tracker.onStopAll())
        assertEquals(0, tracker.activeCount)
        assertFalse(tracker.onStopAll())
        // Fresh utterance after stop acquires again.
        assertTrue(tracker.onUtteranceDispatched("c"))
    }

    // ---- Audio Quiz ----------------------------------------------

    @Test
    fun `quiz rating maps to sm2 quality`() {
        assertEquals(
            3, AudioQuizLogic.qualityFor(AudioQuizLogic.Rating.HARD)
        )
        assertEquals(
            4, AudioQuizLogic.qualityFor(AudioQuizLogic.Rating.GOOD)
        )
        assertEquals(
            5, AudioQuizLogic.qualityFor(AudioQuizLogic.Rating.EASY)
        )
    }

    @Test
    fun `quiz pause defaults to four seconds and clamps`() {
        assertEquals(4_000L, AudioQuizLogic.DEFAULT_PAUSE_MS)
        assertTrue(
            AudioQuizLogic.PAUSE_OPTIONS_MS
                .contains(AudioQuizLogic.DEFAULT_PAUSE_MS)
        )
        assertEquals(
            1_000L, AudioQuizLogic.normalizedPauseMs(10L)
        )
        assertEquals(
            15_000L, AudioQuizLogic.normalizedPauseMs(999_000L)
        )
        assertEquals(
            4_000L, AudioQuizLogic.normalizedPauseMs(4_000L)
        )
    }
}
