package com.shadow.agent

import com.shadow.agent.accessibility.RawNode
import com.shadow.agent.accessibility.ReliabilityLogic
import com.shadow.agent.accessibility.VerifiedContract
import com.shadow.agent.live.LiveProtocol
import com.shadow.agent.live.ToolCall
import com.shadow.agent.live.ToolDecision
import com.shadow.agent.safety.RiskLevel
import com.shadow.agent.safety.SafetyGate
import com.shadow.agent.study.StudyPrompt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.18 PART2 (verified-result contract) + PART4 (missing
 * tools) pure-logic tests. Device effects themselves are
 * verified at runtime by ToolExecutor/ActionExecutor; here
 * the contract format, verdicts, vocabularies, QS tile
 * matching, SafetyGate tiers and prompt hard rules are
 * pinned.
 */
class V1518ContractTest {

    private val gate = SafetyGate()

    private fun tierFor(call: ToolCall, screenText: String = "") =
        gate.evaluate(
            action = LiveProtocol.plannedActionFor(call)!!,
            target = null,
            packageName = "com.example.app",
            screenText = screenText,
            strictMode = true
        ).level

    // ---- Contract format ------------------------------------

    @Test
    fun `contract json has exact fields and status values`() {
        val json = VerifiedContract.contractJson(
            tool = "open_url",
            status = VerifiedContract.VERIFIED_SUCCESS,
            activePackage = "com.android.chrome",
            activeWindowTitle = "Example Domain",
            verifiedScreenSnippet = "Example Domain | More info",
            errorReason = "",
            result = "Done: opened https://example.com",
            decision = "EXECUTE",
            screenChanged = true
        )
        val obj = Json.parseToJsonElement(json).jsonObject
        assertEquals(
            "VERIFIED_SUCCESS",
            obj["status"]!!.jsonPrimitive.content
        )
        assertEquals(
            "com.android.chrome",
            obj["activePackage"]!!.jsonPrimitive.content
        )
        assertEquals(
            "Example Domain",
            obj["activeWindowTitle"]!!.jsonPrimitive.content
        )
        assertEquals(
            "Example Domain | More info",
            obj["verifiedScreenSnippet"]!!.jsonPrimitive.content
        )
        assertEquals("", obj["errorReason"]!!.jsonPrimitive.content)
        // Backward-compatible fields the model already uses.
        assertEquals(
            "Done: opened https://example.com",
            obj["result"]!!.jsonPrimitive.content
        )
        assertEquals(
            obj["result"]!!.jsonPrimitive.content,
            obj["detail"]!!.jsonPrimitive.content
        )
        assertEquals("EXECUTE", obj["decision"]!!.jsonPrimitive.content)
        assertTrue(VerifiedContract.isContractJson(json))
        assertFalse(VerifiedContract.isContractJson("Done: x"))
        assertEquals(
            setOf(
                "VERIFIED_SUCCESS", "FAILED_NO_EFFECT",
                "PERMISSION_MISSING", "BLOCKED_BY_SAFETY_GATE",
                "BLOCKED_BY_OS_SECURITY"
            ),
            VerifiedContract.STATUSES
        )
        // Unknown status can never leak to the model.
        val bad = VerifiedContract.contractJson(
            "tap_element", "DONE_OK", "", "", "", "x", "y",
            "EXECUTE"
        )
        assertEquals(
            "FAILED_NO_EFFECT",
            Json.parseToJsonElement(bad).jsonObject["status"]!!
                .jsonPrimitive.content
        )
    }

    @Test
    fun `snippet and title are real capped and redacted`() {
        assertEquals(
            "Settings | Wi-Fi | Bluetooth",
            VerifiedContract.snippetFrom(
                listOf("Settings", " Wi-Fi ", "Bluetooth", "Wi-Fi"),
                sensitive = false
            )
        )
        assertEquals(
            "[redacted: sensitive screen]",
            VerifiedContract.snippetFrom(
                listOf("Enter UPI PIN"), sensitive = true
            )
        )
        assertTrue(
            VerifiedContract.snippetFrom(
                listOf("x".repeat(500)), sensitive = false
            ).length <= VerifiedContract.MAX_SNIPPET_CHARS
        )
        assertEquals(
            "Pane Title",
            VerifiedContract.titleFrom(
                listOf("", "Pane Title"), listOf("Label"),
                "com.example"
            )
        )
        assertEquals(
            "com.example",
            VerifiedContract.titleFrom(
                emptyList(), emptyList(), "com.example"
            )
        )
    }

