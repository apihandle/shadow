package com.shadow.agent

import com.shadow.agent.accessibility.GestureSerializer
import com.shadow.agent.accessibility.IndexedElement
import com.shadow.agent.accessibility.RawNode
import com.shadow.agent.accessibility.ReliabilityLogic
import com.shadow.agent.accessibility.ScreenLogic
import com.shadow.agent.accessibility.SubmitTier
import com.shadow.agent.accessibility.WindowNodes
import com.shadow.agent.live.LiveProtocol
import com.shadow.agent.live.ToolCall
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.5.1 reliability: multi-window, verification, QS, fast-paths. */
class ReliabilityLogicTest {

    private fun node(
        id: Int = 1,
        text: String = "",
        desc: String = "",
        hint: String = "",
        className: String = "View",
        clickable: Boolean = false,
        editable: Boolean = false,
        checkable: Boolean = false,
        checked: Boolean? = null,
        enabled: Boolean = true,
        state: String = "",
        top: Int = 0,
        left: Int = 0,
        focused: Boolean = false,
        viewId: String = "",
        tooltip: String = "",
        parentId: Int? = null,
        width: Int = 200,
        occluded: Boolean = false
    ) = RawNode(
        id = id, text = text, contentDescription = desc,
        hintText = hint, className = className,
        isClickable = clickable, isEditable = editable,
        isCheckable = checkable, isChecked = checked,
        isEnabled = enabled, stateDescription = state,
        isFocused = focused, viewId = viewId,
        tooltipText = tooltip, parentId = parentId,
        occludedByKeyboard = occluded,
        boundsLeft = left, boundsTop = top,
        boundsRight = left + width, boundsBottom = top + 80
    )

    @Test
    fun `multi-window merge indexes comment box and send above keyboard`() {
        val app = WindowNodes(
            "APPLICATION", "com.google.android.youtube",
            listOf(
                node(1, text = "Comments", clickable = true, top = 300),
                node(
                    2, text = "Video title", top = 100
                )
            )
        )
        // Popup comment dialog in its own window above keyboard.
        val popup = WindowNodes(
            "APPLICATION", "com.google.android.youtube",
            listOf(
                node(
                    1, hint = "Add a comment...",
                    className = "EditText", editable = true,
                    focused = true, top = 900
                ),
                node(
                    2, desc = "Send", className = "ImageButton",
                    clickable = true, top = 900, left = 800
                ),
                node(
                    3, text = "Behind keyboard", clickable = true,
                    top = 1500
                )
            )
        )
        val ime = WindowNodes(
            "INPUT_METHOD", "com.google.android.inputmethod.latin",
            listOf(node(1, text = "q", clickable = true, top = 1300)),
            boundsTop = 1200, boundsBottom = 2000
        )
        val merged = ReliabilityLogic.mergeWindows(
            listOf(app, popup, ime), screenHeightPx = 2000
        )
        assertTrue(merged.keyboardOpen)
        assertEquals(600, merged.keyboardTopNorm)
        val labels = merged.elements.map {
            ReliabilityLogic.labelOf(it)
        }
        assertTrue(labels.contains("Add a comment..."))
        assertTrue(labels.contains("Send"))
        assertTrue(labels.contains("Comments"))
        // IME keys are not tap targets.
        assertFalse(labels.contains("q"))
        val behind = merged.elements.first {
            it.text == "Behind keyboard"
        }
        assertTrue(behind.occludedByKeyboard)
        val send = merged.elements.first {
            it.contentDescription == "Send"
        }
        assertFalse(send.occludedByKeyboard)
        assertEquals(
            send.id,
            ReliabilityLogic.matchSendTarget(merged.elements)?.id
        )
    }

    @Test
    fun `snapshot json always serializes state fields and keyboard`() {
        val json = ScreenLogic.snapshotJson(
            "com.android.chrome",
            listOf(
                node(
                    1, desc = "Send", className = "ImageButton",
                    clickable = true, checkable = true,
                    checked = true, state = "On"
                )
            ),
            keyboardOpen = true, keyboardTopNorm = 600
        )
        assertTrue(json.contains("\"keyboardOpen\":true"))
        assertTrue(json.contains("\"keyboardTopNorm\":600"))
        assertTrue(json.contains("\"contentDescription\":\"Send\""))
        assertTrue(json.contains("\"hintText\""))
        assertTrue(json.contains("\"className\":\"ImageButton\""))
        assertTrue(json.contains("\"isChecked\":true"))
        assertTrue(json.contains("\"isEnabled\":true"))
        assertTrue(json.contains("\"stateDescription\":\"On\""))
    }

