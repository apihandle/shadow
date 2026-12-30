package com.shadow.agent.device

import com.shadow.agent.accessibility.RawNode
import com.shadow.agent.accessibility.ReliabilityLogic
import com.shadow.agent.accessibility.VerifiedContract
import com.shadow.agent.orchestrator.ReceiptStatus

/**
 * Pure v1.5.20 device-settings logic (no Android APIs, JVM
 * unit-tested): settings deep-link / panel map for every
 * category, read-before-toggle decisions (already-in-state
 * means NO tap), OEM settings-search fallback plans, Quick
 * Settings tile plans, and volume / ringer / brightness /
 * device-health formatting.
 *
 * Android intent construction lives in DeviceSettingsIntents;
 * this file only produces [ReliabilityLogic.IntentSpec]s and
 * decisions the parent integration executes and verifies.
 */

/** Every settings category Nova can deep-link to. */
enum class SettingsCategory {
    ROOT, WIFI, MOBILE_DATA, BLUETOOTH, HOTSPOT, LOCATION, NFC,
    AIRPLANE_MODE, VPN, CAST, DISPLAY, SOUND, VOLUME,
    NOTIFICATIONS, DND, BATTERY, BATTERY_SAVER, APPS, APP_DETAILS,
    ACCESSIBILITY, SECURITY, PRIVACY, BIOMETRIC, LANGUAGE,
    DATE_TIME, STORAGE, ACCOUNTS, ABOUT, DEVELOPER, WALLPAPER,
    HOME_APP, DEFAULT_APPS, INPUT_METHOD, AUTOFILL, PRINTING,
    WRITE_SETTINGS, OVERLAY_PERMISSION, NOTIFICATION_LISTENER,
    USAGE_ACCESS, DND_POLICY_ACCESS, INSTALL_UNKNOWN_APPS,
    BATTERY_OPTIMIZATION, DEVICE_ADMIN
}

/**
 * Deep-link data for one category. [action] is the Settings
 * action string; [panelAction] is the API 29+ Settings.Panel
 * action when one exists (preferred: small overlay, no full
 * Settings trip). [searchTerms] feed the OEM search fallback.
 * [toggleKind] names the switch to read-before-toggle there.
 */
data class SettingsTarget(
    val category: SettingsCategory,
    val action: String,
    val panelAction: String? = null,
    val panelMinSdk: Int = 29,
    val searchTerms: List<String> = emptyList(),
    val toggleKind: String? = null,
    val needsPackageUri: Boolean = false
)

/** Read-before-toggle verdict; the heart of honest toggling. */
enum class ToggleDecision {
    /** State read and differs from desired: tap once, verify. */
    TAP_TO_CHANGE,

    /** State read and already desired: DO NOT tap. */
    ALREADY_IN_DESIRED_STATE,

    /**
     * Switch found but its state could not be read. Default is
     * to observe (see_screen / re-read) rather than blind-tap,
     * because a blind tap can turn a correct state wrong.
     */
    STATE_UNKNOWN_OBSERVE,

    /** No switch row found: run the OEM search fallback plan. */
    NOT_FOUND_SEARCH,

    /** Switch present but disabled (greyed out by policy/OEM). */
    BLOCKED_DISABLED
}

data class TogglePlan(
    val decision: ToggleDecision,
    val kind: String,
    val desiredState: Boolean,
    val currentState: Boolean?,
    /** Node to tap when [decision] is TAP_TO_CHANGE. */
    val node: RawNode?,
    val detail: String
) {
    /** Receipt when no tap is needed / possible. */
    fun receiptStatusOrNull(): ReceiptStatus? = when (decision) {
        ToggleDecision.ALREADY_IN_DESIRED_STATE ->
            ReceiptStatus.ALREADY_IN_DESIRED_STATE
        ToggleDecision.BLOCKED_DISABLED ->
            ReceiptStatus.BLOCKED_BY_SAFETY_GATE
        ToggleDecision.TAP_TO_CHANGE,
        ToggleDecision.STATE_UNKNOWN_OBSERVE,
        ToggleDecision.NOT_FOUND_SEARCH -> null
    }
}

/** One step of the OEM settings-search fallback. */
data class SettingsSearchStep(
    val toolHint: String,
    val instruction: String,
    val query: String = ""
)

/** One step of a Quick Settings tile toggle plan. */
data class QsTileStep(
    val toolHint: String,
    val instruction: String,
    val args: Map<String, String> = emptyMap()
)

