package com.shadow.agent

import com.shadow.agent.safety.SafetyGate
import com.shadow.agent.study.StudyNoteTurn
import com.shadow.agent.study.StudyNotesLogic
import com.shadow.agent.study.StudySessionTranscriptBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM tests for the RAM-only study-notes buffer/exporter. */
class StudyNotesExporterTest {

    // ---- Buffer caps ------------------------------------------------

    @Test
    fun `buffer caps at 50 turns and evicts oldest first`() {
        val buffer = StudySessionTranscriptBuffer()
        repeat(60) { i ->
            assertTrue(buffer.record("Sawal ${i + 1}", "Jawab ${i + 1}"))
        }
        val turns = buffer.turns()
        assertEquals(50, turns.size)
        assertEquals("Sawal 11", turns.first().question)
        assertEquals("Sawal 60", turns.last().question)
        assertEquals(50, buffer.turnCount.value)
    }

    @Test
    fun `char cap evicts oldest until under the cap`() {
        val buffer = StudySessionTranscriptBuffer(maxTotalChars = 100)
        // Each turn is exactly 20 chars (10 question + 10 explanation).
        repeat(8) { i ->
            buffer.record("q${i + 1}" + "x".repeat(8), "e${i + 1}" + "y".repeat(8))
        }
        val turns = buffer.turns()
        assertEquals(5, turns.size)
        assertTrue(turns.first().question.startsWith("q4"))
        assertTrue(buffer.totalChars() <= 100)
        assertEquals(5, buffer.turnCount.value)
    }

    @Test
    fun `question and explanation are truncated to field caps`() {
        val buffer = StudySessionTranscriptBuffer()
        buffer.record("a".repeat(5_000), "b".repeat(9_000), topic = "  Maths  ")
        val turn = buffer.turns().single()
        assertEquals(
            StudySessionTranscriptBuffer.MAX_QUESTION_CHARS,
            turn.question.length
        )
        assertEquals(
            StudySessionTranscriptBuffer.MAX_EXPLANATION_CHARS,
            turn.explanation.length
        )
        assertEquals("Maths", turn.topic)
    }

    @Test
    fun `blank question and blank explanation is rejected`() {
        val buffer = StudySessionTranscriptBuffer()
        assertFalse(buffer.record("", ""))
        assertFalse(buffer.record("   ", "  "))
        assertEquals(0, buffer.turns().size)
        assertEquals(0, buffer.turnCount.value)
        // One non-blank field is enough to record.
        assertTrue(buffer.record("", "Sirf jawab"))
        assertEquals(1, buffer.turnCount.value)
    }

    @Test
    fun `trimTo keeps latest turns and clear empties the buffer`() {
        val buffer = StudySessionTranscriptBuffer()
        repeat(20) { i -> buffer.record("Sawal ${i + 1}", "Jawab ${i + 1}") }
        buffer.trimTo(StudySessionTranscriptBuffer.TRIMMED_TURNS)
        assertEquals(15, buffer.turns().size)
        assertEquals("Sawal 6", buffer.turns().first().question)
        assertEquals(15, buffer.turnCount.value)

        buffer.clear()
        assertEquals(0, buffer.turns().size)
        assertEquals(0, buffer.turnCount.value)
        assertEquals(0, buffer.totalChars())
    }

