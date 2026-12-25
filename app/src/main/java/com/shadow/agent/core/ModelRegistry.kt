package com.shadow.agent.core

import android.content.Context
import java.io.File

/** A downloadable GGUF language model with its verified size and SHA-256. */
data class LlmModelSpec(
    val id: String,
    val name: String,
    val downloadUrl: String,
    val fileName: String,
    val sizeBytes: Long,
    val minRamGb: Int,
    val recommendedProfile: HardwareProfile,
    val sha256: String,
    val languageCode: String
)

/** A downloadable Vosk offline voice pack with its verified size and SHA-256. */
data class VoicePackSpec(
    val id: String,
    val name: String,
    val downloadUrl: String,
    val fileName: String,
    val sizeBytes: Long,
    val minRamGb: Int,
    val recommendedProfile: HardwareProfile,
    val sha256: String,
    val languageCode: String
)

/**
 * The real, verified model catalog. Every URL is a direct download from the
 * model's official publisher, and every size and SHA-256 was checked
 * against the publisher's file before being recorded here. Downloads are
 * verified against these hashes by [IntegrityGuard] before use.
 */
class ModelRegistry(context: Context) {

    private val appContext: Context = context.applicationContext

    val llmModels: List<LlmModelSpec> = LLM_MODELS
    val voicePacks: List<VoicePackSpec> = VOICE_PACKS

    fun llmById(id: String): LlmModelSpec? = llmModels.firstOrNull { it.id == id }

    fun voicePackById(id: String): VoicePackSpec? =
        voicePacks.firstOrNull { it.id == id }

    /** The catalog model recommended for a hardware tier. */
    fun recommendedLlm(profile: HardwareProfile): LlmModelSpec = when (profile) {
        HardwareProfile.ECO -> llmById(ID_QWEN_1_5B) ?: llmModels.first()
        HardwareProfile.BALANCED -> llmById(ID_QWEN_3B) ?: llmModels.first()
        HardwareProfile.PERFORMANCE -> llmById(ID_QWEN_3B) ?: llmModels.first()
    }

    fun llmDirectory(): File =
        File(appContext.filesDir, "models/llm").apply { mkdirs() }

    fun voiceDirectory(): File =
        File(appContext.filesDir, "models/voice").apply { mkdirs() }

    fun llmFile(spec: LlmModelSpec): File = File(llmDirectory(), spec.fileName)

    /** The downloaded ZIP for a voice pack, before extraction. */
    fun voicePackZipFile(spec: VoicePackSpec): File =
        File(voiceDirectory(), spec.fileName)

    /** Directory a voice pack ZIP is extracted into. */
    fun voicePackInstallDirectory(spec: VoicePackSpec): File =
        File(voiceDirectory(), spec.id)

    /**
     * Directory Vosk loads the extracted model from. The official ZIPs
     * contain one top-level folder named after the pack.
     */
    fun voicePackModelDirectory(spec: VoicePackSpec): File =
        File(voicePackInstallDirectory(spec), spec.fileName.removeSuffix(".zip"))

    /** True when the GGUF is on disk at exactly its verified size. */
    fun isLlmDownloaded(spec: LlmModelSpec): Boolean {
        val file = llmFile(spec)
        return file.isFile && file.length() == spec.sizeBytes
    }

    /** True when the extracted Vosk model is complete enough to load. */
    fun isVoicePackDownloaded(spec: VoicePackSpec): Boolean {
        val modelDir = voicePackModelDirectory(spec)
        return File(modelDir, "am/final.mdl").isFile &&
            File(modelDir, "conf/model.conf").isFile &&
            File(modelDir, "graph/Gr.fst").isFile
    }

    fun downloadedLlms(): List<LlmModelSpec> = llmModels.filter { isLlmDownloaded(it) }

    fun downloadedVoicePacks(): List<VoicePackSpec> =
        voicePacks.filter { isVoicePackDownloaded(it) }

