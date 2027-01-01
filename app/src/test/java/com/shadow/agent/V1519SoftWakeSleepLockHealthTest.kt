package com.shadow.agent

import com.shadow.agent.accessibility.AccessibilityHealth
import com.shadow.agent.accessibility.AccessibilityHealthLogic
import com.shadow.agent.accessibility.OemGuideLogic
import com.shadow.agent.invocation.EnergyGate
import com.shadow.agent.invocation.SleepCommandLogic
import com.shadow.agent.invocation.SoftVoiceAgc
import com.shadow.agent.invocation.SoftVoiceBoost
import com.shadow.agent.live.LiveProtocol
import com.shadow.agent.live.ToolCall
import com.shadow.agent.live.ToolDecision
import com.shadow.agent.offline.LocalCommandRouter
import com.shadow.agent.safety.RiskLevel
import com.shadow.agent.safety.SafetyGate
import com.shadow.agent.security.CredentialGate
import com.shadow.agent.security.CredentialGateLogic
import com.shadow.agent.security.LockCommandLogic
import com.shadow.agent.security.LockCredentialLogic
import com.shadow.agent.security.LockCredentialType
import com.shadow.agent.security.LockGeometry
import com.shadow.agent.security.UnlockAttemptLimiter
import kotlin.math.abs
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.19: soft-voice wake AGC/gate, sleep phrases, phone
 * lock/unlock credential logic, accessibility health logic.
 * All pure JVM — no Android stubs, no credential values in
 * any assertion message.
 */
class V1519SoftWakeSleepLockHealthTest {

    // ---- Sleep phrases ----------------------------------------

    @Test
    fun `all ten sleep phrases match exactly`() {
        val phrases = listOf(
            "nova chup ho jao", "nova band ho jao",
            "nova so jao", "chup ho jao", "so jao",
            "band ho jao", "go to sleep", "stop listening",
            "shut up nova", "bye nova"
        )
        assertEquals(phrases, SleepCommandLogic.PHRASES)
        for (phrase in phrases) {
            assertTrue(phrase, SleepCommandLogic.isSleepCommand(phrase))
            assertEquals(
                phrase, SleepCommandLogic.matchedPhrase(phrase)
            )
        }
    }

    @Test
    fun `sleep matching tolerates case punctuation hey please`() {
        assertTrue(SleepCommandLogic.isSleepCommand("Nova, so jao!"))
        assertTrue(SleepCommandLogic.isSleepCommand("HEY NOVA CHUP HO JAO"))
        assertTrue(SleepCommandLogic.isSleepCommand("hey so jao"))
        assertTrue(SleepCommandLogic.isSleepCommand("go to sleep please"))
        assertTrue(SleepCommandLogic.isSleepCommand("  Bye   Nova. "))
    }

    @Test
    fun `sleep phrase inside a sentence never triggers`() {
        assertFalse(
            SleepCommandLogic.isSleepCommand(
                "nova so jao kal subah jaldi uthna hai"
            )
        )
        assertFalse(
            SleepCommandLogic.isSleepCommand(
                "usne kaha chup ho jao phir chala gaya"
            )
        )
        assertFalse(SleepCommandLogic.isSleepCommand("so jao ge kya"))
        assertFalse(SleepCommandLogic.isSleepCommand(""))
        assertFalse(SleepCommandLogic.isSleepCommand("nova jaag jao"))
        assertNull(SleepCommandLogic.matchedPhrase("hello nova"))
    }

    @Test
    fun `offline router maps sleep lock unlock first`() {
        assertEquals(
            "nova_sleep",
            LocalCommandRouter.parse("nova so jao")?.toolName
        )
        assertEquals(
            "nova_sleep",
            LocalCommandRouter.parse("band ho jao")?.toolName
        )
        assertEquals(
            "lock_phone",
            LocalCommandRouter.parse("phone lock karo")?.toolName
        )
        assertEquals(
            "unlock_phone",
            LocalCommandRouter.parse("unlock karo")?.toolName
        )
        // Volume mute phrasing is not a sleep command.
        assertEquals(
            "system_action",
            LocalCommandRouter.parse("volume band karo")?.toolName
        )
    }

    // ---- Soft-voice AGC + gate --------------------------------