    @Test
    fun `concurrent records stay within the turn cap`() {
        val buffer = StudySessionTranscriptBuffer()
        val threads = (1..4).map { t ->
            Thread {
                repeat(25) { i -> buffer.record("T$t Sawal $i", "Jawab $i") }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(50, buffer.turns().size)
        assertEquals(50, buffer.turnCount.value)
    }

    // ---- Markdown format --------------------------------------------

    @Test
    fun `markdown has header date subject numbered turns and weak checklist`() {
        val turns = listOf(
            StudyNoteTurn(
                question = "sin 30 ki value?",
                explanation = "sin 30 = 1/2 hota hai.",
                topic = "Trigonometry",
                weakTopic = true
            ),
            StudyNoteTurn(
                question = "Photosynthesis kya hai?",
                explanation = "Paudhe sunlight se khana banate hain."
            )
        )
        val md = StudyNotesLogic.formatMarkdown(
            turns = turns,
            dateLabel = "28 Dec 2026",
            subjectTopic = "Maths / Science",
            weakTopics = listOf("Geometry", " geometry ", "", "Trigonometry")
        )
        assertTrue(md.contains("# Nova Study Notes"))
        assertTrue(md.contains("**Date:** 28 Dec 2026"))
        assertTrue(md.contains("**Subject/Topic:** Maths / Science"))
        assertTrue(md.contains("## 1. Trigonometry (weak topic)"))
        assertTrue(md.contains("**Sawal:** sin 30 ki value?"))
        assertTrue(md.contains("**Jawab:** sin 30 = 1/2 hota hai."))
        assertTrue(md.contains("## 2. Sawal 2"))
        assertTrue(md.contains("## Weak Topics to Revise"))
        // Union of param + weak-turn topics, deduped case-insensitively.
        assertEquals(1, md.split("- [ ] Geometry").size - 1)
        assertEquals(1, md.split("- [ ] Trigonometry").size - 1)
    }

    @Test
    fun `subject line and weak section omitted when empty`() {
        val md = StudyNotesLogic.formatMarkdown(
            turns = listOf(StudyNoteTurn("Sawal?", "Jawab.")),
            dateLabel = "28 Dec 2026",
            subjectTopic = "  ",
            weakTopics = emptyList()
        )
        assertFalse(md.contains("**Subject/Topic:**"))
        assertFalse(md.contains("Weak Topics to Revise"))
        assertTrue(md.contains("## 1. Sawal 1"))
    }

    @Test
    fun `empty turns give header date and Hinglish empty message`() {
        val md = StudyNotesLogic.formatMarkdown(
            turns = emptyList(),
            dateLabel = "28 Dec 2026",
            subjectTopic = null,
            weakTopics = emptyList()
        )
        assertTrue(md.contains("# Nova Study Notes"))
        assertTrue(md.contains("**Date:** 28 Dec 2026"))
        assertTrue(
            md.contains(
                "Abhi koi study notes nahi hain — Study Mode me padhai " +
                    "karo, phir export karo."
            )
        )
    }

    // ---- Redaction ---------------------------------------------------

    @Test
    fun `markdown redacts OTP card API keys and weak-topic secrets`() {
        val turns = listOf(
            StudyNoteTurn(
                question = "Mera OTP is 482910 aur card 4111 1111 1111 1111 hai",
                explanation = "Key AIzaSyA1234567890abcdefghij hai, " +
                    "api_key: secretvalue123 bhi hai",
                topic = "OTP is 482910 revision",
                weakTopic = true
            )
        )
        val md = StudyNotesLogic.formatMarkdown(
            turns = turns,
            dateLabel = "28 Dec 2026",
            subjectTopic = "OTP is 482910",
            weakTopics = listOf("OTP is 482910 revision")
        )
        assertFalse(md.contains("482910"))
        assertFalse(md.contains("4111"))
        assertFalse(md.contains("AIzaSyA1234567890abcdefghij"))
        assertFalse(md.contains("secretvalue123"))
        assertTrue(md.contains("[REDACTED]"))
        // Weak-topic checklist entry is redacted too.
        assertTrue(md.contains("- [ ] OTP is [REDACTED] revision"))
    }

    @Test
    fun `SafetyGate redactSensitiveText covers API keys and OTP`() {
        assertEquals(
            "key [REDACTED] hai",
            SafetyGate.redactSensitiveText(
                "key AIzaSyA1234567890abcdefghij hai"
            )
        )
        assertEquals(
            "key [REDACTED] hai",
            SafetyGate.redactSensitiveText(
                "key sk-abcdefghij1234567890 hai"
            )
        )
        assertEquals(
            "api_key: [REDACTED]",
            SafetyGate.redactSensitiveText("api_key: secretvalue123")
        )
        assertEquals(
            "API-Key = [REDACTED]",
            SafetyGate.redactSensitiveText("API-Key = secretvalue123")
        )
        assertEquals(
            "OTP is [REDACTED]",
            SafetyGate.redactSensitiveText("OTP is 482910")
        )
        assertEquals(
            "Trigonometry revision kal hai",
            SafetyGate.redactSensitiveText("Trigonometry revision kal hai")
        )
    }

    // ---- File name ---------------------------------------------------

    @Test
    fun `fileName sanitizes the date label`() {
        assertEquals(
            "nova-study-notes-28-Dec-2026.md",
            StudyNotesLogic.fileName("28 Dec 2026")
        )
        assertEquals(
            "nova-study-notes-2026-12-28.md",
            StudyNotesLogic.fileName("2026/12/28")
        )
        assertEquals(
            "nova-study-notes-28-Dec.md",
            StudyNotesLogic.fileName("  --28 Dec--  ")
        )
        assertEquals("nova-study-notes.md", StudyNotesLogic.fileName(""))
        assertEquals("nova-study-notes.md", StudyNotesLogic.fileName("   "))
        assertEquals("nova-study-notes.md", StudyNotesLogic.fileName("///"))
    }
}
