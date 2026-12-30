package com.shadow.agent

import com.shadow.agent.backup.BackupLogic
import com.shadow.agent.focus.FocusLogic
import com.shadow.agent.live.LiveProtocol
import com.shadow.agent.live.ToolCall
import com.shadow.agent.ocr.OcrFrameHolder
import com.shadow.agent.ocr.OcrLogic
import com.shadow.agent.study.Flashcard
import com.shadow.agent.study.StudyProfile
import com.shadow.agent.superassistant.SuperAssistantLogic
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.7: on-device OCR redaction/fallback, Focus Insights
 * AppOps branching + midnight aggregation, .novabak secret
 * stripping / 1 MB cap / malformed rejection, 42-tool set.
 */
class V157LogicTest {

    // ---- OCR -----------------------------------------------------

    @Test
    fun `ocr source and script parsing`() {
        assertEquals(
            OcrLogic.Source.SCREEN, OcrLogic.parseSource(null)
        )
        assertEquals(
            OcrLogic.Source.SCREEN, OcrLogic.parseSource("screen")
        )
        assertEquals(
            OcrLogic.Source.CAMERA, OcrLogic.parseSource("camera")
        )
        assertEquals(
            OcrLogic.Source.SHARED, OcrLogic.parseSource("shared")
        )
        assertEquals(
            OcrLogic.Source.SCREEN, OcrLogic.parseSource("bogus")
        )
        assertEquals(
            OcrLogic.Script.LATIN, OcrLogic.parseScript(null)
        )
        assertEquals(
            OcrLogic.Script.DEVANAGARI,
            OcrLogic.parseScript("devanagari")
        )
        assertEquals(
            OcrLogic.Script.DEVANAGARI,
            OcrLogic.parseScript("hindi")
        )
    }

    @Test
    fun `ocr text redacts otp card upi and password`() {
        val raw = "Chapter 4 notes. OTP is 482910. " +
            "Card 4111 1111 1111 1111. Pay vikash@okhdfcbank. " +
            "password is hunter2. Photosynthesis samjhao."
        val out = OcrLogic.redactExtractedText(raw)
        assertFalse(out.contains("482910"))
        assertFalse(out.contains("4111"))
        assertFalse(out.contains("vikash@okhdfcbank"))
        assertFalse(out.contains("hunter2"))
        assertTrue(out.contains("[REDACTED]"))
        // Ordinary study text survives untouched.
        assertTrue(out.contains("Photosynthesis samjhao"))
        assertTrue(out.contains("Chapter 4 notes"))
    }

    @Test
    fun `ocr fallback only when model unavailable or failed`() {
        assertTrue(
            OcrLogic.shouldFallbackToVision(
                OcrLogic.OutcomeKind.MODEL_UNAVAILABLE
            )
        )
        assertTrue(
            OcrLogic.shouldFallbackToVision(
                OcrLogic.OutcomeKind.FAILED
            )
        )
        assertFalse(
            OcrLogic.shouldFallbackToVision(
                OcrLogic.OutcomeKind.TEXT
            )
        )
        // Empty OCR is honest, no vision tokens spent.
        assertFalse(
            OcrLogic.shouldFallbackToVision(
                OcrLogic.OutcomeKind.EMPTY
            )
        )
        assertEquals(
            OcrLogic.OutcomeKind.MODEL_UNAVAILABLE,
            OcrLogic.classify(null, failed = true,
                modelUnavailable = true)
        )
        assertEquals(
            OcrLogic.OutcomeKind.EMPTY,
            OcrLogic.classify("  ", failed = false,
                modelUnavailable = false)
        )
        assertTrue(
            OcrLogic.looksLikeModelUnavailable(
                "MlKitException: Model not downloaded yet"
            )
        )
        assertFalse(
            OcrLogic.looksLikeModelUnavailable(
                "MlKitException: image too small"
            )
        )
    }

