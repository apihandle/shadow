package com.shadow.agent

import com.shadow.agent.brain.BrainLogic
import com.shadow.agent.brain.BrainMemory
import com.shadow.agent.brain.BrainMemoryDao
import com.shadow.agent.brain.BrainMemoryEntity
import com.shadow.agent.brain.BrainTextCipher
import com.shadow.agent.brain.NovaBrainRepository
import com.shadow.agent.live.LiveProtocol
import com.shadow.agent.persona.GfPersonaPromptBuilder
import com.shadow.agent.persona.NovaPersonaMode
import com.shadow.agent.persona.PersonaChatDao
import com.shadow.agent.persona.PersonaChatMessageEntity
import com.shadow.agent.persona.PersonaChatRepository
import com.shadow.agent.persona.PersonaLogic
import com.shadow.agent.persona.PersonaScope
import com.shadow.agent.persona.PersonaSettings
import com.shadow.agent.persona.PersonaVoiceLogEntity
import com.shadow.agent.security.VaultCrypto
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Nova Persona & GF Mode (v1.5.23): switch detection both
 * ways, chat isolation, memory isolation, tool gating,
 * clear-GF leaves Normal untouched, prompt training +
 * no-sexual-content guard.
 */
class V1523PersonaTest {

    // ---- Switch detection ----------------------------------------

    @Test
    fun `gf to normal phrases switch to normal`() {
        listOf(
            "simple mode me switch ho jao",
            "normal mode me aa jao",
            "normal mode on karo",
            "simple mode",
            "assistant mode",
            "switch to normal mode",
            "exit gf mode",
            "Nova, simple mode me switch ho jao please",
            "Hey Nova, normal mode me aa jao!"
        ).forEach {
            assertEquals(
                it, NovaPersonaMode.NORMAL,
                PersonaLogic.detectSwitch(it)
            )
        }
    }

    @Test
    fun `normal to gf phrases switch to gf`() {
        listOf(
            "gf mode me switch ho jao",
            "girlfriend mode on karo",
            "gf mode",
            "girlfriend mode",
            "switch to gf mode",
            "jaan mode",
            "Nova gf mode me switch ho jao"
        ).forEach {
            assertEquals(
                it, NovaPersonaMode.GF,
                PersonaLogic.detectSwitch(it)
            )
        }
    }

    @Test
    fun `sentences mentioning a mode do not switch`() {
        listOf(
            "gf mode kya hota hai",
            "mujhe gf mode ke baare me batao",
            "normal mode me kal kya hua tha",
            "simple mode wala phone chahiye",
            "aaj bahut khush hun",
            ""
        ).forEach {
            assertNull(it, PersonaLogic.detectSwitch(it))
        }
    }

    // ---- Defaults / settings --------------------------------------

    @Test
    fun `persona defaults are spec defaults`() {
        val settings = PersonaSettings()
        assertEquals(NovaPersonaMode.NORMAL, settings.mode)
        assertTrue(settings.autoRemember)
        // v1.5.27: GF phone control ON by default.
        assertTrue(settings.phoneControlInGf)
        assertFalse(settings.biometricProtectGfChat)
        assertEquals(
            NovaPersonaMode.NORMAL,
            NovaPersonaMode.decode("junk")
        )
        assertEquals(
            PersonaScope.SHARED_PREFS,
            PersonaScope.decode(null)
        )
    }

    // ---- Tool gating ----------------------------------------------

    @Test
    fun `gf tools on by default, toggle off gates phone tools`() {
        // Default settings: GF exposes tools.
        assertTrue(
            PersonaLogic.toolsEnabled(
                NovaPersonaMode.GF,
                PersonaSettings().phoneControlInGf
            )
        )
        assertFalse(
            PersonaLogic.toolsEnabled(NovaPersonaMode.GF, false)
        )
        assertTrue(
            PersonaLogic.toolsEnabled(NovaPersonaMode.GF, true)
        )
        assertTrue(
            PersonaLogic.toolsEnabled(
                NovaPersonaMode.NORMAL, false
            )
        )
        assertFalse(
            PersonaLogic.toolAllowed(
                "open_app", NovaPersonaMode.GF, false
            )
        )
        assertTrue(
            PersonaLogic.toolAllowed(
                "open_app", NovaPersonaMode.GF, true
            )
        )
    }

