package com.shadow.agent.invocation

import com.shadow.agent.superassistant.SuperAssistantLogic

/**
 * Pure logic for the v1.5.4 text-selection ("Ask Nova") and
 * share-sheet layers: input caps, OTP/card redaction, chip prompts,
 * editable-rewrite result rules, share classification and the
 * RAM-only image/PDF bounds. No Android types, fully unit-testable.
 *
 * Zero-Harm: selected/shared text is truncated to [MAX_TEXT_CHARS]
 * and redacted before it can reach Gemini; images are bounded to
 * [MAX_IMAGE_HEIGHT_PX] at JPEG 60; PDFs to [MAX_PDF_PAGES] pages
 * and [MAX_PDF_TEXT_CHARS] extracted chars per turn. Nothing here
 * ever writes to disk.
 */
object TextShareLogic {

    const val MAX_TEXT_CHARS = 4_000
    const val MAX_IMAGE_HEIGHT_PX = 720
    const val IMAGE_JPEG_QUALITY = 60
    const val MAX_PDF_PAGES = 10
    const val MAX_PDF_TEXT_CHARS = 12_000

    /** Sanitized text plus whether anything was cut/redacted. */
    data class Sanitized(
        val text: String,
        val truncated: Boolean,
        val redacted: Boolean
    ) {
        val isUsable: Boolean get() = text.isNotBlank()
    }

    /**
     * Truncates to [MAX_TEXT_CHARS] then redacts OTP/CVV/card/UPI/
     * password patterns (reusing the notification redactor). A bare
     * OTP/PIN selection is refused outright via [Sanitized.text]
     * being fully redacted.
     */
    fun sanitize(raw: String?): Sanitized {
        val original = raw.orEmpty()
        val truncated = original.length > MAX_TEXT_CHARS
        val capped = if (truncated) {
            original.take(MAX_TEXT_CHARS)
        } else {
            original
        }
        val trimmed = capped.trim()
        if (trimmed.isEmpty()) {
            return Sanitized("", truncated, redacted = false)
        }
        // A selection that is only a short digit code is an OTP/PIN:
        // never send it anywhere.
        if (trimmed.matches(Regex("""\d{4,8}"""))) {
            return Sanitized(
                SuperAssistantLogic.REDACTED, truncated,
                redacted = true
            )
        }
        val redactedText =
            SuperAssistantLogic.redactNotificationText(trimmed)
        return Sanitized(
            text = redactedText,
            truncated = truncated,
            redacted = redactedText != trimmed
        )
    }

    /** Chips offered on the Mini Orb sheet for selected text. */
    enum class ProcessTextAction(val label: String) {
        EXPLAIN("Samjhao"),
        TRANSLATE("Translate"),
        FACT_CHECK("Fact-check"),
        REWRITE("Rewrite")
    }

    /**
     * Actions for a selection: read-only text gets explain /
     * translate / fact-check; editable text additionally gets
     * rewrite (the only one that can return a result).
     */
    fun actionsFor(readonly: Boolean): List<ProcessTextAction> =
        if (readonly) {
            listOf(
                ProcessTextAction.EXPLAIN,
                ProcessTextAction.TRANSLATE,
                ProcessTextAction.FACT_CHECK
            )
        } else {
            listOf(
                ProcessTextAction.EXPLAIN,
                ProcessTextAction.TRANSLATE,
                ProcessTextAction.FACT_CHECK,
                ProcessTextAction.REWRITE
            )
        }

    /** Gemini prompt for a chip, carrying only sanitized text. */
    fun promptFor(
        action: ProcessTextAction,
        sanitizedText: String
    ): String = when (action) {
        ProcessTextAction.EXPLAIN ->
            "Is text ko simple Hinglish me samjhao, short me:\n" +
                "\"$sanitizedText\""
        ProcessTextAction.TRANSLATE ->
            "Is text ka Hindi (Hinglish) me translation karo. " +
                "Agar text pehle se Hindi hai to English me karo:\n" +
                "\"$sanitizedText\""
        ProcessTextAction.FACT_CHECK ->
            "Is claim ko fact-check karo: sahi hai, galat hai ya " +
                "aadha sahi? Wajah bhi short me batao:\n" +
                "\"$sanitizedText\""
        ProcessTextAction.REWRITE ->
            "Is text ko saaf aur behtar likh kar do. Sirf " +
                "rewritten text do, koi explanation nahi:\n" +
                "\"$sanitizedText\""
    }

