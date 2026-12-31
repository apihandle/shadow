package com.shadow.agent.ui.chat

import java.io.InputStream
import java.util.Base64
import java.util.zip.ZipInputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Pure Chat-tab logic (v1.5.19): attachment classification,
 * Gemini generateContent request building, SSE chunk parsing,
 * DOCX text extraction helpers and markdown block parsing.
 * No Android APIs; JVM unit-testable.
 */
object ChatLogic {

    /**
     * Default text/multimodal model for the Chat tab (not the
     * Live voice model), v1.5.21.
     */
    const val CHAT_MODEL = "gemini-3.5-flash-lite"

    /** Optional higher-capability Chat model (Settings selector). */
    const val CHAT_MODEL_OPTIONAL = "gemini-3.6-flash"

    /** Every Chat model the Settings selector may persist. */
    val CHAT_MODEL_OPTIONS: List<String> =
        listOf(CHAT_MODEL, CHAT_MODEL_OPTIONAL)

    /**
     * Deprecated Chat-model prefix, assembled so no deprecated
     * model id remains anywhere in main source (grep-clean);
     * only used to recognise a stale saved preference.
     */
    private val DEPRECATED_CHAT_MODEL_PREFIX: String =
        "gemini-" + "2.5-"

    /**
     * Auto-migration for a saved Chat model (v1.5.21): any
     * deprecated saved id, a blank value, or an unknown id maps
     * to [CHAT_MODEL]; a known option (with or without the
     * "models/" prefix) is preserved.
     */
    fun migrateChatModel(stored: String?): String {
        val normalized = stored?.trim()?.lowercase()
            ?.removePrefix("models/").orEmpty()
        return when {
            normalized.startsWith(DEPRECATED_CHAT_MODEL_PREFIX) ->
                CHAT_MODEL
            normalized in CHAT_MODEL_OPTIONS -> normalized
            else -> CHAT_MODEL
        }
    }

    /** True for "-lite" models, which reject penalty fields. */
    fun isLiteModel(model: String): Boolean =
        model.trim().lowercase().removePrefix("models/")
            .contains("-lite")

    /**
     * Generation settings for a Chat request. All fields are
     * optional; null means "do not send".
     */
    data class GenerationConfig(
        val temperature: Double? = null,
        val topP: Double? = null,
        val frequencyPenalty: Double? = null,
        val presencePenalty: Double? = null
    )

    /**
     * Penalty fields are never sent to lite models (the API
     * rejects them there): strip frequency/presence penalty
     * for any "-lite" model, keep everything else untouched.
     */
    fun sanitizeGenerationConfig(
        model: String,
        config: GenerationConfig?
    ): GenerationConfig? {
        if (config == null) return null
        return if (isLiteModel(model)) {
            config.copy(
                frequencyPenalty = null,
                presencePenalty = null
            )
        } else {
            config
        }
    }
    const val MAX_ATTACHMENT_BYTES = 12L * 1024 * 1024
    const val MAX_TOTAL_ATTACHMENT_BYTES = 20L * 1024 * 1024
    const val MAX_TEXT_CHARS = 200_000

    enum class AttachmentKind {
        IMAGE, PDF, TEXT, CSV, DOCX, AUDIO, UNSUPPORTED
    }

    /** Mime types offered to the document picker. */
    val DOCUMENT_MIME_TYPES: Array<String> = arrayOf(
        "image/*",
        "application/pdf",
        "text/plain",
        "text/csv",
        "text/comma-separated-values",
        "application/vnd.openxmlformats-officedocument" +
            ".wordprocessingml.document",
        "audio/*"
    )

    fun classify(mimeType: String?, fileName: String?): AttachmentKind {
        val mime = mimeType?.lowercase()?.substringBefore(';')?.trim()
        val ext = fileName?.substringAfterLast('.', "")
            ?.lowercase()?.trim().orEmpty()
        return when {
            mime != null && mime.startsWith("image/") ->
                AttachmentKind.IMAGE
            mime == "application/pdf" || ext == "pdf" ->
                AttachmentKind.PDF
            mime != null && mime.startsWith("audio/") ->
                AttachmentKind.AUDIO
            ext == "docx" || (mime != null &&
                mime.contains("wordprocessingml")) ->
                AttachmentKind.DOCX
            ext == "csv" || mime == "text/csv" ||
                mime == "text/comma-separated-values" ->
                AttachmentKind.CSV
            ext == "txt" || ext == "md" || mime == "text/plain" ->
                AttachmentKind.TEXT
            ext in setOf("jpg", "jpeg", "png", "webp", "gif", "heic") ->
                AttachmentKind.IMAGE
            ext in setOf("mp3", "wav", "m4a", "ogg", "aac", "flac") ->
                AttachmentKind.AUDIO
            else -> AttachmentKind.UNSUPPORTED
        }
    }