enum class RingerMode(val audioManagerValue: Int) {
    SILENT(0), VIBRATE(1), NORMAL(2);

    companion object {
        fun fromAudioManagerValue(value: Int): RingerMode? =
            entries.firstOrNull { it.audioManagerValue == value }

        fun parse(raw: String?): RingerMode? =
            when (raw?.trim()?.lowercase()) {
                "silent", "mute", "chup" -> SILENT
                "vibrate", "vibration" -> VIBRATE
                "normal", "ring", "sound", "loud" -> NORMAL
                else -> null
            }
    }
}

data class VolumeState(
    val stream: String,
    val index: Int,
    val maxIndex: Int
) {
    val percent: Int
        get() = if (maxIndex <= 0) {
            0
        } else {
            (index.coerceIn(0, maxIndex) * 100 + maxIndex / 2) /
                maxIndex
        }
}

data class VolumePlan(
    val stream: String,
    val targetPercent: Int,
    val targetIndex: Int,
    val currentIndex: Int,
    val alreadyInDesiredState: Boolean
)

data class BrightnessPlan(
    val targetPercent: Int,
    val targetRaw: Int,
    val currentRaw: Int,
    val autoModeOn: Boolean,
    val alreadyInDesiredState: Boolean,
    /** True when WRITE_SETTINGS must be granted first. */
    val needsWriteSettingsPermission: Boolean
)

data class DeviceHealth(
    val batteryPercent: Int?,
    val charging: Boolean,
    /** e.g. "good" / "overheat" / "dead", null when unknown. */
    val batteryHealth: String? = null,
    val temperatureC: Float? = null,
    val storageFreeBytes: Long? = null,
    val storageTotalBytes: Long? = null,
    val ramFreeBytes: Long? = null,
    val ramTotalBytes: Long? = null
)

object DeviceSettingsController {

    // ---- Category map ------------------------------------------------

