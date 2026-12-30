package com.shadow.agent.everyday

import com.shadow.agent.accessibility.ReliabilityLogic
import com.shadow.agent.control.ActionPlan
import com.shadow.agent.control.ControlStep
import com.shadow.agent.control.ControlStepKind
import com.shadow.agent.superassistant.SuperAssistantLogic
import java.net.URLEncoder

/**
 * Everyday apps logic (v1.5.20 slice B): YouTube/music, maps,
 * calendar, notes, files and shopping. Pure planning/intent
 * specs; parent executes and verifies on screen.
 *
 * Hard guards:
 * - Shopping stops BEFORE checkout/payment, always: detecting a
 *   checkout, payment, OTP or place-order screen is a hard stop
 *   with a hand-over message, even if the user said "order karo"
 *   (they tap the final button themselves).
 * - Calendar delete/edit and file delete/share confirm first;
 *   notes/files content is redacted before it reaches the model.
 * - Skip-ad only taps a visible "Skip ad" control; no ad-block
 *   tricks, no seeking past unskippable ads.
 */

object EverydayAppsLogic {

    // ---- YouTube / music ----------------------------------------------

    const val YOUTUBE_PACKAGE = "com.google.android.youtube"
    const val YT_MUSIC_PACKAGE = "com.google.android.apps.youtube.music"
    const val SPOTIFY_PACKAGE = "com.spotify.music"

    /** YouTube search intent (reuses the existing builder). */
    fun youtubeSearchIntent(
        query: String
    ): ReliabilityLogic.IntentSpec? =
        ReliabilityLogic.youtubeSearch(query)

    /**
     * Search-and-play plan: search, read results, tap the first
     * result whose title matches the query tokens, verify the
     * player. [autoPlayFirst] false = stop at results for choice.
     */
    fun youtubeSearchPlayPlan(
        query: String,
        autoPlayFirst: Boolean = true
    ): ActionPlan {
        val clean = query.trim()
        val intent = youtubeSearchIntent(clean)
            ?: return ActionPlan.blocked("Kya chalana hai — " +
                "gaana/video ka naam batao.")
        val steps = mutableListOf(
            ControlStep(
                ControlStepKind.OPEN_INTENT,
                "YouTube search: $clean",
                target = clean,
                intent = intent
            ),
            ControlStep(
                ControlStepKind.WAIT_FOR,
                "Wait for results",
                target = "search_results"
            ),
            ControlStep(
                ControlStepKind.READ_SCREEN,
                "Read result titles",
                target = "search_results"
            )
        )
        if (autoPlayFirst) {
            steps += ControlStep(
                ControlStepKind.TAP_LABEL,
                "Tap best matching result",
                target = "result_matching:$clean"
            )
            steps += ControlStep(
                ControlStepKind.VERIFY,
                "Verify player is playing",
                target = "video_player"
            )
        }
        return ActionPlan.of(
            steps = steps,
            verification = if (autoPlayFirst) {
                "Player chal raha hai aur title \"$clean\" se " +
                    "milta hai."
            } else {
                "Search results dikh rahe hain; kuch play " +
                    "nahi hua."
            },
            summary = "YouTube: $clean"
        )
    }

    /** Music search plan for a named app (default YouTube Music). */
    fun musicSearchPlayPlan(
        query: String,
        appPackage: String = YT_MUSIC_PACKAGE
    ): ActionPlan {
        val clean = query.trim()
        if (clean.isEmpty()) {
            return ActionPlan.blocked("Kaun sa gaana chalana hai?")
        }
        val known = setOf(
            YT_MUSIC_PACKAGE, SPOTIFY_PACKAGE, YOUTUBE_PACKAGE
        )
        if (appPackage !in known) {
            return ActionPlan.blocked(
                "Music app pehchana nahi ($appPackage)."
            )
        }
        return ActionPlan.of(
            steps = listOf(
                ControlStep(
                    ControlStepKind.OPEN_APP,
                    "Open music app",
                    target = appPackage
                ),
                ControlStep(
                    ControlStepKind.TAP_LABEL,
                    "Tap search",
                    target = "Search"
                ),
                ControlStep(
                    ControlStepKind.TYPE_TEXT,
                    "Type song query",
                    target = "search_field",
                    text = clean
                ),
                ControlStep(
                    ControlStepKind.WAIT_FOR,
                    "Wait for results",
                    target = "search_results"
                ),
                ControlStep(
                    ControlStepKind.TAP_LABEL,
                    "Tap best matching song",
                    target = "result_matching:$clean"
                ),
                ControlStep(
                    ControlStepKind.VERIFY,
                    "Verify playback",
                    target = "now_playing"
                )
            ),
            verification = "Now-playing me \"$clean\" se milta " +
                "gaana chal raha hai.",
            summary = "Play: $clean"
        )
    }