    @Test
    fun `isChecked and stateDescription parsing for QS tiles`() {
        val on = node(
            text = "Mobile data", clickable = true,
            checkable = true, checked = true, state = "On"
        )
        val off = node(
            text = "Hotspot", desc = "Hotspot, Off",
            clickable = true, state = "Off"
        )
        val unknown = node(text = "Internet", clickable = true)
        assertEquals(true, ReliabilityLogic.tileState(on))
        assertEquals(false, ReliabilityLogic.tileState(off))
        assertNull(ReliabilityLogic.tileState(unknown))
        assertEquals(
            "ALREADY", ReliabilityLogic.toggleStep(on, enable = true)
        )
        assertEquals(
            "TAP", ReliabilityLogic.toggleStep(off, enable = true)
        )
        assertEquals(
            "TAP_UNKNOWN_STATE",
            ReliabilityLogic.toggleStep(unknown, enable = true)
        )
        assertEquals(
            "NOT_FOUND",
            ReliabilityLogic.toggleStep(null, enable = true)
        )
    }

    @Test
    fun `findTile prefers switches and never matches wifi for data`() {
        val nodes = listOf(
            node(text = "Wi-Fi", clickable = true, checkable = true,
                checked = true),
            node(text = "Internet", clickable = true),
            node(
                text = "Mobile data", clickable = true,
                checkable = true, checked = false
            ),
            node(
                text = "Portable hotspot", clickable = true,
                checkable = true, checked = false
            )
        )
        assertEquals(
            "Mobile data",
            ReliabilityLogic.findTile(nodes, "mobile_data")?.text
        )
        assertEquals(
            "Portable hotspot",
            ReliabilityLogic.findTile(nodes, "hotspot")?.text
        )
    }

    @Test
    fun `NO_EFFECT retry logic never guesses success`() {
        assertEquals(
            "CLICK_OK_CHANGED",
            ReliabilityLogic.tapVerifyStep(
                clickReturnedTrue = true,
                hashChangedAfterClick = true,
                gestureRetried = false,
                hashChangedAfterGesture = false
            )
        )
        // Chrome: ACTION_CLICK true but no visual effect -> retry.
        assertEquals(
            "RETRY_GESTURE",
            ReliabilityLogic.tapVerifyStep(
                clickReturnedTrue = true,
                hashChangedAfterClick = false,
                gestureRetried = false,
                hashChangedAfterGesture = false
            )
        )
        assertEquals(
            "GESTURE_OK_CHANGED",
            ReliabilityLogic.tapVerifyStep(
                clickReturnedTrue = false,
                hashChangedAfterClick = false,
                gestureRetried = true,
                hashChangedAfterGesture = true
            )
        )
        assertEquals(
            ReliabilityLogic.NO_EFFECT,
            ReliabilityLogic.tapVerifyStep(
                clickReturnedTrue = false,
                hashChangedAfterClick = false,
                gestureRetried = true,
                hashChangedAfterGesture = false
            )
        )
        assertTrue(
            ReliabilityLogic.NO_EFFECT_GUIDANCE
                .contains("see_screen")
        )
    }

    @Test
    fun `pre-tap freshness aborts on mutated screen`() {
        val cached = IndexedElement(
            index = 2, label = "Send", centerX = 900, centerY = 940,
            boundsLeft = 800, boundsTop = 900,
            boundsRight = 1000, boundsBottom = 980,
            isClickable = true, isEditable = false, isPassword = false
        )
        val same = listOf(
            node(1, text = "Comments", clickable = true, top = 300),
            node(
                2, desc = "Send", clickable = true,
                top = 900, left = 800
            )
        )
        assertNotNull(ReliabilityLogic.freshMatch(cached, same))
        val mutated = listOf(
            node(1, text = "Home", clickable = true, top = 300),
            node(2, text = "Shorts", clickable = true, top = 900)
        )
        assertNull(ReliabilityLogic.freshMatch(cached, mutated))
    }

