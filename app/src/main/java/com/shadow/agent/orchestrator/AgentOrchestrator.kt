package com.shadow.agent.orchestrator

import com.shadow.agent.accessibility.RawNode
import com.shadow.agent.accessibility.ReliabilityLogic
import com.shadow.agent.accessibility.VerifiedContract
import com.shadow.agent.safety.RiskLevel
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Pure v1.5.20 agent orchestration logic (no Android APIs,
 * JVM unit-tested): Plan -> Observe -> Decide -> Act -> Verify
 * -> Recover loop, intent > accessibility > see_screen routing,
 * cross-app chaining context, popup auto-handler detection,
 * IME-cover detection, built-in routine step plans, bounded
 * recovery (max [AgentOrchestrator.MAX_RECOVERY_ATTEMPTS]) and
 * the [ExecutionReceipt] every tool result should end as.
 *
 * The parent integration owns actually performing actions
 * (ToolExecutor / ActionExecutor); this file only decides what
 * should happen next and what may honestly be claimed after.
 */

/** Honest end-state of one executed (or refused) goal. */
enum class ReceiptStatus {
    VERIFIED_SUCCESS,
    ALREADY_IN_DESIRED_STATE,
    NEEDS_USER_CONFIRMATION,
    FAILED_NO_EFFECT,
    BLOCKED_BY_SAFETY_GATE,
    PERMISSION_MISSING;

    /** True only when the desired end-state is known to hold. */
    val isSuccess: Boolean
        get() = this == VERIFIED_SUCCESS ||
            this == ALREADY_IN_DESIRED_STATE

    /**
     * Closest status in the existing [VerifiedContract] wire
     * vocabulary, for callers that still emit that JSON.
     * ALREADY_IN_DESIRED_STATE is a verified success (the state
     * was read back, just not changed by us);
     * NEEDS_USER_CONFIRMATION maps to FAILED_NO_EFFECT plus
     * `confirmationRequired=true` (see [ExecutionReceipt.toJson])
     * so the model can never claim it already happened.
     */
    fun contractStatus(): String = when (this) {
        VERIFIED_SUCCESS, ALREADY_IN_DESIRED_STATE ->
            VerifiedContract.VERIFIED_SUCCESS
        FAILED_NO_EFFECT, NEEDS_USER_CONFIRMATION ->
            VerifiedContract.FAILED_NO_EFFECT
        BLOCKED_BY_SAFETY_GATE ->
            VerifiedContract.BLOCKED_BY_SAFETY_GATE
        PERMISSION_MISSING -> VerifiedContract.PERMISSION_MISSING
    }
}

/**
 * One tool/goal outcome. [detail] is the human/model text;
 * [errorReason] is a short machine token ("" on success).
 */
data class ExecutionReceipt(
    val status: ReceiptStatus,
    val tool: String,
    val detail: String,
    val errorReason: String = "",
    val activePackage: String = "",
    val activeWindowTitle: String = "",
    val verifiedScreenSnippet: String = "",
    val screenChanged: Boolean? = null,
    val recoveryAttempts: Int = 0,
    val route: Route? = null,
    val permissionSettingsAction: String? = null
) {
    val confirmationRequired: Boolean
        get() = status == ReceiptStatus.NEEDS_USER_CONFIRMATION

    /**
     * Contract JSON compatible with [VerifiedContract.contractJson]
     * plus `receiptStatus` carrying the exact [ReceiptStatus]
     * (the legacy `status` field only knows the mapped value).
     */
    fun toJson(decision: String = "EXECUTE"): String =
        buildJsonObject {
            put("status", status.contractStatus())
            put("receiptStatus", status.name)
            put("activePackage", activePackage)
            put(
                "activeWindowTitle",
                activeWindowTitle.take(VerifiedContract.MAX_TITLE_CHARS)
            )
            put(
                "verifiedScreenSnippet",
                verifiedScreenSnippet.take(
                    VerifiedContract.MAX_SNIPPET_CHARS
                )
            )
            put("errorReason", errorReason)
            put("result", detail)
            put("detail", detail)
            put("decision", decision)
            put("tool", tool)
            screenChanged?.let { put("screenChanged", it) }
            put("recoveryAttempts", recoveryAttempts)
            route?.let { put("route", it.name) }
            if (confirmationRequired) {
                put("confirmationRequired", true)
            }
            permissionSettingsAction?.let {
                put("permissionSettingsAction", it)
            }
        }.toString()
}

