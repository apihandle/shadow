package com.shadow.agent.invocation

/**
 * Pause/state integration logic (v1.5.24), pure and
 * unit-tested. The wake service mirrors several pieces of
 * state into pause flags (call, test meter, speaking/echo,
 * pending wake mic, permission); every mirror here is
 * either reconciled against a real check or expires, so no
 * leaked/stale flag can pause wake forever — and no cleared
 * mirror can leave wake listening over a real pause either.
 */

/**
 * Real in-call check (v1.5.24). AudioManager.MODE_IN_CALL is
 * a telephony call. MODE_IN_COMMUNICATION is NOT by itself a
 * call: Nova's own Bluetooth Live routing
 * ([com.shadow.agent.live.NovaAudioRouter]) sets it, and
 * treating it as in-call paused wake for the whole session
 * tail (and forever if the mode restore raced). It only
 * counts as a call when some OTHER app owns it (VoIP), i.e.
 * Nova's router does not. A ringing/off-hook telephony state
 * always counts, whatever the mode says.
 */
object WakeCallStateLogic {
    // AudioManager mode constants, mirrored for JVM tests.
    const val MODE_NORMAL = 0
    const val MODE_RINGTONE = 1
    const val MODE_IN_CALL = 2
    const val MODE_IN_COMMUNICATION = 3

    // TelephonyManager call-state constants.
    const val CALL_STATE_IDLE = 0
    const val CALL_STATE_RINGING = 1
    const val CALL_STATE_OFFHOOK = 2

    fun isInCall(
        audioMode: Int,
        ownCommunicationMode: Boolean,
        telephonyCallState: Int = CALL_STATE_IDLE
    ): Boolean = when {
        telephonyCallState == CALL_STATE_RINGING ||
            telephonyCallState == CALL_STATE_OFFHOOK -> true
        audioMode == MODE_IN_CALL -> true
        audioMode == MODE_IN_COMMUNICATION ->
            !ownCommunicationMode
        else -> false
    }
}

/**
 * Broadcast actions that must re-run the wake guards
 * (v1.5.24): call end and audio-mode/route changes had NO
 * resume trigger — after a call, wake stayed paused until
 * an unrelated battery/screen event happened to refresh it.
 * The service registers these (plus, on API 31+,
 * AudioManager.OnModeChangedListener, which has no
 * broadcast) and calls refreshEngine() on each. String
 * literals mirror the platform constants so this stays
 * JVM-testable; ACTION_PHONE_STATE_CHANGED delivery needs
 * READ_PHONE_STATE, so it is best-effort — the mode
 * listener and SCO/headset actions are the permission-free
 * resume path.
 */
object WakeResumeTriggers {
    val ACTIONS: List<String> = listOf(
        // TelephonyManager.ACTION_PHONE_STATE_CHANGED
        "android.intent.action.PHONE_STATE",
        // AudioManager.ACTION_AUDIO_BECOMING_NOISY
        "android.media.AUDIO_BECOMING_NOISY",
        // Intent.ACTION_HEADSET_PLUG
        "android.intent.action.HEADSET_PLUG",
        // AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED
        "android.media.ACTION_SCO_AUDIO_STATE_UPDATED",
        // BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED
        "android.bluetooth.headset.profile.action." +
            "CONNECTION_STATE_CHANGED"
    )
}

/**
 * Settings test-meter pause lease (v1.5.24). pauseForTest()
 * used to latch a bare boolean: a failed test start with
 * wake opted out, a disposed screen, or a missed resume
 * left testPaused=true and wake paused until a service
 * restart. The pause is now a lease: it expires
 * [MAX_TEST_PAUSE_MS] after the last heartbeat (the test
 * screen renews while it owns the mic), and the service
 * treats an expired lease as no pause at all.
 */
object WakeTestPauseLogic {
    /** Lease length from the last heartbeat. */
    const val MAX_TEST_PAUSE_MS = 120_000L

    /** How often the test screen should heartbeat. */
    const val HEARTBEAT_MS = 30_000L

