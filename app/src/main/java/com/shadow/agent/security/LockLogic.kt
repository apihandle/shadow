package com.shadow.agent.security

/**
 * Pure phone lock/unlock logic (v1.5.19): credential
 * validation, 3x3 pattern encode/decode with Android's
 * intermediate-dot insertion, voice phrase matching, the
 * unlock attempt limiter, the change/clear gate decision and
 * lock-screen geometry. No Android APIs, no credential ever
 * leaves this layer except into the encrypted store / the
 * local unlock gesture — never to a log, the LLM, the Brain
 * or any backend.
 */
enum class LockCredentialType { PIN, PATTERN }

object LockCredentialLogic {

    const val MIN_PIN_LENGTH = 4
    const val MAX_PIN_LENGTH = 8

    /** Android itself requires at least 4 pattern dots. */
    const val MIN_PATTERN_POINTS = 4
    const val PATTERN_GRID = 3
    const val PATTERN_DOTS = PATTERN_GRID * PATTERN_GRID

    /** PIN is 4-8 digits, digits only. */
    fun isValidPin(pin: String): Boolean =
        pin.length in MIN_PIN_LENGTH..MAX_PIN_LENGTH &&
            pin.all { it.isDigit() }

    /** User-facing PIN problem, or null when valid. */
    fun pinError(pin: String): String? = when {
        pin.isEmpty() -> "PIN khaali hai"
        !pin.all { it.isDigit() } -> "PIN me sirf digits (0-9) chalenge"
        pin.length < MIN_PIN_LENGTH ->
            "PIN kam se kam $MIN_PIN_LENGTH digits ka ho"
        pin.length > MAX_PIN_LENGTH ->
            "PIN zyada se zyada $MAX_PIN_LENGTH digits ka ho"
        else -> null
    }

    /**
     * Normalize a drawn pattern the way Android LockPatternView
     * does: dots are 0-8 row-major; jumping over an unvisited
     * intermediate dot (0->2, 0->8, 2->6, ...) inserts it;
     * revisiting a dot is ignored; consecutive duplicates
     * collapse. Returns null for any out-of-grid dot.
     */
    fun normalizePattern(points: List<Int>): List<Int>? {
        val out = mutableListOf<Int>()
        for (point in points) {
            if (point !in 0 until PATTERN_DOTS) return null
            if (out.lastOrNull() == point) continue
            val last = out.lastOrNull()
            if (last != null) {
                intermediateDot(last, point)?.let { mid ->
                    if (mid !in out) out += mid
                }
            }
            if (point !in out) out += point
        }
        return out
    }

    /** The dot exactly between [a] and [b], or null. */
    fun intermediateDot(a: Int, b: Int): Int? {
        if (a !in 0 until PATTERN_DOTS ||
            b !in 0 until PATTERN_DOTS
        ) {
            return null
        }
        val ax = a % PATTERN_GRID
        val ay = a / PATTERN_GRID
        val bx = b % PATTERN_GRID
        val by = b / PATTERN_GRID
        val dx = bx - ax
        val dy = by - ay
        // Only a straight 2-step (row, column or diagonal)
        // passes over a centre dot; knight moves do not.
        val straight = (dx == 0 || dy == 0 ||
            kotlin.math.abs(dx) == kotlin.math.abs(dy)) &&
            (kotlin.math.abs(dx) == 2 || kotlin.math.abs(dy) == 2)
        if (!straight) return null
        return (ay + dy / 2) * PATTERN_GRID + (ax + dx / 2)
    }

    fun isValidPattern(points: List<Int>): Boolean {
        val normalized = normalizePattern(points) ?: return false
        return normalized.size >= MIN_PATTERN_POINTS
    }

    /** User-facing pattern problem, or null when valid. */
    fun patternError(points: List<Int>): String? = when {
        points.any { it !in 0 until PATTERN_DOTS } ->
            "Pattern ke dots 3x3 grid ke andar hon"
        (normalizePattern(points)?.size ?: 0) <
            MIN_PATTERN_POINTS ->
            "Pattern kam se kam $MIN_PATTERN_POINTS dots ka ho"
        else -> null
    }

    /** "0-1-2-5" storage encoding of the normalized pattern. */
    fun encodePattern(points: List<Int>): String? {
        val normalized = normalizePattern(points) ?: return null
        if (normalized.size < MIN_PATTERN_POINTS) return null
        return normalized.joinToString("-")
    }

