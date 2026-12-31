package com.shadow.agent

import com.shadow.agent.accessibility.AgentLogic
import com.shadow.agent.accessibility.IndexedElementCache
import com.shadow.agent.accessibility.RawNode
import com.shadow.agent.accessibility.ScreenQuestionIntent
import com.shadow.agent.accessibility.SnapshotFreshness
import com.shadow.agent.live.LiveProtocol
import com.shadow.agent.study.StudyProfile
import com.shadow.agent.study.StudyPrompt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.22 stale-screen bug + Nova character.
 *
 * Device bug: Nova opened the browser and described it; the
 * user then opened Facebook himself and asked again, and Nova
 * kept describing the browser 3-4 times until told "ab dekho
 * screen par". Screen answers must come from a fresh
 * observation in the same turn; cached snapshots carry
 * package + timestamp and are rejected on package change or
 * staleness.
 */
class V1522StaleScreenTest {

    private fun node(
        id: Int,
        text: String,
        top: Int = id * 100
    ) = RawNode(
        id = id, text = text, isClickable = true,
        boundsLeft = 10, boundsTop = top,
        boundsRight = 210, boundsBottom = top + 80
    )

    // ---- Screen-question intent ------------------------------

    @Test
    fun `hinglish screen questions are recognised`() {
        assertTrue(
            ScreenQuestionIntent.isScreenQuestion(
                "screen par kya hai"
            )
        )
        assertTrue(
            ScreenQuestionIntent.isScreenQuestion(
                "ab screen par kya dikh raha hai"
            )
        )
        assertTrue(
            ScreenQuestionIntent.isScreenQuestion(
                "kaun sa app khula hai"
            )
        )
    }

    @Test
    fun `re-look insistence is recognised`() {
        // The exact phrase the user needed on device.
        assertTrue(
            ScreenQuestionIntent.isScreenQuestion(
                "ab dekho screen par"
            )
        )
        assertTrue(
            ScreenQuestionIntent.isScreenQuestion(
                "phir se dekho"
            )
        )
        assertTrue(
            ScreenQuestionIntent.isScreenQuestion(
                "screen badal gaya hai, dobara dekho"
            )
        )
    }

    @Test
    fun `english and devanagari screen questions recognised`() {
        assertTrue(
            ScreenQuestionIntent.isScreenQuestion(
                "what's on screen now?"
            )
        )
        assertTrue(
            ScreenQuestionIntent.isScreenQuestion(
                "look again, I changed the screen"
            )
        )
        assertTrue(
            ScreenQuestionIntent.isScreenQuestion(
                "स्क्रीन पर क्या है"
            )
        )
        assertTrue(
            ScreenQuestionIntent.isScreenQuestion("अब देखो")
        )
    }

    @Test
    fun `ordinary instructions are not screen questions`() {
        assertFalse(
            ScreenQuestionIntent.isScreenQuestion(
                "YouTube kholo"
            )
        )
        assertFalse(
            ScreenQuestionIntent.isScreenQuestion(
                "torch on karo"
            )
        )
        assertFalse(ScreenQuestionIntent.isScreenQuestion(""))
        assertFalse(ScreenQuestionIntent.isScreenQuestion(null))
    }

    // ---- Snapshot freshness / stale rejection ----------------

    @Test
    fun `fresh same-package snapshot is usable`() {
        assertTrue(
            SnapshotFreshness.isUsable(
                cachedPackage = "com.android.chrome",
                capturedAtMs = 10_000L,
                foregroundPackage = "com.android.chrome",
                nowMs = 12_000L
            )
        )
    }

    @Test
    fun `package change rejects cached snapshot`() {
        // Browser cached, user opened Facebook himself.
        assertFalse(
            SnapshotFreshness.isUsable(
                cachedPackage = "com.android.chrome",
                capturedAtMs = 10_000L,
                foregroundPackage = "com.facebook.katana",
                nowMs = 11_000L
            )
        )
        assertTrue(
            SnapshotFreshness.requiresFreshObserve(
                cachedPackage = "com.android.chrome",
                capturedAtMs = 10_000L,
                foregroundPackage = "com.facebook.katana",
                nowMs = 11_000L
            )
        )
    }

    @Test
    fun `stale or unstamped snapshot is rejected`() {
        assertFalse(
            SnapshotFreshness.isUsable(
                cachedPackage = "com.android.chrome",
                capturedAtMs = 10_000L,
                foregroundPackage = "com.android.chrome",
                nowMs = 10_000L +
                    SnapshotFreshness.MAX_CACHE_AGE_MS + 1
            )
        )
        assertFalse(
            SnapshotFreshness.isUsable(
                cachedPackage = "com.android.chrome",
                capturedAtMs = 0L,
                foregroundPackage = "com.android.chrome",
                nowMs = 10_000L
            )
        )
        assertFalse(
            SnapshotFreshness.isUsable(
                cachedPackage = "",
                capturedAtMs = 10_000L,
                foregroundPackage = "com.android.chrome",
                nowMs = 10_000L
            )
        )
    }

    @Test
    fun `screen question always forces fresh observe`() {
        // Even a same-package snapshot captured a second ago
        // must not answer a screen question.
        assertFalse(
            SnapshotFreshness.isUsable(
                cachedPackage = "com.facebook.katana",
                capturedAtMs = 10_000L,
                foregroundPackage = "com.facebook.katana",
                nowMs = 11_000L,
                screenQuestion = true
            )
        )
    }

    // ---- Cache invalidation on package/window change ---------