    // ---- open_url normalization ------------------------------

    @Test
    fun `url normalization upgrades https and rejects schemes`() {
        assertEquals(
            "https://example.com/path?q=1",
            VerifiedContract.normalizeUrl("example.com/path?q=1")
        )
        assertEquals(
            "https://www.example.com",
            VerifiedContract.normalizeUrl("www.example.com")
        )
        assertEquals(
            "https://example.com/a",
            VerifiedContract.normalizeUrl("http://Example.COM/a")
        )
        assertEquals(
            "https://example.com:8443/x",
            VerifiedContract.normalizeUrl(
                "https://example.com:8443/x"
            )
        )
        assertNull(
            VerifiedContract.normalizeUrl("javascript:alert(1)")
        )
        assertNull(VerifiedContract.normalizeUrl("file:///etc/passwd"))
        assertNull(
            VerifiedContract.normalizeUrl("intent://scan#Intent")
        )
        assertNull(VerifiedContract.normalizeUrl("data:text/html,hi"))
        assertNull(VerifiedContract.normalizeUrl("tel:123456"))
        assertNull(
            VerifiedContract.normalizeUrl(
                "https://user@example.com/"
            )
        )
        assertNull(VerifiedContract.normalizeUrl("https://localhost"))
        assertNull(VerifiedContract.normalizeUrl("not a url.com"))
        assertNull(VerifiedContract.normalizeUrl(""))
        assertNull(VerifiedContract.normalizeUrl(null))
        assertEquals(
            "example.com",
            VerifiedContract.hostOf("https://example.com:8443/x")
        )
    }

    // ---- Hash / foreground verdicts ---------------------------

    @Test
    fun `hash verdict unchanged is failed no effect`() {
        assertEquals(
            VerifiedContract.VERIFIED_SUCCESS,
            VerifiedContract.hashVerdict("a:1", "a:2", true)
        )
        assertEquals(
            VerifiedContract.FAILED_NO_EFFECT,
            VerifiedContract.hashVerdict("a:1", "a:1", true)
        )
        assertEquals(
            VerifiedContract.FAILED_NO_EFFECT,
            VerifiedContract.hashVerdict("a:1", "a:2", false)
        )
        assertEquals(
            VerifiedContract.FAILED_NO_EFFECT,
            VerifiedContract.hashVerdict(null, "a:2", true)
        )
        assertEquals(
            "NO_EFFECT_SCREEN_UNCHANGED",
            VerifiedContract.NO_EFFECT_REASON
        )
    }

    @Test
    fun `foreground verdict needs target snippet and change`() {
        // open_app: target foreground + snippet + pkg change.
        assertEquals(
            VerifiedContract.VERIFIED_SUCCESS,
            VerifiedContract.foregroundVerdict(
                "com.shadow.agent", "com.whatsapp",
                setOf("com.whatsapp"), "h1", "h2", "Chats"
            )
        )
        // Wrong app on top: never verified.
        assertEquals(
            VerifiedContract.FAILED_NO_EFFECT,
            VerifiedContract.foregroundVerdict(
                "com.shadow.agent", "com.other",
                setOf("com.whatsapp"), "h1", "h2", "Chats"
            )
        )
        // Blank snippet (page not read yet): never verified.
        assertEquals(
            VerifiedContract.FAILED_NO_EFFECT,
            VerifiedContract.foregroundVerdict(
                "com.shadow.agent", "com.android.chrome",
                emptySet(), "h1", "h2", ""
            )
        )
        // Same package + same hash: nothing opened.
        assertEquals(
            VerifiedContract.FAILED_NO_EFFECT,
            VerifiedContract.foregroundVerdict(
                "com.android.chrome", "com.android.chrome",
                emptySet(), "h1", "h1", "Example Domain"
            )
        )
        // Same browser, new page (hash changed): verified.
        assertEquals(
            VerifiedContract.VERIFIED_SUCCESS,
            VerifiedContract.foregroundVerdict(
                "com.android.chrome", "com.android.chrome",
                setOf("com.android.chrome"), "h1", "h2",
                "Example Domain"
            )
        )
    }

