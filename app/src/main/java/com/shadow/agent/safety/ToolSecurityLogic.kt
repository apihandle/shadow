package com.shadow.agent.safety

import java.util.UUID

/**
 * Pure security state machines for the tool executor
 * (v1.5.22 audit fixes). No Android APIs: JVM unit-tested.
 *
 * The model can never confirm its own action. A
 * `confirmed=true` tool argument is honoured only when this
 * tracker can prove one of:
 *  1. the same call (same fingerprint) was previously
 *     returned as NEEDS_CONFIRMATION *and* a fresh user
 *     instruction arrived after that ask (the user answered),
 *     or
 *  2. the user's latest exact instruction, recorded in code
 *     via [ConfirmationTracker.noteUserInstruction], names
 *     this action and a distinctive argument of the call
 *     (one-time, short-lived), or
 *  3. code granted it for a real user tap on a confirmation
 *     UI ([ConfirmationTracker.grantFromUserTap]).
 * Anything else is stripped to `confirmed=false`, which makes
 * the executor return NEEDS_CONFIRMATION and show the
 * confirmation UI instead of executing.
 */
class ConfirmationTracker(
    private val ttlMs: Long = DEFAULT_TTL_MS
) {
    private data class Pending(
        val recordedAtMs: Long,
        var userTurnAtRecord: Long,
        var approvedByTap: Boolean = false
    )

    private val lock = Any()
    private val pending = mutableMapOf<String, Pending>()
    private var userTurnCount = 0L
    private var lastInstruction: String = ""
    private var lastInstructionAtMs = 0L
    private var lastInstructionTurn = 0L
    private val consumedInstructionTurns = mutableSetOf<Long>()

    /** Stable identity of a call, ignoring the confirmed flag. */
    fun fingerprint(
        toolName: String,
        args: Map<String, String>
    ): String {
        val body = args.entries
            .filter { it.key != "confirmed" }
            .sortedBy { it.key }
            .joinToString("&") { "${it.key}=${it.value.trim()}" }
        return "$toolName|$body"
    }

    /**
     * Records a real user instruction (typed text or a finished
     * voice transcript turn). This is the only event that makes
     * a previously-asked confirmation answerable.
     */
    fun noteUserInstruction(
        text: String,
        nowMs: Long,
        startedAtMs: Long = nowMs
    ) {
        synchronized(lock) {
            userTurnCount++
            lastInstruction = normalize(text)
            lastInstructionAtMs = nowMs
            lastInstructionTurn = userTurnCount
            // An instruction that STARTED before a pending
            // ask was recorded cannot be the answer to that
            // ask (its turn may only complete afterwards).
            for (entry in pending.values) {
                if (entry.recordedAtMs > startedAtMs &&
                    !entry.approvedByTap
                ) {
                    entry.userTurnAtRecord = userTurnCount
                }
            }
            pruneLocked(nowMs)
        }
    }

    /** The executor asked the user to confirm this exact call. */
    fun recordPending(fingerprint: String, nowMs: Long) {
        synchronized(lock) {
            pending[fingerprint] =
                Pending(nowMs, userTurnCount)
            pruneLocked(nowMs)
        }
    }

    /**
     * Real confirmation-UI tap (orb routine button, share
     * approve, overlay Approve): the next matching call may
     * carry confirmed=true exactly once.
     */
    fun grantFromUserTap(fingerprint: String, nowMs: Long) {
        synchronized(lock) {
            pending[fingerprint] = Pending(
                nowMs, userTurnCount, approvedByTap = true
            )
        }
    }

    /**
     * True (consuming the grant) only when [confirmedArg] is
     * backed by a pending ask the user has since answered, a
     * tap grant, or the exact-instruction path. A first-call
     * self-confirm with none of these returns false.
     */
    fun consumeIfLegitimate(
        toolName: String,
        args: Map<String, String>,
        confirmedArg: Boolean,
        nowMs: Long
    ): Boolean {
        if (!confirmedArg) return false
        val print = fingerprint(toolName, args)
        synchronized(lock) {
            pruneLocked(nowMs)
            val entry = pending[print]
            if (entry != null &&
                (entry.approvedByTap ||
                    userTurnCount > entry.userTurnAtRecord)
            ) {
                pending.remove(print)
                return true
            }
            if (exactInstructionMatchesLocked(
                    toolName, args, nowMs
                )
            ) {
                consumedInstructionTurns += lastInstructionTurn
                pending.remove(print)
                return true
            }
            return false
        }
    }

    fun clear() {
        synchronized(lock) {
            pending.clear()
            consumedInstructionTurns.clear()
        }
    }

    private fun pruneLocked(nowMs: Long) {
        val iterator = pending.entries.iterator()
        while (iterator.hasNext()) {
            if (nowMs - iterator.next().value.recordedAtMs >
                ttlMs
            ) {
                iterator.remove()
            }
        }
        if (consumedInstructionTurns.size > 64) {
            consumedInstructionTurns.clear()
        }
    }

    /**
     * Exact-user-instruction path: the latest user instruction
     * (<= [INSTRUCTION_TTL_MS] old, not already consumed for a
     * confirmed call) explicitly names this kind of action AND
     * a distinctive argument value of the call (recipient,
     * label, text...). Tools with no distinctive argument
     * (unlock_phone) need the action keyword alone; biometric
     * still gates those separately.
     */
    private fun exactInstructionMatchesLocked(
        toolName: String,
        args: Map<String, String>,
        nowMs: Long
    ): Boolean {
        if (lastInstruction.isBlank()) return false
        if (nowMs - lastInstructionAtMs > INSTRUCTION_TTL_MS) {
            return false
        }
        if (lastInstructionTurn in consumedInstructionTurns) {
            return false
        }
        val keywords = ACTION_KEYWORDS[toolName]
            ?: return false
        if (keywords.none { lastInstruction.contains(it) }) {
            return false
        }
        val distinctive = args.entries
            .filter { it.key !in NON_DISTINCTIVE_KEYS }
            .map { normalize(it.value) }
            .filter { it.length >= 3 }
        if (distinctive.isEmpty()) return true
        return distinctive.any { value ->
            lastInstruction.contains(value) ||
                value.split(' ').any { word ->
                    word.length >= 4 &&
                        lastInstruction.contains(word)
                }
        }
    }

    companion object {
        const val DEFAULT_TTL_MS = 5 * 60_000L
        const val INSTRUCTION_TTL_MS = 2 * 60_000L

        private val NON_DISTINCTIVE_KEYS = setOf(
            "confirmed", "index", "send", "action", "mode",
            "enable", "times", "amount", "direction"
        )

        /** Action words an exact instruction must contain. */
        private val ACTION_KEYWORDS: Map<String, List<String>> =
            mapOf(
                "unlock_phone" to listOf(
                    "unlock", "phone kholo", "lock kholo"
                ),
                "lock_phone" to listOf("lock"),
                "reply_notification" to listOf(
                    "reply", "jawab", "bhej"
                ),
                "submit_active_input" to listOf(
                    "send", "bhej", "post", "submit"
                ),
                "type_text" to listOf(
                    "send", "bhej", "type", "likh"
                ),
                "type_and_submit" to listOf(
                    "send", "bhej", "post", "submit"
                ),
                "tap_element" to listOf(
                    "tap", "dabao", "click", "press",
                    "pay", "checkout", "order", "delete",
                    "hatao", "send", "bhej", "allow"
                ),
                "long_press" to listOf(
                    "long press", "dabaye rakho", "delete",
                    "hatao"
                ),
                "scan_qr_code" to listOf(
                    "qr", "scan", "pay", "payment"
                ),
                "run_routine" to listOf("routine", "chalao"),
                "contacts_comms" to listOf(
                    "call", "phone karo", "bhej", "send",
                    "save", "delete", "hatao"
                ),
                "notification_control" to listOf(
                    "reply", "jawab", "dismiss", "hatao",
                    "share", "bhej"
                ),
                "social_control" to listOf(
                    "send", "bhej", "post", "like",
                    "comment", "share"
                ),
                "alarm_control" to listOf(
                    "alarm", "timer", "delete", "hatao",
                    "band"
                ),
                "everyday_control" to listOf(
                    "delete", "hatao", "share", "bhej",
                    "calendar", "file"
                ),
                "edit_text" to listOf(
                    "clear", "saaf", "cut", "hatao", "delete"
                ),
                "select_text" to listOf(
                    "cut", "hatao", "delete", "select"
                ),
                "browser_control" to listOf(
                    "close", "band", "form", "bhar"
                ),
                "device_settings" to listOf(
                    "setting", "on karo", "off karo",
                    "band", "chalu"
                ),
                "open_app" to listOf("kholo", "open", "chalao"),
                "open_app_and_wait" to listOf(
                    "kholo", "open", "chalao"
                )
            )

        fun normalize(text: String): String = text.lowercase()
            .replace(Regex("[^\\p{L}\\p{N} ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}

/**
 * Emergency-stop latch: once stopped, EVERY queued tool is
 * refused until the user resumes with a new instruction.
 * (The old code refused only the first tool, then cleared.)
 */
class EmergencyStopLatch {
    @Volatile
    private var stoppedAtMs = 0L

    fun stop(nowMs: Long) {
        stoppedAtMs = nowMs
    }

    fun resume() {
        stoppedAtMs = 0L
    }

    fun isStopped(): Boolean = stoppedAtMs != 0L

    fun stoppedAtMs(): Long = stoppedAtMs
}

/**
 * One-time in-process launch tokens for exported activities.
 * Internal callers (wake service, tile, shortcuts) mint a
 * token and pass it as an intent extra; a foreign app that
 * forges the same extras cannot mint one, so privileged
 * extras (wake-over-lock-screen, auto mic) are honoured only
 * with a fresh token.
 */
object InternalLaunchTokens {
    const val EXTRA_TOKEN = "com.shadow.agent.extra.INTERNAL_TOKEN"
    private const val TTL_MS = 30_000L
    private val lock = Any()
    private val tokens = mutableMapOf<String, Long>()

    fun mint(nowMs: Long = System.currentTimeMillis()): String {
        val token = UUID.randomUUID().toString()
        synchronized(lock) {
            pruneLocked(nowMs)
            tokens[token] = nowMs
        }
        return token
    }

    /** True once per minted token, within [TTL_MS]. */
    fun consume(
        token: String?,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (token.isNullOrBlank()) return false
        synchronized(lock) {
            pruneLocked(nowMs)
            return tokens.remove(token) != null
        }
    }

    private fun pruneLocked(nowMs: Long) {
        val iterator = tokens.entries.iterator()
        while (iterator.hasNext()) {
            if (nowMs - iterator.next().value > TTL_MS) {
                iterator.remove()
            }
        }
    }
}

/** Per-tool execution timeout: honest failure, never a hang. */
object ToolTimeoutLogic {
    private val LONG_TOOLS = setOf(
        "scroll_and_find", "open_app", "open_app_and_wait",
        "run_routine", "scan_qr_code", "see_screen",
        "extract_text_from_image", "unlock_phone",
        "lock_phone", "everyday_control", "browser_control"
    )

    fun timeoutMs(toolName: String): Long = when (toolName) {
        // Confirmation overlay may wait up to 60 s for a tap.
        "tap_element", "long_press", "element_action",
        "gesture", "global_action" -> 90_000L
        in LONG_TOOLS -> 60_000L
        else -> 30_000L
    }
}

/**
 * TOCTOU tap identity: after a long confirmation the element
 * that was approved must still be the element under the tap —
 * same package, same label, bounds centre within tolerance.
 * Anything else aborts instead of tapping stale coordinates.
 */
object TapIdentityLogic {
    data class Identity(
        val packageName: String,
        val label: String,
        val centerX: Int,
        val centerY: Int,
        val boundsLeft: Int,
        val boundsTop: Int,
        val boundsRight: Int,
        val boundsBottom: Int
    )

    const val CENTER_TOLERANCE_PX = 64

    fun stillSame(
        expected: Identity,
        freshPackageName: String,
        fresh: Identity
    ): Boolean {
        if (expected.packageName.isNotBlank() &&
            freshPackageName != expected.packageName
        ) {
            return false
        }
        val labelOk = if (expected.label.isBlank()) {
            // Icon-only: bounds must be (nearly) identical.
            kotlin.math.abs(
                fresh.boundsLeft - expected.boundsLeft
            ) <= CENTER_TOLERANCE_PX &&
                kotlin.math.abs(
                    fresh.boundsTop - expected.boundsTop
                ) <= CENTER_TOLERANCE_PX &&
                kotlin.math.abs(
                    fresh.boundsRight - expected.boundsRight
                ) <= CENTER_TOLERANCE_PX &&
                kotlin.math.abs(
                    fresh.boundsBottom - expected.boundsBottom
                ) <= CENTER_TOLERANCE_PX
        } else {
            fresh.label.equals(expected.label, ignoreCase = true)
        }
        if (!labelOk) return false
        return kotlin.math.abs(
            fresh.centerX - expected.centerX
        ) <= CENTER_TOLERANCE_PX &&
            kotlin.math.abs(
                fresh.centerY - expected.centerY
            ) <= CENTER_TOLERANCE_PX
    }
}

/**
 * API-key storage decision: encrypted stores only. When
 * neither the Keystore vault nor EncryptedSharedPreferences
 * is available the honest outcome is an error state — never
 * a silent plaintext fallback.
 */
object ApiKeyStorageLogic {
    enum class Decision { VAULT, ENCRYPTED_PREFS, UNAVAILABLE }

    fun decide(
        vaultAvailable: Boolean,
        encryptedPrefsAvailable: Boolean
    ): Decision = when {
        vaultAvailable -> Decision.VAULT
        encryptedPrefsAvailable -> Decision.ENCRYPTED_PREFS
        else -> Decision.UNAVAILABLE
    }

    const val UNAVAILABLE_MESSAGE =
        "Secure storage available nahi hai, isliye API key " +
            "save nahi hui (plaintext me kabhi save nahi " +
            "hoti). Phone restart karke dobara try karo."
}
