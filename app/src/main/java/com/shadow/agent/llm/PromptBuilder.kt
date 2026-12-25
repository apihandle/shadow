package com.shadow.agent.llm

import com.shadow.agent.accessibility.ScreenSnapshot
import com.shadow.agent.core.LlmModelSpec

/**
 * Builds the compact prompt for one agent step.
 *
 * The prompt uses the active model's chat template (ChatML for Qwen,
 * Llama-3 headers for Llama), carries the goal, foreground app, the last
 * three step summaries, an optional loop-recovery hint and the serialized
 * UI tree, and trims UI lines from the end so the whole prompt stays
 * inside the profile's context budget with room left to generate.
 */
class PromptBuilder {

    fun build(
        goal: String,
        snapshot: ScreenSnapshot,
        recentStepSummaries: List<String>,
        recoveryHint: String?,
        modelSpec: LlmModelSpec,
        config: InferenceConfig
    ): String {
        val systemPrompt = SYSTEM_PROMPT
        val userPrompt = buildUserPrompt(
            goal = goal,
            snapshot = snapshot,
            recentStepSummaries = recentStepSummaries,
            recoveryHint = recoveryHint,
            promptTokenBudget = promptTokenBudget(config),
            systemPrompt = systemPrompt
        )
        return if (modelSpec.id.contains("llama", ignoreCase = true)) {
            llamaTemplate(systemPrompt, userPrompt)
        } else {
            chatMlTemplate(systemPrompt, userPrompt)
        }
    }

    private fun buildUserPrompt(
        goal: String,
        snapshot: ScreenSnapshot,
        recentStepSummaries: List<String>,
        recoveryHint: String?,
        promptTokenBudget: Int,
        systemPrompt: String
    ): String {
        val header = buildString {
            appendLine("User goal: $goal")
            appendLine(
                "Current foreground app: " +
                    snapshot.packageName.ifBlank { "unknown" }
            )
            if (recentStepSummaries.isNotEmpty()) {
                appendLine("Previous steps:")
                recentStepSummaries.forEach { summary ->
                    appendLine("- $summary")
                }
            }
            if (!recoveryHint.isNullOrBlank()) {
                appendLine("Recovery hint: $recoveryHint")
            }
            appendLine("Screen elements:")
        }

        val uiLines = snapshot.compactPromptText
            .lines()
            .filter { it.isNotBlank() }
        val fixedTokens = estimateTokens(systemPrompt) +
            estimateTokens(header) + TEMPLATE_OVERHEAD_TOKENS
        var remainingTokens = promptTokenBudget - fixedTokens
        val keptLines = ArrayList<String>()
        for (line in uiLines) {
            val lineTokens = estimateTokens(line) + 1
            if (lineTokens > remainingTokens) break
            keptLines.add(line)
            remainingTokens -= lineTokens
        }
        val uiText = if (keptLines.isEmpty()) {
            "(no elements visible)"
        } else {
            keptLines.joinToString(separator = "\n")
        }
        return header + uiText +
            "\nReply with exactly one JSON action object."
    }

    private fun chatMlTemplate(systemPrompt: String, userPrompt: String): String =
        "<|im_start|>system\n$systemPrompt<|im_end|>\n" +
            "<|im_start|>user\n$userPrompt<|im_end|>\n" +
            "<|im_start|>assistant\n"

    private fun llamaTemplate(systemPrompt: String, userPrompt: String): String =
        "<|begin_of_text|><|start_header_id|>system<|end_header_id|>\n\n" +
            "$systemPrompt<|eot_id|>" +
            "<|start_header_id|>user<|end_header_id|>\n\n" +
            "$userPrompt<|eot_id|>" +
            "<|start_header_id|>assistant<|end_header_id|>\n\n"

    /** Tokens left for the prompt after reserving room to generate. */
    private fun promptTokenBudget(config: InferenceConfig): Int =
        (config.nCtx - config.maxTokens - SAFETY_MARGIN_TOKENS)
            .coerceAtLeast(MIN_PROMPT_TOKENS)

    /** Rough English/Hinglish estimate: about four characters per token. */
    private fun estimateTokens(text: String): Int =
        (text.length + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN

    companion object {
        private const val CHARS_PER_TOKEN = 4
        private const val SAFETY_MARGIN_TOKENS = 64
        private const val MIN_PROMPT_TOKENS = 256
        private const val TEMPLATE_OVERHEAD_TOKENS = 32

        private val SYSTEM_PROMPT = """
            You are Shadow, an offline Android UI agent running fully on the user's phone.
            You control the phone one step at a time by choosing exactly one action.
            Understand user commands in English, Hindi, and Hinglish. For example:
            "YouTube kholo aur search karo" means open YouTube, then tap search, then type.
            "Settings me jao" means open Settings. "Wapas jao" means BACK.
            Output ONLY one valid JSON object matching this schema:
            {"thought": "...", "action": "TAP|LONG_PRESS|TYPE|SWIPE|SCROLL|OPEN_APP|BACK|HOME|WAIT|DONE", "target_id": 0, "text": "", "direction": "UP|DOWN|LEFT|RIGHT|NONE"}
            Rules:
            - target_id must be the id of an element listed on the current screen.
            - For OPEN_APP, put the app name in text. For TYPE, put the exact text to type in text.
            - For SWIPE or SCROLL, set direction. Otherwise set direction to NONE.
            - Never tap password, OTP, or PIN fields. Never make payments.
            - Choose DONE as soon as the user's goal is satisfied. Do not repeat a step that already worked.
        """.trimIndent()
    }
}