/** How a goal should be carried out, cheapest reliable first. */
enum class Route { INTENT, ACCESSIBILITY, SEE_SCREEN }

/** Orchestrator loop phases, in legal transition order. */
enum class Phase { PLAN, OBSERVE, DECIDE, ACT, VERIFY, RECOVER, DONE }

/** One goal handed to the orchestrator by the parent/model. */
data class Goal(
    val tool: String,
    val description: String,
    /** e.g. "wifi=on"; null when there is no toggle-like state. */
    val desiredState: String? = null,
    val risk: RiskLevel = RiskLevel.SAFE,
    /** True when only pixels can answer (describe photo, OCR...). */
    val needsVisual: Boolean = false,
    /** True when a native intent fast-path exists for this goal. */
    val hasIntentFastPath: Boolean = false,
    val accessibilityAvailable: Boolean = true,
    val targetPackage: String? = null
)

/** One planned step; [toolHint] is the existing tool to call. */
data class PlanStep(
    val id: String,
    val description: String,
    val route: Route,
    val toolHint: String
)

data class Plan(
    val goal: Goal,
    val route: Route,
    val steps: List<PlanStep>
)

/** What the orchestrator saw on screen before deciding. */
data class Observation(
    val packageName: String,
    val nodes: List<RawNode>,
    val screenHash: String? = null,
    val keyboardOpen: Boolean = false,
    val keyboardTopPx: Int? = null,
    val screenHeightPx: Int = 0,
    /** Settings action to grant the missing permission, if any. */
    val permissionSettingsAction: String? = null
)

/** Assessment of one [Observation] (popup / IME / danger). */
data class ObservationAssessment(
    val popup: PopupHit?,
    val permissionOrPaymentScreen: Boolean,
    val keyboardOpen: Boolean,
    val occludedNodeIds: List<Int>
)

/** The Decide-phase verdict. Parent executes exactly this. */
sealed class Decision {
    data class Act(val step: PlanStep) : Decision()
    data class DismissPopup(val hit: PopupHit) : Decision()
    data class UncoverTarget(val cover: ImeCover) : Decision()
    data class AskUser(val reason: String) : Decision()
    data class Blocked(val reason: String) : Decision()
    data class PermissionMissing(
        val settingsAction: String?
    ) : Decision()
    data class AlreadyDone(val detail: String) : Decision()
    data class ObserveAgain(val reason: String) : Decision()
}

/** Why an Act/Verify cycle failed; drives recovery strategy. */
enum class FailureKind {
    NO_EFFECT, TARGET_NOT_FOUND, POPUP_BLOCKING, IME_COVERING,
    WRONG_APP, PERMISSION_MISSING, UNKNOWN
}

/** Recovery verdict: retry with a changed strategy, or stop. */
sealed class RecoveryAction {
    data class Retry(
        val attempt: Int,
        val strategy: String,
        val route: Route,
        val toolHint: String
    ) : RecoveryAction()

    data class GiveUp(val receipt: ExecutionReceipt) :
        RecoveryAction()
}

/** Popup families Nova may (or may not) dismiss by itself. */
enum class PopupKind {
    NOT_NOW, SKIP, MAYBE_LATER, CLOSE, COOKIE_REJECT,
    COOKIE_ACCEPT, GENERIC_DISMISS
}

data class PopupHit(
    val node: RawNode,
    val kind: PopupKind,
    val label: String,
    /**
     * False for cookie "Accept all": consent is the user's
     * decision, so that path becomes NEEDS_USER_CONFIRMATION
     * instead of an auto-tap. Reject/decline stays automatic
     * (least-permissive choice).
     */
    val safeToAutoDismiss: Boolean
)

enum class ImeRemedy {
    NONE, HIDE_KEYBOARD, SCROLL_TARGET_UP, PRESS_BACK_ONCE
}

/** Is the tap target hidden behind the on-screen keyboard? */
data class ImeCover(
    val covered: Boolean,
    val partiallyCovered: Boolean,
    val keyboardOpen: Boolean,
    val targetCenterY: Int?,
    val keyboardTopPx: Int?,
    val remedy: ImeRemedy
)

