package com.shadow.agent

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators
import com.shadow.agent.camera.CameraIdleTimer
import com.shadow.agent.camera.CameraLogic
import com.shadow.agent.live.LiveProtocol
import com.shadow.agent.live.ToolCall
import com.shadow.agent.security.BiometricLogic
import com.shadow.agent.security.VaultCrypto
import com.shadow.agent.study.Flashcard
import com.shadow.agent.study.FlashcardLogic
import com.shadow.agent.study.Sm2
import javax.crypto.KeyGenerator
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.6: CameraX idle timer, Keystore-vault AES-GCM, biometric
 * branching, SM-2 flashcards, and the tool declaration set (42 since v1.5.8).
 */
class V156LogicTest {

    // ---- Vault AES-GCM -------------------------------------------

    @Test
    fun `aes gcm roundtrip with unique iv per write`() {
        val key = KeyGenerator.getInstance("AES").apply {
            init(VaultCrypto.KEY_BITS)
        }.generateKey()
        val first = VaultCrypto.encrypt(key, "test-api-key-value")
        val second = VaultCrypto.encrypt(key, "test-api-key-value")
        assertEquals(
            "test-api-key-value", VaultCrypto.decrypt(key, first)
        )
        assertEquals(
            "test-api-key-value", VaultCrypto.decrypt(key, second)
        )
        // Random 12-byte IV: same plaintext seals differently.
        assertNotEquals(first.ivBase64, second.ivBase64)
        assertNotEquals(first.cipherBase64, second.cipherBase64)
        assertEquals(
            VaultCrypto.IV_BYTES,
            java.util.Base64.getDecoder().decode(first.ivBase64).size
        )
        // Wrong key / tampered data decrypts to null, never throws.
        val otherKey = KeyGenerator.getInstance("AES").apply {
            init(VaultCrypto.KEY_BITS)
        }.generateKey()
        assertNull(VaultCrypto.decrypt(otherKey, first))
        assertNull(
            VaultCrypto.decrypt(
                key, first.copy(cipherBase64 = "AAAA")
            )
        )
    }

    // ---- Biometric branching -------------------------------------

    @Test
    fun `biometric plan api30 strong plus device credential`() {
        for (sdk in listOf(30, 31, 35)) {
            val plan = BiometricLogic.plan(sdk)
            assertEquals(
                Authenticators.BIOMETRIC_STRONG or
                    Authenticators.DEVICE_CREDENTIAL,
                plan.authenticators
            )
            // Negative button + DEVICE_CREDENTIAL would throw.
            assertNull(plan.negativeButtonText)
            assertFalse(plan.requiresDeviceSecureCheck)
        }
    }

    @Test
    fun `biometric plan api26 to 29 weak with cancel`() {
        for (sdk in listOf(26, 28, 29)) {
            val plan = BiometricLogic.plan(sdk)
            assertEquals(
                Authenticators.BIOMETRIC_WEAK, plan.authenticators
            )
            assertEquals("Cancel", plan.negativeButtonText)
            assertTrue(plan.requiresDeviceSecureCheck)
        }
    }

    @Test
    fun `biometric enable never locks out`() {
        val success = BiometricManager.BIOMETRIC_SUCCESS
        assertTrue(BiometricLogic.canEnable(35, success, false))
        assertTrue(BiometricLogic.canEnable(28, success, true))
        // Legacy API without a secure lock screen: stays off.
        assertFalse(BiometricLogic.canEnable(28, success, false))
        assertFalse(
            BiometricLogic.canEnable(
                35,
                BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED,
                true
            )
        )
        assertFalse(
            BiometricLogic.canEnable(
                35, BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE, true
            )
        )
    }

    // ---- SM-2 -----------------------------------------------------

    private fun card(
        id: String = "c1",
        interval: Int = 0,
        ease: Double = Sm2.DEFAULT_EASE,
        reps: Int = 0,
        nextReview: Long = 0L,
        created: Long = 0L,
        lastReviewed: Long = 0L,
        topic: String = "Maths",
        front: String = "2+2?",
        back: String = "4"
    ) = Flashcard(
        id = id, topic = topic, front = front, back = back,
        intervalDays = interval, easeFactor = ease,
        repetitions = reps, nextReviewEpoch = nextReview,
        createdEpoch = created, lastReviewedEpoch = lastReviewed
    )

    @Test
    fun `sm2 intervals 1 then 6 then interval times ease`() {
        val now = 1_000_000L
        val first = Sm2.update(card(), quality = 5, nowEpoch = now)
        assertEquals(1, first.intervalDays)
        assertEquals(1, first.repetitions)
        assertEquals(now + Sm2.DAY_MS, first.nextReviewEpoch)
        assertTrue(first.easeFactor > Sm2.DEFAULT_EASE)

        val second = Sm2.update(first, quality = 4, nowEpoch = now)
        assertEquals(6, second.intervalDays)
        assertEquals(2, second.repetitions)

        val third = Sm2.update(second, quality = 4, nowEpoch = now)
        assertEquals(
            Math.round(6 * second.easeFactor).toInt(),
            third.intervalDays
        )
        assertEquals(3, third.repetitions)
    }

