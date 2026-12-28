package com.shadow.agent.study

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.math.ceil

/**
 * Zero-WakeLock Study Pomodoro (v1.5.12).
 *
 * - Anchored to monotonic [SystemClock.elapsedRealtime]: remaining
 *   time never drifts across recompositions, wall-clock changes or
 *   screen turns.
 * - State strictly in RAM (StateFlow); zero DB/disk writes.
 * - ONE OS-rendered chronometer countdown notification per phase
 *   (setUsesChronometer + setChronometerCountDown + setWhen):
 *   SystemUI ticks it natively, ZERO per-second notify() calls.
 * - No WAKE_LOCK permission anywhere: screen-awake is the
 *   route-scoped FLAG_KEEP_SCREEN_ON Compose effect in the UI
 *   layer, cleared on dispose.
 * - Notification is skipped silently when POST_NOTIFICATIONS is
 *   not granted on API 33+; the in-app timer still works.
 * - Optional StudyDndManager + offline TTS break cue are wired by
 *   AppContainer through [NovaPomodoroController.onEvent].
 */
object PomodoroLogic {

    enum class Phase {
        IDLE, FOCUS, BREAK, PAUSED_FOCUS, PAUSED_BREAK, DONE
    }

    data class Preset(
        val focusMinutes: Int,
        val breakMinutes: Int,
        val label: String
    )

    val PRESETS: List<Preset> = listOf(
        Preset(25, 5, "25 / 5"),
        Preset(50, 10, "50 / 10")
    )

    const val DEFAULT_FOCUS_MINUTES = 25
    const val DEFAULT_BREAK_MINUTES = 5
    const val MIN_FOCUS_MINUTES = 1
    const val MAX_FOCUS_MINUTES = 180
    const val MIN_BREAK_MINUTES = 1
    const val MAX_BREAK_MINUTES = 60

    /** Custom values are clamped, never rejected/crashing. */
    fun clampFocus(minutes: Int): Int =
        minutes.coerceIn(MIN_FOCUS_MINUTES, MAX_FOCUS_MINUTES)

    fun clampBreak(minutes: Int): Int =
        minutes.coerceIn(MIN_BREAK_MINUTES, MAX_BREAK_MINUTES)

    fun phaseDurationMs(phase: Phase, focusMin: Int, breakMin: Int): Long =
        when (phase) {
            Phase.FOCUS, Phase.PAUSED_FOCUS ->
                clampFocus(focusMin) * 60_000L
            Phase.BREAK, Phase.PAUSED_BREAK ->
                clampBreak(breakMin) * 60_000L
            Phase.IDLE, Phase.DONE -> 0L
        }

    /** Monotonic remaining time; never negative, never drifts. */
    fun remainingMs(endElapsedMs: Long, nowElapsedMs: Long): Long =
        (endElapsedMs - nowElapsedMs).coerceAtLeast(0L)

    /** Phase after the current one completes naturally. */
    fun nextPhase(phase: Phase): Phase = when (phase) {
        Phase.FOCUS -> Phase.BREAK
        Phase.BREAK -> Phase.DONE
        else -> Phase.IDLE
    }

    fun isActive(phase: Phase): Boolean =
        phase == Phase.FOCUS || phase == Phase.BREAK

    fun isPaused(phase: Phase): Boolean =
        phase == Phase.PAUSED_FOCUS || phase == Phase.PAUSED_BREAK

    fun pausedPhase(phase: Phase): Phase = when (phase) {
        Phase.FOCUS -> Phase.PAUSED_FOCUS
        Phase.BREAK -> Phase.PAUSED_BREAK
        else -> phase
    }

    fun resumedPhase(phase: Phase): Phase = when (phase) {
        Phase.PAUSED_FOCUS -> Phase.FOCUS
        Phase.PAUSED_BREAK -> Phase.BREAK
        else -> phase
    }

    /**
     * Exactly one chronometer notification post per phase start
     * (SystemUI renders the tick). Pause cancels it; resume posts
     * one fresh chronometer for the resumed phase.
     */
    const val NOTIFICATION_POSTS_PER_PHASE = 1

    /** Wall-clock instant the chronometer counts down to. */
    fun chronometerWhenWallMs(
        nowWallMs: Long,
        remainingMs: Long
    ): Long = nowWallMs + remainingMs.coerceAtLeast(0L)

