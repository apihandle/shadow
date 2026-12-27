package com.shadow.agent.ocr

import com.shadow.agent.superassistant.SuperAssistantLogic

/**
 * Pure logic for on-device OCR (v1.5.7): source/script parsing,
 * SafetyGate redaction of extracted text, the vision-JPEG fallback
 * decision, and the one-shot RAM-only frame holder that lets the
 * extract_text_from_image tool OCR the last camera-lens capture or
 * shared image. No Android APIs here; ML Kit lives in
 * [NovaOcrEngine].
 */
object OcrLogic {

    /** Where the image to OCR comes from. */
    enum class Source { SCREEN, CAMERA, SHARED }

    /** ML Kit script model to use. */
    enum class Script { LATIN, DEVANAGARI }

    /** Defaults to SCREEN for unknown/missing values. */
    fun parseSource(raw: String?): Source =
        when (raw?.trim()?.lowercase()) {
            "camera", "lens", "photo" -> Source.CAMERA
            "shared", "share" -> Source.SHARED
            else -> Source.SCREEN
        }

    /** "devanagari"/"hindi" -> DEVANAGARI; anything else -> LATIN. */
    fun parseScript(raw: String?): Script =
        when (raw?.trim()?.lowercase()) {
            "devanagari", "hindi", "hi" -> Script.DEVANAGARI
            else -> Script.LATIN
        }

    fun sourceName(source: Source): String =
        source.name.lowercase()

    fun scriptName(script: Script): String =
        script.name.lowercase()

    /** Max OCR characters returned to the model in one result. */
    const val MAX_OCR_CHARS = 4_000

    /**
     * Redacts OTP/card/UPI/password material from extracted text
     * with the existing super-assistant redactor, then caps length.
     * Extracted text is untrusted screen content: it must never
     * carry secrets to the model verbatim.
     */
    fun redactExtractedText(text: String): String {
        val redacted = SuperAssistantLogic.redactNotificationText(
            text.trim()
        )
        return if (redacted.length > MAX_OCR_CHARS) {
            redacted.take(MAX_OCR_CHARS) + "\n[truncated]"
        } else {
            redacted
        }
    }

    /** Outcome classes the fallback decision is made on. */
    enum class OutcomeKind {
        /** Recognizer returned non-blank text. */
        TEXT,
        /** Recognizer ran but found no text. */
        EMPTY,
        /** Unbundled Play Services model not downloaded yet. */
        MODEL_UNAVAILABLE,
        /** Recognizer threw / task failed. */
        FAILED
    }

    /**
     * Fall back to the RAM-only vision JPEG (see_screen /
     * camera-frame path) only when the on-device model could not
     * run at all. A successful-but-empty OCR is reported honestly
     * instead of silently spending vision tokens.
     */
    fun shouldFallbackToVision(kind: OutcomeKind): Boolean =
        kind == OutcomeKind.MODEL_UNAVAILABLE ||
            kind == OutcomeKind.FAILED

    fun classify(text: String?, failed: Boolean,
        modelUnavailable: Boolean): OutcomeKind = when {
        modelUnavailable -> OutcomeKind.MODEL_UNAVAILABLE
        failed -> OutcomeKind.FAILED
        text.isNullOrBlank() -> OutcomeKind.EMPTY
        else -> OutcomeKind.TEXT
    }

    /**
     * True when an ML Kit failure looks like "unbundled model not
     * downloaded yet" rather than a recognition error. Matched on
     * the exception message/error-code text so this stays pure.
     */
    fun looksLikeModelUnavailable(detail: String?): Boolean {
        val text = detail?.lowercase().orEmpty()
        return "model" in text &&
            ("download" in text || "not available" in text ||
                "unavailable" in text || "not downloaded" in text)
    }

    /** Structured success result for the model. */
    fun successResult(
        source: Source,
        script: Script,
        rawText: String
    ): String =
        "OCR text (source=${sourceName(source)}, " +
            "script=${scriptName(script)}, on-device, " +
            "secrets redacted):\n" + redactExtractedText(rawText)

    /** Honest empty result; no vision fallback spent. */
    fun emptyResult(source: Source, script: Script): String =
        "OCR ran on-device (source=${sourceName(source)}, " +
            "script=${scriptName(script)}) but found no readable " +
            "text. If it is a diagram/photo, use see_screen or " +
            "ask the user to share a clearer image. Do not invent " +
            "text."

    /** Honest unavailable-source result with the user's one step. */
    fun unavailableResult(source: Source): String = when (source) {
        Source.CAMERA ->
            "No camera photo is waiting for OCR. The camera " +
                "needs the user's tap: tell them to tap the " +
                "Camera lens button, press the shutter, then ask " +
                "again for the photo's text — " +
                "extract_text_from_image(source=camera) will " +
                "read that capture on-device."
        Source.SHARED ->
            "No shared image is waiting for OCR. Tell the user " +
                "to share the photo to Nova (Share -> Nova), " +
                "then ask again — " +
                "extract_text_from_image(source=shared) will " +
                "read that image on-device."
        Source.SCREEN ->
            "Screen OCR is unavailable right now (accessibility " +
                "off or screenshot unsupported). Ask the user to " +
                "enable Nova's Accessibility Service from the " +
                "banner in the Nova app, or use " +
                "get_screen_elements."
    }
}

/**
 * One-shot, RAM-only holder for the most recent camera-lens or
 * shared-image JPEG, so extract_text_from_image(source=camera|
 * shared) can OCR a capture the user already made. Nothing is
 * written to disk; a frame is consumed (and dropped) by the first
 * OCR read, overwritten by the next capture, and expires after
 * [TTL_MS]. Screen OCR never uses this holder.
 */
object OcrFrameHolder {

    const val TTL_MS = 5 * 60 * 1_000L

    /** Sanity cap; lens/share JPEGs are <=720px, far below this. */
    const val MAX_JPEG_BYTES = 2 * 1024 * 1024

    private class Frame(
        val jpeg: ByteArray,
        val depositedAtMs: Long
    )

    private val frames = mutableMapOf<OcrLogic.Source, Frame>()

    @Synchronized
    fun deposit(
        source: OcrLogic.Source,
        jpeg: ByteArray,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (source == OcrLogic.Source.SCREEN) return
        if (jpeg.isEmpty() || jpeg.size > MAX_JPEG_BYTES) return
        frames[source] = Frame(jpeg.copyOf(), nowMs)
    }

    /** Consumes and returns the frame, or null if none/expired. */
    @Synchronized
    fun take(
        source: OcrLogic.Source,
        nowMs: Long = System.currentTimeMillis()
    ): ByteArray? {
        val frame = frames.remove(source) ?: return null
        if (nowMs - frame.depositedAtMs > TTL_MS) return null
        return frame.jpeg
    }

    @Synchronized
    fun clear() {
        frames.clear()
    }
}