/**
 * Cross-app chaining state: one goal that hops between apps
 * (copy in app A -> paste in app B) keeps its carried payload
 * and visited trail here instead of in model memory.
 * Secrets are refused as carried values.
 */
data class ChainContext(
    val goalDescription: String,
    val originPackage: String,
    val currentPackage: String = originPackage,
    val stepIndex: Int = 0,
    val totalSteps: Int = 1,
    val visitedPackages: List<String> = listOf(originPackage),
    val carried: Map<String, String> = emptyMap(),
    val lastReceipt: ExecutionReceipt? = null
) {
    val isCrossApp: Boolean
        get() = visitedPackages.distinct().size > 1

    /** Record arrival in [packageName]; returns the new context. */
    fun advance(
        packageName: String,
        receipt: ExecutionReceipt? = null
    ): ChainContext = copy(
        currentPackage = packageName,
        stepIndex = (stepIndex + 1).coerceAtMost(totalSteps),
        visitedPackages = if (packageName in visitedPackages) {
            visitedPackages
        } else {
            visitedPackages + packageName
        },
        lastReceipt = receipt ?: lastReceipt
    )

    /**
     * Carry a value across the hop. Returns null (refused) for
     * secret-looking keys/values: passwords, OTPs and PINs must
     * never ride along in agent state or model summaries.
     */
    fun carry(key: String, value: String): ChainContext? {
        val k = key.lowercase()
        if (SECRET_KEY_MARKERS.any { it in k }) return null
        if (value.length > MAX_CARRIED_CHARS) return null
        return copy(carried = carried + (key to value))
    }

    /** Short model-facing summary; carried values are named only. */
    fun summaryForModel(): String =
        "chain step ${stepIndex + 1}/$totalSteps " +
            "goal=\"$goalDescription\" " +
            "apps=${visitedPackages.joinToString(" -> ")} " +
            "current=$currentPackage " +
            "carrying=${carried.keys.joinToString(",")}"

    companion object {
        const val MAX_CARRIED_CHARS = 2_000
        private val SECRET_KEY_MARKERS = listOf(
            "password", "passcode", "otp", "pin", "cvv",
            "secret", "token"
        )
    }
}

/** Built-in routines with concrete, verifiable step plans. */
enum class RoutineId { GOOD_NIGHT, DRIVING, BATTERY_BACHAO }

data class RoutineStepPlan(
    val tool: String,
    val args: Map<String, String> = emptyMap(),
    val description: String,
    /** How the parent proves this step actually happened. */
    val verifyHint: String,
    val optional: Boolean = false,
    /** Destructive / connectivity-cutting steps ask first. */
    val needsConfirmation: Boolean = false
)

data class RoutinePlan(
    val id: RoutineId,
    val name: String,
    val steps: List<RoutineStepPlan>
)

/**
 * Stateful Plan-Observe-Decide-Act-Verify-Recover session for
 * one goal. Not thread-safe; one session per request.
 */