    @Test
    fun `gf setup declares full tools by default, switch-only when off`() {
        val settings = PersonaSettings(
            mode = NovaPersonaMode.GF
        )
        val setup = LiveProtocol.buildSetupJson(
            model = "gemini-live-1",
            voiceName = settings.gfVoice,
            personaMode = NovaPersonaMode.GF,
            gfPrompt = GfPersonaPromptBuilder.build(settings),
            toolsEnabled = PersonaLogic.toolsEnabled(
                NovaPersonaMode.GF, settings.phoneControlInGf
            )
        )
        // v1.5.27 default: full 66 tools in GF setup.
        assertTrue(setup.contains("functionDeclarations"))
        assertTrue(setup.contains("switch_persona_mode"))
        assertTrue(setup.contains("open_app"))
        assertTrue(setup.contains("GF mode"))
        // Toggled off: only switch_persona_mode declared.
        val gated = LiveProtocol.buildSetupJson(
            model = "gemini-live-1",
            voiceName = settings.gfVoice,
            personaMode = NovaPersonaMode.GF,
            gfPrompt = GfPersonaPromptBuilder.build(settings),
            toolsEnabled = false
        )
        assertTrue(gated.contains("switch_persona_mode"))
        assertFalse(gated.contains("\"open_app\""))
        // Phone control ON re-declares all tools.
        val withTools = LiveProtocol.buildSetupJson(
            model = "gemini-live-1",
            voiceName = settings.gfVoice,
            personaMode = NovaPersonaMode.GF,
            gfPrompt = GfPersonaPromptBuilder.build(settings),
            toolsEnabled = true
        )
        assertTrue(withTools.contains("functionDeclarations"))
        assertEquals(
            66, LiveProtocol.toolDeclarations().size
        )
    }

    // ---- Prompt training + guard ----------------------------------

    @Test
    fun `gf prompt has training and no-sexual guard`() {
        val prompt = GfPersonaPromptBuilder.build(
            PersonaSettings(
                mode = NovaPersonaMode.GF,
                gfName = "Aisha",
                userNickname = "Viku"
            ),
            moodNote = PersonaLogic.lastMoodNote(
                listOf("aaj bahut udaas hun")
            )
        )
        // Training: emotional range, jokes, likes, Hinglish.
        listOf(
            "Aisha", "Viku", "Hinglish", "sad", "khush",
            "jokes", "majak", "pasand", "MOOD CONTINUITY",
            "udaas"
        ).forEach {
            assertTrue(it, prompt.contains(it, ignoreCase = true))
        }
        // Hard limit guard, stated and deflecting.
        assertTrue(prompt.contains("HARD LIMIT"))
        assertTrue(prompt.contains("Class 10"))
        assertTrue(
            prompt.contains("NEVER sexual", ignoreCase = true)
        )
        assertTrue(
            prompt.contains("deflect", ignoreCase = true)
        )
        // No erotic content in the prompt itself.
        listOf("erotic roleplay", "seductive", "intimate touch")
            .forEach {
                assertFalse(
                    prompt.contains(it, ignoreCase = true)
                )
            }
    }

    @Test
    fun `mood continuity reads last emotional turn`() {
        assertTrue(
            PersonaLogic.lastMoodNote(
                listOf("mast din tha", "aaj udaas hun")
            )!!.contains("udaas")
        )
        assertTrue(
            PersonaLogic.lastMoodNote(
                listOf("aaj bahut khush hun")
            )!!.contains("khush")
        )
        assertNull(
            PersonaLogic.lastMoodNote(listOf("youtube kholo"))
        )
    }

    // ---- Chat isolation -------------------------------------------

    private class FakeCipher : BrainTextCipher {
        override fun encrypt(plaintext: String) =
            VaultCrypto.Sealed("iv", "enc:$plaintext")

        override fun decrypt(
            sealed: VaultCrypto.Sealed
        ): String? =
            sealed.cipherBase64.removePrefix("enc:")
                .takeIf { sealed.cipherBase64.startsWith("enc:") }
    }

    private class FakeChatDao : PersonaChatDao {
        val chats = mutableListOf<PersonaChatMessageEntity>()
        val logs = mutableListOf<PersonaVoiceLogEntity>()
        private var nextId = 1L

        override suspend fun chatForMode(
            mode: String,
            limit: Int
        ) = chats.filter { it.personaMode == mode }
            .sortedBy { it.id }.take(limit)

        override suspend fun insertChat(
            entity: PersonaChatMessageEntity
        ): Long {
            val id = nextId++
            chats += entity.copy(id = id)
            return id
        }

