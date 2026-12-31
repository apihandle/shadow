package com.shadow.agent

import com.shadow.agent.brain.BrainLogic
import com.shadow.agent.safety.AgentActionType
import com.shadow.agent.safety.ApiKeyStorageLogic
import com.shadow.agent.safety.ConfirmationTracker
import com.shadow.agent.safety.EmergencyStopLatch
import com.shadow.agent.safety.InternalLaunchTokens
import com.shadow.agent.safety.PlannedAction
import com.shadow.agent.safety.RiskLevel
import com.shadow.agent.safety.SafetyGate
import com.shadow.agent.safety.TapIdentityLogic
import com.shadow.agent.safety.ToolTimeoutLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.22 security audit fixes: confirmation provenance,
 * emergency latch, payment hard stop, launch tokens,
 * TOCTOU identity, API-key storage decision, Brain privacy.
 */
class SecurityAuditV1522Test {

    // ---- #2 confirmation is never model-supplied alone ----

    @Test
    fun `first call self confirm is not legitimate`() {
        val tracker = ConfirmationTracker()
        assertFalse(
            tracker.consumeIfLegitimate(
                "reply_notification",
                mapOf("text" to "hello", "confirmed" to "true"),
                confirmedArg = true,
                nowMs = 1_000L
            )
        )
    }

    @Test
    fun `pending ask plus fresh user answer is legitimate once`() {
        val tracker = ConfirmationTracker()
        val args = mapOf("text" to "hello")
        tracker.recordPending(
            tracker.fingerprint("reply_notification", args),
            nowMs = 1_000L
        )
        // Model retrying in the same turn: still not legitimate.
        assertFalse(
            tracker.consumeIfLegitimate(
                "reply_notification", args, true, 2_000L
            )
        )
        tracker.noteUserInstruction("haan bhej do", 3_000L)
        assertTrue(
            tracker.consumeIfLegitimate(
                "reply_notification", args, true, 4_000L
            )
        )
        // One-time: a second confirmed call needs a new ask.
        assertFalse(
            tracker.consumeIfLegitimate(
                "reply_notification", args, true, 5_000L
            )
        )
    }

    @Test
    fun `instruction that started before ask is not its answer`() {
        val tracker = ConfirmationTracker()
        val args = mapOf("text" to "hello")
        tracker.recordPending(
            tracker.fingerprint("reply_notification", args),
            nowMs = 5_000L
        )
        // Original instruction turn completes after the ask.
        tracker.noteUserInstruction(
            "reply bhejo", nowMs = 6_000L, startedAtMs = 1_000L
        )
        assertFalse(
            tracker.consumeIfLegitimate(
                "reply_notification", args, true, 7_000L
            )
        )
        tracker.noteUserInstruction("haan", 8_000L)
        assertTrue(
            tracker.consumeIfLegitimate(
                "reply_notification", args, true, 9_000L
            )
        )
    }

    @Test
    fun `pending ask for different args does not transfer`() {
        val tracker = ConfirmationTracker()
        tracker.recordPending(
            tracker.fingerprint(
                "reply_notification", mapOf("text" to "hello")
            ),
            nowMs = 1_000L
        )
        tracker.noteUserInstruction("haan", 2_000L)
        assertFalse(
            tracker.consumeIfLegitimate(
                "reply_notification",
                mapOf("text" to "different"),
                true,
                3_000L
            )
        )
    }

    @Test
    fun `exact user instruction grants matching call once`() {
        val tracker = ConfirmationTracker()
        tracker.noteUserInstruction(
            "Rahul ko reply bhej do hello", 1_000L
        )
        assertTrue(
            tracker.consumeIfLegitimate(
                "reply_notification",
                mapOf("text" to "hello"),
                true,
                2_000L
            )
        )
        assertFalse(
            tracker.consumeIfLegitimate(
                "reply_notification",
                mapOf("text" to "hello"),
                true,
                3_000L
            )
        )
    }

    @Test
    fun `exact instruction without distinctive arg does not grant`() {
        val tracker = ConfirmationTracker()
        tracker.noteUserInstruction("reply bhej do", 1_000L)
        assertFalse(
            tracker.consumeIfLegitimate(
                "reply_notification",
                mapOf("text" to "secret meeting notes"),
                true,
                2_000L
            )
        )
    }