    @Test
    fun `soft preset lowers gate floor and raises gain cap`() {
        assertTrue(
            SoftVoiceBoost.SOFT.gateFloorRms <
                SoftVoiceBoost.OFF.gateFloorRms
        )
        assertTrue(
            SoftVoiceBoost.EXTRA_SOFT.gateFloorRms <
                SoftVoiceBoost.SOFT.gateFloorRms
        )
        assertTrue(
            SoftVoiceBoost.SOFT.maxGain > SoftVoiceBoost.OFF.maxGain
        )
        assertEquals(SoftVoiceBoost.SOFT, SoftVoiceBoost.DEFAULT)
        assertEquals(
            SoftVoiceBoost.EXTRA_SOFT,
            SoftVoiceBoost.decode("extra_soft")
        )
        assertEquals(
            SoftVoiceBoost.DEFAULT, SoftVoiceBoost.decode("junk")
        )
        assertEquals(
            SoftVoiceBoost.DEFAULT, SoftVoiceBoost.decode(null)
        )
    }

    @Test
    fun `agc boosts soft speech toward target in quiet room`() {
        // Soft speech RMS 0.004 over a quiet floor 0.001.
        val window = FloatArray(24000) { 0.004f }
        val result = SoftVoiceAgc.normalize(
            window, noiseFloor = 0.001, SoftVoiceBoost.SOFT
        )
        assertEquals(0.004, result.rawRms, 1e-6)
        // v1.5.24: toward training RMS 0.06; gain 15x.
        assertEquals(15.0, result.gain, 0.1)
        assertTrue(
            result.normalizedRms > 0.055 &&
                result.normalizedRms < 0.065
        )
        assertFalse(result.noiseFloorClamped)
    }

    @Test
    fun `agc gain is clamped by loud noise floor`() {
        // Speech 0.016 over a fan floor 0.008: desired gain
        // toward 0.06 is 3.75x; the 0.02 noise ceiling caps
        // gain at 2.5x so the bed stays background.
        val (gain, clamped) = SoftVoiceAgc.gainFor(
            rawRms = 0.016, peak = 0.05, noiseFloor = 0.008,
            preset = SoftVoiceBoost.EXTRA_SOFT
        )
        assertTrue(clamped)
        assertEquals(2.5, gain, 1e-9)
        assertTrue(gain * 0.008 <= SoftVoiceAgc.NOISE_CEILING_RMS)
    }

    @Test
    fun `agc never boosts the noise bed itself or silence`() {
        val bed = SoftVoiceAgc.normalize(
            FloatArray(24000) { 0.002f },
            noiseFloor = 0.002, SoftVoiceBoost.EXTRA_SOFT
        )
        assertEquals(1.0, bed.gain, 0.0)
        val silence = SoftVoiceAgc.normalize(
            FloatArray(24000), noiseFloor = 0.001,
            SoftVoiceBoost.EXTRA_SOFT
        )
        assertEquals(1.0, silence.gain, 0.0)
        assertTrue(silence.samples.all { it == 0f })
    }

    @Test
    fun `agc scales loud speech down and respects peak`() {
        val loud = SoftVoiceAgc.normalize(
            FloatArray(24000) { 0.50f },
            noiseFloor = 0.001, SoftVoiceBoost.SOFT
        )
        assertTrue(loud.gain < 1.0)
        assertTrue(loud.normalizedRms in 0.055..0.065)
        // High peak caps gain below the preset max.
        val (gain, _) = SoftVoiceAgc.gainFor(
            rawRms = 0.004, peak = 0.5, noiseFloor = 0.001,
            preset = SoftVoiceBoost.EXTRA_SOFT
        )
        assertTrue(gain * 0.5 <= SoftVoiceAgc.PEAK_CEILING + 1e-9)
    }

    @Test
    fun `soft gate opens for soft speech legacy gate rejects`() {
        val soft = EnergyGate(
            minGateRms = SoftVoiceBoost.SOFT.gateFloorRms
        )
        repeat(100) { soft.feed(0.0005) } // quiet room floor
        var state = soft.feed(0.004)
        repeat(3) { state = soft.feed(0.004) }
        assertTrue(state.open)

        // OFF preset floor 0.0035 still rejects 0.003 speech
        // that the SOFT floor (0.0020) accepts.
        val legacy = EnergyGate()
        repeat(100) { legacy.feed(0.0005) }
        repeat(4) { state = legacy.feed(0.003) }
        assertFalse(state.open)
    }

