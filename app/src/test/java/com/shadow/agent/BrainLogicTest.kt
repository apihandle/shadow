package com.shadow.agent

import com.shadow.agent.brain.BrainCategories
import com.shadow.agent.brain.BrainLogic
import com.shadow.agent.brain.BrainMemory
import com.shadow.agent.brain.BrainMemoryDao
import com.shadow.agent.brain.BrainMemoryEntity
import com.shadow.agent.brain.BrainTextCipher
import com.shadow.agent.brain.NovaBrainRepository
import com.shadow.agent.security.VaultCrypto
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Nova Brain (v1.5.19): privacy, extraction, dedupe, retrieval. */
class BrainLogicTest {

    private fun memory(
        id: Long,
        category: String,
        text: String,
        pinned: Boolean = false,
        confidence: Float = 0.9f,
        updatedAt: Long = 1_000L
    ) = BrainMemory(id, category, text, pinned, confidence, updatedAt)

    // ---- Privacy filter: never save secrets -----------------------

    @Test
    fun `secrets are never stored`() {
        val secrets = listOf(
            "my PIN is 1234",
            "mera upi pin 4321 hai",
            "password is hunter2",
            "OTP 483920 aaya hai",
            "card cvv 123",
            "bank account number 123456789012",
            "upi id vikash@okhdfcbank",
            "IFSC SBIN0123456",
            "pattern lock is L shape",
            "debit card 4111 1111 1111 1111",
            "aadhaar 1234 5678 9012",
            "call me on 9876543210",
            "api key AIzaSyD1234567890abcdefghij"
        )
        for (secret in secrets) {
            assertTrue(secret, BrainLogic.containsSecret(secret))
            assertNull(secret, BrainLogic.sanitizeText(secret))
            assertTrue(
                secret,
                BrainLogic.extractCandidates(
                    "remember that $secret"
                ).isEmpty()
            )
        }
    }

    @Test
    fun `ordinary memories pass the privacy filter`() {
        assertFalse(BrainLogic.containsSecret("User likes cricket"))
        assertFalse(
            BrainLogic.containsSecret("User lives in Gorakhpur")
        )
        // "pin" inside other words must not trip the filter.
        assertFalse(
            BrainLogic.containsSecret("User likes spinning tops")
        )
    }

    // ---- Extraction -------------------------------------------------

    @Test
    fun `extracts profile preference goal and instruction`() {
        val name = BrainLogic.extractCandidates(
            "mera naam Vikash hai"
        )
        assertEquals(1, name.size)
        assertEquals(BrainCategories.PROFILE, name[0].category)
        assertEquals("User's name is Vikash", name[0].text)

        val city = BrainLogic.extractCandidates(
            "main Gorakhpur me rehta hun"
        )
        assertEquals("User lives in Gorakhpur", city[0].text)

        val like = BrainLogic.extractCandidates(
            "mujhe cricket pasand hai"
        )
        assertTrue(like.any { it.text == "User likes cricket" })

        val dislike = BrainLogic.extractCandidates(
            "mujhe maths pasand nahi hai"
        )
        assertTrue(
            dislike.any { it.text.startsWith("User dislikes") }
        )
        assertFalse(
            dislike.any { it.text.startsWith("User likes") }
        )

        val goal = BrainLogic.extractCandidates(
            "my goal is to become a developer"
        )
        assertEquals(BrainCategories.PROJECT_GOAL, goal[0].category)

        val instruction = BrainLogic.extractCandidates(
            "yaad rakho, hamesha Hindi me jawab dena"
        )
        assertTrue(instruction.isNotEmpty())
        assertEquals(
            BrainCategories.INSTRUCTION, instruction[0].category
        )
    }

    @Test
    fun `questions and small talk extract nothing`() {
        assertTrue(
            BrainLogic.extractCandidates("mera naam kya hai?")
                .isEmpty()
        )
        assertTrue(
            BrainLogic.extractCandidates("main khush hun").isEmpty()
        )
        assertTrue(BrainLogic.extractCandidates("ok").isEmpty())
    }

    // ---- Dedupe / conflict ------------------------------------------

    @Test
    fun `slot conflict and similarity dedupe`() {
        val existing = listOf(
            memory(1, "PROFILE", "User lives in Delhi"),
            memory(2, "PREFERENCE", "User likes cricket matches")
        )
        // Same slot, new value: update row 1 (recency wins).
        assertEquals(
            1L,
            BrainLogic.findDuplicate(
                existing, "PROFILE", "User lives in Mumbai"
            )?.id
        )
        // Near-identical preference dedupes.
        assertEquals(
            2L,
            BrainLogic.findDuplicate(
                existing, "PREFERENCE",
                "User likes cricket matches a lot"
            )?.id
        )
        // Unrelated memory is new.
        assertNull(
            BrainLogic.findDuplicate(
                existing, "PROJECT_GOAL",
                "User's goal: learn Android development"
            )
        )
    }