    @Test
    fun `user tap grant is legitimate once`() {
        val tracker = ConfirmationTracker()
        val args = mapOf("name" to "morning")
        tracker.grantFromUserTap(
            tracker.fingerprint("run_routine", args), 1_000L
        )
        assertTrue(
            tracker.consumeIfLegitimate(
                "run_routine", args, true, 2_000L
            )
        )
        assertFalse(
            tracker.consumeIfLegitimate(
                "run_routine", args, true, 3_000L
            )
        )
    }

    @Test
    fun `unlock exact instruction matches but phrase alone in model call does not`() {
        val tracker = ConfirmationTracker()
        assertFalse(
            tracker.consumeIfLegitimate(
                "unlock_phone", emptyMap(), true, 1_000L
            )
        )
        tracker.noteUserInstruction("phone unlock karo", 2_000L)
        assertTrue(
            tracker.consumeIfLegitimate(
                "unlock_phone", emptyMap(), true, 3_000L
            )
        )
    }

    // ---- #11 emergency stop latch ----

    @Test
    fun `emergency latch blocks until resume`() {
        val latch = EmergencyStopLatch()
        assertFalse(latch.isStopped())
        latch.stop(1_000L)
        assertTrue(latch.isStopped())
        // Still stopped for the second, third... queued tool.
        assertTrue(latch.isStopped())
        assertTrue(latch.isStopped())
        latch.resume()
        assertFalse(latch.isStopped())
    }

    // ---- #13 per-tool timeout ----

    @Test
    fun `every tool has a bounded timeout`() {
        for (tool in listOf(
            "tap_element", "unlock_phone", "run_routine",
            "get_screen_elements", "web_search"
        )) {
            val timeout = ToolTimeoutLogic.timeoutMs(tool)
            assertTrue(tool, timeout in 1_000L..120_000L)
        }
    }

    // ---- #3 payment package hard stop in evaluate ----

    @Test
    fun `tap inside payment app is blocked not safe`() {
        val gate = SafetyGate()
        val verdict = gate.evaluate(
            action = PlannedAction(
                AgentActionType.TAP, text = "Balance"
            ),
            target = null,
            packageName = "net.one97.paytm",
            screenText = "Balance History"
        )
        assertEquals(RiskLevel.BLOCKED, verdict.level)
    }

    @Test
    fun `type and scroll inside bank app are blocked`() {
        val gate = SafetyGate()
        for (type in listOf(
            AgentActionType.TYPE,
            AgentActionType.SCROLL,
            AgentActionType.LONG_PRESS,
            AgentActionType.SWIPE
        )) {
            assertEquals(
                type.name,
                RiskLevel.BLOCKED,
                gate.evaluate(
                    PlannedAction(type, text = "search"),
                    null,
                    "com.example.bankapp"
                ).level
            )
        }
    }

    @Test
    fun `leaving payment app stays allowed`() {
        val gate = SafetyGate()
        assertEquals(
            RiskLevel.SAFE,
            gate.evaluate(
                PlannedAction(AgentActionType.BACK),
                null,
                "net.one97.paytm"
            ).level
        )
        assertEquals(
            RiskLevel.SAFE,
            gate.evaluate(
                PlannedAction(AgentActionType.HOME),
                null,
                "net.one97.paytm"
            ).level
        )
    }

    @Test
    fun `typing inside payment app hard blocked`() {
        val gate = SafetyGate()
        assertTrue(
            gate.typeBlockReason(
                packageName = "com.phonepe.app",
                targetLabel = "Search",
                targetIsPassword = false
            ) != null
        )
    }

    // ---- #4 internal launch tokens ----

    @Test
    fun `launch token works once and forged token never`() {
        val token = InternalLaunchTokens.mint(nowMs = 1_000L)
        assertFalse(
            InternalLaunchTokens.consume("forged", 1_500L)
        )
        assertTrue(
            InternalLaunchTokens.consume(token, 2_000L)
        )
        assertFalse(
            InternalLaunchTokens.consume(token, 2_500L)
        )
        assertFalse(InternalLaunchTokens.consume(null, 2_500L))
    }

    @Test
    fun `launch token expires`() {
        val token = InternalLaunchTokens.mint(nowMs = 1_000L)
        assertFalse(
            InternalLaunchTokens.consume(token, 1_000L + 60_000L)
        )
    }