    // ---- PART4 vocabularies -----------------------------------

    @Test
    fun `global action parsing and api gates`() {
        assertEquals(
            "dismiss_notifications",
            VerifiedContract.parseGlobalAction(
                "dismiss notification shade"
            )
        )
        assertEquals(
            "power_dialog",
            VerifiedContract.parseGlobalAction("power menu")
        )
        assertEquals(
            "split_screen",
            VerifiedContract.parseGlobalAction("split-screen")
        )
        assertEquals(
            "recents",
            VerifiedContract.parseGlobalAction("recent apps")
        )
        assertNull(VerifiedContract.parseGlobalAction("screenshot"))
        assertEquals(28, VerifiedContract.globalActionMinSdk("lock"))
        assertEquals(
            31,
            VerifiedContract.globalActionMinSdk(
                "dismiss_notifications"
            )
        )
        assertEquals(
            24, VerifiedContract.globalActionMinSdk("split_screen")
        )
        assertNull(VerifiedContract.globalActionMinSdk("fly"))
    }

    @Test
    fun `element gesture connectivity volume parsing`() {
        assertEquals(
            "set_progress",
            VerifiedContract.parseElementAction("set-progress")
        )
        assertEquals(
            "show_on_screen",
            VerifiedContract.parseElementAction("show on screen")
        )
        assertNull(VerifiedContract.parseElementAction("click"))
        assertEquals(
            "pinch_out",
            VerifiedContract.parseGestureAction("zoom in")
        )
        assertEquals(
            "drag",
            VerifiedContract.parseGestureAction("drag and drop")
        )
        assertEquals(
            "wifi", VerifiedContract.parseConnectivityKind("Wi-Fi")
        )
        assertEquals(
            "mobile_data",
            VerifiedContract.parseConnectivityKind("data")
        )
        assertEquals(
            "bluetooth",
            VerifiedContract.parseConnectivityKind("bt")
        )
        assertEquals(
            "location",
            VerifiedContract.parseConnectivityKind("gps")
        )
        assertNull(VerifiedContract.parseConnectivityKind("nfc"))
        assertEquals(
            "music", VerifiedContract.parseVolumeStream("media")
        )
        assertEquals(
            "call",
            VerifiedContract.parseVolumeStream("voice call")
        )
        assertEquals(8, VerifiedContract.percentToVolumeIndex(50, 15))
        assertEquals(0, VerifiedContract.percentToVolumeIndex(0, 15))
        assertEquals(
            15, VerifiedContract.percentToVolumeIndex(100, 15)
        )
        // Brightness floor: 0% can never black the screen out.
        assertEquals(5, VerifiedContract.percentToBrightness(0))
        assertEquals(255, VerifiedContract.percentToBrightness(100))
    }

    @Test
    fun `email and calendar draft validation`() {
        assertTrue(
            VerifiedContract.validEmailAddress("a.b@example.com")
        )
        assertFalse(VerifiedContract.validEmailAddress("nope"))
        assertFalse(VerifiedContract.validEmailAddress("a@b"))
        assertFalse(
            VerifiedContract.validEmailAddress("a b@example.com")
        )
        val begin = VerifiedContract.calendarBeginMillis(
            "2026-12-31T10:00", "Asia/Kolkata"
        )
        assertNotNull(begin)
        // 10:00 IST = 04:30 UTC.
        assertEquals(
            "2026-12-31T04:30:00Z",
            java.time.Instant.ofEpochMilli(begin!!).toString()
        )
        assertNotNull(
            VerifiedContract.calendarBeginMillis(
                "2026-12-31", "Asia/Kolkata"
            )
        )
        assertNull(
            VerifiedContract.calendarBeginMillis(
                "tomorrow", "Asia/Kolkata"
            )
        )
        assertNull(
            VerifiedContract.calendarBeginMillis(
                "", "Asia/Kolkata"
            )
        )
    }

