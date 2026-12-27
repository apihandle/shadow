package com.shadow.agent.study

import android.content.Context
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * On-device SM-2 study flashcards (v1.5.6).
 *
 * Pure model + scheduling + pruning + export logic (JVM-testable);
 * [FlashcardStore] is the only Android piece. Hard bounds: at most
 * [FlashcardLogic.MAX_CARDS] cards and strictly under
 * [FlashcardLogic.MAX_BYTES] of JSON, enforced on every save by
 * pruning mastered-oldest cards first. Zero background alarms:
 * revision runs only when the user asks or opens the Study tab.
 */
@Serializable
data class Flashcard(
    val id: String = UUID.randomUUID().toString(),
    val topic: String = "",
    val front: String = "",
    val back: String = "",
    val intervalDays: Int = 0,
    val easeFactor: Double = Sm2.DEFAULT_EASE,
    val repetitions: Int = 0,
    /** Epoch millis when this card is next due. 0 = due now. */
    val nextReviewEpoch: Long = 0L,
    val createdEpoch: Long = 0L,
    val lastReviewedEpoch: Long = 0L
) {
    /** Mastered = survived several spaced repetitions. */
    val isMastered: Boolean
        get() = repetitions >= 3 && intervalDays >= 21

    fun isDue(nowEpoch: Long): Boolean = nextReviewEpoch <= nowEpoch
}

/** Standard SM-2 scheduling (pure). */
object Sm2 {
    const val DEFAULT_EASE = 2.5
    const val MIN_EASE = 1.3
    const val DAY_MS = 86_400_000L

    /**
     * Applies one review grade (quality 0..5, clamped) at [nowEpoch]:
     * quality < 3 resets repetitions and re-queues for tomorrow;
     * otherwise intervals go 1 day, 6 days, then interval * ease.
     * Ease moves by the classic SM-2 delta, floored at [MIN_EASE].
     */
    fun update(card: Flashcard, quality: Int, nowEpoch: Long): Flashcard {
        val q = quality.coerceIn(0, 5)
        val ease = max(
            MIN_EASE,
            card.easeFactor +
                (0.1 - (5 - q) * (0.08 + (5 - q) * 0.02))
        )
        val repetitions: Int
        val interval: Int
        if (q < 3) {
            repetitions = 0
            interval = 1
        } else {
            repetitions = card.repetitions + 1
            interval = when (card.repetitions) {
                0 -> 1
                1 -> 6
                else -> max(
                    1,
                    (card.intervalDays * card.easeFactor).roundToInt()
                )
            }
        }
        return card.copy(
            intervalDays = interval,
            easeFactor = ease,
            repetitions = repetitions,
            nextReviewEpoch = nowEpoch + interval * DAY_MS,
            lastReviewedEpoch = nowEpoch
        )
    }
}

/** Pure bounds, ordering, codec and export for flashcards. */
object FlashcardLogic {
    const val MAX_CARDS = 500
    const val MAX_BYTES = 200 * 1024
    const val MAX_TOPIC_CHARS = 120
    const val MAX_SIDE_CHARS = 1_000

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val listSerializer = ListSerializer(Flashcard.serializer())

    /** Trims and caps fields so one card can never blow the budget. */
    fun normalized(card: Flashcard): Flashcard = card.copy(
        topic = card.topic.trim().take(MAX_TOPIC_CHARS),
        front = card.front.trim().take(MAX_SIDE_CHARS),
        back = card.back.trim().take(MAX_SIDE_CHARS),
        easeFactor = max(Sm2.MIN_EASE, card.easeFactor),
        intervalDays = max(0, card.intervalDays),
        repetitions = max(0, card.repetitions)
    )

    fun encode(cards: List<Flashcard>): String =
        json.encodeToString(listSerializer, cards.map(::normalized))

