package com.shadow.agent

import com.shadow.agent.brain.BrainMemoryDao
import com.shadow.agent.brain.BrainMemoryEntity
import com.shadow.agent.brain.BrainTextCipher
import com.shadow.agent.brain.NovaBrainRepository
import com.shadow.agent.camera.CameraFrameLogic
import com.shadow.agent.focus.StudyDndLogic
import com.shadow.agent.focus.StudyDndManager
import com.shadow.agent.security.VaultCrypto
import com.shadow.agent.ui.brain.BrainTab
import com.shadow.agent.ui.chat.ChatLogic
import com.shadow.agent.ui.home.HomeTabState
import com.shadow.agent.ui.nav.NovaNavLogic
import com.shadow.agent.ui.nav.NovaTab
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.22 UI-state fixes: tab-state survival, back/wake
 * routing, camera bind guard + honest Live badge, attachment
 * hard cap, DOCX zip-bomb guard, Brain cache/pagination and
 * Study DND ownership.
 */
class V1522UiStateTest {

    // ---- Navigation: back + wake -------------------------------

    @Test
    fun `back from camera brain chat goes home first`() {
        assertEquals(
            NovaTab.HOME, NovaNavLogic.backTarget(NovaTab.CAMERA)
        )
        assertEquals(
            NovaTab.HOME, NovaNavLogic.backTarget(NovaTab.BRAIN)
        )
        assertEquals(
            NovaTab.HOME, NovaNavLogic.backTarget(NovaTab.CHAT)
        )
        // On Home, back is the system's (exit).
        assertNull(NovaNavLogic.backTarget(NovaTab.HOME))
    }

    @Test
    fun `wake always lands on home tab`() {
        assertEquals(NovaTab.HOME, NovaNavLogic.wakeTarget())
    }

    // ---- Hoisted tab state survival ----------------------------

    @Test
    fun `tab state survives tab switches`() {
        val state = HomeTabState()
        state.chatState.inputState.value = "draft message"
        state.brainState.queryState.value = "cricket"
        state.brainState.tabState.value = BrainTab.HISTORY
        state.cameraState.lensState.value =
            CameraFrameLogic.Lens.FRONT
        state.cameraState.flashOnState.value = true

        // Simulate switching through every tab and back.
        for (tab in NovaTab.entries) {
            state.tabState.value = tab
        }
        state.tabState.value = NovaTab.CHAT

        assertEquals(
            "draft message", state.chatState.inputState.value
        )
        assertEquals("cricket", state.brainState.queryState.value)
        assertEquals(
            BrainTab.HISTORY, state.brainState.tabState.value
        )
        assertEquals(
            CameraFrameLogic.Lens.FRONT,
            state.cameraState.lensState.value
        )
        assertTrue(state.cameraState.flashOnState.value)
        state.cancel()
    }

    @Test
    fun `camera streaming does not claim live after leaving`() {
        val state = HomeTabState()
        // Streaming intent alone is never "actually live":
        // unbound (tab left / ON_STOP) or disconnected or no
        // frame sent yet all read as not-live.
        assertFalse(
            CameraFrameLogic.isActuallyLive(
                streaming = true, bound = false,
                connected = true, framesSent = 5
            )
        )
        assertFalse(
            CameraFrameLogic.isActuallyLive(
                streaming = true, bound = true,
                connected = false, framesSent = 5
            )
        )
        assertFalse(
            CameraFrameLogic.isActuallyLive(
                streaming = true, bound = true,
                connected = true, framesSent = 0
            )
        )
        assertTrue(
            CameraFrameLogic.isActuallyLive(
                streaming = true, bound = true,
                connected = true, framesSent = 1
            )
        )
        state.cancel()
    }

    // ---- Camera bind guard + badge -----------------------------

