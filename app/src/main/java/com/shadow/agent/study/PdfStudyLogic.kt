package com.shadow.agent.study

import com.shadow.agent.ocr.OcrLogic
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure logic for the RAM-only Study PDF page tutor (v1.5.10):
 * render bounds, page scrubber math, the text-vs-vision send
 * decision, OCR script choice and the tutor prompts. No Android
 * types here; PdfRenderer/ML Kit live in [NovaPdfStudyReader].
 *
 * Zero-Harm: a page is rendered at most [MAX_DISPLAY_PX] for the
 * screen and at most [MAX_GEMINI_PX] (JPEG [JPEG_QUALITY]) for
 * Gemini, extracted text is OTP/card-redacted and capped before
 * it can leave the phone, and only the single active page is
 * ever sent (compact text preferred over image tokens).
 */
object PdfStudyLogic {

    /** Longest side of the on-screen page bitmap, in pixels. */
    const val MAX_DISPLAY_PX = 1080

    /** Longest side of the JPEG frame sent to Gemini, in pixels. */
    const val MAX_GEMINI_PX = 720

    /** JPEG quality for the Gemini page frame. */
    const val JPEG_QUALITY = 60

    /**
     * Extracted text shorter than this is treated as a page
     * number/header only (or a scanned/diagram page): the tutor
     * gets the vision frame instead of near-empty text.
     */
    const val MIN_USABLE_TEXT_CHARS = 40

    /** First API level with PdfRenderer.Page.getTextContents(). */
    const val NATIVE_TEXT_MIN_SDK = 35

    /** How the active page reaches Gemini. */
    enum class SendRoute {
        /** Redacted extracted text only (zero image tokens). */
        TEXT,

        /** One bounded JPEG frame of the active page. */
        VISION
    }

    /** What the user asked Nova to do with the active page. */
    enum class PageAction { EXPLAIN, FLASHCARDS }

    /** True when native page text extraction exists on [sdkInt]. */
    fun nativeTextAvailable(sdkInt: Int): Boolean =
        sdkInt >= NATIVE_TEXT_MIN_SDK

    /**
     * Exact render size for a PDF page of [pageWidth]x[pageHeight]
     * points, scaled (up or down) so the longest side is exactly
     * [maxPx] and neither side exceeds it. Degenerate page sizes
     * collapse to 1x1 instead of crashing Bitmap.createBitmap.
     */
    fun scaledSize(
        pageWidth: Int,
        pageHeight: Int,
        maxPx: Int
    ): Pair<Int, Int> {
        val cap = maxPx.coerceAtLeast(1)
        if (pageWidth <= 0 || pageHeight <= 0) return 1 to 1
        val scale = cap.toFloat() / max(pageWidth, pageHeight)
        val width = (pageWidth * scale).roundToInt()
            .coerceIn(1, cap)
        val height = (pageHeight * scale).roundToInt()
            .coerceIn(1, cap)
        return width to height
    }

    /** Clamps a requested page index into a [pageCount]-page PDF. */
    fun clampPage(index: Int, pageCount: Int): Int =
        if (pageCount <= 0) 0 else index.coerceIn(0, pageCount - 1)

    /** Previous page index, stopping at the first page. */
    fun prevPage(index: Int, pageCount: Int): Int =
        clampPage(index - 1, pageCount)

    /** Next page index, stopping at the last page. */
    fun nextPage(index: Int, pageCount: Int): Int =
        clampPage(index + 1, pageCount)

    fun hasPrev(index: Int, pageCount: Int): Boolean =
        pageCount > 0 && clampPage(index, pageCount) > 0

    fun hasNext(index: Int, pageCount: Int): Boolean =
        pageCount > 0 &&
            clampPage(index, pageCount) < pageCount - 1

    /** Slider position (0-based page as Float) for [index]. */
    fun pageToSlider(index: Int, pageCount: Int): Float =
        clampPage(index, pageCount).toFloat()

    /** Highest slider value; 0 for empty/single-page PDFs. */
    fun sliderMax(pageCount: Int): Float =
        (pageCount - 1).coerceAtLeast(0).toFloat()

    /** Page index for a slider drag value, clamped + rounded. */
    fun sliderToPage(value: Float, pageCount: Int): Int =
        clampPage(value.roundToInt(), pageCount)

    /**
     * True when extracted [text] carries enough real content to
     * tutor from text alone (not just a page number/header).
     */
    fun isUsableText(text: String?): Boolean =
        (text?.trim()?.length ?: 0) >= MIN_USABLE_TEXT_CHARS

    /**
     * Send decision for the active page: usable extracted text
     * (native on API 35+, OCR on API 26-34) wins; anything else
     * (scanned page, diagram/math page, OCR model unavailable)
     * falls back to the single vision JPEG.
     */
    fun routeFor(extractedText: String?): SendRoute =
        if (isUsableText(extractedText)) {
            SendRoute.TEXT
        } else {
            SendRoute.VISION
        }

    /**
     * OCR script from the study-profile language: Hindi /
     * Devanagari profiles read with the Devanagari model,
     * everything else (including no profile) with Latin.
     */
    fun scriptForLanguage(language: String?): OcrLogic.Script {
        val lang = language?.lowercase().orEmpty()
        return if ("hindi" in lang || "devanagari" in lang ||
            "हिंदी" in lang || "हिन्दी" in lang
        ) {
            OcrLogic.Script.DEVANAGARI
        } else {
            OcrLogic.Script.LATIN
        }
    }

    /**
     * Redacts OTP/card/UPI/password material from extracted page
     * text and caps its length (shared OCR redactor) before the
     * text can reach Gemini.
     */
    fun redactPageText(text: String): String =
        OcrLogic.redactExtractedText(text)

    /**
     * Tutor prompt for [action] on page [pageIndex] (0-based) of
     * [pageCount]. On the TEXT route [redactedText] (already run
     * through [redactPageText]) is embedded; on the VISION route
     * the prompt refers to the JPEG frame sent just before it.
     */
    fun promptFor(
        action: PageAction,
        route: SendRoute,
        pageIndex: Int,
        pageCount: Int,
        redactedText: String? = null
    ): String {
        val pageLabel = "page ${clampPage(pageIndex, pageCount) + 1}" +
            " of ${pageCount.coerceAtLeast(1)}"
        val task = when (action) {
            PageAction.EXPLAIN ->
                "Teacher ki tarah is page ko step-by-step " +
                    "samjhao: main topic, important points aur " +
                    "ek chhota example. Phir poochho kahan " +
                    "dikkat hai."
            PageAction.FLASHCARDS ->
                "Is page se revision flashcards banao: har " +
                    "important point ka ek card (front = sawal, " +
                    "back = short jawab) save_study_flashcard " +
                    "tool se save karo, phir batao kitne card " +
                    "bane."
        }
        return when (route) {
            SendRoute.TEXT ->
                "Maine apni Study PDF ka $pageLabel khola hai. " +
                    task + "\nPage text (secrets redacted):\n" +
                    redactedText.orEmpty()
            SendRoute.VISION ->
                "Maine apni Study PDF ka $pageLabel photo ki " +
                    "tarah bheja hai (diagram/scanned page ho " +
                    "sakta hai). " + task
        }
    }
}