    fun isActive(
        pausedAtMs: Long?,
        lastHeartbeatMs: Long?,
        nowMs: Long
    ): Boolean {
        val since = lastHeartbeatMs ?: pausedAtMs ?: return false
        return nowMs - since in 0 until MAX_TEST_PAUSE_MS
    }

    enum class AfterTestAction {
        /** No test pause was held; nothing to undo. */
        NONE,
        /** Clear the pause only — never start the service. */
        CLEAR_ONLY,
        /** Clear and resume/start the opted-in service. */
        RESUME_SERVICE
    }

    /**
     * What ending a test must do. The old Settings path only
     * resumed when the test had actually run AND wake was
     * opted in, leaking the pause in every other branch;
     * a held pause must ALWAYS be cleared, and the service
     * resumed only when the user has wake opted in.
     */
    fun afterTestAction(
        testPauseHeld: Boolean,
        wakeOptedIn: Boolean
    ): AfterTestAction = when {
        !testPauseHeld -> AfterTestAction.NONE
        wakeOptedIn -> AfterTestAction.RESUME_SERVICE
        else -> AfterTestAction.CLEAR_ONLY
    }
}

/**
 * Speaking / echo-cooldown state (v1.5.24), synchronized.
 * Live playback and offline TTS feed this from different
 * collectors while the engine thread reads it per frame;
 * the old unsynchronized @Volatile fields + echoToken++
 * could interleave edges (a stale resume timer firing
 * inside a newer cooldown, or speechEndedAtMs stamped by
 * one source while the other still spoke). All transitions
 * here are atomic under one monitor, and every edge bumps
 * the token so a scheduled resume can prove it is current.
 */
class EchoCooldownTracker(
    private val cooldownMs: Long =
        WakeWordConstants.ECHO_COOLDOWN_MS
) {
    enum class Source { LIVE, TTS }

    /**
     * @param resumeAtMs when non-null, schedule a resume
     * check then; it must re-validate [token] first.
     */
    data class Edge(
        val speaking: Boolean,
        val changed: Boolean,
        val resumeAtMs: Long?,
        val token: Int
    )

    private var liveSpeaking = false
    private var ttsSpeaking = false
    private var speechEndedAtMs: Long? = null
    private var token = 0

    @Synchronized
    fun isSpeaking(): Boolean = liveSpeaking || ttsSpeaking

    @Synchronized
    fun isLiveSpeaking(): Boolean = liveSpeaking

    @Synchronized
    fun isTtsSpeaking(): Boolean = ttsSpeaking

    @Synchronized
    fun speechEndedAtMs(): Long? = speechEndedAtMs

    @Synchronized
    fun currentToken(): Int = token

    @Synchronized
    fun isTokenCurrent(candidate: Int): Boolean =
        candidate == token

    /** True inside the post-speech echo tail. */
    @Synchronized
    fun inEchoCooldown(nowMs: Long): Boolean {
        if (isSpeaking()) return false
        val ended = speechEndedAtMs ?: return false
        return nowMs - ended in 0 until cooldownMs
    }

    /**
     * One source's speaking edge. Speech start invalidates
     * any pending resume; the LAST source stopping stamps
     * the cooldown and returns the resume time + token.
     */
    @Synchronized
    fun onSpeakingChanged(
        source: Source,
        speaking: Boolean,
        nowMs: Long
    ): Edge {
        val wasSpeaking = isSpeaking()
        when (source) {
            Source.LIVE -> liveSpeaking = speaking
            Source.TTS -> ttsSpeaking = speaking
        }
        val nowSpeaking = isSpeaking()
        return when {
            !wasSpeaking && nowSpeaking -> {
                token++
                speechEndedAtMs = null
                Edge(true, changed = true, null, token)
            }
            wasSpeaking && !nowSpeaking -> {
                speechEndedAtMs = nowMs
                token++
                Edge(
                    speaking = false, changed = true,
                    resumeAtMs = nowMs + cooldownMs + 50L,
                    token = token
                )
            }
            else -> Edge(nowSpeaking, changed = false, null, token)
        }
    }

    /**
     * Sleep re-arm clear (v1.5.24): rearmAfterSleep cleared
     * only the Live mirror, so a stuck ttsSpeaking mirror
     * kept wake paused after "nova so jao" even though TTS
     * was stopped. Clears BOTH mirrors and the cooldown
     * stamp (the sleep cooldown already covered the echo
     * tail) and invalidates pending resume timers.
     */
    @Synchronized
    fun clearForSleepRearm() {
        liveSpeaking = false
        ttsSpeaking = false
        speechEndedAtMs = null
        token++
    }

    /** Session end/error: Live mirror cannot outlive it. */
    @Synchronized
    fun clearLive(nowMs: Long): Edge =
        onSpeakingChanged(Source.LIVE, false, nowMs)
}

