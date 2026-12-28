package com.shadow.agent

import android.app.NotificationManager
import android.media.MediaRecorder
import com.shadow.agent.focus.DndSnapshotStore
import com.shadow.agent.focus.StudyDndLogic
import com.shadow.agent.focus.StudyDndManager
import com.shadow.agent.live.AudioEffectHandle
import com.shadow.agent.live.AudioPreProcessorController
import com.shadow.agent.live.AudioPreProcessorLogic
import com.shadow.agent.live.LiveProtocol
import com.shadow.agent.live.ToolCall
import com.shadow.agent.offline.LocalCommandRouter
import com.shadow.agent.ui.InsetsLogic
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.9 logic: AEC/NS attach/fallback/release, Study DND
 * snapshot/restore/filter choice, offline DND routing, insets
 * math, 43-tool set.
 */
class V159LogicTest {

    // ---- AEC / NS ------------------------------------------------

    private class FakeEffect : AudioEffectHandle {
        override var enabled: Boolean = false
        var releases = 0
        override fun release() { releases++ }
    }

    @Test
    fun `aec plan attaches only enabled and available`() {
        assertEquals(
            AudioPreProcessorLogic.AttachPlan(true, true),
            AudioPreProcessorLogic.plan(true, true, true)
        )
        assertEquals(
            AudioPreProcessorLogic.AttachPlan(true, false),
            AudioPreProcessorLogic.plan(true, true, false)
        )
        assertEquals(
            AudioPreProcessorLogic.AttachPlan(false, false),
            AudioPreProcessorLogic.plan(false, true, true)
        )
        assertEquals(
            AudioPreProcessorLogic.AttachPlan(false, false),
            AudioPreProcessorLogic.plan(true, false, false)
        )
    }

    @Test
    fun `voice communication first mic fallback second`() {
        assertEquals(
            listOf(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.MIC
            ),
            AudioPreProcessorLogic.SOURCE_ORDER
        )
    }

    @Test
    fun `controller attaches enables and release is idempotent`() {
        val aec = FakeEffect()
        val ns = FakeEffect()
        val controller = AudioPreProcessorController(
            createEchoCanceler = { aec },
            createNoiseSuppressor = { ns },
            echoCancelerAvailable = { true },
            noiseSuppressorAvailable = { true }
        )
        controller.attach(audioSessionId = 7, userEnabled = true)
        assertTrue(controller.isAttached)
        assertTrue(aec.enabled)
        assertTrue(ns.enabled)
        controller.release()
        controller.release()
        assertFalse(controller.isAttached)
        assertEquals(1, aec.releases)
        assertEquals(1, ns.releases)
    }

    @Test
    fun `controller no-op when unavailable or toggle off`() {
        var created = 0
        val unavailable = AudioPreProcessorController(
            createEchoCanceler = { created++; FakeEffect() },
            createNoiseSuppressor = { created++; FakeEffect() },
            echoCancelerAvailable = { false },
            noiseSuppressorAvailable = { false }
        )
        unavailable.attach(1, userEnabled = true)
        assertFalse(unavailable.isAttached)
        assertEquals(0, created)

        val off = AudioPreProcessorController(
            createEchoCanceler = { created++; FakeEffect() },
            createNoiseSuppressor = { created++; FakeEffect() },
            echoCancelerAvailable = { true },
            noiseSuppressorAvailable = { true }
        )
        off.attach(1, userEnabled = false)
        assertFalse(off.isAttached)
        assertEquals(0, created)
        off.release() // safe with nothing attached
    }

    @Test
    fun `controller survives effect factory failure`() {
        val ns = FakeEffect()
        val controller = AudioPreProcessorController(
            createEchoCanceler = { throw RuntimeException("oem") },
            createNoiseSuppressor = { ns },
            echoCancelerAvailable = { true },
            noiseSuppressorAvailable = { true }
        )
        controller.attach(1, userEnabled = true)
        assertTrue(controller.isAttached)
        assertTrue(ns.enabled)
        controller.release()
        assertEquals(1, ns.releases)
    }

    @Test
    fun `reattach releases previous handles first`() {
        val first = FakeEffect()
        val second = FakeEffect()
        var call = 0
        val controller = AudioPreProcessorController(
            createEchoCanceler = {
                call++; if (call == 1) first else second
            },
            createNoiseSuppressor = { null },
            echoCancelerAvailable = { true },
            noiseSuppressorAvailable = { false }
        )
        controller.attach(1, userEnabled = true)
        controller.attach(2, userEnabled = true)
        assertEquals(1, first.releases)
        assertEquals(0, second.releases)
        controller.release()
        assertEquals(1, second.releases)
    }