    @Test
    fun `delta snapshot only carries added changed and removed`() {
        val before = listOf(
            node(1, text = "Home", clickable = true, top = 100),
            node(2, text = "Search", clickable = true, top = 200),
            node(3, text = "Old banner", top = 300)
        )
        val after = listOf(
            node(1, text = "Home", clickable = true, top = 100),
            node(
                2, text = "Search", clickable = true, top = 200,
                checkable = true, checked = true
            ),
            node(3, text = "Results", top = 300)
        )
        val delta = ReliabilityLogic.delta(before, after)
        assertEquals(1, delta.unchangedCount)
        assertEquals(
            listOf("Search", "Results"),
            delta.addedOrChanged.map { it.text }
        )
        assertEquals(listOf("Old banner"), delta.removedLabels)
        val json = ReliabilityLogic.deltaJson(
            "com.google.android.youtube", before, after,
            keyboardOpen = false, keyboardTopNorm = null
        )
        assertTrue(json.contains("\"delta\":true"))
        assertTrue(json.contains("\"indexLabels\""))
    }

    @Test
    fun `dismissible popup excludes permission and payment dialogs`() {
        val promo = listOf(
            node(text = "Sale!", top = 100),
            node(text = "Close", clickable = true, top = 200)
        )
        assertTrue(
            ReliabilityLogic.isDismissiblePopup(
                "com.example.app", promo
            )
        )
        val permission = listOf(
            node(text = "Allow Nova to access camera?", top = 100),
            node(text = "Allow", clickable = true, top = 200),
            node(text = "Don't allow", clickable = true, top = 300),
            node(text = "Close", clickable = true, top = 400)
        )
        assertFalse(
            ReliabilityLogic.isDismissiblePopup(
                "com.android.permissioncontroller", permission
            )
        )
        assertFalse(
            ReliabilityLogic.isDismissiblePopup(
                "com.phonepe.app", promo
            )
        )
    }

    @Test
    fun `ad jump detection with expected package`() {
        val adNodes = listOf(
            node(text = "Advertisement", top = 100),
            node(text = "Skip ad", clickable = true, top = 200)
        )
        assertTrue(
            ReliabilityLogic.isAdJump(
                "com.google.android.youtube",
                "com.google.android.gms.ads", adNodes
            )
        )
        assertFalse(
            ReliabilityLogic.isAdJump(
                "com.google.android.youtube",
                "com.google.android.youtube", adNodes
            )
        )
        assertFalse(
            ReliabilityLogic.isAdJump(
                "com.google.android.youtube",
                "com.android.systemui", adNodes
            )
        )
        assertFalse(
            ReliabilityLogic.isAdJump(null, "com.example", adNodes)
        )
    }

    @Test
    fun `gesture serializer never overlaps`() = runBlocking {
        val serializer = GestureSerializer()
        val jobs = (1..8).map {
            async {
                serializer.run { delay(20L) }
            }
        }
        jobs.forEach { it.await() }
        assertEquals(1, serializer.maxConcurrent)
    }

    @Test
    fun `intent fast-path builders are draft-only and guarded`() {
        val yt = ReliabilityLogic.youtubeSearch("anime song")
        assertEquals(
            "com.google.android.youtube", yt?.packageName
        )
        assertTrue(yt!!.uri!!.contains("search_query=anime+song"))
        val maps = ReliabilityLogic.mapsNavigate("Gorakhpur station")
        assertTrue(maps!!.uri!!.startsWith("google.navigation:q="))
        // Draft-only actions: DIAL/SENDTO/wa.me, never CALL/SEND.
        assertEquals(
            "android.intent.action.DIAL",
            ReliabilityLogic.prepareCall("+91 98765 43210")?.action
        )
        assertEquals(
            "android.intent.action.SENDTO",
            ReliabilityLogic.prepareSms("9876543210", "hi")?.action
        )
        val wa = ReliabilityLogic.prepareWhatsapp(
            "+919876543210", "hello dost"
        )
        assertTrue(wa!!.uri!!.startsWith("https://wa.me/919876543210"))
        assertNull(ReliabilityLogic.prepareCall("abc"))
        assertNull(ReliabilityLogic.youtubeSearch("  "))
    }

