package com.shadow.agent.study

/**
 * Hands-Free Audio Quiz rules (v1.5.10 Feature 3, pure).
 *
 * The quiz reads due SM-2 card fronts aloud with the offline
 * TTS engine, pauses for recall, speaks the answer, and takes
 * an Easy/Good/Hard self-rating that maps onto the existing
 * SM-2 quality scale (see [Sm2.update]) — zero Gemini tokens.
 */
object AudioQuizLogic {

    /** Default recall pause between question and answer. */
    const val DEFAULT_PAUSE_MS = 4_000L

    /** Selectable recall pauses shown in the quiz UI. */
    val PAUSE_OPTIONS_MS = listOf(2_000L, 4_000L, 6_000L)

    /** Cards per hands-free session. */
    const val MAX_CARDS_PER_QUIZ = 20

    enum class Rating(val label: String) {
        HARD("Hard"),
        GOOD("Good"),
        EASY("Easy")
    }

    /**
     * SM-2 quality for a self-rating, matching the classic
     * scale: Hard = recalled with serious difficulty (3, ease
     * drops, interval still grows), Good = recalled after some
     * hesitation (4), Easy = perfect recall (5).
     */
    fun qualityFor(rating: Rating): Int = when (rating) {
        Rating.HARD -> 3
        Rating.GOOD -> 4
        Rating.EASY -> 5
    }

    /** Pause clamped to a sane hands-free range. */
    fun normalizedPauseMs(pauseMs: Long): Long =
        pauseMs.coerceIn(1_000L, 15_000L)
}