    private val TARGETS: Map<SettingsCategory, SettingsTarget> =
        listOf(
            SettingsTarget(
                SettingsCategory.ROOT,
                "android.settings.SETTINGS"
            ),
            SettingsTarget(
                SettingsCategory.WIFI,
                "android.settings.WIFI_SETTINGS",
                panelAction = "android.settings.panel.action.WIFI",
                searchTerms = listOf("Wi-Fi", "Wifi", "WLAN"),
                toggleKind = "wifi"
            ),
            SettingsTarget(
                SettingsCategory.MOBILE_DATA,
                "android.settings.WIRELESS_SETTINGS",
                panelAction =
                    "android.settings.panel.action." +
                        "INTERNET_CONNECTIVITY",
                searchTerms = listOf(
                    "Mobile data", "Mobile network", "SIM",
                    "Data usage"
                ),
                toggleKind = "mobile_data"
            ),
            SettingsTarget(
                SettingsCategory.BLUETOOTH,
                "android.settings.BLUETOOTH_SETTINGS",
                searchTerms = listOf("Bluetooth"),
                toggleKind = "bluetooth"
            ),
            SettingsTarget(
                SettingsCategory.HOTSPOT,
                "android.settings.WIRELESS_SETTINGS",
                searchTerms = listOf(
                    "Hotspot", "Portable hotspot", "Tethering"
                ),
                toggleKind = "hotspot"
            ),
            SettingsTarget(
                SettingsCategory.LOCATION,
                "android.settings.LOCATION_SOURCE_SETTINGS",
                searchTerms = listOf("Location", "GPS"),
                toggleKind = "location"
            ),
            SettingsTarget(
                SettingsCategory.NFC,
                "android.settings.NFC_SETTINGS",
                panelAction = "android.settings.panel.action.NFC",
                searchTerms = listOf("NFC"),
                toggleKind = "nfc"
            ),
            SettingsTarget(
                SettingsCategory.AIRPLANE_MODE,
                "android.settings.AIRPLANE_MODE_SETTINGS",
                searchTerms = listOf("Airplane mode", "Flight mode"),
                toggleKind = "airplane_mode"
            ),
            SettingsTarget(
                SettingsCategory.VPN,
                "android.settings.VPN_SETTINGS",
                searchTerms = listOf("VPN")
            ),
            SettingsTarget(
                SettingsCategory.CAST,
                "android.settings.CAST_SETTINGS",
                searchTerms = listOf("Cast", "Screen cast")
            ),
            SettingsTarget(
                SettingsCategory.DISPLAY,
                "android.settings.DISPLAY_SETTINGS",
                searchTerms = listOf(
                    "Display", "Brightness", "Dark theme"
                )
            ),
            SettingsTarget(
                SettingsCategory.SOUND,
                "android.settings.SOUND_SETTINGS",
                searchTerms = listOf("Sound", "Ringtone", "Volume")
            ),
            SettingsTarget(
                SettingsCategory.VOLUME,
                "android.settings.SOUND_SETTINGS",
                panelAction =
                    "android.settings.panel.action.VOLUME",
                searchTerms = listOf("Volume")
            ),
            SettingsTarget(
                SettingsCategory.NOTIFICATIONS,
                "android.settings.NOTIFICATION_SETTINGS",
                searchTerms = listOf("Notifications")
            ),
            SettingsTarget(
                SettingsCategory.DND,
                "android.settings.NOTIFICATION_SETTINGS",
                searchTerms = listOf(
                    "Do Not Disturb", "DND", "Focus mode"
                ),
                toggleKind = "dnd"
            ),
            SettingsTarget(
                SettingsCategory.BATTERY,
                "android.intent.action.POWER_USAGE_SUMMARY",
                searchTerms = listOf("Battery")
            ),
            SettingsTarget(
                SettingsCategory.BATTERY_SAVER,
                "android.settings.BATTERY_SAVER_SETTINGS",
                searchTerms = listOf(
                    "Battery Saver", "Power saving",
                    "Battery saver"
                ),
                toggleKind = "battery_saver"
            ),
            SettingsTarget(
                SettingsCategory.APPS,
                "android.settings.APPLICATION_SETTINGS",
                searchTerms = listOf("Apps", "Applications")
            ),
            SettingsTarget(
                SettingsCategory.APP_DETAILS,
                "android.settings.APPLICATION_DETAILS_SETTINGS",
                searchTerms = listOf("Apps"),
                needsPackageUri = true
            ),
            SettingsTarget(
                SettingsCategory.ACCESSIBILITY,
                "android.settings.ACCESSIBILITY_SETTINGS",
                searchTerms = listOf("Accessibility")
            ),
            SettingsTarget(
                SettingsCategory.SECURITY,
                "android.settings.SECURITY_SETTINGS",
                searchTerms = listOf(
                    "Security", "Screen lock", "Password"
                )
            ),
            SettingsTarget(
                SettingsCategory.PRIVACY,
                "android.settings.PRIVACY_SETTINGS",
                searchTerms = listOf("Privacy", "Permissions")
            ),
            SettingsTarget(
                SettingsCategory.BIOMETRIC,
                "android.settings.BIOMETRIC_ENROLL",
                searchTerms = listOf(
                    "Fingerprint", "Face unlock", "Biometrics"
                )
            ),
            SettingsTarget(
                SettingsCategory.LANGUAGE,
                "android.settings.LOCALE_SETTINGS",
                searchTerms = listOf(
                    "Language", "Languages", "Bhasha"
                )
            ),
            SettingsTarget(
                SettingsCategory.DATE_TIME,
                "android.settings.DATE_SETTINGS",
                searchTerms = listOf("Date", "Time", "Date & time")
            ),
            SettingsTarget(
                SettingsCategory.STORAGE,
                "android.settings.INTERNAL_STORAGE_SETTINGS",
                searchTerms = listOf("Storage")
            ),
            SettingsTarget(
                SettingsCategory.ACCOUNTS,
                "android.settings.SYNC_SETTINGS",
                searchTerms = listOf("Accounts", "Sync")
            ),
            SettingsTarget(
                SettingsCategory.ABOUT,
                "android.settings.DEVICE_INFO_SETTINGS",
                searchTerms = listOf("About phone", "About")
            ),
            SettingsTarget(
                SettingsCategory.DEVELOPER,
                "android.settings.APPLICATION_DEVELOPMENT_SETTINGS",
                searchTerms = listOf("Developer options")
            ),
            SettingsTarget(
                SettingsCategory.WALLPAPER,
                "android.intent.action.SET_WALLPAPER",
                searchTerms = listOf("Wallpaper")
            ),
            SettingsTarget(
                SettingsCategory.HOME_APP,
                "android.settings.HOME_SETTINGS",
                searchTerms = listOf("Home app", "Launcher")
            ),
            SettingsTarget(
                SettingsCategory.DEFAULT_APPS,
                "android.settings.MANAGE_DEFAULT_APPS_SETTINGS",
                searchTerms = listOf("Default apps")
            ),
            SettingsTarget(
                SettingsCategory.INPUT_METHOD,
                "android.settings.INPUT_METHOD_SETTINGS",
                searchTerms = listOf(
                    "Keyboard", "Input method", "Gboard"
                )
            ),
            SettingsTarget(
                SettingsCategory.AUTOFILL,
                "android.settings.REQUEST_SET_AUTOFILL_SERVICE",
                searchTerms = listOf("Autofill")
            ),
            SettingsTarget(
                SettingsCategory.PRINTING,
                "android.settings.ACTION_PRINT_SETTINGS",
                searchTerms = listOf("Printing", "Printer")
            ),
            SettingsTarget(
                SettingsCategory.WRITE_SETTINGS,
                "android.settings.action.MANAGE_WRITE_SETTINGS",
                searchTerms = listOf("Modify system settings"),
                needsPackageUri = true
            ),
            SettingsTarget(
                SettingsCategory.OVERLAY_PERMISSION,
                "android.settings.action.MANAGE_OVERLAY_PERMISSION",
                searchTerms = listOf("Display over other apps"),
                needsPackageUri = true
            ),
            SettingsTarget(
                SettingsCategory.NOTIFICATION_LISTENER,
                "android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS",
                searchTerms = listOf("Notification access")
            ),
            SettingsTarget(
                SettingsCategory.USAGE_ACCESS,
                "android.settings.USAGE_ACCESS_SETTINGS",
                searchTerms = listOf("Usage access")
            ),
            SettingsTarget(
                SettingsCategory.DND_POLICY_ACCESS,
                "android.settings.NOTIFICATION_POLICY_ACCESS_SETTINGS",
                searchTerms = listOf(
                    "Do Not Disturb access", "DND access"
                )
            ),
            SettingsTarget(
                SettingsCategory.INSTALL_UNKNOWN_APPS,
                "android.settings.MANAGE_UNKNOWN_APP_SOURCES",
                searchTerms = listOf("Install unknown apps"),
                needsPackageUri = true
            ),
            SettingsTarget(
                SettingsCategory.BATTERY_OPTIMIZATION,
                "android.settings.IGNORE_BATTERY_OPTIMIZATION_SETTINGS",
                searchTerms = listOf(
                    "Battery optimization", "Unrestricted"
                )
            ),
            SettingsTarget(
                SettingsCategory.DEVICE_ADMIN,
                "android.settings.DEVICE_ADMIN_SETTINGS",
                searchTerms = listOf("Device admin")
            )
        ).associateBy { it.category }

