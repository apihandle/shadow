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
class AudioEngine(private val scope: CoroutineScope) {

    private val micRunning = AtomicBoolean(false)
    private var micJob: Job? = null
    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null

    private var audioTrack: AudioTrack? = null
    private val playbackLock = Any()

    val isMicRunning: Boolean get() = micRunning.get()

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
        synchronized(playbackLock) {
            val track = ensureTrack() ?: return
            track.write(bytes, 0, bytes.size)
        }
    }

    /** Barge-in: drop everything queued and restart the stream clean. */
    fun flushPlayback() {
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

    fun releasePlayback() {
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

    companion object {
        const val MIC_SAMPLE_RATE = 16_000
        const val PLAYBACK_SAMPLE_RATE = 24_000
        const val MIC_FRAME_BYTES = 3_200 // 100 ms at 16 kHz 16-bit mono
        private const val PLAYBACK_BUFFER_BYTES = 48_000 // 1 s at 24 kHz
    }
}
