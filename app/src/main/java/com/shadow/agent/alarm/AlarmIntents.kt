package com.shadow.agent.alarm

import android.content.Intent
import android.provider.AlarmClock

/**
 * Android side of [AlarmAndTimerController] (v1.5.20): turns
 * pure [AlarmIntentSpec]s into real [Intent]s and offers
 * direct builders using the [AlarmClock] constants (which the
 * spec string literals mirror). Launching an intent is not
 * proof: the parent re-reads the alarm list / screen and
 * verifies before claiming success.
 */
object AlarmIntents {

    /** Spec -> Intent with typed extras preserved. */
    fun intentFor(spec: AlarmIntentSpec): Intent {
        val intent = Intent(spec.action)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        for ((key, value) in spec.extras) {
            when (value) {
                is Int -> intent.putExtra(key, value)
                is Boolean -> intent.putExtra(key, value)
                is String -> intent.putExtra(key, value)
                is ArrayList<*> -> {
                    @Suppress("UNCHECKED_CAST")
                    intent.putIntegerArrayListExtra(
                        key, value as ArrayList<Int>
                    )
                }
                else -> intent.putExtra(key, value.toString())
            }
        }
        return intent
    }

    fun setAlarmIntent(
        hour: Int,
        minute: Int,
        label: String = "",
        skipUi: Boolean = false,
        days: Set<AlarmDay> = emptySet()
    ): Intent? = AlarmAndTimerController.setAlarmSpec(
        hour, minute, label, skipUi, days
    )?.let { intentFor(it) }

    fun showAlarmsIntent(): Intent =
        Intent(AlarmClock.ACTION_SHOW_ALARMS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun dismissAlarmIntent(
        label: String? = null,
        hour: Int? = null,
        minute: Int? = null,
        all: Boolean = false
    ): Intent = intentFor(
        AlarmAndTimerController.dismissAlarmSpec(
            label, hour, minute, all
        )
    )

    fun snoozeAlarmIntent(
        label: String? = null,
        durationMinutes: Int? = null
    ): Intent = intentFor(
        AlarmAndTimerController.snoozeAlarmSpec(
            label, durationMinutes
        )
    )

    fun setTimerIntent(
        seconds: Int,
        label: String = "",
        skipUi: Boolean = false
    ): Intent? = AlarmAndTimerController.setTimerSpec(
        seconds, label, skipUi
    )?.let { intentFor(it) }

    fun showTimersIntent(): Intent =
        Intent(AlarmClock.ACTION_SHOW_TIMERS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun dismissTimerIntent(
        label: String? = null,
        all: Boolean = false
    ): Intent = intentFor(
        AlarmAndTimerController.dismissTimerSpec(label, all)
    )
}