    // ---- Lock credential validation ---------------------------

    @Test
    fun `pin validation 4 to 8 digits only`() {
        assertTrue(LockCredentialLogic.isValidPin("1234"))
        assertTrue(LockCredentialLogic.isValidPin("12345678"))
        assertFalse(LockCredentialLogic.isValidPin("123"))
        assertFalse(LockCredentialLogic.isValidPin("123456789"))
        assertFalse(LockCredentialLogic.isValidPin("12a4"))
        assertFalse(LockCredentialLogic.isValidPin(""))
        assertNotNull(LockCredentialLogic.pinError("12"))
        assertNull(LockCredentialLogic.pinError("1234"))
    }

    @Test
    fun `pattern normalize inserts intermediate dots`() {
        assertEquals(
            listOf(0, 1, 2, 5, 8),
            LockCredentialLogic.normalizePattern(listOf(0, 2, 8))
        )
        assertEquals(
            listOf(0, 4, 8, 7, 6),
            LockCredentialLogic.normalizePattern(listOf(0, 8, 6))
        )
        // Knight move inserts nothing.
        assertEquals(
            listOf(0, 5, 6, 7),
            LockCredentialLogic.normalizePattern(listOf(0, 5, 6, 7))
        )
        // Revisits and consecutive duplicates collapse.
        assertEquals(
            listOf(0, 1, 2, 5),
            LockCredentialLogic.normalizePattern(
                listOf(0, 0, 1, 2, 1, 5)
            )
        )
        assertNull(LockCredentialLogic.normalizePattern(listOf(0, 9)))
        assertNull(LockCredentialLogic.normalizePattern(listOf(-1, 2)))
    }

    @Test
    fun `pattern encode decode round trip and validation`() {
        val encoded = LockCredentialLogic.encodePattern(
            listOf(0, 2, 8, 6)
        )
        assertEquals("0-1-2-5-8-7-6", encoded)
        assertEquals(
            listOf(0, 1, 2, 5, 8, 7, 6),
            LockCredentialLogic.decodePattern(encoded!!)
        )
        // Too short even after insertion.
        assertNull(LockCredentialLogic.encodePattern(listOf(0, 1)))
        assertFalse(LockCredentialLogic.isValidPattern(listOf(0, 1, 2)))
        assertTrue(
            LockCredentialLogic.isValidPattern(listOf(0, 1, 2, 5))
        )
        assertNull(LockCredentialLogic.decodePattern(""))
        assertNull(LockCredentialLogic.decodePattern("0-x-2-5"))
        assertNull(LockCredentialLogic.decodePattern("0-1-2"))
        assertTrue(
            LockCredentialLogic.isValidCredential(
                LockCredentialType.PATTERN, "0-1-2-5"
            )
        )
        assertFalse(
            LockCredentialLogic.isValidCredential(
                LockCredentialType.PIN, "0-1-2-5"
            )
        )
    }

    @Test
    fun `lock unlock phrases exact whole utterance`() {
        assertTrue(LockCommandLogic.isLockCommand("phone lock karo"))
        assertTrue(LockCommandLogic.isLockCommand("Nova, lock karo!"))
        assertTrue(LockCommandLogic.isUnlockCommand("unlock karo"))
        assertTrue(
            LockCommandLogic.isUnlockCommand("hey nova unlock phone")
        )
        assertFalse(
            LockCommandLogic.isLockCommand(
                "phone lock karo aur phir khana khao"
            )
        )
        assertFalse(LockCommandLogic.isUnlockCommand("phone kholo"))
        assertFalse(LockCommandLogic.isLockCommand("unlock karo"))
    }

