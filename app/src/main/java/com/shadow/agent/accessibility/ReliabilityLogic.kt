package com.shadow.agent.accessibility

import java.net.URLEncoder
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Pure v1.5.1 reliability logic (no Android APIs, JVM unit-tested):
 * multi-window merge + keyboard occlusion, tap verification
 * (zero-guessing), delta snapshots, dismissible-popup / ad-jump
 * detection, Quick Settings tile parsing, native intent fast-path
 * builders, and gesture serialization.
 */

/** One window's worth of raw nodes fed into the merge. */
data class WindowNodes(
    /** APPLICATION / SYSTEM / INPUT_METHOD / OTHER. */
    val windowType: String,
    val packageName: String,
    val nodes: List<RawNode>,
    val boundsTop: Int = 0,
    val boundsBottom: Int = 0
)

/** Merged multi-window screen view for the model. */
data class MergedScreen(
    val packageName: String,
    val elements: List<RawNode>,
    val keyboardOpen: Boolean,
    val keyboardTopNorm: Int?
)

/**
 * Submit-action risk tier (v1.5.2, pure): Tier 1 = search (safe,
 * reversible), Tier 2 = public send/post/comment/reply (visible
 * to others; gate/confirm per caller policy), NONE = not a
 * submit control.
 */
enum class SubmitTier { TIER1_SEARCH, TIER2_PUBLIC_SEND, NONE }

/** Resolved submit control for the active input. */
data class SubmitTarget(
    val node: RawNode,
    val tier: SubmitTier,
    /** Label field value that matched, e.g. "Send"/send_button. */
    val matchedLabel: String,
    /** Right-adjacent to the input on the same row. */
    val rightAdjacent: Boolean,
    /** Shares the input's parent container. */
    val sibling: Boolean
)

object ReliabilityLogic {

    const val NO_EFFECT = "NO_EFFECT_SCREEN_UNCHANGED"
    const val NO_EFFECT_GUIDANCE =
        "status=$NO_EFFECT: the tap produced no visible screen " +
            "change, so it may NOT have worked. Do NOT claim " +
            "success. Call see_screen() to look visually, or " +
            "scroll_and_find() / get_screen_elements() for a fresh " +
            "index, then try tap_coordinates on the exact spot."

    // ---- Multi-window merge + keyboard occlusion --------------------

    /**
     * Merges application/system windows (popup comment dialogs sit
     * in their own window above the keyboard), detects the IME
     * window, and flags nodes occluded behind the keyboard so Nova
     * never taps through Gboard. IME nodes themselves are not
     * listed as tap targets.
     */
    fun mergeWindows(
        windows: List<WindowNodes>,
        screenHeightPx: Int,
        cap: Int = ScreenLogic.MAX_ELEMENTS
    ): MergedScreen {
        val ime = windows.firstOrNull {
            it.windowType == "INPUT_METHOD" &&
                it.boundsBottom > it.boundsTop &&
                it.boundsTop < screenHeightPx
        }
        val keyboardTop = ime?.boundsTop
        val keyboardTopNorm = if (ime != null && screenHeightPx > 0) {
            (ime.boundsTop * 1000 / screenHeightPx).coerceIn(0, 1000)
        } else {
            null
        }
        val merged = windows
            .filter { it.windowType != "INPUT_METHOD" }
            .flatMap { window ->
                window.nodes.map { node ->
                    node.copy(
                        windowType = window.windowType,
                        occludedByKeyboard = keyboardTop != null &&
                            node.centerY >= keyboardTop
                    )
                }
            }
        val deduped = dedupeNodes(merged)
        val elements = ScreenLogic.filterElements(deduped, cap)
        val packageName = windows
            .firstOrNull { it.windowType == "APPLICATION" }
            ?.packageName
            ?: windows.firstOrNull { it.packageName.isNotBlank() }
                ?.packageName.orEmpty()
        return MergedScreen(
            packageName = packageName,
            elements = elements,
            keyboardOpen = ime != null,
            keyboardTopNorm = keyboardTopNorm
        )
    }

    /** Same element seen via active window + windows list = one. */
    fun dedupeNodes(nodes: List<RawNode>): List<RawNode> {
        val seen = LinkedHashMap<String, RawNode>()
        for (node in nodes) {
            val key = listOf(
                node.className, node.text, node.contentDescription,
                node.hintText, node.viewId, node.tooltipText,
                node.paneTitle,
                node.boundsLeft.toString(), node.boundsTop.toString(),
                node.boundsRight.toString(), node.boundsBottom.toString()
            ).joinToString("|")
            val existing = seen[key]
            if (existing == null ||
                (node.isClickable && !existing.isClickable) ||
                (node.isFocused && !existing.isFocused)
            ) {
                seen[key] = node
            }
        }
        return seen.values.toList()
    }

