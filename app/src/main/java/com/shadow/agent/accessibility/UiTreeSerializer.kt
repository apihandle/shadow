package com.shadow.agent.accessibility

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import java.security.MessageDigest

/** One actionable or text-bearing element of the current screen. */
data class UiElement(
    val id: Int,
    val className: String,
    val text: String,
    val contentDesc: String,
    val bounds: Rect,
    val centerX: Int,
    val centerY: Int,
    val isClickable: Boolean,
    val isEditable: Boolean,
    val isScrollable: Boolean,
    val isCheckable: Boolean,
    val isPassword: Boolean
)

/** Compact, privacy-redacted view of the current screen for the local LLM. */
data class ScreenSnapshot(
    val packageName: String,
    val elements: List<UiElement>,
    val compactPromptText: String,
    val screenHash: String
) {
    fun elementById(id: Int): UiElement? = elements.firstOrNull { it.id == id }
}

/**
 * Turns the accessibility node tree into a small, deterministic snapshot.
 *
 * Privacy is enforced here, before anything reaches the language model:
 * password fields are replaced with [REDACTED_PASSWORD], and editable
 * OTP/PIN fields have their entered value replaced as well. The snapshot
 * is capped at [MAX_ELEMENTS] elements, sorted top-to-bottom and
 * left-to-right, so a 1.5B model on an ECO phone gets a tight prompt.
 */
class UiTreeSerializer {

    fun serialize(
        root: AccessibilityNodeInfo?,
        screenWidth: Int,
        screenHeight: Int
    ): ScreenSnapshot {
        if (root == null) {
            return ScreenSnapshot(
                packageName = "",
                elements = emptyList(),
                compactPromptText = "",
                screenHash = sha256Hex("")
            )
        }
        val packageName = root.packageName?.toString().orEmpty()
        val collected = ArrayList<UiElement>()
        traverse(root, screenWidth, screenHeight, collected, isRoot = true)

        val deduplicated = deduplicate(collected)
            .sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
            .take(MAX_ELEMENTS)
            .mapIndexed { index, element -> element.copy(id = index + 1) }

        val compactText = deduplicated.joinToString(separator = "\n") { element ->
            buildString {
                append("[${element.id}] ${element.className}")
                if (element.text.isNotBlank()) append(" \"${element.text}\"")
                if (element.contentDesc.isNotBlank() &&
                    element.contentDesc != element.text
                ) {
                    append(" desc=\"${element.contentDesc}\"")
                }
                append(" center=(${element.centerX},${element.centerY})")
                if (element.isClickable) append(" clickable")
                if (element.isEditable) append(" editable")
                if (element.isScrollable) append(" scrollable")
                if (element.isCheckable) append(" checkable")
                if (element.isPassword) append(" password")
            }
        }
        return ScreenSnapshot(
            packageName = packageName,
            elements = deduplicated,
            compactPromptText = compactText,
            screenHash = sha256Hex(packageName + compactText)
        )
    }

    private fun traverse(
        node: AccessibilityNodeInfo,
        screenWidth: Int,
        screenHeight: Int,
        collected: MutableList<UiElement>,
        isRoot: Boolean = false
    ) {
        try {
            if (node.isVisibleToUser) {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                val onScreen = bounds.width() > 0 && bounds.height() > 0 &&
                    bounds.right > 0 && bounds.bottom > 0 &&
                    bounds.left < screenWidth && bounds.top < screenHeight
                if (onScreen) {
                    toElement(node, bounds)?.let { collected.add(it) }
                }
            }
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                traverse(child, screenWidth, screenHeight, collected)
            }
        } finally {
            if (!isRoot) {
                @Suppress("DEPRECATION")
                runCatching { node.recycle() }
            }
        }
    }

    private fun toElement(node: AccessibilityNodeInfo, bounds: Rect): UiElement? {
        val isPassword = node.isPassword
        val rawText = node.text?.toString()?.trim().orEmpty()
        val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
        val isEditable = node.isEditable
        val sensitiveCodeField = isEditable && isSensitiveCodeLabel(rawText, rawDesc)

        val text: String
        val contentDesc: String
        when {
            isPassword -> {
                text = REDACTED_PASSWORD
                contentDesc = REDACTED_PASSWORD
            }
            sensitiveCodeField && rawText.isNotBlank() -> {
                text = REDACTED_CODE
                contentDesc = rawDesc
            }
            else -> {
                text = rawText
                contentDesc = rawDesc
            }
        }

        val actionable = node.isClickable || isEditable ||
            node.isScrollable || node.isCheckable || node.isLongClickable
        val textBearing = text.isNotBlank() || contentDesc.isNotBlank()
        if (!actionable && !textBearing) return null

        return UiElement(
            id = 0,
            className = node.className?.toString()
                ?.substringAfterLast('.')
                .orEmpty()
                .ifBlank { "View" },
            text = text.take(MAX_LABEL_LENGTH),
            contentDesc = contentDesc.take(MAX_LABEL_LENGTH),
            bounds = Rect(bounds),
            centerX = bounds.centerX(),
            centerY = bounds.centerY(),
            isClickable = node.isClickable,
            isEditable = isEditable,
            isScrollable = node.isScrollable,
            isCheckable = node.isCheckable,
            isPassword = isPassword
        )
    }

    private fun isSensitiveCodeLabel(text: String, contentDesc: String): Boolean {
        val label = "$text $contentDesc".lowercase()
        return SENSITIVE_CODE_WORDS.any { word ->
            Regex("\\b${Regex.escape(word)}\\b").containsMatchIn(label)
        }
    }

    private fun deduplicate(elements: List<UiElement>): List<UiElement> {
        val seen = HashMap<String, UiElement>()
        for (element in elements) {
            val label = (element.text + "|" + element.contentDesc).lowercase()
            if (label == "|") {
                seen["bounds:${element.bounds}"] = element
                continue
            }
            val key = "$label@${element.centerX / 24},${element.centerY / 24}"
            val existing = seen[key]
            if (existing == null ||
                (element.isClickable && !existing.isClickable)
            ) {
                seen[key] = element
            }
        }
        return seen.values.toList()
    }

    private fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString(separator = "") { byte ->
            "%02x".format(byte.toInt() and 0xFF)
        }
    }

    companion object {
        const val REDACTED_PASSWORD = "[REDACTED_PASSWORD]"
        const val REDACTED_CODE = "[REDACTED_CODE]"
        private const val MAX_ELEMENTS = 60
        private const val MAX_LABEL_LENGTH = 120
        private val SENSITIVE_CODE_WORDS = listOf(
            "otp", "pin", "password", "passcode", "cvv", "verification code"
        )
    }
}