    enum class PlaybackAction {
        PLAY, PAUSE, NEXT, PREVIOUS, SEEK_FORWARD, SEEK_BACK,
        SKIP_AD
    }

    /**
     * Playback control plan. Seek amounts clamp to 5..120s.
     * SKIP_AD is planned only when [skipAdVisible] (parent read
     * the screen and saw the button); otherwise it honestly
     * reports the ad cannot be skipped yet.
     */
    fun playbackPlan(
        action: PlaybackAction,
        seekSeconds: Int = 10,
        skipAdVisible: Boolean = false
    ): ActionPlan {
        if (action == PlaybackAction.SKIP_AD && !skipAdVisible) {
            return ActionPlan.blocked(
                "Skip ad button abhi dikh nahi raha — ad " +
                    "khatm hone ya button aane par skip karungi."
            )
        }
        val clampedSeek = seekSeconds.coerceIn(5, 120)
        val (label, target) = when (action) {
            PlaybackAction.PLAY -> "Tap play" to "Play"
            PlaybackAction.PAUSE -> "Tap pause" to "Pause"
            PlaybackAction.NEXT -> "Next track" to "Next"
            PlaybackAction.PREVIOUS -> "Previous track" to "Previous"
            PlaybackAction.SEEK_FORWARD ->
                "Seek forward ${clampedSeek}s" to
                    "seek_forward:$clampedSeek"
            PlaybackAction.SEEK_BACK ->
                "Seek back ${clampedSeek}s" to
                    "seek_back:$clampedSeek"
            PlaybackAction.SKIP_AD -> "Tap Skip ad" to
                "Skip ad|Skip Ads|Skip"
        }
        return ActionPlan.of(
            steps = listOf(
                ControlStep(
                    ControlStepKind.TAP_LABEL, label,
                    target = target
                ),
                ControlStep(
                    ControlStepKind.VERIFY,
                    "Verify playback state",
                    target = "now_playing"
                )
            ),
            verification = "Playback state badla hua dikh raha hai.",
            summary = label
        )
    }

    /** True when visible labels show a skippable ad. */
    fun isSkipAdVisible(visibleLabels: List<String>): Boolean =
        visibleLabels.any { label ->
            val lower = label.trim().lowercase()
            lower == "skip ad" || lower == "skip ads" ||
                lower.startsWith("skip ad")
        }

    /** True when the screen looks like an ad is playing. */
    fun isAdPlaying(visibleLabels: List<String>): Boolean =
        visibleLabels.any { label ->
            val lower = label.trim().lowercase()
            lower.contains("ad will end") ||
                lower.contains("your video will begin") ||
                lower == "ad" || lower.startsWith("ad ·") ||
                lower.contains("skip ad in")
        }

    // ---- Maps -----------------------------------------------------------

    enum class TravelMode(val googleValue: String) {
        DRIVING("d"), WALKING("w"), TRANSIT("r"), BICYCLING("b")
    }