        override suspend fun deleteChatForMode(
            mode: String
        ): Int {
            val before = chats.size
            chats.removeAll { it.personaMode == mode }
            return before - chats.size
        }

        override suspend fun voiceLogsForMode(
            mode: String,
            limit: Int
        ) = logs.filter { it.personaMode == mode }
            .sortedByDescending { it.id }.take(limit)

        override suspend fun insertVoiceLog(
            entity: PersonaVoiceLogEntity
        ): Long {
            val id = nextId++
            logs += entity.copy(id = id)
            return id
        }

        override suspend fun deleteVoiceLogsForMode(
            mode: String
        ): Int {
            val before = logs.size
            logs.removeAll { it.personaMode == mode }
            return before - logs.size
        }
    }

    @Test
    fun `chat and voice logs are isolated per mode`() =
        runBlocking {
            val repo = PersonaChatRepository(
                FakeChatDao(), FakeCipher()
            ) { 1_000L }
            repo.appendChat(
                NovaPersonaMode.NORMAL, true, "youtube kholo"
            )
            repo.appendChat(
                NovaPersonaMode.GF, true, "aaj udaas hun"
            )
            repo.appendChat(
                NovaPersonaMode.GF, false, "main hun na"
            )
            repo.appendVoiceLog(
                NovaPersonaMode.NORMAL, true, "torch on karo"
            )
            repo.appendVoiceLog(
                NovaPersonaMode.GF, true, "joke sunao"
            )

            val normalChat =
                repo.chatHistory(NovaPersonaMode.NORMAL)
            val gfChat = repo.chatHistory(NovaPersonaMode.GF)
            assertEquals(
                listOf("youtube kholo"),
                normalChat.map { it.text }
            )
            assertEquals(
                listOf("aaj udaas hun", "main hun na"),
                gfChat.map { it.text }
            )
            assertEquals(
                listOf("torch on karo"),
                repo.voiceLogs(NovaPersonaMode.NORMAL)
                    .map { it.text }
            )
            assertEquals(
                listOf("joke sunao"),
                repo.voiceLogs(NovaPersonaMode.GF)
                    .map { it.text }
            )
        }

    @Test
    fun `clear gf chat leaves normal untouched`() =
        runBlocking {
            val repo = PersonaChatRepository(
                FakeChatDao(), FakeCipher()
            ) { 1_000L }
            repo.appendChat(
                NovaPersonaMode.NORMAL, true, "normal baat"
            )
            repo.appendChat(
                NovaPersonaMode.GF, true, "gf baat"
            )
            repo.appendVoiceLog(
                NovaPersonaMode.NORMAL, true, "normal voice"
            )
            repo.appendVoiceLog(
                NovaPersonaMode.GF, true, "gf voice"
            )
            repo.clearMode(NovaPersonaMode.GF)
            assertTrue(
                repo.chatHistory(NovaPersonaMode.GF).isEmpty()
            )
            assertTrue(
                repo.voiceLogs(NovaPersonaMode.GF).isEmpty()
            )
            assertEquals(
                1,
                repo.chatHistory(NovaPersonaMode.NORMAL).size
            )
            assertEquals(
                1,
                repo.voiceLogs(NovaPersonaMode.NORMAL).size
            )
        }

    // ---- Memory isolation -----------------------------------------

    private class FakeBrainDao : BrainMemoryDao {
        val rows = mutableListOf<BrainMemoryEntity>()
        private var nextId = 1L

        override suspend fun all() = rows.toList()

        override suspend fun insert(
            entity: BrainMemoryEntity
        ): Long {
            val id = nextId++
            rows += entity.copy(id = id)
            return id
        }

        override suspend fun update(
            entity: BrainMemoryEntity
        ) {
            val index = rows.indexOfFirst { it.id == entity.id }
            if (index >= 0) rows[index] = entity
        }

        override suspend fun deleteById(id: Long): Int {
            val before = rows.size
            rows.removeAll { it.id == id }
            return before - rows.size
        }

        override suspend fun deleteAll() = rows.clear()

        override suspend fun deleteByScope(scope: String): Int {
            val before = rows.size
            rows.removeAll { it.personaScope == scope }
            return before - rows.size
        }

        override suspend fun count() = rows.size
    }

