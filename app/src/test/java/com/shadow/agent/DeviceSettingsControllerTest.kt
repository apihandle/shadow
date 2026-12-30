package com.shadow.agent

import com.shadow.agent.accessibility.RawNode
import com.shadow.agent.device.DeviceHealth
import com.shadow.agent.device.DeviceSettingsController
import com.shadow.agent.device.RingerMode
import com.shadow.agent.device.SettingsCategory
import com.shadow.agent.device.ToggleDecision
import com.shadow.agent.device.VolumeState
import com.shadow.agent.orchestrator.ReceiptStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.5.20 slice A: settings map, read-before-toggle, QS, format. */
class DeviceSettingsControllerTest {

    private fun switchNode(
        id: Int,
        text: String,
        checked: Boolean?,
        enabled: Boolean = true,
        top: Int = id * 100
    ) = RawNode(
        id = id, text = text, isClickable = true,
        isCheckable = true, isChecked = checked,
        isEnabled = enabled,
        boundsLeft = 700, boundsTop = top,
        boundsRight = 900, boundsBottom = top + 80
    )

    @Test
    fun `every category has a target and aliases parse`() {
        for (category in
            DeviceSettingsController.allCategories()) {
            val target =
                DeviceSettingsController.targetFor(category)
            assertTrue(target.action.isNotBlank())
        }
        assertEquals(
            SettingsCategory.WIFI,
            DeviceSettingsController.parseCategory("wi-fi")
        )
        assertEquals(
            SettingsCategory.MOBILE_DATA,
            DeviceSettingsController.parseCategory("data")
        )
        assertEquals(
            SettingsCategory.DISPLAY,
            DeviceSettingsController.parseCategory("roshni")
        )
        assertEquals(
            SettingsCategory.BATTERY_SAVER,
            DeviceSettingsController.parseCategory(
                "battery bachao"
            )
        )
        assertEquals(
            SettingsCategory.ACCESSIBILITY,
            DeviceSettingsController.parseCategory(
                "accessibility"
            )
        )
        assertNull(
            DeviceSettingsController.parseCategory("nonsense")
        )
    }

    @Test
    fun `deep link plan prefers panel then link then root`() {
        val wifi35 = DeviceSettingsController.deepLinkPlan(
            SettingsCategory.WIFI, sdkInt = 35
        )
        assertEquals(
            "android.settings.panel.action.WIFI",
            wifi35.first().action
        )
        assertEquals(
            "android.settings.SETTINGS", wifi35.last().action
        )
        val wifi28 = DeviceSettingsController.deepLinkPlan(
            SettingsCategory.WIFI, sdkInt = 28
        )
        assertEquals(
            "android.settings.WIFI_SETTINGS",
            wifi28.first().action
        )
        // App-scoped category without a package -> app list.
        val noPackage = DeviceSettingsController.deepLinkPlan(
            SettingsCategory.APP_DETAILS, sdkInt = 35
        )
        assertEquals(
            "android.settings.APPLICATION_SETTINGS",
            noPackage.first().action
        )
        val withPackage =
            DeviceSettingsController.deepLinkPlan(
                SettingsCategory.APP_DETAILS, sdkInt = 35,
                packageName = "com.whatsapp"
            )
        assertEquals(
            "package:com.whatsapp", withPackage.first().uri
        )
    }

    @Test
    fun `read before toggle already state means no tap`() {
        val nodes = listOf(switchNode(1, "Wi-Fi", checked = true))
        val already = DeviceSettingsController.togglePlan(
            nodes, "wifi", desiredState = true
        )
        assertEquals(
            ToggleDecision.ALREADY_IN_DESIRED_STATE,
            already.decision
        )
        assertEquals(
            ReceiptStatus.ALREADY_IN_DESIRED_STATE,
            already.receiptStatusOrNull()
        )
        val tap = DeviceSettingsController.togglePlan(
            nodes, "wifi", desiredState = false
        )
        assertEquals(ToggleDecision.TAP_TO_CHANGE, tap.decision)
        assertEquals(true, tap.currentState)
    }

    @Test
    fun `unknown state observes instead of blind tapping`() {
        val nodes = listOf(
            switchNode(1, "Battery Saver", checked = null)
        )
        val plan = DeviceSettingsController.togglePlan(
            nodes, "battery_saver", desiredState = true
        )
        assertEquals(
            ToggleDecision.STATE_UNKNOWN_OBSERVE, plan.decision
        )
        val blind = DeviceSettingsController.togglePlan(
            nodes, "battery_saver", desiredState = true,
            allowBlindTap = true
        )
        assertEquals(
            ToggleDecision.TAP_TO_CHANGE, blind.decision
        )
    }

    @Test
    fun `toggle not found and disabled are honest`() {
        val missing = DeviceSettingsController.togglePlan(
            emptyList(), "bluetooth", desiredState = true
        )
        assertEquals(
            ToggleDecision.NOT_FOUND_SEARCH, missing.decision
        )
        val disabled = DeviceSettingsController.togglePlan(
            listOf(
                switchNode(
                    1, "Bluetooth", checked = false,
                    enabled = false
                )
            ),
            "bluetooth", desiredState = true
        )
        assertEquals(
            ToggleDecision.BLOCKED_DISABLED, disabled.decision
        )
        // Long description rows never match as the switch.
        val description = DeviceSettingsController.togglePlan(
            listOf(
                switchNode(
                    1,
                    "Battery Saver turns off background " +
                        "activity to save power",
                    checked = false
                )
            ),
            "battery_saver", desiredState = true
        )
        assertEquals(
            ToggleDecision.NOT_FOUND_SEARCH,
            description.decision
        )
    }