    fun targetFor(category: SettingsCategory): SettingsTarget =
        TARGETS.getValue(category)

    fun allCategories(): List<SettingsCategory> =
        SettingsCategory.entries

    /** Parses model/user words (English + Hinglish) to a category. */
    fun parseCategory(raw: String?): SettingsCategory? {
        val key = raw?.trim()?.lowercase()
            ?.replace('-', '_')?.replace(' ', '_')
            ?: return null
        return when (key) {
            "settings", "root", "main" -> SettingsCategory.ROOT
            "wifi", "wi_fi", "wlan" -> SettingsCategory.WIFI
            "mobile_data", "data", "internet", "cellular",
                "sim", "network" -> SettingsCategory.MOBILE_DATA
            "bluetooth", "bt" -> SettingsCategory.BLUETOOTH
            "hotspot", "tethering" -> SettingsCategory.HOTSPOT
            "location", "gps" -> SettingsCategory.LOCATION
            "nfc" -> SettingsCategory.NFC
            "airplane_mode", "flight_mode", "aeroplane" ->
                SettingsCategory.AIRPLANE_MODE
            "vpn" -> SettingsCategory.VPN
            "cast", "screen_cast" -> SettingsCategory.CAST
            "display", "brightness", "roshni", "screen",
                "dark_mode", "dark_theme" ->
                SettingsCategory.DISPLAY
            "sound", "awaaz", "ringtone" ->
                SettingsCategory.SOUND
            "volume", "sound_panel" -> SettingsCategory.VOLUME
            "notifications", "notification" ->
                SettingsCategory.NOTIFICATIONS
            "dnd", "do_not_disturb", "focus" ->
                SettingsCategory.DND
            "battery" -> SettingsCategory.BATTERY
            "battery_saver", "power_saving", "battery_bachao" ->
                SettingsCategory.BATTERY_SAVER
            "apps", "applications" -> SettingsCategory.APPS
            "app_details", "app_info" ->
                SettingsCategory.APP_DETAILS
            "accessibility" -> SettingsCategory.ACCESSIBILITY
            "security", "lock", "screen_lock" ->
                SettingsCategory.SECURITY
            "privacy", "permissions" -> SettingsCategory.PRIVACY
            "biometric", "fingerprint", "face_unlock" ->
                SettingsCategory.BIOMETRIC
            "language", "locale", "bhasha" ->
                SettingsCategory.LANGUAGE
            "date", "time", "datetime", "date_time" ->
                SettingsCategory.DATE_TIME
            "storage" -> SettingsCategory.STORAGE
            "accounts", "sync" -> SettingsCategory.ACCOUNTS
            "about", "about_phone" -> SettingsCategory.ABOUT
            "developer", "developer_options" ->
                SettingsCategory.DEVELOPER
            "wallpaper" -> SettingsCategory.WALLPAPER
            "home_app", "launcher" -> SettingsCategory.HOME_APP
            "default_apps" -> SettingsCategory.DEFAULT_APPS
            "input_method", "keyboard" ->
                SettingsCategory.INPUT_METHOD
            "autofill" -> SettingsCategory.AUTOFILL
            "printing", "printer" -> SettingsCategory.PRINTING
            "write_settings", "modify_system" ->
                SettingsCategory.WRITE_SETTINGS
            "overlay", "overlay_permission",
                "display_over_other_apps" ->
                SettingsCategory.OVERLAY_PERMISSION
            "notification_listener", "notification_access" ->
                SettingsCategory.NOTIFICATION_LISTENER
            "usage_access" -> SettingsCategory.USAGE_ACCESS
            "dnd_policy_access", "dnd_access" ->
                SettingsCategory.DND_POLICY_ACCESS
            "install_unknown_apps", "unknown_sources" ->
                SettingsCategory.INSTALL_UNKNOWN_APPS
            "battery_optimization", "unrestricted" ->
                SettingsCategory.BATTERY_OPTIMIZATION
            "device_admin" -> SettingsCategory.DEVICE_ADMIN
            else -> SettingsCategory.entries.firstOrNull {
                it.name.lowercase() == key
            }
        }
    }

