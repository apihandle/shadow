package com.shadow.agent

import com.shadow.agent.core.PermissionBadge
import com.shadow.agent.core.PermissionKind
import com.shadow.agent.core.PermissionLogic
import com.shadow.agent.core.RuntimePermissionAction
import com.shadow.agent.core.ScreenControlGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Permission checklist state machine: badges, gating, guard. */
class PermissionOnboardingTest {

    private fun grants(
        mic: Boolean = false,
        notif: Boolean = false,
        overlay: Boolean = false,
        accessibility: Boolean = false,
        write: Boolean = false,
        dnd: Boolean = false
    ) = mapOf(
        PermissionKind.MICROPHONE to mic,
        PermissionKind.NOTIFICATIONS to notif,
        PermissionKind.OVERLAY to overlay,
        PermissionKind.ACCESSIBILITY to accessibility,
        PermissionKind.WRITE_SETTINGS to write,
        PermissionKind.DND_POLICY to dnd
    )

    @Test
    fun `nothing granted on api 35 - required badges and order`() {
        // v1.5.26 minimal upfront: only mic, notifications,
        // accessibility are checklist rows at all.
        val state = PermissionLogic.evaluate(35, grants())
        assertFalse(state.requiredComplete)
        assertEquals(0, state.requiredGrantedCount)
        assertEquals(3, state.requiredTotal)
        assertEquals(
            PermissionLogic.UPFRONT_KINDS,
            state.rows.map { it.kind }
        )
        assertEquals(PermissionKind.MICROPHONE, state.nextMissing)
        assertEquals(
            PermissionBadge.REQUIRED,
            state.row(PermissionKind.ACCESSIBILITY).badge
        )
        assertFalse(
            state.rows.any {
                it.kind == PermissionKind.WRITE_SETTINGS ||
                    it.kind == PermissionKind.DND_POLICY ||
                    it.kind == PermissionKind.OVERLAY ||
                    it.kind == PermissionKind.CONTACTS ||
                    it.kind == PermissionKind.CALL_LOG
            }
        )
    }

    @Test
    fun `nextMissing walks required rows in display order`() {
        var state = PermissionLogic.evaluate(35, grants(mic = true))
        assertEquals(PermissionKind.NOTIFICATIONS, state.nextMissing)
        state = PermissionLogic.evaluate(
            35, grants(mic = true, notif = true)
        )
        // Overlay is on-demand (v1.5.26), never nextMissing.
        assertEquals(PermissionKind.ACCESSIBILITY, state.nextMissing)
        state = PermissionLogic.evaluate(
            35, grants(mic = true, notif = true, overlay = true)
        )
        assertEquals(PermissionKind.ACCESSIBILITY, state.nextMissing)
        assertFalse(state.requiredComplete)
    }

    @Test
    fun `on-demand grants never block completion`() {
        // Overlay/write/DND/contacts/call-log denied must not
        // keep the upfront checklist incomplete (v1.5.26).
        val state = PermissionLogic.evaluate(
            35,
            grants(
                mic = true, notif = true,
                overlay = false, accessibility = true,
                write = false, dnd = false
            )
        )
        assertTrue(state.requiredComplete)
        assertNull(state.nextMissing)
        assertEquals(3, state.requiredGrantedCount)
        assertEquals(3, state.rows.size)
    }

    @Test
    fun `notifications required only from api 33`() {
        // API 32: no runtime dialog, auto-granted and N/A even
        // when the grant map says false.
        val old = PermissionLogic.evaluate(
            32,
            grants(mic = true, overlay = true, accessibility = true)
        )
        val oldRow = old.row(PermissionKind.NOTIFICATIONS)
        assertTrue(oldRow.granted)
        assertFalse(oldRow.applicable)
        assertEquals(PermissionBadge.GRANTED, oldRow.badge)
        assertTrue(old.requiredComplete)

        // API 33: runtime permission, missing means Required.
        val new = PermissionLogic.evaluate(
            33,
            grants(mic = true, overlay = true, accessibility = true)
        )
        val newRow = new.row(PermissionKind.NOTIFICATIONS)
        assertFalse(newRow.granted)
        assertTrue(newRow.applicable)
        assertEquals(PermissionBadge.REQUIRED, newRow.badge)
        assertEquals(PermissionKind.NOTIFICATIONS, new.nextMissing)
        assertFalse(new.requiredComplete)
    }

    @Test
    fun `missing map entries count as not granted`() {
        val state = PermissionLogic.evaluate(35, emptyMap())
        assertFalse(state.requiredComplete)
        assertEquals(PermissionKind.MICROPHONE, state.nextMissing)
    }

    @Test
    fun `checklist gate - first open until granted or continued`() {
        // Existing onboarding not done: onboarding flow goes first.
        assertFalse(
            PermissionLogic.shouldShowChecklist(
                onboardingCompleted = false,
                checklistAcknowledged = false,
                requiredComplete = false
            )
        )
        // First open after onboarding, required missing: show.
        assertTrue(
            PermissionLogic.shouldShowChecklist(
                onboardingCompleted = true,
                checklistAcknowledged = false,
                requiredComplete = false
            )
        )
        // Explicit continue stops the gate.
        assertFalse(
            PermissionLogic.shouldShowChecklist(
                onboardingCompleted = true,
                checklistAcknowledged = true,
                requiredComplete = false
            )
        )
        // All required granted: nothing to show.
        assertFalse(
            PermissionLogic.shouldShowChecklist(
                onboardingCompleted = true,
                checklistAcknowledged = false,
                requiredComplete = true
            )
        )
    }

    @Test
    fun `runtime action - request, rationale, permanent denial`() {
        // Never asked: rationale is false but dialog must show.
        assertEquals(
            RuntimePermissionAction.REQUEST,
            PermissionLogic.runtimeAction(
                granted = false,
                hasRequested = false,
                shouldShowRationale = false
            )
        )
        // Denied once, rationale true: ask again.
        assertEquals(
            RuntimePermissionAction.REQUEST,
            PermissionLogic.runtimeAction(
                granted = false,
                hasRequested = true,
                shouldShowRationale = true
            )
        )
        // Permanently denied: only App Settings can fix it.
        assertEquals(
            RuntimePermissionAction.OPEN_APP_SETTINGS,
            PermissionLogic.runtimeAction(
                granted = false,
                hasRequested = true,
                shouldShowRationale = false
            )
        )
        assertEquals(
            RuntimePermissionAction.GRANTED,
            PermissionLogic.runtimeAction(
                granted = true,
                hasRequested = true,
                shouldShowRationale = false
            )
        )
    }

    @Test
    fun `screen control guard follows accessibility`() {
        assertEquals(
            ScreenControlGuard.ALLOW,
            PermissionLogic.screenControlGuard(
                accessibilityEnabled = true
            )
        )
        assertEquals(
            ScreenControlGuard.BLOCKED_ACCESSIBILITY_OFF,
            PermissionLogic.screenControlGuard(
                accessibilityEnabled = false
            )
        )
    }
}