class OrchestratorSession(
    val goal: Goal,
    val maxRecoveryAttempts: Int =
        AgentOrchestrator.MAX_RECOVERY_ATTEMPTS
) {
    var phase: Phase = Phase.PLAN
        private set
    var recoveryAttempts: Int = 0
        private set
    var chain: ChainContext? = null
        private set

    private val legalNext: Map<Phase, Set<Phase>> = mapOf(
        Phase.PLAN to setOf(Phase.OBSERVE, Phase.DONE),
        Phase.OBSERVE to setOf(Phase.DECIDE, Phase.DONE),
        Phase.DECIDE to setOf(
            Phase.ACT, Phase.OBSERVE, Phase.DONE
        ),
        Phase.ACT to setOf(Phase.VERIFY, Phase.DONE),
        Phase.VERIFY to setOf(Phase.DONE, Phase.RECOVER),
        Phase.RECOVER to setOf(Phase.OBSERVE, Phase.DONE),
        Phase.DONE to emptySet()
    )

    /** Move to [next] if legal; false (no move) otherwise. */
    fun advance(next: Phase): Boolean {
        if (next !in legalNext.getValue(phase)) return false
        phase = next
        return true
    }

    fun startChain(totalSteps: Int, originPackage: String) {
        chain = ChainContext(
            goalDescription = goal.description,
            originPackage = originPackage,
            totalSteps = totalSteps.coerceAtLeast(1)
        )
    }

    /**
     * Next recovery move after a failed verify. At most
     * [maxRecoveryAttempts] retries, each with a changed
     * strategy/route; after that a FAILED_NO_EFFECT receipt.
     */
    fun recover(
        failure: FailureKind,
        observation: Observation? = null
    ): RecoveryAction {
        if (recoveryAttempts >= maxRecoveryAttempts) {
            phase = Phase.DONE
            return RecoveryAction.GiveUp(
                ExecutionReceipt(
                    status = ReceiptStatus.FAILED_NO_EFFECT,
                    tool = goal.tool,
                    detail = "Tried ${goal.description} and " +
                        "recovered $recoveryAttempts times " +
                        "without effect; stopping instead of " +
                        "looping.",
                    errorReason = "recovery_exhausted:$failure",
                    activePackage =
                        observation?.packageName.orEmpty(),
                    screenChanged = false,
                    recoveryAttempts = recoveryAttempts,
                    route = AgentOrchestrator.route(goal)
                )
            )
        }
        recoveryAttempts++
        // Recovery is entered from VERIFY in the legal loop;
        // set directly so a caller that skipped phase calls
        // still gets a truthful phase.
        if (phase != Phase.DONE) phase = Phase.RECOVER
        val baseRoute = AgentOrchestrator.route(goal)
        val retry = when (failure) {
            FailureKind.POPUP_BLOCKING -> RecoveryAction.Retry(
                recoveryAttempts, "dismiss_popup_then_reobserve",
                Route.ACCESSIBILITY, "tap_element"
            )
            FailureKind.IME_COVERING -> RecoveryAction.Retry(
                recoveryAttempts, "hide_keyboard_or_scroll_up",
                Route.ACCESSIBILITY, "global_action"
            )
            FailureKind.TARGET_NOT_FOUND ->
                if (recoveryAttempts == 1) {
                    RecoveryAction.Retry(
                        recoveryAttempts, "scroll_and_find",
                        Route.ACCESSIBILITY, "scroll_and_find"
                    )
                } else {
                    RecoveryAction.Retry(
                        recoveryAttempts, "look_visually",
                        Route.SEE_SCREEN, "see_screen"
                    )
                }
            FailureKind.WRONG_APP -> RecoveryAction.Retry(
                recoveryAttempts, "back_then_reopen_target",
                Route.INTENT, "open_app_and_wait"
            )
            FailureKind.PERMISSION_MISSING -> {
                // Retrying cannot grant a permission; stop now.
                recoveryAttempts = maxRecoveryAttempts
                phase = Phase.DONE
                return RecoveryAction.GiveUp(
                    ExecutionReceipt(
                        status = ReceiptStatus.PERMISSION_MISSING,
                        tool = goal.tool,
                        detail = "Permission missing for " +
                            "${goal.description}; grant it in " +
                            "Settings, then ask again.",
                        errorReason = "permission_missing",
                        activePackage =
                            observation?.packageName.orEmpty(),
                        recoveryAttempts = recoveryAttempts,
                        route = baseRoute,
                        permissionSettingsAction =
                            observation?.permissionSettingsAction
                    )
                )
            }
            FailureKind.NO_EFFECT, FailureKind.UNKNOWN ->
                if (recoveryAttempts == 1) {
                    RecoveryAction.Retry(
                        recoveryAttempts,
                        "reobserve_fresh_indexes",
                        Route.ACCESSIBILITY,
                        "get_screen_elements"
                    )
                } else {
                    RecoveryAction.Retry(
                        recoveryAttempts,
                        "escalate_route_look_visually",
                        Route.SEE_SCREEN, "see_screen"
                    )
                }
        }
        return retry
    }

    /** Final receipt for this session; moves phase to DONE. */
    fun finish(
        status: ReceiptStatus,
        detail: String,
        errorReason: String = "",
        observation: Observation? = null,
        screenChanged: Boolean? = null
    ): ExecutionReceipt {
        if (phase != Phase.DONE) {
            // DONE is reachable from every phase by design.
            phase = Phase.DONE
        }
        return ExecutionReceipt(
            status = status,
            tool = goal.tool,
            detail = detail,
            errorReason = errorReason,
            activePackage = observation?.packageName.orEmpty(),
            screenChanged = screenChanged,
            recoveryAttempts = recoveryAttempts,
            route = AgentOrchestrator.route(goal),
            permissionSettingsAction =
                observation?.permissionSettingsAction
        )
    }
}