    /**
     * Ordered intent fallback chain for a category: panel
     * (API 29+) -> deep link -> Settings root. The parent tries
     * each until one launches AND the foreground verifies; a
     * launched-but-unverified intent is never claimed as open.
     * [packageName] fills the `package:` URI for app-scoped
     * categories; without it those fall back to the app list.
     */
    fun deepLinkPlan(
        category: SettingsCategory,
        sdkInt: Int,
        packageName: String? = null
    ): List<ReliabilityLogic.IntentSpec> {
        val target = targetFor(category)
        val specs = mutableListOf<ReliabilityLogic.IntentSpec>()
        if (target.panelAction != null &&
            sdkInt >= target.panelMinSdk
        ) {
            specs += ReliabilityLogic.IntentSpec(
                action = target.panelAction
            )
        }
        if (target.needsPackageUri && packageName.isNullOrBlank()) {
            specs += ReliabilityLogic.IntentSpec(
                action = "android.settings.APPLICATION_SETTINGS"
            )
        } else {
            specs += ReliabilityLogic.IntentSpec(
                action = target.action,
                uri = if (target.needsPackageUri) {
                    "package:$packageName"
                } else {
                    null
                }
            )
        }
        if (category != SettingsCategory.ROOT) {
            specs += ReliabilityLogic.IntentSpec(
                action = "android.settings.SETTINGS"
            )
        }
        return specs.distinctBy { it.action + "|" + it.uri }
    }

    // ---- Read-before-toggle -------------------------------------------

    /** Switch-row labels per toggle kind (QS + Settings rows). */
    private val TOGGLE_LABELS: Map<String, List<String>> = mapOf(
        "wifi" to listOf("wi-fi", "wifi", "wlan"),
        "mobile_data" to listOf(
            "mobile data", "internet", "cellular data", "data"
        ),
        "bluetooth" to listOf("bluetooth"),
        "hotspot" to listOf(
            "hotspot", "portable hotspot", "tethering",
            "wi-fi hotspot", "wifi hotspot"
        ),
        "location" to listOf("location", "gps"),
        "nfc" to listOf("nfc"),
        "airplane_mode" to listOf(
            "airplane mode", "flight mode", "aeroplane mode"
        ),
        "dnd" to listOf(
            "do not disturb", "dnd", "focus mode"
        ),
        "battery_saver" to listOf(
            "battery saver", "power saving", "use battery saver",
            "battery saving mode"
        ),
        "dark_theme" to listOf("dark theme", "dark mode"),
        "auto_rotate" to listOf(
            "auto-rotate", "auto rotate", "rotate screen"
        ),
        "flashlight" to listOf("flashlight", "torch")
    )