    @Test
    fun `ocr frame holder is one-shot and expires`() {
        OcrFrameHolder.clear()
        val jpeg = byteArrayOf(1, 2, 3)
        OcrFrameHolder.deposit(
            OcrLogic.Source.CAMERA, jpeg, nowMs = 1_000L
        )
        val taken = OcrFrameHolder.take(
            OcrLogic.Source.CAMERA, nowMs = 2_000L
        )
        assertNotNull(taken)
        assertEquals(3, taken!!.size)
        // Consumed: second take is empty.
        assertNull(
            OcrFrameHolder.take(
                OcrLogic.Source.CAMERA, nowMs = 2_000L
            )
        )
        // Expired frames are dropped, never OCR'd stale.
        OcrFrameHolder.deposit(
            OcrLogic.Source.SHARED, jpeg, nowMs = 1_000L
        )
        assertNull(
            OcrFrameHolder.take(
                OcrLogic.Source.SHARED,
                nowMs = 1_000L + OcrFrameHolder.TTL_MS + 1
            )
        )
        // Screen frames are never held.
        OcrFrameHolder.deposit(
            OcrLogic.Source.SCREEN, jpeg, nowMs = 1_000L
        )
        assertNull(
            OcrFrameHolder.take(
                OcrLogic.Source.SCREEN, nowMs = 1_000L
            )
        )
        OcrFrameHolder.clear()
    }

    @Test
    fun `ocr unavailable messages direct the user step`() {
        assertTrue(
            OcrLogic.unavailableResult(OcrLogic.Source.CAMERA)
                .contains("Camera lens")
        )
        assertTrue(
            OcrLogic.unavailableResult(OcrLogic.Source.SHARED)
                .contains("Share")
        )
    }

    // ---- Focus Insights ------------------------------------------

    @Test
    fun `appops branching api29 unsafe below check`() {
        assertEquals(
            FocusLogic.AppOpsCheck.CHECK_OP_NO_THROW,
            FocusLogic.appOpsCheckFor(26)
        )
        assertEquals(
            FocusLogic.AppOpsCheck.CHECK_OP_NO_THROW,
            FocusLogic.appOpsCheckFor(28)
        )
        assertEquals(
            FocusLogic.AppOpsCheck.UNSAFE_CHECK_OP_NO_THROW,
            FocusLogic.appOpsCheckFor(29)
        )
        assertEquals(
            FocusLogic.AppOpsCheck.UNSAFE_CHECK_OP_NO_THROW,
            FocusLogic.appOpsCheckFor(35)
        )
    }

    @Test
    fun `local midnight anchors to start of day`() {
        val zone = ZoneId.of("Asia/Kolkata")
        val now = ZonedDateTime.of(
            2026, 12, 27, 19, 48, 0, 0, zone
        ).toInstant().toEpochMilli()
        val midnight = FocusLogic.localMidnightMs(now, zone)
        val expected = ZonedDateTime.of(
            2026, 12, 27, 0, 0, 0, 0, zone
        ).toInstant().toEpochMilli()
        assertEquals(expected, midnight)
        // Just after midnight stays on the same day.
        val early = ZonedDateTime.of(
            2026, 12, 27, 0, 0, 30, 0, zone
        ).toInstant().toEpochMilli()
        assertEquals(expected, FocusLogic.localMidnightMs(early, zone))
    }