    /**
     * The text to return via setResult for an editable selection, or
     * null when no result may be returned: read-only selections,
     * unapproved rewrites and blank rewrites never produce a result.
     * The user must explicitly approve (tap "Use this text").
     */
    fun rewriteResult(
        readonly: Boolean,
        userApproved: Boolean,
        rewrite: String?
    ): String? {
        if (readonly || !userApproved) return null
        val cleaned = rewrite?.trim().orEmpty()
            .removeSurrounding("\"")
            .trim()
        if (cleaned.isEmpty()) return null
        return cleaned.take(MAX_TEXT_CHARS)
    }

    /** What a share intent carries. */
    enum class ShareKind { TEXT, IMAGE, PDF, UNSUPPORTED }

    /** Classifies an ACTION_SEND mime type. */
    fun shareKind(mimeType: String?): ShareKind {
        val mime = mimeType?.lowercase()?.substringBefore(';')
            ?.trim().orEmpty()
        return when {
            mime == "text/plain" -> ShareKind.TEXT
            mime.startsWith("image/") -> ShareKind.IMAGE
            mime == "application/pdf" -> ShareKind.PDF
            else -> ShareKind.UNSUPPORTED
        }
    }

    /**
     * Homework/study shares (image, PDF) route into Study Mode;
     * shared text/URLs go to normal Nova for summary/questions.
     */
    fun routesToStudy(kind: ShareKind): Boolean =
        kind == ShareKind.IMAGE || kind == ShareKind.PDF

    /** Prompt for shared text/URL (already sanitized). */
    fun shareTextPrompt(sanitizedText: String): String =
        "Maine ye share kiya hai. Ise short me samjhao aur agar " +
            "link hai to batao ye kis baare me lagta hai:\n" +
            "\"$sanitizedText\""

    /** Prompt sent with a shared homework image. */
    const val SHARE_IMAGE_PROMPT: String =
        "Ye photo maine share ki hai (homework/notes ho sakti " +
            "hai). Teacher ki tarah step-by-step samjhao aur " +
            "jawab tak pahunchao."

    /** Prompt sent with shared PDF pages/text. */
    const val SHARE_PDF_PROMPT: String =
        "Ye PDF ke pages maine share kiye hain. Teacher ki " +
            "tarah inka main topic step-by-step samjhao."

    /**
     * BitmapFactory inSampleSize (power of two) so the decoded
     * height is at most ~2x [MAX_IMAGE_HEIGHT_PX] before the final
     * exact scale; 1 when already small or size unknown.
     */
    fun sampleSizeFor(sourceHeight: Int): Int {
        if (sourceHeight <= MAX_IMAGE_HEIGHT_PX) return 1
        var sample = 1
        while (sourceHeight / (sample * 2) >= MAX_IMAGE_HEIGHT_PX) {
            sample *= 2
        }
        return sample
    }

    /** Exact scaled height/width keeping aspect, height capped. */
    fun scaledSize(width: Int, height: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return width to height
        if (height <= MAX_IMAGE_HEIGHT_PX) return width to height
        val scaledWidth =
            (width.toLong() * MAX_IMAGE_HEIGHT_PX / height)
                .toInt().coerceAtLeast(1)
        return scaledWidth to MAX_IMAGE_HEIGHT_PX
    }

    /** Pages to read from a PDF this turn: 0..[MAX_PDF_PAGES]. */
    fun pdfPagesToRead(totalPages: Int): Int =
        totalPages.coerceIn(0, MAX_PDF_PAGES)

    /** Caps extracted PDF text for one turn. */
    fun capPdfText(text: String): String =
        if (text.length <= MAX_PDF_TEXT_CHARS) text
        else text.take(MAX_PDF_TEXT_CHARS)
}
