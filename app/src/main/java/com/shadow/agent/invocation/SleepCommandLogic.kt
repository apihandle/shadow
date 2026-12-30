package com.shadow.agent.invocation

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * "Nova, so jao" sleep/standby command (v1.5.19).
 *
 * Pure phrase matching, deliberately conservative: the whole
 * utterance (after normalization, an optional leading "hey"
 * and an optional trailing "please") must BE one of the sleep
 * phrases. A sentence that merely contains a phrase — "nova
 * so jao kal subah jaldi uthna hai" — is conversation for
 * Gemini, never a sleep trigger, so Nova cannot be put to
 * sleep by a story, a quote or a half-heard transcript.
 *
 * Detection runs in three places, all through this object:
 * the Live input transcript (accumulated user turn), the
 * offline LocalCommandRouter, and typed input. The action
 * itself (stop TTS/Live audio, close overlay, haptic/chime,
 * standby, re-arm wake after cooldown) lives in the app
 * container; this file only decides and holds standby state.
 */
object SleepCommandLogic {

    /** Exact sleep phrases (v1.5.19 spec, order preserved). */
    val PHRASES: List<String> = listOf(
        "nova chup ho jao",
        "nova band ho jao",
        "nova so jao",
        "chup ho jao",
        "so jao",
        "band ho jao",
        "go to sleep",
        "stop listening",
        "shut up nova",
        "bye nova"
    )

    /**
     * Lowercase, punctuation stripped, whitespace collapsed.
     * Devanagari is preserved as-is (no phrase uses it yet);
     * only ASCII punctuation becomes a separator.
     */
    fun normalize(raw: String): String = raw.lowercase()
        .replace(Regex("[^a-z0-9\\u0900-\\u097F ]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    /** The matched phrase, or null when [raw] is not a sleep command. */
    fun matchedPhrase(raw: String): String? {
        var text = normalize(raw)
        if (text.isEmpty()) return null
        // "hey nova so jao" / "hey so jao" — wake prefix is
        // addressing, not part of the command.
        if (text.startsWith("hey ")) text = text.removePrefix("hey ")
        // Politeness suffix does not change the command.
        for (suffix in listOf(" please", " pls")) {
            if (text.endsWith(suffix)) {
                text = text.removeSuffix(suffix).trim()
            }
        }
        return PHRASES.firstOrNull { it == text }
    }

    fun isSleepCommand(raw: String): Boolean =
        matchedPhrase(raw) != null

    /**
     * Cooldown before the wake word re-arms after sleep: long
     * enough that the sleep chime / echo tail (>= the 1200 ms
     * echo cooldown) can never re-trigger "Hey Nova".
     */
    const val REARM_COOLDOWN_MS = 2_000L

    const val STANDBY_REASON =
        "Standby — \"Hey Nova\" bolne par Nova jaag jayegi"
}

/**
 * Process-wide standby state (v1.5.19). Entered only by an
 * explicit sleep command; exited by a wake-word detection or
 * any explicit session start. While standby, Live/TTS are
 * stopped and only the wake word listens (when opted in).
 */
object NovaStandby {
    private val _standby = MutableStateFlow(false)
    val standby: StateFlow<Boolean> = _standby.asStateFlow()

    private val _sinceMs = MutableStateFlow(0L)
    val sinceMs: StateFlow<Long> = _sinceMs.asStateFlow()

    fun enter(nowMs: Long = System.currentTimeMillis()) {
        _sinceMs.value = nowMs
        _standby.value = true
    }

    fun exit() {
        _standby.value = false
        _sinceMs.value = 0L
    }
}
