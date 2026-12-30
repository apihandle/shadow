package com.shadow.agent.accessibility

/**
 * Non-editable text selection + multi-select planning, pure
 * logic (v1.5.20 slice C, no Android APIs, JVM unit-tested).
 *
 * Read-only text (chat bubbles, articles, labels) usually
 * cannot take ACTION_SET_SELECTION directly. The honest plan
 * is: long-press the item, wait for the selection UI (handles
 * / floating toolbar / contextual action bar), then RE-RESOLVE
 * the screen and act on what actually appeared. Plans here
 * therefore end in WAIT_FOR_SELECTION_UI + READ_BACK and never
 * pre-commit coordinates for a Copy/Select-all button that may
 * not exist — the executor resolves that button fresh, through
 * SafetyGate, after the read-back.
 *
 * Multi-select (gallery / file / chat lists) follows the
 * platform pattern: long-press the first item to enter
 * selection mode (which also selects it), tap the rest, then
 * read back the checked set and verify it exactly before any
 * follow-up action (share/delete) is even considered. Delete
 * itself is a SafetyGate CONFIRM_REQUIRED action; this planner
 * only selects.
 */

data class SelectableItem(
    val id: String,
    val label: String = "",
    val text: String = "",
    val isEditable: Boolean = false,
    val isLongClickable: Boolean = false,
    val isClickable: Boolean = false,
    val isCheckable: Boolean = false,
    val isChecked: Boolean = false,
    val isPassword: Boolean = false,
    /** Node advertises ACTION_SET_SELECTION support. */
    val isSelectable: Boolean = false
)

enum class SelectionPlanStatus {
    OK,
    NO_CHANGE,
    NOT_FOUND,
    NOT_SUPPORTED,
    PASSWORD_FIELD,
    INVALID_REQUEST
}

data class SelectionPlan(
    val status: SelectionPlanStatus,
    val steps: List<AccessibilityStep> = emptyList(),
    /** Items the plan intends to end up selected. */
    val targetIds: List<String> = emptyList(),
    /** Targets already selected before the plan runs. */
    val alreadySelectedIds: List<String> = emptyList(),
    /**
     * True when the executor must re-resolve the screen after
     * the long-press before tapping anything else (selection
     * toolbar buttons are never planned blind).
     */
    val needsFreshResolve: Boolean = false,
    val detail: String = ""
) {
    val ok: Boolean
        get() = status == SelectionPlanStatus.OK ||
            status == SelectionPlanStatus.NO_CHANGE
}

object TextSelectionPlanner {

    /** Hard cap so one command cannot select a whole library. */
    const val MAX_MULTI_SELECT = 50

    /**
     * Plan to select text in one item.
     *
     * - Editable/selectable node with a known [phrase]: exact
     *   SET_SELECTION (+ COPY when [thenCopy]).
     * - Editable/selectable node without a phrase: select all.
     * - Non-editable long-clickable node: LONG_CLICK, wait,
     *   read back; the executor then resolves Copy / Select
     *   all fresh. [phrase] cannot be honoured precisely here
     *   (handles are drag targets), so the plan says so.
     * - Anything else: NOT_SUPPORTED, no steps.
     */
    fun planLongPressSelection(
        item: SelectableItem,
        phrase: String? = null,
        thenCopy: Boolean = false
    ): SelectionPlan {
        if (item.isPassword) {
            return SelectionPlan(
                SelectionPlanStatus.PASSWORD_FIELD,
                detail = "password content is never selected"
            )
        }
        if (item.isEditable || item.isSelectable) {
            val state = FocusedTextState(
                fieldKey = item.id,
                text = item.text,
                isEditable = item.isEditable,
                isSelectable = true
            )
            val span = if (phrase.isNullOrBlank()) {
                TextSpan(0, item.text.length)
            } else {
                PrecisionTextEditor.findPhrase(item.text, phrase)
                    .firstOrNull()
                    ?: return SelectionPlan(
                        SelectionPlanStatus.NOT_FOUND,
                        targetIds = listOf(item.id),
                        detail = "phrase not found in item text"
                    )
            }
            return SelectionPlan(
                status = SelectionPlanStatus.OK,
                steps = PrecisionAccessibilityPlanner.planSelection(
                    state, span, thenCopy
                ).map { it.copy(itemId = item.id) },
                targetIds = listOf(item.id),
                detail = if (phrase.isNullOrBlank()) {
                    "select all text"
                } else "select phrase exactly"
            )
        }
        if (!item.isLongClickable) {
            return SelectionPlan(
                SelectionPlanStatus.NOT_SUPPORTED,
                targetIds = listOf(item.id),
                detail = "item is neither selectable nor " +
                    "long-clickable"
            )
        }
        return SelectionPlan(
            status = SelectionPlanStatus.OK,
            steps = listOf(
                AccessibilityStep(
                    AccessibilityStepKind.LONG_CLICK,
                    itemId = item.id,
                    detail = "long-press to open selection UI"
                ),
                AccessibilityStep(
                    AccessibilityStepKind.WAIT_FOR_SELECTION_UI,
                    itemId = item.id,
                    detail = "wait for handles/toolbar to appear"
                ),
                AccessibilityStep(
                    AccessibilityStepKind.READ_BACK,
                    itemId = item.id,
                    detail = "re-resolve screen; resolve Copy / " +
                        "Select all fresh through SafetyGate" +
                        if (thenCopy) " and copy" else ""
                )
            ),
            targetIds = listOf(item.id),
            needsFreshResolve = true,
            detail = if (phrase.isNullOrBlank()) {
                "long-press selection; exact range is whatever " +
                    "the app selects, verify on read-back"
            } else {
                "long-press selection cannot target a phrase " +
                    "precisely; verify the selected range on " +
                    "read-back before copying"
            }
        )
    }