    @Test
    fun `gf memory never injects into normal`() = runBlocking {
        val repo = NovaBrainRepository(
            FakeBrainDao(), FakeCipher()
        ) { 1_000L }
        repo.upsert(
            "PREFERENCE", "User likes lo-fi",
            personaScope = PersonaScope.GF_ONLY
        )
        repo.upsert(
            "PROFILE", "User is in class 10",
            personaScope = PersonaScope.SHARED_PREFS
        )
        repo.upsert(
            "INSTRUCTION", "Always open YouTube first",
            personaScope = PersonaScope.NORMAL_ONLY
        )

        val normalContext = repo.refreshContext(
            "", NovaPersonaMode.NORMAL
        )
        assertFalse(normalContext.contains("lo-fi"))
        assertTrue(normalContext.contains("class 10"))
        assertTrue(normalContext.contains("YouTube"))

        val gfContext = repo.refreshContext(
            "", NovaPersonaMode.GF
        )
        assertTrue(gfContext.contains("GF BRAIN"))
        assertTrue(gfContext.contains("lo-fi"))
        assertTrue(gfContext.contains("class 10"))
        assertFalse(gfContext.contains("YouTube"))

        // Brain tab search is scoped the same way.
        assertTrue(
            repo.search("lo-fi", mode = NovaPersonaMode.NORMAL)
                .isEmpty()
        )
        assertEquals(
            1,
            repo.search("lo-fi", mode = NovaPersonaMode.GF).size
        )
    }

    @Test
    fun `clear gf memory leaves normal and shared`() =
        runBlocking {
            val repo = NovaBrainRepository(
                FakeBrainDao(), FakeCipher()
            ) { 1_000L }
            repo.upsert(
                "PREFERENCE", "User likes lo-fi",
                personaScope = PersonaScope.GF_ONLY
            )
            repo.upsert(
                "PROFILE", "User is in class 10",
                personaScope = PersonaScope.SHARED_PREFS
            )
            repo.upsert(
                "INSTRUCTION", "Always open YouTube first",
                personaScope = PersonaScope.NORMAL_ONLY
            )
            assertEquals(
                1, repo.wipeScope(PersonaScope.GF_ONLY)
            )
            val normal = repo.refreshContext(
                "", NovaPersonaMode.NORMAL
            )
            assertTrue(normal.contains("class 10"))
            assertTrue(normal.contains("YouTube"))
            assertFalse(
                repo.refreshContext("", NovaPersonaMode.GF)
                    .contains("lo-fi")
            )
        }

    @Test
    fun `gf extraction parse is gf only and safe`() {
        val candidates = BrainLogic.parseGfExtraction(
            "ye raha: [{\"category\":\"PREFERENCE\"," +
                "\"text\":\"User likes lo-fi\"}," +
                "{\"category\":\"OBSERVATION\"," +
                "\"text\":\"User ka inside joke: pankha\"}]"
        )
        assertEquals(2, candidates.size)
        assertTrue(
            candidates.all {
                it.personaScope == PersonaScope.GF_ONLY
            }
        )
        assertTrue(
            BrainLogic.parseGfExtraction("koi json nahi")
                .isEmpty()
        )
        assertTrue(
            BrainLogic.gfExtractionPrompt(listOf("hi"))
                .contains("inside jokes")
        )
    }

    @Test
    fun `scope visibility matrix`() {
        assertTrue(
            PersonaScope.SHARED_PREFS
                .visibleIn(NovaPersonaMode.NORMAL)
        )
        assertTrue(
            PersonaScope.SHARED_PREFS
                .visibleIn(NovaPersonaMode.GF)
        )
        assertFalse(
            PersonaScope.GF_ONLY
                .visibleIn(NovaPersonaMode.NORMAL)
        )
        assertTrue(
            PersonaScope.GF_ONLY.visibleIn(NovaPersonaMode.GF)
        )
        assertTrue(
            PersonaScope.NORMAL_ONLY
                .visibleIn(NovaPersonaMode.NORMAL)
        )
        assertFalse(
            PersonaScope.NORMAL_ONLY
                .visibleIn(NovaPersonaMode.GF)
        )
        // Context builder honours the same matrix directly.
        val memories = listOf(
            BrainMemory(
                1, "PREFERENCE", "User likes lo-fi",
                false, 0.9f, 1_000L, PersonaScope.GF_ONLY
            )
        )
        assertEquals(
            "",
            BrainLogic.contextBlockFrom(
                memories, "", 2_000L,
                mode = NovaPersonaMode.NORMAL
            )
        )
        assertTrue(
            BrainLogic.contextBlockFrom(
                memories, "", 2_000L, mode = NovaPersonaMode.GF
            ).contains("lo-fi")
        )
    }
}
