package com.shadow.agent

import com.shadow.agent.camera.CameraFrameLogic
import com.shadow.agent.ui.common.CameraFpsPreference
import com.shadow.agent.ui.nav.NovaNavLogic
import com.shadow.agent.ui.nav.NovaTab
import com.shadow.agent.ui.settings.SettingsCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.5.21 UI cleanup: Home pill/warning, Chat mic, camera FPS. */
class V1521UiCleanlinessTest {

    @Test
    fun `home status pill is Live Ready Listening or Sleeping`() {
        assertEquals(
            "Live Ready",
            NovaNavLogic.homeStatusLabel(
                standby = false,
                micActive = false,
                wakeRunning = false
            )
        )
        assertEquals(
            "Listening",
            NovaNavLogic.homeStatusLabel(
                standby = false,
                micActive = true,
                wakeRunning = false
            )
        )
        assertEquals(
            "Listening",
            NovaNavLogic.homeStatusLabel(
                standby = false,
                micActive = false,
                wakeRunning = true
            )
        )
        // Sleeping wins over listening signals.
        assertEquals(
            "Sleeping",
            NovaNavLogic.homeStatusLabel(
                standby = true,
                micActive = true,
                wakeRunning = true
            )
        )
    }

    @Test
    fun `accessibility warning pill only when off and not dismissed`() {
        assertTrue(
            NovaNavLogic.showAccessibilityWarning(
                accessibilityHealthy = false,
                dismissed = false
            )
        )
        assertFalse(
            NovaNavLogic.showAccessibilityWarning(
                accessibilityHealthy = false,
                dismissed = true
            )
        )
        assertFalse(
            NovaNavLogic.showAccessibilityWarning(
                accessibilityHealthy = true,
                dismissed = false
            )
        )
        assertFalse(
            NovaNavLogic.showAccessibilityWarning(
                accessibilityHealthy = true,
                dismissed = true
            )
        )
    }

    @Test
    fun `chat tab has flat bar with no centre mic`() {
        assertEquals(
            listOf("Home", "Camera", "Brain", "Chat"),
            NovaNavLogic.tabs.map { it.label }
        )
        NovaTab.entries.forEach { tab ->
            assertEquals(
                tab != NovaTab.CHAT,
                NovaNavLogic.micVisible(tab)
            )
        }
        // Legacy Tools route still falls back to Home.
        assertEquals(NovaTab.HOME, NovaTab.fromName("TOOLS"))
    }

    @Test
    fun `camera fps preference snaps to supported options`() {
        assertEquals(
            CameraFrameLogic.FPS_OPTIONS,
            CameraFpsPreference.OPTIONS
        )
        assertEquals(0.5f, CameraFpsPreference.normalize(0.5f))
        assertEquals(0.75f, CameraFpsPreference.normalize(0.7f))
        assertEquals(1.0f, CameraFpsPreference.normalize(0.9f))
        assertEquals(0.5f, CameraFpsPreference.normalize(0.1f))
        assertEquals(1.0f, CameraFpsPreference.normalize(5f))
        assertEquals(
            CameraFpsPreference.DEFAULT_FPS,
            CameraFpsPreference.normalize(Float.NaN)
        )
        CameraFpsPreference.OPTIONS.forEach { option ->
            assertEquals(
                option,
                CameraFrameLogic.clampFps(option)
            )
        }
    }

    @Test
    fun `frame rate section lives in Gemini API and Voice`() {
        assertEquals(
            SettingsCategory.GEMINI_VOICE,
            SettingsCategory.ownerOf("Live Vision Frame Rate")
        )
    }
}
