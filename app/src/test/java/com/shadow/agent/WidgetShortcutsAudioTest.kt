package com.shadow.agent

import com.shadow.agent.live.NovaAudioRouteLogic
import com.shadow.agent.shortcuts.NovaShortcuts
import com.shadow.agent.widget.NovaWidgetLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.5.5: Glance widget, shortcuts, Bluetooth audio routing. */
class WidgetShortcutsAudioTest {

    // ---- NovaAudioRouter branching ----

    @Test
    fun `api31 ble headset with permission uses communication device`() {
        assertEquals(
            NovaAudioRouteLogic.Route.COMMUNICATION_DEVICE,
            NovaAudioRouteLogic.decide(
                sdkInt = 31,
                bluetoothConnectGranted = true,
                availableTypes = setOf(
                    NovaAudioRouteLogic.TYPE_BLE_HEADSET
                )
            )
        )
        assertEquals(
            NovaAudioRouteLogic.Route.COMMUNICATION_DEVICE,
            NovaAudioRouteLogic.decide(
                sdkInt = 35,
                bluetoothConnectGranted = true,
                availableTypes = setOf(
                    NovaAudioRouteLogic.TYPE_BLUETOOTH_SCO
                )
            )
        )
    }

    @Test
    fun `missing bluetooth connect falls back to phone on api31 plus`() {
        assertEquals(
            NovaAudioRouteLogic.Route.PHONE,
            NovaAudioRouteLogic.decide(
                sdkInt = 31,
                bluetoothConnectGranted = false,
                availableTypes = setOf(
                    NovaAudioRouteLogic.TYPE_BLE_HEADSET,
                    NovaAudioRouteLogic.TYPE_BLUETOOTH_SCO
                )
            )
        )
    }

    @Test
    fun `api26 to 30 uses sco and ignores connect permission`() {
        for (sdk in listOf(26, 28, 30)) {
            assertEquals(
                NovaAudioRouteLogic.Route.SCO,
                NovaAudioRouteLogic.decide(
                    sdkInt = sdk,
                    bluetoothConnectGranted = false,
                    availableTypes = setOf(
                        NovaAudioRouteLogic.TYPE_BLUETOOTH_SCO
                    )
                )
            )
        }
    }

    @Test
    fun `no headset always phone`() {
        for (sdk in listOf(26, 31, 35)) {
            assertEquals(
                NovaAudioRouteLogic.Route.PHONE,
                NovaAudioRouteLogic.decide(
                    sdkInt = sdk,
                    bluetoothConnectGranted = true,
                    availableTypes = emptySet()
                )
            )
        }
    }

    @Test
    fun `ble preferred over sco`() {
        assertEquals(
            NovaAudioRouteLogic.TYPE_BLE_HEADSET,
            NovaAudioRouteLogic.preferredType(
                setOf(
                    NovaAudioRouteLogic.TYPE_BLUETOOTH_SCO,
                    NovaAudioRouteLogic.TYPE_BLE_HEADSET
                )
            )
        )
        assertNull(NovaAudioRouteLogic.preferredType(emptySet()))
    }

    @Test
    fun `teardown guard is idempotent`() {
        val guard = NovaAudioRouteLogic.SessionGuard()
        assertFalse(guard.end()) // stop before start: no-op
        assertTrue(guard.begin())
        assertFalse(guard.begin()) // double start: no-op
        assertTrue(guard.isActive)
        assertTrue(guard.end()) // first teardown runs
        assertFalse(guard.end()) // repeat teardown: no-op
        assertFalse(guard.isActive)
        // A later session can begin again (reconnect).
        assertTrue(guard.begin())
        assertTrue(guard.end())
    }

    // ---- Dynamic shortcuts ----

    @Test
    fun `dynamic shortcuts bounded to four with stable ids`() {
        val specs = NovaShortcuts.dynamicSpecs()
        assertTrue(specs.size <= NovaShortcuts.MAX_DYNAMIC_SHORTCUTS)
        assertEquals(4, specs.size)
        assertEquals(
            listOf(
                "nova_talk", "nova_study",
                "nova_morning_brief", "nova_quick_ask"
            ),
            specs.map { it.id }
        )
        assertEquals(specs.size, specs.map { it.id }.toSet().size)
        assertEquals(
            listOf(
                NovaWidgetLogic.Action.TALK,
                NovaWidgetLogic.Action.STUDY,
                NovaWidgetLogic.Action.ROUTINE,
                NovaWidgetLogic.Action.QUICK_ASK
            ),
            specs.map { it.action }
        )
        assertEquals("Morning Brief", specs[2].routine)
    }

    @Test
    fun `pinned routine id is stable and sanitised`() {
        assertEquals(
            "nova_routine_morning_brief",
            NovaShortcuts.pinnedIdForRoutine("Morning Brief")
        )
        assertEquals(
            "nova_routine_study_time",
            NovaShortcuts.pinnedIdForRoutine("  Study-Time! ")
        )
        assertEquals(
            "nova_routine_routine",
            NovaShortcuts.pinnedIdForRoutine("!!!")
        )
        val spec = NovaShortcuts.pinnedSpec("Gym Mode")
        assertEquals(NovaWidgetLogic.Action.ROUTINE, spec.action)
        assertEquals("Gym Mode", spec.routine)
    }

    // ---- Widget ActionParameters routing ----

    @Test
    fun `widget action ids round trip and default to talk`() {
        for (action in NovaWidgetLogic.Action.entries) {
            assertEquals(
                action,
                NovaWidgetLogic.Action.fromId(action.id)
            )
        }
        assertEquals(
            NovaWidgetLogic.Action.TALK,
            NovaWidgetLogic.Action.fromId(null)
        )
        assertEquals(
            NovaWidgetLogic.Action.TALK,
            NovaWidgetLogic.Action.fromId("bogus")
        )
        assertEquals("nova_action", NovaWidgetLogic.EXTRA_ACTION)
        assertEquals("nova_routine", NovaWidgetLogic.EXTRA_ROUTINE)
    }

    @Test
    fun `widget sizes compact hides routine full shows it`() {
        assertFalse(
            NovaWidgetLogic.showsRoutine(
                NovaWidgetLogic.COMPACT_WIDTH_DP
            )
        )
        assertTrue(
            NovaWidgetLogic.showsRoutine(
                NovaWidgetLogic.FULL_WIDTH_DP
            )
        )
    }

    @Test
    fun `top routine prefers first custom else morning brief`() {
        assertEquals(
            "Morning Brief",
            NovaWidgetLogic.topRoutineName(emptyList())
        )
        assertEquals(
            "Gym Mode",
            NovaWidgetLogic.topRoutineName(
                listOf("", "Gym Mode", "Study Time")
            )
        )
    }
}