    fun isOccluded(centerY: Int, keyboardTopPx: Int?): Boolean =
        keyboardTopPx != null && centerY >= keyboardTopPx

    // ---- Dismissible popup / ad-jump --------------------------------

    private val DISMISS_LABELS = listOf(
        "close", "dismiss", "skip", "skip ad", "not now",
        "no thanks", "maybe later", "got it", "cancel"
    )
    private val PERMISSION_PACKAGES = listOf(
        "permissioncontroller", "packageinstaller"
    )

    fun isPermissionOrPaymentScreen(
        packageName: String,
        nodes: List<RawNode>
    ): Boolean {
        val pkg = packageName.lowercase()
        if (PERMISSION_PACKAGES.any { pkg.contains(it) }) return true
        if (AgentLogic.isPaymentPackage(packageName)) return true
        val labels = nodes.flatMap {
            listOf(
                it.text, it.contentDescription, it.tooltipText,
                it.aggregatedLabel
            )
        }.map { it.lowercase().trim() }
        val permissionDialog = labels.any {
            it == "allow" || it == "don't allow" ||
                it == "while using the app" ||
                it == "only this time"
        }
        val paymentDialog = labels.any {
            it.contains("upi pin") || it.contains("pay now") ||
                it.contains("enter pin")
        }
        return permissionDialog || paymentDialog
    }

    /**
     * A popup Nova may dismiss itself (ad close, promo sheet).
     * OS permission and payment dialogs are NEVER dismissible.
     */
    fun isDismissiblePopup(
        packageName: String,
        nodes: List<RawNode>
    ): Boolean {
        if (isPermissionOrPaymentScreen(packageName, nodes)) {
            return false
        }
        return nodes.any { node ->
            node.isClickable && listOf(
                node.text, node.contentDescription,
                node.tooltipText, node.aggregatedLabel
            ).any { label ->
                label.lowercase().trim() in DISMISS_LABELS
            }
        }
    }

    private val AD_PACKAGE_MARKERS = listOf(
        "admob", "doubleclick", "adsense", "applovin",
        "unityads", "ironsource", "vungle", "chartboost"
    )

    /**
     * Unexpected jump away from the expected app into an ad.
     * System UI / settings / permission screens are not ad jumps.
     */
    fun isAdJump(
        expectedPackage: String?,
        actualPackage: String,
        nodes: List<RawNode>
    ): Boolean {
        if (expectedPackage.isNullOrBlank()) return false
        if (actualPackage.isBlank() ||
            actualPackage == expectedPackage
        ) return false
        val actual = actualPackage.lowercase()
        if (actual.contains("systemui") ||
            actual.contains("settings") ||
            PERMISSION_PACKAGES.any { actual.contains(it) } ||
            actual == "com.shadow.agent"
        ) return false
        if (AD_PACKAGE_MARKERS.any { actual.contains(it) }) {
            return true
        }
        val labels = nodes.flatMap {
            listOf(
                it.text, it.contentDescription, it.tooltipText,
                it.aggregatedLabel
            )
        }.map { it.lowercase().trim() }
        return labels.any {
            it == "ad" || it == "advertisement" ||
                it.startsWith("skip ad") ||
                it.contains("ad ends in") ||
                it.contains("reward in")
        }
    }

    // ---- Tap freshness + zero-guessing verification -----------------

    /**
     * Pre-tap freshness: the cached indexed element must still
     * exist on the fresh screen (same label near same bounds).
     * Returns the fresh node to tap, or null if the screen mutated.
     */
    fun freshMatch(
        cached: IndexedElement,
        freshNodes: List<RawNode>
    ): RawNode? {
        val filtered = ScreenLogic.filterElements(freshNodes)
        // Same index, same label: fresh.
        filtered.firstOrNull { it.id == cached.index }?.let { node ->
            val labelOk = if (cached.label.isBlank()) {
                // Icon-only: bounds must still be where they were.
                kotlin.math.abs(node.centerX - cached.centerX) <= 48 &&
                    kotlin.math.abs(node.centerY - cached.centerY) <= 48
            } else {
                labelOf(node).equals(cached.label, ignoreCase = true)
            }
            if (labelOk) return node
        }
        // Label moved slightly (layout shift): accept near match.
        return filtered.firstOrNull { node ->
            cached.label.isNotBlank() &&
                labelOf(node).equals(cached.label, ignoreCase = true) &&
                kotlin.math.abs(node.centerX - cached.centerX) <= 96 &&
                kotlin.math.abs(node.centerY - cached.centerY) <= 96
        }
    }

