package com.shadow.agent

import com.shadow.agent.live.LiveProtocol
import com.shadow.agent.live.ToolCall
import com.shadow.agent.live.ToolDecision
import com.shadow.agent.study.StudyProfile
import com.shadow.agent.study.StudyProfileStore
import com.shadow.agent.study.StudyPrompt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** Pure JSON / completeness / prompt-switching tests (no Android). */
class StudyProfileTest {

    private val complete = StudyProfile(
        classOrLevel = "Class 10",
        subjects = listOf("Maths", "Science"),
        currentTopic = "Trigonometry",
        weakAreas = listOf("Geometry proofs"),
        language = "Hinglish"
    )

    @Test
    fun `json roundtrip preserves profile`() {
        val json = StudyProfile.encode(complete)
        assertTrue(json.contains("\"classOrLevel\":\"Class 10\""))
        assertEquals(complete, StudyProfile.decode(json))
        assertEquals(complete, StudyProfile.decode(complete.toJson()))
    }

    @Test
    fun `decode of null blank or corrupt is null (reset semantics)`() {
        assertNull(StudyProfile.decode(null))
        assertNull(StudyProfile.decode(""))
        assertNull(StudyProfile.decode("   "))
        assertNull(StudyProfile.decode("{not json"))
        assertNull(StudyProfile.decode("[1,2]"))
    }

    @Test
    fun `encode normalizes messy input`() {
        val messy = StudyProfile(
            classOrLevel = "  Class 10 ",
            subjects = listOf(" Maths ", "", "Maths", "Science"),
            currentTopic = " Trigonometry ",
            weakAreas = listOf(" ", "Geometry proofs"),
            language = " Hinglish "
        )
        assertEquals(complete, StudyProfile.decode(messy.toJson()))
        assertEquals(complete, messy.normalized())
    }

    @Test
    fun `isComplete needs level subject-or-topic and language`() {
        assertTrue(complete.isComplete)
        assertFalse(StudyProfile().isComplete)
        assertFalse(complete.copy(classOrLevel = " ").isComplete)
        assertFalse(
            complete.copy(subjects = emptyList(), currentTopic = "")
                .isComplete
        )
        // Topic alone (no subject list) is enough to teach.
        assertTrue(complete.copy(subjects = emptyList()).isComplete)
        assertFalse(complete.copy(language = "").isComplete)
        // Weak areas are optional.
        assertTrue(complete.copy(weakAreas = emptyList()).isComplete)
    }

    @Test
    fun `tool args parse comma separated lists`() {
        val profile = StudyProfile.fromToolArgs(
            mapOf(
                "classOrLevel" to "Class 10",
                "subjects" to "Maths, Science",
                "currentTopic" to "Trigonometry",
                "weakAreas" to "Geometry proofs; Algebra",
                "language" to "Hinglish"
            )
        )
        assertEquals(
            complete.copy(
                weakAreas = listOf("Geometry proofs", "Algebra")
            ),
            profile
        )
        assertTrue(profile.summary().contains("Class 10"))
        assertTrue(profile.summary().contains("Hinglish"))
    }

    @Test
    fun `normal prompt is Nova identity with autonomy rules`() {
        val prompt = StudyPrompt.systemInstruction(null, studyMode = false)
        assertTrue(
            prompt.startsWith(
                "You are Nova, an AI personal companion and Android " +
                    "assistant built by Dark Shadow"
            )
        )
        assertTrue(prompt.contains("NEVER tell the user to tap"))
        assertTrue(prompt.contains("submit=true"))
        assertTrue(prompt.contains("get_screen_elements"))
        assertFalse(prompt.contains("ONE question at a time"))
        assertEquals(prompt, LiveProtocol.SYSTEM_INSTRUCTION)
    }

    @Test
    fun `study prompt with profile has teacher loop`() {
        val prompt = StudyPrompt.systemInstruction(complete, studyMode = true)
        assertTrue(prompt.contains("You are Nova"))
        assertTrue(prompt.contains("built by Dark Shadow"))
        assertTrue(prompt.contains("ONE question at a time"))
        assertTrue(prompt.contains("what is right"))
        assertTrue(prompt.contains("what is missing or wrong"))
        assertTrue(prompt.contains("ideal answer framing step by step"))
        assertTrue(prompt.contains("next question"))
        assertTrue(prompt.contains("Class 10"))
        assertTrue(prompt.contains("Trigonometry"))
        assertTrue(prompt.contains("Hinglish"))
        assertFalse(prompt.contains("FIRST-TIME SETUP"))
    }

