package com.shadow.agent

import com.shadow.agent.browser.BrowserControllerLogic
import com.shadow.agent.everyday.EverydayAppsLogic
import com.shadow.agent.notifications.NotificationAction
import com.shadow.agent.notifications.NotificationControlLogic
import com.shadow.agent.notifications.NotificationItem
import com.shadow.agent.social.SocialApp
import com.shadow.agent.social.SocialAppControllerLogic
import com.shadow.agent.social.SocialEngagement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V1520ControlLogicTest {

    // -- Notifications: grouping + redaction --------------------------

    private fun item(
        key: String,
        pkg: String,
        title: String,
        text: String,
        time: Long,
        clearable: Boolean = true,
        reply: Boolean = false
    ) = NotificationItem(
        key = key, packageName = pkg, title = title, text = text,
        postTimeMs = time, isClearable = clearable,
        hasReplyAction = reply
    )

    @Test
    fun `notifications group by app newest first`() {
        val groups = NotificationControlLogic.groupByApp(
            listOf(
                item("1", "com.whatsapp", "Rahul", "hi", 100),
                item("2", "com.whatsapp", "Rahul", "kal?", 300),
                item("3", "org.telegram.messenger", "News", "x", 200)
            )
        )
        assertEquals(2, groups.size)
        assertEquals("WhatsApp", groups[0].appLabel)
        assertEquals(2, groups[0].count)
        assertEquals("kal?", groups[0].items[0].text)
    }

    @Test
    fun `otp and banking notifications are withheld`() {
        val items = listOf(
            item(
                "1", "com.example.bank", "Bank alert",
                "Your OTP is 482910", 100
            ),
            item(
                "2", "com.whatsapp", "Rahul",
                "Rs.500 debited wala message", 200
            )
        )
        val summary = NotificationControlLogic.summarize(items)
        assertFalse(summary.contains("482910"))
        assertFalse(summary.contains("500"))
        val groups = NotificationControlLogic.groupByApp(items)
        val bank = groups.first {
            it.packageName == "com.example.bank"
        }
        assertEquals(1, bank.sensitiveCount)
        assertEquals(
            NotificationControlLogic.SENSITIVE_WITHHELD,
            bank.items[0].text
        )
    }

    @Test
    fun `notification actions are guarded`() {
        val chat = item(
            "1", "com.whatsapp", "Rahul", "hi", 100, reply = true
        )
        // Reply confirms unless explicit; secret reply blocked.
        assertTrue(
            NotificationControlLogic.planAction(
                chat, NotificationAction.REPLY, "aa raha hu"
            ).requiresConfirmation
        )
        assertTrue(
            NotificationControlLogic.planAction(
                chat, NotificationAction.REPLY, "aa raha hu",
                explicitUserRequest = true
            ).isExecutable
        )
        assertTrue(
            NotificationControlLogic.planAction(
                chat, NotificationAction.REPLY, "OTP is 482910",
                explicitUserRequest = true
            ).isBlocked
        )
        // Sensitive notification: no reply at all.
        val bank = item(
            "2", "com.example.bank", "OTP", "482910", 100,
            reply = true
        )
        assertTrue(
            NotificationControlLogic.planAction(
                bank, NotificationAction.REPLY, "ok",
                explicitUserRequest = true
            ).isBlocked
        )
        // Ongoing notification cannot be dismissed.
        val ongoing = item(
            "3", "com.spotify.music", "Playing", "song", 100,
            clearable = false
        )
        assertTrue(
            NotificationControlLogic.planAction(
                ongoing, NotificationAction.DISMISS,
                explicitUserRequest = true
            ).isBlocked
        )
        assertTrue(
            NotificationControlLogic.planAction(
                chat, NotificationAction.OPEN
            ).isExecutable
        )
    }

    @Test
    fun `pick one notification stops on ambiguity`() {
        val items = listOf(
            item("1", "com.whatsapp", "Rahul", "hi", 100),
            item("2", "com.whatsapp", "Amit", "hi", 200)
        )
        val (picked, question) =
            NotificationControlLogic.pickOne(items, "whatsapp")
        assertNull(picked)
        assertTrue(question.contains("Kaun si"))
        val (single, _) = NotificationControlLogic.pickOne(
            items.take(1), "whatsapp"
        )
        assertNotNull(single)
    }

    // -- Clipboard / share safety ---------------------------------------

    @Test
    fun `clipboard secrets are refused safe text passes`() {
        assertFalse(
            NotificationControlLogic
                .clipboardVerdict("482910").allowed
        )
        assertFalse(
            NotificationControlLogic.clipboardVerdict(
                "4111 1111 1111 1111"
            ).allowed
        )
        assertFalse(
            NotificationControlLogic.clipboardVerdict(
                "key AIzaSyA1234567890abcdef"
            ).allowed
        )
        val safe = NotificationControlLogic.clipboardVerdict(
            "kal 5 baje milte hain"
        )
        assertTrue(safe.allowed)
        assertEquals("kal 5 baje milte hain", safe.text)
    }

    @Test
    fun `share intent blocks secrets shares safe text`() {
        assertNull(
            NotificationControlLogic
                .shareTextIntent("OTP is 482910")
        )
        val intent = NotificationControlLogic.shareTextIntent(
            "hello dost", subject = "Hi"
        )
        assertNotNull(intent)
        assertEquals(
            "hello dost",
            intent!!.extras["android.intent.extra.TEXT"]
        )
        assertTrue(
            NotificationControlLogic.sharePlan("hello")
                .requiresConfirmation
        )
    }

    // -- Social: package map, header verify, engagement guard ------------

    @Test
    fun `social package map resolves aliases longest first`() {
        assertEquals(
            SocialApp.WHATSAPP,
            SocialAppControllerLogic.resolveApp("whatsapp kholo")
        )
        assertEquals(
            SocialApp.WHATSAPP_BUSINESS,
            SocialAppControllerLogic
                .resolveApp("whatsapp business")
        )
        assertEquals(
            SocialApp.INSTAGRAM,
            SocialAppControllerLogic.resolveApp("insta")
        )
        assertEquals(
            SocialApp.MESSENGER,
            SocialAppControllerLogic.resolveApp("messenger")
        )
        assertNull(
            SocialAppControllerLogic.resolveApp("calculator")
        )
        assertEquals(
            "com.whatsapp",
            SocialApp.WHATSAPP.packageName
        )
    }

    @Test
    fun `chat header verification match mismatch unreadable`() {
        val match = SocialAppControllerLogic.verifyChatHeader(
            "Rahul Sharma", listOf("Rahul Sharma", "online")
        )
        assertTrue(match.mayType)
        // Phonetic header spelling still matches.
        assertTrue(
            SocialAppControllerLogic.verifyChatHeader(
                "Vikash Kushwaha", listOf("Vikas Kushwaha")
            ).mayType
        )
        // Wrong person with same first name must not pass.
        val mismatch = SocialAppControllerLogic.verifyChatHeader(
            "Rahul Sharma", listOf("Rahul Verma", "online")
        )
        assertFalse(mismatch.mayType)
        assertEquals(
            SocialAppControllerLogic.HeaderVerdict.MISMATCH,
            mismatch.verdict
        )
        val unreadable = SocialAppControllerLogic
            .verifyChatHeader("Rahul Sharma", emptyList())
        assertFalse(unreadable.mayType)
        // Number header matches by last-4.
        assertTrue(
            SocialAppControllerLogic.verifyChatHeader(
                "Rahul Sharma", listOf("+91 98123 44321"),
                expectedPhoneLast4 = "4321"
            ).mayType
        )
    }

    @Test
    fun `engagement is explicit only`() {
        // Model-invented like: blocked.
        assertTrue(
            SocialAppControllerLogic.engagementPlan(
                SocialApp.INSTAGRAM, SocialEngagement.LIKE,
                userWording = "photo dekho",
                explicitUserRequest = false
            ).isBlocked
        )
        // Explicit flag but wording does not name the action.
        assertTrue(
            SocialAppControllerLogic.engagementPlan(
                SocialApp.INSTAGRAM, SocialEngagement.FOLLOW,
                userWording = "ye profile kholo",
                explicitUserRequest = true
            ).isBlocked
        )
        // Explicit + named: planned, still confirm-first.
        val like = SocialAppControllerLogic.engagementPlan(
            SocialApp.INSTAGRAM, SocialEngagement.LIKE,
            userWording = "is photo ko like karo",
            explicitUserRequest = true
        )
        assertFalse(like.isBlocked)
        assertTrue(like.requiresConfirmation)
        // Comment needs text; secret text blocked.
        assertTrue(
            SocialAppControllerLogic.engagementPlan(
                SocialApp.INSTAGRAM, SocialEngagement.COMMENT,
                userWording = "comment karo",
                explicitUserRequest = true, text = ""
            ).isBlocked
        )
    }

    @Test
    fun `social draft verifies header and send is separate`() {
        val draft = SocialAppControllerLogic.draftMessagePlan(
            SocialApp.WHATSAPP, "Rahul Sharma", "kal milte hain"
        )
        assertEquals(
            "VERIFY", draft.steps.first().kind.name
        )
        assertTrue(draft.requiresConfirmation)
        assertTrue(
            SocialAppControllerLogic.sendStep(
                SocialApp.WHATSAPP, explicitSendRequest = false
            ).isBlocked
        )
        assertTrue(
            SocialAppControllerLogic.sendStep(
                SocialApp.WHATSAPP, explicitSendRequest = true
            ).isExecutable
        )
        assertTrue(
            SocialAppControllerLogic.tabPlan(
                SocialApp.INSTAGRAM, "reels"
            ).isExecutable
        )
        assertTrue(
            SocialAppControllerLogic.tabPlan(
                SocialApp.WHATSAPP, "reels"
            ).isBlocked
        )
    }

    // -- Browser: URL build, verify, password block -----------------------

    @Test
    fun `browser url normalisation and scheme blocks`() {
        assertEquals(
            "https://example.com/path",
            BrowserControllerLogic.normalizeUrl("example.com/path")
        )
        assertEquals(
            "https://example.com",
            BrowserControllerLogic
                .normalizeUrl("http://example.com")
        )
        assertNull(
            BrowserControllerLogic
                .normalizeUrl("javascript:alert(1)")
        )
        assertNull(
            BrowserControllerLogic.normalizeUrl("file:///etc/passwd")
        )
        assertNull(
            BrowserControllerLogic.normalizeUrl(
                "https://user:pass@example.com"
            )
        )
        assertNull(
            BrowserControllerLogic.normalizeUrl("just some words")
        )
        assertTrue(
            BrowserControllerLogic.openPlan("javascript:alert(1)")
                .isBlocked
        )
        val search = BrowserControllerLogic.openPlan(
            "class 10 maths notes"
        )
        assertFalse(search.isBlocked)
        assertTrue(
            search.steps.first().target
                .contains("google.com/search")
        )
    }

    @Test
    fun `browser page verification by host and title`() {
        assertTrue(
            BrowserControllerLogic.verifyPage(
                "https://example.com/a",
                "https://www.example.com/a",
                actualTitle = "Example Domain",
                expectedTitleFragment = "example"
            ).mayInteract
        )
        assertFalse(
            BrowserControllerLogic.verifyPage(
                "https://example.com",
                "https://evil-example.com"
            ).mayInteract
        )
        assertEquals(
            BrowserControllerLogic.PageVerdict.UNREADABLE,
            BrowserControllerLogic.verifyPage(
                "https://example.com", ""
            ).verdict
        )
        assertFalse(
            BrowserControllerLogic.verifyPage(
                "https://example.com",
                "https://example.com",
                actualTitle = "Login",
                expectedTitleFragment = "Dashboard"
            ).mayInteract
        )
    }

    @Test
    fun `browser password fields and payment clicks blocked`() {
        assertTrue(
            BrowserControllerLogic.isPasswordField("Password")
        )
        assertTrue(
            BrowserControllerLogic.isPasswordField("Enter OTP")
        )
        assertFalse(
            BrowserControllerLogic.isPasswordField("Search")
        )
        val fill = BrowserControllerLogic.fillFormPlan(
            listOf(
                BrowserControllerLogic.FormField("Name", "Vikash"),
                BrowserControllerLogic.FormField("Password", "x")
            ),
            "https://example.com/form"
        )
        assertTrue(fill.isBlocked)
        val okFill = BrowserControllerLogic.fillFormPlan(
            listOf(
                BrowserControllerLogic.FormField("Name", "Vikash")
            ),
            "https://example.com/form"
        )
        assertFalse(okFill.isBlocked)
        assertTrue(okFill.requiresConfirmation)
        assertTrue(
            BrowserControllerLogic.clickPlan(
                "Place order", "https://shop.example.com"
            ).isBlocked
        )
        assertFalse(
            BrowserControllerLogic.clickPlan(
                "Read more", "https://example.com"
            ).isBlocked
        )
    }

    // -- Everyday: media, maps, calendar, shopping stop -------------------

    @Test
    fun `youtube search play and skip ad detection`() {
        val plan = EverydayAppsLogic.youtubeSearchPlayPlan(
            "lofi beats"
        )
        assertFalse(plan.isBlocked)
        assertEquals(
            "com.google.android.youtube",
            plan.steps.first().intent!!.packageName
        )
        assertTrue(
            EverydayAppsLogic.isSkipAdVisible(
                listOf("Skip ad", "0:05")
            )
        )
        assertFalse(
            EverydayAppsLogic.isSkipAdVisible(listOf("0:05"))
        )
        // Skip planned only when the button is actually visible.
        assertTrue(
            EverydayAppsLogic.playbackPlan(
                EverydayAppsLogic.PlaybackAction.SKIP_AD,
                skipAdVisible = false
            ).isBlocked
        )
        assertTrue(
            EverydayAppsLogic.playbackPlan(
                EverydayAppsLogic.PlaybackAction.SKIP_AD,
                skipAdVisible = true
            ).isExecutable
        )
        assertTrue(
            EverydayAppsLogic.isAdPlaying(
                listOf("Ad will end in 0:12")
            )
        )
    }

    @Test
    fun `maps and calendar intents validate`() {
        val intents = EverydayAppsLogic.mapsNavIntents(
            "Gorakhpur station",
            EverydayAppsLogic.TravelMode.WALKING
        )
        assertEquals(2, intents.size)
        assertTrue(intents[0].uri!!.contains("mode=w"))
        assertTrue(
            EverydayAppsLogic.mapsNavPlan("").isBlocked
        )
        val draft = EverydayAppsLogic.CalendarEventDraft(
            title = "Maths test",
            beginMs = 1_000_000L, endMs = 4_600_000L
        )
        assertNull(EverydayAppsLogic.validateEvent(draft))
        assertNotNull(EverydayAppsLogic.createEventIntent(draft))
        assertTrue(
            EverydayAppsLogic.createEventPlan(
                draft.copy(endMs = 500_000L)
            ).isBlocked
        )
        // Delete needs explicit request.
        assertTrue(
            EverydayAppsLogic.deleteEventPlan(
                5, "Maths test", explicitUserRequest = false
            ).isBlocked
        )
    }

    @Test
    fun `shopping hard stops before checkout and payment`() {
        assertEquals(
            EverydayAppsLogic.ShoppingStage.CHECKOUT,
            EverydayAppsLogic.detectShoppingStage(
                listOf("Order summary", "Place order")
            )
        )
        assertEquals(
            EverydayAppsLogic.ShoppingStage.PAYMENT,
            EverydayAppsLogic.detectShoppingStage(
                listOf("Your cart", "Pay now", "UPI ID")
            )
        )
        assertEquals(
            EverydayAppsLogic.ShoppingStage.OTP_OR_PIN,
            EverydayAppsLogic.detectShoppingStage(
                listOf("Enter OTP to verify payment")
            )
        )
        // Guard blocks at checkout even with no tap intended.
        assertTrue(
            EverydayAppsLogic.shoppingGuardPlan(
                listOf("Checkout", "Delivery address")
            ).isBlocked
        )
        // Dangerous tap blocked even on a browsing screen.
        assertTrue(
            EverydayAppsLogic.shoppingGuardPlan(
                listOf("Product page", "Add to cart"),
                intendedTapLabel = "Buy now"
            ).isBlocked
        )
        // Browsing/cart stage passes the guard.
        assertFalse(
            EverydayAppsLogic.shoppingGuardPlan(
                listOf("Your cart", "Add to cart"),
                intendedTapLabel = "Add to cart"
            ).isBlocked
        )
        assertEquals(
            EverydayAppsLogic.ShoppingStage.BROWSING,
            EverydayAppsLogic.detectShoppingStage(
                listOf("Shoes", "Rs.999", "Add to wishlist")
            )
        )
    }

    @Test
    fun `notes and files guards`() {
        assertTrue(
            EverydayAppsLogic.noteDraftPlan(
                "Secret", "mera OTP is 482910"
            ).isBlocked
        )
        assertFalse(
            EverydayAppsLogic.noteDraftPlan(
                "Homework", "maths chapter 5"
            ).isBlocked
        )
        assertTrue(
            EverydayAppsLogic.filePlan(
                EverydayAppsLogic.FileAction.DELETE,
                "photo.jpg", explicitUserRequest = false
            ).isBlocked
        )
        assertTrue(
            EverydayAppsLogic.filePlan(
                EverydayAppsLogic.FileAction.OPEN,
                "/system/build.prop",
                explicitUserRequest = true
            ).isBlocked
        )
        assertFalse(
            EverydayAppsLogic.safePreview(
                "OTP is 482910 hello"
            ).contains("482910")
        )
    }
}