    /**
     * Navigation intent: google.navigation: with mode, falling
     * back to the web directions URL (existing builders) when the
     * Maps app is absent — parent tries in list order.
     */
    fun mapsNavIntents(
        destination: String,
        mode: TravelMode = TravelMode.DRIVING
    ): List<ReliabilityLogic.IntentSpec> {
        val clean = destination.trim()
        if (clean.isEmpty()) return emptyList()
        val encoded = URLEncoder.encode(clean, "UTF-8")
        return listOf(
            ReliabilityLogic.IntentSpec(
                action = "android.intent.action.VIEW",
                uri = "google.navigation:q=$encoded" +
                    "&mode=${mode.googleValue}",
                packageName = "com.google.android.apps.maps"
            ),
            ReliabilityLogic.mapsNavigateFallback(clean)
        )
    }

    fun mapsNavPlan(
        destination: String,
        mode: TravelMode = TravelMode.DRIVING
    ): ActionPlan {
        val intents = mapsNavIntents(destination, mode)
        if (intents.isEmpty()) {
            return ActionPlan.blocked("Kahan jana hai — jagah " +
                "ka naam batao.")
        }
        return ActionPlan.of(
            steps = listOf(
                ControlStep(
                    ControlStepKind.OPEN_INTENT,
                    "Start navigation to ${destination.trim()}",
                    target = destination.trim(),
                    intent = intents.first()
                ),
                ControlStep(
                    ControlStepKind.VERIFY,
                    "Verify route/destination",
                    target = destination.trim()
                )
            ),
            verification = "Maps me ${destination.trim()} ka " +
                "route dikh raha hai.",
            summary = "Navigate: ${destination.trim()}"
        )
    }

    /** Place search (not navigation): geo: query intent. */
    fun mapsSearchIntent(
        place: String
    ): ReliabilityLogic.IntentSpec? {
        val clean = place.trim()
        if (clean.isEmpty()) return null
        return ReliabilityLogic.IntentSpec(
            action = "android.intent.action.VIEW",
            uri = "geo:0,0?q=" + URLEncoder.encode(clean, "UTF-8"),
            packageName = "com.google.android.apps.maps"
        )
    }

    // ---- Calendar --------------------------------------------------------

    /**
     * Calendar event draft. Times are epoch millis computed by the
     * parent (ReliabilityLogic.calendarBeginMillis); this logic
     * only validates ordering/duration and builds the intent spec.
     * Extras use CalendarContract.Events column names; parent maps
     * beginTime/endTime to long extras (IntentSpec is String-only,
     * flagged in the report).
     */
    data class CalendarEventDraft(
        val title: String,
        val beginMs: Long,
        val endMs: Long,
        val description: String = "",
        val location: String = "",
        val allDay: Boolean = false
    )

    fun validateEvent(draft: CalendarEventDraft): String? = when {
        draft.title.isBlank() -> "Event ka title khaali hai."
        draft.beginMs <= 0 -> "Event ka time samajh nahi aaya."
        draft.endMs <= draft.beginMs ->
            "Event ka end time start se pehle hai."
        draft.endMs - draft.beginMs > MAX_EVENT_MS ->
            "Event bahut lamba hai (7 din se zyada) — confirm karo."
        SuperAssistantLogic.redactNotificationText(draft.title) !=
            draft.title ->
            "Title me secret jaisa kuch hai — event roka."
        else -> null
    }

    const val MAX_EVENT_MS = 7L * 24 * 60 * 60 * 1000

    /** Insert-event intent (system editor; user taps Save). */
    fun createEventIntent(
        draft: CalendarEventDraft
    ): ReliabilityLogic.IntentSpec? {
        if (validateEvent(draft) != null) return null
        val extras = mutableMapOf(
            "__mime_type" to "vnd.android.cursor.item/event",
            "title" to draft.title.trim(),
            "beginTime" to draft.beginMs.toString(),
            "endTime" to draft.endMs.toString(),
            "allDay" to if (draft.allDay) "1" else "0"
        )
        if (draft.description.isNotBlank()) {
            extras["description"] = draft.description.trim()
        }
        if (draft.location.isNotBlank()) {
            extras["eventLocation"] = draft.location.trim()
        }
        return ReliabilityLogic.IntentSpec(
            action = "android.intent.action.INSERT",
            uri = "content://com.android.calendar/events",
            extras = extras
        )
    }

