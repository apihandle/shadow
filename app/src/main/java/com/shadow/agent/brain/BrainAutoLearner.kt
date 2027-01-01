package com.shadow.agent.brain

import android.util.Log
import com.shadow.agent.persona.NovaPersonaMode
import com.shadow.agent.ui.chat.ChatLogic
import com.shadow.agent.ui.chat.GeminiChatClient

/**
 * Brain auto-learner (v1.5.26): the ONE learning path for
 * completed user turns in BOTH modes (Chat tab + Live voice/
 * typed turns via [BrainTurnExtractor]).
 *
 * Why Brain stayed empty before: Chat only fed the extractor
 * in GF mode, and Normal turns only ran narrow deterministic
 * patterns, so ordinary Hinglish conversation saved nothing.
 * Now every completed user turn is extracted with
 * gemini-3.5-flash-lite ([ChatLogic.CHAT_MODEL]), deduped and
 * persisted through [NovaBrainRepository] (Room, encrypted,
 * privacy filter on every upsert).
 *
 * Scope isolation: PROFILE facts are SHARED_PREFS; everything
 * else is GF_ONLY when said in GF mode and NORMAL_ONLY when
 * said in Normal (see [BrainLogic.scopeFor]).
 *
 * Explicit "yaad rakhna / remember that ..." saves
 * deterministically and immediately (no model round-trip) and
 * reports through [onExplicitSaved] so the caller can show
 * "Brain me save ho gaya ✓".
 *
 * Failures are logged (Log.w, tag [TAG]) and degrade to the
 * deterministic local extractor — never silently swallowed,
 * never leaking scope.
 */
class BrainAutoLearner(
    private val repository: NovaBrainRepository,
    private val apiKeyProvider: () -> String = { "" },
    /**
     * Model seam for tests: given the extraction prompt,
     * return the raw model reply, or null on failure.
     * Null (production) = GeminiChatClient with CHAT_MODEL.
     */
    private val modelExtract: (suspend (String) -> String?)? =
        null,
    /** Called with the count written for explicit remembers. */
    private val onExplicitSaved: (Int) -> Unit = {},
    private val logger: (String, Throwable?) -> Unit =
        { message, error ->
            if (error != null) {
                Log.w(TAG, message, error)
            } else {
                Log.w(TAG, message)
            }
        }
) {

    /** Outcome of one learn batch, for UI toast/status. */
    data class Result(
        val written: Int,
        val explicitRemember: Boolean
    )

    /**
     * Learn from completed user [turns] said in [mode].
     * Returns how many memories were written/updated.
     */
    suspend fun learn(
        turns: List<String>,
        mode: NovaPersonaMode
    ): Result {
        val cleaned = turns.map { it.trim() }
            .filter { it.isNotEmpty() }
            .takeLast(MAX_BATCH_TURNS)
        if (cleaned.isEmpty()) return Result(0, false)

        // Explicit remembers first: deterministic, immediate,
        // and removed from the model batch so the same fact
        // is not extracted (and billed) twice.
        var written = 0
        var explicit = false
        val rest = mutableListOf<String>()
        for (turn in cleaned) {
            if (BrainLogic.isExplicitRemember(turn)) {
                explicit = true
                val candidates =
                    BrainLogic.explicitRememberCandidates(
                        turn, mode
                    )
                if (candidates.isEmpty()) {
                    // Secret-bearing or payload-free explicit
                    // remember: refused honestly, logged.
                    logger(
                        "explicit remember refused " +
                            "(secret or empty payload)",
                        null
                    )
                    rest += turn
                } else {
                    written += runCatching {
                        repository.ingestCandidates(candidates)
                    }.onFailure { error ->
                        logger(
                            "explicit remember persist failed",
                            error
                        )
                    }.getOrDefault(0)
                }
            } else {
                rest += turn
            }
        }
        if (explicit && written > 0) {
            runCatching { onExplicitSaved(written) }
                .onFailure { error ->
                    logger("onExplicitSaved failed", error)
                }
        }
        if (rest.isEmpty()) return Result(written, explicit)

        // Model extraction for the remaining turns.
        val prompt = BrainLogic.extractionPrompt(rest, mode)
        val raw = extractWithModel(prompt)
        if (raw != null) {
            val candidates = BrainLogic.parseExtraction(
                raw, mode
            )
            if (candidates.isNotEmpty()) {
                written += runCatching {
                    repository.ingestCandidates(candidates)
                }.onFailure { error ->
                    logger("model candidates persist failed", error)
                }.getOrDefault(0)
            }
            // Model said nothing durable ([]): trust it, do
            // not fall back and invent memories.
            return Result(written, explicit)
        }

        // No key / offline / API failure: deterministic local
        // patterns, still scope-isolated via ingestUserTurn.
        for (turn in rest) {
            written += runCatching {
                repository.ingestUserTurn(turn, mode)
            }.onFailure { error ->
                logger("local ingest failed", error)
            }.getOrDefault(0)
        }
        return Result(written, explicit)
    }

    /** Raw model reply, or null when unavailable/failed. */
    private suspend fun extractWithModel(
        prompt: String
    ): String? {
        modelExtract?.let { seam ->
            return runCatching { seam(prompt) }
                .onFailure { error ->
                    logger("model extraction failed", error)
                }.getOrNull()
        }
        val key = runCatching { apiKeyProvider().trim() }
            .onFailure { error ->
                logger("api key provider failed", error)
            }.getOrDefault("")
        if (key.isEmpty()) {
            logger(
                "no API key: local Brain extraction only",
                null
            )
            return null
        }
        val result = runCatching {
            GeminiChatClient.stream(
                apiKey = key,
                history = emptyList(),
                parts = listOf(ChatLogic.Part.Text(prompt)),
                model = ChatLogic.CHAT_MODEL,
                onDelta = {}
            )
        }.onFailure { error ->
            logger("model extraction threw", error)
        }.getOrNull()
        return when (result) {
            is GeminiChatClient.Result.Ok -> result.fullText
            is GeminiChatClient.Result.Failed -> {
                logger(
                    "model extraction failed: " +
                        result.message,
                    null
                )
                null
            }
            null -> null
        }
    }

    companion object {
        const val TAG = "NovaBrainLearner"
        const val MAX_BATCH_TURNS = 12
        /** Extraction model: gemini-3.5-flash-lite. */
        const val MODEL = ChatLogic.CHAT_MODEL
    }
}
