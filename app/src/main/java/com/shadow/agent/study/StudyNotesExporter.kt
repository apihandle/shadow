package com.shadow.agent.study

import com.shadow.agent.safety.SafetyGate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Nova Study Mode notes export — pure logic, RAM only.
 *
 * The transcript lives in a bounded in-memory ring
 * ([StudySessionTranscriptBuffer]): 0 bytes are persisted by this file,
 * nothing is written to disk, SharedPreferences or a database. Notes
 * leave the app only when the user explicitly taps export/share, at
 * which point the caller hands [StudyNotesLogic.formatMarkdown] output
 * to SAF (create-document) or the Android share sheet.
 *
 * Redaction is mandatory: every user-derived field passes
 * [SafetyGate.redactSensitiveText] before it enters the document, and
 * the finished document gets one final redaction pass, so OTPs, card
 * numbers, API keys and similar secrets spoken during a study session
 * never reach an exported file.
 */

/** One question/answer exchange from a study session (RAM only). */
data class StudyNoteTurn(
    val question: String,
    val explanation: String,
    val topic: String? = null,
    val weakTopic: Boolean = false,
    val atMs: Long = System.currentTimeMillis()
)

/**
 * Bounded, thread-safe, RAM-only ring of study turns.
 *
 * Holds at most [maxTurns] turns and at most [maxTotalChars] characters
 * in total (question + explanation + topic lengths); the oldest turns
 * are evicted first. Nothing here touches storage — when the process
 * dies, the notes are gone unless the user exported them.
 */
class StudySessionTranscriptBuffer(
    val maxTurns: Int = MAX_TURNS,
    val maxTotalChars: Int = MAX_TOTAL_CHARS
) {
    companion object {
        const val MAX_TURNS = 50
        const val MAX_TOTAL_CHARS = 120_000
        const val MAX_QUESTION_CHARS = 2_000
        const val MAX_EXPLANATION_CHARS = 6_000

        /** Keep only this many latest turns when trimming for export. */
        const val TRIMMED_TURNS = 15
    }

    private val lock = Any()
    private val ring = ArrayDeque<StudyNoteTurn>()

    private val _turnCount = MutableStateFlow(0)

    /** Live turn count for UI badges/buttons; updates on every change. */
    val turnCount: StateFlow<Int> = _turnCount.asStateFlow()

    /**
     * Records one turn. Fields are trimmed and capped at
     * [MAX_QUESTION_CHARS] / [MAX_EXPLANATION_CHARS]; a blank topic is
     * stored as null. Returns false (and records nothing) when both the
     * question and the explanation are blank. Oldest turns are evicted
     * until both the turn cap and the character cap hold.
     */
    fun record(
        question: String,
        explanation: String,
        topic: String? = null,
        weakTopic: Boolean = false,
        atMs: Long = System.currentTimeMillis()
    ): Boolean {
        val cleanQuestion = question.trim().take(MAX_QUESTION_CHARS)
        val cleanExplanation = explanation.trim().take(MAX_EXPLANATION_CHARS)
        if (cleanQuestion.isEmpty() && cleanExplanation.isEmpty()) return false
        val turn = StudyNoteTurn(
            question = cleanQuestion,
            explanation = cleanExplanation,
            topic = topic?.trim()?.takeIf { it.isNotEmpty() },
            weakTopic = weakTopic,
            atMs = atMs
        )
        synchronized(lock) {
            ring.addLast(turn)
            evictLocked()
            _turnCount.value = ring.size
        }
        return true
    }

    /** Snapshot copy of the buffered turns, oldest first. */
    fun turns(): List<StudyNoteTurn> = synchronized(lock) { ring.toList() }

    /** Keeps only the latest [maxKeep] turns (0 or less clears all). */
    fun trimTo(maxKeep: Int) {
        synchronized(lock) {
            while (ring.size > maxKeep && ring.isNotEmpty()) {
                ring.removeFirst()
            }
            _turnCount.value = ring.size
        }
    }

    /** Drops every buffered turn. */
    fun clear() {
        synchronized(lock) {
            ring.clear()
            _turnCount.value = 0
        }
    }

    /** Total buffered characters (question + explanation + topic). */
    fun totalChars(): Int = synchronized(lock) { totalCharsLocked() }

    private fun evictLocked() {
        while (ring.isNotEmpty() &&
            (ring.size > maxTurns || totalCharsLocked() > maxTotalChars)
        ) {
            ring.removeFirst()
        }
    }

    private fun totalCharsLocked(): Int =
        ring.sumOf { it.question.length + it.explanation.length + (it.topic?.length ?: 0) }
}

