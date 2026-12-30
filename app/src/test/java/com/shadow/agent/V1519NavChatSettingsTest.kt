package com.shadow.agent

import com.shadow.agent.camera.CameraFrameLogic
import com.shadow.agent.ui.chat.ChatLogic
import com.shadow.agent.ui.nav.NovaNavLogic
import com.shadow.agent.ui.nav.NovaTab
import com.shadow.agent.ui.settings.LockUiLogic
import com.shadow.agent.ui.settings.SettingsCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.5.19: bottom nav, camera frame config, chat, settings hub. */
class V1519NavChatSettingsTest {

    // ---- Bottom nav state ----

    @Test
    fun `bottom nav is exactly Home Camera Brain Chat`() {
        assertEquals(
            listOf("Home", "Camera", "Brain", "Chat"),
            NovaNavLogic.tabs.map { it.label }
        )
    }

    @Test
    fun `legacy tab names fall back to Home`() {
        assertEquals(NovaTab.HOME, NovaTab.fromName("HISTORY"))
        assertEquals(NovaTab.HOME, NovaTab.fromName("TOOLS"))
        assertEquals(NovaTab.HOME, NovaTab.fromName("SETTINGS"))
        assertEquals(NovaTab.HOME, NovaTab.fromName(null))
        assertEquals(NovaTab.CAMERA, NovaTab.fromName("camera"))
        assertEquals(NovaTab.BRAIN, NovaTab.fromName(" BRAIN "))
        assertEquals(NovaTab.CHAT, NovaTab.fromName("Chat"))
    }

    @Test
    fun `quick input only on Home without Tools overlay`() {
        assertTrue(NovaNavLogic.showHomeInput(NovaTab.HOME, false))
        assertFalse(NovaNavLogic.showHomeInput(NovaTab.HOME, true))
        assertFalse(NovaNavLogic.showHomeInput(NovaTab.CHAT, false))
        assertFalse(NovaNavLogic.showHomeInput(NovaTab.CAMERA, false))
        assertFalse(NovaNavLogic.showHomeInput(NovaTab.BRAIN, false))
        NovaTab.entries.forEach { tab ->
            assertFalse(NovaNavLogic.toolsOpenAfterSelect(tab))
            assertTrue(NovaNavLogic.micVisible(tab))
        }
    }

    // ---- Camera frame config ----

    @Test
    fun `frame config caps at 720px and 60 percent jpeg`() {
        assertEquals(720, CameraFrameLogic.MAX_DIMENSION_PX)
        assertEquals(60, CameraFrameLogic.JPEG_QUALITY)
    }

    @Test
    fun `fps clamps to half to one and interval matches`() {
        assertEquals(0.5f, CameraFrameLogic.clampFps(0.1f))
        assertEquals(1.0f, CameraFrameLogic.clampFps(5f))
        assertEquals(0.5f, CameraFrameLogic.clampFps(Float.NaN))
        assertEquals(2000L, CameraFrameLogic.intervalMs(0.5f))
        assertEquals(1000L, CameraFrameLogic.intervalMs(1.0f))
        assertEquals(1333L, CameraFrameLogic.intervalMs(0.75f))
        assertTrue(
            CameraFrameLogic.FPS_OPTIONS.all {
                it in CameraFrameLogic.MIN_FPS..
                    CameraFrameLogic.MAX_FPS
            }
        )
    }

    @Test
    fun `frames send only streaming unfrozen after interval`() {
        assertTrue(
            CameraFrameLogic.shouldSendFrame(
                nowMs = 0, lastSentMs = -1, fps = 1f,
                streaming = true, frozen = false
            )
        )
        assertFalse(
            CameraFrameLogic.shouldSendFrame(
                nowMs = 999, lastSentMs = 0, fps = 1f,
                streaming = true, frozen = false
            )
        )
        assertTrue(
            CameraFrameLogic.shouldSendFrame(
                nowMs = 1000, lastSentMs = 0, fps = 1f,
                streaming = true, frozen = false
            )
        )
        assertFalse(
            CameraFrameLogic.shouldSendFrame(
                nowMs = 5000, lastSentMs = 0, fps = 1f,
                streaming = false, frozen = false
            )
        )
        assertFalse(
            CameraFrameLogic.shouldSendFrame(
                nowMs = 5000, lastSentMs = 0, fps = 1f,
                streaming = true, frozen = true
            )
        )
    }

