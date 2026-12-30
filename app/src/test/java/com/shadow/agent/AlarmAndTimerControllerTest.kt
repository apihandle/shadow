package com.shadow.agent

import com.shadow.agent.accessibility.RawNode
import com.shadow.agent.alarm.AlarmAndTimerController
import com.shadow.agent.alarm.AlarmDay
import com.shadow.agent.alarm.AlarmEntry
import com.shadow.agent.alarm.AlarmToggleDecision
import com.shadow.agent.orchestrator.ReceiptStatus
import java.time.DayOfWeek
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.5.20 slice A: alarm list parse, toggle, delete verify. */
class AlarmAndTimerControllerTest {

    private fun row(
        id: Int,
        text: String,
        top: Int
    ) = RawNode(
        id = id, text = text, isClickable = true,
        boundsLeft = 0, boundsTop = top,
        boundsRight = 700, boundsBottom = top + 100
    )

    private fun switch(
        id: Int,
        checked: Boolean?,
        top: Int
    ) = RawNode(
        id = id, isClickable = true, isCheckable = true,
        isChecked = checked,
        boundsLeft = 750, boundsTop = top + 10,
        boundsRight = 900, boundsBottom = top + 90
    )

    private fun sampleNodes() = listOf(
        row(1, "6:00 AM Wake up Mon Tue", top = 100),
        switch(2, checked = true, top = 100),
        row(3, "7:30 PM Gym", top = 300),
        switch(4, checked = false, top = 300),
        // Aggregated duplicate of the first row (parent node).
        row(5, "6:00 AM Wake up Mon Tue", top = 100)
    )

    @Test
    fun `parse alarm list reads time label days and switch`() {
        val entries = AlarmAndTimerController.parseAlarmList(
            sampleNodes()
        )
        assertEquals(2, entries.size)
        val wake = entries.first { it.hour == 6 }
        assertEquals(0, wake.minute)
        assertEquals("Wake up", wake.label)
        assertEquals(true, wake.enabled)
        assertEquals(
            setOf(AlarmDay.MON, AlarmDay.TUE), wake.days
        )
        assertEquals(2, wake.switchNodeId)
        val gym = entries.first { it.hour == 19 }
        assertEquals(30, gym.minute)
        assertEquals("Gym", gym.label)
        assertEquals(false, gym.enabled)
        assertEquals("6:00 AM", wake.formatTime())
        assertTrue(
            AlarmAndTimerController.formatAlarmList(entries)
                .contains("Wake up")
        )
    }

    @Test
    fun `parse times am pm edges and 24 hour`() {
        assertEquals(
            0 to 0,
            AlarmAndTimerController.parseTimeText("12:00 AM")
        )
        assertEquals(
            12 to 0,
            AlarmAndTimerController.parseTimeText("12:00 PM")
        )
        assertEquals(
            18 to 30,
            AlarmAndTimerController.parseTimeText("18:30")
        )
        assertNull(
            AlarmAndTimerController.parseTimeText("no time")
        )
        assertNull(
            AlarmAndTimerController.parseTimeText("25:99")
        )
    }

    @Test
    fun `alarm toggle read before already tap unknown missing`() {
        val entries = AlarmAndTimerController.parseAlarmList(
            sampleNodes()
        )
        val wake = AlarmAndTimerController.findAlarm(
            entries, 6, 0, "Wake up"
        )
        val already = AlarmAndTimerController.togglePlan(
            wake, desiredEnabled = true
        )
        assertEquals(
            AlarmToggleDecision.ALREADY_IN_DESIRED_STATE,
            already.decision
        )
        assertEquals(
            ReceiptStatus.ALREADY_IN_DESIRED_STATE,
            already.receiptStatusOrNull()
        )
        assertEquals(
            AlarmToggleDecision.TAP_SWITCH,
            AlarmAndTimerController.togglePlan(
                wake, desiredEnabled = false
            ).decision
        )
        val unknown = AlarmEntry(
            hour = 5, minute = 0, label = "Early",
            enabled = null
        )
        assertEquals(
            AlarmToggleDecision.STATE_UNKNOWN_OBSERVE,
            AlarmAndTimerController.togglePlan(
                unknown, desiredEnabled = true
            ).decision
        )
        assertEquals(
            AlarmToggleDecision.ALARM_NOT_FOUND,
            AlarmAndTimerController.togglePlan(
                null, desiredEnabled = true
            ).decision
        )
    }

    @Test
    fun `verify toggled needs read back state`() {
        val target = AlarmEntry(
            hour = 6, minute = 0, label = "Wake up",
            enabled = true
        )
        val afterOff = listOf(target.copy(enabled = false))
        assertEquals(
            ReceiptStatus.VERIFIED_SUCCESS,
            AlarmAndTimerController.verifyToggled(
                afterOff, target, desiredEnabled = false
            )
        )
        assertEquals(
            ReceiptStatus.FAILED_NO_EFFECT,
            AlarmAndTimerController.verifyToggled(
                afterOff, target, desiredEnabled = true
            )
        )
        assertEquals(
            ReceiptStatus.FAILED_NO_EFFECT,
            AlarmAndTimerController.verifyToggled(
                emptyList(), target, desiredEnabled = false
            )
        )
    }