/**
 * Pending "start the Live mic when connected" request
 * (v1.5.24), shared by the foreground wake dispatch and
 * the Mini Orb. The old bare boolean never expired (a
 * manual connect minutes later auto-started the mic) and
 * a failed startMic() was dropped with no retry. A request
 * now expires after [EXPIRY_MS] (matching the queued wake
 * audio TTL) and a failed start retries up to
 * [MAX_ATTEMPTS] times with a short backoff.
 */
class PendingWakeMicLogic {
    companion object {
        const val EXPIRY_MS = 15_000L
        const val MAX_ATTEMPTS = 3

        /** Backoff before attempt [attempt] (1-based retry). */
        fun retryDelayMs(attempt: Int): Long =
            if (attempt <= 1) 500L else 1_000L
    }

    private var requestedAtMs: Long? = null
    private var attempts = 0

    val isPending: Boolean get() = requestedAtMs != null
    val attemptCount: Int get() = attempts

    @Synchronized
    fun request(nowMs: Long) {
        requestedAtMs = nowMs
        attempts = 0
    }

    @Synchronized
    fun clear() {
        requestedAtMs = null
        attempts = 0
    }

    /** True when a start attempt may run now (not expired). */
    @Synchronized
    fun shouldAttempt(nowMs: Long): Boolean {
        val since = requestedAtMs ?: return false
        if (nowMs - since !in 0..EXPIRY_MS) {
            // Expired (or clock moved backwards): drop it,
            // never auto-start the mic for a stale wake.
            clear()
            return false
        }
        return attempts < MAX_ATTEMPTS
    }

    enum class AttemptOutcome { STARTED, RETRY, GIVE_UP }

    /**
     * Records one startMic() result. Success clears the
     * request; failure retries while attempts and the
     * expiry window remain, then gives up honestly.
     */
    @Synchronized
    fun onAttemptResult(
        started: Boolean,
        nowMs: Long
    ): AttemptOutcome {
        if (started) {
            clear()
            return AttemptOutcome.STARTED
        }
        attempts++
        val since = requestedAtMs
        val expired = since == null ||
            nowMs - since !in 0..EXPIRY_MS
        return if (!expired && attempts < MAX_ATTEMPTS) {
            AttemptOutcome.RETRY
        } else {
            clear()
            AttemptOutcome.GIVE_UP
        }
    }
}

/**
 * RECORD_AUDIO re-grant resume (v1.5.24). Revoking the mic
 * permission stops the wake service; re-granting it (in-app
 * dialog or system Settings) fired no resume trigger, so
 * wake stayed dead until the next app open. Any surface
 * that observes a denied -> granted transition calls this
 * decision and, on [Action.RESUME_WAKE], starts the service
 * (respecting opt-in and the notification-Stop latch).
 */
object WakePermissionResumeLogic {
    enum class Action { NONE, RESUME_WAKE }

    fun decide(
        wasGranted: Boolean,
        nowGranted: Boolean,
        wakeOptedIn: Boolean,
        stopOptOutLatched: Boolean
    ): Action =
        if (!wasGranted && nowGranted && wakeOptedIn &&
            !stopOptOutLatched
        ) {
            Action.RESUME_WAKE
        } else {
            Action.NONE
        }
}
