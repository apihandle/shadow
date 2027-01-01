package com.shadow.agent.live

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.util.Log
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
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
 *
 * v1.5.18 hardening: mic start/stop are serialized under one lock
 * with a per-session generation, so a rapid stop->start can never
 * leak an [AudioRecord], resurrect a stopped mic, or let a dying
 * capture loop release the new session's AEC/NS handles. Playback
 * chunks go through a bounded queue drained by one writer coroutine:
 * [playBase64Pcm] (called on the WebSocket thread) never blocks in
 * a streaming write, so Interrupted/tool messages are not stuck
 * behind TTS audio and [flushPlayback] never waits on a write.
 * Every failure is logged with a structured event and, where the
 * user must know, surfaced on [micError]/[playbackError] — never a
 * silent fake "running"/"speaking" state.
 */
class AudioEngine(
    private val scope: CoroutineScope,
    context: android.content.Context? = null,
    /**
     * Hardware AEC/NS toggle (v1.5.9, Settings, default ON).
     * Read at mic start so toggling applies to the next session.
     */
    private val preProcessingEnabled: () -> Boolean = { true }
) {
    private val ducker = context?.let {
        com.shadow.agent.superassistant.AudioDucker(it)
    }

    // -- Mic state ----------------------------------------------------
    /** Serializes start/stop; held only for state transitions. */
    private val micLock = Any()
    private val micRunning = AtomicBoolean(false)
    private val micGeneration = AtomicLong(0L)
    private var micSession: MicSession? = null

    /** One capture session; [released] makes record release once-only. */
    private class MicSession(
        val record: AudioRecord,
        val generation: Long
    ) {
        val released = AtomicBoolean(false)
        @Volatile var job: Job? = null
    }

    /** AEC/NS handles for the live mic session (v1.5.9). */
    private val preProcessor = AudioPreProcessorController()

    // -- Playback state -------------------------------------------------
    private val playbackLock = Any()
    private var audioTrack: AudioTrack? = null
    private var playbackChannel: Channel<PlaybackChunk>? = null
    private var playbackWriterJob: Job? = null
    private val playbackGeneration = AtomicLong(0L)
    private val queuedPlaybackBytes = AtomicInteger(0)

    private class PlaybackChunk(
        val bytes: ByteArray,
        val generation: Long
    )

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

    /**
     * Last mic failure the user must see (v1.5.18), e.g. a capture
     * read error mid-session. Cleared on the next successful start.
     */
    private val _micError = MutableStateFlow<String?>(null)
    val micError: StateFlow<String?> = _micError.asStateFlow()

    /** Last playback failure (decode/track/write); cleared on success. */
    private val _playbackError = MutableStateFlow<String?>(null)
    val playbackError: StateFlow<String?> = _playbackError.asStateFlow()

    @Volatile private var lastPlaybackAtMs: Long = 0L

    /**
     * Scheduled end of queued playback (v1.5.27): each
     * queued chunk extends it by its exact PCM duration,
     * so the Live mic VAD gate can hard-mute for the whole
     * playback plus its echo tail even when chunks arrive
     * in a burst faster than realtime. A flush/release
     * re-stamps it to now (playback stopped there; the
     * gate's tail runs from that moment).
     */
    @Volatile private var playbackEndsAtMs: Long = 0L

    /** See [playbackEndsAtMs]; 0 when nothing ever played. */
    fun playbackEndsAtMs(): Long = playbackEndsAtMs

    /** True while queued Live audio is still playing out. */
    fun isPlaybackActive(nowMs: Long): Boolean =
        nowMs < playbackEndsAtMs

    /** Clears [isSpeaking] once playback truly ends. */
    private var speakingClearJob: Job? = null

    /**
     * Starts mic capture; [onFrame] receives 100 ms PCM frames.
     * Caller must hold RECORD_AUDIO. Returns false if the recorder
     * could not initialise (surfaced to the user, never silent).
     * Idempotent while already running; serialized against
     * [stopMic] so rapid toggles cannot leak or resurrect a mic.
     */
    @SuppressLint("MissingPermission")
    fun startMic(onFrame: (ByteArray) -> Unit): Boolean {
        synchronized(micLock) {
            if (micRunning.get() && micSession != null) return true
            val minBuffer = try {
                AudioRecord.getMinBufferSize(
                    MIC_SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
            } catch (error: Exception) {
                Log.e(TAG, "event=mic_min_buffer_failed " +
                    "error=${error.javaClass.simpleName}")
                _micError.value = MIC_START_ERROR
                return false
            }
            if (minBuffer <= 0) {
                Log.e(TAG, "event=mic_min_buffer_invalid " +
                    "minBuffer=$minBuffer")
                _micError.value = MIC_START_ERROR
                return false
            }
            // VOICE_COMMUNICATION first (platform voice processing);
            // plain MIC only if an OEM fails to initialise it.
            var record: AudioRecord? = null
            for (source in AudioPreProcessorLogic.SOURCE_ORDER) {
                val candidate = try {
                    AudioRecord(
                        source,
                        MIC_SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        maxOf(minBuffer, MIC_FRAME_BYTES * 4)
                    )
                } catch (error: Exception) {
                    Log.w(TAG, "event=mic_record_create_failed " +
                        "source=$source " +
                        "error=${error.javaClass.simpleName}")
                    null
                }
                if (candidate != null &&
                    candidate.state == AudioRecord.STATE_INITIALIZED
                ) {
                    record = candidate
                    break
                }
                if (candidate != null) {
                    Log.w(TAG, "event=mic_record_uninitialized " +
                        "source=$source state=${candidate.state}")
                    releaseRecord(candidate)
                }
            }
            val activeRecord = record ?: run {
                _micError.value = MIC_START_ERROR
                return false
            }
            val enabled = try {
                preProcessingEnabled()
            } catch (error: Exception) {
                Log.w(TAG, "event=mic_preprocessing_toggle_failed " +
                    "error=${error.javaClass.simpleName}")
                true
            }
            preProcessor.attach(
                activeRecord.audioSessionId,
                userEnabled = enabled
            )
            val session = MicSession(
                activeRecord, micGeneration.incrementAndGet()
            )
            micSession = session
            micRunning.set(true)
            try {
                activeRecord.startRecording()
            } catch (error: Exception) {
                // Old code let this crash the caller and left
                // micRunning stuck true with a leaked record.
                Log.e(TAG, "event=mic_start_recording_failed " +
                    "error=${error.javaClass.simpleName}")
                micSession = null
                micRunning.set(false)
                preProcessor.release()
                releaseSessionRecord(session, stopFirst = false)
                _micError.value = MIC_START_ERROR
                return false
            }
            if (activeRecord.recordingState !=
                AudioRecord.RECORDSTATE_RECORDING
            ) {
                Log.e(TAG, "event=mic_not_recording " +
                    "state=${activeRecord.recordingState}")
                micSession = null
                micRunning.set(false)
                preProcessor.release()
                releaseSessionRecord(session, stopFirst = true)
                _micError.value = MIC_START_ERROR
                return false
            }
            _micError.value = null
            session.job = scope.launch(Dispatchers.IO) {
                captureLoop(session, onFrame)
            }
            return true
        }
    }

    /**
     * Capture loop for one [session]. A read error or a throwing
     * frame callback ends/logs honestly instead of leaving
     * [micRunning] true forever; cleanup only touches shared
     * state while this session is still the current one.
     */
    private fun captureLoop(
        session: MicSession,
        onFrame: (ByteArray) -> Unit
    ) {
        val record = session.record
        var failure: String? = null
        try {
            val framer = PcmFramer(MIC_FRAME_BYTES)
            val buffer = ByteArray(MIC_FRAME_BYTES)
            while (micRunning.get() &&
                session.generation == micGeneration.get()
            ) {
                val read = try {
                    record.read(buffer, 0, buffer.size)
                } catch (error: Exception) {
                    failure = "read_exception"
                    Log.e(TAG, "event=mic_read_failed " +
                        "error=${error.javaClass.simpleName}")
                    break
                }
                when {
                    read > 0 -> {
                        _micAmplitude.value =
                            pcmAmplitude(buffer, read)
                        framer.offer(buffer, read).forEach { frame ->
                            deliverFrame(onFrame, frame)
                        }
                    }
                    read == 0 -> {
                        // Never busy-spin on a zero read.
                        try {
                            Thread.sleep(5L)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        }
                    }
                    else -> {
                        // ERROR_INVALID_OPERATION / ERROR_BAD_VALUE /
                        // ERROR_DEAD_OBJECT: capture is dead. Only
                        // report it if this session is still meant
                        // to be running (a deliberate stop also
                        // surfaces here on some OEMs).
                        if (micRunning.get() &&
                            session.generation ==
                            micGeneration.get()
                        ) {
                            failure = "read_error_$read"
                            Log.e(TAG, "event=mic_read_error " +
                                "code=$read")
                        }
                        break
                    }
                }
            }
            // Trailing partial frame (end of speech), best effort.
            framer.flush()?.let { deliverFrame(onFrame, it) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            failure = "capture_exception"
            Log.e(TAG, "event=mic_capture_failed " +
                "error=${error.javaClass.simpleName}")
        } finally {
            val stillCurrent =
                session.generation == micGeneration.get()
            synchronized(micLock) {
                if (micSession === session) {
                    micSession = null
                    micRunning.set(false)
                    _micAmplitude.value = 0f
                }
            }
            if (stillCurrent) {
                // Native AEC/NS handles never outlive capture.
                // A superseded session must NOT release the new
                // session's handles (rapid stop->start race).
                preProcessor.release()
                if (failure != null) {
                    _micError.value =
                        "Microphone band ho gaya ($failure). " +
                            "Mic dobara tap karo."
                }
            }
            releaseSessionRecord(session, stopFirst = true)
        }
    }

    /** One frame callback must never kill capture or crash a thread. */
    private fun deliverFrame(
        onFrame: (ByteArray) -> Unit,
        frame: ByteArray
    ) {
        try {
            onFrame(frame)
        } catch (error: Exception) {
            Log.w(TAG, "event=mic_frame_callback_failed " +
                "error=${error.javaClass.simpleName}")
        }
    }

    fun stopMic() {
        val session: MicSession?
        synchronized(micLock) {
            session = micSession
            micSession = null
            // Invalidate the capture loop before touching native
            // state so its finally cannot clear a newer session.
            micGeneration.incrementAndGet()
            micRunning.set(false)
            _micAmplitude.value = 0f
        }
        // Idempotent: also released by the capture finally when the
        // session ends on its own. Safe when nothing was running.
        preProcessor.release()
        if (session == null) return
        try {
            session.record.stop()
        } catch (error: Exception) {
            Log.w(TAG, "event=mic_record_stop_failed " +
                "error=${error.javaClass.simpleName}")
        }
        session.job?.cancel()
        releaseSessionRecord(session, stopFirst = false)
    }

    /** Releases [session]'s record exactly once, whoever gets here. */
    private fun releaseSessionRecord(
        session: MicSession,
        stopFirst: Boolean
    ) {
        if (!session.released.compareAndSet(false, true)) return
        if (stopFirst) {
            try {
                session.record.stop()
            } catch (error: Exception) {
                Log.w(TAG, "event=mic_record_stop_failed " +
                    "error=${error.javaClass.simpleName}")
            }
        }
        releaseRecord(session.record)
    }

    private fun releaseRecord(record: AudioRecord) {
        try {
            record.release()
        } catch (error: Exception) {
            Log.w(TAG, "event=mic_record_release_failed " +
                "error=${error.javaClass.simpleName}")
        }
    }

    /**
     * Queues one base64 PCM chunk (24 kHz) for playback. Returns
     * immediately; the writer coroutine performs the blocking
     * streaming write. Decode/track/queue failures are logged and
     * surfaced on [playbackError] and do not fake speaking state
     * or hold ducking focus.
     */
    fun playBase64Pcm(base64: String) {
        val bytes = try {
            Base64.getDecoder().decode(base64)
        } catch (error: Exception) {
            Log.w(TAG, "event=playback_decode_failed " +
                "error=${error.javaClass.simpleName}")
            _playbackError.value = PLAYBACK_ERROR
            return
        }
        if (bytes.isEmpty()) {
            Log.w(TAG, "event=playback_empty_chunk")
            return
        }
        val queued = synchronized(playbackLock) {
            if (ensureTrackLocked() == null) {
                _playbackError.value = PLAYBACK_ERROR
                return
            }
            if (queuedPlaybackBytes.get() + bytes.size >
                MAX_QUEUED_PLAYBACK_BYTES
            ) {
                // Bounded queue: a runaway server stream must not
                // grow RAM without limit. Drop + report, never OOM.
                Log.w(TAG, "event=playback_queue_full " +
                    "queued=${queuedPlaybackBytes.get()} " +
                    "chunk=${bytes.size}")
                _playbackError.value = PLAYBACK_ERROR
                return
            }
            val channel = ensureWriterLocked()
            queuedPlaybackBytes.addAndGet(bytes.size)
            val sent = channel.trySend(
                PlaybackChunk(bytes, playbackGeneration.get())
            ).isSuccess
            if (!sent) {
                queuedPlaybackBytes.addAndGet(-bytes.size)
                Log.w(TAG, "event=playback_enqueue_failed")
                _playbackError.value = PLAYBACK_ERROR
            } else {
                // Exact scheduled end (v1.5.27): burst-queued
                // chunks play back-to-back, so extend from
                // the previous end, not from arrival time.
                val nowMs = System.currentTimeMillis()
                val durationMs = bytes.size * 1000L /
                    (PLAYBACK_SAMPLE_RATE * 2L)
                playbackEndsAtMs =
                    maxOf(nowMs, playbackEndsAtMs) + durationMs
            }
            sent
        }
        if (!queued) return
        _playbackAmplitude.value = pcmAmplitude(bytes, bytes.size)
        _isSpeaking.value = true
        lastPlaybackAtMs = System.currentTimeMillis()
        ducker?.acquire()
        scheduleSpeakingClear()
    }

    /**
     * [isSpeaking] must clear when playback ends even if
     * no UI/wake poller calls [refreshSpeakingState]
     * (v1.5.27): a stuck speaking flag would pause wake
     * and hold ducking forever. One replaceable timer,
     * re-armed by every chunk to the scheduled end.
     */
    private fun scheduleSpeakingClear() {
        speakingClearJob?.cancel()
        speakingClearJob = scope.launch {
            val waitMs =
                playbackEndsAtMs - System.currentTimeMillis()
            if (waitMs > 0L) {
                kotlinx.coroutines.delay(waitMs + 60L)
            }
            refreshSpeakingState()
        }
    }

    /** Caller holds [playbackLock]. (Re)creates channel + writer. */
    private fun ensureWriterLocked(): Channel<PlaybackChunk> {
        val existing = playbackChannel
        val writer = playbackWriterJob
        if (existing != null && writer != null && writer.isActive) {
            return existing
        }
        existing?.close()
        // Chunks left in a dead writer's channel are gone; reset
        // the accounting so the cap cannot wedge shut.
        queuedPlaybackBytes.set(0)
        val channel = Channel<PlaybackChunk>(PLAYBACK_QUEUE_CHUNKS)
        playbackChannel = channel
        playbackWriterJob = scope.launch(Dispatchers.IO) {
            playbackWriterLoop(channel)
        }
        return channel
    }

    /**
     * Single writer: the only thread that writes to the track, so
     * chunks can never interleave. A flush bumps the generation;
     * stale chunks (queued or mid-write) are discarded.
     */
    private suspend fun playbackWriterLoop(
        channel: Channel<PlaybackChunk>
    ) {
        try {
            for (chunk in channel) {
                try {
                    if (chunk.generation !=
                        playbackGeneration.get()
                    ) {
                        continue
                    }
                    val track = synchronized(playbackLock) {
                        audioTrack
                    } ?: continue
                    var offset = 0
                    var failed = false
                    while (offset < chunk.bytes.size) {
                        if (chunk.generation !=
                            playbackGeneration.get()
                        ) {
                            break // flushed mid-write: drop rest
                        }
                        val written = try {
                            track.write(
                                chunk.bytes, offset,
                                chunk.bytes.size - offset
                            )
                        } catch (error: Exception) {
                            Log.e(TAG, "event=playback_write_failed " +
                                "error=${error.javaClass.simpleName}")
                            failed = true
                            break
                        }
                        if (written <= 0) {
                            Log.e(TAG, "event=playback_write_error " +
                                "code=$written")
                            failed = true
                            break
                        }
                        offset += written
                    }
                    if (failed) {
                        _playbackError.value = PLAYBACK_ERROR
                        // A dead track must not poison later chunks:
                        // drop it so the next chunk recreates one.
                        synchronized(playbackLock) {
                            if (audioTrack === track) {
                                audioTrack = null
                            }
                        }
                        releaseTrack(track, stopFirst = true)
                    } else if (offset >= chunk.bytes.size) {
                        _playbackError.value = null
                        lastPlaybackAtMs =
                            System.currentTimeMillis()
                    }
                } finally {
                    queuedPlaybackBytes.updateAndGet { queued ->
                        maxOf(0, queued - chunk.bytes.size)
                    }
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e(TAG, "event=playback_writer_failed " +
                "error=${error.javaClass.simpleName}")
            _playbackError.value = PLAYBACK_ERROR
        }
    }

    /** Barge-in: drop everything queued and restart the stream clean. */
    fun flushPlayback() {
        playbackGeneration.incrementAndGet()
        // Playback stops now: the mic gate's 900 ms echo
        // tail runs from the flush, not the old schedule.
        playbackEndsAtMs = System.currentTimeMillis()
        speakingClearJob?.cancel()
        val track: AudioTrack?
        synchronized(playbackLock) {
            track = audioTrack
            // Drain queued chunks so the writer skips them fast and
            // the byte accounting stays exact.
            val channel = playbackChannel
            if (channel != null) {
                while (true) {
                    val result = channel.tryReceive()
                    if (result.isFailure) break
                    val drained = result.getOrThrow().bytes.size
                    queuedPlaybackBytes.updateAndGet { queued ->
                        maxOf(0, queued - drained)
                    }
                }
            }
        }
        _playbackAmplitude.value = 0f
        _isSpeaking.value = false
        ducker?.release()
        if (track != null) {
            // Each step separately: one OEM failure must not skip
            // the flush itself. Pause/flush also unblocks a writer
            // stuck in a streaming write (barge-in path).
            try {
                track.pause()
            } catch (error: Exception) {
                Log.w(TAG, "event=playback_pause_failed " +
                    "error=${error.javaClass.simpleName}")
            }
            try {
                track.flush()
            } catch (error: Exception) {
                Log.w(TAG, "event=playback_flush_failed " +
                    "error=${error.javaClass.simpleName}")
            }
            try {
                track.play()
            } catch (error: Exception) {
                Log.w(TAG, "event=playback_restart_failed " +
                    "error=${error.javaClass.simpleName}")
                synchronized(playbackLock) {
                    if (audioTrack === track) audioTrack = null
                }
                releaseTrack(track, stopFirst = true)
            }
        }
    }

    /** Abandons ducking focus (audio-router teardown, v1.5.5). */
    fun releaseDucking() {
        ducker?.release()
    }

    fun releasePlayback() {
        playbackGeneration.incrementAndGet()
        // Same echo-tail stamp as flush: a mic starting
        // right after teardown stays muted for the tail.
        playbackEndsAtMs = System.currentTimeMillis()
        speakingClearJob?.cancel()
        val track: AudioTrack?
        val channel: Channel<PlaybackChunk>?
        val writer: Job?
        synchronized(playbackLock) {
            track = audioTrack
            audioTrack = null
            channel = playbackChannel
            playbackChannel = null
            writer = playbackWriterJob
            playbackWriterJob = null
            queuedPlaybackBytes.set(0)
        }
        _playbackAmplitude.value = 0f
        _isSpeaking.value = false
        ducker?.release()
        channel?.close()
        writer?.cancel()
        if (track != null) releaseTrack(track, stopFirst = true)
    }

    private fun releaseTrack(track: AudioTrack, stopFirst: Boolean) {
        if (stopFirst) {
            try {
                track.stop()
            } catch (error: Exception) {
                Log.w(TAG, "event=playback_track_stop_failed " +
                    "error=${error.javaClass.simpleName}")
            }
        }
        try {
            track.release()
        } catch (error: Exception) {
            Log.w(TAG, "event=playback_track_release_failed " +
                "error=${error.javaClass.simpleName}")
        }
    }

    /** Caller holds [playbackLock]. */
    private fun ensureTrackLocked(): AudioTrack? {
        audioTrack?.let { existing ->
            if (existing.state == AudioTrack.STATE_INITIALIZED) {
                return existing
            }
            // Stale/dead track (route change, HAL error): never
            // keep writing into it and claiming speech.
            Log.w(TAG, "event=playback_track_stale " +
                "state=${existing.state}")
            audioTrack = null
            releaseTrack(existing, stopFirst = true)
        }
        val minBuffer = try {
            AudioTrack.getMinBufferSize(
                PLAYBACK_SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
        } catch (error: Exception) {
            Log.e(TAG, "event=playback_min_buffer_failed " +
                "error=${error.javaClass.simpleName}")
            return null
        }
        if (minBuffer <= 0) {
            Log.e(TAG, "event=playback_min_buffer_invalid " +
                "minBuffer=$minBuffer")
            return null
        }
        val track = try {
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
        } catch (error: Exception) {
            Log.e(TAG, "event=playback_track_create_failed " +
                "error=${error.javaClass.simpleName}")
            return null
        }
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            Log.e(TAG, "event=playback_track_uninitialized " +
                "state=${track.state}")
            releaseTrack(track, stopFirst = false)
            return null
        }
        try {
            track.play()
        } catch (error: Exception) {
            Log.e(TAG, "event=playback_track_play_failed " +
                "error=${error.javaClass.simpleName}")
            releaseTrack(track, stopFirst = false)
            return null
        }
        audioTrack = track
        return track
    }

    /** Call periodically from UI: clears speaking after audio ends. */
    fun refreshSpeakingState() {
        if (_isSpeaking.value &&
            queuedPlaybackBytes.get() <= 0 &&
            System.currentTimeMillis() >= playbackEndsAtMs
        ) {
            _isSpeaking.value = false
            _playbackAmplitude.value = 0f
            ducker?.release()
        }
    }

    /** RMS level of 16-bit little-endian PCM, normalised to 0f..1f. */
    private fun pcmAmplitude(bytes: ByteArray, length: Int): Float {
        val safeLength = length.coerceIn(0, bytes.size)
        val samples = safeLength / 2
        if (samples <= 0) return 0f
        var sum = 0.0
        var i = 0
        while (i + 1 < safeLength) {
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
        private const val TAG = "NovaAudioEngine"
        private const val MIC_START_ERROR =
            "Microphone could not start. Check mic permission and retry."
        private const val PLAYBACK_ERROR =
            "Nova ki awaaz play nahi ho payi. Dobara try karo."
        const val MIC_SAMPLE_RATE = 16_000
        const val PLAYBACK_SAMPLE_RATE = 24_000
        const val MIC_FRAME_BYTES = 3_200 // 100 ms at 16 kHz 16-bit mono
        private const val PLAYBACK_BUFFER_BYTES = 48_000 // 1 s at 24 kHz
        // ~10 s of queued 24 kHz PCM16; beyond this chunks drop.
        private const val MAX_QUEUED_PLAYBACK_BYTES = 480_000
        private const val PLAYBACK_QUEUE_CHUNKS = 128
    }
}
