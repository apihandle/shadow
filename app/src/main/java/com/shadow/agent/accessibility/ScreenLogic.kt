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
    /**
     * Descendant labels aggregated onto this clickable ancestor
     * (v1.5.2, cap [ScreenLogic.MAX_AGGREGATED_LABEL_LENGTH]):
     * YouTube's comment Send icon often labels only a child
     * ImageView while the clickable container is unlabelled.
     */
    val aggregatedLabel: String = ""
) {
    val centerX: Int get() = (boundsLeft + boundsRight) / 2
    val centerY: Int get() = (boundsTop + boundsBottom) / 2
    val hasLabel: Boolean
        get() = text.isNotBlank() || contentDescription.isNotBlank() ||
            hintText.isNotBlank() || viewId.isNotBlank() ||
            tooltipText.isNotBlank() || paneTitle.isNotBlank() ||
            aggregatedLabel.isNotBlank()
}

object ScreenLogic {

    const val MAX_ELEMENTS = 60
    const val MAX_AGGREGATED_LABEL_LENGTH = 120
    const val REDACTED_PASSWORD = "[REDACTED_PASSWORD]"
    const val REDACTED_CODE = "[REDACTED_CODE]"
    private val SENSITIVE_WORDS = listOf(
        "otp", "pin", "password", "passcode", "cvv", "verification code"
    )
    val SUBMIT_LABELS = listOf(
        "search", "submit", "go", "send", "post", "comment",
        "done", "next", "enter"
    )

    /** Redacts password/OTP values before anything reaches the model. */
    fun redact(node: RawNode): RawNode = when {
        node.isPassword -> node.copy(
            text = REDACTED_PASSWORD,
            contentDescription = REDACTED_PASSWORD,
            hintText = "",
            tooltipText = "",
            paneTitle = "",
            aggregatedLabel = ""
        )
        node.isEditable && node.text.isNotBlank() &&
            isSensitiveLabel(node) ->
            node.copy(text = REDACTED_CODE)
        else -> node
    }

    fun isSensitiveLabel(node: RawNode): Boolean {
        val label = ("${node.text} ${node.contentDescription} " +
            "${node.hintText} ${node.viewId} ${node.tooltipText} " +
            node.paneTitle).lowercase()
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
    ): List<RawNode> {
        val eligible = aggregateDescendantLabels(nodes)
            .filter { node ->
                node.isClickable || node.isEditable ||
                    node.isScrollable || node.isCheckable ||
                    node.hasLabel
            }.map { redact(it) }
        // Cap by priority so focused/editable/icon buttons (YouTube
        // Send, comment box) survive on dense screens, then present
        // in reading order with sequential indexes.
        fun priority(node: RawNode): Int = when {
            node.isFocused -> 0
            node.isEditable -> 1
            node.isClickable && node.hasLabel -> 2
            node.isCheckable -> 3
            node.isClickable -> 4
            node.isScrollable -> 5
            else -> 6
        }
        val kept = eligible
            .sortedWith(
                compareBy({ priority(it) }, { it.boundsTop },
                    { it.boundsLeft })
            )
            .take(cap)
            .sortedWith(compareBy({ it.boundsTop }, { it.boundsLeft }))
        // Re-id sequentially and remap parentId to the nearest KEPT
        // ancestor, so sibling/parent relations (comment box +
        // Send icon under one container) survive filtering even
        // when the container itself was decorative and dropped.
        val newIdByOldId = HashMap<Int, Int>()
        kept.forEachIndexed { index, node ->
            if (node.id !in newIdByOldId) {
                newIdByOldId[node.id] = index + 1
            }
        }
        val byOldId = HashMap<Int, RawNode>()
        nodes.forEach { if (it.id !in byOldId) byOldId[it.id] = it }
        fun nearestKeptAncestorId(node: RawNode): Int? {
            var parentId = node.parentId
            var guard = 0
            while (parentId != null && guard++ < 32) {
                newIdByOldId[parentId]?.let { return it }
                parentId = byOldId[parentId]?.parentId
            }
            return null
        }
        return kept.mapIndexed { index, node ->
            node.copy(
                id = index + 1,
                parentId = nearestKeptAncestorId(node)
            )
        }
    }