    /** "24:59" / "1:05:00" countdown label (ceil to whole sec). */
    fun formatRemaining(remainingMs: Long): String {
        val totalSeconds =
            ceil(remainingMs.coerceAtLeast(0L) / 1000.0).toLong()
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            "%d:%02d:%02d".format(hours, minutes, seconds)
        } else {
            "%d:%02d".format(minutes, seconds)
        }
    }

    fun phaseLabel(phase: Phase): String = when (phase) {
        Phase.FOCUS -> "Focus"
        Phase.BREAK -> "Break"
        Phase.PAUSED_FOCUS -> "Focus paused"
        Phase.PAUSED_BREAK -> "Break paused"
        Phase.DONE -> "Done"
        Phase.IDLE -> "Pomodoro"
    }
}

data class PomodoroState(
    val phase: PomodoroLogic.Phase = PomodoroLogic.Phase.IDLE,
    val focusMinutes: Int = PomodoroLogic.DEFAULT_FOCUS_MINUTES,
    val breakMinutes: Int = PomodoroLogic.DEFAULT_BREAK_MINUTES,
    /** elapsedRealtime instant the active phase ends. */
    val endElapsedMs: Long = 0L,
    /** Remaining ms frozen at pause time. */
    val pausedRemainingMs: Long = 0L
)

/** Notification surface, faked in unit tests to count posts. */
interface PomodoroNotifier {
    fun post(phase: PomodoroLogic.Phase, remainingMs: Long)
    fun cancel()
}

class NovaPomodoroController(
    private val scope: CoroutineScope,
    private val notifier: PomodoroNotifier,
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    /** DND/TTS hooks, wired by AppContainer. */
    private val onEvent: (Event) -> Unit = {}
) {

    enum class Event {
        FOCUS_STARTED, FOCUS_COMPLETED,
        BREAK_STARTED, BREAK_COMPLETED, STOPPED
    }

    private val _state = MutableStateFlow(PomodoroState())
    val state: StateFlow<PomodoroState> = _state.asStateFlow()

    private var phaseJob: Job? = null

    /** Remaining ms right now (monotonic; 0 when idle/done). */
    fun remainingMs(): Long {
        val s = _state.value
        return when {
            PomodoroLogic.isActive(s.phase) ->
                PomodoroLogic.remainingMs(s.endElapsedMs, clock())
            PomodoroLogic.isPaused(s.phase) -> s.pausedRemainingMs
            else -> 0L
        }
    }

    /**
     * Starts a focus block. Restarting while active replaces the
     * old timer cleanly (one notification, old job cancelled).
     */
    @Synchronized
    fun start(focusMinutes: Int, breakMinutes: Int) {
        val focus = PomodoroLogic.clampFocus(focusMinutes)
        val brk = PomodoroLogic.clampBreak(breakMinutes)
        beginPhase(PomodoroLogic.Phase.FOCUS, focus, brk)
        onEvent(Event.FOCUS_STARTED)
    }

    @Synchronized
    fun pause() {
        val s = _state.value
        if (!PomodoroLogic.isActive(s.phase)) return
        phaseJob?.cancel()
        phaseJob = null
        _state.value = s.copy(
            phase = PomodoroLogic.pausedPhase(s.phase),
            pausedRemainingMs = remainingMs()
        )
        notifier.cancel()
    }

    @Synchronized
    fun resume() {
        val s = _state.value
        if (!PomodoroLogic.isPaused(s.phase)) return
        val remaining = s.pausedRemainingMs
        val phase = PomodoroLogic.resumedPhase(s.phase)
        _state.value = s.copy(
            phase = phase,
            endElapsedMs = clock() + remaining,
            pausedRemainingMs = 0L
        )
        notifier.post(phase, remaining)
        scheduleCompletion(remaining)
    }

    /** Stops everything; DND restore fires via [Event.STOPPED]. */
    @Synchronized
    fun stop() {
        val wasActive = _state.value.phase !=
            PomodoroLogic.Phase.IDLE
        phaseJob?.cancel()
        phaseJob = null
        _state.value = PomodoroState(
            focusMinutes = _state.value.focusMinutes,
            breakMinutes = _state.value.breakMinutes
        )
        notifier.cancel()
        if (wasActive) onEvent(Event.STOPPED)
    }

    private fun beginPhase(
        phase: PomodoroLogic.Phase,
        focusMinutes: Int,
        breakMinutes: Int
    ) {
        phaseJob?.cancel()
        val duration = PomodoroLogic.phaseDurationMs(
            phase, focusMinutes, breakMinutes
        )
        _state.value = PomodoroState(
            phase = phase,
            focusMinutes = focusMinutes,
            breakMinutes = breakMinutes,
            endElapsedMs = clock() + duration
        )
        // ONE chronometer post for this phase; SystemUI ticks it.
        notifier.post(phase, duration)
        scheduleCompletion(duration)
    }

    private fun scheduleCompletion(delayMs: Long) {
        phaseJob = scope.launch {
            delay(delayMs.coerceAtLeast(0L))
            completePhase()
        }
    }

    @Synchronized
    private fun completePhase() {
        val s = _state.value
        when (s.phase) {
            PomodoroLogic.Phase.FOCUS -> {
                onEvent(Event.FOCUS_COMPLETED)
                beginPhase(
                    PomodoroLogic.Phase.BREAK,
                    s.focusMinutes, s.breakMinutes
                )
                onEvent(Event.BREAK_STARTED)
            }
            PomodoroLogic.Phase.BREAK -> {
                _state.value = s.copy(
                    phase = PomodoroLogic.Phase.DONE,
                    endElapsedMs = 0L
                )
                notifier.cancel()
                onEvent(Event.BREAK_COMPLETED)
            }
            else -> Unit
        }
    }
}