    // ---- #19 TOCTOU tap identity ----

    private fun identity(
        pkg: String = "com.example.app",
        label: String = "Delete",
        cx: Int = 100,
        cy: Int = 200
    ) = TapIdentityLogic.Identity(
        packageName = pkg,
        label = label,
        centerX = cx,
        centerY = cy,
        boundsLeft = cx - 50,
        boundsTop = cy - 20,
        boundsRight = cx + 50,
        boundsBottom = cy + 20
    )

    @Test
    fun `same element after confirmation still matches`() {
        assertTrue(
            TapIdentityLogic.stillSame(
                identity(), "com.example.app", identity()
            )
        )
    }

    @Test
    fun `changed package label or position aborts tap`() {
        assertFalse(
            TapIdentityLogic.stillSame(
                identity(), "com.other.app", identity()
            )
        )
        assertFalse(
            TapIdentityLogic.stillSame(
                identity(),
                "com.example.app",
                identity(label = "Pay now")
            )
        )
        assertFalse(
            TapIdentityLogic.stillSame(
                identity(),
                "com.example.app",
                identity(cx = 900, cy = 900)
            )
        )
    }

    // ---- #22 API key storage never plaintext ----

    @Test
    fun `api key storage decision has no plaintext outcome`() {
        assertEquals(
            ApiKeyStorageLogic.Decision.VAULT,
            ApiKeyStorageLogic.decide(
                vaultAvailable = true,
                encryptedPrefsAvailable = false
            )
        )
        assertEquals(
            ApiKeyStorageLogic.Decision.ENCRYPTED_PREFS,
            ApiKeyStorageLogic.decide(
                vaultAvailable = false,
                encryptedPrefsAvailable = true
            )
        )
        assertEquals(
            ApiKeyStorageLogic.Decision.UNAVAILABLE,
            ApiKeyStorageLogic.decide(
                vaultAvailable = false,
                encryptedPrefsAvailable = false
            )
        )
    }

    // ---- #23 Brain privacy filter ----

    @Test
    fun `brain refuses labelled codes and pattern sequences`() {
        for (secret in listOf(
            "gate code is 4821",
            "pattern 0-1-2-5-8 hai",
            "mera pattern 1.2.5.8 hai",
            "door code 9911",
            "code four eight two one hai",
            "gate code chaar aath do ek",
            "phone number 98765 43210",
            "aadhaar 1234 5678 9012",
            "email vikash@example.com hai"
        )) {
            assertTrue(secret, BrainLogic.containsSecret(secret))
        }
    }

    @Test
    fun `brain refuses token shapes`() {
        for (secret in listOf(
            "token ghp_1234567890abcdefghij1234 hai",
            "bearer abcdefghijklmnop1234",
            "jwt eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.signaturepart",
            "key sk-1234567890abcdefghij"
        )) {
            assertTrue(secret, BrainLogic.containsSecret(secret))
        }
    }

    @Test
    fun `brain refuses devanagari digit codes`() {
        // "gate code 4821" with Devanagari digits.
        val secret = "gate code \u096A\u096E\u0968\u0967"
        assertTrue(BrainLogic.containsSecret(secret))
        assertEquals(
            "4821",
            BrainLogic.normalizeDigits(
                "\u096A\u096E\u0968\u0967"
            ).trim()
        )
    }

    @Test
    fun `brain word boundary avoids footpath false positive`() {
        assertFalse(
            BrainLogic.containsSecret(
                "User walks on the footpath daily"
            )
        )
        assertFalse(
            BrainLogic.containsSecret("User likes stupid jokes")
        )
        assertFalse(
            BrainLogic.containsSecret("User likes spinning tops")
        )
        assertTrue(BrainLogic.containsSecret("otp aaya hai"))
    }

    @Test
    fun `redactor covers github jwt and bearer tokens`() {
        val gh = SafetyGate.redactSensitiveText(
            "ghp_1234567890abcdefghij1234"
        )
        assertFalse(gh.contains("ghp_"))
        val jwt = SafetyGate.redactSensitiveText(
            "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.signaturepart"
        )
        assertFalse(jwt.contains("eyJ"))
        val bearer = SafetyGate.redactSensitiveText(
            "Bearer abcdefghijklmnop1234"
        )
        assertFalse(bearer.contains("abcdefghijklmnop"))
    }
}
