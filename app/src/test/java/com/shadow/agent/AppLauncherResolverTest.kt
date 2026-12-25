package com.shadow.agent

import com.shadow.agent.accessibility.AppLauncherResolver
import com.shadow.agent.accessibility.LaunchableApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppLauncherResolverTest {

    private val installedApps = listOf(
        LaunchableApp("YouTube", "com.google.android.youtube", ".Main"),
        LaunchableApp("Settings", "com.android.settings", ".Main"),
        LaunchableApp("WhatsApp", "com.whatsapp", ".Main"),
        LaunchableApp("Camera", "com.android.camera", ".Main"),
        LaunchableApp("Calculator", "com.android.calculator", ".Main"),
        LaunchableApp("Clock", "com.android.deskclock", ".Main"),
        LaunchableApp("Photos", "com.google.android.apps.photos", ".Main"),
        LaunchableApp("Chrome", "com.android.chrome", ".Main"),
        LaunchableApp("Instagram", "com.instagram.android", ".Main"),
        LaunchableApp("Phone", "com.android.dialer", ".Main")
    )

    private fun match(spoken: String): String? =
        AppLauncherResolver.matchApp(spoken, installedApps)?.label

    @Test
    fun `exact english names match`() {
        assertEquals("YouTube", match("youtube"))
        assertEquals("Settings", match("Settings"))
        assertEquals("Camera", match("camera"))
        assertEquals("Chrome", match("chrome"))
    }

    @Test
    fun `spoken spacing variants match`() {
        assertEquals("YouTube", match("you tube"))
        assertEquals("WhatsApp", match("whats app"))
        assertEquals("WhatsApp", match("whatsapp"))
    }

    @Test
    fun `hinglish aliases match`() {
        assertEquals("Settings", match("setings"))
        assertEquals("Camera", match("kamera"))
        assertEquals("Calculator", match("hisab"))
        assertEquals("Clock", match("ghadi"))
        assertEquals("Photos", match("tasveer"))
        assertEquals("Chrome", match("browser"))
        assertEquals("Instagram", match("insta"))
    }

    @Test
    fun `fuzzy mishearings match within threshold`() {
        assertEquals("Settings", match("setting"))
        assertEquals("Calculator", match("calculater"))
        assertEquals("YouTube", match("youtub"))
    }

    @Test
    fun `unrelated names return null`() {
        assertNull(match("zzqqxx"))
        assertNull(match(""))
        assertNull(match("   "))
    }

    @Test
    fun `empty app list returns null`() {
        assertNull(AppLauncherResolver.matchApp("youtube", emptyList()))
    }

    @Test
    fun `levenshtein distance is correct`() {
        assertEquals(0, AppLauncherResolver.levenshtein("abc", "abc"))
        assertEquals(1, AppLauncherResolver.levenshtein("abc", "abd"))
        assertEquals(3, AppLauncherResolver.levenshtein("", "abc"))
        assertEquals(3, AppLauncherResolver.levenshtein("kitten", "sitting"))
    }

    @Test
    fun `normalization strips punctuation and case`() {
        assertEquals(
            "you tube",
            AppLauncherResolver.normalize("  You-Tube! ")
        )
    }
}
