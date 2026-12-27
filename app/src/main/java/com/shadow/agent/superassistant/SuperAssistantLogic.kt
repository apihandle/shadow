package com.shadow.agent.superassistant

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Pure (no Android) logic for the super-assistant features: notification
 * redaction, clipboard guarding, routines, device-context formatting,
 * media-action validation and audio-ducking state.
 *
 * Everything here is unit-testable on the JVM and holds no state beyond
 * [DuckingTracker]. Sensitive values (OTP / 2FA codes, card numbers,
 * UPI ids, bank account numbers and balances, passwords) are replaced
 * with [REDACTED] and must never reach the model, logs or disk.
 */
object SuperAssistantLogic {

    const val REDACTED = "[REDACTED]"

    /** Hard cap for any persisted routine JSON payload. */
    const val MAX_ROUTINE_JSON_BYTES = 10 * 1024

    const val MAX_ROUTINE_STEPS = 20
    const val MAX_ROUTINES = 50

    // ------------------------------------------------------------------
    // Redaction
    // ------------------------------------------------------------------

    // "OTP is 482910", "verification code: 123456", "UPI PIN 4321", "CVV 123"
    private val labelledCode = Regex(
        """(?i)\b(otp|one[\s-]?time\s+(?:password|code|pin)|verification\s+code|""" +
            """2fa|two[\s-]?factor(?:\s+code)?|authentication\s+code|""" +
            """security\s+code|login\s+code|upi\s+pin|mpin|cvv|cvc|pin)\b""" +
            """([^\d\n]{0,30}?)(\d{3,8})\b"""
    )

    // "482910 is your OTP", "123456 - do not share this code"
    private val codeBeforeLabel = Regex(
        """\b(\d{4,8})\b(?=[^\n]{0,40}\b(?:otp|one[\s-]?time|verification|""" +
            """2fa|authentication|security\s+code|do\s+not\s+share)\b)""",
        RegexOption.IGNORE_CASE
    )

    // Grouped card numbers: 4111 1111 1111 1111 / 4111-1111-1111-1111
    private val groupedCard = Regex("""\b\d{4}(?:[\s-]\d{4}){2,4}\b""")

    // Bare long digit runs (card / account numbers), 13-19 digits.
    private val bareLongDigits = Regex("""\b\d{13,19}\b""")

    // Masked account/card tails: XX1234, **4321, xxxx9876
    private val maskedTail = Regex("""(?i)\b(?:x{2,}|\*{2,})\s?\d{3,6}\b""")

    // "a/c 12345678901", "account no. 99887766", "card ending 4321"
    private val labelledAccount = Regex(
        """(?i)\b(a/c|account(?:\s+(?:no\.?|number))?|acct\.?|""" +
            """card\s+ending(?:\s+in)?|ending\s+in)\b([^\d\n]{0,20}?)(\d{4,})\b"""
    )

    // UPI virtual payment addresses: name@okhdfcbank, 98xxxx@paytm, id@upi
    private val upiId = Regex(
        """(?i)\b[\w.\-]{2,}@(?:okhdfcbank|okicici|oksbi|okaxis|okbizaxis|""" +
            """paytm|ybl|upi|axl|ibl|sbi|hdfcbank|icici|axisbank|kotak|""" +
            """federal|idfcbank|barodampay|mahb|pnb|cnrb|unionbank)\b"""
    )

    // IFSC codes: HDFC0001234
    private val ifsc = Regex("""\b[A-Z]{4}0[A-Z0-9]{6}\b""")

    // Money amounts next to banking verbs: "debited Rs.1,250.00",
    // "available balance is INR 40,210", "credited ₹500"
    private val bankingAmount = Regex(
        """(?i)\b(debited|credited|balance|available\s+bal(?:ance)?|""" +
            """withdrawn|deposited)\b([^\d\n]{0,30}?)""" +
            """((?:rs\.?|inr|₹|\$)\s?[\d,]+(?:\.\d{1,2})?)"""
    )

    // Amount before the verb: "Rs.1,250.00 debited from your account"
    private val bankingAmountBeforeVerb = Regex(
        """(?i)((?:rs\.?|inr|₹|\$)\s?[\d,]+(?:\.\d{1,2})?)""" +
            """(?=[^\n]{0,30}\b(?:debited|credited|withdrawn|deposited)\b)"""
    )

    // "password is hunter2", "pwd: secret123"
    private val labelledPassword = Regex(
        """(?i)\b(password|passwd|pwd)\b(\s*(?:is|:|=)\s*)(\S+)"""
    )

