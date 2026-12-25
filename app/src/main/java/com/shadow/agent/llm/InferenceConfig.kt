package com.shadow.agent.llm

/**
 * Immutable on-device inference settings for the local language model.
 *
 * A preset is chosen from the phone's hardware profile; every value is
 * validated here so an impossible configuration can never reach native code.
 */
data class InferenceConfig(
    val nCtx: Int,
    val nThreads: Int,
    val nBatch: Int,
    val maxTokens: Int,
    val temperature: Float,
    val topP: Float
) {
    init {
        require(nCtx >= MIN_CONTEXT_TOKENS) {
            "nCtx must be at least $MIN_CONTEXT_TOKENS, was $nCtx"
        }
        require(nThreads >= 1) { "nThreads must be at least 1, was $nThreads" }
        require(nBatch in 1..nCtx) { "nBatch must be within 1..nCtx, was $nBatch" }
        require(maxTokens in 1 until nCtx) {
            "maxTokens must be within 1 until nCtx, was $maxTokens"
        }
        require(temperature >= 0.0f) { "temperature must not be negative, was $temperature" }
        require(topP in MIN_TOP_P..1.0f) { "topP must be within $MIN_TOP_P..1.0, was $topP" }
    }

    companion object {
        private const val MIN_CONTEXT_TOKENS = 256
        private const val MIN_TOP_P = 0.01f

        /** 3-4 GB RAM phones running a 1.5B Q4_K_M model. */
        val ECO = InferenceConfig(
            nCtx = 1024,
            nThreads = 4,
            nBatch = 256,
            maxTokens = 256,
            temperature = 0.2f,
            topP = 0.9f
        )

        /** 6 GB RAM phones running a 3B Q4_K_M model. */
        val BALANCED = InferenceConfig(
            nCtx = 2048,
            nThreads = 6,
            nBatch = 512,
            maxTokens = 384,
            temperature = 0.2f,
            topP = 0.9f
        )

        /** 8 GB or more RAM phones running a 3B-7B Q4_K_M model. */
        val PERFORMANCE = InferenceConfig(
            nCtx = 4096,
            nThreads = 8,
            nBatch = 1024,
            maxTokens = 512,
            temperature = 0.2f,
            topP = 0.95f
        )
    }
}
