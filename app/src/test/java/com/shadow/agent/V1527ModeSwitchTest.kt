package com.shadow.agent

import com.shadow.agent.brain.BrainTextCipher
import com.shadow.agent.live.LiveProtocol
import com.shadow.agent.live.ToolCall
import com.shadow.agent.live.ToolDecision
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.27 steps 2+3: bidirectional deterministic mode
 * switching (Live voice transcript + Chat text intercept),
 * switch_persona_mode tool (#66, both modes), GF phone
 * control ON by default with one-time migration, and
 * GF/Normal chat+memory separation intact.
 */
class V1527ModeSwitchTest {

    // ---- Bidirectional triggers -----------------------------------

    @Test
    fun `gf to normal triggers switch to normal`() {
        listOf(
            // Spec triggers.
            "normal mode", "simple mode", "assistant mode",
            "normal me switch", "simple me switch",
            "gf mode band", "gf band karo", "exit gf",
            // Existing phrases keep working.
            "simple mode me switch ho jao",
            "normal mode me aa jao", "normal mode on karo",
            "switch to normal mode", "exit gf mode",
            // Transcript variants.
            "Nova, normal mode please",
            "Hey Nova, simple mode me switch ho jao!",
            "normal mode mein switch karo",
            "switch karo normal mode me",
            "gf mode band kar do", "ab normal mode",
            "mujhe normal mode me jana hai"
        ).forEach {
            assertEquals(
                it, NovaPersonaMode.NORMAL,
                PersonaLogic.detectSwitch(it)
            )
        }
    }

    @Test
    fun `normal to gf triggers switch to gf`() {
        listOf(
            // Spec triggers.
            "gf mode", "girlfriend mode", "gf me switch",
            "girlfriend me switch",
            // Existing phrases keep working.
            "gf mode me switch ho jao",
            "girlfriend mode on karo", "switch to gf mode",
            "jaan mode",
            // Transcript variants.
            "Nova gf mode", "g f mode",
            "girlfriend mode mein switch karo",
            "mujhe gf mode me jana hai"
        ).forEach {
            assertEquals(
                it, NovaPersonaMode.GF,
                PersonaLogic.detectSwitch(it)
            )
        }
    }

    @Test
    fun `sentences mentioning a mode never switch`() {
        listOf(
            "gf mode kya hota hai",
            "mujhe gf mode ke baare me batao",
            "normal mode me kal kya hua tha",
            "simple mode wala phone chahiye",
            "gf mode band hai kya",
            "youtube kholo", "aaj bahut khush hun", ""
        ).forEach {
            assertNull(it, PersonaLogic.detectSwitch(it))
        }
    }

    // ---- State + persist + reconnect intent -----------------------

    @Test
    fun `switch plan persists reconnects and swaps both ways`() {
        // In GF, "simple mode me switch ho jao" / "normal
        // mode" -> NORMAL with persist + reconnect + swap.
        for (phrase in listOf(
            "simple mode me switch ho jao", "normal mode"
        )) {
            val target = PersonaLogic.detectSwitch(phrase)!!
            val plan = PersonaLogic.planSwitch(
                NovaPersonaMode.GF, target, liveActive = true
            )
            assertEquals(NovaPersonaMode.NORMAL, plan.target)
            assertTrue(plan.modeChanged)
            assertTrue(plan.persist)
            assertTrue(plan.reconnectLive)
            assertTrue(plan.swapThread)
        }
        // In Normal, "gf mode" -> GF, same guarantees.
        val gfTarget = PersonaLogic.detectSwitch("gf mode")!!
        val gfPlan = PersonaLogic.planSwitch(
            NovaPersonaMode.NORMAL, gfTarget, liveActive = true
        )
        assertEquals(NovaPersonaMode.GF, gfPlan.target)
        assertTrue(gfPlan.modeChanged)
        assertTrue(gfPlan.persist)
        assertTrue(gfPlan.reconnectLive)
        assertTrue(gfPlan.swapThread)
        // Disconnected: persist + swap now, new prompt/voice/
        // tools apply at next connect (no live reconnect).
        val offline = PersonaLogic.planSwitch(
            NovaPersonaMode.GF, NovaPersonaMode.NORMAL,
            liveActive = false
        )
        assertTrue(offline.persist)
        assertTrue(offline.swapThread)
        assertFalse(offline.reconnectLive)
        // Same mode: full no-op.
        val noop = PersonaLogic.planSwitch(
            NovaPersonaMode.GF, NovaPersonaMode.GF,
            liveActive = true
        )
        assertFalse(noop.modeChanged)
        assertFalse(noop.persist)
        assertFalse(noop.reconnectLive)
        assertFalse(noop.swapThread)
    }

    // ---- switch_persona_mode tool (66, both modes) ----------------

    private fun declaredNames(setupJson: String): List<String> =
        Json.parseToJsonElement(setupJson).jsonObject["setup"]!!
            .jsonObject["tools"]!!.jsonArray[0].jsonObject[
                "functionDeclarations"]!!.jsonArray.map {
                it.jsonObject["name"]!!.jsonPrimitive.content
            }

    @Test
    fun `66 tools declared with switch tool last and unique`() {
        val names = LiveProtocol.toolDeclarations().map {
            it.jsonObject["name"]!!.jsonPrimitive.content
        }
        assertEquals(66, names.size)
        assertEquals(66, LiveProtocol.TOOL_COUNT)
        assertEquals(names.size, names.toSet().size)
        assertEquals("switch_persona_mode", names.last())
        assertEquals(
            PersonaLogic.SWITCH_TOOL_NAME, names.last()
        )
    }

    @Test
    fun `switch tool declared in both modes and when gf gated`() {
        val normal = declaredNames(
            LiveProtocol.buildSetupJson(
                model = "gemini-live-1", voiceName = "Kore",
                personaMode = NovaPersonaMode.NORMAL,
                toolsEnabled = true
            )
        )
        assertEquals(66, normal.size)
        assertTrue("switch_persona_mode" in normal)

        val settings = PersonaSettings(mode = NovaPersonaMode.GF)
        val gf = declaredNames(
            LiveProtocol.buildSetupJson(
                model = "gemini-live-1",
                voiceName = settings.gfVoice,
                personaMode = NovaPersonaMode.GF,
                gfPrompt = GfPersonaPromptBuilder.build(settings),
                toolsEnabled = PersonaLogic.toolsEnabled(
                    NovaPersonaMode.GF,
                    settings.phoneControlInGf
                )
            )
        )
        // GF default: full 66, phone tools included.
        assertEquals(66, gf.size)
        assertTrue("switch_persona_mode" in gf)
        assertTrue("open_app" in gf)
        assertTrue("device_settings" in gf)
        assertTrue("alarm_control" in gf)

        // GF phone control toggled off: switch tool alone,
        // so she can still switch back — never trapped.
        val gated = declaredNames(
            LiveProtocol.buildSetupJson(
                model = "gemini-live-1",
                voiceName = settings.gfVoice,
                personaMode = NovaPersonaMode.GF,
                gfPrompt = GfPersonaPromptBuilder.build(settings),
                toolsEnabled = false
            )
        )
        assertEquals(listOf("switch_persona_mode"), gated)
    }

    @Test
    fun `switch tool schema has mode only, no confirmed arg`() {
        val decl = LiveProtocol.switchPersonaModeDeclaration()
        val params = decl["parameters"]!!.jsonObject
        val props = params["properties"]!!.jsonObject
        assertEquals(setOf("mode"), props.keys)
        assertFalse(props.containsKey("confirmed"))
        assertEquals(
            listOf("mode"),
            params["required"]!!.jsonArray.map {
                it.jsonPrimitive.content
            }
        )
    }

    @Test
    fun `switch tool target parsing ignores model confirmation`() {
        assertEquals(
            NovaPersonaMode.NORMAL,
            PersonaLogic.switchToolTarget(
                mapOf("mode" to "NORMAL")
            )
        )
        assertEquals(
            NovaPersonaMode.GF,
            PersonaLogic.switchToolTarget(mapOf("mode" to "gf"))
        )
        assertEquals(
            NovaPersonaMode.NORMAL,
            PersonaLogic.switchToolTarget(
                mapOf("mode" to "simple")
            )
        )
        // A model-invented confirmed=true changes nothing.
        assertEquals(
            NovaPersonaMode.NORMAL,
            PersonaLogic.switchToolTarget(
                mapOf(
                    "mode" to "NORMAL",
                    "confirmed" to "true"
                )
            )
        )
        assertNull(
            PersonaLogic.switchToolTarget(
                mapOf("mode" to "banana")
            )
        )
        assertNull(PersonaLogic.switchToolTarget(emptyMap()))
    }

    @Test
    fun `switch tool always allowed and executable`() {
        for (mode in NovaPersonaMode.entries) {
            assertTrue(
                PersonaLogic.toolAllowed(
                    "switch_persona_mode", mode,
                    phoneControlInGf = false
                )
            )
        }
        val call = ToolCall(
            id = "1", name = "switch_persona_mode",
            args = mapOf("mode" to "NORMAL")
        )
        assertNotNull(LiveProtocol.plannedActionFor(call))
        assertTrue(
            "switch_persona_mode" in
                LiveProtocol.ACCESSIBILITY_OPTIONAL_TOOLS
        )
        // No accessibility, no confirmation round-trip.
        assertEquals(
            ToolDecision.EXECUTE,
            LiveProtocol.decideTool(
                call, verdict = null,
                accessibilityAvailable = false
            ).decision
        )
    }

    // ---- GF phone control default + migration ---------------------

    @Test
    fun `gf phone control on by default and migrated once`() {
        assertTrue(PersonaSettings().phoneControlInGf)
        assertTrue(
            PersonaLogic.toolsEnabled(
                NovaPersonaMode.GF,
                PersonaSettings().phoneControlInGf
            )
        )
        assertTrue(
            PersonaLogic.toolAllowed(
                "open_app", NovaPersonaMode.GF,
                PersonaSettings().phoneControlInGf
            )
        )
        // Auto-migrate existing saved pref to true.
        assertTrue(
            PersonaLogic.migratePhoneControlInGf(
                stored = false, migrationDone = false
            )
        )
        assertTrue(
            PersonaLogic.migratePhoneControlInGf(
                stored = null, migrationDone = false
            )
        )
        // After migration the Settings toggle rules: a later
        // explicit OFF sticks.
        assertFalse(
            PersonaLogic.migratePhoneControlInGf(
                stored = false, migrationDone = true
            )
        )
        assertTrue(
            PersonaLogic.migratePhoneControlInGf(
                stored = true, migrationDone = true
            )
        )
        assertTrue(
            PersonaLogic.migratePhoneControlInGf(
                stored = null, migrationDone = true
            )
        )
    }

    @Test
    fun `gf prompt with phone control on never refuses tools`() {
        val prompt = GfPersonaPromptBuilder.build(
            PersonaSettings(mode = NovaPersonaMode.GF)
        )
        assertTrue(prompt.contains("PHONE CONTROL ON"))
        // Hard no-sexual guard verbatim in the prompt.
        assertTrue(prompt.contains(GfPersonaPromptBuilder.GUARD))
    }

    // ---- Separation intact ----------------------------------------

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
            mode: String, limit: Int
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
            mode: String, limit: Int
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
    fun `chat memory scope separation intact with gf tools on`() =
        runBlocking {
            // Memory scopes: GF_ONLY never in Normal and
            // NORMAL_ONLY never in GF; shared prefs in both.
            assertFalse(
                PersonaScope.GF_ONLY
                    .visibleIn(NovaPersonaMode.NORMAL)
            )
            assertTrue(
                PersonaScope.GF_ONLY
                    .visibleIn(NovaPersonaMode.GF)
            )
            assertFalse(
                PersonaScope.NORMAL_ONLY
                    .visibleIn(NovaPersonaMode.GF)
            )
            assertTrue(
                PersonaScope.NORMAL_ONLY
                    .visibleIn(NovaPersonaMode.NORMAL)
            )
            assertTrue(
                PersonaScope.SHARED_PREFS
                    .visibleIn(NovaPersonaMode.NORMAL)
            )
            assertTrue(
                PersonaScope.SHARED_PREFS
                    .visibleIn(NovaPersonaMode.GF)
            )
            // Chat + voice threads stay partitioned even
            // though GF now runs phone tools.
            val repo = PersonaChatRepository(
                FakeChatDao(), FakeCipher()
            ) { 1_000L }
            repo.appendChat(
                NovaPersonaMode.NORMAL, true, "youtube kholo"
            )
            repo.appendChat(
                NovaPersonaMode.GF, true, "youtube kholo jaan"
            )
            repo.appendVoiceLog(
                NovaPersonaMode.GF, true, "alarm laga do"
            )
            assertEquals(
                listOf("youtube kholo"),
                repo.chatHistory(NovaPersonaMode.NORMAL)
                    .map { it.text }
            )
            assertEquals(
                listOf("youtube kholo jaan"),
                repo.chatHistory(NovaPersonaMode.GF)
                    .map { it.text }
            )
            assertTrue(
                repo.voiceLogs(NovaPersonaMode.NORMAL)
                    .isEmpty()
            )
            assertEquals(
                listOf("alarm laga do"),
                repo.voiceLogs(NovaPersonaMode.GF)
                    .map { it.text }
            )
        }
}