    fun labelOf(node: RawNode): String = listOf(
        node.text, node.contentDescription, node.aggregatedLabel,
        node.tooltipText, node.hintText, node.paneTitle, node.viewId
    ).firstOrNull { it.isNotBlank() }.orEmpty()

    /**
     * Tap verification decision (zero-guessing):
     * CLICK_OK_CHANGED / RETRY_GESTURE / NO_EFFECT.
     */
    fun tapVerifyStep(
        clickReturnedTrue: Boolean,
        hashChangedAfterClick: Boolean,
        gestureRetried: Boolean,
        hashChangedAfterGesture: Boolean
    ): String = when {
        hashChangedAfterClick -> "CLICK_OK_CHANGED"
        !gestureRetried -> "RETRY_GESTURE"
        hashChangedAfterGesture -> "GESTURE_OK_CHANGED"
        else -> NO_EFFECT
    }

    fun isChromeOrWebView(
        packageName: String,
        nodes: List<RawNode>
    ): Boolean = packageName == "com.android.chrome" ||
        nodes.any { it.className.contains("WebView") }

    /**
     * Send/Post/Comment button for comment boxes (icon-only too).
     * The right-adjacent icon next to the focused input wins
     * first ([resolveSubmitActiveInput], Tier 2 only); then a
     * global exact-label match across text/contentDescription/
     * tooltip/aggregatedLabel, then a word match (viewId tails
     * like `send_button` included). Disabled buttons (empty
     * comment box) never match.
     */
    fun matchSendTarget(nodes: List<RawNode>): RawNode? {
        resolveSubmitActiveInput(
            nodes, preferredTier = SubmitTier.TIER2_PUBLIC_SEND
        )?.takeIf {
            it.tier == SubmitTier.TIER2_PUBLIC_SEND
        }?.let { return it.node }
        val labels = listOf(
            "send", "post", "comment", "post comment",
            "send comment", "reply"
        )
        val candidates = nodes.filter {
            it.isClickable && it.isEnabled &&
                !it.occludedByKeyboard && !it.isEditable
        }
        return labels.firstNotNullOfOrNull { label ->
            candidates.firstOrNull { node ->
                submitLabelFields(node).any {
                    it.trim().equals(label, ignoreCase = true)
                }
            }
        } ?: candidates.firstOrNull { node ->
            // Explicit public-send word only: a bare generic
            // "Submit" elsewhere is not a send button.
            isPublicSendControl(node)
        }
    }

    // ---- submit_active_input resolver + tiers (v1.5.2) ----------

    /** All label fields a submit icon may hide its name in. */
    fun submitLabelFields(node: RawNode): List<String> = listOf(
        node.contentDescription, node.text, node.tooltipText,
        node.aggregatedLabel, node.paneTitle, node.viewId
    ).filter { it.isNotBlank() }

    /** Normalized label words: viewId tail, `_`/`-` split. */
    fun submitLabelWords(label: String): List<String> =
        label.lowercase().substringAfterLast('/')
            .split(Regex("[^a-z0-9]+"))
            .filter { it.isNotEmpty() }

    private val PUBLIC_SEND_WORDS = setOf(
        "send", "post", "comment", "reply"
    )

    /**
     * Tier classification (pure): send/post/comment/reply (and a
     * bare generic "submit", which posts a form) is
     * [SubmitTier.TIER2_PUBLIC_SEND] — a public/consequential
     * action. An explicit "search" with no public-send word is
     * [SubmitTier.TIER1_SEARCH]. Anything else is
     * [SubmitTier.NONE]. Word-boundary matching only: "sender"
     * and "commentary" do not classify.
     */
    fun classifySubmitLabel(label: String): SubmitTier {
        val words = submitLabelWords(label).toSet()
        return when {
            words.any { it in PUBLIC_SEND_WORDS } ->
                SubmitTier.TIER2_PUBLIC_SEND
            "search" in words -> SubmitTier.TIER1_SEARCH
            "submit" in words -> SubmitTier.TIER2_PUBLIC_SEND
            else -> SubmitTier.NONE
        }
    }

    /**
     * True only for an explicit public send/post/comment/reply
     * control. A bare generic "submit" classifies Tier 2 for
     * gating, but is not a public-send control: plain submit may
     * tap it, send intent may not rely on it alone.
     */
    fun isPublicSendControl(node: RawNode): Boolean =
        submitLabelFields(node).any { field ->
            submitLabelWords(field).any { it in PUBLIC_SEND_WORDS }
        }

