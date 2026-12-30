package com.shadow.agent

import com.shadow.agent.diagnostics.CrashRingLogic
import com.shadow.agent.language.NovaLanguage
import com.shadow.agent.live.LiveProtocol
import com.shadow.agent.live.ToolCall
import com.shadow.agent.qr.QrLogic
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.8: QR classification (phishing/punycode, UPI pn/am,
 * Wi-Fi password stripping), crash sanitizer + 3-entry ring
 * (< 20 KB), language locale-tag mapping, 42-tool set.
 */
class V158LogicTest {

    // ---- QR: URL -------------------------------------------------

    @Test
    fun `normal https url explained not suspicious`() {
        val payload = QrLogic.classify(
            "https://www.google.com/search?q=nova"
        )
        assertEquals(QrLogic.Kind.URL, payload.kind)
        assertEquals("www.google.com", payload.host)
        assertFalse(payload.suspicious)
        assertTrue(payload.needsConfirmation)
        assertTrue(QrLogic.summary(payload).contains("www.google.com"))
        assertTrue(QrLogic.summary(payload).contains("NAHI"))
    }

    @Test
    fun `raw ip and punycode urls flagged`() {
        val ip = QrLogic.classify("http://192.168.1.5/login")
        assertTrue(ip.suspicious)
        assertTrue(QrLogic.isRawIpHost("192.168.1.5"))
        assertFalse(QrLogic.isRawIpHost("192.168.1.999"))
        assertFalse(QrLogic.isRawIpHost("example.com"))
        val puny = QrLogic.classify(
            "https://xn--gogle-2ya.com/verify"
        )
        assertTrue(puny.suspicious)
        assertTrue(
            puny.suspicionReasons.any { it.contains("punycode") }
        )
        val at = QrLogic.classify("https://google.com@evil.example/")
        assertTrue(at.suspicious)
    }

    // ---- QR: UPI -------------------------------------------------

    @Test
    fun `upi merchant and amount parsed tier2`() {
        val payload = QrLogic.classify(
            "upi://pay?pa=shop@okhdfc&pn=Sharma%20Store" +
                "&am=250.50&cu=INR"
        )
        assertEquals(QrLogic.Kind.UPI, payload.kind)
        assertEquals("Sharma Store", payload.merchant)
        assertEquals("250.50", payload.amount)
        assertEquals("INR", payload.currency)
        assertTrue(payload.needsConfirmation)
        val summary = QrLogic.summary(payload)
        assertTrue(summary.contains("Sharma Store"))
        assertTrue(summary.contains("250.50"))
        assertTrue(summary.contains("auto-pay nahi"))
    }

    @Test
    fun `upi without amount says not fixed`() {
        val payload = QrLogic.classify("upi://pay?pa=a@okaxis&pn=A")
        assertEquals("", payload.amount)
        assertTrue(
            QrLogic.summary(payload).contains("fix nahi")
        )
    }

    // ---- QR: Wi-Fi -----------------------------------------------

    @Test
    fun `wifi ssid extracted password stripped`() {
        val payload = QrLogic.classify(
            "WIFI:T:WPA;S:HomeNet;P:super-secret-123;;"
        )
        assertEquals(QrLogic.Kind.WIFI, payload.kind)
        assertEquals("HomeNet", payload.ssid)
        assertEquals("WPA", payload.wifiSecurity)
        assertFalse(payload.needsConfirmation)
        val summary = QrLogic.summary(payload)
        assertTrue(summary.contains("HomeNet"))
        assertFalse(summary.contains("super-secret-123"))
    }

    @Test
    fun `wifi escaped semicolon in ssid`() {
        val payload = QrLogic.classify(
            "WIFI:S:My\\;Net;T:WPA;P:pw;;"
        )
        assertEquals("My;Net", payload.ssid)
        assertFalse(QrLogic.summary(payload).contains("pw;;"))
    }

    @Test
    fun `plain text qr capped`() {
        val payload = QrLogic.classify("x".repeat(5000))
        assertEquals(QrLogic.Kind.TEXT, payload.kind)
        assertEquals(QrLogic.MAX_TEXT_CHARS, payload.text.length)
    }

    // ---- Crash ring ----------------------------------------------

    @Test
    fun `crash sanitizer strips keys tokens emails phones`() {
        val raw = "java.lang.RuntimeException: key=" +
            "AIzaSyD1234567890abcdefghij token=abc123secret " +
            "user vikash@example.com phone 9876543210 " +
            "at com.shadow.agent.MainActivity.onCreate"
        val clean = CrashRingLogic.sanitize(raw)
        assertFalse(clean.contains("AIza"))
        assertFalse(clean.contains("abc123secret"))
        assertFalse(clean.contains("vikash@example.com"))
        assertFalse(clean.contains("9876543210"))
        assertTrue(clean.contains("MainActivity"))
    }

    @Test
    fun `crash ring keeps last three under 20kb`() {
        var ring = ""
        repeat(6) { i ->
            ring = CrashRingLogic.append(
                ring, "crash-$i " + "frame ".repeat(2000)
            )
        }
        assertEquals(3, CrashRingLogic.entryCount(ring))
        assertTrue(
            ring.toByteArray(Charsets.UTF_8).size <=
                CrashRingLogic.MAX_TOTAL_BYTES
        )
        assertFalse(ring.contains("crash-0"))
        assertTrue(ring.contains("crash-5"))
    }

    @Test
    fun `single huge crash truncated under cap`() {
        val ring = CrashRingLogic.append(
            "", "boom " + "x ".repeat(50000)
        )
        assertEquals(1, CrashRingLogic.entryCount(ring))
        assertTrue(
            ring.toByteArray(Charsets.UTF_8).size <=
                CrashRingLogic.MAX_TOTAL_BYTES
        )
    }

    // ---- Language --------------------------------------------------

    @Test
    fun `language mode to locale tag mapping`() {
        assertEquals(
            "hi-Latn",
            NovaLanguage.fromMode("hinglish")?.localeTag
        )
        assertEquals("hi", NovaLanguage.fromMode("hi")?.localeTag)
        assertEquals(
            "hi", NovaLanguage.fromMode("Hindi")?.localeTag
        )
        assertEquals("en", NovaLanguage.fromMode("en")?.localeTag)
        assertEquals(
            "en", NovaLanguage.fromMode("English")?.localeTag
        )
        assertNull(NovaLanguage.fromMode("fr"))
        assertNull(NovaLanguage.fromMode(null))
        assertEquals(
            NovaLanguage.HINGLISH, NovaLanguage.decode("junk")
        )
        assertTrue(
            NovaLanguage.HINDI.replyDirective.contains("Hindi")
        )
    }

    // ---- Tools -----------------------------------------------------

    @Test
    fun `56 tools including qr and language mapped`() {
        val names = LiveProtocol.toolDeclarations().map {
            it.jsonObject["name"]!!.jsonPrimitive.content
        }
        assertEquals(56, names.size)
        assertEquals(names.size, names.toSet().size)
        for (name in listOf("scan_qr_code", "set_nova_language")) {
            assertTrue(name, name in names)
            val call = ToolCall("1", name, emptyMap())
            assertNotNull(
                name, LiveProtocol.plannedActionFor(call)
            )
            assertTrue(
                name,
                name in LiveProtocol.ACCESSIBILITY_OPTIONAL_TOOLS
            )
        }
    }
}