    fun createEventPlan(draft: CalendarEventDraft): ActionPlan {
        val error = validateEvent(draft)
        if (error != null) return ActionPlan.blocked(error)
        return ActionPlan.of(
            steps = listOf(
                ControlStep(
                    ControlStepKind.OPEN_INTENT,
                    "Open calendar editor: ${draft.title.trim()}",
                    intent = createEventIntent(draft)
                )
            ),
            verification = "Calendar editor me event dikh raha " +
                "hai; user Save tap karega.",
            summary = "Calendar: ${draft.title.trim()}",
            requiresConfirmation = true
        )
    }

    /** Edit-event intent for an existing event id (confirm-first). */
    fun editEventPlan(
        eventId: Long,
        draft: CalendarEventDraft
    ): ActionPlan {
        if (eventId <= 0) {
            return ActionPlan.blocked("Event id sahi nahi hai.")
        }
        val error = validateEvent(draft)
        if (error != null) return ActionPlan.blocked(error)
        return ActionPlan.of(
            steps = listOf(
                ControlStep(
                    ControlStepKind.OPEN_INTENT,
                    "Open calendar editor (edit)",
                    intent = ReliabilityLogic.IntentSpec(
                        action = "android.intent.action.EDIT",
                        uri = "content://com.android.calendar/" +
                            "events/$eventId",
                        extras = mapOf(
                            "title" to draft.title.trim(),
                            "beginTime" to draft.beginMs.toString(),
                            "endTime" to draft.endMs.toString()
                        )
                    )
                )
            ),
            verification = "Editor me updated event dikh raha " +
                "hai; user Save tap karega.",
            summary = "Edit calendar event",
            requiresConfirmation = true
        )
    }

    /**
     * Delete is never planned as a silent provider delete: it
     * opens the event and asks, or blocks when the user did not
     * explicitly ask to delete this event.
     */
    fun deleteEventPlan(
        eventId: Long,
        title: String,
        explicitUserRequest: Boolean
    ): ActionPlan {
        if (eventId <= 0) {
            return ActionPlan.blocked("Event id sahi nahi hai.")
        }
        if (!explicitUserRequest) {
            return ActionPlan.blocked(
                "Calendar event delete sirf user ke saaf kehne " +
                    "par hoga."
            )
        }
        return ActionPlan.of(
            steps = listOf(
                ControlStep(
                    ControlStepKind.OPEN_INTENT,
                    "Open event: $title",
                    intent = ReliabilityLogic.IntentSpec(
                        action = "android.intent.action.VIEW",
                        uri = "content://com.android.calendar/" +
                            "events/$eventId"
                    )
                ),
                ControlStep(
                    ControlStepKind.TAP_LABEL,
                    "Tap Delete in event screen",
                    target = "Delete"
                )
            ),
            verification = "Event calendar se hat gaya; " +
                "confirmation dialog user ne approve kiya.",
            summary = "Delete calendar event: $title",
            requiresConfirmation = true
        )
    }

    // ---- Notes / files ----------------------------------------------------

    /**
     * Note draft plan (share/create via ACTION_SEND text/plain so
     * any notes app can receive it). Content redacted first;
     * secret-bearing notes are blocked, not redacted-and-saved.
     */
    fun noteDraftPlan(title: String, body: String): ActionPlan {
        val cleanBody = body.trim()
        if (cleanBody.isEmpty()) {
            return ActionPlan.blocked("Note khaali hai.")
        }
        if (SuperAssistantLogic.redactNotificationText(cleanBody) !=
            cleanBody
        ) {
            return ActionPlan.blocked(
                "Note me OTP/secret jaisa kuch hai — save " +
                    "nahi karungi."
            )
        }
        val text = if (title.isBlank()) {
            cleanBody
        } else {
            title.trim() + "\n\n" + cleanBody
        }
        return ActionPlan.of(
            steps = listOf(
                ControlStep(
                    ControlStepKind.OPEN_INTENT,
                    "Send note to notes app",
                    intent = ReliabilityLogic.IntentSpec(
                        action = "android.intent.action.SEND",
                        extras = mapOf(
                            "__mime_type" to "text/plain",
                            "android.intent.extra.TEXT" to text,
                            "android.intent.extra.SUBJECT" to
                                title.trim()
                        )
                    )
                )
            ),
            verification = "Notes app/chooser khula hai; user " +
                "save confirm karega.",
            summary = "Note: ${title.trim().ifEmpty { "untitled" }}",
            requiresConfirmation = true
        )
    }