    /** Tier of a node from any of its label fields. */
    fun classifySubmitTier(node: RawNode): SubmitTier {
        val tiers = submitLabelFields(node)
            .map { classifySubmitLabel(it) }
        return when {
            SubmitTier.TIER2_PUBLIC_SEND in tiers ->
                SubmitTier.TIER2_PUBLIC_SEND
            SubmitTier.TIER1_SEARCH in tiers ->
                SubmitTier.TIER1_SEARCH
            else -> SubmitTier.NONE
        }
    }

    /**
     * Resolves the submit control for the ACTIVE input
     * (submit_active_input): the focused EditText (or
     * [focusedEditable] / the sole editable), then a clickable,
     * enabled, non-occluded icon whose text/contentDescription/
     * tooltip/aggregatedLabel/viewId names send/post/comment/
     * reply/submit/search, preferring (1) right-adjacent on the
     * same row as the input — the YouTube comment paper-plane —
     * then (2) a sibling/cousin under the input's parent
     * container (expanded comment box: Comment button below).
     * Unrelated labelled buttons elsewhere on screen are NOT
     * returned; callers fall back to [matchSendTarget] / IME.
     * [preferredTier] breaks ties when both a search and a send
     * icon qualify. Pure, JVM unit-tested.
     */
    fun resolveSubmitActiveInput(
        nodes: List<RawNode>,
        focusedEditable: RawNode? = null,
        preferredTier: SubmitTier? = null
    ): SubmitTarget? {
        val anchor = focusedEditable
            ?: nodes.firstOrNull { it.isEditable && it.isFocused }
            ?: nodes.filter { it.isEditable }
                .singleOrNull()
            ?: return null
        val byId = HashMap<Int, RawNode>()
        nodes.forEach { if (it.id !in byId) byId[it.id] = it }
        fun ancestorIds(node: RawNode): Set<Int> {
            val ids = LinkedHashSet<Int>()
            var parentId = node.parentId
            var guard = 0
            while (parentId != null && guard++ < 32) {
                if (!ids.add(parentId)) break
                parentId = byId[parentId]?.parentId
            }
            return ids
        }
        val anchorAncestors = ancestorIds(anchor)
        val anchorHeight =
            (anchor.boundsBottom - anchor.boundsTop)
                .coerceAtLeast(1)
        data class Scored(
            val target: SubmitTarget,
            val rank: Int,
            val distance: Int
        )
        val scored = nodes.mapNotNull { node ->
            if (node.id == anchor.id || !node.isClickable ||
                !node.isEnabled || node.isEditable ||
                node.occludedByKeyboard
            ) return@mapNotNull null
            val tier = classifySubmitTier(node)
            if (tier == SubmitTier.NONE) return@mapNotNull null
            val matched = submitLabelFields(node).firstOrNull {
                classifySubmitLabel(it) == tier
            }.orEmpty()
            // Same row: vertical overlap at least half the
            // shorter height, or centre inside the input's row.
            val overlap = minOf(
                anchor.boundsBottom, node.boundsBottom
            ) - maxOf(anchor.boundsTop, node.boundsTop)
            val shorter = minOf(
                anchorHeight,
                (node.boundsBottom - node.boundsTop)
                    .coerceAtLeast(1)
            )
            val sameRow = overlap * 2 >= shorter ||
                node.centerY in
                anchor.boundsTop..anchor.boundsBottom
            val gap = node.boundsLeft - anchor.boundsRight
            val rightAdjacent = sameRow &&
                node.centerX > anchor.centerX &&
                gap >= -RIGHT_ADJACENT_OVERLAP_PX &&
                gap <= MAX_RIGHT_ADJACENT_GAP_PX
            // Sibling/cousin: shares the input's parent
            // container. The container itself (an ancestor of
            // the input) never qualifies: tapping it would
            // only refocus the input.
            val sibling = anchor.parentId != null &&
                node.id !in anchorAncestors &&
                (node.parentId == anchor.parentId ||
                    anchor.parentId in ancestorIds(node))
            if (!rightAdjacent && !sibling) return@mapNotNull null
            val tierPenalty = if (preferredTier == null ||
                tier == preferredTier
            ) 0 else 1
            // Lower rank wins: adjacent+sibling, adjacent,
            // sibling; preferred tier first inside each rank.
            val rank = when {
                rightAdjacent && sibling -> 0
                rightAdjacent -> 1
                else -> 2
            } * 2 + tierPenalty
            val distance = if (rightAdjacent) {
                gap.coerceAtLeast(0)
            } else {
                kotlin.math.abs(node.centerX - anchor.centerX) +
                    kotlin.math.abs(node.centerY - anchor.centerY)
            }
            Scored(
                SubmitTarget(
                    node = node, tier = tier,
                    matchedLabel = matched,
                    rightAdjacent = rightAdjacent,
                    sibling = sibling
                ),
                rank, distance
            )
        }
        return scored.minWithOrNull(
            compareBy({ it.rank }, { it.distance })
        )?.target
    }