object AgentOrchestrator {

    /** Hard cap: two changed-strategy retries, then report. */
    const val MAX_RECOVERY_ATTEMPTS = 2

    // ---- Router: intent > accessibility > see_screen --------------

    /**
     * Cheapest reliable route. A native intent wins when one
     * exists and the goal is not inherently visual; otherwise
     * the accessibility tree; pixels (see_screen) only when
     * accessibility is unavailable or the goal needs vision.
     */
    fun route(goal: Goal): Route = when {
        goal.hasIntentFastPath && !goal.needsVisual ->
            Route.INTENT
        goal.needsVisual -> Route.SEE_SCREEN
        goal.accessibilityAvailable -> Route.ACCESSIBILITY
        else -> Route.SEE_SCREEN
    }

    /** Plan phase: ordered steps for [goal] on its routed path. */
    fun plan(goal: Goal): Plan {
        val route = route(goal)
        val actTool = when (route) {
            Route.INTENT -> goal.tool
            Route.ACCESSIBILITY -> "tap_element"
            Route.SEE_SCREEN -> "see_screen"
        }
        val steps = mutableListOf(
            PlanStep(
                "observe", "Read current screen state",
                Route.ACCESSIBILITY, "get_screen_elements"
            )
        )
        if (goal.desiredState != null) {
            steps += PlanStep(
                "read_before",
                "Read current state; if already " +
                    "${goal.desiredState}, do not tap",
                Route.ACCESSIBILITY, "get_screen_elements"
            )
        }
        steps += PlanStep(
            "act", goal.description, route, actTool
        )
        steps += PlanStep(
            "verify",
            "Re-read state/screen and prove the effect",
            Route.ACCESSIBILITY, "get_screen_elements"
        )
        return Plan(goal, route, steps)
    }

    // ---- Observe ---------------------------------------------------

    fun assess(observation: Observation): ObservationAssessment =
        ObservationAssessment(
            popup = detectPopup(
                observation.packageName, observation.nodes
            ),
            permissionOrPaymentScreen =
                ReliabilityLogic.isPermissionOrPaymentScreen(
                    observation.packageName, observation.nodes
                ),
            keyboardOpen = observation.keyboardOpen,
            occludedNodeIds = observation.nodes
                .filter { it.occludedByKeyboard }
                .map { it.id }
        )

    // ---- Decide ------------------------------------------------------