    companion object {
        const val ID_QWEN_1_5B = "qwen2.5-1.5b-instruct-q4_k_m"
        const val ID_QWEN_3B = "qwen2.5-3b-instruct-q4_k_m"
        const val ID_LLAMA_3_2_3B = "llama-3.2-3b-instruct-q4_k_m"

        private val LLM_MODELS = listOf(
            LlmModelSpec(
                id = ID_QWEN_1_5B,
                name = "Qwen2.5 1.5B Instruct Q4_K_M",
                downloadUrl = "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF" +
                    "/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf",
                fileName = "qwen2.5-1.5b-instruct-q4_k_m.gguf",
                sizeBytes = 1_117_320_736L,
                minRamGb = 3,
                recommendedProfile = HardwareProfile.ECO,
                sha256 = "6a1a2eb6d15622bf3c96857206351ba97e1af16c30d7a74ee38970e434e9407e",
                languageCode = "multilingual"
            ),
            LlmModelSpec(
                id = ID_QWEN_3B,
                name = "Qwen2.5 3B Instruct Q4_K_M",
                downloadUrl = "https://huggingface.co/Qwen/Qwen2.5-3B-Instruct-GGUF" +
                    "/resolve/main/qwen2.5-3b-instruct-q4_k_m.gguf",
                fileName = "qwen2.5-3b-instruct-q4_k_m.gguf",
                sizeBytes = 2_104_932_768L,
                minRamGb = 6,
                recommendedProfile = HardwareProfile.BALANCED,
                sha256 = "626b4a6678b86442240e33df819e00132d3ba7dddfe1cdc4fbb18e0a9615c62d",
                languageCode = "multilingual"
            ),
            LlmModelSpec(
                id = ID_LLAMA_3_2_3B,
                name = "Llama 3.2 3B Instruct Q4_K_M",
                downloadUrl = "https://huggingface.co/bartowski/Llama-3.2-3B-Instruct-GGUF" +
                    "/resolve/main/Llama-3.2-3B-Instruct-Q4_K_M.gguf",
                fileName = "Llama-3.2-3B-Instruct-Q4_K_M.gguf",
                sizeBytes = 2_019_377_696L,
                minRamGb = 6,
                recommendedProfile = HardwareProfile.PERFORMANCE,
                sha256 = "6c1a2b41161032677be168d354123594c0e6e67d2b9227c84f296ad037c728ff",
                languageCode = "en"
            )
        )

        private val VOICE_PACKS = listOf(
            VoicePackSpec(
                id = "vosk-en-in",
                name = "Vosk Indian English (small)",
                downloadUrl =
                    "https://alphacephei.com/vosk/models/vosk-model-small-en-in-0.4.zip",
                fileName = "vosk-model-small-en-in-0.4.zip",
                sizeBytes = 37_573_330L,
                minRamGb = 2,
                recommendedProfile = HardwareProfile.ECO,
                sha256 = "20663dcac4d5cb783a579c54d98339344a688e4ec6e1b4a4b059fd1235454cc7",
                languageCode = "en-IN"
            ),
            VoicePackSpec(
                id = "vosk-en-us",
                name = "Vosk US English (small)",
                downloadUrl =
                    "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip",
                fileName = "vosk-model-small-en-us-0.15.zip",
                sizeBytes = 41_205_931L,
                minRamGb = 2,
                recommendedProfile = HardwareProfile.ECO,
                sha256 = "30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498",
                languageCode = "en-US"
            ),
            VoicePackSpec(
                id = "vosk-hi",
                name = "Vosk Hindi (small)",
                downloadUrl =
                    "https://alphacephei.com/vosk/models/vosk-model-small-hi-0.22.zip",
                fileName = "vosk-model-small-hi-0.22.zip",
                sizeBytes = 44_458_845L,
                minRamGb = 2,
                recommendedProfile = HardwareProfile.ECO,
                sha256 = "7c50a10866889f0ac21d912c20537a055a597ed09fc1d3e5bcd798f9f0017e48",
                languageCode = "hi-IN"
            )
        )
    }
}