    @Test
    fun `permission deep links per missing grant`() {
        assertEquals(
            "android.settings.ACCESSIBILITY_SETTINGS",
            VerifiedContract.permissionActionFor(
                "global_action", "Accessibility is off"
            )
        )
        assertEquals(
            "android.settings.action.MANAGE_WRITE_SETTINGS",
            VerifiedContract.permissionActionFor(
                "device_control", "Modify system settings grant"
            )
        )
        assertEquals(
            "android.settings.USAGE_ACCESS_SETTINGS",
            VerifiedContract.permissionActionFor(
                "get_focus_stats", "usage access is not granted"
            )
        )
        assertNull(
            VerifiedContract.permissionActionFor(
                "scroll", "Done: scrolled"
            )
        )
    }

    // ---- QS tiles for new kinds -------------------------------

    private fun tile(
        id: Int,
        text: String,
        desc: String = "",
        checked: Boolean? = null
    ) = RawNode(
        id = id, text = text, contentDescription = desc,
        isClickable = true, isCheckable = checked != null,
        isChecked = checked,
        boundsLeft = 0, boundsTop = id * 100,
        boundsRight = 200, boundsBottom = id * 100 + 80
    )

    @Test
    fun `qs tiles wifi bluetooth location without cross matches`() {
        val nodes = listOf(
            tile(1, "Wi-Fi", "Wi-Fi, Connected", true),
            tile(2, "Wi-Fi hotspot", "Wi-Fi hotspot, Off", false),
            tile(3, "Bluetooth", "Bluetooth, Off", false),
            tile(4, "Location", "Location, On", true),
            tile(5, "Internet", "Internet, Mobile data on", true)
        )
        assertEquals(
            1, ReliabilityLogic.findTile(nodes, "wifi")?.id
        )
        assertEquals(
            2, ReliabilityLogic.findTile(nodes, "hotspot")?.id
        )
        assertEquals(
            3, ReliabilityLogic.findTile(nodes, "bluetooth")?.id
        )
        assertEquals(
            4, ReliabilityLogic.findTile(nodes, "location")?.id
        )
        // Mobile data still finds Internet, never the Wi-Fi tile.
        assertEquals(
            5,
            ReliabilityLogic.findTile(nodes, "mobile_data")?.id
        )
        assertEquals(
            "ALREADY",
            ReliabilityLogic.toggleStep(
                ReliabilityLogic.findTile(nodes, "wifi"), true
            )
        )
        assertEquals(
            "TAP",
            ReliabilityLogic.toggleStep(
                ReliabilityLogic.findTile(nodes, "bluetooth"), true
            )
        )
    }

    // ---- Tool list + SafetyGate tiers -------------------------

    @Test
    fun `65 tools new ones mapped with safety tiers`() {
        val names = LiveProtocol.toolDeclarations().map {
            it.jsonObject["name"]!!.jsonPrimitive.content
        }
        assertEquals(65, names.size)
        assertEquals(names.size, names.distinct().size)
        val newTools = listOf(
            "global_action", "element_action", "gesture",
            "device_control", "toggle_connectivity",
            "prepare_email", "create_calendar_event"
        )
        // v1.5.20 appended 9 control tools after these.
        assertTrue(names.containsAll(newTools))
        for (name in newTools) {
            assertNotNull(
                name,
                LiveProtocol.plannedActionFor(
                    ToolCall("1", name, emptyMap())
                )
            )
        }
        // Safe tiers: globals, hardware, toggles, drafts.
        assertEquals(
            RiskLevel.SAFE,
            tierFor(
                ToolCall(
                    "1", "global_action",
                    mapOf("action" to "power_dialog")
                )
            )
        )
        assertEquals(
            RiskLevel.SAFE,
            tierFor(
                ToolCall(
                    "1", "device_control",
                    mapOf(
                        "action" to "set_volume",
                        "stream" to "ring"
                    )
                )
            )
        )
        assertEquals(
            RiskLevel.SAFE,
            tierFor(
                ToolCall(
                    "1", "toggle_connectivity",
                    mapOf("kind" to "wifi", "enable" to "true")
                )
            )
        )
        assertEquals(
            RiskLevel.SAFE,
            tierFor(
                ToolCall(
                    "1", "prepare_email",
                    mapOf("to" to "a@example.com")
                )
            )
        )
        // element_action on a Delete target still confirms.
        assertEquals(
            RiskLevel.CONFIRM_REQUIRED,
            tierFor(
                ToolCall(
                    "1", "element_action",
                    mapOf(
                        "action" to "dismiss",
                        "query" to "Delete"
                    )
                )
            )
        )
        // Factory-reset screen hard-blocks every new tool.
        for (name in newTools) {
            assertEquals(
                name,
                RiskLevel.BLOCKED,
                tierFor(
                    ToolCall("1", name, emptyMap()),
                    screenText = "Factory reset"
                )
            )
        }
    }

