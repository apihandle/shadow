package com.shadow.agent

import com.shadow.agent.ocr.OcrLogic
import com.shadow.agent.security.PrivacyShieldLogic
import com.shadow.agent.security.ScreenRecordingState
import com.shadow.agent.study.PdfStudyLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.10 Features 1+2 logic: RAM-only Study PDF bounds /
 * scrubber / text-vs-vision decision / redaction / prompts,
 * and the privacy shield's route scoping, API branching,
 * synchronous recording-state interpretation, key masking and
 * see_screen pause. (Feature 3 offline TTS is a separate
 * slice and intentionally not covered here.)
 */
class V1510PdfShieldTest {

    // ---- PDF render bounds ------------------------------------

    @Test
    fun `display render capped at 1080 longest side`() {
        // A4 portrait points scaled up to the display cap.
        assertEquals(
            763 to 1080,
            PdfStudyLogic.scaledSize(
                595, 842, PdfStudyLogic.MAX_DISPLAY_PX
            )
        )
        // Oversized poster page scaled down, never above cap.
        val (w, h) = PdfStudyLogic.scaledSize(
            4000, 3000, PdfStudyLogic.MAX_DISPLAY_PX
        )
        assertEquals(1080, w)
        assertEquals(810, h)
        assertTrue(w <= 1080 && h <= 1080)
    }

    @Test
    fun `gemini render capped at 720 longest side`() {
        assertEquals(
            509 to 720,
            PdfStudyLogic.scaledSize(
                595, 842, PdfStudyLogic.MAX_GEMINI_PX
            )
        )
        val (w, h) = PdfStudyLogic.scaledSize(
            2000, 1000, PdfStudyLogic.MAX_GEMINI_PX
        )
        assertEquals(720, w)
        assertEquals(360, h)
        assertEquals(60, PdfStudyLogic.JPEG_QUALITY)
    }

    @Test
    fun `degenerate page size collapses safely`() {
        assertEquals(
            1 to 1,
            PdfStudyLogic.scaledSize(0, 842, 1080)
        )
        assertEquals(
            1 to 1,
            PdfStudyLogic.scaledSize(595, -1, 720)
        )
        val (w, h) = PdfStudyLogic.scaledSize(1, 10000, 1080)
        assertTrue(w in 1..1080 && h in 1..1080)
    }

    // ---- Page scrubber -----------------------------------------

    @Test
    fun `page clamp prev next stop at bounds`() {
        assertEquals(0, PdfStudyLogic.clampPage(-3, 10))
        assertEquals(9, PdfStudyLogic.clampPage(99, 10))
        assertEquals(4, PdfStudyLogic.clampPage(4, 10))
        assertEquals(0, PdfStudyLogic.clampPage(4, 0))
        assertEquals(0, PdfStudyLogic.prevPage(0, 10))
        assertEquals(3, PdfStudyLogic.prevPage(4, 10))
        assertEquals(9, PdfStudyLogic.nextPage(9, 10))
        assertEquals(5, PdfStudyLogic.nextPage(4, 10))
        assertFalse(PdfStudyLogic.hasPrev(0, 10))
        assertTrue(PdfStudyLogic.hasPrev(1, 10))
        assertTrue(PdfStudyLogic.hasNext(8, 10))
        assertFalse(PdfStudyLogic.hasNext(9, 10))
        assertFalse(PdfStudyLogic.hasNext(0, 1))
        assertFalse(PdfStudyLogic.hasPrev(0, 0))
    }

    @Test
    fun `slider round trips and clamps`() {
        assertEquals(
            0f, PdfStudyLogic.pageToSlider(0, 10), 0f
        )
        assertEquals(
            9f, PdfStudyLogic.sliderMax(10), 0f
        )
        assertEquals(
            0f, PdfStudyLogic.sliderMax(1), 0f
        )
        assertEquals(4, PdfStudyLogic.sliderToPage(4.4f, 10))
        assertEquals(5, PdfStudyLogic.sliderToPage(4.6f, 10))
        assertEquals(0, PdfStudyLogic.sliderToPage(-2f, 10))
        assertEquals(9, PdfStudyLogic.sliderToPage(99f, 10))
        assertEquals(0, PdfStudyLogic.sliderToPage(3f, 0))
    }