    @Test
    fun `status text is honest about availability`() {
        assertTrue(
            AudioPreProcessorLogic.statusText(true, false, false)
                .contains("available nahi")
        )
        assertTrue(
            AudioPreProcessorLogic.statusText(true, true, true)
                .contains("dono available")
        )
        assertTrue(
            AudioPreProcessorLogic.statusText(false, true, true)
                .contains("Off hai")
        )
    }

    // ---- Study DND -----------------------------------------------

    private class FakeSnapshot : DndSnapshotStore {
        var value: Int? = null
        override suspend fun read(): Int? = value
        override suspend fun write(filter: Int) { value = filter }
        override suspend fun clear() { value = null }
    }

    private fun manager(
        store: FakeSnapshot,
        granted: Boolean = true,
        current: () -> Int = {
            NotificationManager.INTERRUPTION_FILTER_ALL
        },
        set: (Int) -> Unit
    ) = StudyDndManager(
        snapshotStore = store,
        policyAccessGranted = { granted },
        currentFilter = current,
        setFilter = set
    )

    @Test
    fun `dnd target is priority never none`() {
        assertEquals(
            NotificationManager.INTERRUPTION_FILTER_PRIORITY,
            StudyDndLogic.TARGET_FILTER
        )
        assertTrue(
            StudyDndLogic.TARGET_FILTER !=
                StudyDndLogic.FORBIDDEN_FILTER
        )
    }

    @Test
    fun `enable snapshots prior then sets priority`() = runBlocking {
        val store = FakeSnapshot()
        val applied = mutableListOf<Int>()
        val outcome = manager(store) { applied += it }.enable()
        assertEquals(StudyDndManager.Outcome.ENABLED, outcome)
        assertEquals(
            NotificationManager.INTERRUPTION_FILTER_ALL, store.value
        )
        assertEquals(
            listOf(NotificationManager.INTERRUPTION_FILTER_PRIORITY),
            applied
        )
    }

    @Test
    fun `second enable keeps original snapshot`() = runBlocking {
        val store = FakeSnapshot().apply {
            value = NotificationManager.INTERRUPTION_FILTER_ALARMS
        }
        val applied = mutableListOf<Int>()
        val outcome = manager(
            store,
            current = {
                NotificationManager.INTERRUPTION_FILTER_PRIORITY
            }
        ) { applied += it }.enable()
        assertEquals(StudyDndManager.Outcome.ALREADY_ON, outcome)
        assertEquals(
            NotificationManager.INTERRUPTION_FILTER_ALARMS,
            store.value
        )
        assertTrue(applied.isEmpty())
    }

    @Test
    fun `disable restores exact prior and clears snapshot`() =
        runBlocking {
            val store = FakeSnapshot().apply {
                value = NotificationManager.INTERRUPTION_FILTER_NONE
            }
            val applied = mutableListOf<Int>()
            val outcome = manager(store) { applied += it }.disable()
            assertEquals(StudyDndManager.Outcome.RESTORED, outcome)
            // Restoring the user's own prior NONE is correct;
            // Nova itself never sets NONE as its target.
            assertEquals(
                listOf(NotificationManager.INTERRUPTION_FILTER_NONE),
                applied
            )
            assertNull(store.value)
        }

    @Test
    fun `disable without snapshot touches nothing`() = runBlocking {
        val store = FakeSnapshot()
        val applied = mutableListOf<Int>()
        val outcome = manager(store) { applied += it }.disable()
        assertEquals(StudyDndManager.Outcome.NOT_ACTIVE, outcome)
        assertTrue(applied.isEmpty())
    }

    @Test
    fun `no policy access blocks enable and disable`() = runBlocking {
        val store = FakeSnapshot()
        val applied = mutableListOf<Int>()
        assertEquals(
            StudyDndManager.Outcome.NEEDS_POLICY_ACCESS,
            manager(store, granted = false) { applied += it }
                .enable()
        )
        assertNull(store.value)
        store.value = NotificationManager.INTERRUPTION_FILTER_ALL
        assertEquals(
            StudyDndManager.Outcome.NEEDS_POLICY_ACCESS,
            manager(store, granted = false) { applied += it }
                .disable()
        )
        // Snapshot kept so recovery can retry after grant.
        assertEquals(
            NotificationManager.INTERRUPTION_FILTER_ALL, store.value
        )
        assertTrue(applied.isEmpty())
    }

