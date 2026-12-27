package com.shadow.agent

import com.shadow.agent.invocation.TextShareLogic
import com.shadow.agent.invocation.TextShareLogic.ProcessTextAction
import com.shadow.agent.invocation.TextShareLogic.ShareKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextShareLogicTest {

    @Test
    fun `process text truncates at 4000 chars`() {
        val long = "a".repeat(5_000)
        val out = TextShareLogic.sanitize(long)
        assertEquals(4_000, out.text.length)
        assertTrue(out.truncated)
        assertFalse(out.redacted)
    }

    @Test
    fun `otp and card selections are redacted`() {
        val otp = TextShareLogic.sanitize("Your OTP is 482910 ok")
        assertFalse(otp.text.contains("482910"))
        assertTrue(otp.redacted)
        val card = TextShareLogic.sanitize(
            "card 4111 1111 1111 1111 use karo"
        )
        assertFalse(card.text.contains("4111"))
        assertTrue(card.redacted)
        val bare = TextShareLogic.sanitize("482910")
        assertEquals("[REDACTED]", bare.text)
        assertTrue(bare.redacted)
    }

    @Test
    fun `ordinary text passes through untouched`() {
        val out = TextShareLogic.sanitize(
            "Photosynthesis me plants khana banate hain"
        )
        assertEquals(
            "Photosynthesis me plants khana banate hain", out.text
        )
        assertFalse(out.truncated)
        assertFalse(out.redacted)
        assertTrue(out.isUsable)
        assertFalse(TextShareLogic.sanitize("  ").isUsable)
        assertFalse(TextShareLogic.sanitize(null).isUsable)
    }

    @Test
    fun `readonly chips have no rewrite, editable does`() {
        assertEquals(
            listOf(
                ProcessTextAction.EXPLAIN,
                ProcessTextAction.TRANSLATE,
                ProcessTextAction.FACT_CHECK
            ),
            TextShareLogic.actionsFor(readonly = true)
        )
        assertTrue(
            TextShareLogic.actionsFor(readonly = false)
                .contains(ProcessTextAction.REWRITE)
        )
    }

    @Test
    fun `chip prompts carry only sanitized text`() {
        val prompt = TextShareLogic.promptFor(
            ProcessTextAction.EXPLAIN, "hello duniya"
        )
        assertTrue(prompt.contains("hello duniya"))
        assertTrue(prompt.contains("samjhao"))
    }

    @Test
    fun `rewrite result needs editable and user approval`() {
        assertNull(
            TextShareLogic.rewriteResult(
                readonly = true, userApproved = true,
                rewrite = "behtar text"
            )
        )
        assertNull(
            TextShareLogic.rewriteResult(
                readonly = false, userApproved = false,
                rewrite = "behtar text"
            )
        )
        assertNull(
            TextShareLogic.rewriteResult(
                readonly = false, userApproved = true,
                rewrite = "   "
            )
        )
        assertEquals(
            "behtar text",
            TextShareLogic.rewriteResult(
                readonly = false, userApproved = true,
                rewrite = "  \"behtar text\"  "
            )
        )
    }

    @Test
    fun `share mime classification and study routing`() {
        assertEquals(
            ShareKind.TEXT, TextShareLogic.shareKind("text/plain")
        )
        assertEquals(
            ShareKind.IMAGE, TextShareLogic.shareKind("image/jpeg")
        )
        assertEquals(
            ShareKind.PDF,
            TextShareLogic.shareKind("application/pdf")
        )
        assertEquals(
            ShareKind.UNSUPPORTED,
            TextShareLogic.shareKind("video/mp4")
        )
        assertEquals(
            ShareKind.UNSUPPORTED, TextShareLogic.shareKind(null)
        )
        assertTrue(TextShareLogic.routesToStudy(ShareKind.IMAGE))
        assertTrue(TextShareLogic.routesToStudy(ShareKind.PDF))
        assertFalse(TextShareLogic.routesToStudy(ShareKind.TEXT))
    }

    @Test
    fun `image bounds sample and scale to 720 height`() {
        assertEquals(1, TextShareLogic.sampleSizeFor(720))
        assertEquals(1, TextShareLogic.sampleSizeFor(1_000))
        assertEquals(2, TextShareLogic.sampleSizeFor(2_000))
        assertEquals(4, TextShareLogic.sampleSizeFor(4_000))
        assertEquals(1, TextShareLogic.sampleSizeFor(0))
        assertEquals(540 to 720, TextShareLogic.scaledSize(1080, 1440))
        assertEquals(800 to 600, TextShareLogic.scaledSize(800, 600))
    }

    @Test
    fun `pdf bounds cap pages and text`() {
        assertEquals(10, TextShareLogic.pdfPagesToRead(250))
        assertEquals(3, TextShareLogic.pdfPagesToRead(3))
        assertEquals(0, TextShareLogic.pdfPagesToRead(0))
        assertEquals(
            12_000,
            TextShareLogic.capPdfText("x".repeat(20_000)).length
        )
        assertEquals("chhota", TextShareLogic.capPdfText("chhota"))
    }
}