    /**
     * Aggregates descendant labels onto the nearest clickable
     * ancestor (v1.5.2 YouTube comment hardener). A label already
     * on a clickable node stays there; a label on a non-clickable
     * child (icon ImageView, TextView) is credited to the closest
     * clickable container above it, capped at
     * [MAX_AGGREGATED_LABEL_LENGTH] chars, de-duplicated, reading
     * order. Editable/password descendants never contribute (typed
     * text and secrets must not leak onto a container), and the
     * descendant centre must lie inside the ancestor bounds so
     * stale/cross-window parent ids cannot mislabel a node.
     */
    fun aggregateDescendantLabels(
        nodes: List<RawNode>
    ): List<RawNode> {
        if (nodes.isEmpty()) return nodes
        val byId = HashMap<Int, RawNode>()
        nodes.forEach { if (it.id !in byId) byId[it.id] = it }
        val contributions = HashMap<Int, MutableList<String>>()
        val sources = nodes
            .filter { node ->
                !node.isClickable && !node.isEditable &&
                    !node.isPassword
            }
            .sortedWith(
                compareBy({ it.boundsTop }, { it.boundsLeft })
            )
        for (source in sources) {
            val labels = listOf(
                source.text, source.contentDescription,
                source.tooltipText, source.paneTitle
            ).map { it.trim() }.filter { it.isNotEmpty() }
                .distinctBy { it.lowercase() }
            if (labels.isEmpty()) continue
            var ancestor = source.parentId?.let { byId[it] }
            var guard = 0
            while (ancestor != null && guard++ < 32 &&
                !ancestor.isClickable
            ) {
                ancestor = ancestor.parentId?.let { byId[it] }
            }
            val target = ancestor ?: continue
            val containsCentre =
                target.boundsRight > target.boundsLeft &&
                    target.boundsBottom > target.boundsTop &&
                    source.centerX in
                    target.boundsLeft..target.boundsRight &&
                    source.centerY in
                    target.boundsTop..target.boundsBottom
            if (!containsCentre) continue
            val own = listOf(
                target.text, target.contentDescription,
                target.tooltipText, target.paneTitle,
                target.aggregatedLabel
            ).map { it.trim().lowercase() }
            val bucket = contributions.getOrPut(target.id) {
                mutableListOf()
            }
            for (label in labels) {
                if (label.lowercase() !in own &&
                    bucket.none {
                        it.equals(label, ignoreCase = true)
                    }
                ) {
                    bucket += label
                }
            }
        }
        if (contributions.isEmpty()) return nodes
        return nodes.map { node ->
            val extra = contributions[node.id]
                ?.takeIf { it.isNotEmpty() } ?: return@map node
            val merged = listOf(node.aggregatedLabel)
                .filter { it.isNotBlank() } + extra
            node.copy(
                aggregatedLabel = merged.joinToString(" · ")
                    .take(MAX_AGGREGATED_LABEL_LENGTH).trim()
            )
        }
    }

    /**
     * True when [node] bounds are clipped / partially offscreen
     * (v1.5.2): ACTION_SHOW_ON_SCREEN should run before tapping
     * it. Zero-size bounds are not clipped (nothing to show).
     */
    fun needsShowOnScreen(
        node: RawNode,
        screenWidthPx: Int,
        screenHeightPx: Int
    ): Boolean {
        if (screenWidthPx <= 0 || screenHeightPx <= 0) return false
        if (node.boundsRight <= node.boundsLeft ||
            node.boundsBottom <= node.boundsTop
        ) return false
        return node.boundsLeft < 0 || node.boundsTop < 0 ||
            node.boundsRight > screenWidthPx ||
            node.boundsBottom > screenHeightPx
    }

    /** One element as JSON; state fields always serialized. */
    fun elementJson(node: RawNode) = buildJsonObject {
        put("index", node.id)
        put("id", node.id)
        if (node.text.isNotBlank()) put("text", node.text)
        put("contentDescription", node.contentDescription)
        put("hintText", node.hintText)
        if (node.viewId.isNotBlank()) put("viewId", node.viewId)
        if (node.tooltipText.isNotBlank()) {
            put("tooltipText", node.tooltipText)
        }
        if (node.paneTitle.isNotBlank()) {
            put("paneTitle", node.paneTitle)
        }
        if (node.aggregatedLabel.isNotBlank()) {
            put("aggregatedLabel", node.aggregatedLabel)
        }
        put("className", node.className)
        put("isClickable", node.isClickable)
        put("isEditable", node.isEditable)
        put("isFocused", node.isFocused)
        put("isChecked", node.isChecked?.let { JsonPrimitive(it) }
            ?: JsonPrimitive(null as Boolean?))
        put("isEnabled", node.isEnabled)
        put("stateDescription", node.stateDescription)
        if (node.occludedByKeyboard) {
            put("occludedByKeyboard", true)
        }
        putJsonObject("bounds") {
            put("left", node.boundsLeft)
            put("top", node.boundsTop)
            put("right", node.boundsRight)
            put("bottom", node.boundsBottom)
        }
    }