    @Test
    fun `startup recovery restores dangling snapshot`() = runBlocking {
        val store = FakeSnapshot().apply {
            value = NotificationManager.INTERRUPTION_FILTER_ALL
        }
        val applied = mutableListOf<Int>()
        assertEquals(
            StudyDndManager.Outcome.RESTORED,
            manager(store) { applied += it }.recoverOnStartup()
        )
        assertEquals(
            listOf(NotificationManager.INTERRUPTION_FILTER_ALL),
            applied
        )
        assertNull(store.value)
        // Second startup: clean no-op.
        assertEquals(
            StudyDndManager.Outcome.NOT_ACTIVE,
            manager(store) { applied += it }.recoverOnStartup()
        )
    }

    @Test
    fun `failed set keeps snapshot for retry`() = runBlocking {
        val store = FakeSnapshot().apply {
            value = NotificationManager.INTERRUPTION_FILTER_ALL
        }
        val outcome = manager(store) {
            throw SecurityException("no access")
        }.disable()
        assertEquals(StudyDndManager.Outcome.FAILED, outcome)
        assertEquals(
            NotificationManager.INTERRUPTION_FILTER_ALL, store.value
        )
    }

    @Test
    fun `corrupt snapshot cleared without touching filter`() =
        runBlocking {
            val store = FakeSnapshot().apply { value = 999 }
            val applied = mutableListOf<Int>()
            assertEquals(
                StudyDndManager.Outcome.NOT_ACTIVE,
                manager(store) { applied += it }.disable()
            )
            assertNull(store.value)
            assertTrue(applied.isEmpty())
            assertFalse(StudyDndLogic.isValidSnapshot(999))
            assertFalse(StudyDndLogic.isValidSnapshot(null))
        }

    // ---- Offline router ------------------------------------------

    @Test
    fun `local router dnd hinglish and english`() {
        assertEquals(
            "true",
            LocalCommandRouter.parse("study dnd on karo")
                ?.args?.get("enable")
        )
        assertEquals(
            "set_study_dnd",
            LocalCommandRouter.parse("focus mode chalu karo")
                ?.toolName
        )
        assertEquals(
            "false",
            LocalCommandRouter.parse("focus mode band karo")
                ?.args?.get("enable")
        )
        assertEquals(
            "false",
            LocalCommandRouter.parse("dnd off")
                ?.args?.get("enable")
        )
        assertEquals(
            "true",
            LocalCommandRouter.parse("disturb mat karo")
                ?.args?.get("enable")
        )
        // Questions / ambiguous fall through to Gemini.
        assertNull(LocalCommandRouter.parse("focus kitna hai"))
        assertNull(LocalCommandRouter.parse("dnd kya hota hai"))
    }

    // ---- Insets ---------------------------------------------------

    @Test
    fun `insets combine takes per side max`() {
        val combined = InsetsLogic.combine(
            systemBars = InsetsLogic.Sides(
                left = 0, top = 80, right = 0, bottom = 60
            ),
            displayCutout = InsetsLogic.Sides(
                left = 40, top = 100, right = 0, bottom = 0
            ),
            ime = InsetsLogic.Sides(bottom = 900)
        )
        assertEquals(
            InsetsLogic.Sides(
                left = 40, top = 100, right = 0, bottom = 900
            ),
            combined
        )
        assertTrue(InsetsLogic.imeVisible(60, 900))
        assertFalse(InsetsLogic.imeVisible(60, 60))
        assertFalse(InsetsLogic.imeVisible(60, 0))
    }

    // ---- Tool set -------------------------------------------------

    @Test
    fun `43 tools including study dnd mapped`() {
        val names = LiveProtocol.toolDeclarations().map {
            it.jsonObject["name"]!!.jsonPrimitive.content
        }
        assertEquals(43, names.size)
        assertTrue("set_study_dnd" in names)
        assertTrue(
            LiveProtocol.plannedActionFor(
                ToolCall("1", "set_study_dnd", emptyMap())
            ) != null
        )
        assertTrue(
            "set_study_dnd" in
                LiveProtocol.ACCESSIBILITY_OPTIONAL_TOOLS
        )
    }
}
