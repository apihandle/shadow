package com.shadow.agent

import com.shadow.agent.superassistant.SuperAssistantLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SuperAssistantLogicTest {

    // -- Redaction ----------------------------------------------------

    @Test
    fun `otp codes are redacted in both orders`() {
        val labelled = SuperAssistantLogic.redactNotificationText(
            "Your OTP is 482910. Do not share it."
        )
        assertFalse(labelled.contains("482910"))
        assertTrue(labelled.contains(SuperAssistantLogic.REDACTED))

        val leading = SuperAssistantLogic.redactNotificationText(
            "482910 is your verification code for login"
        )
        assertFalse(leading.contains("482910"))
        assertTrue(leading.contains(SuperAssistantLogic.REDACTED))
    }

    @Test
    fun `2fa cvv and upi pin are redacted`() {
        assertFalse(
            SuperAssistantLogic.redactNotificationText(
                "2FA code: 731204"
            ).contains("731204")
        )
        assertFalse(
            SuperAssistantLogic.redactNotificationText(
                "CVV 123 for your card"
            ).contains("123")
        )
        assertFalse(
            SuperAssistantLogic.redactNotificationText(
                "Enter UPI PIN 4321 to pay"
            ).contains("4321")
        )
    }

    @Test
    fun `card numbers grouped and bare are redacted`() {
        assertFalse(
            SuperAssistantLogic.redactNotificationText(
                "Card 4111 1111 1111 1111 was charged"
            ).contains("4111")
        )
        assertFalse(
            SuperAssistantLogic.redactNotificationText(
                "Card 4111-1111-1111-1111 was charged"
            ).contains("4111")
        )
        assertFalse(
            SuperAssistantLogic.redactNotificationText(
                "Number 4111111111111111 on file"
            ).contains("4111111111111111")
        )
    }

    @Test
    fun `banking details are redacted`() {
        val debited = SuperAssistantLogic.redactNotificationText(
            "Rs.1,250.00 debited from a/c XX4321. " +
                "Available balance is Rs.40,210.55"
        )
        assertFalse(debited.contains("1,250"))
        assertFalse(debited.contains("4321"))
        assertFalse(debited.contains("40,210"))

        val account = SuperAssistantLogic.redactNotificationText(
            "Account no. 12345678901 credited with INR 500"
        )
        assertFalse(account.contains("12345678901"))
        assertFalse(account.contains("500"))

        assertFalse(
            SuperAssistantLogic.redactNotificationText(
                "IFSC HDFC0001234 for your branch"
            ).contains("HDFC0001234")
        )
    }

    @Test
    fun `upi ids and passwords are redacted`() {
        assertFalse(
            SuperAssistantLogic.redactNotificationText(
                "Payment to vikash@okhdfcbank successful"
            ).contains("vikash@okhdfcbank")
        )
        assertFalse(
            SuperAssistantLogic.redactNotificationText(
                "Your password is hunter2secret"
            ).contains("hunter2secret")
        )
    }

    @Test
    fun `ordinary text is untouched`() {
        val text = "Rahul: meeting at 5, bring 2 notebooks. " +
            "Train 12345 departs platform 4."
        assertEquals(
            text, SuperAssistantLogic.redactNotificationText(text)
        )
        assertEquals("", SuperAssistantLogic.redactNotificationText(""))
    }

    @Test
    fun `sensitive notification detection`() {
        assertTrue(
            SuperAssistantLogic.isSensitiveNotification(
                "Bank alert", "Your OTP is 482910", "com.example"
            )
        )
        assertTrue(
            SuperAssistantLogic.isSensitiveNotification(
                "Payment", "Money received", "com.phonepe.app"
            )
        )
        assertFalse(
            SuperAssistantLogic.isSensitiveNotification(
                "Rahul", "See you at 5", "com.whatsapp"
            )
        )
    }

    // -- Clipboard guard ----------------------------------------------

    @Test
    fun `clipboard guard blocks secrets`() {
        assertNotNull(SuperAssistantLogic.clipboardGuard("482910"))
        assertNotNull(SuperAssistantLogic.clipboardGuard("4321"))
        assertNotNull(
            SuperAssistantLogic.clipboardGuard("4111 1111 1111 1111")
        )
        assertNotNull(
            SuperAssistantLogic.clipboardGuard("password is hunter2")
        )
        assertNotNull(
            SuperAssistantLogic.clipboardGuard("pay vikash@okhdfcbank")
        )
        assertNotNull(
            SuperAssistantLogic.clipboardGuard("Your OTP is 482910")
        )
        assertNotNull(SuperAssistantLogic.clipboardGuard("   "))
    }

    @Test
    fun `clipboard guard allows ordinary text`() {
        assertNull(
            SuperAssistantLogic.clipboardGuard(
                "https://example.com/some/article"
            )
        )
        assertNull(
            SuperAssistantLogic.clipboardGuard(
                "Meeting notes for tomorrow at 5 pm"
            )
        )
    }

    // -- Routines ------------------------------------------------------

    @Test
    fun `routine json round trips`() {
        val routine = SuperAssistantLogic.Routine(
            id = "focus",
            name = "Focus",
            steps = listOf(
                SuperAssistantLogic.RoutineStep(
                    "system_action", "action=mute"
                ),
                SuperAssistantLogic.RoutineStep(
                    "set_timer", "seconds=900;label=Focus"
                )
            )
        )
        val json = SuperAssistantLogic.encodeRoutine(routine)
        assertNotNull(json)
        assertEquals(routine, SuperAssistantLogic.decodeRoutine(json!!))

        val listJson = SuperAssistantLogic.encodeRoutines(
            listOf(routine)
        )
        assertNotNull(listJson)
        assertEquals(
            listOf(routine),
            SuperAssistantLogic.decodeRoutines(listJson!!)
        )
    }

    @Test
    fun `built in routines exist and encode under cap`() {
        val builtins = SuperAssistantLogic.builtInRoutines()
        assertEquals(
            listOf("Study Time", "Good Night", "Morning Brief"),
            builtins.map { it.name }
        )
        assertTrue(builtins.all { it.builtin && it.steps.isNotEmpty() })
        val json = SuperAssistantLogic.encodeRoutines(builtins)
        assertNotNull(json)
        assertTrue(
            json!!.toByteArray(Charsets.UTF_8).size <
                SuperAssistantLogic.MAX_ROUTINE_JSON_BYTES
        )
        assertEquals(builtins, SuperAssistantLogic.decodeRoutines(json))
    }

    @Test
    fun `oversized and malformed routine json is rejected`() {
        val huge = SuperAssistantLogic.Routine(
            id = "huge",
            name = "Huge",
            steps = listOf(
                SuperAssistantLogic.RoutineStep(
                    "set_timer", "x".repeat(20_000)
                )
            )
        )
        assertNull(SuperAssistantLogic.encodeRoutine(huge))
        assertNull(SuperAssistantLogic.encodeRoutines(listOf(huge)))
        assertNull(SuperAssistantLogic.decodeRoutine("not json"))
        assertNull(
            SuperAssistantLogic.decodeRoutine("x".repeat(20_000))
        )
        assertEquals(
            emptyList<SuperAssistantLogic.Routine>(),
            SuperAssistantLogic.decodeRoutines("{broken")
        )
        assertEquals(
            emptyList<SuperAssistantLogic.Routine>(),
            SuperAssistantLogic.decodeRoutines("")
        )
    }

    @Test
    fun `routine id normalisation`() {
        assertEquals(
            "study_time",
            SuperAssistantLogic.routineIdForName("Study Time")
        )
        assertEquals(
            "my_routine_2",
            SuperAssistantLogic.routineIdForName("  My Routine #2! ")
        )
    }

    // -- Device context ------------------------------------------------

    @Test
    fun `device context formatting`() {
        assertEquals(
            "Battery 72% (charging). Connection: wifi (online). " +
                "Foreground app: com.whatsapp.",
            SuperAssistantLogic.formatDeviceContext(
                SuperAssistantLogic.DeviceContext(
                    batteryPercent = 72,
                    charging = true,
                    connectivity = "wifi (online)",
                    foregroundPackage = "com.whatsapp"
                )
            )
        )
        assertEquals(
            "Battery unknown. Connection: offline. " +
                "Foreground app: unknown.",
            SuperAssistantLogic.formatDeviceContext(
                SuperAssistantLogic.DeviceContext(
                    batteryPercent = null,
                    charging = false,
                    connectivity = "offline",
                    foregroundPackage = null
                )
            )
        )
    }

    // -- Media validation ----------------------------------------------

    @Test
    fun `media action validation`() {
        assertEquals(
            SuperAssistantLogic.MediaAction.PLAY,
            SuperAssistantLogic.parseMediaAction("play")
        )
        assertEquals(
            SuperAssistantLogic.MediaAction.PAUSE,
            SuperAssistantLogic.parseMediaAction(" Pause ")
        )
        assertEquals(
            SuperAssistantLogic.MediaAction.NEXT,
            SuperAssistantLogic.parseMediaAction("skip")
        )
        assertEquals(
            SuperAssistantLogic.MediaAction.PREVIOUS,
            SuperAssistantLogic.parseMediaAction("prev")
        )
        assertEquals(
            SuperAssistantLogic.MediaAction.SEEK_FORWARD_30,
            SuperAssistantLogic.parseMediaAction("seek_forward_30")
        )
        assertEquals(
            SuperAssistantLogic.MediaAction.SEEK_FORWARD_30,
            SuperAssistantLogic.parseMediaAction("seek+30")
        )

        val bad = SuperAssistantLogic.validateMediaAction("shuffle")
        assertFalse(bad.valid)
        assertNull(bad.action)
        assertNotNull(bad.error)

        val good = SuperAssistantLogic.validateMediaAction("next")
        assertTrue(good.valid)
        assertNull(good.error)

        assertNull(SuperAssistantLogic.parseMediaAction(null))
        assertNull(SuperAssistantLogic.parseMediaAction(""))
    }

    // -- Ducking tracker ------------------------------------------------

    @Test
    fun `ducking tracker is idempotent`() {
        val tracker = SuperAssistantLogic.DuckingTracker()
        assertFalse(tracker.isDucked)
        assertFalse(tracker.release())

        assertTrue(tracker.acquire())
        assertTrue(tracker.isDucked)
        assertFalse(tracker.acquire())
        assertTrue(tracker.isDucked)

        assertTrue(tracker.release())
        assertFalse(tracker.isDucked)
        assertFalse(tracker.release())

        assertTrue(tracker.acquire())
        tracker.reset()
        assertFalse(tracker.isDucked)
        assertTrue(tracker.acquire())
    }
}