    @Test
    fun `accessibility optional split for new tools`() {
        // Hardware/drafts/panel fallback: optional.
        for (name in listOf(
            "device_control", "toggle_connectivity",
            "prepare_email", "create_calendar_event"
        )) {
            assertTrue(
                name,
                name in LiveProtocol.ACCESSIBILITY_OPTIONAL_TOOLS
            )
            assertEquals(
                ToolDecision.EXECUTE,
                LiveProtocol.decideTool(
                    ToolCall("1", name, emptyMap()), null, false
                ).decision
            )
        }
        // Globals/element/gesture need the service.
        for (name in listOf(
            "global_action", "element_action", "gesture"
        )) {
            assertFalse(
                name,
                name in LiveProtocol.ACCESSIBILITY_OPTIONAL_TOOLS
            )
            assertEquals(
                ToolDecision.ACCESSIBILITY_OFF,
                LiveProtocol.decideTool(
                    ToolCall("1", name, emptyMap()), null, false
                ).decision
            )
        }
    }

    @Test
    fun `draft block password otp upi pin factory reset`() {
        assertNotNull(gate.draftBlockReason("my otp is 123456"))
        assertNotNull(
            gate.draftBlockReason("password: hunter2")
        )
        assertNotNull(gate.draftBlockReason("UPI PIN 1234"))
        assertNotNull(gate.draftBlockReason("factory reset karo"))
        assertNull(
            gate.draftBlockReason(
                "Kal 10 baje maths class hai, notebook lana"
            )
        )
        // Blind-gesture hard block stays intact for gesture /
        // element_action paths (banking app, OTP target).
        assertNotNull(
            gate.hardBlockReason(
                packageName = "com.phonepe.app",
                targetLabel = "Pay",
                targetIsPassword = false
            )
        )
        assertNotNull(
            gate.hardBlockReason(
                packageName = "com.example.app",
                targetLabel = "Enter OTP",
                targetIsPassword = false
            )
        )
        assertNull(
            gate.hardBlockReason(
                packageName = "com.example.app",
                targetLabel = "Brightness",
                targetIsPassword = false
            )
        )
    }

    // ---- Prompt hard rules -------------------------------------

    @Test
    fun `prompt carries verified contract hard rules`() {
        val prompt = StudyPrompt.systemInstruction(
            profile = null, studyMode = false
        )
        assertTrue(prompt.contains("VERIFIED_SUCCESS"))
        assertTrue(prompt.contains("FAILED_NO_EFFECT"))
        assertTrue(prompt.contains("PERMISSION_MISSING"))
        assertTrue(prompt.contains("BLOCKED_BY_SAFETY_GATE"))
        assertTrue(prompt.contains("verifiedScreenSnippet"))
        assertTrue(
            prompt.contains("NEVER invent screen or web content")
        )
        assertTrue(prompt.contains("retry ONCE"))
        assertTrue(prompt.contains("global_action"))
        assertTrue(prompt.contains("toggle_connectivity"))
        assertTrue(prompt.contains("prepare_email"))
        // Study mode carries the same rules (AUTONOMY_RULES).
        val study = StudyPrompt.systemInstruction(
            profile = null, studyMode = true
        )
        assertTrue(study.contains("VERIFIED RESULT CONTRACT"))
    }
}