    @Test
    fun `stale async bind never binds`() {
        // Left tab before provider completed.
        assertFalse(
            CameraFrameLogic.bindAllowed(
                screenActive = false, attemptGeneration = 3,
                currentGeneration = 3, lifecycleStarted = true
            )
        )
        // ON_STOP / newer attempt superseded this one.
        assertFalse(
            CameraFrameLogic.bindAllowed(
                screenActive = true, attemptGeneration = 3,
                currentGeneration = 4, lifecycleStarted = true
            )
        )
        // Lifecycle stopped.
        assertFalse(
            CameraFrameLogic.bindAllowed(
                screenActive = true, attemptGeneration = 3,
                currentGeneration = 3, lifecycleStarted = false
            )
        )
        assertTrue(
            CameraFrameLogic.bindAllowed(
                screenActive = true, attemptGeneration = 3,
                currentGeneration = 3, lifecycleStarted = true
            )
        )
    }

    @Test
    fun `live badge is honest about connection and drops`() {
        // Connected but nothing sent yet: not "Live Vision".
        assertEquals(
            "Live shuru ho raha hai...",
            CameraFrameLogic.liveBadge(
                streaming = true, bound = true,
                connected = true, framesSent = 0,
                framesDropped = 0, frozen = false, status = null
            )
        )
        // Connection failed: drops are surfaced.
        assertEquals(
            "Live connect nahi hua — 7 frame drop",
            CameraFrameLogic.liveBadge(
                streaming = true, bound = true,
                connected = false, framesSent = 0,
                framesDropped = 7, frozen = false, status = null
            )
        )
        // Really live, with drop count kept visible.
        assertEquals(
            "Live Vision · 2 frame drop",
            CameraFrameLogic.liveBadge(
                streaming = true, bound = true,
                connected = true, framesSent = 10,
                framesDropped = 2, frozen = false, status = null
            )
        )
        assertEquals(
            "Live Vision",
            CameraFrameLogic.liveBadge(
                streaming = true, bound = true,
                connected = true, framesSent = 10,
                framesDropped = 0, frozen = false, status = null
            )
        )
        // Frozen wins; not streaming shows plain status.
        assertEquals(
            "Frozen",
            CameraFrameLogic.liveBadge(
                streaming = true, bound = true,
                connected = true, framesSent = 10,
                framesDropped = 0, frozen = true, status = null
            )
        )
        assertEquals(
            "Camera khul raha hai...",
            CameraFrameLogic.liveBadge(
                streaming = true, bound = false,
                connected = true, framesSent = 0,
                framesDropped = 0, frozen = false, status = null
            )
        )
    }

    // ---- Attachment hard cap -----------------------------------

    @Test
    fun `attachment budget is a hard cap including in flight`() {
        val mb = 1024L * 1024L
        // 15 MB attached + 5 MB in flight = full.
        assertEquals(
            0L,
            ChatLogic.remainingAttachmentBytes(15 * mb, 5 * mb)
        )
        assertFalse(
            ChatLogic.fitsAttachmentBudget(1L, 15 * mb, 5 * mb)
        )
        // Exactly at the cap fits; one byte over does not.
        assertTrue(
            ChatLogic.fitsAttachmentBudget(5 * mb, 15 * mb, 0L)
        )
        assertFalse(
            ChatLogic.fitsAttachmentBudget(
                5 * mb + 1, 15 * mb, 0L
            )
        )
        // Per-file cap still applies inside the total.
        assertFalse(
            ChatLogic.fitsAttachmentBudget(13 * mb, 0L, 0L)
        )
        assertFalse(ChatLogic.fitsAttachmentBudget(0L, 0L, 0L))
    }

    @Test
    fun `attachment budget is overflow safe`() {
        assertEquals(
            0L,
            ChatLogic.remainingAttachmentBytes(
                Long.MAX_VALUE / 2, Long.MAX_VALUE / 2
            )
        )
        assertTrue(
            ChatLogic.sizeError(
                ChatLogic.MAX_ATTACHMENT_BYTES,
                Long.MAX_VALUE - 1
            ) != null
        )
    }

    // ---- DOCX zip-bomb guard -----------------------------------

    private fun docxBytes(
        entries: List<Pair<String, ByteArray>>
    ): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun `docx normal document extracts`() {
        val xml = "<w:document><w:p><w:r><w:t>Hello</w:t>" +
            "</w:r></w:p></w:document>"
        val bytes = docxBytes(
            listOf(
                "[Content_Types].xml" to "<x/>".toByteArray(),
                "word/document.xml" to xml.toByteArray()
            )
        )
        val result = ChatLogic.readDocxDocumentXml(
            ByteArrayInputStream(bytes)
        )
        assertTrue(result is ChatLogic.DocxXmlResult.Ok)
        assertEquals(
            "Hello",
            ChatLogic.docxXmlToText(
                (result as ChatLogic.DocxXmlResult.Ok).xml
            )
        )
    }