    // ---- Text vs vision decision -------------------------------

    @Test
    fun `native text only on api 35 plus`() {
        assertFalse(PdfStudyLogic.nativeTextAvailable(26))
        assertFalse(PdfStudyLogic.nativeTextAvailable(34))
        assertTrue(PdfStudyLogic.nativeTextAvailable(35))
        assertTrue(PdfStudyLogic.nativeTextAvailable(36))
    }

    @Test
    fun `usable text wins vision otherwise`() {
        val chapter = "Photosynthesis is the process by " +
            "which green plants make food using sunlight."
        assertTrue(PdfStudyLogic.isUsableText(chapter))
        assertEquals(
            PdfStudyLogic.SendRoute.TEXT,
            PdfStudyLogic.routeFor(chapter)
        )
        // Page number / header only: vision frame instead.
        assertFalse(PdfStudyLogic.isUsableText("42"))
        assertEquals(
            PdfStudyLogic.SendRoute.VISION,
            PdfStudyLogic.routeFor("42")
        )
        assertEquals(
            PdfStudyLogic.SendRoute.VISION,
            PdfStudyLogic.routeFor(null)
        )
        assertEquals(
            PdfStudyLogic.SendRoute.VISION,
            PdfStudyLogic.routeFor("   ")
        )
        // Exactly at the threshold counts as usable.
        val threshold = "x".repeat(
            PdfStudyLogic.MIN_USABLE_TEXT_CHARS
        )
        assertTrue(PdfStudyLogic.isUsableText(threshold))
        assertFalse(
            PdfStudyLogic.isUsableText(threshold.drop(1))
        )
    }

    @Test
    fun `ocr script follows profile language`() {
        assertEquals(
            OcrLogic.Script.DEVANAGARI,
            PdfStudyLogic.scriptForLanguage("Hindi")
        )
        assertEquals(
            OcrLogic.Script.DEVANAGARI,
            PdfStudyLogic.scriptForLanguage("Hinglish / Hindi")
        )
        assertEquals(
            OcrLogic.Script.LATIN,
            PdfStudyLogic.scriptForLanguage("English")
        )
        assertEquals(
            OcrLogic.Script.LATIN,
            PdfStudyLogic.scriptForLanguage(null)
        )
        assertEquals(
            OcrLogic.Script.LATIN,
            PdfStudyLogic.scriptForLanguage("")
        )
    }

    @Test
    fun `page text redacts otp and card before sending`() {
        val raw = "Chapter notes. Your OTP is 482913, do not " +
            "share. Card 4111 1111 1111 1111 ends soon."
        val redacted = PdfStudyLogic.redactPageText(raw)
        assertFalse(redacted.contains("482913"))
        assertFalse(redacted.contains("4111 1111"))
        assertTrue(redacted.contains("Chapter notes"))
        // Length cap from the shared OCR redactor applies.
        val long = "a".repeat(10_000)
        assertTrue(
            PdfStudyLogic.redactPageText(long).length <=
                OcrLogic.MAX_OCR_CHARS + "\n[truncated]".length
        )
    }

    @Test
    fun `prompts carry page label and route payload`() {
        val explainText = PdfStudyLogic.promptFor(
            PdfStudyLogic.PageAction.EXPLAIN,
            PdfStudyLogic.SendRoute.TEXT,
            pageIndex = 2, pageCount = 10,
            redactedText = "REDACTED PAGE BODY"
        )
        assertTrue(explainText.contains("page 3 of 10"))
        assertTrue(explainText.contains("REDACTED PAGE BODY"))
        assertTrue(explainText.contains("samjhao"))

        val cardsVision = PdfStudyLogic.promptFor(
            PdfStudyLogic.PageAction.FLASHCARDS,
            PdfStudyLogic.SendRoute.VISION,
            pageIndex = 0, pageCount = 1
        )
        assertTrue(cardsVision.contains("page 1 of 1"))
        assertTrue(cardsVision.contains("flashcards"))
        assertTrue(
            cardsVision.contains("save_study_flashcard")
        )
        // Out-of-range index is clamped in the label.
        val clamped = PdfStudyLogic.promptFor(
            PdfStudyLogic.PageAction.EXPLAIN,
            PdfStudyLogic.SendRoute.VISION,
            pageIndex = 99, pageCount = 5
        )
        assertTrue(clamped.contains("page 5 of 5"))
    }

