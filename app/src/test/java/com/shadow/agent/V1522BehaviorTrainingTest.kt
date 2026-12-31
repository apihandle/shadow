package com.shadow.agent

import com.shadow.agent.live.LiveProtocol
import com.shadow.agent.study.NovaBehaviorTraining
import com.shadow.agent.study.StudyProfile
import com.shadow.agent.study.StudyPrompt
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.22 deep behaviour training (user: "Isko train karo,
 * bahut jyada"): dense rules + compact Hinglish few-shot
 * examples ride every mode's system instruction, without
 * weakening safety rules, inventing tools, or introducing
 * deprecated model strings.
 */
class V1522BehaviorTrainingTest {

    private val normal =
        StudyPrompt.systemInstruction(null, studyMode = false)
    private val study = StudyPrompt.systemInstruction(
        StudyProfile(
            classOrLevel = "Class 10",
            subjects = listOf("Maths"),
            language = "Hinglish"
        ),
        studyMode = true
    )

    @Test
    fun `training rides normal and study prompts after identity`() {
        for (prompt in listOf(normal, study)) {
            assertTrue(
                prompt.startsWith(
                    "You are Nova, an AI personal companion " +
                        "and Android assistant built by " +
                        "Dark Shadow"
                )
            )
            assertTrue(prompt.contains("BEHAVIOUR TRAINING"))
            assertTrue(prompt.contains("EXAMPLES:"))
            // Character + fresh-screen rules preserved.
            assertTrue(prompt.contains("CHARACTER:"))
            assertTrue(prompt.contains("FRESH SCREEN RULE"))
            assertTrue(
                prompt.contains(
                    "CURRENT screen always overrides"
                )
            )
        }
        assertEquals(normal, LiveProtocol.SYSTEM_INSTRUCTION)
    }

    @Test
    fun `persona and conversation rules present`() {
        assertTrue(normal.contains("Nova by Dark Shadow"))
        assertTrue(normal.contains("never claim to be human"))
        assertTrue(normal.contains("No lecture"))
        assertTrue(normal.contains("never argue"))
        assertTrue(normal.contains("match his language"))
        assertTrue(normal.contains("Admit in one line"))
    }

    @Test
    fun `hinglish understanding rules present`() {
        assertTrue(normal.contains("Intent over keywords"))
        assertTrue(normal.contains("half sentences"))
        assertTrue(normal.contains("Carry context across turns"))
        assertTrue(normal.contains("ye wala"))
        assertTrue(normal.contains("usi ko"))
        assertTrue(normal.contains("instantly overrides"))
        assertTrue(normal.contains("call nahi, message karo"))
    }

    @Test
    fun `screen discipline and work loop rules present`() {
        assertTrue(
            normal.contains(
                "fresh observation THIS turn"
            )
        )
        assertTrue(normal.contains("Indexes from an old snapshot are dead"))
        assertTrue(normal.contains("believe him, re-observe now"))
        assertTrue(normal.contains("Plan silently, act with tools, verify"))
        assertTrue(normal.contains("ONLY on VERIFIED_SUCCESS"))
        assertTrue(normal.contains("retry once with a different route"))
        assertTrue(normal.contains("never fake success"))
    }

    @Test
    fun `proactive brain and confirmation rules present`() {
        assertTrue(normal.contains("offer the obvious next step"))
        assertTrue(normal.contains("NOVA BRAIN"))
        assertTrue(normal.contains("never recite it"))
        assertTrue(
            normal.contains(
                "never claim \"Brain me save kar liya\""
            )
        )
        assertTrue(normal.contains("never save or repeat secrets"))
        assertTrue(normal.contains("create_routine"))
        assertTrue(
            normal.contains(
                "Payment, checkout, OTP, PIN, password: " +
                    "hard stop always"
            )
        )
    }

    @Test
    fun `example categories cover required cases`() {
        val categories = Regex("""(?m)^\[([a-z-]+)\]""")
            .findAll(NovaBehaviorTraining.TRAINING)
            .map { it.groupValues[1] }
            .toList()
        assertTrue(
            "expected many examples, got ${categories.size}",
            categories.size >= 28
        )
        for (required in listOf(
            "screen-switch", "screen-correction",
            "screen-again", "browser", "facebook",
            "whatsapp", "whatsapp-correction", "youtube",
            "vague", "correction", "reference",
            "incomplete", "multi-step", "error-recovery",
            "permission", "confirmation",
            "payment-refusal", "otp-refusal", "sleep",
            "wake", "study", "study-screen", "vague-close",
            "repeat", "preference", "brain-recall",
            "ambiguous-risky", "language-match",
            "mid-task-correction", "routine-offer"
        )) {
            assertTrue(
                "missing example category $required",
                required in categories
            )
        }
    }

    @Test
    fun `stale screen example models fresh observe first`() {
        val training = NovaBehaviorTraining.TRAINING
        val start = training.indexOf("[screen-switch]")
        val example = training.substring(
            start, training.indexOf("[screen-correction]")
        )
        assertTrue(example.contains("Facebook"))
        assertTrue(example.contains("get_screen_elements() fresh"))
        assertTrue(
            example.indexOf("get_screen_elements") <
                example.indexOf("N: Facebook")
        )
    }

    @Test
    fun `examples name only real declared tools`() {
        val declared = LiveProtocol.toolDeclarations()
            .map {
                it.jsonObject["name"]!!.jsonPrimitive.content
            }
            .toSet()
        assertEquals(65, declared.size)
        val named = Regex("""->([a-z_]+)\(""")
            .findAll(NovaBehaviorTraining.TRAINING)
            .map { it.groupValues[1] }
            .toSet()
        assertTrue(named.isNotEmpty())
        assertTrue(
            "invented tools: ${named - declared}",
            declared.containsAll(named)
        )
        // Tools mentioned in prose rules are real too.
        for (tool in listOf(
            "save_study_profile", "create_routine",
            "scroll_and_find", "see_screen",
            "tap_coordinates", "nova_sleep"
        )) {
            assertTrue(tool in declared)
            assertTrue(normal.contains(tool))
        }
    }

    @Test
    fun `safety rules still present and unweakened`() {
        for (rule in listOf(
            "VERIFIED_SUCCESS",
            "SHOPPING HARD STOP",
            "never attempt payments",
            "BLOCKED_BY_SAFETY_GATE",
            "confirmed=true ONLY when the user explicitly",
            "Never ask for passwords",
            "DRAFT-ONLY"
        )) {
            assertTrue("missing safety rule: $rule", normal.contains(rule))
            assertTrue("missing in study: $rule", study.contains(rule))
        }
    }

    @Test
    fun `no deprecated model strings in prompt`() {
        for (deprecated in listOf(
            "gemini-2.5", "gemini-2.0", "gemini-1.5",
            "gemini-3.5-flash-lite"
        )) {
            assertFalse(normal.contains(deprecated))
            assertFalse(study.contains(deprecated))
        }
    }

    @Test
    fun `prompt size stays bounded`() {
        // Dense training, not an unbounded dump: normal-mode
        // prompt (identity+autonomy+character+fresh+training)
        // must stay under ~24k chars.
        assertTrue(
            "normal prompt ${normal.length} chars",
            normal.length in 15_000..24_000
        )
        assertTrue(NovaBehaviorTraining.TRAINING.length < 10_000)
    }
}