    /** Safe one-line preview of a note/file text for the model. */
    fun safePreview(text: String, maxChars: Int = 200): String =
        SuperAssistantLogic.redactNotificationText(text.trim())
            .replace(Regex("""\s+"""), " ")
            .take(maxChars.coerceIn(20, 1000))

    enum class FileAction { OPEN, SHARE, DELETE, RENAME }

    /**
     * File action plan. Delete/rename/share confirm first and
     * need an explicit request; paths outside user storage
     * (system dirs) are refused outright.
     */
    fun filePlan(
        action: FileAction,
        fileName: String,
        mimeType: String = "*/*",
        explicitUserRequest: Boolean = false
    ): ActionPlan {
        val name = fileName.trim()
        if (name.isEmpty()) {
            return ActionPlan.blocked("Kaun si file?")
        }
        val lower = name.lowercase()
        if (lower.startsWith("/system") ||
            lower.startsWith("/data/data") ||
            lower.contains("/../")
        ) {
            return ActionPlan.blocked(
                "System/app-private file par haath nahi lagaungi."
            )
        }
        if (action != FileAction.OPEN && !explicitUserRequest) {
            return ActionPlan.blocked(
                "File ${action.name.lowercase()} sirf user ke " +
                    "saaf kehne par hoga."
            )
        }
        return ActionPlan.of(
            steps = listOf(
                ControlStep(
                    ControlStepKind.SYSTEM_ACTION,
                    "File ${action.name.lowercase()}: $name",
                    target = "file_${action.name.lowercase()}:" +
                        "$name|$mimeType"
                )
            ),
            verification = when (action) {
                FileAction.OPEN -> "File khuli hui dikh rahi hai."
                FileAction.SHARE -> "Share sheet khuli hai."
                FileAction.DELETE -> "File list se hat gayi."
                FileAction.RENAME -> "Naya naam list me dikh raha hai."
            },
            summary = "File ${action.name.lowercase()}: $name",
            requiresConfirmation = action != FileAction.OPEN
        )
    }

    // ---- Shopping hard-stop ------------------------------------------------

    enum class ShoppingStage {
        BROWSING, CART, CHECKOUT, PAYMENT, OTP_OR_PIN,
        ORDER_CONFIRMATION, UNKNOWN
    }

    private val PAYMENT_MARKERS = listOf(
        "pay now", "make payment", "payment method",
        "card number", "upi id", "net banking", "pay ₹",
        "pay rs", "complete payment", "proceed to pay"
    )
    private val CHECKOUT_MARKERS = listOf(
        "checkout", "place order", "confirm order",
        "order summary", "delivery address", "proceed to buy",
        "buy now", "complete purchase", "review order"
    )
    private val OTP_MARKERS = listOf(
        "enter otp", "otp verification", "enter pin",
        "upi pin", "enter cvv", "3d secure", "verify payment"
    )
    private val CART_MARKERS = listOf(
        "add to cart", "your cart", "shopping cart",
        "proceed to checkout", "cart subtotal"
    )
    private val CONFIRMED_MARKERS = listOf(
        "order placed", "order confirmed", "thank you for your order",
        "order successful"
    )

