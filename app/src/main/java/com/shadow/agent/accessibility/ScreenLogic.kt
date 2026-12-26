package com.shadow.agent.accessibility

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Pure screen-inspection logic (no Android APIs, JVM unit-tested):
 * compact element filtering/redaction for the model, tap-target
 * matching across text/contentDescription/hint/viewId, clickable
 * parent traversal, and submit-button selection.
 */
data class RawNode(
    val id: Int,
    val text: String = "",
    val contentDescription: String = "",
    val hintText: String = "",
    val viewId: String = "",
    val className: String = "View",
    val isClickable: Boolean = false,
    val isEditable: Boolean = false,
    val isFocused: Boolean = false,
    val isPassword: Boolean = false,
    val isScrollable: Boolean = false,
    val isCheckable: Boolean = false,
    val boundsLeft: Int = 0,
    val boundsTop: Int = 0,
    val boundsRight: Int = 0,
    val boundsBottom: Int = 0,
    val parentId: Int? = null
) {
    val centerX: Int get() = (boundsLeft + boundsRight) / 2
    val centerY: Int get() = (boundsTop + boundsBottom) / 2
    val hasLabel: Boolean
        get() = text.isNotBlank() || contentDescription.isNotBlank() ||
            hintText.isNotBlank() || viewId.isNotBlank()
}

object ScreenLogic {

    const val MAX_ELEMENTS = 50
    const val REDACTED_PASSWORD = "[REDACTED_PASSWORD]"
    const val REDACTED_CODE = "[REDACTED_CODE]"
    private val SENSITIVE_WORDS = listOf(
        "otp", "pin", "password", "passcode", "cvv", "verification code"
    )
    val SUBMIT_LABELS = listOf(
        "search", "submit", "go", "send", "done", "next", "enter"
    )

    /** Redacts password/OTP values before anything reaches the model. */
    fun redact(node: RawNode): RawNode = when {
        node.isPassword -> node.copy(
            text = REDACTED_PASSWORD,
            contentDescription = REDACTED_PASSWORD,
            hintText = ""
        )
        node.isEditable && node.text.isNotBlank() &&
            isSensitiveLabel(node) ->
            node.copy(text = REDACTED_CODE)
        else -> node
    }

    fun isSensitiveLabel(node: RawNode): Boolean {
        val label = "${node.text} ${node.contentDescription} " +
            "${node.hintText} ${node.viewId}".lowercase()
        return SENSITIVE_WORDS.any { word ->
            Regex("\\b${Regex.escape(word)}\\b").containsMatchIn(label)
        }
    }

    /**
     * Compact model-facing list: interactive or labelled nodes only,
     * empty/decorative dropped, redacted, capped, reading order.
     */
    fun filterElements(
        nodes: List<RawNode>,
        cap: Int = MAX_ELEMENTS
    ): List<RawNode> = nodes
        .filter { node ->
            node.isClickable || node.isEditable || node.isScrollable ||
                node.isCheckable || node.hasLabel
        }
        .map { redact(it) }
        .sortedWith(compareBy({ it.boundsTop }, { it.boundsLeft }))
        .take(cap)
        .mapIndexed { index, node -> node.copy(id = index + 1) }

    /** Compact JSON snapshot attached to tool responses. */
    fun snapshotJson(packageName: String, nodes: List<RawNode>): String {
        val elements = filterElements(nodes)
        return buildJsonObject {
            put("package", packageName)
            putJsonArray("elements") {
                elements.forEach { node ->
                    add(buildJsonObject {
                        put("id", node.id)
                        if (node.text.isNotBlank()) put("text", node.text)
                        if (node.contentDescription.isNotBlank()) {
                            put("contentDescription", node.contentDescription)
                        }
                        if (node.hintText.isNotBlank()) {
                            put("hint", node.hintText)
                        }
                        if (node.viewId.isNotBlank()) {
                            put("viewId", node.viewId)
                        }
                        put("className", node.className)
                        put("isClickable", node.isClickable)
                        put("isEditable", node.isEditable)
                        put("isFocused", node.isFocused)
                        putJsonObject("bounds") {
                            put("left", node.boundsLeft)
                            put("top", node.boundsTop)
                            put("right", node.boundsRight)
                            put("bottom", node.boundsBottom)
                        }
                    })
                }
            }
        }.toString()
    }

    private fun fields(node: RawNode): List<String> = listOf(
        node.text, node.contentDescription, node.hintText, node.viewId
    ).filter { it.isNotBlank() }

    /** Normalized viewId tail: "com.app:id/search_button" -> "search button". */
    private fun normalize(value: String): String = value.lowercase()
        .substringAfterLast('/')
        .replace('_', ' ')
        .replace('-', ' ')
        .replace(Regex("\\s+"), " ")
        .trim()

    /**
     * Best tap target for [query]: exact match first (any field,
     * viewId normalized so "Search" hits search_button), then
     * contains; clickable nodes preferred within each tier.
     */
    fun matchTapTarget(nodes: List<RawNode>, query: String): RawNode? {
        val q = normalize(query)
        if (q.isEmpty()) return null
        query.trim().toIntOrNull()?.let { id ->
            nodes.firstOrNull { it.id == id }?.let { return it }
        }
        val exact = nodes.filter { node ->
            fields(node).any { normalize(it) == q }
        }
        val contains = nodes.filter { node ->
            fields(node).any { normalize(it).contains(q) }
        }
        val wordContains = nodes.filter { node ->
            fields(node).any { field ->
                normalize(field).split(' ').contains(q)
            }
        }
        return listOf(exact, wordContains, contains)
            .firstOrNull { it.isNotEmpty() }
            ?.let { tier ->
                tier.firstOrNull { it.isClickable } ?: tier.first()
            }
    }

    /** Nearest clickable ancestor (including self), or null. */
    fun clickableAncestor(
        nodes: List<RawNode>,
        node: RawNode
    ): RawNode? {
        val byId = nodes.associateBy { it.id }
        var current: RawNode? = node
        var guard = 0
        while (current != null && guard++ < 32) {
            if (current.isClickable) return current
            current = current.parentId?.let { byId[it] }
        }
        return null
    }

    /** Editable target: named match, else focused, else first editable. */
    fun matchEditable(
        nodes: List<RawNode>,
        targetHint: String?
    ): RawNode? {
        val editables = nodes.filter { it.isEditable }
        if (!targetHint.isNullOrBlank()) {
            matchTapTarget(editables, targetHint)?.let { return it }
        }
        return editables.firstOrNull { it.isFocused }
            ?: editables.firstOrNull()
    }

    /**
     * Submit fallback target: suggestion exactly matching the typed
     * text first, then a Search/Submit/Go/Send button.
     */
    fun matchSubmitTarget(
        nodes: List<RawNode>,
        typedText: String
    ): RawNode? {
        val typed = typedText.trim()
        if (typed.isNotEmpty()) {
            nodes.firstOrNull { node ->
                node.isClickable &&
                    (node.text.equals(typed, ignoreCase = true) ||
                        node.contentDescription.equals(
                            typed, ignoreCase = true
                        ))
            }?.let { return it }
        }
        return SUBMIT_LABELS.firstNotNullOfOrNull { label ->
            matchTapTarget(nodes.filter { it.isClickable }, label)
        }
    }

    /** Submit strategy order, pure for tests. */
    fun submitPlan(sdkInt: Int): List<String> =
        if (sdkInt >= 30) {
            listOf("IME_ENTER", "SUBMIT_BUTTON", "IME_ACTION_TAP")
        } else {
            listOf("SUBMIT_BUTTON", "IME_ACTION_TAP")
        }
}
