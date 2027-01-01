package com.shadow.agent

import com.shadow.agent.brain.BrainCategories
import com.shadow.agent.brain.BrainLogic
import com.shadow.agent.brain.BrainMemory
import com.shadow.agent.persona.GfAvatarDisplay
import com.shadow.agent.persona.GfAvatarLogic
import com.shadow.agent.persona.GfHomeLogic
import com.shadow.agent.persona.GfPersonaPromptBuilder
import com.shadow.agent.persona.NovaPersonaMode
import com.shadow.agent.persona.PersonaLogic
import com.shadow.agent.persona.PersonaScope
import com.shadow.agent.persona.PersonaSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Nova v1.5.27 steps 4+5: GF prompt (natural Hinglish,
 * examples, hard guard verbatim, no banned assistant
 * phrases), GF Home UI logic (short "GF" pill, avatar
 * custom > bundled > fallback, Study/wake visibility,
 * nickname greeting), GF Brain likes/dislikes priority.
 */
class V1527GfUiPromptTest {

    private val settings = PersonaSettings(
        mode = NovaPersonaMode.GF,
        gfName = "Aisha",
        userNickname = "Chotu"
    )

    // ---- Step 4: GF prompt ------------------------------------

    @Test
    fun `gf prompt has guard verbatim first and last`() {
        val prompt = GfPersonaPromptBuilder.build(settings)
        assertTrue(prompt.startsWith(GfPersonaPromptBuilder.GUARD))
        assertTrue(prompt.endsWith(GfPersonaPromptBuilder.GUARD))
        // Guard substance: minor, no sexual/erotic/adult.
        listOf(
            "Class 10", "minor", "NEVER sexual", "erotic",
            "intimate", "explicit romance", "deflect"
        ).forEach {
            assertTrue(it, prompt.contains(it, ignoreCase = true))
        }
    }

    @Test
    fun `gf prompt has concrete examples and nickname`() {
        val prompt = GfPersonaPromptBuilder.build(settings)
        assertTrue(prompt.contains("EXAMPLES"))
        // Example exchanges across moods, nickname woven in.
        listOf(
            "bore ho raha hun", "mood kharab hai",
            "pass ho gaya", "joke sunao", "Chotu"
        ).forEach { assertTrue(it, prompt.contains(it)) }
        assertTrue(prompt.contains("Aisha"))
    }

    @Test
    fun `gf prompt bans formal assistant phrases`() {
        val prompt = GfPersonaPromptBuilder.build(settings)
        listOf(
            "Main ek AI hun",
            "Kaise madad kar sakti hun",
            "as an AI"
        ).forEach {
            assertFalse(it, prompt.contains(it, ignoreCase = true))
        }
        // Short casual replies, warmer when sad.
        assertTrue(prompt.contains("1-3"))
        assertTrue(
            prompt.contains("sad", ignoreCase = true) &&
                prompt.contains("garam", ignoreCase = true)
        )
    }

    @Test
    fun `gf prompt mood adapts naturally, no presets`() {
        val prompt = GfPersonaPromptBuilder.build(settings)
        assertTrue(
            prompt.contains(
                "NATURAL EMOTION ADAPTATION", ignoreCase = true
            )
        )
        listOf(
            "VIBE", "Sweet & Caring", "Funny & Teasing",
            "Emotional & Cute Drama"
        ).forEach {
            assertFalse(it, prompt.contains(it, ignoreCase = true))
        }
        // Affectionate/playful stays inside the guard.
        assertTrue(
            prompt.contains("affectionate", ignoreCase = true)
        )
        assertTrue(prompt.contains("HARD LIMIT"))
    }

    @Test
    fun `gf prompt expects injected brain likes dislikes`() {
        val prompt = GfPersonaPromptBuilder.build(settings)
        assertTrue(prompt.contains("GF BRAIN"))
        assertTrue(prompt.contains("pasand"))
        assertTrue(prompt.contains("na-pasand"))
        assertTrue(prompt.contains("nickname"))
    }

    @Test
    fun `gf brain block puts likes first, scope isolated`() {
        val now = 1_700_000_000_000L
        fun mem(
            id: Long, category: String, text: String,
            scope: PersonaScope, ageMs: Long
        ) = BrainMemory(
            id, category, text, pinned = false,
            confidence = 0.9f, updatedAt = now - ageMs,
            personaScope = scope
        )
        val memories = listOf(
            mem(
                1, BrainCategories.OBSERVATION,
                "Kal cricket khela", PersonaScope.GF_ONLY, 0
            ),
            mem(
                2, BrainCategories.PREFERENCE,
                "Use lo-fi gaane pasand hain",
                PersonaScope.GF_ONLY, 86_400_000L * 20
            ),
            mem(
                3, BrainCategories.PREFERENCE,
                "Use mirchi pasand nahi",
                PersonaScope.SHARED_PREFS, 86_400_000L * 10
            ),
            mem(
                4, BrainCategories.PROJECT_GOAL,
                "Normal-only secret project",
                PersonaScope.NORMAL_ONLY, 0
            )
        )
        val block = BrainLogic.contextBlockFrom(
            memories, "", now, mode = NovaPersonaMode.GF
        )
        assertTrue(block.startsWith("GF BRAIN"))
        assertTrue(block.contains("lo-fi"))
        assertTrue(block.contains("mirchi"))
        // Likes/dislikes ahead of routine observations.
        assertTrue(
            block.indexOf("lo-fi") <
                block.indexOf("cricket")
        )
        // GF/Normal separation: NORMAL_ONLY never injected.
        assertFalse(block.contains("secret project"))
        // And GF_ONLY never reaches Normal mode.
        val normalBlock = BrainLogic.contextBlockFrom(
            memories, "", now, mode = NovaPersonaMode.NORMAL
        )
        assertFalse(normalBlock.contains("lo-fi"))
        assertFalse(normalBlock.contains("cricket"))
    }

