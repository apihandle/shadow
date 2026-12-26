package com.shadow.agent

import com.shadow.agent.ui.theme.AppearanceMode
import com.shadow.agent.ui.theme.ThemeLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.4.0 appearance persistence: Light default, Dark opt-in. */
class ThemeLogicTest {

    @Test
    fun `default appearance is light`() {
        assertEquals(AppearanceMode.LIGHT, ThemeLogic.DEFAULT)
    }

    @Test
    fun `encode uses stable persisted names`() {
        assertEquals("LIGHT", ThemeLogic.encode(AppearanceMode.LIGHT))
        assertEquals("DARK", ThemeLogic.encode(AppearanceMode.DARK))
    }

    @Test
    fun `encode decode round trips both modes`() {
        AppearanceMode.entries.forEach { mode ->
            assertEquals(mode, ThemeLogic.decode(ThemeLogic.encode(mode)))
        }
    }

    @Test
    fun `missing or blank value falls back to light`() {
        assertEquals(AppearanceMode.LIGHT, ThemeLogic.decode(null))
        assertEquals(AppearanceMode.LIGHT, ThemeLogic.decode(""))
        assertEquals(AppearanceMode.LIGHT, ThemeLogic.decode("   "))
    }

    @Test
    fun `unknown value falls back to light`() {
        assertEquals(AppearanceMode.LIGHT, ThemeLogic.decode("SYSTEM"))
        assertEquals(AppearanceMode.LIGHT, ThemeLogic.decode("sepia"))
    }

    @Test
    fun `decode tolerates case and surrounding whitespace`() {
        assertEquals(AppearanceMode.DARK, ThemeLogic.decode("dark"))
        assertEquals(AppearanceMode.DARK, ThemeLogic.decode(" Dark "))
        assertEquals(AppearanceMode.LIGHT, ThemeLogic.decode("light"))
    }

    @Test
    fun `isDark only for dark mode`() {
        assertTrue(ThemeLogic.isDark(AppearanceMode.DARK))
        assertFalse(ThemeLogic.isDark(AppearanceMode.LIGHT))
    }
}
