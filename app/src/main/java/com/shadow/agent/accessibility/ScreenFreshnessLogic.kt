package com.shadow.agent.accessibility

/**
 * Stale-screen guard (v1.5.22, pure/JVM-tested).
 *
 * Device bug: Nova opened the browser, described it, the USER
 * then opened Facebook himself and asked again — Nova kept
 * describing the browser 3-4 times, answering from conversation
 * memory instead of looking again. Two code-level defences:
 *
 * 1. [ScreenQuestionIntent] recognises "what's on screen / ab
 *    dekho" turns so the code path can invalidate every cached
 *    snapshot before the model answers: the next observation is
 *    forced FULL and fresh, never a delta against a screen the
 *    user may have left.
 * 2. [SnapshotFreshness] stamps every cached snapshot with its
 *    foreground package + capture time and REJECTS it when the
 *    foreground package differs, the stamp is missing/stale, or
 *    the turn is a screen question (a screen answer must come
 *    from an observation taken in THIS turn, always).
 */
object ScreenQuestionIntent {

    /**
     * Phrases (Hinglish / English / Devanagari) that ask about
     * the CURRENT screen or tell Nova to look again. Matched on
     * the lowercased, punctuation-stripped text. Deliberately
     * includes re-look insistence ("ab dekho", "phir se dekho")
     * because that is exactly how the user had to break the
     * stale-answer loop on device.
     */
    private val PHRASES = listOf(
        // Hinglish: what's on screen / what is showing
        "screen par kya", "screen pe kya", "screen par hai",
        "screen pe hai", "screen par dikh", "screen pe dikh",
        "kya dikh raha", "kya dikhai de raha",
        "screen me kya", "screen mein kya",
        "kaun sa app khula", "konsa app khula",
        "kaunsi app khuli", "konsi app khuli",
        "ab kya hai screen", "ab screen par", "ab screen pe",
        "screen badal", "screen change ho",
        // Hinglish: look / look again
        "ab dekho", "abhi dekho", "phir se dekho",
        "fir se dekho", "dobara dekho", "screen dekho",
        "screen ko dekho", "dekho screen", "dekh kar batao",
        "dekh ke batao", "screen batao", "screen par batao",
        // English
        "what's on screen", "whats on screen",
        "what is on screen", "what is on the screen",
        "what's on the screen", "whats on the screen",
        "what do you see", "look at the screen",
        "look again", "check the screen", "see the screen",
        "which app is open", "what app is open",
        "screen changed", "i changed the screen",
        "what is showing", "what's showing",
        // Devanagari
        "स्क्रीन पर क्या", "स्क्रीन पे क्या", "अब देखो",
        "फिर से देखो", "दोबारा देखो", "स्क्रीन देखो",
        "क्या दिख रहा", "कौन सा ऐप खुला", "स्क्रीन बदल"
    )

    /**
     * True when [text] asks about the current screen or tells
     * Nova to look (again). Such a turn must be answered from a
     * fresh observation in that same turn — never from a cached
     * snapshot or conversation memory.
     */
    fun isScreenQuestion(text: String?): Boolean {
        val normalized = text.orEmpty().lowercase()
            // \p{M} keeps Devanagari combining marks (vowel
            // signs/virama); without it "स्क्रीन" was mangled
            // and never matched the Devanagari phrases.
            .replace(Regex("[^\\p{L}\\p{M}\\p{N}' ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (normalized.isEmpty()) return false
        return PHRASES.any { normalized.contains(it) }
    }
}

/**
 * Package + timestamp stamp carried by every cached snapshot
 * (indexed element cache, delta-snapshot state) and the rule
 * for when that cache may still be trusted.
 */
object SnapshotFreshness {

    /**
     * A cached snapshot older than this is never trusted for a
     * delta/index reuse: the user may have scrolled, typed, or
     * switched apps without Nova acting. Screen QUESTIONS are
     * stricter still — they always force a fresh observation.
     */
    const val MAX_CACHE_AGE_MS = 30_000L

    /**
     * True only when a snapshot captured for [cachedPackage] at
     * [capturedAtMs] may be reused while [foregroundPackage] is
     * in front at [nowMs]. Rejected (false) when: this turn is
     * a screen question, either package is blank, the packages
     * differ, the stamp is missing (<= 0), from the future, or
     * older than [MAX_CACHE_AGE_MS].
     */
    fun isUsable(
        cachedPackage: String,
        capturedAtMs: Long,
        foregroundPackage: String,
        nowMs: Long,
        screenQuestion: Boolean = false
    ): Boolean {
        if (screenQuestion) return false
        if (cachedPackage.isBlank() ||
            foregroundPackage.isBlank()
        ) return false
        if (cachedPackage != foregroundPackage) return false
        if (capturedAtMs <= 0L || nowMs < capturedAtMs) {
            return false
        }
        return nowMs - capturedAtMs <= MAX_CACHE_AGE_MS
    }

    /** Inverse of [isUsable]: a fresh observation is required. */
    fun requiresFreshObserve(
        cachedPackage: String,
        capturedAtMs: Long,
        foregroundPackage: String,
        nowMs: Long,
        screenQuestion: Boolean = false
    ): Boolean = !isUsable(
        cachedPackage, capturedAtMs,
        foregroundPackage, nowMs, screenQuestion
    )

    /**
     * True when a TYPE_WINDOW_STATE_CHANGED event for
     * [eventPackage] invalidates a snapshot cached for
     * [cachedPackage]: a different app came to the foreground
     * (possibly opened by the user himself, without Nova), so
     * the cached screen no longer exists. Blank events and
     * Nova's own overlay windows never invalidate; keyboard
     * (IME) windows do not either — the app underneath is
     * unchanged and its indexes stay meaningful.
     */
    fun windowChangeInvalidates(
        cachedPackage: String,
        eventPackage: String?,
        ownPackage: String
    ): Boolean {
        val event = eventPackage?.trim().orEmpty()
        if (event.isEmpty() || cachedPackage.isBlank()) {
            return false
        }
        if (event == cachedPackage || event == ownPackage) {
            return false
        }
        if (isImePackage(event)) return false
        return true
    }

    /** Keyboard packages whose windows overlay the same app. */
    fun isImePackage(packageName: String): Boolean {
        val pkg = packageName.lowercase()
        return pkg.contains("inputmethod") ||
            pkg.endsWith(".latin") ||
            pkg.contains(".keyboard") ||
            pkg.contains("swiftkey") ||
            pkg.contains("gboard")
    }
}