    // ---- Step 5: GF Home UI logic ------------------------------

    @Test
    fun `top bar pill is short GF, no ellipsis`() {
        assertEquals(
            "GF",
            PersonaLogic.pillLabel(NovaPersonaMode.GF, settings)
        )
        assertEquals(
            "",
            PersonaLogic.pillLabel(
                NovaPersonaMode.NORMAL, settings
            )
        )
        assertFalse(
            PersonaLogic.pillLabel(NovaPersonaMode.GF, settings)
                .contains("…")
        )
    }

    @Test
    fun `avatar resolution custom over bundled over fallback`() {
        assertEquals(
            "gf_character_default.jpg",
            GfAvatarLogic.BUNDLED_ASSET_NAME
        )
        assertEquals(
            GfAvatarDisplay.PORTRAIT,
            GfAvatarLogic.resolve(
                NovaPersonaMode.GF,
                customExists = true, bundledAvailable = true
            )
        )
        assertEquals(
            GfAvatarDisplay.BUNDLED_PORTRAIT,
            GfAvatarLogic.resolve(
                NovaPersonaMode.GF,
                customExists = false, bundledAvailable = true
            )
        )
        assertEquals(
            GfAvatarDisplay.FALLBACK,
            GfAvatarLogic.resolve(
                NovaPersonaMode.GF,
                customExists = false, bundledAvailable = false
            )
        )
        // Normal always the orb, whatever files exist.
        assertEquals(
            GfAvatarDisplay.ORB,
            GfAvatarLogic.resolve(
                NovaPersonaMode.NORMAL,
                customExists = true, bundledAvailable = true
            )
        )
    }

    @Test
    fun `gf home hides study pill, normal shows it`() {
        assertFalse(GfHomeLogic.showStudyPill(NovaPersonaMode.GF))
        assertTrue(
            GfHomeLogic.showStudyPill(NovaPersonaMode.NORMAL)
        )
    }

    @Test
    fun `gf home wake banner errors only during live`() {
        // GF + normal Live + routine pause banner -> hidden.
        assertFalse(
            GfHomeLogic.showWakeBanner(
                NovaPersonaMode.GF, hasBanner = true,
                isWakeError = false, liveActive = true
            )
        )
        // GF + real wake error during Live -> shown.
        assertTrue(
            GfHomeLogic.showWakeBanner(
                NovaPersonaMode.GF, hasBanner = true,
                isWakeError = true, liveActive = true
            )
        )
        // GF not in Live -> pause banner still informative.
        assertTrue(
            GfHomeLogic.showWakeBanner(
                NovaPersonaMode.GF, hasBanner = true,
                isWakeError = false, liveActive = false
            )
        )
        // Normal unchanged; no banner -> nothing.
        assertTrue(
            GfHomeLogic.showWakeBanner(
                NovaPersonaMode.NORMAL, hasBanner = true,
                isWakeError = false, liveActive = true
            )
        )
        assertFalse(
            GfHomeLogic.showWakeBanner(
                NovaPersonaMode.GF, hasBanner = false,
                isWakeError = true, liveActive = true
            )
        )
    }

    @Test
    fun `gf greeting uses saved nickname, never dost`() {
        val greeting = GfHomeLogic.homeGreeting(
            mode = NovaPersonaMode.GF, hourOfDay = 15,
            nickname = "Chotu", gfName = "Aisha",
            normal = "Good afternoon, dost"
        )
        assertTrue(greeting.contains("Chotu"))
        assertTrue(greeting.contains("Aisha"))
        assertFalse(greeting.contains("dost"))
        // No nickname saved: still warm, still no "dost".
        val noNick = GfHomeLogic.gfGreeting(9, "", "Aisha")
        assertTrue(noNick.startsWith("Good morning"))
        assertFalse(noNick.contains("dost"))
        // Normal mode keeps its own greeting untouched.
        assertEquals(
            "Good afternoon, dost",
            GfHomeLogic.homeGreeting(
                NovaPersonaMode.NORMAL, 15, "Chotu", "Aisha",
                "Good afternoon, dost"
            )
        )
    }
}