/**
 * Android chronometer notification (v1.5.12): low importance, one
 * post per phase, Stop action, silent skip without
 * POST_NOTIFICATIONS on API 33+.
 */
class AndroidPomodoroNotifier(
    private val appContext: Context
) : PomodoroNotifier {

    /** Posts made (diagnostics/tests of the 1-per-phase rule). */
    @Volatile
    var postCount: Int = 0
        private set

    override fun post(
        phase: PomodoroLogic.Phase,
        remainingMs: Long
    ) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                appContext, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            // Never nag: in-app timer keeps working silently.
            return
        }
        val manager = appContext.getSystemService(
            Context.NOTIFICATION_SERVICE
        ) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Study Pomodoro",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description =
                        "Focus/break countdown while studying"
                    setShowBadge(false)
                }
            )
        }
        val stopIntent = PendingIntent.getBroadcast(
            appContext,
            REQUEST_STOP,
            Intent(appContext, PomodoroStopReceiver::class.java)
                .setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = PendingIntent.getActivity(
            appContext,
            REQUEST_OPEN,
            Intent().setClassName(
                appContext.packageName,
                "com.shadow.agent.MainActivity"
            ).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )
        val title = when (phase) {
            PomodoroLogic.Phase.BREAK -> "Break chal raha hai"
            else -> "Focus chal raha hai"
        }
        val notification = NotificationCompat.Builder(
            appContext, CHANNEL_ID
        )
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(title)
            .setContentText(
                "Nova Pomodoro — " +
                    PomodoroLogic.phaseLabel(phase)
            )
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(true)
            // Legacy NotificationCompat chronometer guard.
            .addExtras(Bundle())
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .setWhen(
                PomodoroLogic.chronometerWhenWallMs(
                    System.currentTimeMillis(), remainingMs
                )
            )
            .addAction(
                android.R.drawable.ic_media_pause,
                "Stop",
                stopIntent
            )
            .build()
        runCatching {
            manager.notify(NOTIFICATION_ID, notification)
            postCount++
        }
    }

    override fun cancel() {
        val manager = appContext.getSystemService(
            Context.NOTIFICATION_SERVICE
        ) as NotificationManager
        runCatching { manager.cancel(NOTIFICATION_ID) }
    }

    companion object {
        const val CHANNEL_ID = "nova_pomodoro"
        const val NOTIFICATION_ID = 1512
        const val ACTION_STOP =
            "com.shadow.agent.action.POMODORO_STOP"
        private const val REQUEST_STOP = 15121
        private const val REQUEST_OPEN = 15122
    }
}

/** Notification "Stop" action -> controller stop (DND restores). */
class PomodoroStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != AndroidPomodoroNotifier.ACTION_STOP) {
            return
        }
        val app = context.applicationContext
            as? com.shadow.agent.ShadowApplication ?: return
        app.container.pomodoroController.stop()
    }
}