    @Test
    fun `unlock limiter cooldown and hourly cap`() {
        val t0 = 1_000_000L
        var state = UnlockAttemptLimiter.State()
        assertTrue(
            UnlockAttemptLimiter.decision(state, t0) is
                UnlockAttemptLimiter.Decision.Allowed
        )
        state = UnlockAttemptLimiter.recordFailure(state, t0)
        val wait = UnlockAttemptLimiter.decision(state, t0 + 1_000)
        assertTrue(wait is UnlockAttemptLimiter.Decision.Wait)
        assertTrue(
            UnlockAttemptLimiter.decision(
                state, t0 + UnlockAttemptLimiter.FAILURE_COOLDOWN_MS
            ) is UnlockAttemptLimiter.Decision.Allowed
        )
        // Three failures inside the window cap further attempts.
        var capped = UnlockAttemptLimiter.State()
        repeat(3) { i ->
            capped = UnlockAttemptLimiter.recordFailure(
                capped, t0 + i * 61_000L
            )
        }
        assertTrue(
            UnlockAttemptLimiter.decision(capped, t0 + 300_000) is
                UnlockAttemptLimiter.Decision.Wait
        )
        // Success clears the failure history.
        val cleared = UnlockAttemptLimiter.recordSuccess(capped, t0)
        assertEquals(0, cleared.failuresInWindow)
    }

    @Test
    fun `credential gate decision first set biometric reentry`() {
        assertEquals(
            CredentialGate.FIRST_SET_ALLOWED,
            CredentialGateLogic.gateFor(
                hasCredential = false, biometricAvailable = false
            )
        )
        assertEquals(
            CredentialGate.BIOMETRIC,
            CredentialGateLogic.gateFor(
                hasCredential = true, biometricAvailable = true
            )
        )
        assertEquals(
            CredentialGate.REENTER_CURRENT,
            CredentialGateLogic.gateFor(
                hasCredential = true, biometricAvailable = false
            )
        )
    }

    @Test
    fun `pattern geometry centres inside bounds`() {
        val centers = LockGeometry.patternCentersInBounds(
            0f, 0f, 600f, 600f
        )
        assertEquals(9, centers.size)
        assertEquals(100f to 100f, centers[0])
        assertEquals(300f to 300f, centers[4])
        assertEquals(500f to 500f, centers[8])
        val fallback = LockGeometry.defaultPatternCenters(1080, 2400)
        assertEquals(9, fallback.size)
        assertTrue(fallback.all { it.first in 0f..1080f })
        assertTrue(fallback.all { it.second in 0f..2400f })
        val (from, to) = LockGeometry.swipeUpPoints(1080, 2400)
        assertTrue(from.second > to.second)
        assertEquals(540f, from.first, 0f)
    }

    // ---- Accessibility health logic ---------------------------

    @Test
    fun `settings services parsing both component forms`() {
        val pkg = "com.shadow.agent"
        assertTrue(
            AccessibilityHealthLogic.settingsContains(
                "com.other/.Svc:" +
                    "com.shadow.agent/" +
                    "com.shadow.agent.accessibility." +
                    "ShadowAccessibilityService",
                pkg
            )
        )
        assertTrue(
            AccessibilityHealthLogic.settingsContains(
                "com.shadow.agent/" +
                    ".accessibility.ShadowAccessibilityService",
                pkg
            )
        )
        assertFalse(
            AccessibilityHealthLogic.settingsContains(
                "com.other/com.other.Service", pkg
            )
        )
        assertFalse(
            AccessibilityHealthLogic.settingsContains(null, pkg)
        )
        assertFalse(
            AccessibilityHealthLogic.settingsContains("", pkg)
        )
        assertFalse(
            AccessibilityHealthLogic.settingsContains(
                "com.shadow.agent/com.shadow.agent.OtherService",
                pkg
            )
        )
    }

