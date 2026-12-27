package com.shadow.agent.live

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Live audio I/O for Gemini Live.
 *
 * Mic: 16 kHz 16-bit PCM mono via [AudioRecord], with echo cancellation
 * and noise suppression attached when the device supports them, so
 * Shadow's own speaker output does not trigger false barge-in.
 *
 * Playback: 24 kHz 16-bit PCM mono via a streaming [AudioTrack];
 * [flushPlayback] stops queued audio immediately on barge-in.
 */
class AudioEngine(
    private val scope: CoroutineScope,
    context: android.content.Context? = null
) {
    private val ducker = context?.let {
        com.shadow.agent.superassistant.AudioDucker(it)
    }

    private val micRunning = AtomicBoolean(false)
    private var micJob: Job? = null
    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null

    private var audioTrack: AudioTrack? = null
    private val playbackLock = Any()

    val isMicRunning: Boolean get() = micRunning.get()

    /** Live mic level 0f..1f for the Home orb animation. */
    private val _micAmplitude = MutableStateFlow(0f)
    val micAmplitude: StateFlow<Float> = _micAmplitude.asStateFlow()

    /** Live TTS playback level 0f..1f for the Home orb animation. */
    private val _playbackAmplitude = MutableStateFlow(0f)
    val playbackAmplitude: StateFlow<Float> =
        _playbackAmplitude.asStateFlow()

    /** True while TTS audio chunks are actively arriving/playing. */
    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    @Volatile private var lastPlaybackAtMs: Long = 0L

    /**
     * Starts mic capture; [onFrame] receives 100 ms PCM frames.
     * Caller must hold RECORD_AUDIO. Returns false if the recorder
     * could not initialise (surfaced to the user, never silent).
     */
    @SuppressLint("MissingPermission")
    fun startMic(onFrame: (ByteArray) -> Unit): Boolean {
        if (micRunning.get()) return true
        val minBuffer = AudioRecord.getMinBufferSize(
            MIC_SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) return false
        val record = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MIC_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, MIC_FRAME_BYTES * 4)
            )
        }.getOrNull() ?: return false
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return false
        }
        attachEffects(record.audioSessionId)
        audioRecord = record
        micRunning.set(true)
        record.startRecording()
        micJob = scope.launch(Dispatchers.IO) {
            val framer = PcmFramer(MIC_FRAME_BYTES)
            val buffer = ByteArray(MIC_FRAME_BYTES)
            while (isActive && micRunning.get()) {
                val read = record.read(buffer, 0, buffer.size)
                if (read > 0) {
                    _micAmplitude.value = pcmAmplitude(buffer, read)
                    framer.offer(buffer, read).forEach(onFrame)
                } else if (read < 0) {
                    break
                }
            }
            framer.flush()?.let(onFrame)
        }
        return true
    }

    fun stopMic() {
        _micAmplitude.value = 0f
        micRunning.set(false)
        micJob?.cancel()
        micJob = null
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        runCatching { echoCanceler?.release() }
        runCatching { noiseSuppressor?.release() }
        echoCanceler = null
        noiseSuppressor = null
    }

    private fun attachEffects(sessionId: Int) {
        if (AcousticEchoCanceler.isAvailable()) {
            echoCanceler = runCatching {
                AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }.getOrNull()
        }
        if (NoiseSuppressor.isAvailable()) {
            noiseSuppressor = runCatching {
                NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }.getOrNull()
        }
    }

    /** Queues one base64 PCM chunk (24 kHz) for playback. */
    fun playBase64Pcm(base64: String) {
        val bytes = runCatching { Base64.getDecoder().decode(base64) }
            .getOrNull() ?: return
        _playbackAmplitude.value = pcmAmplitude(bytes, bytes.size)
        _isSpeaking.value = true
        lastPlaybackAtMs = System.currentTimeMillis()
        ducker?.acquire()
        synchronized(playbackLock) {
            val track = ensureTrack() ?: return
            track.write(bytes, 0, bytes.size)
        }
    }

    /** Barge-in: drop everything queued and restart the stream clean. */
    fun flushPlayback() {
        _playbackAmplitude.value = 0f
        _isSpeaking.value = false
        ducker?.release()
        synchronized(playbackLock) {
            audioTrack?.let { track ->
                runCatching {
                    track.pause()
                    track.flush()
                    track.play()
                }
            }
        }
    }

    /** Abandons ducking focus (audio-router teardown, v1.5.5). */
    fun releaseDucking() {
        ducker?.release()
    }

    fun releasePlayback() {
        ducker?.release()
        synchronized(playbackLock) {
            runCatching { audioTrack?.stop() }
            runCatching { audioTrack?.release() }
            audioTrack = null
        }
    }

    private fun ensureTrack(): AudioTrack? {
        audioTrack?.let { return it }
        val minBuffer = AudioTrack.getMinBufferSize(
            PLAYBACK_SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) return null
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(PLAYBACK_SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuffer, PLAYBACK_BUFFER_BYTES))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: return null
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            return null
        }
        track.play()
        audioTrack = track
        return track
    }

    /** Call periodically from UI: clears speaking after audio ends. */
    fun refreshSpeakingState() {
        if (_isSpeaking.value &&
            System.currentTimeMillis() - lastPlaybackAtMs > 600L
        ) {
            _isSpeaking.value = false
            _playbackAmplitude.value = 0f
            ducker?.release()
        }
    }

    /** RMS level of 16-bit little-endian PCM, normalised to 0f..1f. */
    private fun pcmAmplitude(bytes: ByteArray, length: Int): Float {
        val samples = length / 2
        if (samples <= 0) return 0f
        var sum = 0.0
        var i = 0
        while (i + 1 < length) {
            val sample = (bytes[i].toInt() and 0xFF) or
                (bytes[i + 1].toInt() shl 8)
            val signed = if (sample > 32767) sample - 65536 else sample
            sum += (signed / 32768.0) * (signed / 32768.0)
            i += 2
        }
        val rms = kotlin.math.sqrt(sum / samples)
        return (rms * 3.0).toFloat().coerceIn(0f, 1f)
    }

    companion object {
        const val MIC_SAMPLE_RATE = 16_000
        const val PLAYBACK_SAMPLE_RATE = 24_000
        const val MIC_FRAME_BYTES = 3_200 // 100 ms at 16 kHz 16-bit mono
        private const val PLAYBACK_BUFFER_BYTES = 48_000 // 1 s at 24 kHz
    }
}