    /**
     * Returns [text] with OTP/2FA codes, card and account numbers, UPI
     * ids, IFSC codes, banking amounts and passwords replaced by
     * [REDACTED]. Ordinary text (names, messages, amounts with no
     * banking context) is left untouched.
     */
    fun redactNotificationText(text: String): String {
        if (text.isEmpty()) return text
        var out = text
        out = labelledPassword.replace(out) { m ->
            "${m.groupValues[1]}${m.groupValues[2]}$REDACTED"
        }
        out = groupedCard.replace(out, REDACTED)
        out = bareLongDigits.replace(out, REDACTED)
        out = upiId.replace(out, REDACTED)
        out = ifsc.replace(out, REDACTED)
        out = labelledAccount.replace(out) { m ->
            "${m.groupValues[1]}${m.groupValues[2]}$REDACTED"
        }
        out = maskedTail.replace(out, REDACTED)
        out = bankingAmount.replace(out) { m ->
            "${m.groupValues[1]}${m.groupValues[2]}$REDACTED"
        }
        out = bankingAmountBeforeVerb.replace(out, REDACTED)
        out = labelledCode.replace(out) { m ->
            "${m.groupValues[1]}${m.groupValues[2]}$REDACTED"
        }
        out = codeBeforeLabel.replace(out, REDACTED)
        return out
    }

    private val sensitiveKeywords = listOf(
        "otp", "one-time", "one time password", "verification code",
        "2fa", "two-factor", "two factor", "authentication code",
        "security code", "cvv", "upi pin", "mpin", "password",
        "debited", "credited", "bank", "upi", "transaction",
        "account balance", "available balance", "card ending",
        "do not share", "login code"
    )

    private val sensitivePackageHints = listOf(
        "bank", "paytm", "phonepe", "googlepay", "gpay", "bhim",
        "upi", "wallet", "finance"
    )

    /**
     * True when a notification looks sensitive (OTP/2FA, banking, UPI,
     * card, password) and its content should be redacted or withheld.
     * Redaction is applied regardless; this lets callers go further
     * (e.g. summarise as "a banking alert" without any body text).
     */
    fun isSensitiveNotification(
        title: String,
        text: String,
        packageName: String = ""
    ): Boolean {
        val haystack = "$title $text".lowercase()
        if (sensitiveKeywords.any { haystack.contains(it) }) return true
        val pkg = packageName.lowercase()
        if (sensitivePackageHints.any { pkg.contains(it) }) return true
        return redactNotificationText("$title $text") != "$title $text"
    }

    // ------------------------------------------------------------------
    // Clipboard guard
    // ------------------------------------------------------------------

    private val bareCode = Regex("""^\d{4,8}$""")
    private val barePin = Regex("""^\d{4,6}$""")

    /**
     * Returns a human-readable reason when clipboard [text] must not be
     * read aloud / sent to the model, or null when it is safe to use.
     * Blocks OTP/2FA codes, card numbers, UPI ids/PINs and passwords.
     */
    fun clipboardGuard(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return "Clipboard is empty."
        if (labelledPassword.containsMatchIn(trimmed)) {
            return "Clipboard appears to contain a password."
        }
        if (groupedCard.containsMatchIn(trimmed) ||
            bareLongDigits.containsMatchIn(trimmed)
        ) {
            return "Clipboard appears to contain a card or account number."
        }
        if (upiId.containsMatchIn(trimmed)) {
            return "Clipboard appears to contain a UPI id."
        }
        if (labelledCode.containsMatchIn(trimmed) ||
            codeBeforeLabel.containsMatchIn(trimmed)
        ) {
            return "Clipboard appears to contain an OTP or verification code."
        }
        if (bareCode.matches(trimmed)) {
            return if (barePin.matches(trimmed)) {
                "Clipboard is just a short number that could be a PIN or OTP."
            } else {
                "Clipboard is just a number that could be an OTP."
            }
        }
        if (isSensitiveNotification("", trimmed)) {
            return "Clipboard appears to contain sensitive banking or " +
                "authentication information."
        }
        return null
    }

    // ------------------------------------------------------------------
    // Routines
    // ------------------------------------------------------------------

    /**
     * One routine step: a tool name plus its arguments as a single
     * string (e.g. `tool="set_timer"`, `args="seconds=1500;label=Study"`).
     * The parent integration parses [args] into the tool's parameters.
     */
    data class RoutineStep(val tool: String, val args: String = "")

    data class Routine(
        val id: String,
        val name: String,
        val steps: List<RoutineStep>,
        val builtin: Boolean = false
    )