    /**
     * Classify a shopping screen from its visible labels/text.
     * Order matters: OTP/payment beats checkout beats cart, so a
     * payment sheet over a cart still hard-stops.
     */
    fun detectShoppingStage(
        visibleTexts: List<String>
    ): ShoppingStage {
        val haystack = visibleTexts.joinToString(" ")
            .lowercase()
        if (haystack.isBlank()) return ShoppingStage.UNKNOWN
        return when {
            CONFIRMED_MARKERS.any { haystack.contains(it) } ->
                ShoppingStage.ORDER_CONFIRMATION
            OTP_MARKERS.any { haystack.contains(it) } ->
                ShoppingStage.OTP_OR_PIN
            PAYMENT_MARKERS.any { haystack.contains(it) } ->
                ShoppingStage.PAYMENT
            CHECKOUT_MARKERS.any { haystack.contains(it) } ->
                ShoppingStage.CHECKOUT
            CART_MARKERS.any { haystack.contains(it) } ->
                ShoppingStage.CART
            else -> ShoppingStage.BROWSING
        }
    }

    /** Stages where Nova must stop and hand over, unconditionally. */
    fun isHardStopStage(stage: ShoppingStage): Boolean =
        stage == ShoppingStage.CHECKOUT ||
            stage == ShoppingStage.PAYMENT ||
            stage == ShoppingStage.OTP_OR_PIN

    /**
     * The shopping guard the parent runs before EVERY tap in a
     * shopping flow. Returns a blocked plan at/after checkout —
     * even on an explicit "order kar do", the final taps and any
     * payment/OTP entry are the user's own. Browsing/cart taps
     * (search, add to cart) pass with confirmation.
     */
    fun shoppingGuardPlan(
        visibleTexts: List<String>,
        intendedTapLabel: String = ""
    ): ActionPlan {
        val stage = detectShoppingStage(visibleTexts)
        if (isHardStopStage(stage)) {
            return ActionPlan.blocked(
                "Shopping ${stage.name.lowercase()} stage par " +
                    "hai — yahan se aage user khud karega. " +
                    "Payment/OTP/order button main nahi dabaaungi.",
                summary = "Shopping hard-stop: $stage"
            )
        }
        val tap = intendedTapLabel.trim().lowercase()
        val dangerousTap = (PAYMENT_MARKERS + CHECKOUT_MARKERS +
            OTP_MARKERS).any { tap.contains(it) }
        if (dangerousTap) {
            return ActionPlan.blocked(
                "\"$intendedTapLabel\" checkout/payment button " +
                    "hai — ye tap user khud karega.",
                summary = "Shopping hard-stop: tap"
            )
        }
        return ActionPlan.of(
            steps = listOf(
                ControlStep(
                    ControlStepKind.VERIFY,
                    "Shopping stage check: $stage",
                    target = stage.name
                )
            ),
            verification = "Stage $stage hai — checkout se " +
                "pehle hai, aage badh sakte hain.",
            summary = "Shopping stage: $stage"
        )
    }

    /**
     * Product search plan for a shopping app/site: search + read
     * results only. Price/cart actions are separate guarded steps.
     */
    fun shoppingSearchPlan(
        appPackage: String,
        query: String
    ): ActionPlan {
        val clean = query.trim()
        if (clean.isEmpty()) {
            return ActionPlan.blocked("Kya kharidna/dhundhna hai?")
        }
        return ActionPlan.of(
            steps = listOf(
                ControlStep(
                    ControlStepKind.OPEN_APP,
                    "Open shopping app",
                    target = appPackage
                ),
                ControlStep(
                    ControlStepKind.TAP_LABEL,
                    "Tap search",
                    target = "Search|Search for products"
                ),
                ControlStep(
                    ControlStepKind.TYPE_TEXT,
                    "Type product query",
                    target = "search_field",
                    text = clean
                ),
                ControlStep(
                    ControlStepKind.PRESS_ENTER,
                    "Submit search",
                    target = "search"
                ),
                ControlStep(
                    ControlStepKind.READ_SCREEN,
                    "Read results and prices",
                    target = "search_results"
                )
            ),
            verification = "Results/prices dikh rahe hain; " +
                "cart/checkout par kuch nahi gaya.",
            summary = "Shopping search: $clean"
        )
    }
}
