package com.shadow.agent

import com.shadow.agent.brain.BrainAutoLearner
import com.shadow.agent.brain.BrainLogic
import com.shadow.agent.brain.BrainMemoryDao
import com.shadow.agent.brain.BrainMemoryEntity
import com.shadow.agent.brain.BrainTextCipher
import com.shadow.agent.brain.BrainTurnExtractor
import com.shadow.agent.brain.NovaBrainRepository
import com.shadow.agent.core.PermissionKind
import com.shadow.agent.core.PermissionLogic
import com.shadow.agent.persona.NovaPersonaMode
import com.shadow.agent.persona.PersonaScope
import com.shadow.agent.security.VaultCrypto
import com.shadow.agent.ui.chat.ChatLogic
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.26: Brain actually learns in both modes (model
 * extraction seam, dedupe, scope isolation, explicit
 * remember, prompt injection) and the permission checklist
 * is minimal upfront (mic / notifications / accessibility).
 */
class V1526BrainPermTest {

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

    private fun testCipher(): BrainTextCipher {
        val key = KeyGenerator.getInstance("AES")
            .apply { init(256) }.generateKey()
        return object : BrainTextCipher {
            override fun encrypt(plaintext: String) =
                VaultCrypto.encrypt(key, plaintext)
            override fun decrypt(sealed: VaultCrypto.Sealed) =
                VaultCrypto.decrypt(key, sealed)
        }
    }

    private fun learner(
        repo: NovaBrainRepository,
        modelReply: String?,
        onExplicitSaved: (Int) -> Unit = {}
    ) = BrainAutoLearner(
        repository = repo,
        apiKeyProvider = { "test-key" },
        modelExtract = { modelReply },
        onExplicitSaved = onExplicitSaved,
        logger = { _, _ -> }
    )

    // ---- Permissions: only 3 upfront ---------------------------

    @Test
    fun `checklist contains only three upfront items`() {
        assertEquals(
            listOf(
                PermissionKind.MICROPHONE,
                PermissionKind.NOTIFICATIONS,
                PermissionKind.ACCESSIBILITY
            ),
            PermissionLogic.UPFRONT_KINDS
        )
        val state = PermissionLogic.evaluate(
            35,
            mapOf(
                PermissionKind.MICROPHONE to true,
                PermissionKind.NOTIFICATIONS to true,
                PermissionKind.ACCESSIBILITY to true,
                // On-demand denied: ignored, never nagging.
                PermissionKind.CONTACTS to false,
                PermissionKind.CALL_LOG to false,
                PermissionKind.WRITE_SETTINGS to false,
                PermissionKind.OVERLAY to false
            )
        )
        assertEquals(3, state.rows.size)
        assertTrue(state.requiredComplete)
        assertFalse(PermissionLogic.isUpfront(
            PermissionKind.CONTACTS
        ))
        assertFalse(PermissionLogic.isUpfront(
            PermissionKind.WRITE_SETTINGS
        ))
    }

    // ---- Auto-learner persists extracted facts ------------------

    @Test
    fun `auto learner persists model facts normal scope`() =
        runBlocking {
            val dao = FakeDao()
            val repo = NovaBrainRepository(dao, testCipher())
            val revisionBefore = repo.revision.value
            val result = learner(
                repo,
                """[{"category":"PROFILE","text":"User is in class 10"},""" +
                    """{"category":"PREFERENCE","text":"User likes cricket"},""" +
                    """{"category":"PREFERENCE","text":"User likes cricket"}]"""
            ).learn(
                listOf("main class 10 me hun, cricket pasand hai"),
                NovaPersonaMode.NORMAL
            )
            // Batch duplicate collapsed: 2 written, not 3.
            assertEquals(2, result.written)
            assertFalse(result.explicitRemember)
            assertEquals(2, repo.stats().total)
            // Profile shared, preference NORMAL_ONLY.
            val normal = repo.search("", mode = NovaPersonaMode.NORMAL)
            assertEquals(2, normal.size)
            assertEquals(
                PersonaScope.SHARED_PREFS,
                normal.first { it.category == "PROFILE" }
                    .personaScope
            )
            assertEquals(
                PersonaScope.NORMAL_ONLY,
                normal.first { it.category == "PREFERENCE" }
                    .personaScope
            )
            // GF sees shared profile, never the Normal preference.
            val gf = repo.search("", mode = NovaPersonaMode.GF)
            assertEquals(1, gf.size)
            assertEquals("PROFILE", gf[0].category)
            // Revision bumped so Brain tab refreshes at once.
            assertTrue(repo.revision.value > revisionBefore)
        }

    @Test
    fun `auto learner gf facts stay gf only and dedupe`() =
        runBlocking {
            val repo = NovaBrainRepository(FakeDao(), testCipher())
            val reply =
                """[{"category":"PREFERENCE","text":"User likes lo-fi"}]"""
            val gfLearner = learner(repo, reply)
            assertEquals(
                1,
                gfLearner.learn(
                    listOf("mujhe lo-fi pasand hai"),
                    NovaPersonaMode.GF
                ).written
            )
            // Same fact again: dedupe updates in place.
            gfLearner.learn(
                listOf("lo-fi bahut pasand hai"),
                NovaPersonaMode.GF
            )
            assertEquals(1, repo.stats().total)
            assertTrue(
                repo.search("", mode = NovaPersonaMode.NORMAL)
                    .isEmpty()
            )
            assertEquals(
                1,
                repo.search("", mode = NovaPersonaMode.GF).size
            )
        }