    @Test
    fun `usage aggregation merges buckets sorts excludes self`() {
        val minute = 60_000L
        val entries = listOf(
            FocusLogic.AppUsage(
                "com.instagram.android", "Instagram", 40 * minute
            ),
            FocusLogic.AppUsage(
                "com.instagram.android", "Instagram", 35 * minute
            ),
            FocusLogic.AppUsage(
                "com.google.android.youtube", "YouTube",
                90 * minute
            ),
            FocusLogic.AppUsage(
                "com.shadow.agent", "Nova", 300 * minute
            ),
            FocusLogic.AppUsage("com.zero", "Zero", 0L)
        )
        val top = FocusLogic.aggregate(
            entries, excludePackage = "com.shadow.agent"
        )
        assertEquals(2, top.size)
        assertEquals("YouTube", top[0].label)
        assertEquals(90 * minute, top[0].foregroundMs)
        assertEquals("Instagram", top[1].label)
        assertEquals(75 * minute, top[1].foregroundMs)
        assertEquals("1h 30m", FocusLogic.formatDuration(90 * minute))
        assertEquals("45m", FocusLogic.formatDuration(45 * minute))
        // Heavy day -> Study Time suggestion in the summary.
        val summary = FocusLogic.summarize(top)
        assertTrue(summary.contains("YouTube"))
        assertTrue(summary.contains("Study Time"))
        // Light day -> no suggestion.
        val light = FocusLogic.aggregate(
            listOf(
                FocusLogic.AppUsage("a.b", "Notes", 10 * minute)
            )
        )
        assertFalse(
            FocusLogic.summarize(light).contains("Study Time")
        )
        assertTrue(
            FocusLogic.summarize(emptyList())
                .contains("no foreground app usage")
        )
    }

    // ---- .novabak backup -----------------------------------------

    private fun sampleBackup(
        safePrefs: Map<String, String> = mapOf(
            "appearanceMode" to "DARK",
            "cursorTheme" to "MINIMAL_WHITE",
            "voicePreset" to "Kore"
        )
    ) = BackupLogic.NovaBackup(
        exportedAtEpoch = 1_700_000_000_000L,
        studyProfile = StudyProfile(
            classOrLevel = "Class 10",
            subjects = listOf("Maths", "Science"),
            currentTopic = "Quadratic Equations",
            weakAreas = listOf("Trigonometry"),
            language = "Hinglish"
        ),
        flashcards = listOf(
            Flashcard(
                id = "card-1", topic = "Maths",
                front = "x^2-5x+6=0 roots?",
                back = "x=2, x=3",
                createdEpoch = 1_000L,
                nextReviewEpoch = 2_000L
            )
        ),
        customRoutines = listOf(
            SuperAssistantLogic.Routine(
                id = "my_routine", name = "My Routine",
                steps = listOf(
                    SuperAssistantLogic.RoutineStep(
                        "set_timer", "seconds=900"
                    )
                )
            )
        ),
        safePrefs = safePrefs
    )

    @Test
    fun `backup roundtrip preserves profile cards routines prefs`() {
        val json = BackupLogic.encode(sampleBackup())
        assertNotNull(json)
        assertTrue(json!!.contains("\"schemaVersion\":1"))
        val decoded = BackupLogic.decode(json)
        assertTrue(decoded is BackupLogic.DecodeResult.Valid)
        val backup = (decoded as BackupLogic.DecodeResult.Valid)
            .backup
        assertEquals(
            "Class 10", backup.studyProfile?.classOrLevel
        )
        assertEquals(1, backup.flashcards.size)
        assertEquals("x=2, x=3", backup.flashcards[0].back)
        assertEquals(1, backup.customRoutines.size)
        assertEquals("My Routine", backup.customRoutines[0].name)
        assertFalse(backup.customRoutines[0].builtin)
        assertEquals("DARK", backup.safePrefs["appearanceMode"])
    }

    @Test
    fun `backup export strips secrets and unknown prefs`() {
        val poisoned = sampleBackup(
            safePrefs = mapOf(
                "appearanceMode" to "LIGHT",
                "geminiApiKey" to "SECRET-KEY-VALUE",
                "api_key" to "SECRET-KEY-VALUE",
                "keystoreBlob" to "KEYSTORE-SECRET",
                "notificationCache" to "OTP 482910",
                "clipboardText" to "password is hunter2",
                "biometricLockEnabled" to "true",
                "onboardingCompleted" to "true"
            )
        )
        val json = BackupLogic.encode(poisoned)
        assertNotNull(json)
        assertFalse(json!!.contains("SECRET-KEY-VALUE"))
        assertFalse(json.contains("KEYSTORE-SECRET"))
        assertFalse(json.contains("482910"))
        assertFalse(json.contains("hunter2"))
        assertFalse(json.contains("geminiApiKey"))
        assertFalse(json.contains("biometricLockEnabled"))
        assertTrue(json.contains("appearanceMode"))
        // Allowlist filter itself.
        assertEquals(
            mapOf("appearanceMode" to "LIGHT"),
            BackupLogic.filterSafePrefs(poisoned.safePrefs)
        )
    }