    @Test
    fun `system panel and QS fallback builders respect API levels`() {
        assertEquals(
            "android.settings.panel.action.INTERNET_CONNECTIVITY",
            ReliabilityLogic.systemPanel("internet", 29)?.action
        )
        assertEquals(
            "android.settings.WIRELESS_SETTINGS",
            ReliabilityLogic.systemPanel("internet", 28)?.action
        )
        assertEquals(
            "android.settings.panel.action.WIFI",
            ReliabilityLogic.systemPanel("wifi", 30)?.action
        )
        assertEquals(
            "android.settings.BLUETOOTH_SETTINGS",
            ReliabilityLogic.systemPanel("bluetooth", 26)?.action
        )
        // v1.5.18: NFC panel added (PART4 Settings.Panel set);
        // no Settings.Panel NFC sheet exists, so it deep-links
        // to NFC settings instead of returning null.
        assertEquals(
            "android.settings.NFC_SETTINGS",
            ReliabilityLogic.systemPanel("nfc", 30)?.action
        )
        val hotspot = ReliabilityLogic.hotspotFallbacks()
        assertEquals(
            "com.android.settings.TetherSettings",
            hotspot.first().componentClass
        )
        assertEquals(
            "android.settings.WIRELESS_SETTINGS",
            hotspot.last().action
        )
    }

    @Test
    fun `new tools planned and draft tools accessibility optional`() {
        val names = listOf(
            "toggle_mobile_data", "toggle_hotspot",
            "youtube_search", "maps_navigate", "prepare_call",
            "prepare_sms", "prepare_whatsapp", "open_system_panel"
        )
        for (name in names) {
            val call = ToolCall(
                "1", name,
                mapOf(
                    "enable" to "true", "query" to "x",
                    "destination" to "y", "number" to "9876543210",
                    "panel" to "wifi"
                )
            )
            assertNotNull(
                name, LiveProtocol.plannedActionFor(call)
            )
            assertTrue(
                name,
                name in LiveProtocol.ACCESSIBILITY_OPTIONAL_TOOLS
            )
        }
        assertEquals(65, LiveProtocol.toolDeclarations().size)
    }

    @Test
    fun `submit tier classification public send vs search`() {
        fun tier(label: String) =
            ReliabilityLogic.classifySubmitLabel(label)
        assertEquals(SubmitTier.TIER2_PUBLIC_SEND, tier("Send"))
        assertEquals(SubmitTier.TIER2_PUBLIC_SEND, tier("Post"))
        assertEquals(
            SubmitTier.TIER2_PUBLIC_SEND, tier("Post comment")
        )
        assertEquals(SubmitTier.TIER2_PUBLIC_SEND, tier("Reply"))
        assertEquals(
            SubmitTier.TIER2_PUBLIC_SEND,
            tier("com.google.android.youtube:id/send_button")
        )
        assertEquals(SubmitTier.TIER1_SEARCH, tier("Search"))
        assertEquals(
            SubmitTier.TIER1_SEARCH, tier("Search YouTube")
        )
        // Bare generic submit posts a form: Tier 2 for gating,
        // but not an explicit public-send control.
        assertEquals(SubmitTier.TIER2_PUBLIC_SEND, tier("Submit"))
        assertFalse(
            ReliabilityLogic.isPublicSendControl(
                node(desc = "Submit", clickable = true)
            )
        )
        assertTrue(
            ReliabilityLogic.isPublicSendControl(
                node(tooltip = "Send", clickable = true)
            )
        )
        // Word boundaries: no substring false positives.
        assertEquals(SubmitTier.NONE, tier("Sender profile"))
        assertEquals(SubmitTier.NONE, tier("Commentary"))
        assertEquals(SubmitTier.NONE, tier("Like"))
    }

