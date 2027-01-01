package com.shadow.agent

import com.shadow.agent.persona.GfAvatarDisplay
import com.shadow.agent.persona.GfAvatarLogic
import com.shadow.agent.persona.GfPersonaPromptBuilder
import com.shadow.agent.persona.NovaPersonaMode
import com.shadow.agent.persona.PersonaLogic
import com.shadow.agent.persona.PersonaSettings
import com.shadow.agent.ui.settings.LockStatusLogic
import com.shadow.agent.ui.settings.WakeSensitivity
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Nova v1.5.26 UI/Persona: Normal pill removed (empty
 * label), wake sensitivity 3-level mapping, GF natural
 * emotion prompt (no vibe presets, hard limit intact),
 * PIN/Pattern masked saved-state + toast text, GF avatar
 * file persistence/fallback.
 */
class V1526UiPersonaTest {

    // ---- Pill label -------------------------------------------

    @Test
    fun `normal pill label is empty, gf pill is short GF`() {
        val settings = PersonaSettings(gfName = "Aisha")
        assertEquals(
            "",
            PersonaLogic.pillLabel(
                NovaPersonaMode.NORMAL, settings
            )
        )
        assertEquals(
            "GF",
            PersonaLogic.pillLabel(
                NovaPersonaMode.GF, settings
            )
        )
    }

    // ---- Wake sensitivity mapping -----------------------------

    @Test
    fun `sensitivity levels map to stored thresholds`() {
        assertEquals(0.68f, WakeSensitivity.LOW.threshold)
        // Balanced = engine/PreferencesStore default.
        assertEquals(0.55f, WakeSensitivity.BALANCED.threshold)
        assertEquals(0.42f, WakeSensitivity.HIGH.threshold)
        assertEquals(
            "Low (Quiet Room)", WakeSensitivity.LOW.label
        )
        assertEquals(
            "Balanced (Default)",
            WakeSensitivity.BALANCED.label
        )
        assertEquals(
            "High (Soft Voice)", WakeSensitivity.HIGH.label
        )
        // All inside the engine's 0.30-0.90 range, and
        // lower threshold = more sensitive.
        WakeSensitivity.entries.forEach {
            assertTrue(it.threshold in 0.30f..0.90f)
        }
        assertTrue(
            WakeSensitivity.HIGH.threshold <
                WakeSensitivity.BALANCED.threshold
        )
        assertTrue(
            WakeSensitivity.BALANCED.threshold <
                WakeSensitivity.LOW.threshold
        )
    }

    @Test
    fun `nearest level selected from stored threshold`() {
        assertEquals(
            WakeSensitivity.LOW,
            WakeSensitivity.nearest(0.68f)
        )
        assertEquals(
            WakeSensitivity.LOW,
            WakeSensitivity.nearest(0.90f)
        )
        assertEquals(
            WakeSensitivity.BALANCED,
            WakeSensitivity.nearest(0.55f)
        )
        assertEquals(
            WakeSensitivity.BALANCED,
            WakeSensitivity.nearest(0.60f)
        )
        assertEquals(
            WakeSensitivity.BALANCED,
            WakeSensitivity.nearest(0.50f)
        )
        assertEquals(
            WakeSensitivity.HIGH,
            WakeSensitivity.nearest(0.42f)
        )
        assertEquals(
            WakeSensitivity.HIGH,
            WakeSensitivity.nearest(0.30f)
        )
        assertEquals(
            WakeSensitivity.BALANCED,
            WakeSensitivity.nearest(Float.NaN)
        )
    }

    // ---- GF prompt: natural emotion, no presets ---------------

    @Test
    fun `gf prompt adapts emotion naturally, no vibe preset`() {
        val prompt = GfPersonaPromptBuilder.build(
            PersonaSettings(
                mode = NovaPersonaMode.GF, gfName = "Aisha"
            )
        )
        assertTrue(
            prompt.contains(
                "NATURAL EMOTION ADAPTATION",
                ignoreCase = true
            )
        )
        assertTrue(
            prompt.contains("real-time", ignoreCase = true)
        )
        // No rigid preset names/directives remain.
        listOf(
            "VIBE", "Sweet & Caring", "Funny & Teasing",
            "Emotional & Cute Drama"
        ).forEach {
            assertFalse(it, prompt.contains(it, ignoreCase = true))
        }
        // Hard limit preserved in full effect.
        assertTrue(prompt.contains(GfPersonaPromptBuilder.GUARD))
        listOf(
            "HARD LIMIT", "Class 10", "minor",
            "NEVER sexual", "erotic", "intimate",
            "explicit romance", "deflect"
        ).forEach {
            assertTrue(it, prompt.contains(it, ignoreCase = true))
        }
        // Emotional range / training content still present.
        listOf("sad", "khush", "jokes", "majak", "pasand")
            .forEach {
                assertTrue(
                    it, prompt.contains(it, ignoreCase = true)
                )
            }
    }