    @Test
    fun `docx zip bomb document xml is refused`() {
        // Highly compressible payload past the XML cap: a tiny
        // DOCX that decompresses beyond MAX_DOCX_XML_BYTES.
        val bomb = ByteArray(
            (ChatLogic.MAX_DOCX_XML_BYTES + 1024).toInt()
        ) { 'a'.code.toByte() }
        val bytes = docxBytes(
            listOf("word/document.xml" to bomb)
        )
        assertTrue(bytes.size < 1024 * 1024)
        assertEquals(
            ChatLogic.DocxXmlResult.TooLarge,
            ChatLogic.readDocxDocumentXml(
                ByteArrayInputStream(bytes)
            )
        )
    }

    @Test
    fun `docx entry flood and missing document are refused`() {
        val many = (1..ChatLogic.MAX_DOCX_ENTRIES + 5).map {
            "word/part$it.xml" to "<x/>".toByteArray()
        } + ("word/document.xml" to "<w:p/>".toByteArray())
        assertEquals(
            ChatLogic.DocxXmlResult.TooLarge,
            ChatLogic.readDocxDocumentXml(
                ByteArrayInputStream(docxBytes(many))
            )
        )
        assertEquals(
            ChatLogic.DocxXmlResult.NotFound,
            ChatLogic.readDocxDocumentXml(
                ByteArrayInputStream(
                    docxBytes(
                        listOf("word/styles.xml" to
                            "<x/>".toByteArray())
                    )
                )
            )
        )
    }

    @Test
    fun `docx huge preceding entry counts toward scan cap`() {
        val bomb = ByteArray(
            (ChatLogic.MAX_DOCX_TOTAL_DECOMPRESSED_BYTES +
                1024).toInt()
        ) { 'b'.code.toByte() }
        val bytes = docxBytes(
            listOf(
                "word/embeddings/big.bin" to bomb,
                "word/document.xml" to "<w:p/>".toByteArray()
            )
        )
        assertEquals(
            ChatLogic.DocxXmlResult.TooLarge,
            ChatLogic.readDocxDocumentXml(
                ByteArrayInputStream(bytes)
            )
        )
    }

    // ---- Brain cache / pagination / delete ---------------------

    private class FakeDao : BrainMemoryDao {
        val rows = mutableListOf<BrainMemoryEntity>()
        private var nextId = 1L
        override suspend fun all() =
            rows.sortedByDescending { it.updatedAt }
        override suspend fun insert(
            entity: BrainMemoryEntity
        ): Long {
            val id = nextId++
            rows += entity.copy(id = id)
            return id
        }
        override suspend fun update(entity: BrainMemoryEntity) {
            val index = rows.indexOfFirst { it.id == entity.id }
            if (index >= 0) rows[index] = entity
        }
        override suspend fun deleteById(id: Long): Int =
            if (rows.removeAll { it.id == id }) 1 else 0
        override suspend fun deleteAll() = rows.clear()
        override suspend fun deleteByScope(scope: String): Int {
            val before = rows.size
            rows.removeAll { it.personaScope == scope }
            return before - rows.size
        }
        override suspend fun count() = rows.size
    }

    private class CountingCipher : BrainTextCipher {
        private val key = KeyGenerator.getInstance("AES")
            .apply { init(256) }.generateKey()
        var decrypts = 0
        override fun encrypt(plaintext: String) =
            VaultCrypto.encrypt(key, plaintext)
        override fun decrypt(sealed: VaultCrypto.Sealed): String? {
            decrypts++
            return VaultCrypto.decrypt(key, sealed)
        }
    }

    @Test
    fun `brain search decrypts once then serves from cache`() =
        runBlocking {
            val dao = FakeDao()
            val cipher = CountingCipher()
            val repo = NovaBrainRepository(dao, cipher)
            repeat(5) { i ->
                repo.upsert(
                    "OBSERVATION",
                    "Observation alpha$i bravo$i charlie$i"
                )
            }
            val afterWrites = cipher.decrypts
            // Repeated searches (keystrokes) must not decrypt
            // the store again.
            repo.search("alpha1")
            repo.search("alpha")
            repo.search("")
            repo.history("")
            repo.stats()
            assertEquals(afterWrites, cipher.decrypts)
        }