    @Test
    fun `sm2 failure resets repetitions and ease floors`() {
        val now = 5_000L
        val failed = Sm2.update(
            card(interval = 30, reps = 4), quality = 1, nowEpoch = now
        )
        assertEquals(0, failed.repetitions)
        assertEquals(1, failed.intervalDays)
        assertEquals(now + Sm2.DAY_MS, failed.nextReviewEpoch)

        var weak = card(ease = 1.35)
        repeat(5) { weak = Sm2.update(weak, 0, now) }
        assertEquals(Sm2.MIN_EASE, weak.easeFactor, 0.0001)
        // Quality is clamped to 0..5.
        assertEquals(
            Sm2.update(card(), 5, now).intervalDays,
            Sm2.update(card(), 99, now).intervalDays
        )
    }

    @Test
    fun `flashcard prune caps at 500 mastered oldest first`() {
        val masteredOld = card(
            id = "mastered-old", interval = 40, reps = 5,
            created = 100L, lastReviewed = 100L
        )
        val fresh = (1..500).map {
            card(id = "fresh-$it", created = 1_000L + it)
        }
        val pruned = FlashcardLogic.prune(listOf(masteredOld) + fresh)
        assertEquals(FlashcardLogic.MAX_CARDS, pruned.size)
        assertFalse(pruned.any { it.id == "mastered-old" })
        assertTrue(pruned.any { it.id == "fresh-500" })
    }

    @Test
    fun `flashcard prune enforces byte cap`() {
        val big = (1..300).map {
            card(
                id = "big-$it",
                front = "q".repeat(900),
                back = "a".repeat(900),
                created = it.toLong()
            )
        }
        val pruned = FlashcardLogic.prune(big)
        assertTrue(pruned.size < big.size)
        assertTrue(
            FlashcardLogic.encodedBytes(pruned) <
                FlashcardLogic.MAX_BYTES
        )
        // Newest survives pruning.
        assertTrue(pruned.any { it.id == "big-300" })
    }

    @Test
    fun `due cards weakest and most overdue first with topic`() {
        val now = 10 * Sm2.DAY_MS
        val cards = listOf(
            card(
                id = "easy", ease = 2.6, nextReview = now - 100,
                topic = "Maths"
            ),
            card(
                id = "weak", ease = 1.4, nextReview = now - 50,
                topic = "Maths"
            ),
            card(
                id = "future", ease = 1.3,
                nextReview = now + Sm2.DAY_MS, topic = "Maths"
            ),
            card(
                id = "science", ease = 1.3, nextReview = now - 10,
                topic = "Science"
            )
        )
        assertEquals(
            listOf("weak", "easy"),
            FlashcardLogic.dueCards(cards, now, topic = "maths")
                .map { it.id }
        )
        assertEquals(3, FlashcardLogic.dueCount(cards, now))
        // Codec round-trip + CSV escaping.
        assertEquals(
            cards.map { it.id },
            FlashcardLogic.decode(FlashcardLogic.encode(cards))
                .map { it.id }
        )
        assertTrue(
            FlashcardLogic.exportCsv(
                listOf(card(front = "a,\"b\""))
            ).contains("\"a,\"\"b\"\"\"")
        )
        assertTrue(FlashcardLogic.decode("not json").isEmpty())
    }

    // ---- Camera ---------------------------------------------------

    @Test
    fun `camera idle timer unbinds after 60 seconds`() {
        val timer = CameraIdleTimer()
        assertFalse(timer.shouldUnbind(1_000_000L))
        timer.start(0L)
        assertFalse(timer.shouldUnbind(59_999L))
        assertTrue(timer.shouldUnbind(60_000L))
        timer.touch(60_000L)
        assertFalse(timer.shouldUnbind(119_999L))
        assertTrue(timer.shouldUnbind(120_000L))
        assertEquals(0L, timer.remainingMs(120_000L))
    }

    @Test
    fun `camera downscale caps longest side at 720`() {
        assertEquals(
            720 to 540, CameraLogic.downscaledSize(1920, 1440)
        )
        assertEquals(
            540 to 720, CameraLogic.downscaledSize(1440, 1920)
        )
        assertEquals(640 to 480, CameraLogic.downscaledSize(640, 480))
        assertEquals(1 to 1, CameraLogic.downscaledSize(0, 0))
    }

    @Test
    fun `typed camera request matcher is narrow`() {
        assertTrue(
            CameraLogic.isCameraRequest("camera se ye sawal dekho")
        )
        assertTrue(
            CameraLogic.isCameraRequest("photo kheench kar solve karo")
        )
        assertFalse(
            CameraLogic.isCameraRequest("camera kaise kaam karta hai")
        )
        assertFalse(
            CameraLogic.isCameraRequest("quadratic equation samjhao")
        )
    }

    // ---- Tools ----------------------------------------------------

    @Test
    fun `44 tools including flashcard quiz ocr focus no camera tool`() {
        val names = LiveProtocol.toolDeclarations().map {
            it.jsonObject["name"]!!.jsonPrimitive.content
        }
        assertEquals(44, names.size)
        assertEquals(names.size, names.toSet().size)
        assertTrue("save_study_flashcard" in names)
        assertTrue("start_revision_quiz" in names)
        // Camera is a UI action, never a model tool.
        assertFalse("see_camera_frame" in names)
        for (name in listOf(
            "save_study_flashcard", "start_revision_quiz"
        )) {
            val call = ToolCall("1", name, emptyMap())
            assertTrue(
                LiveProtocol.plannedActionFor(call) != null
            )
            assertTrue(
                name in LiveProtocol.ACCESSIBILITY_OPTIONAL_TOOLS
            )
        }
    }
}