    @Test
    fun `lens toggles and flash needs a flash unit`() {
        assertEquals(
            CameraFrameLogic.Lens.FRONT,
            CameraFrameLogic.toggled(CameraFrameLogic.Lens.BACK)
        )
        assertEquals(
            CameraFrameLogic.Lens.BACK,
            CameraFrameLogic.toggled(CameraFrameLogic.Lens.FRONT)
        )
        assertTrue(CameraFrameLogic.flashEffective(true, true))
        assertFalse(CameraFrameLogic.flashEffective(true, false))
        assertFalse(CameraFrameLogic.flashEffective(false, true))
    }

    // ---- Chat attachment types ----

    @Test
    fun `attachment classification covers picker types`() {
        assertEquals(
            ChatLogic.AttachmentKind.IMAGE,
            ChatLogic.classify("image/jpeg", "a.jpg")
        )
        assertEquals(
            ChatLogic.AttachmentKind.PDF,
            ChatLogic.classify("application/pdf", "a.pdf")
        )
        assertEquals(
            ChatLogic.AttachmentKind.TEXT,
            ChatLogic.classify("text/plain", "a.txt")
        )
        assertEquals(
            ChatLogic.AttachmentKind.CSV,
            ChatLogic.classify(null, "marks.csv")
        )
        assertEquals(
            ChatLogic.AttachmentKind.DOCX,
            ChatLogic.classify(
                "application/vnd.openxmlformats-officedocument" +
                    ".wordprocessingml.document",
                "notes.docx"
            )
        )
        assertEquals(
            ChatLogic.AttachmentKind.AUDIO,
            ChatLogic.classify("audio/mpeg", "voice.mp3")
        )
        assertEquals(
            ChatLogic.AttachmentKind.UNSUPPORTED,
            ChatLogic.classify("application/zip", "a.zip")
        )
        // Extension rescues a missing/generic mime type.
        assertEquals(
            ChatLogic.AttachmentKind.PDF,
            ChatLogic.classify("application/octet-stream", "a.PDF")
        )
    }

    @Test
    fun `attachment size caps are enforced`() {
        assertNull(ChatLogic.sizeError(1024, 0))
        assertTrue(
            ChatLogic.sizeError(
                ChatLogic.MAX_ATTACHMENT_BYTES + 1, 0
            ) != null
        )
        assertTrue(
            ChatLogic.sizeError(
                1024, ChatLogic.MAX_TOTAL_ATTACHMENT_BYTES
            ) != null
        )
        assertTrue(ChatLogic.sizeError(0, 0) != null)
    }

    @Test
    fun `request json carries history text and inline data`() {
        val json = ChatLogic.buildRequestJson(
            history = listOf(ChatLogic.Turn(true, "hi")),
            parts = listOf(
                ChatLogic.Part.Inline(
                    "image/jpeg", byteArrayOf(1, 2, 3)
                ),
                ChatLogic.Part.Text("ye kya hai?")
            )
        )
        assertTrue(json.contains("\"role\":\"user\""))
        assertTrue(json.contains("\"inlineData\""))
        assertTrue(json.contains("\"mimeType\":\"image/jpeg\""))
        assertTrue(json.contains("ye kya hai?"))
    }

    @Test
    fun `sse delta parsing reads candidate text only`() {
        val line = "data: {\"candidates\":[{\"content\":" +
            "{\"parts\":[{\"text\":\"Namaste\"}]}}]}"
        assertEquals("Namaste", ChatLogic.parseSseDataLine(line))
        assertNull(ChatLogic.parseSseDataLine("data: [DONE]"))
        assertNull(ChatLogic.parseSseDataLine(": keep-alive"))
        assertNull(ChatLogic.parseSseDataLine("data: not-json"))
    }

