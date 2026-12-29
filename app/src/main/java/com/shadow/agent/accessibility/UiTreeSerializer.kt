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
    val aggregatedLabel: String = "",
    /** Long-pressable even when unlabelled (kept by the pruner). */
    val isLongClickable: Boolean = false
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
 * Speed payload for the model (RAM-only, pure/JVM-tested):
 * prunes invisible/decorative/empty wrappers, keeps only
 * actionable or informative nodes, renders one compact line
 * per element — `[n] role "label" flags @l,t-r,b` — under a
 * node/char cap, and renders index-stable deltas (only
 * added/changed/removed) for repeat snapshots of the same
 * foreground package, with full-snapshot fallback (null)
 * whenever a delta would be unsafe or not smaller.
 */
object UiSnapshotText {

    const val MAX_NODES = 60
    const val MAX_PAYLOAD_CHARS = 4_800
    const val MAX_LABEL_CHARS = 60

    fun isActionable(node: RawNode): Boolean =
        node.isClickable || node.isEditable ||
            node.isScrollable || node.isCheckable

    /** Human label fields only (viewId alone is not informative). */
    fun labelOf(node: RawNode): String = listOf(
        node.text, node.contentDescription, node.aggregatedLabel,
        node.hintText, node.tooltipText, node.paneTitle
    ).firstOrNull { it.isNotBlank() }?.trim().orEmpty()

    fun isInformative(node: RawNode): Boolean =
        labelOf(node).isNotBlank()

    private fun priority(node: RawNode): Int = when {
        node.isFocused -> 0
        node.isEditable -> 1
        node.isClickable && isInformative(node) -> 2
        node.isCheckable -> 3
        node.isClickable -> 4
        node.isScrollable && isInformative(node) -> 5
        isInformative(node) -> 6
        else -> 7
    }