    /** Icon may overlap the input container edge by this much. */
    private const val RIGHT_ADJACENT_OVERLAP_PX = 32

    /** Max horizontal gap input -> submit icon, px. */
    private const val MAX_RIGHT_ADJACENT_GAP_PX = 360

    // ---- Delta snapshots (token saving) -----------------------------

    private fun identityKey(node: RawNode): String = listOf(
        node.className, node.text, node.contentDescription,
        node.hintText, node.viewId, node.tooltipText,
        node.paneTitle, node.aggregatedLabel
    ).joinToString("|").lowercase()

    private fun signature(node: RawNode): String = listOf(
        identityKey(node),
        node.boundsLeft.toString(), node.boundsTop.toString(),
        node.boundsRight.toString(), node.boundsBottom.toString(),
        node.isChecked.toString(), node.isEnabled.toString(),
        node.isFocused.toString(), node.stateDescription,
        node.occludedByKeyboard.toString()
    ).joinToString("|")

    data class Delta(
        val addedOrChanged: List<RawNode>,
        val removedLabels: List<String>,
        val unchangedCount: Int
    )

    /**
     * Diff-only snapshot when the foreground package is unchanged:
     * full detail only for added/changed elements, removed labels,
     * and a compact index->label map so indexes stay usable.
     */
    fun delta(
        previous: List<RawNode>,
        current: List<RawNode>
    ): Delta {
        val prevByIdentity = previous.groupBy { identityKey(it) }
        val currByIdentity = current.groupBy { identityKey(it) }
        val addedOrChanged = mutableListOf<RawNode>()
        var unchanged = 0
        for (node in current) {
            val prevSigs = prevByIdentity[identityKey(node)]
                ?.map { signature(it) }.orEmpty()
            if (signature(node) in prevSigs) {
                unchanged++
            } else {
                addedOrChanged += node
            }
        }
        val removed = previous
            .filter { identityKey(it) !in currByIdentity }
            .map { labelOf(it) }
            .filter { it.isNotBlank() }
            .distinct()
            .take(12)
        return Delta(addedOrChanged, removed, unchanged)
    }

    fun deltaJson(
        packageName: String,
        previous: List<RawNode>,
        current: List<RawNode>,
        keyboardOpen: Boolean,
        keyboardTopNorm: Int?
    ): String {
        val d = delta(previous, current)
        return buildJsonObject {
            put("package", packageName)
            put("delta", true)
            put("keyboardOpen", keyboardOpen)
            keyboardTopNorm?.let { put("keyboardTopNorm", it) }
            put("unchangedCount", d.unchangedCount)
            putJsonArray("addedOrChanged") {
                d.addedOrChanged.forEach {
                    add(ScreenLogic.elementJson(it))
                }
            }
            if (d.removedLabels.isNotEmpty()) {
                putJsonArray("removed") {
                    d.removedLabels.forEach { add(JsonPrimitive(it)) }
                }
            }
            // Compact index map: indexes from THIS snapshot.
            putJsonObject("indexLabels") {
                current.forEach { node ->
                    val label = labelOf(node).take(40)
                    if (label.isNotBlank()) {
                        put(node.id.toString(), label)
                    }
                }
            }
        }.toString()
    }

    // ---- Quick Settings tiles (mobile data / hotspot) ---------------

    /** Tile state from isChecked / stateDescription / label text. */
    fun tileState(node: RawNode): Boolean? {
        node.isChecked?.let { if (node.isCheckable) return it }
        val haystack = listOf(
            node.stateDescription, node.contentDescription, node.text
        ).joinToString(" ").lowercase()
        return when {
            Regex("\\b(on|enabled|connected)\\b")
                .containsMatchIn(haystack) &&
                !haystack.contains("off") -> true
            Regex("\\b(off|disabled|disconnected)\\b")
                .containsMatchIn(haystack) -> false
            else -> node.isChecked
        }
    }

    private val MOBILE_LABELS = listOf(
        "mobile data", "internet", "cellular data", "data"
    )
    private val HOTSPOT_LABELS = listOf(
        "hotspot", "portable hotspot", "tethering", "wi-fi hotspot",
        "wifi hotspot"
    )