    @Test
    fun `docx xml becomes plain text with paragraphs`() {
        val xml = "<w:document><w:body>" +
            "<w:p><w:r><w:t>Ram &amp; Shyam</w:t></w:r></w:p>" +
            "<w:p><w:r><w:t>Doosri line</w:t></w:r></w:p>" +
            "</w:body></w:document>"
        assertEquals(
            "Ram & Shyam\nDoosri line",
            ChatLogic.docxXmlToText(xml)
        )
    }

    @Test
    fun `markdown parses code heading bullets paragraphs`() {
        val blocks = ChatLogic.parseMarkdown(
            "# Title\n\nHello **dost**\n\n- ek\n- do\n\n" +
                "```kotlin\nval x = 1\n```"
        )
        assertEquals(5, blocks.size)
        assertTrue(blocks[0] is ChatLogic.MarkdownBlock.Heading)
        assertTrue(blocks[1] is ChatLogic.MarkdownBlock.Paragraph)
        assertTrue(blocks[2] is ChatLogic.MarkdownBlock.Bullet)
        val code = blocks[4] as ChatLogic.MarkdownBlock.Code
        assertEquals("kotlin", code.language)
        assertEquals("val x = 1", code.code)
    }

    // ---- Settings categories ----

    @Test
    fun `settings hub has exactly seven categories`() {
        assertEquals(
            listOf(
                "Gemini API & Voice",
                "Wake Word & Audio",
                "Phone Lock & Security",
                "Accessibility & System Health",
                "Nova Brain & Memory",
                "Appearance & Controls",
                "Admin Sync, Updates & About"
            ),
            SettingsCategory.entries.map { it.title }
        )
    }

    @Test
    fun `every existing section maps to exactly one category`() {
        val existing = listOf(
            "Appearance & Accessibility", "Study Profile",
            "Gemini API Key", "Privacy & Security", "Live Model",
            "Voice Preset", "Permissions", "Voice & Launch",
            "SafetyGate", "App Updates", "Focus Insights",
            "Study Focus DND", "Data & Backup",
            "Language & Voice", "Diagnostics", "Cursor Style"
        )
        existing.forEach { section ->
            val owners = SettingsCategory.entries.filter {
                section in it.sections
            }
            assertEquals("$section owners", 1, owners.size)
        }
        assertEquals(
            SettingsCategory.GEMINI_VOICE,
            SettingsCategory.ownerOf("Gemini API Key")
        )
        assertEquals(
            SettingsCategory.LOCK_SECURITY,
            SettingsCategory.ownerOf("Phone Lock")
        )
        assertEquals(
            SettingsCategory.BRAIN_MEMORY,
            SettingsCategory.ownerOf("Nova Brain")
        )
        assertEquals(
            SettingsCategory.ADMIN_UPDATES_ABOUT,
            SettingsCategory.ownerOf("About")
        )
        assertEquals(
            SettingsCategory.ADMIN_UPDATES_ABOUT,
            SettingsCategory.ownerOf("Admin Sync")
        )
        assertEquals(
            SettingsCategory.ACCESSIBILITY_HEALTH,
            SettingsCategory.ownerOf("System Health")
        )
        assertNull(SettingsCategory.ownerOf("No Such Section"))
        // No section is listed twice across the hub.
        val all = SettingsCategory.entries.flatMap { it.sections }
        assertEquals(all.size, all.distinct().size)
    }

    @Test
    fun `lock ui validation rejects weak pin and pattern`() {
        assertNull(LockUiLogic.pinError("1234", "1234"))
        assertTrue(LockUiLogic.pinError("123", "123") != null)
        assertTrue(LockUiLogic.pinError("123456789", "123456789") != null)
        assertTrue(LockUiLogic.pinError("12a4", "12a4") != null)
        assertTrue(LockUiLogic.pinError("1234", "4321") != null)
        assertNull(LockUiLogic.patternError(listOf(0, 1, 2, 5)))
        assertTrue(LockUiLogic.patternError(listOf(0, 1, 2)) != null)
        assertTrue(
            LockUiLogic.patternError(listOf(0, 1, 2, 2)) != null
        )
        assertEquals(
            listOf(0, 1),
            LockUiLogic.patternAfterTap(listOf(0, 1), 1)
        )
        assertEquals(
            listOf(0, 1, 4),
            LockUiLogic.patternAfterTap(listOf(0, 1), 4)
        )
    }
}