    @Test
    fun `resolver picks right adjacent send icon by viewId`() {
        val nodes = listOf(
            node(
                1, hint = "Add a comment...", editable = true,
                focused = true, parentId = 10, left = 0,
                width = 700, top = 900
            ),
            node(
                2, clickable = true, parentId = 10, left = 720,
                width = 80, top = 900,
                viewId = "com.google.android.youtube:id/send_button"
            ),
            // Unrelated global Post elsewhere must not win.
            node(
                3, text = "Post", clickable = true, parentId = 99,
                left = 0, top = 100
            )
        )
        val resolved = ReliabilityLogic.resolveSubmitActiveInput(
            nodes,
            preferredTier = SubmitTier.TIER2_PUBLIC_SEND
        )
        assertEquals(2, resolved?.node?.id)
        assertEquals(SubmitTier.TIER2_PUBLIC_SEND, resolved?.tier)
        assertTrue(resolved?.rightAdjacent == true)
        assertTrue(resolved?.sibling == true)
        // matchSendTarget uses the adjacent icon first too.
        assertEquals(2, ReliabilityLogic.matchSendTarget(nodes)?.id)
    }

    @Test
    fun `resolver sibling below input and unrelated rejected`() {
        val anchor = node(
            1, hint = "Add a comment...", editable = true,
            focused = true, parentId = 10, left = 0, width = 900,
            top = 900
        )
        // Expanded comment box: Comment button below, same parent.
        val below = node(
            2, text = "Comment", clickable = true, parentId = 10,
            left = 700, width = 200, top = 1020
        )
        val resolved = ReliabilityLogic.resolveSubmitActiveInput(
            listOf(anchor, below)
        )
        assertEquals(2, resolved?.node?.id)
        assertTrue(resolved?.sibling == true)
        assertFalse(resolved?.rightAdjacent == true)
        // Same label but unrelated container + not adjacent: null.
        val unrelated = below.copy(id = 3, parentId = 77)
        assertNull(
            ReliabilityLogic.resolveSubmitActiveInput(
                listOf(anchor, unrelated)
            )
        )
        // No focused input and several editables: no anchor.
        assertNull(
            ReliabilityLogic.resolveSubmitActiveInput(
                listOf(
                    anchor.copy(isFocused = false),
                    anchor.copy(id = 4, isFocused = false),
                    below
                )
            )
        )
    }

    @Test
    fun `resolver skips disabled and occluded icons`() {
        val anchor = node(
            1, editable = true, focused = true, parentId = 10,
            left = 0, width = 700, top = 900
        )
        val disabledSend = node(
            2, desc = "Send", clickable = true, enabled = false,
            parentId = 10, left = 720, width = 80, top = 900
        )
        val occludedSend = node(
            3, desc = "Send", clickable = true, occluded = true,
            parentId = 10, left = 720, width = 80, top = 900
        )
        val commentBelow = node(
            4, text = "Comment", clickable = true, parentId = 10,
            left = 600, width = 200, top = 1020
        )
        assertEquals(
            4,
            ReliabilityLogic.resolveSubmitActiveInput(
                listOf(anchor, disabledSend, commentBelow)
            )?.node?.id
        )
        assertNull(
            ReliabilityLogic.resolveSubmitActiveInput(
                listOf(anchor, occludedSend)
            )
        )
        // Disabled send never matches globally either.
        assertNull(
            ReliabilityLogic.matchSendTarget(
                listOf(disabledSend)
            )
        )
    }

    @Test
    fun `resolver preferred tier breaks adjacent tie`() {
        val nodes = listOf(
            node(
                1, hint = "Search", editable = true,
                focused = true, parentId = 10, left = 0,
                width = 600, top = 100
            ),
            node(
                2, desc = "Search", clickable = true,
                parentId = 10, left = 610, width = 80, top = 100
            ),
            node(
                3, tooltip = "Send", clickable = true,
                parentId = 10, left = 700, width = 80, top = 100
            )
        )
        assertEquals(
            2,
            ReliabilityLogic.resolveSubmitActiveInput(
                nodes, preferredTier = SubmitTier.TIER1_SEARCH
            )?.node?.id
        )
        assertEquals(
            3,
            ReliabilityLogic.resolveSubmitActiveInput(
                nodes,
                preferredTier = SubmitTier.TIER2_PUBLIC_SEND
            )?.node?.id
        )
    }
}