    // ---- Privacy shield routes / branching ---------------------

    @Test
    fun `only sensitive routes are secured`() {
        // v1.5.25: only PIN/Pattern + API key entry screens;
        // the Settings hub itself is not FLAG_SECURE.
        assertFalse(PrivacyShieldLogic.shouldSecure("settings"))
        assertFalse(PrivacyShieldLogic.shouldSecure(" Settings "))
        assertFalse(PrivacyShieldLogic.shouldSecure("backup"))
        assertTrue(
            PrivacyShieldLogic.shouldSecure("phone_lock_security")
        )
        assertTrue(
            PrivacyShieldLogic.shouldSecure("gemini_api_voice")
        )
        assertTrue(
            PrivacyShieldLogic.shouldSecure("api_key_vault")
        )
        assertTrue(PrivacyShieldLogic.shouldSecure("biometric"))
        // Study/Home must stay screenshot-friendly.
        assertFalse(PrivacyShieldLogic.shouldSecure("study"))
        assertFalse(PrivacyShieldLogic.shouldSecure("home"))
        assertFalse(PrivacyShieldLogic.shouldSecure("chat"))
        assertFalse(PrivacyShieldLogic.shouldSecure("flashcards"))
        assertFalse(PrivacyShieldLogic.shouldSecure(null))
        assertFalse(PrivacyShieldLogic.shouldSecure(""))
    }

    @Test
    fun `overlay guard api 31 recording detection api 35`() {
        assertFalse(PrivacyShieldLogic.overlayGuardSupported(26))
        assertFalse(PrivacyShieldLogic.overlayGuardSupported(30))
        assertTrue(PrivacyShieldLogic.overlayGuardSupported(31))
        assertTrue(PrivacyShieldLogic.overlayGuardSupported(35))
        assertFalse(
            PrivacyShieldLogic.recordingDetectionSupported(34)
        )
        assertTrue(
            PrivacyShieldLogic.recordingDetectionSupported(35)
        )
    }

    @Test
    fun `synchronous initial state catches pre-started recorder`() {
        // Mirror of WindowManager constants (API 35):
        // NOT_VISIBLE = 0, VISIBLE = 1. The guard passes the
        // platform constant; logic compares against it.
        val visible = 1
        val notVisible = 0
        assertTrue(
            PrivacyShieldLogic.recordingVisible(
                visible, visible
            )
        )
        assertFalse(
            PrivacyShieldLogic.recordingVisible(
                notVisible, visible
            )
        )
    }

    @Test
    fun `key preview masked only while recording`() {
        assertEquals(
            "secret-key",
            PrivacyShieldLogic.maskKeyPreview(
                "secret-key", recordingVisible = false
            )
        )
        assertEquals(
            PrivacyShieldLogic.MASKED_KEY_PREVIEW,
            PrivacyShieldLogic.maskKeyPreview(
                "secret-key", recordingVisible = true
            )
        )
        assertNull(
            PrivacyShieldLogic.maskKeyPreview(
                null, recordingVisible = true
            )
        )
        assertNull(
            PrivacyShieldLogic.maskKeyPreview(
                null, recordingVisible = false
            )
        )
    }

    @Test
    fun `see screen paused while recording visible`() {
        assertTrue(
            PrivacyShieldLogic.seeScreenAllowed(
                recordingVisible = false
            )
        )
        assertFalse(
            PrivacyShieldLogic.seeScreenAllowed(
                recordingVisible = true
            )
        )
        assertTrue(
            PrivacyShieldLogic.SEE_SCREEN_PAUSED_MESSAGE
                .contains("see_screen")
        )
        assertTrue(
            PrivacyShieldLogic.RECORDING_BANNER
                .contains("recording")
        )
    }

    @Test
    fun `recording state holder updates`() {
        try {
            ScreenRecordingState.update(true)
            assertTrue(
                ScreenRecordingState.isRecordingVisible.value
            )
            ScreenRecordingState.update(false)
            assertFalse(
                ScreenRecordingState.isRecordingVisible.value
            )
        } finally {
            // Never leak a stale "visible" into other tests.
            ScreenRecordingState.update(false)
        }
    }
}