/** Exam-ready Markdown formatting for exported study notes. */
object StudyNotesLogic {

    private const val EMPTY_MESSAGE =
        "Abhi koi study notes nahi hain — Study Mode me padhai karo, phir export karo."

    /**
     * Formats [turns] as exam-ready Markdown with Hinglish labels.
     *
     * Every user-derived field (question, explanation, topic,
     * [subjectTopic], weak-topic list) passes
     * [SafetyGate.redactSensitiveText], and the whole document gets a
     * final redaction pass before it is returned. [dateLabel] is
     * system-generated but is redacted too, so the result is always
     * safe to write via SAF or share on the user's explicit tap.
     *
     * The "Weak Topics to Revise" checklist is the union of
     * [weakTopics] and the topics of turns flagged
     * [StudyNoteTurn.weakTopic], deduplicated case-insensitively with
     * blanks dropped; the section is omitted when the union is empty.
     */
    fun formatMarkdown(
        turns: List<StudyNoteTurn>,
        dateLabel: String,
        subjectTopic: String?,
        weakTopics: List<String>
    ): String {
        val sb = StringBuilder()
        sb.appendLine("# Nova Study Notes")
        sb.appendLine()
        sb.appendLine("**Date:** ${SafetyGate.redactSensitiveText(dateLabel.trim())}")
        val cleanSubject = subjectTopic?.trim().orEmpty()
        if (cleanSubject.isNotEmpty()) {
            sb.appendLine(
                "**Subject/Topic:** ${SafetyGate.redactSensitiveText(cleanSubject)}"
            )
        }
        sb.appendLine("---")
        sb.appendLine()

        if (turns.isEmpty()) {
            sb.appendLine(EMPTY_MESSAGE)
        } else {
            turns.forEachIndexed { index, turn ->
                val number = index + 1
                val cleanTopic = turn.topic?.trim().orEmpty()
                val heading = if (cleanTopic.isNotEmpty()) {
                    SafetyGate.redactSensitiveText(cleanTopic)
                } else {
                    "Sawal $number"
                }
                val weakSuffix = if (turn.weakTopic) " (weak topic)" else ""
                sb.appendLine("## $number. $heading$weakSuffix")
                sb.appendLine(
                    "**Sawal:** " +
                        SafetyGate.redactSensitiveText(turn.question.trim())
                )
                sb.appendLine(
                    "**Jawab:** " +
                        SafetyGate.redactSensitiveText(turn.explanation.trim())
                )
                sb.appendLine()
            }

            val weakChecklist = weakChecklist(turns, weakTopics)
            if (weakChecklist.isNotEmpty()) {
                sb.appendLine("## Weak Topics to Revise")
                weakChecklist.forEach { topic ->
                    sb.appendLine("- [ ] $topic")
                }
                sb.appendLine()
            }
        }

        // Final mandatory pass over the whole document.
        return SafetyGate.redactSensitiveText(sb.toString().trimEnd()) + "\n"
    }

    /**
     * Suggested export file name for [dateLabel], e.g.
     * "nova-study-notes-28-Dec-2026.md". Anything outside
     * [A-Za-z0-9-] becomes '-', repeats collapse and edge '-'s are
     * trimmed; a blank/unusable label gives "nova-study-notes.md".
     */
    fun fileName(dateLabel: String): String {
        val sanitized = dateLabel
            .replace(Regex("[^A-Za-z0-9-]"), "-")
            .replace(Regex("-+"), "-")
            .trim('-')
        return if (sanitized.isEmpty()) {
            "nova-study-notes.md"
        } else {
            "nova-study-notes-$sanitized.md"
        }
    }

    private fun weakChecklist(
        turns: List<StudyNoteTurn>,
        weakTopics: List<String>
    ): List<String> {
        val seen = HashSet<String>()
        val result = mutableListOf<String>()
        val candidates = weakTopics +
            turns.filter { it.weakTopic }.mapNotNull { it.topic }
        for (candidate in candidates) {
            val trimmed = candidate.trim()
            if (trimmed.isEmpty()) continue
            // Redact before dedupe so secrets never reach the list and
            // entries differing only by a secret collapse into one.
            val redacted = SafetyGate.redactSensitiveText(trimmed)
            if (seen.add(redacted.lowercase())) {
                result.add(redacted)
            }
        }
        return result
    }
}