    @Test
    fun `window change to another app invalidates cache`() {
        val cache = IndexedElementCache()
        cache.update(
            "com.android.chrome",
            listOf(node(1, "Search")),
            nowMs = 10_000L
        )
        assertEquals("com.android.chrome", cache.packageName)
        assertEquals(10_000L, cache.capturedAtMs)
        assertTrue(
            cache.onWindowStateChanged(
                eventPackage = "com.facebook.katana",
                ownPackage = "com.shadow.agent"
            )
        )
        assertEquals(0, cache.size())
        assertEquals("", cache.packageName)
        assertEquals(0L, cache.capturedAtMs)
        assertNull(cache.resolve(1))
    }

    @Test
    fun `own overlay and keyboard do not invalidate cache`() {
        val cache = IndexedElementCache()
        cache.update(
            "com.facebook.katana",
            listOf(node(1, "Feed")),
            nowMs = 10_000L
        )
        assertFalse(
            cache.onWindowStateChanged(
                eventPackage = "com.shadow.agent",
                ownPackage = "com.shadow.agent"
            )
        )
        assertFalse(
            cache.onWindowStateChanged(
                eventPackage =
                    "com.google.android.inputmethod.latin",
                ownPackage = "com.shadow.agent"
            )
        )
        assertFalse(
            cache.onWindowStateChanged(
                eventPackage = "com.facebook.katana",
                ownPackage = "com.shadow.agent"
            )
        )
        assertEquals(1, cache.size())
    }

    @Test
    fun `cache usability follows package and timestamp`() {
        val cache = IndexedElementCache()
        cache.update(
            "com.android.chrome",
            listOf(node(1, "Search")),
            nowMs = 10_000L
        )
        assertTrue(
            cache.isUsableFor("com.android.chrome", 11_000L)
        )
        assertFalse(
            cache.isUsableFor("com.facebook.katana", 11_000L)
        )
        assertFalse(
            cache.isUsableFor(
                "com.android.chrome",
                10_000L + SnapshotFreshness.MAX_CACHE_AGE_MS + 1
            )
        )
        assertFalse(
            cache.isUsableFor(
                "com.android.chrome", 11_000L,
                screenQuestion = true
            )
        )
    }

    @Test
    fun `stale cache index never resolves on new package`() {
        val cache = IndexedElementCache()
        cache.update(
            "com.android.chrome",
            listOf(node(1, "BrowserSearch")),
            nowMs = 10_000L
        )
        val facebookNodes = listOf(node(1, "Feed"))
        // Foreground is Facebook now: index 1 must resolve
        // against the FRESH nodes, not the browser cache.
        val resolved = AgentLogic.resolveIndexedOrQuery(
            cache, facebookNodes, index = 1, query = null,
            freshPackageName = "com.facebook.katana",
            nowMs = 11_000L
        )
        assertEquals("Feed", resolved?.label)
        // Same package, fresh stamp: cache still resolves.
        val samePackage = AgentLogic.resolveIndexedOrQuery(
            cache, facebookNodes, index = 1, query = null,
            freshPackageName = "com.android.chrome",
            nowMs = 11_000L
        )
        assertEquals("BrowserSearch", samePackage?.label)
    }

    // ---- Prompt: fresh-screen override + character -----------

    @Test
    fun `normal prompt carries fresh screen override rules`() {
        val prompt = StudyPrompt.systemInstruction(
            null, studyMode = false
        )
        assertTrue(prompt.contains("FRESH SCREEN RULE"))
        assertTrue(
            prompt.contains(
                "CURRENT screen always overrides"
            )
        )
        assertTrue(prompt.contains("ab dekho"))
        assertTrue(
            prompt.contains(
                "fresh observation in this turn"
            )
        )
        assertTrue(
            prompt.contains("without arguing")
        )
        assertTrue(
            prompt.contains("never from memory")
        )
    }

    @Test
    fun `study prompt also carries fresh screen rules`() {
        val complete = StudyProfile(
            classOrLevel = "Class 10",
            subjects = listOf("Maths"),
            language = "Hinglish"
        )
        val prompt = StudyPrompt.systemInstruction(
            complete, studyMode = true
        )
        assertTrue(prompt.contains("FRESH SCREEN RULE"))
        assertTrue(prompt.contains("CHARACTER:"))
    }

    @Test
    fun `prompt carries stable nova character rules`() {
        val prompt = LiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(prompt.contains("always the same Nova"))
        assertTrue(prompt.contains("natural Hinglish"))
        assertTrue(
            prompt.contains(
                "Remember what the user told you in this " +
                    "session"
            )
        )
        assertTrue(
            prompt.contains("intent, not just keywords")
        )
        assertTrue(prompt.contains("proactively helpful"))
        assertTrue(prompt.contains("never a robotic"))
        assertTrue(prompt.contains("brief and natural"))
    }

    @Test
    fun `character rules do not weaken safety rules`() {
        val prompt = LiveProtocol.SYSTEM_INSTRUCTION
        assertTrue(prompt.contains("VERIFIED_SUCCESS"))
        assertTrue(prompt.contains("SHOPPING HARD STOP"))
        assertTrue(prompt.contains("never attempt payments"))
        assertTrue(
            prompt.contains("BLOCKED_BY_SAFETY_GATE")
        )
        assertTrue(
            prompt.contains(
                "confirmed=true ONLY when the user explicitly"
            )
        )
    }

    @Test
    fun `screen tools demand fresh call on screen question`() {
        val declarations = LiveProtocol.toolDeclarations()
            .toString()
        assertTrue(
            declarations.contains(
                "never answer a screen question from memory"
            )
        )
        assertTrue(
            declarations.contains(
                "never describe an earlier screenshot"
            )
        )
    }
}