    @Test
    fun `health status from three checks`() {
        val healthy = AccessibilityHealthLogic.evaluate(
            settingsEnabled = true, managerEnabled = true,
            liveInstance = true
        )
        assertEquals(
            AccessibilityHealth.Status.HEALTHY, healthy.status
        )
        assertTrue(healthy.isHealthy)
        assertFalse(healthy.needsReconnect)

        // The update/OEM-kill case: toggle on, instance dead.
        val dead = AccessibilityHealthLogic.evaluate(
            settingsEnabled = true, managerEnabled = true,
            liveInstance = false
        )
        assertEquals(
            AccessibilityHealth.Status.ENABLED_NOT_CONNECTED,
            dead.status
        )
        assertTrue(dead.needsReconnect)
        assertFalse(dead.isHealthy)
        assertTrue(dead.statusText().contains("connected nahi"))

        val off = AccessibilityHealthLogic.evaluate(
            settingsEnabled = false, managerEnabled = false,
            liveInstance = false
        )
        assertEquals(
            AccessibilityHealth.Status.DISABLED, off.status
        )

        assertTrue(
            AccessibilityHealthLogic.managerContains(
                listOf(
                    "com.shadow.agent" to
                        AccessibilityHealthLogic.SERVICE_CLASS
                ),
                "com.shadow.agent"
            )
        )
        assertFalse(
            AccessibilityHealthLogic.managerContains(
                emptyList(), "com.shadow.agent"
            )
        )
    }

    @Test
    fun `oem guides per brand with fallback`() {
        assertTrue(
            OemGuideLogic.guideFor("Xiaomi", "Redmi").brand
                .contains("Xiaomi")
        )
        assertTrue(
            OemGuideLogic.guideFor("samsung", "samsung").steps
                .any { it.contains("Never sleeping") }
        )
        assertTrue(
            OemGuideLogic.guideFor("OPPO", "realme").brand
                .contains("ColorOS")
        )
        assertTrue(
            OemGuideLogic.guideFor("vivo", "iQOO").steps.isNotEmpty()
        )
        assertTrue(
            OemGuideLogic.guideFor("Infinix", "Infinix").brand
                .contains("Infinix")
        )
        val stock = OemGuideLogic.guideFor("Google", "Pixel")
        assertTrue(stock.steps.isNotEmpty())
        assertTrue(stock.autostartNote.isNotBlank())
        assertTrue(
            abs(
                OemGuideLogic.guideFor(null, null).steps.size -
                    stock.steps.size
            ) == 0
        )
    }

    // ---- Tools -------------------------------------------------

    @Test
    fun `66 tools lock unlock sleep mapped safety tiers`() {
        val names = LiveProtocol.toolDeclarations().map {
            it.jsonObject["name"]!!.jsonPrimitive.content
        }
        assertEquals(66, names.size)
        // v1.5.20 appended 9 control tools after these.
        assertTrue(
            names.containsAll(
                listOf("lock_phone", "unlock_phone", "nova_sleep")
            )
        )
        // v1.5.27 appended switch_persona_mode as tool #66,
        // after the v1.5.20 control tools.
        assertEquals("switch_persona_mode", names.last())
        assertEquals(
            listOf(
                "device_settings", "alarm_control",
                "contacts_comms", "notification_control",
                "social_control", "browser_control",
                "everyday_control", "edit_text", "select_text"
            ),
            names.dropLast(1).takeLast(9)
        )
        val gate = SafetyGate()
        for (name in listOf("lock_phone", "unlock_phone", "nova_sleep")) {
            val call = ToolCall("1", name, emptyMap())
            val planned = LiveProtocol.plannedActionFor(call)
            assertNotNull(name, planned)
            val verdict = gate.evaluate(
                planned!!, null, "", screenText = ""
            )
            assertEquals(name, RiskLevel.SAFE, verdict.level)
            assertEquals(
                name, ToolDecision.EXECUTE,
                LiveProtocol.decideTool(call, verdict, true).decision
            )
        }
        // Sleep works without accessibility; lock/unlock do not.
        assertTrue("nova_sleep" in LiveProtocol.ACCESSIBILITY_OPTIONAL_TOOLS)
        assertFalse("lock_phone" in LiveProtocol.ACCESSIBILITY_OPTIONAL_TOOLS)
        assertFalse(
            "unlock_phone" in LiveProtocol.ACCESSIBILITY_OPTIONAL_TOOLS
        )
        // unlock_phone declaration takes no arguments: the
        // credential can never be a tool parameter.
        val unlock = LiveProtocol.toolDeclarations()
            .map { it.jsonObject }
            .last {
                it["name"]!!.jsonPrimitive.content == "unlock_phone"
            }
        val props = unlock["parameters"].toString()
        assertFalse(props.contains("pin", ignoreCase = true))
        assertFalse(props.contains("pattern", ignoreCase = true))
    }
}
