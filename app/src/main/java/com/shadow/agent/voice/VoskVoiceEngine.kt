package com.shadow.agent.voice

import android.content.Context
import com.shadow.agent.core.ModelRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.vosk.Model
import org.vosk.Recognizer

/**
 * Owns the loaded Alpha Cephei Vosk model and creates recognizers from it.
 *
 * Recognition is 100% on-device: the model directory comes from the
 * downloaded voice pack under `filesDir/models/voice/`, and no audio or
 * transcript ever leaves the phone. There is no cloud speech fallback.
 */
class VoskVoiceEngine(
    context: Context,
    private val modelRegistry: ModelRegistry
) {

    init {
        // Model paths come from the registry, which already holds the
        // application context; this reference only validates the caller.
        require(context.packageName.isNotBlank())
    }

    private val lock = Any()

    private var model: Model? = null

    private val _loadedPackId = MutableStateFlow<String?>(null)
    val loadedPackId: StateFlow<String?> = _loadedPackId.asStateFlow()

    fun isLoaded(): Boolean = synchronized(lock) { model != null }

    /**
     * Loads the extracted Vosk model for [packId], replacing any pack
     * already loaded. Throws if the pack is unknown or not downloaded, so
     * the voice service can direct the user to onboarding instead of
     * failing silently.
     */
    suspend fun load(packId: String) {
        val spec = modelRegistry.voicePackById(packId)
            ?: throw IllegalArgumentException("Unknown voice pack: $packId")
        check(modelRegistry.isVoicePackDownloaded(spec)) {
            "Voice pack is not downloaded: $packId"
        }
        val modelDirectory = modelRegistry.voicePackModelDirectory(spec)
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                if (_loadedPackId.value == packId && model != null) {
                    return@withContext
                }
                closeLocked()
                model = Model(modelDirectory.absolutePath)
                _loadedPackId.value = packId
            }
        }
    }

    /**
     * Grammar-restricted recognizer for stage one of the pipeline. Vosk
     * only ever returns the wake word or `[unk]`, which keeps continuous
     * listening cheap enough to run all day on an ECO phone.
     */
    fun createWakeWordRecognizer(wakeWord: String): Recognizer {
        require(wakeWord.isNotBlank()) { "Wake word must not be blank" }
        val grammar = Json.encodeToString(
            listOf(wakeWord.trim().lowercase(), UNKNOWN_TOKEN)
        )
        return synchronized(lock) {
            val loadedModel = model
                ?: throw IllegalStateException("No Vosk model is loaded")
            Recognizer(loadedModel, SAMPLE_RATE_HZ, grammar)
        }
    }

    /** Full-vocabulary recognizer for stage two, the spoken command. */
    fun createCommandRecognizer(): Recognizer {
        return synchronized(lock) {
            val loadedModel = model
                ?: throw IllegalStateException("No Vosk model is loaded")
            Recognizer(loadedModel, SAMPLE_RATE_HZ)
        }
    }

    /**
     * Releases the native model. Recognizers created from it must already
     * be closed by their owner (the wake-word detector) before this runs.
     */
    fun close() {
        synchronized(lock) {
            closeLocked()
        }
    }

    private fun closeLocked() {
        model?.close()
        model = null
        _loadedPackId.value = null
    }

    companion object {
        const val SAMPLE_RATE_HZ = 16000.0f
        private const val UNKNOWN_TOKEN = "[unk]"

        /** Extracts `{"text": "..."}` from a final Vosk result. */
        fun extractText(resultJson: String): String =
            extractField(resultJson, "text")

        /** Extracts `{"partial": "..."}` from a partial Vosk result. */
        fun extractPartial(partialJson: String): String =
            extractField(partialJson, "partial")

        private fun extractField(jsonText: String, field: String): String {
            if (jsonText.isBlank()) return ""
            return runCatching {
                Json.parseToJsonElement(jsonText)
                    .jsonObject[field]
                    ?.jsonPrimitive
                    ?.content
                    .orEmpty()
            }.getOrDefault("")
        }
    }
}
