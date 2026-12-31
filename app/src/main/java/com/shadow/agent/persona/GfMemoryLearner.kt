package com.shadow.agent.persona

import com.shadow.agent.brain.BrainLogic
import com.shadow.agent.brain.NovaBrainRepository
import com.shadow.agent.ui.chat.ChatLogic
import com.shadow.agent.ui.chat.GeminiChatClient

/**
 * GF auto-learn (v1.5.23): batched extraction of likes /
 * dislikes / routines / inside jokes from GF-mode user
 * turns with gemini-3.5-flash-lite, stored GF_ONLY so
 * they are injected only in GF mode and never in Normal.
 *
 * Called from BrainTurnExtractor after its debounce, only
 * when GF mode + auto-remember ON. No API key / API
 * failure falls back to the deterministic local extractor
 * (still GF_ONLY) — learning degrades, never leaks scope.
 * The Brain privacy filter applies on every upsert.
 */
class GfMemoryLearner(
    private val repository: NovaBrainRepository,
    private val apiKeyProvider: () -> String
) {

    /** Returns memories written from this batch. */
    suspend fun learn(userTurns: List<String>): Int {
        val turns = userTurns.map { it.trim() }
            .filter { it.isNotEmpty() }
            .takeLast(MAX_BATCH_TURNS)
        if (turns.isEmpty()) return 0
        val key = apiKeyProvider().trim()
        if (key.isNotEmpty()) {
            val result = runCatching {
                GeminiChatClient.stream(
                    apiKey = key,
                    history = emptyList(),
                    parts = listOf(
                        ChatLogic.Part.Text(
                            BrainLogic.gfExtractionPrompt(turns)
                        )
                    ),
                    model = ChatLogic.CHAT_MODEL,
                    onDelta = {}
                )
            }.getOrNull()
            if (result is GeminiChatClient.Result.Ok) {
                val candidates =
                    BrainLogic.parseGfExtraction(result.fullText)
                if (candidates.isNotEmpty()) {
                    return repository
                        .ingestCandidates(candidates)
                }
                // Model said nothing durable: trust it,
                // do not fall back and invent memories.
                return 0
            }
        }
        // Offline / no key / API error: local patterns.
        var written = 0
        for (turn in turns) {
            written += repository.ingestUserTurn(
                turn, NovaPersonaMode.GF
            )
        }
        return written
    }

    companion object {
        const val MAX_BATCH_TURNS = 12
        /** Extraction model: gemini-3.5-flash-lite. */
        const val MODEL = ChatLogic.CHAT_MODEL
    }
}