    /**
     * Finds the QS tile / settings switch for [kind]
     * ("mobile_data" | "hotspot"). Prefers checkable switches,
     * then exact labels, then contains. Wi-Fi tile never matches
     * mobile data; the hotspot switch row beats its description.
     */
    fun findTile(nodes: List<RawNode>, kind: String): RawNode? {
        val labels = if (kind == "hotspot") {
            HOTSPOT_LABELS
        } else {
            MOBILE_LABELS
        }
        val candidates = nodes.filter { node ->
            !node.occludedByKeyboard && node.isEnabled &&
                (node.isClickable || node.isCheckable)
        }.filterNot { node ->
            kind != "hotspot" && listOf(
                node.text, node.contentDescription
            ).any {
                val l = it.lowercase().trim()
                l == "wi-fi" || l == "wifi" || l == "wlan"
            }
        }
        fun matches(node: RawNode, exact: Boolean): Boolean =
            listOf(node.text, node.contentDescription).any { field ->
                val value = field.lowercase().trim()
                labels.any { label ->
                    if (exact) value == label
                    else value.contains(label)
                }
            }
        return candidates.filter { matches(it, exact = true) }
            .let { exact ->
                exact.firstOrNull { it.isCheckable }
                    ?: exact.firstOrNull()
            }
            ?: candidates.filter { matches(it, exact = false) }
                .let { contains ->
                    contains.firstOrNull { it.isCheckable }
                        ?: contains.firstOrNull()
                }
    }

    /** Toggle decision: TAP / ALREADY / NOT_FOUND. */
    fun toggleStep(
        tile: RawNode?,
        enable: Boolean
    ): String = when {
        tile == null -> "NOT_FOUND"
        tileState(tile) == enable -> "ALREADY"
        tileState(tile) == null -> "TAP_UNKNOWN_STATE"
        else -> "TAP"
    }

    // ---- Native intent fast-path builders (pure specs) --------------

    data class IntentSpec(
        val action: String,
        val uri: String? = null,
        val packageName: String? = null,
        val componentPackage: String? = null,
        val componentClass: String? = null,
        val extras: Map<String, String> = emptyMap()
    )

    private fun enc(value: String): String =
        URLEncoder.encode(value.trim(), "UTF-8")

    fun youtubeSearch(query: String): IntentSpec? {
        if (query.isBlank()) return null
        return IntentSpec(
            action = "android.intent.action.VIEW",
            uri = "https://www.youtube.com/results?search_query=" +
                enc(query),
            packageName = "com.google.android.youtube"
        )
    }

    fun mapsNavigate(destination: String): IntentSpec? {
        if (destination.isBlank()) return null
        return IntentSpec(
            action = "android.intent.action.VIEW",
            uri = "google.navigation:q=" + enc(destination),
            packageName = "com.google.android.apps.maps"
        )
    }

    fun mapsNavigateFallback(destination: String): IntentSpec =
        IntentSpec(
            action = "android.intent.action.VIEW",
            uri = "https://www.google.com/maps/dir/?api=1" +
                "&destination=" + enc(destination)
        )

    /** Digits + leading + only; null when not a plausible number. */
    fun sanitizePhone(value: String?): String? {
        val raw = value?.trim().orEmpty()
        val digits = raw.filter { it.isDigit() }
        if (digits.length !in 5..15) return null
        return if (raw.startsWith("+")) "+$digits" else digits
    }

    /** Draft-only: ACTION_DIAL never places the call. */
    fun prepareCall(number: String?): IntentSpec? =
        sanitizePhone(number)?.let {
            IntentSpec(
                action = "android.intent.action.DIAL",
                uri = "tel:$it"
            )
        }

    /** Draft-only: ACTION_SENDTO opens composer, user taps send. */
    fun prepareSms(number: String?, message: String): IntentSpec? =
        sanitizePhone(number)?.let {
            IntentSpec(
                action = "android.intent.action.SENDTO",
                uri = "smsto:$it",
                extras = mapOf("sms_body" to message)
            )
        }

    /** Draft-only: wa.me opens chat with prefilled text. */
    fun prepareWhatsapp(
        number: String?,
        message: String
    ): IntentSpec? {
        val phone = sanitizePhone(number)?.removePrefix("+")
            ?: return null
        val uri = "https://wa.me/$phone" +
            if (message.isNotBlank()) "?text=" + enc(message) else ""
        return IntentSpec(
            action = "android.intent.action.VIEW",
            uri = uri,
            packageName = "com.whatsapp"
        )
    }

    /**
     * System panels. Settings.Panel actions need API 29+; string
     * literals avoid NewApi lint and are guarded by sdkInt here.
     */
    fun systemPanel(panel: String, sdkInt: Int): IntentSpec? =
        when (panel.lowercase().trim().replace('-', '_')) {
            "wifi", "wi_fi" -> IntentSpec(
                action = if (sdkInt >= 29) {
                    "android.settings.panel.action.WIFI"
                } else {
                    "android.settings.WIFI_SETTINGS"
                }
            )
            "internet", "mobile_data", "data" -> IntentSpec(
                action = if (sdkInt >= 29) {
                    "android.settings.panel.action.INTERNET_CONNECTIVITY"
                } else {
                    "android.settings.WIRELESS_SETTINGS"
                }
            )
            "volume", "sound" -> IntentSpec(
                action = if (sdkInt >= 29) {
                    "android.settings.panel.action.VOLUME"
                } else {
                    "android.settings.SOUND_SETTINGS"
                }
            )
            "bluetooth" -> IntentSpec(
                action = "android.settings.BLUETOOTH_SETTINGS"
            )
            "battery" -> IntentSpec(
                action = "android.settings.BATTERY_SAVER_SETTINGS"
            )
            else -> null
        }

