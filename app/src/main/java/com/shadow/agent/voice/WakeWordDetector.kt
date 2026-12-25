package com.shadow.agent.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.vosk.Recognizer

/**
 * Two-stage offline listening pipeline.
 *
 * Stage one feeds microphone PCM to a grammar-restricted Vosk recognizer
 * that can only hear the wake word. On a match, stage two switches to the
 * full command recognizer, streams partial transcripts, and finalizes the
 * command after 1.5 seconds of silence following speech (or a 12 second
 * cap), then returns to stage one.
 *
 * Audio is captured at 16 kHz mono PCM16 on a dedicated single-thread
 * dispatcher. The RECORD_AUDIO permission is checked before the microphone
 * is opened, and every failure is reported through [Listener.onError]
 * instead of crashing the voice service.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WakeWordDetector(
    context: Context,
    private val voiceEngine: VoskVoiceEngine,
    private val scope: CoroutineScope
) {

    enum class DetectorState {
        IDLE,
        LISTENING_WAKE_WORD,
        LISTENING_COMMAND
    }

    sealed interface WakeWordEvent {
        data object Detected : WakeWordEvent
    }

    sealed interface VoiceCommandEvent {
        data class PartialTranscript(val text: String) : VoiceCommandEvent
        data class FinalTranscript(val text: String) : VoiceCommandEvent
    }

    interface Listener {
        fun onWakeWordEvent(event: WakeWordEvent)
        fun onVoiceCommandEvent(event: VoiceCommandEvent)
        fun onError(message: String)
    }

    private val appContext: Context = context.applicationContext
    private val audioDispatcher = Dispatchers.IO.limitedParallelism(1)

    private val _state = MutableStateFlow(DetectorState.IDLE)
    val state: StateFlow<DetectorState> = _state.asStateFlow()

    @Volatile
    private var listenJob: Job? = null

    fun isRunning(): Boolean = listenJob?.isActive == true

    fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

    /**
     * Starts continuous listening for [wakeWord]. Returns false without
     * opening the microphone when the permission is missing or no Vosk
     * model is loaded.
     */
    fun start(wakeWord: String, listener: Listener): Boolean {
        if (isRunning()) return true
        if (!hasRecordPermission()) {
            listener.onError("RECORD_AUDIO permission is not granted")
            return false
        }
        if (!voiceEngine.isLoaded()) {
            listener.onError("No Vosk voice model is loaded")
            return false
        }
        val normalizedWakeWord = wakeWord.trim().lowercase()
        if (normalizedWakeWord.isBlank()) {
            listener.onError("Wake word must not be blank")
            return false
        }
        listenJob = scope.launch(audioDispatcher) {
            runPipeline(normalizedWakeWord, listener)
        }
        return true
    }

    fun stop() {
        listenJob?.cancel()
        listenJob = null
        _state.value = DetectorState.IDLE
    }

    private suspend fun runPipeline(wakeWord: String, listener: Listener) {
        var audioRecord: AudioRecord? = null
        var wakeRecognizer: Recognizer? = null
        var commandRecognizer: Recognizer? = null
        try {
            // Permission is re-checked immediately before opening the mic,
            // in case it was revoked between start() and this coroutine.
            if (!hasRecordPermission()) {
                listener.onError("RECORD_AUDIO permission is not granted")
                return
            }
            audioRecord = createAudioRecord()
            if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                listener.onError("Microphone could not be initialized")
                return
            }
            wakeRecognizer = voiceEngine.createWakeWordRecognizer(wakeWord)
            audioRecord.startRecording()
            if (audioRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                listener.onError("Microphone could not start recording")
                return
            }
            _state.value = DetectorState.LISTENING_WAKE_WORD

            val buffer = ByteArray(CHUNK_BYTES)
            var commandStartedAtMs = 0L
            var lastSpeechAtMs = 0L
            var speechDetected = false
            var lastPartial = ""

            while (true) {
                currentCoroutineContext().ensureActive()
                val read = audioRecord.read(buffer, 0, buffer.size)
                if (read < 0) {
                    listener.onError("AudioRecord read failed with code $read")
                    return
                }
                if (read == 0) continue
                val now = System.currentTimeMillis()

                when (_state.value) {
                    DetectorState.LISTENING_WAKE_WORD -> {
                        val recognizer = wakeRecognizer ?: return
                        val isFinal = recognizer.acceptWaveForm(buffer, read)
                        val heard = if (isFinal) {
                            VoskVoiceEngine.extractText(recognizer.result)
                        } else {
                            VoskVoiceEngine.extractPartial(recognizer.partialResult)
                        }
                        if (heard.lowercase().contains(wakeWord)) {
                            listener.onWakeWordEvent(WakeWordEvent.Detected)
                            wakeRecognizer.close()
                            wakeRecognizer = null
                            commandRecognizer = voiceEngine.createCommandRecognizer()
                            commandStartedAtMs = now
                            lastSpeechAtMs = now
                            speechDetected = false
                            lastPartial = ""
                            _state.value = DetectorState.LISTENING_COMMAND
                        }
                    }

                    DetectorState.LISTENING_COMMAND -> {
                        val recognizer = commandRecognizer ?: return
                        if (rmsAmplitude(buffer, read) >= SPEECH_RMS_THRESHOLD) {
                            speechDetected = true
                            lastSpeechAtMs = now
                        }
                        val isFinal = recognizer.acceptWaveForm(buffer, read)
                        val partial = VoskVoiceEngine.extractPartial(
                            recognizer.partialResult
                        )
                        if (partial.isNotBlank() && partial != lastPartial) {
                            lastPartial = partial
                            speechDetected = true
                            lastSpeechAtMs = now
                            listener.onVoiceCommandEvent(
                                VoiceCommandEvent.PartialTranscript(partial)
                            )
                        }

                        val silenceElapsed = speechDetected &&
                            now - lastSpeechAtMs >= SILENCE_ENDPOINT_MS
                        val commandTooLong =
                            now - commandStartedAtMs >= MAX_COMMAND_MS
                        if (isFinal || silenceElapsed || commandTooLong) {
                            val finalText = VoskVoiceEngine.extractText(
                                recognizer.finalResult
                            ).trim()
                            if (finalText.isNotBlank()) {
                                listener.onVoiceCommandEvent(
                                    VoiceCommandEvent.FinalTranscript(finalText)
                                )
                            }
                            commandRecognizer.close()
                            commandRecognizer = null
                            wakeRecognizer =
                                voiceEngine.createWakeWordRecognizer(wakeWord)
                            speechDetected = false
                            lastPartial = ""
                            _state.value = DetectorState.LISTENING_WAKE_WORD
                        }
                    }

                    DetectorState.IDLE -> return
                }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (security: SecurityException) {
            listener.onError("Microphone permission was revoked")
        } catch (error: Exception) {
            listener.onError(error.message ?: "Voice pipeline failed")
        } finally {
            runCatching { audioRecord?.stop() }
            audioRecord?.release()
            wakeRecognizer?.close()
            commandRecognizer?.close()
            _state.value = DetectorState.IDLE
        }
    }

    private fun createAudioRecord(): AudioRecord {
        val minBufferSize = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = maxOf(minBufferSize, CHUNK_BYTES * 4)
        return AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE_HZ)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize)
            .build()
    }

    /** Root-mean-square amplitude of PCM16 little-endian samples. */
    private fun rmsAmplitude(buffer: ByteArray, length: Int): Double {
        var sumSquares = 0.0
        var samples = 0
        var index = 0
        while (index + 1 < length) {
            val sample = (buffer[index].toInt() and 0xFF) or
                (buffer[index + 1].toInt() shl 8)
            val signed = if (sample >= 32768) sample - 65536 else sample
            sumSquares += signed.toDouble() * signed.toDouble()
            samples++
            index += 2
        }
        return if (samples == 0) 0.0 else sqrt(sumSquares / samples)
    }

    companion object {
        private const val SAMPLE_RATE_HZ = 16000
        private const val CHUNK_BYTES = 4000
        private const val SILENCE_ENDPOINT_MS = 1500L
        private const val MAX_COMMAND_MS = 12_000L
        private const val SPEECH_RMS_THRESHOLD = 500.0
    }
}
