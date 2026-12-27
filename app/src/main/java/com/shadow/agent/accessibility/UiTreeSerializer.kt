package com.shadow.agent.accessibility

import android.graphics.Rect
import android.os.Build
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
    val isPassword: Boolean,
    val hintText: String = "",
    val viewId: String = "",
    val isFocused: Boolean = false,
    val parentId: Int? = null,
    val isChecked: Boolean? = null,
    val isEnabled: Boolean = true,
    val stateDescription: String = "",
    val occludedByKeyboard: Boolean = false,
    val windowType: String = "",
    /** AccessibilityNodeInfo.tooltipText (API 28+), "" below. */
    val tooltipText: String = "",
    /** AccessibilityNodeInfo.paneTitle (API 28+), "" below. */
    val paneTitle: String = "",
    /** Descendant labels aggregated onto this clickable (v1.5.2). */
    val aggregatedLabel: String = ""
) {
    fun toRawNode(): RawNode = RawNode(
        id = id, text = text, contentDescription = contentDesc,
        hintText = hintText, viewId = viewId, className = className,
        isClickable = isClickable, isEditable = isEditable,
        isFocused = isFocused, isPassword = isPassword,
        isScrollable = isScrollable, isCheckable = isCheckable,
        boundsLeft = bounds.left, boundsTop = bounds.top,
        boundsRight = bounds.right, boundsBottom = bounds.bottom,
        parentId = parentId, isChecked = isChecked,
        isEnabled = isEnabled,
        stateDescription = stateDescription,
        occludedByKeyboard = occludedByKeyboard,
        windowType = windowType, tooltipText = tooltipText,
        paneTitle = paneTitle, aggregatedLabel = aggregatedLabel
    )
}