    @Test
    fun `brain search page reports honest total`() = runBlocking {
        val repo = NovaBrainRepository(FakeDao(), CountingCipher())
        repeat(30) { i ->
            repo.upsert(
                "OBSERVATION",
                "Cricket note number$i unique$i words$i"
            )
        }
        val page = repo.searchPage("cricket", limit = 10)
        assertEquals(30, page.total)
        assertEquals(10, page.items.size)
        assertTrue(page.hasMore)
        val rest = repo.searchPage(
            "cricket", limit = 25, offset = 10
        )
        assertEquals(20, rest.items.size)
        assertFalse(rest.hasMore)
        // No-match query returns nothing, not unrelated rows.
        assertEquals(
            0, repo.searchPage("zzzzqqqq").total
        )
        assertTrue(repo.search("zzzzqqqq").isEmpty())
    }

    @Test
    fun `deleted memory leaves search and context at once`() =
        runBlocking {
            val repo =
                NovaBrainRepository(FakeDao(), CountingCipher())
            val id = repo.upsert(
                "PREFERENCE", "User likes mango juice daily"
            )
            assertTrue(id > 0)
            assertTrue(
                repo.contextBlock("mango").contains("mango")
            )
            assertTrue(repo.delete(id))
            assertFalse(
                repo.contextBlock("mango").contains("mango")
            )
            assertTrue(repo.search("mango").isEmpty())
            assertEquals(0, repo.stats().total)
        }

    @Test
    fun `brain history page paginates with total`() = runBlocking {
        var now = 1_000L
        val repo = NovaBrainRepository(
            FakeDao(), CountingCipher()
        ) { now }
        repeat(7) { i ->
            now += 1_000L
            repo.upsert(
                "OBSERVATION",
                "History entry delta$i echo$i foxtrot$i"
            )
        }
        val page = repo.historyPage("", limit = 3)
        assertEquals(7, page.total)
        assertEquals(3, page.items.size)
        assertTrue(page.hasMore)
        // Newest first.
        assertTrue(
            page.items[0].updatedAt > page.items[1].updatedAt
        )
    }

    // ---- Study DND ownership -----------------------------------

    @Test
    fun `study visit owns dnd only when it turned it on`() {
        assertTrue(
            StudyDndLogic.visitOwnsDnd(
                StudyDndManager.Outcome.ENABLED
            )
        )
        assertFalse(
            StudyDndLogic.visitOwnsDnd(
                StudyDndManager.Outcome.ALREADY_ON
            )
        )
        assertFalse(
            StudyDndLogic.visitOwnsDnd(
                StudyDndManager.Outcome.NEEDS_POLICY_ACCESS
            )
        )
    }

    @Test
    fun `study exit restores only owned dnd`() {
        // Study -> Settings -> Back: visit active + owns = restore.
        assertTrue(
            StudyDndLogic.shouldRestoreOnStudyExit(
                studyVisitActive = true, visitOwnsDnd = true
            )
        )
        // Settings from Home: never touch manual DND.
        assertFalse(
            StudyDndLogic.shouldRestoreOnStudyExit(
                studyVisitActive = false, visitOwnsDnd = true
            )
        )
        // DND was already on (manual/Pomodoro): not ours.
        assertFalse(
            StudyDndLogic.shouldRestoreOnStudyExit(
                studyVisitActive = true, visitOwnsDnd = false
            )
        )
    }

    @Test
    fun `late study dnd enable is restored not leaked`() {
        assertTrue(
            StudyDndLogic.shouldRestoreLateEnable(
                studyVisitActive = false, visitOwnsDnd = true
            )
        )
        assertFalse(
            StudyDndLogic.shouldRestoreLateEnable(
                studyVisitActive = true, visitOwnsDnd = true
            )
        )
        assertFalse(
            StudyDndLogic.shouldRestoreLateEnable(
                studyVisitActive = false, visitOwnsDnd = false
            )
        )
    }
}