    /**
     * Plan to select exactly [wantedIds] from [items].
     *
     * When selection mode is not active, the first wanted item
     * is long-pressed (enters the mode and selects it) and the
     * remaining unchecked wanted items are tapped. When it is
     * already active, only unchecked wanted items are tapped.
     * Already-checked wanted items are never tapped again
     * (that would deselect them). Items checked but not wanted
     * are reported in [SelectionPlan.detail] and left alone —
     * deselecting is a separate explicit plan.
     */
    fun planMultiSelect(
        items: List<SelectableItem>,
        wantedIds: List<String>,
        selectionModeActive: Boolean,
        maxItems: Int = MAX_MULTI_SELECT
    ): SelectionPlan {
        val wanted = wantedIds.distinct()
        if (wanted.isEmpty()) {
            return SelectionPlan(
                SelectionPlanStatus.INVALID_REQUEST,
                detail = "nothing to select"
            )
        }
        if (maxItems < 1 || wanted.size > maxItems) {
            return SelectionPlan(
                SelectionPlanStatus.INVALID_REQUEST,
                targetIds = wanted,
                detail = "refusing to select more than " +
                    "$maxItems items at once"
            )
        }
        val byId = items.associateBy { it.id }
        val missing = wanted.filter { it !in byId }
        if (missing.isNotEmpty()) {
            return SelectionPlan(
                SelectionPlanStatus.NOT_FOUND,
                targetIds = wanted,
                detail = "unknown item id(s): " +
                    missing.joinToString(", ")
            )
        }
        val targets = wanted.map { byId.getValue(it) }
        if (targets.any { it.isPassword }) {
            return SelectionPlan(
                SelectionPlanStatus.PASSWORD_FIELD,
                targetIds = wanted,
                detail = "password items are never selected"
            )
        }
        val already = targets.filter { it.isChecked }
            .map { it.id }
        val unchecked = targets.filter { !it.isChecked }
        val extraChecked = items
            .filter { it.isChecked && it.id !in wanted }
            .map { it.id }
        val extraNote = if (extraChecked.isEmpty()) "" else
            "; note ${extraChecked.size} other item(s) already " +
                "checked and left untouched"

        if (selectionModeActive && unchecked.isEmpty()) {
            return SelectionPlan(
                status = SelectionPlanStatus.NO_CHANGE,
                targetIds = wanted,
                alreadySelectedIds = already,
                detail = "all wanted items already selected" +
                    extraNote
            )
        }

        val steps = ArrayList<AccessibilityStep>()
        var needsFreshResolve = false
        val tapTargets: List<SelectableItem>
        if (!selectionModeActive) {
            val first = unchecked.firstOrNull() ?: targets.first()
            if (!first.isLongClickable) {
                return SelectionPlan(
                    SelectionPlanStatus.NOT_SUPPORTED,
                    targetIds = wanted,
                    alreadySelectedIds = already,
                    detail = "first item is not long-clickable; " +
                        "cannot enter selection mode"
                )
            }
            steps += AccessibilityStep(
                AccessibilityStepKind.LONG_CLICK,
                itemId = first.id,
                detail = "long-press enters selection mode " +
                    "and selects this item"
            )
            steps += AccessibilityStep(
                AccessibilityStepKind.WAIT_FOR_SELECTION_UI,
                itemId = first.id,
                detail = "confirm selection mode on read-back " +
                    "before tapping more items"
            )
            needsFreshResolve = true
            tapTargets = unchecked.filter { it.id != first.id }
        } else {
            tapTargets = unchecked
        }
        val notTappable = tapTargets.filter { !it.isClickable }
        if (notTappable.isNotEmpty()) {
            return SelectionPlan(
                SelectionPlanStatus.NOT_SUPPORTED,
                targetIds = wanted,
                alreadySelectedIds = already,
                detail = "item(s) not tappable in selection " +
                    "mode: " +
                    notTappable.joinToString(", ") { it.id }
            )
        }
        for (item in tapTargets) {
            steps += AccessibilityStep(
                AccessibilityStepKind.CLICK,
                itemId = item.id,
                detail = "tap to add to selection"
            )
        }
        steps += AccessibilityStep(
            AccessibilityStepKind.READ_BACK,
            detail = "re-read checked set and " +
                "verifyMultiSelect before any follow-up action"
        )
        return SelectionPlan(
            status = SelectionPlanStatus.OK,
            steps = steps,
            targetIds = wanted,
            alreadySelectedIds = already,
            needsFreshResolve = needsFreshResolve,
            detail = "select ${wanted.size} item(s)" + extraNote
        )
    }