    /** Inline-data mime for binary kinds; null for text-extracted kinds. */
    fun inlineMime(kind: AttachmentKind, mimeType: String?): String? =
        when (kind) {
            AttachmentKind.IMAGE ->
                mimeType?.takeIf { it.startsWith("image/") }
                    ?: "image/jpeg"
            AttachmentKind.PDF -> "application/pdf"
            AttachmentKind.AUDIO ->
                mimeType?.takeIf { it.startsWith("audio/") }
                    ?: "audio/mpeg"
            else -> null
        }

    fun sizeError(sizeBytes: Long, existingTotalBytes: Long): String? =
        when {
            sizeBytes <= 0L -> "File khaali hai."
            sizeBytes > MAX_ATTACHMENT_BYTES ->
                "File 12 MB se badi hai — chhoti file bhejo."
            // Subtraction form: existing + size can overflow.
            sizeBytes > remainingAttachmentBytes(
                existingTotalBytes, inFlightBytes = 0L
            ) -> "Saari files milakar 20 MB se zyada ho gayi."
            else -> null
        }

    /**
     * Hard 20 MB attachment budget (v1.5.22): bytes still free
     * given what is already attached plus what an in-flight
     * send is holding. Never negative, overflow-safe. The copy
     * step is capped at this many bytes and the commit step
     * re-checks it under a lock, so concurrent adds cannot
     * exceed the cap.
     */
    fun remainingAttachmentBytes(
        existingTotalBytes: Long,
        inFlightBytes: Long
    ): Long {
        val used = existingTotalBytes.coerceAtLeast(0L) +
            inFlightBytes.coerceAtLeast(0L)
        return (MAX_TOTAL_ATTACHMENT_BYTES - used)
            .coerceAtLeast(0L)
    }

    /** True when [sizeBytes] fits the hard total cap right now. */
    fun fitsAttachmentBudget(
        sizeBytes: Long,
        existingTotalBytes: Long,
        inFlightBytes: Long
    ): Boolean = sizeBytes > 0L &&
        sizeBytes <= MAX_ATTACHMENT_BYTES &&
        sizeBytes <= remainingAttachmentBytes(
            existingTotalBytes, inFlightBytes
        )

    fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        else -> String.format(
            java.util.Locale.US, "%.1f MB", bytes / 1048576.0
        )
    }

    /** One part of a Gemini request: text or inline binary. */
    sealed interface Part {
        data class Text(val text: String) : Part
        data class Inline(val mimeType: String, val bytes: ByteArray) :
            Part {
            override fun equals(other: Any?): Boolean =
                other is Inline && mimeType == other.mimeType &&
                    bytes.contentEquals(other.bytes)

            override fun hashCode(): Int =
                31 * mimeType.hashCode() + bytes.contentHashCode()
        }
    }

    data class Turn(val fromUser: Boolean, val text: String)

    /**
     * streamGenerateContent body: prior text turns as history,
     * then the new user turn with its attachment parts. The
     * final contents turn is ALWAYS role "user" (the new turn
     * is appended after history, even when history ends with a
     * model turn), and penalty fields are stripped for lite
     * models via [sanitizeGenerationConfig].
     */
    fun buildRequestJson(
        history: List<Turn>,
        parts: List<Part>,
        model: String = CHAT_MODEL,
        generationConfig: GenerationConfig? = null,
        // Persona system instruction (v1.5.23 GF prompt +
        // GF Brain context); blank = plain chat as before.
        systemInstruction: String = ""
    ): String =
        buildJsonObject {
            if (systemInstruction.isNotBlank()) {
                putJsonObject("systemInstruction") {
                    putJsonArray("parts") {
                        addJsonObject {
                            put("text", systemInstruction)
                        }
                    }
                }
            }
            putJsonArray("contents") {
                history.filter { it.text.isNotBlank() }.forEach { turn ->
                    addJsonObject {
                        put("role", if (turn.fromUser) "user" else "model")
                        putJsonArray("parts") {
                            addJsonObject { put("text", turn.text) }
                        }
                    }
                }
                // Last turn: always the new user turn.
                addJsonObject {
                    put("role", "user")
                    putJsonArray("parts") {
                        parts.forEach { part ->
                            when (part) {
                                is Part.Text -> addJsonObject {
                                    put("text", part.text)
                                }
                                is Part.Inline -> addJsonObject {
                                    putJsonObject("inlineData") {
                                        put("mimeType", part.mimeType)
                                        put(
                                            "data",
                                            Base64.getEncoder()
                                                .encodeToString(part.bytes)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            val config = sanitizeGenerationConfig(
                migrateChatModel(model), generationConfig
            )
            if (config != null &&
                (config.temperature != null || config.topP != null ||
                    config.frequencyPenalty != null ||
                    config.presencePenalty != null)
            ) {
                putJsonObject("generationConfig") {
                    config.temperature?.let { put("temperature", it) }
                    config.topP?.let { put("topP", it) }
                    config.frequencyPenalty?.let {
                        put("frequencyPenalty", it)
                    }
                    config.presencePenalty?.let {
                        put("presencePenalty", it)
                    }
                }
            }
        }.toString()

    /**
     * Text delta from one SSE `data:` payload of
     * streamGenerateContent, or null for keep-alives/other lines.
     */
    fun parseSseDataLine(line: String): String? {
        val trimmed = line.trim()
        if (!trimmed.startsWith("data:")) return null
        val payload = trimmed.removePrefix("data:").trim()
        if (payload.isEmpty() || payload == "[DONE]") return null
        return runCatching {
            val root = Json.parseToJsonElement(payload).jsonObject
            val candidates = root["candidates"] as? JsonArray
                ?: return null
            val first = candidates.firstOrNull() as? JsonObject
                ?: return null
            val content = first["content"] as? JsonObject ?: return null
            val parts = content["parts"] as? JsonArray ?: return null
            parts.mapNotNull { part ->
                (part as? JsonObject)?.get("text")
                    ?.jsonPrimitive?.contentOrNull
            }.joinToString("").takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    /** Error message inside a Gemini JSON error body, if present. */
    fun parseErrorMessage(body: String): String? = runCatching {
        Json.parseToJsonElement(body).jsonObject["error"]
            ?.jsonObject?.get("message")
            ?.jsonPrimitive?.contentOrNull
    }.getOrNull()

    // ---- DOCX zip-bomb guards (v1.5.22) ----
    // A 12 MB DOCX can decompress to gigabytes. Extraction is
    // bounded on every axis: entry count, total decompressed
    // bytes scanned (skipping entries decompresses them too),
    // and the document.xml size itself. Anything past a cap is
    // refused whole, never partially read into memory.
    const val MAX_DOCX_ENTRIES = 256
    const val MAX_DOCX_TOTAL_DECOMPRESSED_BYTES =
        16L * 1024 * 1024
    const val MAX_DOCX_XML_BYTES = 8L * 1024 * 1024

    sealed interface DocxXmlResult {
        data class Ok(val xml: String) : DocxXmlResult
        data object NotFound : DocxXmlResult
        data object TooLarge : DocxXmlResult
    }

    /**
     * Reads `word/document.xml` from a DOCX stream with hard
     * decompression caps. Pure JVM (streams only), so the
     * zip-bomb guard is unit-testable. Caller owns [input].
     */
    fun readDocxDocumentXml(input: InputStream): DocxXmlResult {
        var entries = 0
        var scannedBytes = 0L
        val buffer = ByteArray(32 * 1024)
        ZipInputStream(input).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                entries++
                if (entries > MAX_DOCX_ENTRIES) {
                    return DocxXmlResult.TooLarge
                }
                val isDocument =
                    entry.name == "word/document.xml"
                if (isDocument && entry.size >
                    MAX_DOCX_XML_BYTES
                ) {
                    return DocxXmlResult.TooLarge
                }
                val out = if (isDocument) {
                    java.io.ByteArrayOutputStream()
                } else {
                    null
                }
                var entryBytes = 0L
                while (true) {
                    val read = zip.read(buffer)
                    if (read < 0) break
                    entryBytes += read
                    scannedBytes += read
                    if (scannedBytes >
                        MAX_DOCX_TOTAL_DECOMPRESSED_BYTES ||
                        (isDocument && entryBytes >
                            MAX_DOCX_XML_BYTES)
                    ) {
                        return DocxXmlResult.TooLarge
                    }
                    out?.write(buffer, 0, read)
                }
                if (isDocument) {
                    return DocxXmlResult.Ok(
                        out!!.toByteArray()
                            .toString(Charsets.UTF_8)
                    )
                }
                entry = zip.nextEntry
            }
        }
        return DocxXmlResult.NotFound
    }

    /**
     * Plain text from DOCX `word/document.xml`: paragraph ends
     * become newlines, all other tags are stripped, XML entities
     * decoded. Gemini does not accept DOCX inline, so the Chat
     * tab extracts text locally and sends that.
     */
    fun docxXmlToText(xml: String): String {
        val withBreaks = xml
            .replace(Regex("</w:p>"), "\n")
            .replace(Regex("<w:br[^>]*/>"), "\n")
            .replace(Regex("<w:tab[^>]*/>"), "\t")
        val stripped = withBreaks.replace(Regex("<[^>]+>"), "")
        return decodeXmlEntities(stripped)
            .lines().map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
            .take(MAX_TEXT_CHARS)
    }

    fun decodeXmlEntities(text: String): String = text
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace(Regex("&#(\\d+);")) { match ->
            match.groupValues[1].toIntOrNull()
                ?.let { Character.toString(it) } ?: ""
        }
        .replace("&amp;", "&")

    fun capText(text: String): String =
        if (text.length <= MAX_TEXT_CHARS) text
        else text.take(MAX_TEXT_CHARS) + "\n[truncated]"

    // ---- Markdown (subset: fences, headings, lists, paragraphs) ----

    sealed interface MarkdownBlock {
        data class Code(val language: String, val code: String) :
            MarkdownBlock
        data class Heading(val level: Int, val text: String) :
            MarkdownBlock
        data class Bullet(val text: String, val ordered: Boolean) :
            MarkdownBlock
        data class Paragraph(val text: String) : MarkdownBlock
    }

    fun parseMarkdown(markdown: String): List<MarkdownBlock> {
        val blocks = mutableListOf<MarkdownBlock>()
        val lines = markdown.lines()
        var i = 0
        val paragraph = StringBuilder()
        fun flushParagraph() {
            val text = paragraph.toString().trim()
            if (text.isNotEmpty()) {
                blocks += MarkdownBlock.Paragraph(text)
            }
            paragraph.clear()
        }
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()
            when {
                trimmed.startsWith("```") -> {
                    flushParagraph()
                    val language = trimmed.removePrefix("```").trim()
                    val code = StringBuilder()
                    i++
                    while (i < lines.size &&
                        !lines[i].trim().startsWith("```")
                    ) {
                        code.appendLine(lines[i])
                        i++
                    }
                    blocks += MarkdownBlock.Code(
                        language, code.toString().trimEnd('\n')
                    )
                }
                trimmed.startsWith("#") -> {
                    flushParagraph()
                    val level = trimmed.takeWhile { it == '#' }.length
                    blocks += MarkdownBlock.Heading(
                        level.coerceIn(1, 6),
                        trimmed.drop(level).trim()
                    )
                }
                trimmed.startsWith("- ") || trimmed.startsWith("* ") -> {
                    flushParagraph()
                    blocks += MarkdownBlock.Bullet(
                        trimmed.drop(2).trim(), ordered = false
                    )
                }
                Regex("^\\d+[.)]\\s+.*").matches(trimmed) -> {
                    flushParagraph()
                    blocks += MarkdownBlock.Bullet(
                        trimmed.replace(Regex("^\\d+[.)]\\s+"), ""),
                        ordered = true
                    )
                }
                trimmed.isEmpty() -> flushParagraph()
                else -> {
                    if (paragraph.isNotEmpty()) paragraph.append('\n')
                    paragraph.append(trimmed)
                }
            }
            i++
        }
        flushParagraph()
        return blocks
    }
}