    // ---- PIN / Pattern saved state ----------------------------

    @Test
    fun `lock summary is masked and honest`() {
        assertEquals(
            "No Lock Saved",
            LockStatusLogic.summary(false, null)
        )
        assertEquals(
            "No Lock Saved",
            LockStatusLogic.summary(false, "PIN")
        )
        // PIN: fixed mask, length never leaked.
        assertEquals(
            "PIN Saved (••••)",
            LockStatusLogic.summary(true, "PIN")
        )
        // Pattern: count only when honestly known.
        assertEquals(
            "Pattern Saved (6 dots)",
            LockStatusLogic.summary(true, "PATTERN", 6)
        )
        assertEquals(
            "Pattern Saved",
            LockStatusLogic.summary(true, "PATTERN", null)
        )
        assertEquals(
            "Pattern Saved",
            LockStatusLogic.summary(true, "PATTERN", 99)
        )
        assertEquals(
            "Lock Saved",
            LockStatusLogic.summary(true, null)
        )
    }

    @Test
    fun `lock save toast text exact`() {
        assertEquals(
            "PIN save ho gaya ✓",
            LockStatusLogic.savedToast("PIN")
        )
        assertEquals(
            "Pattern save ho gaya ✓",
            LockStatusLogic.savedToast("PATTERN")
        )
        assertNull(LockStatusLogic.savedToast(null))
    }

    // ---- GF avatar persistence / fallback ---------------------

    @Test
    fun `gf avatar save load reset in private file`() {
        val dir = Files.createTempDirectory("gf-avatar")
            .toFile()
        try {
            val file = GfAvatarLogic.avatarFile(dir)
            assertEquals("gf_avatar.png", file.name)
            assertEquals(dir, file.parentFile)
            assertFalse(GfAvatarLogic.hasAvatar(file))
            assertEquals(
                GfAvatarDisplay.BUNDLED_PORTRAIT,
                GfAvatarLogic.display(
                    NovaPersonaMode.GF, file
                )
            )
            assertEquals(
                GfAvatarDisplay.ORB,
                GfAvatarLogic.display(
                    NovaPersonaMode.NORMAL, file
                )
            )
            // Empty bytes never create/overwrite.
            assertFalse(
                GfAvatarLogic.saveAvatar(dir, ByteArray(0))
            )
            assertFalse(GfAvatarLogic.hasAvatar(file))

            val bytes = byteArrayOf(1, 2, 3, 4, 5)
            assertTrue(GfAvatarLogic.saveAvatar(dir, bytes))
            assertTrue(GfAvatarLogic.hasAvatar(file))
            assertTrue(file.readBytes().contentEquals(bytes))
            assertEquals(
                GfAvatarDisplay.PORTRAIT,
                GfAvatarLogic.display(
                    NovaPersonaMode.GF, file
                )
            )
            // Normal mode stays on the orb even with a file.
            assertEquals(
                GfAvatarDisplay.ORB,
                GfAvatarLogic.display(
                    NovaPersonaMode.NORMAL, file
                )
            )
            // Replace works; no temp file left behind.
            assertTrue(
                GfAvatarLogic.saveAvatar(
                    dir, byteArrayOf(9, 9)
                )
            )
            assertEquals(2L, file.length())
            assertFalse(
                File(dir, "gf_avatar.png.tmp").exists()
            )
            // Reset deletes; second reset is a clean no-op.
            assertTrue(GfAvatarLogic.deleteAvatar(dir))
            assertFalse(file.exists())
            assertTrue(GfAvatarLogic.deleteAvatar(dir))
            assertEquals(
                GfAvatarDisplay.BUNDLED_PORTRAIT,
                GfAvatarLogic.display(
                    NovaPersonaMode.GF, file
                )
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `gf avatar fallback initial`() {
        assertEquals(
            "A", GfAvatarLogic.fallbackInitial("aisha")
        )
        assertEquals(
            "N", GfAvatarLogic.fallbackInitial("")
        )
        assertEquals(
            "N", GfAvatarLogic.fallbackInitial(null)
        )
    }
}