    /**
     * Decide phase, in strict priority order: safety block,
     * confirmation, missing permission, already-in-state,
     * auto-dismissible popup, IME-covered target, then act.
     * [alreadyInDesiredState] must come from a read-back, never
     * from assumption.
     */
    fun decide(
        goal: Goal,
        observation: Observation,
        alreadyInDesiredState: Boolean = false,
        target: RawNode? = null
    ): Decision {
        if (goal.risk == RiskLevel.BLOCKED) {
            return Decision.Blocked(
                "SafetyGate blocked: ${goal.description}"
            )
        }
        if (goal.risk == RiskLevel.CONFIRM_REQUIRED) {
            return Decision.AskUser(
                "Confirm before: ${goal.description}"
            )
        }
        observation.permissionSettingsAction?.let {
            return Decision.PermissionMissing(it)
        }
        if (alreadyInDesiredState) {
            return Decision.AlreadyDone(
                "Already ${goal.desiredState ?: "in the " +
                    "desired state"}; no tap needed."
            )
        }
        detectPopup(observation.packageName, observation.nodes)
            ?.let { hit ->
                return if (hit.safeToAutoDismiss) {
                    Decision.DismissPopup(hit)
                } else {
                    Decision.AskUser(
                        "Cookie consent needs your choice: " +
                            hit.label
                    )
                }
            }
        if (target != null) {
            val cover = imeCover(
                target,
                observation.keyboardTopPx,
                observation.keyboardOpen
            )
            if (cover.covered || cover.partiallyCovered) {
                return Decision.UncoverTarget(cover)
            }
        }
        val actStep = plan(goal).steps.first { it.id == "act" }
        return Decision.Act(actStep)
    }

    // ---- Verify ------------------------------------------------------

    /**
     * Verify phase. [desiredStateReached] (read back after the
     * action) outranks screen-hash movement; with no state to
     * read, performed + changed hash is the proof. Anything
     * else is FAILED_NO_EFFECT — never claim an unchanged
     * screen worked.
     */
    fun verify(
        goal: Goal,
        before: Observation?,
        after: Observation?,
        performed: Boolean,
        desiredStateReached: Boolean? = null,
        wasAlreadyInDesiredState: Boolean = false
    ): ExecutionReceipt {
        val changed = before?.screenHash != null &&
            after?.screenHash != null &&
            before.screenHash != after.screenHash
        val status = when {
            wasAlreadyInDesiredState ->
                ReceiptStatus.ALREADY_IN_DESIRED_STATE
            desiredStateReached == true ->
                ReceiptStatus.VERIFIED_SUCCESS
            desiredStateReached == false ->
                ReceiptStatus.FAILED_NO_EFFECT
            performed && changed ->
                ReceiptStatus.VERIFIED_SUCCESS
            else -> ReceiptStatus.FAILED_NO_EFFECT
        }
        return ExecutionReceipt(
            status = status,
            tool = goal.tool,
            detail = when (status) {
                ReceiptStatus.VERIFIED_SUCCESS ->
                    "Done and verified: ${goal.description}"
                ReceiptStatus.ALREADY_IN_DESIRED_STATE ->
                    "Already ${goal.desiredState ?: "done"}; " +
                        "nothing changed."
                else ->
                    "No visible effect from " +
                        "${goal.description}; not claiming " +
                        "success."
            },
            errorReason = if (status.isSuccess) {
                ""
            } else {
                "no_effect_screen_unchanged"
            },
            activePackage = after?.packageName.orEmpty(),
            screenChanged = changed,
            route = route(goal)
        )
    }

    // ---- Popup auto-handler ------------------------------------------

    private val POPUP_LABELS: List<Pair<PopupKind, List<String>>> =
        listOf(
            PopupKind.COOKIE_REJECT to listOf(
                "reject all", "decline all", "reject cookies",
                "only necessary", "necessary only",
                "essential only", "decline", "reject"
            ),
            PopupKind.NOT_NOW to listOf(
                "not now", "no thanks", "no, thanks",
                "remind me later", "ask me later"
            ),
            PopupKind.MAYBE_LATER to listOf(
                "maybe later", "later", "skip for now"
            ),
            PopupKind.SKIP to listOf("skip", "skip ad", "skip intro"),
            PopupKind.COOKIE_ACCEPT to listOf(
                "accept all", "accept cookies", "allow all cookies",
                "i agree", "agree and continue"
            ),
            PopupKind.CLOSE to listOf(
                "close", "dismiss", "×", "✕", "x"
            ),
            PopupKind.GENERIC_DISMISS to listOf(
                "got it", "okay", "ok", "continue without",
                "cancel"
            )
        )

    /** Labels that must never be auto-tapped, whatever matches. */
    private val NEVER_AUTO_TAP = listOf(
        "allow", "delete", "pay", "buy", "uninstall",
        "send", "post", "confirm payment", "place order"
    )

    /**
     * Finds a popup control Nova may handle itself. OS
     * permission and payment dialogs are never dismissible
     * (delegated to [ReliabilityLogic]); cookie consent prefers
     * Reject over Accept and Accept is never auto-tapped.
     * Only enabled, clickable, non-occluded nodes qualify.
     */
    fun detectPopup(
        packageName: String,
        nodes: List<RawNode>
    ): PopupHit? {
        if (ReliabilityLogic.isPermissionOrPaymentScreen(
                packageName, nodes
            )
        ) {
            return null
        }
        val cookieContext = nodes.any { node ->
            val text = labelOf(node).lowercase()
            "cookie" in text || "consent" in text ||
                "privacy" in text && "accept" in text
        }
        val candidates = nodes.filter {
            it.isEnabled && it.isClickable &&
                !it.occludedByKeyboard
        }
        for ((kind, labels) in POPUP_LABELS) {
            if ((kind == PopupKind.COOKIE_REJECT ||
                    kind == PopupKind.COOKIE_ACCEPT) &&
                !cookieContext
            ) {
                continue
            }
            for (node in candidates) {
                val label = labelOf(node).trim()
                val lower = label.lowercase()
                if (NEVER_AUTO_TAP.any { lower == it }) continue
                val matched = labels.any { wanted ->
                    lower == wanted ||
                        (wanted.length > 3 &&
                            lower.startsWith("$wanted "))
                }
                if (matched) {
                    return PopupHit(
                        node = node,
                        kind = kind,
                        label = label,
                        safeToAutoDismiss =
                            kind != PopupKind.COOKIE_ACCEPT
                    )
                }
            }
        }
        return null
    }

    private fun labelOf(node: RawNode): String = listOf(
        node.text, node.contentDescription, node.aggregatedLabel,
        node.tooltipText
    ).firstOrNull { it.isNotBlank() }.orEmpty()

    // ---- IME cover -----------------------------------------------------

    /**
     * Is [target] behind the keyboard? Uses the node's own
     * occlusion flag first, then geometry vs [keyboardTopPx].
     * Remedy: editable targets scroll up (keyboard stays for
     * typing); buttons hide the keyboard first. PRESS_BACK_ONCE
     * is only ever suggested when the keyboard is confirmed
     * open, so Back cannot navigate away by accident.
     */
    fun imeCover(
        target: RawNode?,
        keyboardTopPx: Int?,
        keyboardOpen: Boolean = keyboardTopPx != null
    ): ImeCover {
        if (target == null || !keyboardOpen) {
            return ImeCover(
                covered = false, partiallyCovered = false,
                keyboardOpen = keyboardOpen,
                targetCenterY = target?.centerY,
                keyboardTopPx = keyboardTopPx,
                remedy = ImeRemedy.NONE
            )
        }
        val covered = target.occludedByKeyboard ||
            (keyboardTopPx != null &&
                target.centerY >= keyboardTopPx)
        val partial = !covered && keyboardTopPx != null &&
            target.boundsBottom > keyboardTopPx &&
            target.boundsTop < keyboardTopPx
        val remedy = when {
            !covered && !partial -> ImeRemedy.NONE
            target.isEditable -> ImeRemedy.SCROLL_TARGET_UP
            partial -> ImeRemedy.SCROLL_TARGET_UP
            else -> ImeRemedy.HIDE_KEYBOARD
        }
        return ImeCover(
            covered = covered,
            partiallyCovered = partial,
            keyboardOpen = true,
            targetCenterY = target.centerY,
            keyboardTopPx = keyboardTopPx,
            remedy = remedy
        )
    }

    // ---- Routines --------------------------------------------------------

    /** Parses "good night" / "driving" / "battery bachao" etc. */
    fun parseRoutineId(raw: String?): RoutineId? =
        when (raw?.trim()?.lowercase()
            ?.replace('-', '_')?.replace(' ', '_')) {
            "good_night", "goodnight", "sone_ka_time",
                "night_mode" -> RoutineId.GOOD_NIGHT
            "driving", "drive", "car_mode", "driving_mode" ->
                RoutineId.DRIVING
            "battery_bachao", "battery_saver", "battery_save",
                "bachao" -> RoutineId.BATTERY_BACHAO
            else -> null
        }

    /**
     * Concrete step plan for a built-in routine. [params] may
     * carry wakeHour/wakeMinute (good night) and destination
     * (driving). Connectivity-cutting steps are marked
     * needsConfirmation; every step names its proof.
     */
    fun routinePlan(
        id: RoutineId,
        params: Map<String, String> = emptyMap()
    ): RoutinePlan = when (id) {
        RoutineId.GOOD_NIGHT -> RoutinePlan(
            id, "Good Night",
            listOf(
                RoutineStepPlan(
                    "media_control", mapOf("action" to "pause"),
                    "Pause media",
                    "media session state != playing",
                    optional = true
                ),
                RoutineStepPlan(
                    "device_settings",
                    mapOf(
                        "action" to "set_ringer",
                        "mode" to "vibrate"
                    ),
                    "Ringer to vibrate (calls still felt)",
                    "read ringer mode back == vibrate"
                ),
                RoutineStepPlan(
                    "device_settings",
                    mapOf(
                        "action" to "toggle",
                        "kind" to "dnd", "desired" to "on"
                    ),
                    "Do Not Disturb on",
                    "DND state read back on; " +
                        "PERMISSION_MISSING if no policy access",
                    optional = true
                ),
                RoutineStepPlan(
                    "device_settings",
                    mapOf(
                        "action" to "set_brightness",
                        "percent" to "10"
                    ),
                    "Brightness low",
                    "brightness read back near 10%"
                ),
                RoutineStepPlan(
                    "alarm_control",
                    mapOf(
                        "action" to "set",
                        "hour" to (params["wakeHour"] ?: "6"),
                        "minute" to (params["wakeMinute"] ?: "0"),
                        "label" to "Wake up"
                    ),
                    "Wake-up alarm set",
                    "alarm list contains the time, enabled"
                )
            )
        )
        RoutineId.DRIVING -> RoutinePlan(
            id, "Driving",
            listOf(
                RoutineStepPlan(
                    "device_settings",
                    mapOf(
                        "action" to "toggle",
                        "kind" to "dnd", "desired" to "on"
                    ),
                    "Do Not Disturb on while driving",
                    "DND state read back on",
                    optional = true
                ),
                RoutineStepPlan(
                    "device_settings",
                    mapOf(
                        "action" to "set_volume",
                        "stream" to "music", "percent" to "70"
                    ),
                    "Media volume up for directions",
                    "music volume read back near 70%"
                ),
                RoutineStepPlan(
                    "device_settings",
                    mapOf(
                        "action" to "set_brightness",
                        "percent" to "80"
                    ),
                    "Brightness up for sunlight",
                    "brightness read back near 80%"
                )
            ) + if (!params["destination"].isNullOrBlank()) {
                listOf(
                    RoutineStepPlan(
                        "maps_navigate",
                        mapOf(
                            "destination" to
                                params.getValue("destination")
                        ),
                        "Start navigation",
                        "Maps foreground with route snippet",
                        needsConfirmation = true
                    )
                )
            } else {
                emptyList()
            }
        )
        RoutineId.BATTERY_BACHAO -> RoutinePlan(
            id, "Battery Bachao",
            listOf(
                RoutineStepPlan(
                    "device_settings",
                    mapOf("action" to "health"),
                    "Read battery level first",
                    "battery percent reported honestly"
                ),
                RoutineStepPlan(
                    "device_settings",
                    mapOf(
                        "action" to "set_brightness",
                        "percent" to "30"
                    ),
                    "Brightness down",
                    "brightness read back near 30%"
                ),
                RoutineStepPlan(
                    "device_settings",
                    mapOf(
                        "action" to "toggle",
                        "kind" to "battery_saver",
                        "desired" to "on"
                    ),
                    "Battery Saver on (read-before-toggle)",
                    "saver switch read back on, or " +
                        "ALREADY_IN_DESIRED_STATE"
                ),
                RoutineStepPlan(
                    "system_action",
                    mapOf("action" to "flashlight_off"),
                    "Flashlight off",
                    "torch state callback off",
                    optional = true
                ),
                RoutineStepPlan(
                    "device_settings",
                    mapOf(
                        "action" to "toggle",
                        "kind" to "bluetooth",
                        "desired" to "off"
                    ),
                    "Bluetooth off",
                    "bluetooth switch read back off",
                    optional = true,
                    needsConfirmation = true
                ),
                RoutineStepPlan(
                    "device_settings",
                    mapOf(
                        "action" to "toggle",
                        "kind" to "wifi", "desired" to "off"
                    ),
                    "Wi-Fi off (cuts internet)",
                    "wifi switch read back off",
                    optional = true,
                    needsConfirmation = true
                )
            )
        )
    }

    fun routinePlan(
        rawId: String?,
        params: Map<String, String> = emptyMap()
    ): RoutinePlan? = parseRoutineId(rawId)?.let {
        routinePlan(it, params)
    }
}
