package com.shadow.agent

import com.shadow.agent.offline.BackoffPolicy
import com.shadow.agent.offline.LocalCommandRouter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineLogicTest {

    private fun parse(text: String) = LocalCommandRouter.parse(text)

    @Test
    fun `flashlight hinglish and english`() {
        assertEquals(
            "flashlight_on",
            parse("torch on karo")?.args?.get("action")
        )
        assertEquals(
            "flashlight_off",
            parse("flashlight band karo")?.args?.get("action")
        )
        assertEquals(
            "system_action", parse("turn flashlight on")?.toolName
        )
        // No on/off word: ambiguous, not local.
        assertNull(parse("torch"))
    }

    @Test
    fun `volume up down mute`() {
        assertEquals(
            "volume_up", parse("awaz badhao")?.args?.get("action")
        )
        assertEquals(
            "volume_down",
            parse("volume kam karo")?.args?.get("action")
        )
        assertEquals(
            "mute", parse("sound band karo")?.args?.get("action")
        )
    }

    @Test
    fun `battery status is local, battery saver is not`() {
        assertEquals(
            "get_device_context", parse("battery kitni hai")?.toolName
        )
        assertEquals(
            "get_device_context",
            parse("battery percentage batao")?.toolName
        )
        assertNull(parse("battery saver on karo"))
    }

    @Test
    fun `alarm parsing with am pm and hinglish markers`() {
        val morning = parse("subah 5 baje alarm lagao")
        assertEquals("set_alarm", morning?.toolName)
        assertEquals("5", morning?.args?.get("hour"))
        assertEquals("0", morning?.args?.get("minute"))
        val evening = parse("alarm 7:30 pm")
        assertEquals("19", evening?.args?.get("hour"))
        assertEquals("30", evening?.args?.get("minute"))
        val plain = parse("set alarm for 6 am")
        assertEquals("6", plain?.args?.get("hour"))
        assertNull(parse("alarm band karo"))
    }

    @Test
    fun `timer parsing units and bounds`() {
        assertEquals(
            "300", parse("5 minute ka timer lagao")?.args
                ?.get("seconds")
        )
        assertEquals(
            "30", parse("timer 30 seconds")?.args?.get("seconds")
        )
        assertEquals(
            "7200", parse("2 ghante timer")?.args?.get("seconds")
        )
        assertNull(parse("timer lagao"))
    }

    @Test
    fun `open app and panel routing`() {
        val app = parse("whatsapp kholo")
        assertEquals("open_app", app?.toolName)
        assertEquals("whatsapp", app?.args?.get("app_name"))
        assertEquals(
            "calculator", parse("open calculator")?.args
                ?.get("app_name")
        )
        val panel = parse("wifi panel kholo")
        assertEquals("open_system_panel", panel?.toolName)
        assertEquals("wifi", panel?.args?.get("panel"))
        // Toggle requests are not panel opens.
        // v1.5.20: exact toggle phrasing routes to
        // device_settings (read-before-toggle).
        val wifiOn = parse("wifi on karo")
        assertEquals("device_settings", wifiOn?.toolName)
        assertEquals("wifi", wifiOn?.args?.get("kind"))
        assertEquals("true", wifiOn?.args?.get("enable"))
        assertEquals(
            "alarm_control",
            parse("alarm list dikhao")?.toolName
        )
        assertEquals(
            "notification_control",
            parse("notifications dikhao")?.toolName
        )
    }

    @Test
    fun `conversation falls through to gemini`() {
        assertNull(parse("photosynthesis kya hota hai samjhao"))
        assertNull(parse("mujhe ek kahani sunao"))
        assertNull(parse(""))
        assertNull(parse("a".repeat(120)))
    }

    @Test
    fun `backoff schedule 1 2 4 8 max 4 attempts`() {
        assertEquals(1_000L, BackoffPolicy.delayMs(1, 0.0))
        assertEquals(2_000L, BackoffPolicy.delayMs(2, 0.0))
        assertEquals(4_000L, BackoffPolicy.delayMs(3, 0.0))
        assertEquals(8_000L, BackoffPolicy.delayMs(4, 0.0))
        assertNull(BackoffPolicy.delayMs(5, 0.0))
        assertNull(BackoffPolicy.delayMs(0, 0.0))
    }

    @Test
    fun `backoff jitter bounded plus minus 25 percent`() {
        assertEquals(1_250L, BackoffPolicy.delayMs(1, 1.0))
        assertEquals(750L, BackoffPolicy.delayMs(1, -1.0))
        // Out-of-range jitter is clamped, never explosive.
        assertEquals(1_250L, BackoffPolicy.delayMs(1, 99.0))
        assertEquals(750L, BackoffPolicy.delayMs(1, -99.0))
    }

    @Test
    fun `reconnect decision pauses offline and respects cap`() {
        assertTrue(
            BackoffPolicy.shouldSchedule(
                userWantsSession = true, attemptsSoFar = 0,
                online = true
            )
        )
        // Offline: pause, do not burn attempts.
        assertFalse(
            BackoffPolicy.shouldSchedule(
                userWantsSession = true, attemptsSoFar = 0,
                online = false
            )
        )
        // Manual disconnect: never reconnect.
        assertFalse(
            BackoffPolicy.shouldSchedule(
                userWantsSession = false, attemptsSoFar = 0,
                online = true
            )
        )
        // Attempts exhausted.
        assertFalse(
            BackoffPolicy.shouldSchedule(
                userWantsSession = true, attemptsSoFar = 4,
                online = true
            )
        )
        assertTrue(BackoffPolicy.canRetry(3))
        assertFalse(BackoffPolicy.canRetry(4))
    }
}