    fun toggleLabels(kind: String): List<String> =
        TOGGLE_LABELS[kind.lowercase()] ?: listOf(
            kind.lowercase().replace('_', ' ')
        )

    /**
     * Finds the switch for [kind] on a Settings/QS screen.
     * QS kinds reuse [ReliabilityLogic.findTile]; other kinds
     * match a checkable node whose own label, or whose row
     * label (same vertical band), names the kind. Description
     * rows ("Turns off when...") never match: the label must
     * be short and start with a known toggle label.
     */
    fun findSwitch(nodes: List<RawNode>, kind: String): RawNode? {
        val normalized = kind.lowercase().trim()
        if (normalized in setOf(
                "wifi", "mobile_data", "bluetooth", "hotspot",
                "location"
            )
        ) {
            ReliabilityLogic.findTile(nodes, normalized)
                ?.let { return it }
        }
        val labels = toggleLabels(normalized)
        val checkable = nodes.filter {
            it.isCheckable && !it.occludedByKeyboard
        }
        fun labelMatches(node: RawNode): Boolean {
            val fields = listOf(
                node.text, node.contentDescription,
                node.aggregatedLabel
            ).map { it.lowercase().trim() }
            return fields.any { field ->
                field.length <= 40 && labels.any { label ->
                    field == label || field.startsWith("$label ")
                }
            }
        }
        // Switch carries its own label (common in Settings).
        checkable.firstOrNull { labelMatches(it) }?.let {
            return it
        }
        // Label and switch are siblings in one row: same
        // vertical band, switch usually right of the label.
        for (labelNode in nodes.filter { labelMatches(it) }) {
            val rowSwitch = checkable.firstOrNull { switch ->
                switch.id != labelNode.id &&
                    verticalOverlap(labelNode, switch) &&
                    switch.boundsLeft >= labelNode.boundsLeft
            }
            if (rowSwitch != null) return rowSwitch
            if (labelNode.isClickable) return labelNode
        }
        return null
    }

    private fun verticalOverlap(a: RawNode, b: RawNode): Boolean {
        val top = maxOf(a.boundsTop, b.boundsTop)
        val bottom = minOf(a.boundsBottom, b.boundsBottom)
        val minHeight = minOf(
            a.boundsBottom - a.boundsTop,
            b.boundsBottom - b.boundsTop
        )
        return minHeight > 0 && bottom - top >= minHeight / 2
    }

    /**
     * The read-before-toggle decision. State comes from
     * [ReliabilityLogic.tileState] (isChecked / stateDescription
     * / label). Already-desired means NO tap and an
     * ALREADY_IN_DESIRED_STATE receipt; unknown state observes
     * first unless [allowBlindTap] (caller then MUST verify and
     * be ready to tap back via orchestrator recovery).
     */
    fun togglePlan(
        nodes: List<RawNode>,
        kind: String,
        desiredState: Boolean,
        allowBlindTap: Boolean = false
    ): TogglePlan {
        val node = findSwitch(nodes, kind)
            ?: return TogglePlan(
                ToggleDecision.NOT_FOUND_SEARCH, kind,
                desiredState, null, null,
                "No $kind switch on screen; use the OEM " +
                    "settings-search fallback."
            )
        if (!node.isEnabled) {
            return TogglePlan(
                ToggleDecision.BLOCKED_DISABLED, kind,
                desiredState, ReliabilityLogic.tileState(node),
                node,
                "$kind switch is disabled on this screen."
            )
        }
        val current = ReliabilityLogic.tileState(node)
        return when {
            current == desiredState -> TogglePlan(
                ToggleDecision.ALREADY_IN_DESIRED_STATE, kind,
                desiredState, current, node,
                "$kind is already " +
                    (if (desiredState) "on" else "off") +
                    "; not tapping."
            )
            current == null && !allowBlindTap -> TogglePlan(
                ToggleDecision.STATE_UNKNOWN_OBSERVE, kind,
                desiredState, null, node,
                "$kind switch found but state unreadable; " +
                    "observe before tapping."
            )
            else -> TogglePlan(
                ToggleDecision.TAP_TO_CHANGE, kind,
                desiredState, current, node,
                "Tap $kind switch once, then re-read state."
            )
        }
    }

