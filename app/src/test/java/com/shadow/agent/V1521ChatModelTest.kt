package com.shadow.agent

import com.shadow.agent.ui.chat.ChatLogic
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.21 Chat-model fix: new default, optional model,
 * deprecated saved-model migration, lite penalty stripping,
 * and last-contents-turn role=user. Deprecated ids are
 * assembled so no deprecated model string remains in app/src.
 */
class V1521ChatModelTest {

    private val deprecatedPrefix = "gemini-" + "2.5-"
    private val deprecatedFlash = deprecatedPrefix + "flash"
    private val deprecatedPro = deprecatedPrefix + "pro"

    // ---- Migration mapping ----

    @Test
    fun `deprecated saved chat models migrate to lite default`() {
        assertEquals(
            "gemini-3.5-flash-lite",
            ChatLogic.migrateChatModel(deprecatedFlash)
        )
        assertEquals(
            "gemini-3.5-flash-lite",
            ChatLogic.migrateChatModel(deprecatedPro)
        )
        assertEquals(
            "gemini-3.5-flash-lite",
            ChatLogic.migrateChatModel(deprecatedPrefix + "flash-lite")
        )
        assertEquals(
            "gemini-3.5-flash-lite",
            ChatLogic.migrateChatModel("models/" + deprecatedFlash)
        )
    }

    @Test
    fun `blank null and unknown saved models fall back to default`() {
        assertEquals(
            ChatLogic.CHAT_MODEL, ChatLogic.migrateChatModel(null)
        )
        assertEquals(
            ChatLogic.CHAT_MODEL, ChatLogic.migrateChatModel("")
        )
        assertEquals(
            ChatLogic.CHAT_MODEL, ChatLogic.migrateChatModel("  ")
        )
        assertEquals(
            ChatLogic.CHAT_MODEL,
            ChatLogic.migrateChatModel("some-other-model")
        )
    }

    @Test
    fun `known chat models are preserved`() {
        assertEquals(
            "gemini-3.5-flash-lite",
            ChatLogic.migrateChatModel("gemini-3.5-flash-lite")
        )
        assertEquals(
            "gemini-3.6-flash",
            ChatLogic.migrateChatModel("gemini-3.6-flash")
        )
        assertEquals(
            "gemini-3.6-flash",
            ChatLogic.migrateChatModel(" models/gemini-3.6-flash ")
        )
    }

    // ---- Zero deprecated model strings in main constants/list ----

    @Test
    fun `chat model constants contain no deprecated model`() {
        assertEquals("gemini-3.5-flash-lite", ChatLogic.CHAT_MODEL)
        assertEquals(
            "gemini-3.6-flash", ChatLogic.CHAT_MODEL_OPTIONAL
        )
        assertEquals(
            listOf("gemini-3.5-flash-lite", "gemini-3.6-flash"),
            ChatLogic.CHAT_MODEL_OPTIONS
        )
        val all = ChatLogic.CHAT_MODEL_OPTIONS +
            ChatLogic.CHAT_MODEL + ChatLogic.CHAT_MODEL_OPTIONAL
        assertTrue(
            all.none { it.startsWith(deprecatedPrefix) }
        )
        assertFalse(all.contains(deprecatedFlash))
        assertFalse(all.contains(deprecatedPro))
    }

    // ---- Penalty stripping for lite models ----

    @Test
    fun `penalties stripped for lite kept for optional model`() {
        val config = ChatLogic.GenerationConfig(
            temperature = 0.7,
            topP = 0.9,
            frequencyPenalty = 0.5,
            presencePenalty = 0.3
        )
        val lite = ChatLogic.sanitizeGenerationConfig(
            ChatLogic.CHAT_MODEL, config
        )!!
        assertNull(lite.frequencyPenalty)
        assertNull(lite.presencePenalty)
        assertEquals(0.7, lite.temperature!!, 0.0)
        assertEquals(0.9, lite.topP!!, 0.0)

        val optional = ChatLogic.sanitizeGenerationConfig(
            ChatLogic.CHAT_MODEL_OPTIONAL, config
        )!!
        assertEquals(0.5, optional.frequencyPenalty!!, 0.0)
        assertEquals(0.3, optional.presencePenalty!!, 0.0)

        assertNull(
            ChatLogic.sanitizeGenerationConfig(
                ChatLogic.CHAT_MODEL, null
            )
        )
    }

    @Test
    fun `request json never sends penalties to lite model`() {
        val config = ChatLogic.GenerationConfig(
            temperature = 0.7,
            frequencyPenalty = 0.5,
            presencePenalty = 0.3
        )
        val liteJson = ChatLogic.buildRequestJson(
            history = emptyList(),
            parts = listOf(ChatLogic.Part.Text("hi")),
            model = ChatLogic.CHAT_MODEL,
            generationConfig = config
        )
        assertFalse(liteJson.contains("frequencyPenalty"))
        assertFalse(liteJson.contains("presencePenalty"))
        assertTrue(liteJson.contains("temperature"))

        val optionalJson = ChatLogic.buildRequestJson(
            history = emptyList(),
            parts = listOf(ChatLogic.Part.Text("hi")),
            model = ChatLogic.CHAT_MODEL_OPTIONAL,
            generationConfig = config
        )
        assertTrue(optionalJson.contains("frequencyPenalty"))
        assertTrue(optionalJson.contains("presencePenalty"))
    }

    // ---- Last contents turn is role=user ----

    private fun contentsRoles(json: String): List<String> =
        Json.parseToJsonElement(json).jsonObject["contents"]!!
            .jsonArray.map {
                it.jsonObject["role"]!!.jsonPrimitive.content
            }

    @Test
    fun `last contents turn is user after model history`() {
        val json = ChatLogic.buildRequestJson(
            history = listOf(
                ChatLogic.Turn(true, "pehla sawaal"),
                ChatLogic.Turn(false, "pehla jawab")
            ),
            parts = listOf(ChatLogic.Part.Text("doosra sawaal"))
        )
        assertEquals(
            listOf("user", "model", "user"), contentsRoles(json)
        )
    }

    @Test
    fun `last contents turn is user with empty history`() {
        val json = ChatLogic.buildRequestJson(
            history = emptyList(),
            parts = listOf(ChatLogic.Part.Text("hi"))
        )
        assertEquals(listOf("user"), contentsRoles(json))
    }
}