    /** Corrupt/blank input decodes to empty, never throws. */
    fun decode(text: String?): List<Flashcard> {
        if (text.isNullOrBlank()) return emptyList()
        return runCatching {
            json.decodeFromString(listSerializer, text)
                .map(::normalized)
                .filter { it.front.isNotBlank() || it.back.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    fun encodedBytes(cards: List<Flashcard>): Int =
        encode(cards).toByteArray(Charsets.UTF_8).size

    /**
     * Enforces <= [MAX_CARDS] and < [MAX_BYTES]: prunes mastered
     * cards first (oldest last-reviewed/created first), then the
     * oldest remaining cards. The newest card is pruned last, so a
     * just-saved card survives unless it alone exceeds the cap
     * (field caps make that impossible in practice).
     */
    fun prune(cards: List<Flashcard>): List<Flashcard> {
        val kept = cards.map(::normalized).toMutableList()
        fun overBudget(): Boolean =
            kept.size > MAX_CARDS || encodedBytes(kept) >= MAX_BYTES
        while (kept.size > 1 && overBudget()) {
            val victim = kept.minWithOrNull(
                compareBy<Flashcard>(
                    { if (it.isMastered) 0 else 1 },
                    { max(it.lastReviewedEpoch, it.createdEpoch) },
                    { it.createdEpoch }
                )
            ) ?: break
            // Never prune the single newest card while others remain.
            val newest = kept.maxByOrNull { it.createdEpoch }
            val target = if (victim == newest && kept.size > 1) {
                kept.filter { it != newest }.minWithOrNull(
                    compareBy<Flashcard>(
                        { if (it.isMastered) 0 else 1 },
                        { max(it.lastReviewedEpoch, it.createdEpoch) }
                    )
                ) ?: victim
            } else {
                victim
            }
            kept.remove(target)
        }
        return kept
    }

    /**
     * Due cards for a quiz, weakest/most-overdue first: lowest ease
     * (struggled most), then earliest due date. Optional topic
     * filter is a case-insensitive substring match.
     */
    fun dueCards(
        cards: List<Flashcard>,
        nowEpoch: Long,
        topic: String? = null,
        limit: Int = 20
    ): List<Flashcard> {
        val wanted = topic?.trim()?.lowercase().orEmpty()
        return cards
            .filter { it.isDue(nowEpoch) }
            .filter {
                wanted.isEmpty() ||
                    it.topic.lowercase().contains(wanted)
            }
            .sortedWith(
                compareBy<Flashcard>({ it.easeFactor })
                    .thenBy { it.nextReviewEpoch }
                    .thenBy { it.createdEpoch }
            )
            .take(limit.coerceIn(1, 50))
    }

    fun dueCount(cards: List<Flashcard>, nowEpoch: Long): Int =
        cards.count { it.isDue(nowEpoch) }

    /** SAF export payloads (pure string building). */
    fun exportJson(cards: List<Flashcard>): String = encode(cards)

    fun exportCsv(cards: List<Flashcard>): String = buildString {
        append(
            "id,topic,front,back,intervalDays,easeFactor," +
                "repetitions,nextReviewEpoch,createdEpoch," +
                "lastReviewedEpoch\n"
        )
        cards.forEach { card ->
            append(
                listOf(
                    card.id, card.topic, card.front, card.back,
                    card.intervalDays.toString(),
                    card.easeFactor.toString(),
                    card.repetitions.toString(),
                    card.nextReviewEpoch.toString(),
                    card.createdEpoch.toString(),
                    card.lastReviewedEpoch.toString()
                ).joinToString(",") { csvCell(it) }
            )
            append('\n')
        }
    }

    private fun csvCell(value: String): String =
        if (value.any { it == ',' || it == '"' || it == '\n' }) {
            "\"" + value.replace("\"", "\"\"") + "\""
        } else {
            value
        }
}

/**
 * Persists flashcards as one bounded JSON blob in SharedPreferences
 * "nova_flashcards" (sync API like [StudyProfileStore]; the blob is
 * capped under 200 KB so reads/writes stay trivial). No alarms, no
 * cloud, no storage permission.
 */
class FlashcardStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun loadAll(): List<Flashcard> =
        FlashcardLogic.decode(prefs.getString(KEY_CARDS_JSON, null))

    /** Saves a new card (due immediately); returns the stored card. */
    @Synchronized
    fun save(topic: String, front: String, back: String): Flashcard {
        val now = System.currentTimeMillis()
        val card = FlashcardLogic.normalized(
            Flashcard(
                topic = topic,
                front = front,
                back = back,
                nextReviewEpoch = now,
                createdEpoch = now
            )
        )
        persist(loadAll() + card)
        return card
    }

    /** Applies an SM-2 grade; returns the updated card or null. */
    @Synchronized
    fun grade(cardId: String, quality: Int): Flashcard? {
        val cards = loadAll()
        val existing = cards.firstOrNull { it.id == cardId }
            ?: return null
        val updated = Sm2.update(
            existing, quality, System.currentTimeMillis()
        )
        persist(cards.map { if (it.id == cardId) updated else it })
        return updated
    }

    @Synchronized
    fun dueCards(topic: String? = null, limit: Int = 20): List<Flashcard> =
        FlashcardLogic.dueCards(
            loadAll(), System.currentTimeMillis(), topic, limit
        )

    @Synchronized
    fun dueCount(): Int = FlashcardLogic.dueCount(
        loadAll(), System.currentTimeMillis()
    )

    /**
     * Replaces the whole deck (backup restore / rollback).
     * Bounds are re-enforced by [FlashcardLogic.prune].
     */
    @Synchronized
    fun replaceAll(cards: List<Flashcard>) {
        persist(cards)
    }

    private fun persist(cards: List<Flashcard>) {
        val bounded = FlashcardLogic.prune(cards)
        prefs.edit()
            .putString(KEY_CARDS_JSON, FlashcardLogic.encode(bounded))
            .apply()
    }

    companion object {
        const val PREFS_NAME = "nova_flashcards"
        const val KEY_CARDS_JSON = "cards_json"
    }
}