    /**
     * Post-tap proof: re-read the switch from fresh [nodes].
     * VERIFIED_SUCCESS only when the read-back equals desired.
     */
    fun verifyToggle(
        nodes: List<RawNode>,
        kind: String,
        desiredState: Boolean
    ): ReceiptStatus {
        val node = findSwitch(nodes, kind)
            ?: return ReceiptStatus.FAILED_NO_EFFECT
        return if (ReliabilityLogic.tileState(node) ==
            desiredState
        ) {
            ReceiptStatus.VERIFIED_SUCCESS
        } else {
            ReceiptStatus.FAILED_NO_EFFECT
        }
    }

    // ---- OEM settings-search fallback ----------------------------------

    /**
     * When a deep link lands on the wrong OEM screen (Xiaomi /
     * Samsung / vivo / Infinix rearrange Settings), search
     * inside Settings instead. Plan: open root, tap the search
     * bar, type each search term (max 3), tap the matching
     * result, then read-before-toggle on the landed row.
     * [manufacturer] only changes the search-bar label hint.
     */
    fun oemSearchPlan(
        category: SettingsCategory,
        manufacturer: String? = null
    ): List<SettingsSearchStep> {
        val target = targetFor(category)
        val terms = target.searchTerms.ifEmpty {
            listOf(category.name.lowercase().replace('_', ' '))
        }.take(3)
        val searchBarLabel = when (
            manufacturer?.lowercase()?.trim()
        ) {
            "xiaomi", "redmi", "poco" -> "Search settings"
            "samsung" -> "Search"
            "vivo", "iqoo", "oppo", "realme", "oneplus" ->
                "Search settings"
            "infinix", "tecno", "itel" -> "Search settings"
            "google", "pixel" -> "Search settings"
            else -> "Search settings"
        }
        val steps = mutableListOf(
            SettingsSearchStep(
                "open_settings",
                "Open Settings root (deep link missed)",
                "root"
            ),
            SettingsSearchStep(
                "tap_element",
                "Tap the Settings search bar",
                searchBarLabel
            )
        )
        for (term in terms) {
            steps += SettingsSearchStep(
                "type_and_submit",
                "Search Settings for \"$term\"; if a result " +
                    "row matches, tap it and stop searching",
                term
            )
        }
        steps += SettingsSearchStep(
            "get_screen_elements",
            "Read the landed screen; read-before-toggle on " +
                "the ${target.toggleKind ?: category.name} row, " +
                "never blind-tap",
            target.toggleKind ?: ""
        )
        steps += SettingsSearchStep(
            "verify",
            "If no term produced the row, report " +
                "FAILED_NO_EFFECT instead of wandering Settings",
            ""
        )
        return steps
    }

    // ---- Quick Settings tile plan ---------------------------------------

    /**
     * QS-first toggle plan for tile kinds (wifi, mobile_data,
     * bluetooth, hotspot, location, airplane_mode, dnd,
     * flashlight...). Read-before-toggle applies inside QS too;
     * a missing tile expands QS once, then falls back to the
     * Settings deep link + OEM search. Shade is always closed
     * at the end (dismiss_notifications on API 31+, else Back).
     */
    fun qsTilePlan(
        kind: String,
        desiredState: Boolean,
        sdkInt: Int
    ): List<QsTileStep> {
        val desired = if (desiredState) "on" else "off"
        return listOf(
            QsTileStep(
                "global_action", "Open Quick Settings",
                mapOf("action" to "quick_settings")
            ),
            QsTileStep(
                "get_screen_elements",
                "Read QS tiles; find the $kind tile and its " +
                    "current state before touching anything"
            ),
            QsTileStep(
                "toggle_decision",
                "If $kind already $desired: close shade, " +
                    "report ALREADY_IN_DESIRED_STATE, no tap. " +
                    "If state unreadable: observe, do not " +
                    "blind-tap.",
                mapOf("kind" to kind, "desired" to desired)
            ),
            QsTileStep(
                "expand_qs_once",
                "Tile not visible: swipe down once to expand " +
                    "QS and re-read; still missing -> Settings " +
                    "deep link + OEM search fallback",
                mapOf("kind" to kind)
            ),
            QsTileStep(
                "tap_element",
                "Tap the $kind tile exactly once",
                mapOf("kind" to kind)
            ),
            QsTileStep(
                "get_screen_elements",
                "Re-read the tile; VERIFIED_SUCCESS only if " +
                    "state is now $desired, else one recovery " +
                    "retry maximum"
            ),
            QsTileStep(
                "global_action", "Close the shade",
                mapOf(
                    "action" to if (sdkInt >= 31) {
                        "dismiss_notifications"
                    } else {
                        "back"
                    }
                )
            )
        )
    }