    /** Hotspot settings fallback chain (pure specs, in order). */
    fun hotspotFallbacks(): List<IntentSpec> = listOf(
        IntentSpec(
            action = "android.intent.action.MAIN",
            componentPackage = "com.android.settings",
            componentClass =
                "com.android.settings.TetherSettings"
        ),
        IntentSpec(action = "android.settings.WIRELESS_SETTINGS")
    )

    fun mobileDataFallback(sdkInt: Int): IntentSpec =
        systemPanel("internet", sdkInt)
            ?: IntentSpec(
                action = "android.settings.WIRELESS_SETTINGS"
            )
}

/**
 * Pure v1.5.16 control-reliability logic (no Android APIs, JVM
 * unit-tested): event-driven settle decisions, 3-tier verified
 * click planning + gesture-point occlusion, text-injection
 * verification steps, and the Volume-Down double-press detector.
 */

/** Axis-aligned pixel rectangle (right/bottom exclusive). */
data class PxRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    fun contains(x: Int, y: Int): Boolean =
        x in left until right && y in top until bottom
}

object EventSettleLogic {

    /** Quiet window after the last UI event before "settled". */
    const val DEBOUNCE_MS = 180L

    /** Hard cap for one event-driven settle wait. */
    const val MAX_WAIT_MS = 1_000L

    /**
     * Settle decision for an event-driven wait that started at
     * [startedAtMs], last saw a TYPE_WINDOW_STATE_CHANGED /
     * TYPE_WINDOW_CONTENT_CHANGED event at [lastEventAtMs]
     * (0 = none known), evaluated at [nowMs]:
     * SETTLED once [debounceMs] passed with no new event,
     * TIMEOUT at [maxMs] from the start, else WAITING.
     *
     * The quiet window never starts before the wait itself: a
     * screen that was already quiet long before the action still
     * gets one full debounce window, so an event that is merely
     * late (action -> event latency) cannot fake a settle.
     */
    fun decision(
        startedAtMs: Long,
        lastEventAtMs: Long,
        nowMs: Long,
        debounceMs: Long = DEBOUNCE_MS,
        maxMs: Long = MAX_WAIT_MS
    ): String {
        val quietSince = maxOf(startedAtMs, lastEventAtMs)
            .coerceAtMost(nowMs)
        return when {
            nowMs - startedAtMs >= maxMs -> "TIMEOUT"
            nowMs - quietSince >= debounceMs -> "SETTLED"
            else -> "WAITING"
        }
    }

    /**
     * Milliseconds until the next decision point (debounce expiry
     * or the max cap, whichever is sooner); 0 when [decision] is
     * already SETTLED/TIMEOUT. Lets the caller sleep exactly
     * until it must re-check instead of polling on a fixed tick.
     */
    fun waitMs(
        startedAtMs: Long,
        lastEventAtMs: Long,
        nowMs: Long,
        debounceMs: Long = DEBOUNCE_MS,
        maxMs: Long = MAX_WAIT_MS
    ): Long {
        if (decision(startedAtMs, lastEventAtMs, nowMs,
                debounceMs, maxMs) != "WAITING"
        ) return 0L
        val quietSince = maxOf(startedAtMs, lastEventAtMs)
            .coerceAtMost(nowMs)
        val untilSettled = quietSince + debounceMs - nowMs
        val untilTimeout = startedAtMs + maxMs - nowMs
        return minOf(untilSettled, untilTimeout).coerceAtLeast(1L)
    }
}

/** One tier of the 3-tier verified click, in attempt order. */
enum class ClickTier { NODE, ANCESTOR, GESTURE }

object ClickTierLogic {

    const val SCREEN_CHANGED = "SCREEN_CHANGED"
    const val SCREEN_UNCHANGED = ReliabilityLogic.NO_EFFECT