    /**
     * Built-in routines. Tool names match existing Nova tools where one
     * exists (`system_action`, `set_timer`, `set_alarm`); the rest are
     * the super-assistant tools the parent integration exposes
     * (`get_device_context`, `get_unread_notifications`, `media_control`).
     */
    fun builtInRoutines(): List<Routine> = listOf(
        Routine(
            id = "study_time",
            name = "Study Time",
            steps = listOf(
                RoutineStep("system_action", "action=volume_down"),
                RoutineStep("set_timer", "seconds=1500;label=Study Time"),
                RoutineStep("get_device_context", "")
            ),
            builtin = true
        ),
        Routine(
            id = "good_night",
            name = "Good Night",
            steps = listOf(
                RoutineStep("media_control", "action=pause"),
                RoutineStep("system_action", "action=mute"),
                RoutineStep("set_alarm", "hour=6;minute=0;label=Wake up")
            ),
            builtin = true
        ),
        Routine(
            id = "morning_brief",
            name = "Morning Brief",
            steps = listOf(
                RoutineStep("get_device_context", ""),
                RoutineStep("get_unread_notifications", "limit=10")
            ),
            builtin = true
        )
    )

    /** Normalises a routine name into a stable id (`"Study Time"` -> `study_time`). */
    fun routineIdForName(name: String): String =
        name.trim().lowercase()
            .replace(Regex("""[^a-z0-9]+"""), "_")
            .trim('_')
            .ifEmpty { "routine" }

    private fun routineToJson(routine: Routine): JsonObject =
        buildJsonObject {
            put("id", routine.id)
            put("name", routine.name)
            put("builtin", routine.builtin)
            putJsonArray("steps") {
                routine.steps.take(MAX_ROUTINE_STEPS).forEach { step ->
                    add(
                        buildJsonObject {
                            put("tool", step.tool)
                            put("args", step.args)
                        }
                    )
                }
            }
        }

    private fun routineFromJson(obj: JsonObject): Routine? {
        val name = obj["name"]?.jsonPrimitive?.contentOrNull
            ?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val id = obj["id"]?.jsonPrimitive?.contentOrNull
            ?.trim()?.takeIf { it.isNotEmpty() } ?: routineIdForName(name)
        val builtin = obj["builtin"]?.jsonPrimitive?.contentOrNull
            ?.toBooleanStrictOrNull() ?: false
        val stepsArray = runCatching { obj["steps"]?.jsonArray }
            .getOrNull() ?: JsonArray(emptyList())
        val steps = stepsArray.mapNotNull { element ->
            val stepObj = runCatching { element.jsonObject }.getOrNull()
                ?: return@mapNotNull null
            val tool = stepObj["tool"]?.jsonPrimitive?.contentOrNull
                ?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val args = stepObj["args"]?.jsonPrimitive?.contentOrNull ?: ""
            RoutineStep(tool = tool, args = args)
        }.take(MAX_ROUTINE_STEPS)
        return Routine(id = id, name = name, steps = steps, builtin = builtin)
    }

    private fun utf8Size(text: String): Int =
        text.toByteArray(Charsets.UTF_8).size

    /**
     * Encodes one routine, or returns null when the JSON would exceed
     * [MAX_ROUTINE_JSON_BYTES].
     */
    fun encodeRoutine(routine: Routine): String? {
        val json = routineToJson(routine).toString()
        return json.takeIf { utf8Size(it) < MAX_ROUTINE_JSON_BYTES }
    }

    /** Decodes one routine; null on malformed or oversized input. */
    fun decodeRoutine(json: String): Routine? {
        if (utf8Size(json) >= MAX_ROUTINE_JSON_BYTES) return null
        val obj = runCatching {
            Json.parseToJsonElement(json).jsonObject
        }.getOrNull() ?: return null
        return routineFromJson(obj)
    }

    /**
     * Encodes a routine list, or returns null when the JSON would
     * exceed [MAX_ROUTINE_JSON_BYTES] (callers must not persist then).
     */
    fun encodeRoutines(routines: List<Routine>): String? {
        val json = buildJsonArray {
            routines.take(MAX_ROUTINES).forEach { add(routineToJson(it)) }
        }.toString()
        return json.takeIf { utf8Size(it) < MAX_ROUTINE_JSON_BYTES }
    }