    @Test
    fun `backup import strips secret keys instead of applying`() {
        val json = """{"schemaVersion":1,"exportedAtEpoch":5,""" +
            """"geminiApiKey":"SECRET-KEY-VALUE",""" +
            """"safePrefs":{"appearanceMode":"DARK",""" +
            """"apiKey":"SECRET-KEY-VALUE"}}"""
        val decoded = BackupLogic.decode(json)
        assertTrue(decoded is BackupLogic.DecodeResult.Valid)
        val backup = (decoded as BackupLogic.DecodeResult.Valid)
            .backup
        assertEquals(
            mapOf("appearanceMode" to "DARK"), backup.safePrefs
        )
    }

    @Test
    fun `backup import enforces 1mb cap`() {
        val oversized = "x".repeat(BackupLogic.MAX_IMPORT_BYTES + 1)
        assertTrue(
            BackupLogic.decode(oversized)
                is BackupLogic.DecodeResult.Invalid
        )
        // Declared byte size over cap rejects before parsing.
        assertTrue(
            BackupLogic.decode(
                "{\"schemaVersion\":1}",
                byteSize = BackupLogic.MAX_IMPORT_BYTES + 1
            ) is BackupLogic.DecodeResult.Invalid
        )
    }

    @Test
    fun `backup import rejects malformed files`() {
        val bad = listOf(
            "",
            "not json",
            "{\"schemaVersion\":1", // truncated
            "{\"schemaVersion\":2}", // future schema
            "{\"schemaVersion\":\"1\"}", // wrong type
            "{}", // missing schema
            "{\"schemaVersion\":1,\"flashcards\":\"nope\"}",
            "{\"schemaVersion\":1,\"flashcards\":[{\"front\":7}]}",
            "{\"schemaVersion\":1,\"studyProfile\":{\"subjects\":\"Maths\"}}",
            "{\"schemaVersion\":1,\"customRoutines\":[{\"steps\":[]}]}",
            "{\"schemaVersion\":1,\"safePrefs\":{\"safetyStrictMode\":\"yes\"}}",
            "{\"schemaVersion\":1,\"safePrefs\":{\"appearanceMode\":\"BLUE\"}}",
            "{\"schemaVersion\":1,\"safePrefs\":{\"voicePreset\":3}}"
        )
        for (text in bad) {
            assertTrue(
                "should reject: $text",
                BackupLogic.decode(text)
                    is BackupLogic.DecodeResult.Invalid
            )
        }
        // Minimal valid file imports as empty backup.
        assertTrue(
            BackupLogic.decode("{\"schemaVersion\":1}")
                is BackupLogic.DecodeResult.Valid
        )
    }

    // ---- Tools ----------------------------------------------------

    @Test
    fun `65 tools including ocr and focus stats mapped`() {
        val names = LiveProtocol.toolDeclarations().map {
            it.jsonObject["name"]!!.jsonPrimitive.content
        }
        assertEquals(65, names.size)
        assertEquals(names.size, names.toSet().size)
        assertTrue("extract_text_from_image" in names)
        assertTrue("get_focus_stats" in names)
        for (name in listOf(
            "extract_text_from_image", "get_focus_stats"
        )) {
            val call = ToolCall("1", name, emptyMap())
            assertNotNull(
                name, LiveProtocol.plannedActionFor(call)
            )
            assertTrue(
                name,
                name in LiveProtocol.ACCESSIBILITY_OPTIONAL_TOOLS
            )
        }
    }
}