    /**
     * Drops zero-area, empty/decorative and viewId-only
     * non-actionable wrappers, exact duplicates, and
     * non-actionable children whose label already rides on a
     * clickable ancestor's aggregated label. Caps at [maxNodes]
     * by priority, presents reading order, re-indexes 1..n and
     * remaps parentId to the nearest kept ancestor. [keepIds]
     * (pre-prune ids, e.g. unlabelled long-press targets)
     * survive even when neither actionable nor informative.
     * Idempotent under ScreenLogic.filterElements.
     */
    fun prune(
        nodes: List<RawNode>,
        maxNodes: Int = MAX_NODES,
        keepIds: Set<Int> = emptySet()
    ): List<RawNode> {
        val redacted = nodes.map { ScreenLogic.redact(it) }
        val byId = HashMap<Int, RawNode>()
        redacted.forEach { if (it.id !in byId) byId[it.id] = it }
        fun hasClickableAncestorWithLabel(node: RawNode): Boolean {
            val label = labelOf(node).lowercase()
            if (label.isBlank()) return false
            var parent = node.parentId?.let { byId[it] }
            var guard = 0
            while (parent != null && guard++ < 32) {
                if (parent.isClickable) {
                    val parentLabels = listOf(
                        parent.text, parent.contentDescription,
                        parent.aggregatedLabel
                    ).joinToString(" ").lowercase()
                    val containsCentre =
                        node.centerX in
                            parent.boundsLeft..parent.boundsRight &&
                            node.centerY in
                            parent.boundsTop..parent.boundsBottom
                    if (containsCentre &&
                        parentLabels.contains(label)
                    ) return true
                }
                parent = parent.parentId?.let { byId[it] }
            }
            return false
        }
        val seen = HashSet<String>()
        val eligible = redacted.filter { node ->
            val validBounds = node.boundsRight > node.boundsLeft &&
                node.boundsBottom > node.boundsTop
            if (!validBounds) return@filter false
            if (node.id !in keepIds &&
                !isActionable(node) && !isInformative(node)
            ) return@filter false
            if (!isActionable(node) &&
                hasClickableAncestorWithLabel(node)
            ) return@filter false
            val dupKey = listOf(
                node.className, labelOf(node).lowercase(),
                node.boundsLeft, node.boundsTop,
                node.boundsRight, node.boundsBottom,
                node.isClickable, node.isEditable
            ).joinToString("|")
            seen.add(dupKey)
        }
        val kept = eligible
            .sortedWith(
                compareBy(
                    { priority(it) }, { it.boundsTop },
                    { it.boundsLeft }
                )
            )
            .take(maxNodes.coerceAtLeast(0))
            .sortedWith(
                compareBy({ it.boundsTop }, { it.boundsLeft })
            )
        val newIdByOldId = HashMap<Int, Int>()
        kept.forEachIndexed { index, node ->
            if (node.id !in newIdByOldId) {
                newIdByOldId[node.id] = index + 1
            }
        }
        fun nearestKeptAncestorId(node: RawNode): Int? {
            var parentId = node.parentId
            var guard = 0
            while (parentId != null && guard++ < 32) {
                newIdByOldId[parentId]?.let { return it }
                parentId = byId[parentId]?.parentId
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

    private fun roleOf(node: RawNode): String = when {
        node.isEditable -> "input"
        node.isCheckable -> "check"
        node.className.contains("Button") -> "button"
        node.isClickable -> "tap"
        node.isScrollable -> "scroll"
        node.className.contains("EditText") -> "input"
        node.className.contains("Image") -> "image"
        node.className.contains("Text") -> "text"
        else -> node.className.substringAfterLast('.')
            .lowercase().ifBlank { "view" }
    }

    private fun shortLabel(
        node: RawNode,
        maxChars: Int = MAX_LABEL_CHARS
    ): String {
        var label = labelOf(node)
        if (label.isBlank() && node.viewId.isNotBlank()) {
            label = node.viewId.substringAfterLast('/')
                .replace('_', ' ').replace('-', ' ').trim()
        }
        label = label.replace(Regex("\\s+"), " ")
            .replace("\"", "'")
        return if (label.length > maxChars) {
            label.take(maxChars - 1).trimEnd() + "…"
        } else {
            label
        }
    }

    /** One compact model line; [id] is the tap/type index. */
    fun line(
        node: RawNode,
        maxLabelChars: Int = MAX_LABEL_CHARS
    ): String = buildString {
        append("[${node.id}] ${roleOf(node)}")
        val label = shortLabel(node, maxLabelChars)
        if (label.isNotBlank()) append(" \"$label\"")
        if (node.isFocused) append(" focused")
        if (!node.isEnabled) append(" disabled")
        if (node.isCheckable) append(" checked=${node.isChecked}")
        if (node.isPassword) append(" password")
        if (node.occludedByKeyboard) append(" occludedByKeyboard")
        val state = node.stateDescription.trim()
        if (state.isNotBlank() &&
            !label.contains(state, ignoreCase = true)
        ) {
            append(" state=\"" +
                state.take(32).replace("\"", "'") + "\"")
        }
        append(
            " @${node.boundsLeft},${node.boundsTop}" +
                "-${node.boundsRight},${node.boundsBottom}"
        )
    }

    private fun header(
        packageName: String,
        keyboardOpen: Boolean,
        keyboardTopNorm: Int?,
        isDismissiblePopup: Boolean,
        delta: Boolean,
        unchanged: Int = 0
    ): String = buildString {
        if (delta) append("delta=true ")
        append("pkg=$packageName")
        append(" keyboardOpen=$keyboardOpen")
        keyboardTopNorm?.let { append(" keyboardTopNorm=$it") }
        if (isDismissiblePopup) append(" isDismissiblePopup=true")
        if (delta) {
            append(" unchanged=$unchanged")
            append(" (unchanged indexes still valid)")
        }
    }

    /**
     * Full compact snapshot. [nodes] must already be pruned/
     * indexed (ids are preserved verbatim so they match the
     * indexed cache); only lowest-priority lines are omitted
     * to honour [maxChars], with the omission stated.
     */
    fun renderFull(
        packageName: String,
        nodes: List<RawNode>,
        keyboardOpen: Boolean = false,
        keyboardTopNorm: Int? = null,
        isDismissiblePopup: Boolean = false,
        maxChars: Int = MAX_PAYLOAD_CHARS
    ): String {
        val head = header(
            packageName, keyboardOpen, keyboardTopNorm,
            isDismissiblePopup, delta = false
        )
        val lines = nodes.map { it to line(it) }
        var used = head.length
        val kept = ArrayList<String>()
        // Keep by priority under the cap, present reading order.
        val byPriority = lines.sortedWith(
            compareBy({ priority(it.first) }, { it.first.id })
        )
        val keptIds = HashSet<Int>()
        for ((node, text) in byPriority) {
            if (used + text.length + 1 > maxChars &&
                keptIds.isNotEmpty()
            ) continue
            keptIds += node.id
            used += text.length + 1
        }
        lines.filter { it.first.id in keptIds }
            .forEach { kept += it.second }
        val omitted = nodes.size - kept.size
        return buildString {
            append(head)
            kept.forEach { append("\n").append(it) }
            if (omitted > 0) {
                append("\n+$omitted more omitted (payload cap)")
            }
        }
    }

    private fun identityKey(node: RawNode): String = listOf(
        node.className, node.text, node.contentDescription,
        node.hintText, node.viewId, node.tooltipText,
        node.paneTitle, node.aggregatedLabel
    ).joinToString("|").lowercase()

    private fun signature(node: RawNode): String = listOf(
        identityKey(node), node.boundsLeft, node.boundsTop,
        node.boundsRight, node.boundsBottom, node.isChecked,
        node.isEnabled, node.isFocused, node.stateDescription,
        node.occludedByKeyboard, node.isClickable,
        node.isEditable, node.isScrollable, node.isCheckable
    ).joinToString("|")

    /**
     * Delta vs [previous] for the same foreground package:
     * only added/changed (+) and removed (-) lines. Returns
     * null (caller sends full) when the package changed, an
     * unchanged element's index shifted (stale-index risk),
     * too much changed, or the delta is not smaller.
     */
    fun renderDelta(
        previousPackage: String,
        previous: List<RawNode>,
        packageName: String,
        current: List<RawNode>,
        keyboardOpen: Boolean = false,
        keyboardTopNorm: Int? = null,
        maxChars: Int = MAX_PAYLOAD_CHARS
    ): String? {
        if (packageName.isBlank() ||
            packageName != previousPackage ||
            previous.isEmpty()
        ) return null
        val unmatchedPrev = previous.toMutableList()
        val addedOrChanged = ArrayList<RawNode>()
        var unchanged = 0
        for (node in current) {
            val same = unmatchedPrev.firstOrNull {
                signature(it) == signature(node)
            }
            if (same != null) {
                if (same.id != node.id) return null
                unmatchedPrev.remove(same)
                unchanged++
                continue
            }
            val changed = unmatchedPrev.firstOrNull {
                identityKey(it) == identityKey(node)
            }
            if (changed != null) unmatchedPrev.remove(changed)
            addedOrChanged += node
        }
        val removed = unmatchedPrev
        val churn = addedOrChanged.size + removed.size
        if (churn > maxOf(12, current.size * 2 / 3)) return null
        val head = header(
            packageName, keyboardOpen, keyboardTopNorm,
            isDismissiblePopup = false, delta = true,
            unchanged = unchanged
        )
        val body = buildString {
            append(head)
            removed.forEach { node ->
                append("\n- [${node.id}]")
                val label = shortLabel(node)
                if (label.isNotBlank()) append(" \"$label\"")
            }
            addedOrChanged.forEach { node ->
                append("\n+ ").append(line(node))
            }
            if (churn == 0) append("\nno changes")
        }
        if (body.length > maxChars) return null
        val full = renderFull(
            packageName, current, keyboardOpen, keyboardTopNorm,
            maxChars = maxChars
        )
        return if (body.length < full.length) body else null
    }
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
        // Speed prune: decorative/empty/viewId-only wrappers and
        // duplicate child labels go; only actionable/informative
        // elements keep an index (unlabelled long-press targets
        // survive via keepIds). Re-indexed here so snapshot
        // elements, the indexed cache and the model payload all
        // agree on [n].
        val prunedRaw = UiSnapshotText.prune(
            deduplicated.map { it.toRawNode() },
            keepIds = deduplicated
                .filter { it.isLongClickable }
                .map { it.id }.toSet()
        )
        val elementQueues = HashMap<String, ArrayDeque<UiElement>>()
        deduplicated.forEach { element ->
            elementQueues.getOrPut(elementKey(element)) {
                ArrayDeque()
            }.addLast(element)
        }
        val pruned = prunedRaw.mapNotNull { raw ->
            elementQueues[keyOf(raw)]
                ?.takeIf { it.isNotEmpty() }?.removeFirst()?.copy(
                id = raw.id,
                parentId = raw.parentId,
                aggregatedLabel = raw.aggregatedLabel
            )
        }
        // SafetyGate screen text: same compact lines, uncapped
        // so blocked-phrase detection never loses a label to
        // the model payload cap.
        val compactText = UiSnapshotText.renderFull(
            packageName, prunedRaw,
            keyboardOpen = keyboardTopPx != null,
            keyboardTopNorm = keyboardTopNorm(
                keyboardTopPx, screenHeight
            ),
            maxChars = Int.MAX_VALUE
        )
        val rawNodes = pruned.map { it.toRawNode() }
        return ScreenSnapshot(
            packageName = packageName,
            elements = pruned,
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
            paneTitle = paneTitle,
            isLongClickable = node.isLongClickable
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
