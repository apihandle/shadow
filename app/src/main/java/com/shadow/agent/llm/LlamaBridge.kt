package com.shadow.agent.llm

import android.content.ComponentCallbacks2
import com.shadow.agent.ShadowApplication
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Kotlin entry point to the native llama.cpp engine in `libshadow_llama.so`.
 *
 * Every native call except [cancel] runs on one dedicated thread, so model
 * loading, generation and unloading can never race each other inside JNI.
 * [cancel] only flips a native atomic flag and is safe from any thread,
 * which is what lets the accessibility kill switch stop generation at once.
 *
 * One instance exists for the process, owned by the application container.
 * It registers for system memory trims on creation: at
 * [ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL] it cancels any running
 * generation and unloads the model, so a 3 GB phone reclaims the native
 * memory instead of killing Shadow.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LlamaBridge(application: ShadowApplication) {

    /** Receives each generated token piece as the native engine streams it. */
    fun interface TokenCallback {
        fun onToken(token: String)
    }

    private val inferenceDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val bridgeScope = CoroutineScope(SupervisorJob() + inferenceDispatcher)

    @Volatile
    private var nativeHandle: Long = 0L

    @Volatile
    private var loadedConfig: InferenceConfig? = null

    init {
        application.registerMemoryTrimListener { level ->
            if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
                cancel()
                bridgeScope.launch { unloadModel() }
            }
        }
    }

    fun isModelLoaded(): Boolean = nativeHandle != 0L

    /**
     * Loads the GGUF model at [modelPath] with [config], replacing any model
     * already loaded. Throws if the file is missing or the native engine
     * cannot load it, so a failed load is never mistaken for a ready model.
     */
    suspend fun loadModel(modelPath: String, config: InferenceConfig) {
        val modelFile = File(modelPath)
        require(modelFile.isFile && modelFile.length() > 0L) {
            "Model file does not exist or is empty: $modelPath"
        }
        withContext(inferenceDispatcher) {
            freeLoadedModel()
            nativeInitBackend()
            val handle = nativeLoadModel(
                modelFile.absolutePath,
                config.nCtx,
                config.nThreads,
                config.nBatch
            )
            check(handle != 0L) { "Native engine failed to load model: $modelPath" }
            nativeHandle = handle
            loadedConfig = config
        }
    }

    /**
     * Generates one agent action for [prompt] under the [AgentGrammar] GBNF
     * grammar and returns the complete JSON object. [onToken] receives each
     * token piece as it is produced. Returns an empty string only when
     * generation fails or is cancelled before the first token.
     */
    suspend fun generateActionJson(
        prompt: String,
        onToken: ((String) -> Unit)? = null
    ): String {
        require(prompt.isNotBlank()) { "Prompt must not be blank" }
        return withContext(inferenceDispatcher) {
            val handle = nativeHandle
            val config = loadedConfig
            check(handle != 0L && config != null) { "No model is loaded" }
            val callback = onToken?.let { listener ->
                TokenCallback { token -> listener(token) }
            }
            nativeGenerate(
                handle,
                prompt,
                AgentGrammar.GBNF,
                config.maxTokens,
                config.temperature,
                config.topP,
                callback
            )
        }
    }

    /** Stops the running generation at the next token. Safe from any thread. */
    fun cancel() {
        val handle = nativeHandle
        if (handle != 0L) {
            nativeCancel(handle)
        }
    }

    /** Frees the native model and context. Safe to call when nothing is loaded. */
    suspend fun unloadModel() {
        withContext(inferenceDispatcher) {
            freeLoadedModel()
        }
    }

    private fun freeLoadedModel() {
        val handle = nativeHandle
        if (handle != 0L) {
            nativeHandle = 0L
            loadedConfig = null
            nativeFreeModel(handle)
        }
    }

    private external fun nativeInitBackend()

    private external fun nativeLoadModel(
        modelPath: String,
        nCtx: Int,
        nThreads: Int,
        nBatch: Int
    ): Long

    private external fun nativeGenerate(
        handle: Long,
        prompt: String,
        grammar: String,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        tokenCallback: TokenCallback?
    ): String

    private external fun nativeCancel(handle: Long)

    private external fun nativeFreeModel(handle: Long)

    companion object {
        init {
            System.loadLibrary("shadow_llama")
        }
    }
}