    /**
     * Tier plan for one verified click: ACTION_CLICK on the node
     * itself first (some WebView/custom nodes accept it even when
     * isClickable is false), then the nearest clickable ancestor
     * (skipped when it IS the node), then a dispatchGesture at
     * the bounds centre — only when [gesturePointAllowed] (point
     * verified outside the IME window and outside every
     * SafetyGate hard-blocked region).
     */
    fun plan(
        hasClickableAncestor: Boolean,
        ancestorIsTarget: Boolean,
        gesturePointAllowed: Boolean
    ): List<ClickTier> = buildList {
        add(ClickTier.NODE)
        if (hasClickableAncestor && !ancestorIsTarget) {
            add(ClickTier.ANCESTOR)
        }
        if (gesturePointAllowed) add(ClickTier.GESTURE)
    }

    /**
     * Gesture-point verdict: OK / IN_IME (point inside the
     * TYPE_INPUT_METHOD window — tapping there would hit the
     * keyboard, never the target) / BLOCKED_REGION (SafetyGate
     * hard block) / OFF_SCREEN. Pure; the caller supplies the
     * live IME bounds and the SafetyGate verdict.
     */
    fun gesturePointVerdict(
        x: Int,
        y: Int,
        imeBounds: PxRect?,
        safetyBlocked: Boolean,
        screenWidthPx: Int,
        screenHeightPx: Int
    ): String = when {
        screenWidthPx > 0 && screenHeightPx > 0 &&
            (x !in 0 until screenWidthPx ||
                y !in 0 until screenHeightPx) -> "OFF_SCREEN"
        imeBounds != null && imeBounds.contains(x, y) -> "IN_IME"
        safetyBlocked -> "BLOCKED_REGION"
        else -> "OK"
    }

    /** Post-action hash verdict token for the tap result. */
    fun screenChangeToken(
        beforeHash: String,
        afterHash: String
    ): String = if (beforeHash != afterHash) {
        SCREEN_CHANGED
    } else {
        SCREEN_UNCHANGED
    }

    /** Success status per tier once the screen hash changed. */
    fun successStatus(tier: ClickTier): String = when (tier) {
        ClickTier.GESTURE -> "GESTURE_OK_CHANGED"
        ClickTier.NODE, ClickTier.ANCESTOR -> "CLICK_OK_CHANGED"
    }
}

object TextInjectionLogic {

    /**
     * True when the field now holds exactly [expected] (trimmed
     * comparison only). A mere contains() is NOT verification:
     * pre-existing text containing the expected string would fake
     * success when the injection actually failed.
     */
    fun isVerified(observed: String?, expected: String): Boolean =
        observed != null && observed.trim() == expected.trim()

    /**
     * Injection step decision: VERIFIED / TRY_PASTE (SET_TEXT
     * did not verify, paste fallback not yet tried) / FAILED.
     * [setTextReturned] is deliberately not trusted on its own —
     * ACTION_SET_TEXT can return true without the text landing,
     * and false after landing; only the re-read field text
     * decides.
     */
    fun step(
        observedAfterSetText: String?,
        expected: String,
        pasteTried: Boolean,
        observedAfterPaste: String? = null
    ): String = when {
        isVerified(observedAfterSetText, expected) -> "VERIFIED"
        !pasteTried -> "TRY_PASTE"
        isVerified(observedAfterPaste, expected) -> "VERIFIED"
        else -> "FAILED"
    }
}

/**
 * Volume-Down x2 emergency-stop detector (pure): two ACTION_DOWN
 * presses (repeatCount 0, key auto-repeat never counts) within
 * [windowMs] fire exactly once, then the detector resets so the
 * next press starts a fresh pair.
 */
class DoublePressDetector(
    private val windowMs: Long = DEFAULT_WINDOW_MS
) {
    private var lastPressAtMs: Long = 0L

    /** True only on the second press of a qualifying pair. */
    fun onPress(nowMs: Long, repeatCount: Int = 0): Boolean {
        if (repeatCount != 0) return false
        val isDouble = lastPressAtMs != 0L &&
            nowMs - lastPressAtMs in 0..windowMs
        lastPressAtMs = if (isDouble) 0L else nowMs
        return isDouble
    }

    fun reset() {
        lastPressAtMs = 0L
    }

    companion object {
        const val DEFAULT_WINDOW_MS = 600L
    }
}

/**
 * Serializes every dispatchGesture behind one coroutine Mutex so
 * gestures never overlap (Chrome/WebView reliability). Tracks the
 * max concurrency so tests can prove serialization.
 */
class GestureSerializer {
    private val mutex = Mutex()

    @Volatile
    var maxConcurrent: Int = 0
        private set

    @Volatile
    private var active: Int = 0

    suspend fun <T> run(block: suspend () -> T): T =
        mutex.withLock {
            active++
            if (active > maxConcurrent) maxConcurrent = active
            try {
                block()
            } finally {
                active--
            }
        }

    fun isLocked(): Boolean = mutex.isLocked
}