    /** Compact JSON snapshot attached to tool responses. */
    fun snapshotJson(
        packageName: String,
        nodes: List<RawNode>,
        keyboardOpen: Boolean = false,
        keyboardTopNorm: Int? = null,
        isDismissiblePopup: Boolean = false
    ): String {
        val elements = filterElements(nodes)
        return buildJsonObject {
            put("package", packageName)
            put("keyboardOpen", keyboardOpen)
            keyboardTopNorm?.let { put("keyboardTopNorm", it) }
            if (isDismissiblePopup) put("isDismissiblePopup", true)
            putJsonArray("elements") {
                elements.forEach { add(elementJson(it)) }
            }
        }.toString()
    }

    private fun fields(node: RawNode): List<String> = listOf(
        node.text, node.contentDescription, node.hintText,
        node.viewId, node.tooltipText, node.paneTitle,
        node.aggregatedLabel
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
                    listOf(
                        node.text, node.contentDescription,
                        node.tooltipText, node.aggregatedLabel
                    ).any { it.equals(typed, ignoreCase = true) }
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

/** Scroll amount for the scroll / scroll_and_find tools. */
enum class ScrollAmount { SMALL, MEDIUM, LARGE }

/** Gesture swipe geometry (pure, unit-tested). */
data class SwipePlan(
    val startX: Float, val startY: Float,
    val endX: Float, val endY: Float,
    val durationMs: Long
)

/** Outcome of one reliable scroll attempt. */
data class ScrollOutcome(
    val performed: Boolean,
    val contentChanged: Boolean,
    val method: String,
    /** Scrolls actually executed in a batched scroll (v1.5.2). */
    val scrollsDone: Int = 1,
    /** Batch stopped before `times` (end of page / failure). */
    val stoppedEarly: Boolean = false
)

/**
 * Pure scroll / search / settle decisions (v1.3.2), JVM unit-tested:
 * swipe geometry from real screen size, largest scrollable container,
 * content-change detection, scroll_and_find early-stop, and adaptive
 * screen-settle stabilization.
 */
object ScrollLogic {

    fun parseAmount(value: String?): ScrollAmount =
        when (value?.lowercase()?.trim()) {
            "small" -> ScrollAmount.SMALL
            "large" -> ScrollAmount.LARGE
            else -> ScrollAmount.MEDIUM
        }

    fun parseDirection(value: String?): String =
        when (value?.lowercase()?.trim()) {
            "up", "left", "right" -> value.lowercase().trim()
            else -> "down"
        }

    /**
     * Swipe that reveals more content in [direction]: "down" drags
     * 75% -> 25% vertically (medium), scaled by amount, 350 ms so
     * YouTube/Instagram/Chrome/Settings register it cleanly.
     */
    fun swipePlan(
        direction: String,
        amount: ScrollAmount,
        widthPx: Int,
        heightPx: Int
    ): SwipePlan {
        val fraction = when (amount) {
            ScrollAmount.SMALL -> 0.30f
            ScrollAmount.MEDIUM -> 0.50f
            ScrollAmount.LARGE -> 0.70f
        }
        val cx = widthPx / 2f
        val cy = heightPx / 2f
        val dx = widthPx * fraction / 2f
        val dy = heightPx * fraction / 2f
        return when (parseDirection(direction)) {
            "up" -> SwipePlan(cx, cy - dy, cx, cy + dy, 350L)
            "left" -> SwipePlan(cx + dx, cy, cx - dx, cy, 350L)
            "right" -> SwipePlan(cx - dx, cy, cx + dx, cy, 350L)
            else -> SwipePlan(cx, cy + dy, cx, cy - dy, 350L)
        }
    }

    /** Largest scrollable container by area, or null. */
    fun largestScrollable(nodes: List<RawNode>): RawNode? =
        nodes.filter { it.isScrollable }
            .maxByOrNull {
                (it.boundsRight - it.boundsLeft).toLong() *
                    (it.boundsBottom - it.boundsTop)
            }

    /** Stable content fingerprint of a screen (package + labels). */
    fun contentHash(packageName: String, nodes: List<RawNode>): String {
        val body = ScreenLogic.filterElements(nodes)
            .joinToString("|") {
                "${it.text}#${it.contentDescription}#" +
                    "${it.aggregatedLabel}#${it.tooltipText}#" +
                    "${it.boundsTop}#${it.isChecked}#" +
                    "${it.stateDescription}#${it.isFocused}#" +
                    "${it.isEnabled}"
            }
        return packageName + ":" + body.hashCode().toString(16)
    }

    fun contentChanged(beforeHash: String, afterHash: String): Boolean =
        beforeHash != afterHash

    /**
     * scroll_and_find loop decision: FOUND / SCROLL_AGAIN / STOP_END
     * (content unchanged = end of page) / STOP_MAX.
     */
    fun findStep(
        found: Boolean,
        scrollsDone: Int,
        maxScrolls: Int,
        lastContentChanged: Boolean
    ): String = findStep(
        found, scrollsDone, maxScrolls, lastContentChanged,
        duplicateHash = false
    )

    /**
     * scroll_and_find decision with cycle detection (v1.5.16):
     * [duplicateHash] means the current screen hash was already
     * seen earlier in this search (A -> B -> A loop in a carousel
     * or recycling feed), so scrolling further only revisits
     * screens: STOP_DUPLICATE. The step budget ([maxScrolls],
     * clamped 0..20) and the unchanged-hash end stop still apply.
     */
    fun findStep(
        found: Boolean,
        scrollsDone: Int,
        maxScrolls: Int,
        lastContentChanged: Boolean,
        duplicateHash: Boolean
    ): String = when {
        found -> "FOUND"
        scrollsDone >= maxScrolls.coerceIn(0, 20) -> "STOP_MAX"
        scrollsDone > 0 && duplicateHash -> "STOP_DUPLICATE"
        scrollsDone > 0 && !lastContentChanged -> "STOP_END"
        else -> "SCROLL_AGAIN"
    }

    fun clampMaxScrolls(value: String?): Int =
        (value?.toIntOrNull() ?: 6).coerceIn(0, 20)

    fun boolArg(value: String?, default: Boolean = false): Boolean =
        when (value?.lowercase()?.trim()) {
            "true", "1", "yes" -> true
            "false", "0", "no" -> false
            else -> default
        }

    // ---- Batched scroll (v1.5.2 `times` param) ------------------

    /** Hard cap for one batched scroll call. */
    const val MAX_SCROLL_TIMES = 30

    /** Parses the scroll `times` arg ("3", "3.0") into 1..30. */
    fun clampScrollTimes(value: String?): Int =
        ((value?.trim()?.toIntOrNull()
            ?: value?.trim()?.toDoubleOrNull()?.toInt()) ?: 1)
            .coerceIn(1, MAX_SCROLL_TIMES)

    fun clampScrollTimes(value: Int?): Int =
        (value ?: 1).coerceIn(1, MAX_SCROLL_TIMES)

    /**
     * Batched-scroll loop decision after [scrollsDone] scrolls:
     * CONTINUE / STOP_DONE (requested times reached) / STOP_END
     * (content hash unchanged = end of page, stuck guard) /
     * STOP_FAILED (a scroll could not be performed).
     */
    fun scrollBatchStep(
        scrollsDone: Int,
        times: Int,
        lastContentChanged: Boolean,
        lastPerformed: Boolean = true
    ): String = when {
        scrollsDone >= clampScrollTimes(times) -> "STOP_DONE"
        scrollsDone > 0 && !lastPerformed -> "STOP_FAILED"
        scrollsDone > 0 && !lastContentChanged -> "STOP_END"
        else -> "CONTINUE"
    }
}

/**
 * Adaptive screen-settle tracker: settled when the same
 * package+hash is seen in 2 consecutive checks; timed out at cap.
 */
class SettleTracker(
    private val maxWaitMs: Long = 2_800L,
    private val requiredStableChecks: Int = 2
) {
    private var lastKey: String? = null
    private var stableChecks = 0
    private var startedAtMs: Long? = null

    /** Returns SETTLED / WAITING / TIMEOUT for this poll. */
    fun poll(key: String, nowMs: Long): String {
        val start = startedAtMs ?: nowMs.also { startedAtMs = it }
        if (key == lastKey) stableChecks++ else {
            lastKey = key
            stableChecks = 1
        }
        return when {
            stableChecks >= requiredStableChecks -> "SETTLED"
            nowMs - start >= maxWaitMs -> "TIMEOUT"
            else -> "WAITING"
        }
    }
}