    @Test
    fun `sibling label and switch row is found`() {
        val label = RawNode(
            id = 1, text = "Do Not Disturb",
            boundsLeft = 0, boundsTop = 100,
            boundsRight = 400, boundsBottom = 180
        )
        val switch = switchNode(2, "", checked = false, top = 110)
        val plan = DeviceSettingsController.togglePlan(
            listOf(label, switch), "dnd", desiredState = true
        )
        assertEquals(ToggleDecision.TAP_TO_CHANGE, plan.decision)
        assertEquals(2, plan.node?.id)
        assertEquals(false, plan.currentState)
    }

    @Test
    fun `verify toggle only succeeds on read back state`() {
        val on = listOf(switchNode(1, "Wi-Fi", checked = true))
        assertEquals(
            ReceiptStatus.VERIFIED_SUCCESS,
            DeviceSettingsController.verifyToggle(
                on, "wifi", desiredState = true
            )
        )
        assertEquals(
            ReceiptStatus.FAILED_NO_EFFECT,
            DeviceSettingsController.verifyToggle(
                on, "wifi", desiredState = false
            )
        )
        assertEquals(
            ReceiptStatus.FAILED_NO_EFFECT,
            DeviceSettingsController.verifyToggle(
                emptyList(), "wifi", desiredState = true
            )
        )
    }

    @Test
    fun `oem search plan searches then read before toggle`() {
        val plan = DeviceSettingsController.oemSearchPlan(
            SettingsCategory.HOTSPOT, manufacturer = "infinix"
        )
        assertEquals("open_settings", plan.first().toolHint)
        assertTrue(plan.any { it.query == "Hotspot" })
        assertTrue(
            plan.any { it.instruction.contains("read-before") }
        )
        // At most three search terms are tried.
        assertTrue(
            plan.count { it.toolHint == "type_and_submit" } <= 3
        )
    }

    @Test
    fun `qs tile plan reads first and closes shade by sdk`() {
        val plan35 = DeviceSettingsController.qsTilePlan(
            "wifi", desiredState = true, sdkInt = 35
        )
        assertEquals("global_action", plan35.first().toolHint)
        assertTrue(
            plan35.any {
                it.instruction.contains(
                    "ALREADY_IN_DESIRED_STATE"
                )
            }
        )
        assertEquals(
            "dismiss_notifications",
            plan35.last().args["action"]
        )
        val plan30 = DeviceSettingsController.qsTilePlan(
            "wifi", desiredState = true, sdkInt = 30
        )
        assertEquals("back", plan30.last().args["action"])
    }

    @Test
    fun `volume plan and formatting`() {
        val plan = DeviceSettingsController.volumePlan(
            "music", targetPercent = 50,
            currentIndex = 5, maxIndex = 10
        )
        assertEquals(5, plan.targetIndex)
        assertTrue(plan.alreadyInDesiredState)
        val louder = DeviceSettingsController.volumePlan(
            "music", targetPercent = 100,
            currentIndex = 5, maxIndex = 10
        )
        assertFalse(louder.alreadyInDesiredState)
        assertEquals(10, louder.targetIndex)

        val text = DeviceSettingsController.formatVolume(
            listOf(
                VolumeState("music", 5, 10),
                VolumeState("ring", 0, 7)
            ),
            RingerMode.VIBRATE
        )
        assertTrue(text.contains("music 50% (5/10)"))
        assertTrue(text.contains("ringer vibrate"))
        assertEquals(
            RingerMode.SILENT, RingerMode.parse("mute")
        )
        assertEquals(
            RingerMode.VIBRATE,
            RingerMode.fromAudioManagerValue(1)
        )
    }

    @Test
    fun `brightness plan tolerance auto and permission`() {
        val plan = DeviceSettingsController.brightnessPlan(
            targetPercent = 50, currentRaw = 128,
            autoModeOn = false, canWriteSettings = true
        )
        assertTrue(plan.alreadyInDesiredState)
        val auto = DeviceSettingsController.brightnessPlan(
            targetPercent = 50, currentRaw = 128,
            autoModeOn = true, canWriteSettings = false
        )
        assertFalse(auto.alreadyInDesiredState)
        assertTrue(auto.needsWriteSettingsPermission)
        // 0% never blacks the screen out.
        val zero = DeviceSettingsController.brightnessPlan(
            targetPercent = 0, currentRaw = 200,
            autoModeOn = false, canWriteSettings = true
        )
        assertEquals(5, zero.targetRaw)
        assertTrue(
            DeviceSettingsController
                .formatBrightness(255, autoModeOn = true)
                .contains("100% (auto)")
        )
    }

    @Test
    fun `health formatting is honest about unknowns`() {
        val text = DeviceSettingsController.formatHealth(
            DeviceHealth(
                batteryPercent = 12, charging = false,
                batteryHealth = "good", temperatureC = 46.0f,
                storageFreeBytes = 5L * 1024 * 1024 * 1024,
                storageTotalBytes = 64L * 1024 * 1024 * 1024
            )
        )
        assertTrue(text.contains("Battery 12%"))
        assertTrue(text.contains("Battery low (12%)"))
        assertTrue(text.contains("(hot)"))
        assertTrue(text.contains("5.0 GB of 64.0 GB"))

        val unknown = DeviceSettingsController.formatHealth(
            DeviceHealth(batteryPercent = null, charging = false)
        )
        assertEquals("Battery unknown", unknown)
        assertEquals(
            "unknown",
            DeviceSettingsController.formatBytes(null)
        )
    }
}