    /** Decode + re-validate a stored pattern; null when corrupt. */
    fun decodePattern(encoded: String): List<Int>? {
        if (encoded.isBlank()) return null
        val points = encoded.split("-").map {
            it.trim().toIntOrNull() ?: return null
        }
        val normalized = normalizePattern(points) ?: return null
        return normalized.takeIf {
            it.size >= MIN_PATTERN_POINTS
        }
    }

    fun isValidCredential(
        type: LockCredentialType,
        value: String
    ): Boolean = when (type) {
        LockCredentialType.PIN -> isValidPin(value)
        LockCredentialType.PATTERN -> decodePattern(value) != null
    }
}

/**
 * Conservative voice phrases for lock/unlock. Whole-utterance
 * exact match (optional leading "hey nova"/"nova", optional
 * trailing "please"/"karo" is NOT stripped — "lock karo" is
 * its own listed phrase). Anything longer is conversation.
 */
object LockCommandLogic {

    val LOCK_PHRASES: List<String> = listOf(
        "phone lock karo",
        "lock karo",
        "screen lock karo",
        "phone lock kar do",
        "lock kar do",
        "lock the phone",
        "lock phone",
        "lock my phone",
        "lock screen"
    )

    val UNLOCK_PHRASES: List<String> = listOf(
        "phone unlock karo",
        "unlock karo",
        "screen unlock karo",
        "phone unlock kar do",
        "unlock kar do",
        "unlock the phone",
        "unlock phone",
        "unlock my phone",
        "unlock screen"
    )

    fun normalize(raw: String): String = raw.lowercase()
        .replace(Regex("[^a-z0-9 ]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun stripAddressing(raw: String): String {
        var text = normalize(raw)
        for (prefix in listOf("hey nova ", "nova ")) {
            if (text.startsWith(prefix)) {
                text = text.removePrefix(prefix)
                break
            }
        }
        if (text.endsWith(" please")) {
            text = text.removeSuffix(" please").trim()
        }
        return text
    }

    fun isLockCommand(raw: String): Boolean =
        stripAddressing(raw) in LOCK_PHRASES

    fun isUnlockCommand(raw: String): Boolean =
        stripAddressing(raw) in UNLOCK_PHRASES
}

/**
 * Unlock attempt limiter (Zero-Harm): a wrong pattern/PIN
 * counts toward the OS lockout, so Nova makes ONE attempt per
 * command, then refuses further attempts for a cooldown, and
 * caps failures per hour. State is persisted (timestamps and
 * counts only, never the credential) by the store.
 */
object UnlockAttemptLimiter {

    /** Minimum gap after a failed attempt. */
    const val FAILURE_COOLDOWN_MS = 60_000L

    /** Minimum gap after any attempt (success included). */
    const val MIN_INTERVAL_MS = 5_000L

    const val MAX_FAILURES_PER_WINDOW = 3
    const val WINDOW_MS = 3_600_000L

    data class State(
        val lastAttemptMs: Long = 0L,
        val lastFailureMs: Long = 0L,
        val failuresInWindow: Int = 0,
        val windowStartMs: Long = 0L
    )

    sealed interface Decision {
        data object Allowed : Decision
        data class Wait(val waitMs: Long, val reason: String) :
            Decision
    }

    fun decision(state: State, nowMs: Long): Decision {
        val inWindow = state.windowStartMs > 0 &&
            nowMs - state.windowStartMs < WINDOW_MS
        if (inWindow &&
            state.failuresInWindow >= MAX_FAILURES_PER_WINDOW
        ) {
            return Decision.Wait(
                waitMs = WINDOW_MS - (nowMs - state.windowStartMs),
                reason = "Bahut saare galat unlock attempts ho gaye; " +
                    "phone khud unlock karo"
            )
        }
        if (state.lastFailureMs > 0 &&
            nowMs - state.lastFailureMs < FAILURE_COOLDOWN_MS
        ) {
            return Decision.Wait(
                waitMs = FAILURE_COOLDOWN_MS -
                    (nowMs - state.lastFailureMs),
                reason = "Pichhla unlock fail hua tha; thoda ruk kar " +
                    "dobara bolo"
            )
        }
        if (state.lastAttemptMs > 0 &&
            nowMs - state.lastAttemptMs < MIN_INTERVAL_MS
        ) {
            return Decision.Wait(
                waitMs = MIN_INTERVAL_MS -
                    (nowMs - state.lastAttemptMs),
                reason = "Unlock abhi try hua tha; thoda ruk kar bolo"
            )
        }
        return Decision.Allowed
    }