    @Test
    fun `model empty array trusts model, failure falls back`() =
        runBlocking {
            val repo = NovaBrainRepository(FakeDao(), testCipher())
            // Model says nothing durable: no local invention.
            assertEquals(
                0,
                learner(repo, "[]").learn(
                    listOf("mera naam Vikash hai"),
                    NovaPersonaMode.NORMAL
                ).written
            )
            assertEquals(0, repo.stats().total)
            // Model failure: deterministic local fallback.
            assertEquals(
                1,
                learner(repo, null).learn(
                    listOf("mera naam Vikash hai"),
                    NovaPersonaMode.NORMAL
                ).written
            )
            assertEquals(
                "User's name is Vikash",
                repo.search("")[0].text
            )
        }

    @Test
    fun `explicit remember saves payload and reports`() =
        runBlocking {
            val repo = NovaBrainRepository(FakeDao(), testCipher())
            var savedCount = 0
            val result = learner(
                repo, modelReply = "[]",
                onExplicitSaved = { savedCount = it }
            ).learn(
                listOf(
                    "yaad rakhna, mera exam Monday ko hai"
                ),
                NovaPersonaMode.NORMAL
            )
            assertTrue(result.explicitRemember)
            assertEquals(1, result.written)
            assertEquals(1, savedCount)
            assertTrue(
                repo.search("exam")[0].text.contains("exam")
            )
            assertEquals(
                "Brain me save ho gaya ✓",
                BrainLogic.EXPLICIT_SAVED_MESSAGE
            )
            // Secret explicit remember is refused.
            val refused = learner(repo, "[]").learn(
                listOf("yaad rakhna mera OTP 123456 hai"),
                NovaPersonaMode.NORMAL
            )
            assertTrue(refused.explicitRemember)
            assertEquals(0, refused.written)
            assertEquals(1, repo.stats().total)
        }

    @Test
    fun `explicit detection ignores questions`() {
        assertTrue(
            BrainLogic.isExplicitRemember(
                "remember that I like chess"
            )
        )
        assertTrue(
            BrainLogic.isExplicitRemember(
                "ye baat yaad rakhna"
            )
        )
        assertFalse(
            BrainLogic.isExplicitRemember("yaad hai tumko?")
        )
        assertFalse(
            BrainLogic.isExplicitRemember("mera naam kya hai")
        )
    }

    // ---- Prompt injection, scope-isolated -----------------------

    @Test
    fun `prompt injection includes memories scope isolated`() =
        runBlocking {
            val repo = NovaBrainRepository(FakeDao(), testCipher())
            learner(
                repo,
                """[{"category":"PROFILE","text":"User lives in Gorakhpur"},""" +
                    """{"category":"PREFERENCE","text":"User likes cricket"}]"""
            ).learn(listOf("x"), NovaPersonaMode.NORMAL)
            learner(
                repo,
                """[{"category":"PREFERENCE","text":"User likes lo-fi"}]"""
            ).learn(listOf("y"), NovaPersonaMode.GF)

            val normalBlock = repo.refreshContext(
                "cricket", NovaPersonaMode.NORMAL
            )
            assertTrue(normalBlock.contains("Gorakhpur"))
            assertTrue(normalBlock.contains("cricket"))
            assertFalse(normalBlock.contains("lo-fi"))

            val gfBlock = repo.refreshContext(
                "lo-fi", NovaPersonaMode.GF
            )
            assertTrue(gfBlock.contains("Gorakhpur"))
            assertTrue(gfBlock.contains("lo-fi"))
            assertFalse(gfBlock.contains("cricket"))

            // Chat prompt carries the block as systemInstruction.
            val request = ChatLogic.buildRequestJson(
                history = emptyList(),
                parts = listOf(ChatLogic.Part.Text("hi")),
                model = ChatLogic.CHAT_MODEL,
                systemInstruction = normalBlock
            )
            assertTrue(request.contains("NOVA BRAIN"))
            assertTrue(request.contains("User likes cricket"))
            assertFalse(request.contains("lo-fi"))
            assertEquals(
                "gemini-3.5-flash-lite", ChatLogic.CHAT_MODEL
            )
            assertEquals(
                ChatLogic.CHAT_MODEL, BrainAutoLearner.MODEL
            )
        }

    // ---- Extractor: duplicate feed learns once ------------------

    @Test
    fun `extractor duplicate feed and explicit flush`() =
        runBlocking {
            val repo = NovaBrainRepository(FakeDao(), testCipher())
            var saved = 0
            val extractor = BrainTurnExtractor(
                repository = repo,
                scope = CoroutineScope(Dispatchers.Unconfined),
                debounceMs = 60_000L,
                modeProvider = { NovaPersonaMode.NORMAL },
                apiKeyProvider = { "" },
                onExplicitSaved = { saved = it },
                logger = { _, _ -> }
            )
            // Same completed turn fed twice (Live callback +
            // messages collector): buffered once.
            extractor.onUserTurn(
                "mera naam Vikash hai", NovaPersonaMode.NORMAL
            )
            extractor.onUserTurn(
                "mera naam Vikash hai", NovaPersonaMode.NORMAL
            )
            assertEquals(1, extractor.flush())
            assertEquals(1, repo.stats().total)

            // Explicit remember flushes without waiting for
            // the debounce and reports the save.
            extractor.onUserTurn(
                "yaad rakhna, school subah 7 baje hai",
                NovaPersonaMode.NORMAL
            )
            // Explicit flush runs on IO; the manual flush
            // serialises behind it (or does the work itself),
            // so by the time it returns the save is reported.
            extractor.flush()
            assertEquals(1, saved)
            assertEquals(2, repo.stats().total)
        }
}