/** Compact, privacy-redacted view of the current screen for the local LLM. */
data class ScreenSnapshot(
    val packageName: String,
    val elements: List<UiElement>,
    val compactPromptText: String,
    val screenHash: String,
    val keyboardOpen: Boolean = false,
    val keyboardTopNorm: Int? = null,
    val isDismissiblePopup: Boolean = false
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
 * left-to-right, so tool targeting stays fast and bounded.
 */
class UiTreeSerializer {

    private var tempCounter = 1

    fun serialize(
        root: AccessibilityNodeInfo?,
        screenWidth: Int,
        screenHeight: Int
    ): ScreenSnapshot = serializeWindows(
        roots = listOfNotNull(root?.let { "APPLICATION" to it }),
        keyboardTopPx = null,
        screenWidth = screenWidth,
        screenHeight = screenHeight
    )

    /**
     * Multi-window snapshot (v1.5.1): traverses the active window
     * plus all TYPE_APPLICATION / TYPE_SYSTEM windows so popup
     * comment dialogs above the keyboard are indexed. Nodes under
     * the IME are flagged occludedByKeyboard. The keyboard is
     * never hidden (no SHOW_MODE_HIDDEN anywhere).
     */
    fun serializeWindows(
        roots: List<Pair<String, AccessibilityNodeInfo>>,
        keyboardTopPx: Int?,
        screenWidth: Int,
        screenHeight: Int
    ): ScreenSnapshot {
        if (roots.isEmpty()) {
            return ScreenSnapshot(
                packageName = "",
                elements = emptyList(),
                compactPromptText = "",
                screenHash = sha256Hex(""),
                keyboardOpen = keyboardTopPx != null,
                keyboardTopNorm = keyboardTopNorm(
                    keyboardTopPx, screenHeight
                )
            )
        }
        val packageName = roots
            .firstOrNull { it.first == "APPLICATION" }?.second
            ?.packageName?.toString()
            ?: roots.first().second.packageName?.toString().orEmpty()
        tempCounter = 1
        val collected = ArrayList<UiElement>()
        for ((windowType, root) in roots) {
            val before = collected.size
            traverse(
                root, screenWidth, screenHeight, collected,
                isRoot = true, parentTempId = null
            )
            for (i in before until collected.size) {
                val element = collected[i]
                collected[i] = element.copy(
                    windowType = windowType,
                    occludedByKeyboard = keyboardTopPx != null &&
                        element.centerY >= keyboardTopPx
                )
            }
        }
        val rawDeduped = ReliabilityLogic.dedupeNodes(
            collected.map { it.toRawNode() }
        )
        fun elementKey(element: UiElement): String = listOf(
            element.className, element.text, element.contentDesc,
            element.hintText, element.viewId, element.tooltipText,
            element.paneTitle, element.bounds.left,
            element.bounds.top, element.bounds.right,
            element.bounds.bottom
        ).joinToString("|")
        val keepKeys = rawDeduped.map {
            listOf(
                it.className, it.text, it.contentDescription,
                it.hintText, it.viewId, it.tooltipText, it.paneTitle,
                it.boundsLeft, it.boundsTop,
                it.boundsRight, it.boundsBottom
            ).joinToString("|")
        }.toSet()
        val dedupedElements = collected
            .filter { elementKey(it) in keepKeys }
            .distinctBy { elementKey(it) }
        val filteredRaw = ScreenLogic.filterElements(
            dedupedElements.map { it.toRawNode() }
        )
        val byKey = dedupedElements.associateBy { elementKey(it) }
        fun keyOf(raw: RawNode): String = listOf(
            raw.className, raw.text, raw.contentDescription,
            raw.hintText, raw.viewId, raw.tooltipText,
            raw.paneTitle, raw.boundsLeft,
            raw.boundsTop, raw.boundsRight, raw.boundsBottom
        ).joinToString("|")
        // filteredRaw ids/parentIds are already the new sequential
        // ids (parent = nearest kept ancestor); carry the
        // aggregated label computed during filtering across.
        val deduplicated = filteredRaw.mapNotNull { raw ->
            byKey[keyOf(raw)]?.copy(
                id = raw.id,
                parentId = raw.parentId,
                aggregatedLabel = raw.aggregatedLabel
            )
        }
        val compactText = deduplicated.joinToString(separator = "\n") { element ->
            buildString {
                append("[${element.id}] ${element.className}")
                if (element.text.isNotBlank()) append(" \"${element.text}\"")
                if (element.contentDesc.isNotBlank() &&
                    element.contentDesc != element.text
                ) {
                    append(" desc=\"${element.contentDesc}\"")
                }
                if (element.hintText.isNotBlank()) {
                    append(" hint=\"${element.hintText}\"")
                }
                if (element.tooltipText.isNotBlank() &&
                    element.tooltipText != element.text &&
                    element.tooltipText != element.contentDesc
                ) {
                    append(" tooltip=\"${element.tooltipText}\"")
                }
                if (element.paneTitle.isNotBlank()) {
                    append(" pane=\"${element.paneTitle}\"")
                }
                if (element.aggregatedLabel.isNotBlank() &&
                    element.aggregatedLabel != element.text &&
                    element.aggregatedLabel != element.contentDesc
                ) {
                    append(" label=\"${element.aggregatedLabel}\"")
                }
                append(" center=(${element.centerX},${element.centerY})")
                if (element.isClickable) append(" clickable")
                if (element.isEditable) append(" editable")
                if (element.isScrollable) append(" scrollable")
                if (element.isCheckable) {
                    append(" checkable checked=${element.isChecked}")
                }
                if (!element.isEnabled) append(" disabled")
                if (element.stateDescription.isNotBlank()) {
                    append(" state=\"${element.stateDescription}\"")
                }
                if (element.occludedByKeyboard) {
                    append(" occludedByKeyboard")
                }
                if (element.isPassword) append(" password")
            }
        }
        val rawNodes = deduplicated.map { it.toRawNode() }
        return ScreenSnapshot(
            packageName = packageName,
            elements = deduplicated,
            compactPromptText = compactText,
            screenHash = sha256Hex(packageName + compactText),
            keyboardOpen = keyboardTopPx != null,
            keyboardTopNorm = keyboardTopNorm(
                keyboardTopPx, screenHeight
            ),
            isDismissiblePopup = ReliabilityLogic.isDismissiblePopup(
                packageName, rawNodes
            )
        )
    }

    private fun keyboardTopNorm(
        keyboardTopPx: Int?,
        screenHeight: Int
    ): Int? = if (keyboardTopPx != null && screenHeight > 0) {
        (keyboardTopPx * 1000 / screenHeight).coerceIn(0, 1000)
    } else {
        null
    }

    private fun traverse(
        node: AccessibilityNodeInfo,
        screenWidth: Int,
        screenHeight: Int,
        collected: MutableList<UiElement>,
        isRoot: Boolean = false,
        parentTempId: Int? = null
    ) {
        var myTempId: Int? = null
        try {
            if (node.isVisibleToUser) {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                val onScreen = bounds.width() > 0 && bounds.height() > 0 &&
                    bounds.right > 0 && bounds.bottom > 0 &&
                    bounds.left < screenWidth && bounds.top < screenHeight
                if (onScreen) {
                    toElement(node, bounds, parentTempId)?.let {
                        myTempId = tempCounter++
                        collected.add(it.copy(id = myTempId!!))
                    }
                }
            }
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                traverse(child, screenWidth, screenHeight, collected, parentTempId = myTempId ?: parentTempId)
            }
        } finally {
            if (!isRoot) {
                @Suppress("DEPRECATION")
                runCatching { node.recycle() }
            }
        }
    }

    private fun toElement(
        node: AccessibilityNodeInfo,
        bounds: Rect,
        parentTempId: Int? = null
    ): UiElement? {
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

        // tooltipText / paneTitle are API 28+; empty on older
        // phones (minSdk 26). Password fields never expose them.
        val tooltipText = if (!isPassword &&
            Build.VERSION.SDK_INT >= 28
        ) {
            node.tooltipText?.toString()?.trim().orEmpty()
                .take(MAX_LABEL_LENGTH)
        } else {
            ""
        }
        val paneTitle = if (!isPassword &&
            Build.VERSION.SDK_INT >= 28
        ) {
            node.paneTitle?.toString()?.trim().orEmpty()
                .take(MAX_LABEL_LENGTH)
        } else {
            ""
        }
        val actionable = node.isClickable || isEditable ||
            node.isScrollable || node.isCheckable || node.isLongClickable
        val textBearing = text.isNotBlank() || contentDesc.isNotBlank() ||
            !node.hintText.isNullOrBlank() ||
            !node.viewIdResourceName.isNullOrBlank() ||
            tooltipText.isNotBlank() || paneTitle.isNotBlank()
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
            isPassword = isPassword,
            hintText = if (isPassword) "" else
                node.hintText?.toString()?.trim().orEmpty()
                    .take(MAX_LABEL_LENGTH),
            viewId = node.viewIdResourceName.orEmpty(),
            isFocused = node.isFocused,
            parentId = parentTempId,
            isChecked = if (node.isCheckable) node.isChecked else null,
            isEnabled = node.isEnabled,
            // stateDescription is API 30+; empty on older phones.
            stateDescription = if (Build.VERSION.SDK_INT >= 30) {
                node.stateDescription?.toString()?.trim().orEmpty()
                    .take(MAX_LABEL_LENGTH)
            } else {
                ""
            },
            tooltipText = tooltipText,
            paneTitle = paneTitle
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