    @Test
    fun `study prompt without profile asks first-time questions`() {
        for (profile in listOf<StudyProfile?>(
            null,
            StudyProfile(),
            complete.copy(language = "")
        )) {
            val prompt = StudyPrompt.systemInstruction(
                profile, studyMode = true
            )
            assertTrue(prompt.contains("You are Nova"))
            assertTrue(prompt.contains("class, course or exam"))
            assertTrue(prompt.contains("subject and topic"))
            assertTrue(prompt.contains("Hindi, Hinglish, or English"))
            assertTrue(prompt.contains("save_study_profile"))
            // Teacher loop included so teaching starts right after save.
            assertTrue(prompt.contains("ONE question at a time"))
        }
    }

    @Test
    fun `setup json switches instruction and declares 12 tools`() {
        fun setupText(studyMode: Boolean, profile: StudyProfile?): String {
            val setup = Json.parseToJsonElement(
                LiveProtocol.buildSetupJson(
                    "gemini-4-live", "Kore",
                    studyMode = studyMode, profile = profile
                )
            ).jsonObject["setup"]!!.jsonObject
            val names = setup["tools"]!!.jsonArray[0].jsonObject[
                "functionDeclarations"]!!.jsonArray.map {
                it.jsonObject["name"]!!.jsonPrimitive.content
            }
            assertEquals(12, names.size)
            assertEquals("save_study_profile", names.last())
            return setup["systemInstruction"]!!.jsonObject["parts"]!!
                .jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        }
        assertTrue(setupText(false, null).contains("You are Nova"))
        assertFalse(
            setupText(false, null).contains("ONE question at a time")
        )
        assertTrue(
            setupText(true, complete).contains("ONE question at a time")
        )
        assertTrue(
            setupText(true, null).contains("save_study_profile")
        )
        // Existing 2-arg / 3-arg calls still compile and stay normal.
        val legacy = Json.parseToJsonElement(
            LiveProtocol.buildSetupJson("gemini-4-live", "Kore", false)
        ).jsonObject["setup"]!!.jsonObject
        assertTrue(
            legacy["systemInstruction"]!!.jsonObject["parts"]!!
                .jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
                .contains("You are Nova")
        )
    }

    @Test
    fun `save_study_profile executes without accessibility`() {
        val call = ToolCall(
            "call-9", "save_study_profile",
            mapOf(
                "classOrLevel" to "Class 10",
                "subjects" to "Maths",
                "language" to "Hindi"
            )
        )
        assertTrue(LiveProtocol.plannedActionFor(call) != null)
        assertEquals(
            ToolDecision.EXECUTE,
            LiveProtocol.decideTool(call, null, false).decision
        )
        val declaration = LiveProtocol.toolDeclarations()
            .map { it.jsonObject }
            .first {
                it["name"]?.jsonPrimitive?.content == "save_study_profile"
            }
        val props = declaration["parameters"]!!.jsonObject[
            "properties"]!!.jsonObject
        assertEquals(
            setOf(
                "classOrLevel", "subjects", "currentTopic",
                "weakAreas", "language"
            ),
            props.keys
        )
        assertTrue(
            props.values.all {
                it.jsonObject["type"]?.jsonPrimitive?.content == "STRING"
            }
        )
    }
}

/** Store persistence: save / load / reset / isComplete. */
@RunWith(RobolectricTestRunner::class)
class StudyProfileStoreTest {

    @Test
    fun `save load reset roundtrip`() {
        val store = StudyProfileStore(RuntimeEnvironment.getApplication())
        store.reset()
        assertNull(store.load())
        assertFalse(store.isComplete())

        val profile = StudyProfile(
            classOrLevel = "Class 10",
            subjects = listOf("Maths", "Science"),
            currentTopic = "Trigonometry",
            weakAreas = listOf("Geometry proofs"),
            language = "Hinglish"
        )
        assertEquals(profile, store.save(profile))
        assertEquals(profile, store.load())
        assertTrue(store.isComplete())

        store.reset()
        assertNull(store.load())
        assertFalse(store.isComplete())
    }
}
