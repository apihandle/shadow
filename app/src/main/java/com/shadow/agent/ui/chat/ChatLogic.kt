package com.shadow.agent.ui.chat

import java.util.Base64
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

    /** Text/multimodal model for the Chat tab (not the Live model). */
    const val CHAT_MODEL = "gemini-2.5-flash"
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
            existingTotalBytes + sizeBytes >
                MAX_TOTAL_ATTACHMENT_BYTES ->
                "Saari files milakar 20 MB se zyada ho gayi."
            else -> null
        }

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
     * then the new user turn with its attachment parts.
     */
    fun buildRequestJson(history: List<Turn>, parts: List<Part>): String =
        buildJsonObject {
            putJsonArray("contents") {
                history.filter { it.text.isNotBlank() }.forEach { turn ->
                    addJsonObject {
                        put("role", if (turn.fromUser) "user" else "model")
                        putJsonArray("parts") {
                            addJsonObject { put("text", turn.text) }
                        }
                    }
                }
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