    fun recordAttempt(state: State, nowMs: Long): State =
        state.copy(lastAttemptMs = nowMs)

    fun recordFailure(state: State, nowMs: Long): State {
        val windowAlive = state.windowStartMs > 0 &&
            nowMs - state.windowStartMs < WINDOW_MS
        return state.copy(
            lastAttemptMs = nowMs,
            lastFailureMs = nowMs,
            failuresInWindow = if (windowAlive) {
                state.failuresInWindow + 1
            } else {
                1
            },
            windowStartMs = if (windowAlive) {
                state.windowStartMs
            } else {
                nowMs
            }
        )
    }

    fun recordSuccess(state: State, nowMs: Long): State =
        State(lastAttemptMs = nowMs)
}

/** What must happen before the stored credential may change. */
enum class CredentialGate {
    /** Nothing stored yet: first set needs no gate. */
    FIRST_SET_ALLOWED,

    /** BiometricPrompt (or device credential) must succeed. */
    BIOMETRIC,

    /** No biometric available: re-enter the current credential. */
    REENTER_CURRENT
}

object CredentialGateLogic {
    fun gateFor(
        hasCredential: Boolean,
        biometricAvailable: Boolean
    ): CredentialGate = when {
        !hasCredential -> CredentialGate.FIRST_SET_ALLOWED
        biometricAvailable -> CredentialGate.BIOMETRIC
        else -> CredentialGate.REENTER_CURRENT
    }
}

/** Honest lock/unlock outcome; message never carries a credential. */
enum class LockStatus {
    LOCKED_VERIFIED,
    ALREADY_LOCKED,
    UNLOCKED_VERIFIED,
    ALREADY_UNLOCKED,
    NO_CREDENTIAL,
    ACCESSIBILITY_OFF,
    BLOCKED_BY_OS_SECURITY,
    RATE_LIMITED,
    OWNER_AUTH_REQUIRED,
    UNSUPPORTED_API,
    FAILED_NO_EFFECT
}

data class LockResult(
    val status: LockStatus,
    val message: String
) {
    val verified: Boolean
        get() = status == LockStatus.LOCKED_VERIFIED ||
            status == LockStatus.UNLOCKED_VERIFIED ||
            status == LockStatus.ALREADY_LOCKED ||
            status == LockStatus.ALREADY_UNLOCKED
}

/** Lock-screen geometry, pure and unit-tested. */
object LockGeometry {

    /**
     * 3x3 pattern dot centres inside [left,top,right,bottom]
     * (the pattern view bounds when the OEM exposes them).
     * Dots sit at 1/6, 3/6, 5/6 of the box, as LockPatternView
     * lays them out.
     */
    fun patternCentersInBounds(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ): List<Pair<Float, Float>> {
        val w = right - left
        val h = bottom - top
        return (0 until LockCredentialLogic.PATTERN_DOTS).map { i ->
            val col = i % LockCredentialLogic.PATTERN_GRID
            val row = i / LockCredentialLogic.PATTERN_GRID
            (left + w * (col * 2 + 1) / 6f) to
                (top + h * (row * 2 + 1) / 6f)
        }
    }

    /**
     * Fallback when the pattern view is not exposed: a centred
     * square, side = min(72% width, 42% height), centred at
     * 58% of the height — where stock/OEM pattern locks sit.
     * Best-effort only; verification decides success honestly.
     */
    fun defaultPatternCenters(
        screenWidth: Int,
        screenHeight: Int
    ): List<Pair<Float, Float>> {
        val side = minOf(screenWidth * 0.72f, screenHeight * 0.42f)
        val left = (screenWidth - side) / 2f
        val top = screenHeight * 0.58f - side / 2f
        return patternCentersInBounds(
            left, top, left + side, top + side
        )
    }

    /** Swipe-up to reveal the PIN/pattern prompt. */
    fun swipeUpPoints(
        screenWidth: Int,
        screenHeight: Int
    ): Pair<Pair<Float, Float>, Pair<Float, Float>> =
        (screenWidth / 2f to screenHeight * 0.85f) to
            (screenWidth / 2f to screenHeight * 0.35f)
}