    // ---- Retrieval + context block -----------------------------------

    @Test
    fun `ranking prefers relevant pinned recent memories`() {
        val now = 100L * 86_400_000L
        val memories = listOf(
            memory(1, "PREFERENCE", "User likes cricket", updatedAt = now),
            memory(2, "PREFERENCE", "User likes football", updatedAt = now),
            memory(
                3, "PROFILE", "User lives in Gorakhpur",
                pinned = true, updatedAt = now - 90L * 86_400_000L
            )
        )
        val ranked = BrainLogic.rank(memories, "cricket", now)
        assertEquals(1L, ranked[0].id)

        val block = BrainLogic.contextBlockFrom(
            memories, "cricket", now
        )
        assertTrue(block.contains("User likes cricket"))
        assertTrue(block.length <= BrainLogic.CONTEXT_MAX_CHARS)
        assertEquals(
            "",
            BrainLogic.contextBlockFrom(emptyList(), "x", now)
        )
    }

    @Test
    fun `context block respects token cap with many memories`() {
        val now = System.currentTimeMillis()
        val many = (1..100).map { i ->
            memory(
                i.toLong(), "OBSERVATION",
                "Observation number $i about topic $i with " +
                    "some extra descriptive words here",
                updatedAt = now - i * 1000L
            )
        }
        val block = BrainLogic.contextBlockFrom(many, "topic", now)
        assertTrue(block.length <= BrainLogic.CONTEXT_MAX_CHARS)
        assertTrue(block.contains("NOVA BRAIN"))
    }

    // ---- Export / import ----------------------------------------------

    @Test
    fun `export import roundtrip drops secrets`() {
        val memories = listOf(
            memory(1, "PROFILE", "User lives in Gorakhpur", pinned = true),
            memory(2, "PREFERENCE", "User likes cricket")
        )
        val exported = BrainLogic.exportJson(memories, 123L)
        val imported = BrainLogic.parseImport(exported)
        assertEquals(2, imported?.size)
        assertEquals(
            setOf("user lives in gorakhpur"),
            BrainLogic.parseImportPinned(exported)
        )
        val poisoned = """{"version":1,"memories":[
            {"category":"PROFILE","text":"my PIN is 1234"},
            {"category":"WRONG","text":"User likes chess"}
        ]}"""
        val parsed = BrainLogic.parseImport(poisoned)
        assertEquals(1, parsed?.size)
        assertEquals(BrainCategories.OBSERVATION, parsed?.get(0)?.category)
        assertNull(BrainLogic.parseImport("not json"))
    }

    // ---- Repository over fake DAO + real AES-GCM cipher ---------------

    private class FakeDao : BrainMemoryDao {
        val rows = mutableListOf<BrainMemoryEntity>()
        private var nextId = 1L
        override suspend fun all() =
            rows.sortedByDescending { it.updatedAt }
        override suspend fun insert(entity: BrainMemoryEntity): Long {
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

    @Test
    fun `repository exact api dedupes encrypts and refuses secrets`() =
        runBlocking {
            val dao = FakeDao()
            var now = 1_000L
            val repo = NovaBrainRepository(dao, testCipher()) { now }

            val id = repo.upsert("PROFILE", "User lives in Delhi")
            assertTrue(id > 0)
            // Stored text is ciphertext, never plaintext.
            assertFalse(
                dao.rows[0].textCipher.contains("Delhi")
            )
            // Conflict: same slot updates in place, recency wins.
            now = 2_000L
            val id2 = repo.upsert("PROFILE", "User lives in Mumbai")
            assertEquals(id, id2)
            assertEquals(1, repo.stats().total)
            assertEquals(
                "User lives in Mumbai",
                repo.search("Mumbai")[0].text
            )
            // Secret refused.
            assertEquals(
                -1L,
                repo.upsert("PROFILE", "my UPI PIN is 1234")
            )
            // Pin / history / context / export / wipe.
            assertTrue(repo.setPinned(id, true))
            assertTrue(repo.history("")[0].pinned)
            assertTrue(
                repo.contextBlock("").contains("Mumbai")
            )
            val exported = repo.exportJson()
            repo.wipeAll()
            assertEquals(0, repo.stats().total)
            assertEquals(1, repo.importJson(exported))
            assertTrue(repo.search("")[0].pinned)
            assertTrue(repo.delete(repo.search("")[0].id))
            assertEquals(0, repo.stats().total)
        }

    @Test
    fun `ingest user turn stores extracted candidates only`() =
        runBlocking {
            val repo = NovaBrainRepository(FakeDao(), testCipher())
            assertEquals(
                1, repo.ingestUserTurn("mera naam Vikash hai")
            )
            assertEquals(
                0,
                repo.ingestUserTurn("mera OTP 123456 yaad rakho")
            )
            assertEquals(1, repo.stats().total)
        }
}