    // ---- Volume / ringer / brightness -----------------------------------

    /** Percent -> stream index plan with already-state check. */
    fun volumePlan(
        stream: String,
        targetPercent: Int,
        currentIndex: Int,
        maxIndex: Int
    ): VolumePlan {
        val percent = targetPercent.coerceIn(0, 100)
        val targetIndex = VerifiedContract.percentToVolumeIndex(
            percent, maxIndex
        )
        return VolumePlan(
            stream = stream,
            targetPercent = percent,
            targetIndex = targetIndex,
            currentIndex = currentIndex,
            alreadyInDesiredState = targetIndex == currentIndex
        )
    }

    fun formatVolume(
        states: List<VolumeState>,
        ringerMode: RingerMode?
    ): String {
        val parts = states.map { state ->
            "${state.stream} ${state.percent}% " +
                "(${state.index}/${state.maxIndex})"
        }
        val ringer = ringerMode?.let {
            "ringer ${it.name.lowercase()}"
        }
        return (parts + listOfNotNull(ringer))
            .joinToString(", ")
            .ifEmpty { "volume unknown" }
    }

    fun formatRinger(mode: RingerMode?): String = when (mode) {
        RingerMode.NORMAL -> "Ringer normal (sound on)"
        RingerMode.VIBRATE -> "Ringer vibrate only"
        RingerMode.SILENT -> "Ringer silent"
        null -> "Ringer mode unknown"
    }

    /**
     * Brightness plan. Raw Settings.System values are 0..255;
     * target uses [VerifiedContract.percentToBrightness]
     * (floor 5, never black). Already-state tolerance is
     * +/-3 raw steps. Auto mode must be turned off by the
     * parent before a manual value will stick.
     */
    fun brightnessPlan(
        targetPercent: Int,
        currentRaw: Int,
        autoModeOn: Boolean,
        canWriteSettings: Boolean
    ): BrightnessPlan {
        val percent = targetPercent.coerceIn(0, 100)
        val targetRaw = VerifiedContract.percentToBrightness(
            percent
        )
        return BrightnessPlan(
            targetPercent = percent,
            targetRaw = targetRaw,
            currentRaw = currentRaw,
            autoModeOn = autoModeOn,
            alreadyInDesiredState = !autoModeOn &&
                kotlin.math.abs(currentRaw - targetRaw) <= 3,
            needsWriteSettingsPermission = !canWriteSettings
        )
    }

    fun formatBrightness(raw: Int, autoModeOn: Boolean): String {
        val percent = (raw.coerceIn(0, 255) * 100 + 127) / 255
        return "Brightness $percent%" +
            if (autoModeOn) " (auto)" else " (manual)"
    }

    // ---- Device health ----------------------------------------------------

    fun formatBytes(bytes: Long?): String {
        if (bytes == null || bytes < 0) return "unknown"
        val units = listOf("B", "KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unit = 0
        while (value >= 1024 && unit < units.lastIndex) {
            value /= 1024
            unit++
        }
        return if (unit == 0) {
            "${bytes} B"
        } else {
            "%.1f %s".format(value, units[unit])
        }
    }

    /**
     * Honest one-block health summary. Unknown values say
     * "unknown" — never invented. Low-battery / hot notes are
     * factual thresholds, not advice lectures.
     */
    fun formatHealth(health: DeviceHealth): String {
        val lines = mutableListOf<String>()
        val battery = health.batteryPercent?.let { percent ->
            "Battery $percent%" +
                if (health.charging) " (charging)" else ""
        } ?: "Battery unknown"
        lines += battery
        health.batteryHealth?.takeIf { it.isNotBlank() }?.let {
            lines += "Battery health: $it"
        }
        health.temperatureC?.let { temp ->
            lines += "Battery temperature " +
                "%.1f°C".format(temp) +
                if (temp >= 45f) " (hot)" else ""
        }
        if (health.storageTotalBytes != null) {
            lines += "Storage free " +
                "${formatBytes(health.storageFreeBytes)} of " +
                formatBytes(health.storageTotalBytes)
        }
        if (health.ramTotalBytes != null) {
            lines += "RAM free " +
                "${formatBytes(health.ramFreeBytes)} of " +
                formatBytes(health.ramTotalBytes)
        }
        health.batteryPercent?.let { percent ->
            if (percent <= 15 && !health.charging) {
                lines += "Battery low ($percent%)"
            }
        }
        return lines.joinToString("\n")
    }
}