    @Test
    fun `delete plan confirms and verifies gone`() {
        val target = AlarmEntry(
            hour = 6, minute = 0, label = "Wake up",
            enabled = true
        )
        val samsung = AlarmAndTimerController.deletePlan(
            target, manufacturer = "samsung"
        )
        assertEquals("long_press", samsung[1].toolHint)
        assertTrue(samsung.any { it.needsConfirmation })
        assertEquals(
            "verify_gone", samsung.last().query
        )
        val pixel = AlarmAndTimerController.deletePlan(
            target, manufacturer = "google"
        )
        assertEquals("tap_element", pixel[1].toolHint)

        // Gone -> verified; still there -> failed.
        assertEquals(
            ReceiptStatus.VERIFIED_SUCCESS,
            AlarmAndTimerController.verifyDeleted(
                listOf(
                    AlarmEntry(7, 30, "Gym", enabled = false)
                ),
                target
            )
        )
        assertEquals(
            ReceiptStatus.FAILED_NO_EFFECT,
            AlarmAndTimerController.verifyDeleted(
                listOf(target), target
            )
        )
        // Same time, different label: target really is gone.
        assertEquals(
            ReceiptStatus.VERIFIED_SUCCESS,
            AlarmAndTimerController.verifyDeleted(
                listOf(
                    AlarmEntry(6, 0, "School", enabled = true)
                ),
                target
            )
        )
    }

    @Test
    fun `intent specs validate and carry typed extras`() {
        val set = AlarmAndTimerController.setAlarmSpec(
            hour = 6, minute = 30, label = "Wake up",
            days = setOf(AlarmDay.MON, AlarmDay.SUN)
        )!!
        assertEquals(
            AlarmAndTimerController.ACTION_SET_ALARM, set.action
        )
        assertEquals(
            6, set.extras["android.intent.extra.alarm.HOUR"]
        )
        val days = set.extras[
            "android.intent.extra.alarm.DAYS"
        ] as ArrayList<*>
        // Calendar numbers: Sunday=1, Monday=2.
        assertEquals(setOf(1, 2), days.toSet())
        assertNull(
            AlarmAndTimerController.setAlarmSpec(24, 0)
        )
        assertNull(
            AlarmAndTimerController.setTimerSpec(0)
        )
        assertEquals(
            AlarmAndTimerController.ACTION_SET_TIMER,
            AlarmAndTimerController.setTimerSpec(1500)?.action
        )
    }

    @Test
    fun `dismiss and snooze search modes`() {
        val byLabel = AlarmAndTimerController.dismissAlarmSpec(
            label = "Wake up"
        )
        assertEquals(
            0,
            byLabel.extras["android.intent.extra.alarm.SEARCH_MODE"]
        )
        val next = AlarmAndTimerController.dismissAlarmSpec()
        assertEquals(
            2,
            next.extras["android.intent.extra.alarm.SEARCH_MODE"]
        )
        val all = AlarmAndTimerController.dismissAlarmSpec(
            all = true
        )
        assertEquals(
            3,
            all.extras["android.intent.extra.alarm.SEARCH_MODE"]
        )
        val snooze = AlarmAndTimerController.snoozeAlarmSpec(
            durationMinutes = 10
        )
        assertEquals(
            AlarmAndTimerController.ACTION_SNOOZE_ALARM,
            snooze.action
        )
        assertEquals(
            10,
            snooze.extras[
                "android.intent.extra.alarm.SNOOZE_DURATION"
            ]
        )
        // Out-of-range snooze duration is dropped, not sent.
        val badSnooze =
            AlarmAndTimerController.snoozeAlarmSpec(
                durationMinutes = 500
            )
        assertFalse(
            badSnooze.extras.containsKey(
                "android.intent.extra.alarm.SNOOZE_DURATION"
            )
        )
        assertEquals(
            AlarmAndTimerController.ACTION_DISMISS_TIMER,
            AlarmAndTimerController.dismissTimerSpec(
                label = "Study"
            ).action
        )
    }

    @Test
    fun `stopwatch plan is accessibility not a fake intent`() {
        val plan = AlarmAndTimerController.stopwatchPlan("start")
        assertTrue(plan.any { it.query == "Stopwatch" })
        assertTrue(plan.any { it.query == "Start" })
        assertEquals(
            "25 min",
            AlarmAndTimerController.formatDuration(1500)
        )
        assertEquals(
            "1 h 5 min",
            AlarmAndTimerController.formatDuration(3900)
        )
        assertEquals(
            "45 sec",
            AlarmAndTimerController.formatDuration(45)
        )
    }

    @Test
    fun `next enabled alarm honours repeat days`() {
        val weekday = AlarmEntry(
            hour = 6, minute = 0, label = "School",
            enabled = true,
            days = setOf(
                AlarmDay.MON, AlarmDay.TUE, AlarmDay.WED,
                AlarmDay.THU, AlarmDay.FRI
            )
        )
        val off = AlarmEntry(
            hour = 5, minute = 0, label = "Off",
            enabled = false
        )
        // Friday 2026-01-02 07:00 -> next is Monday 06:00.
        val next = AlarmAndTimerController.nextEnabledAlarm(
            listOf(weekday, off),
            LocalDateTime.of(2026, 1, 2, 7, 0)
        )
        assertEquals("School", next?.first?.label)
        assertEquals(
            DayOfWeek.MONDAY, next?.second?.dayOfWeek
        )
        assertEquals(6, next?.second?.hour)
        assertNull(
            AlarmAndTimerController.nextEnabledAlarm(
                listOf(off),
                LocalDateTime.of(2026, 1, 2, 7, 0)
            )
        )
    }
}