    /**
     * Plan to clear the current selection by tapping every
     * checked item. Some apps exit selection mode when the
     * last item is unchecked; the read-back verifies.
     */
    fun planDeselectAll(
        items: List<SelectableItem>,
        selectionModeActive: Boolean
    ): SelectionPlan {
        val checked = items.filter { it.isChecked }
        if (checked.isEmpty()) {
            return SelectionPlan(
                SelectionPlanStatus.NO_CHANGE,
                detail = "nothing is selected"
            )
        }
        if (!selectionModeActive) {
            return SelectionPlan(
                SelectionPlanStatus.NOT_SUPPORTED,
                targetIds = checked.map { it.id },
                detail = "checked items but selection mode is " +
                    "not active; re-read the screen first"
            )
        }
        if (checked.any { !it.isClickable }) {
            return SelectionPlan(
                SelectionPlanStatus.NOT_SUPPORTED,
                targetIds = checked.map { it.id },
                detail = "a checked item is not tappable"
            )
        }
        return SelectionPlan(
            status = SelectionPlanStatus.OK,
            steps = checked.map {
                AccessibilityStep(
                    AccessibilityStepKind.CLICK,
                    itemId = it.id,
                    detail = "tap to deselect"
                )
            } + AccessibilityStep(
                AccessibilityStepKind.READ_BACK,
                detail = "re-read checked set; expect empty"
            ),
            targetIds = checked.map { it.id },
            alreadySelectedIds = checked.map { it.id },
            detail = "deselect ${checked.size} item(s)"
        )
    }

    data class MultiSelectVerification(
        val exact: Boolean,
        val missingIds: List<String>,
        val extraIds: List<String>,
        val detail: String
    )

    /** Exact checked-set comparison after a multi-select plan. */
    fun verifyMultiSelect(
        observedCheckedIds: Collection<String>,
        wantedIds: Collection<String>
    ): MultiSelectVerification {
        val observed = observedCheckedIds.toSet()
        val wanted = wantedIds.toSet()
        val missing = (wanted - observed).sorted()
        val extra = (observed - wanted).sorted()
        return MultiSelectVerification(
            exact = missing.isEmpty() && extra.isEmpty(),
            missingIds = missing,
            extraIds = extra,
            detail = when {
                missing.isEmpty() && extra.isEmpty() ->
                    "selection matches exactly"
                else -> "selection differs; do not run a " +
                    "follow-up action on it"
            }
        )
    }
}