    /** Decodes a routine list; empty on malformed or oversized input. */
    fun decodeRoutines(json: String): List<Routine> {
        if (json.isBlank() || utf8Size(json) >= MAX_ROUTINE_JSON_BYTES) {
            return emptyList()
        }
        val array = runCatching {
            Json.parseToJsonElement(json).jsonArray
        }.getOrNull() ?: return emptyList()
        return array.mapNotNull { element ->
            runCatching { element.jsonObject }.getOrNull()
                ?.let { routineFromJson(it) }
        }.take(MAX_ROUTINES)
    }

    // ------------------------------------------------------------------
    // Device context
    // ------------------------------------------------------------------

    /**
     * Snapshot of device state. [batteryPercent] is null when unknown,
     * [connectivity] is a short label such as `"wifi (online)"`,
     * `"mobile data (online)"` or `"offline"`, and [foregroundPackage]
     * is null when the foreground app cannot be determined.
     */
    data class DeviceContext(
        val batteryPercent: Int?,
        val charging: Boolean,
        val connectivity: String,
        val foregroundPackage: String?
    )

    /** One-line, model-friendly rendering of a [DeviceContext]. */
    fun formatDeviceContext(context: DeviceContext): String {
        val battery = context.batteryPercent?.let { percent ->
            val clamped = percent.coerceIn(0, 100)
            if (context.charging) {
                "Battery $clamped% (charging)"
            } else {
                "Battery $clamped%"
            }
        } ?: "Battery unknown"
        val connectivity = context.connectivity.trim()
            .ifEmpty { "unknown" }
        val foreground = context.foregroundPackage?.trim()
            ?.takeIf { it.isNotEmpty() } ?: "unknown"
        return "$battery. Connection: $connectivity. " +
            "Foreground app: $foreground."
    }

    // ------------------------------------------------------------------
    // Media actions
    // ------------------------------------------------------------------

    enum class MediaAction {
        PLAY, PAUSE, NEXT, PREVIOUS, SEEK_FORWARD_30
    }

    data class MediaValidation(
        val action: MediaAction?,
        val error: String?
    ) {
        val valid: Boolean get() = action != null
    }

    private val mediaAliases: Map<String, MediaAction> = mapOf(
        "play" to MediaAction.PLAY,
        "resume" to MediaAction.PLAY,
        "pause" to MediaAction.PAUSE,
        "stop" to MediaAction.PAUSE,
        "next" to MediaAction.NEXT,
        "skip" to MediaAction.NEXT,
        "skip_next" to MediaAction.NEXT,
        "previous" to MediaAction.PREVIOUS,
        "prev" to MediaAction.PREVIOUS,
        "skip_previous" to MediaAction.PREVIOUS,
        "back" to MediaAction.PREVIOUS,
        "seek_forward" to MediaAction.SEEK_FORWARD_30,
        "seek_forward_30" to MediaAction.SEEK_FORWARD_30,
        "seek+30" to MediaAction.SEEK_FORWARD_30,
        "forward_30" to MediaAction.SEEK_FORWARD_30,
        "fast_forward" to MediaAction.SEEK_FORWARD_30
    )

    /** Parses a raw media action string, or null when unrecognised. */
    fun parseMediaAction(raw: String?): MediaAction? {
        val key = raw?.trim()?.lowercase()
            ?.replace(' ', '_')?.replace('-', '_')
            ?: return null
        return mediaAliases[key]
    }

    /** Validates a raw media action, with a model-friendly error. */
    fun validateMediaAction(raw: String?): MediaValidation {
        val action = parseMediaAction(raw)
        return if (action != null) {
            MediaValidation(action = action, error = null)
        } else {
            MediaValidation(
                action = null,
                error = "Unknown media action '${raw.orEmpty()}'. Use: " +
                    "play, pause, next, previous, seek_forward_30."
            )
        }
    }

    // ------------------------------------------------------------------
    // Audio ducking state
    // ------------------------------------------------------------------

    /**
     * Pure, idempotent tracker for audio-focus ducking. [acquire]
     * returns true only on the not-ducked -> ducked transition (the
     * caller should request focus then); [release] returns true only
     * on the ducked -> not-ducked transition (the caller should
     * abandon focus then). Repeated calls are no-ops returning false,
     * so acquire/release pairs are safe in `finally` blocks.
     */
    class DuckingTracker {
        var isDucked: Boolean = false
            private set

        @Synchronized
        fun acquire(): Boolean {
            if (isDucked) return false
            isDucked = true
            return true
        }

        @Synchronized
        fun release(): Boolean {
            if (!isDucked) return false
            isDucked = false
            return true
        }

        /** Forces the not-ducked state (e.g. focus lost permanently). */
        @Synchronized
        fun reset() {
            isDucked = false
        }
    }
}
