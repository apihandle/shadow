package com.shadow.agent.accessibility

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Real-time accessibility health (v1.5.19): three independent
 * checks, evaluated fresh on every [AccessibilityHealthChecker
 * .check] — never a cached boolean.
 *
 * 1. Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES contains
 *    Nova's component (the user's Settings toggle).
 * 2. AccessibilityManager's enabled-service list contains it
 *    (the system's live view).
 * 3. The live service instance is non-null (actually bound
 *    and connected in this process).
 *
 * The classic failure — toggle ON in Settings but the service
 * dead after an app update / OEM battery kill — shows up as
 * [AccessibilityHealth.Status.ENABLED_NOT_CONNECTED] and
 * drives the reconnect banner instead of a false "Active".
 */
data class AccessibilityHealth(
    val settingsEnabled: Boolean,
    val managerEnabled: Boolean,
    val liveInstance: Boolean
) {
    enum class Status {
        /** All three checks pass: screen control really works. */
        HEALTHY,

        /** Toggle on, but no live instance: reconnect needed. */
        ENABLED_NOT_CONNECTED,

        /** Toggle off in Settings. */
        DISABLED
    }

    val status: Status
        get() = when {
            settingsEnabled && managerEnabled && liveInstance ->
                Status.HEALTHY
            settingsEnabled || managerEnabled ->
                Status.ENABLED_NOT_CONNECTED
            else -> Status.DISABLED
        }

    val isHealthy: Boolean get() = status == Status.HEALTHY

    /** Settings says on, reality says not connected. */
    val needsReconnect: Boolean
        get() = status == Status.ENABLED_NOT_CONNECTED

    /** Honest Home/Control status line. */
    fun statusText(): String = when (status) {
        Status.HEALTHY ->
            "Accessibility Active hai — saare tools ready hain."
        Status.ENABLED_NOT_CONNECTED ->
            "Accessibility Settings me ON hai par Nova se " +
                "connected nahi hai — Settings me use OFF karke " +
                "dobara ON karo."
        Status.DISABLED ->
            "Accessibility off hai — voice chalega, screen " +
                "control ke liye Settings se on karo."
    }
}

/** Pure parsing/evaluation for the three checks. */
object AccessibilityHealthLogic {

    const val SERVICE_CLASS =
        "com.shadow.agent.accessibility.ShadowAccessibilityService"

    /**
     * Does one ENABLED_ACCESSIBILITY_SERVICES entry name
     * Nova's service? Entries are flattened components in
     * either form: "pkg/com.shadow...Service" or the short
     * "pkg/.accessibility.ShadowAccessibilityService".
     */
    fun entryMatches(
        entry: String,
        packageName: String,
        serviceClass: String = SERVICE_CLASS
    ): Boolean {
        val trimmed = entry.trim()
        if (trimmed.isEmpty()) return false
        // Pure flattened-component parse (no Android stub, so
        // this stays JVM-unit-testable): "pkg/Class" or the
        // short "pkg/.relative.Class" form.
        val slash = trimmed.indexOf('/')
        if (slash <= 0 || slash == trimmed.lastIndex) return false
        val entryPackage = trimmed.substring(0, slash)
        val entryClass = trimmed.substring(slash + 1).let {
            if (it.startsWith(".")) entryPackage + it else it
        }
        return entryPackage == packageName &&
            entryClass == serviceClass
    }

    /** Check 1: parse the colon-separated Settings.Secure value. */
    fun settingsContains(
        enabledServices: String?,
        packageName: String,
        serviceClass: String = SERVICE_CLASS
    ): Boolean {
        if (enabledServices.isNullOrBlank()) return false
        return enabledServices.split(':').any {
            entryMatches(it, packageName, serviceClass)
        }
    }

    /** Check 2: (package, class) pairs from AccessibilityManager. */
    fun managerContains(
        enabled: List<Pair<String, String>>,
        packageName: String,
        serviceClass: String = SERVICE_CLASS
    ): Boolean = enabled.any {
        it.first == packageName && it.second == serviceClass
    }

    fun evaluate(
        settingsEnabled: Boolean,
        managerEnabled: Boolean,
        liveInstance: Boolean
    ): AccessibilityHealth = AccessibilityHealth(
        settingsEnabled, managerEnabled, liveInstance
    )
}

/**
 * OEM autostart / battery guidance data (v1.5.19). Aggressive
 * OEM battery managers kill the accessibility service after
 * updates or idle periods; these are the exact Settings paths
 * per brand. Pure data + lookup, unit-tested.
 */
data class OemGuide(
    val brand: String,
    val steps: List<String>,
    val autostartNote: String
)

object OemGuideLogic {

    fun guideFor(manufacturer: String?, brand: String?): OemGuide {
        val key = listOfNotNull(manufacturer, brand)
            .joinToString(" ").lowercase()
        return when {
            key.contains("xiaomi") || key.contains("redmi") ||
                key.contains("poco") -> OemGuide(
                brand = "Xiaomi / Redmi / POCO (MIUI/HyperOS)",
                steps = listOf(
                    "Settings > Apps > Manage apps > Nova > " +
                        "Battery saver > No restrictions",
                    "Settings > Apps > Permissions > Autostart " +
                        "> Nova ON",
                    "Recents me Nova card ko long-press karke " +
                        "lock (taala) lagao"
                ),
                autostartNote = "MIUI/HyperOS bina Autostart ke " +
                    "Accessibility service ko update ke baad " +
                    "band kar deta hai."
            )
            key.contains("samsung") -> OemGuide(
                brand = "Samsung (One UI)",
                steps = listOf(
                    "Settings > Apps > Nova > Battery > " +
                        "Unrestricted",
                    "Settings > Battery and device care > " +
                        "Background usage limits > Never " +
                        "sleeping apps > Nova add karo"
                ),
                autostartNote = "One UI sleeping-apps list Nova " +
                    "ko sula sakti hai; Never sleeping me rakho."
            )
            key.contains("oppo") || key.contains("realme") ||
                key.contains("oneplus") -> OemGuide(
                brand = "OPPO / Realme / OnePlus (ColorOS)",
                steps = listOf(
                    "Settings > Apps > Nova > Battery usage > " +
                        "Allow background activity ON",
                    "Settings > Apps > Auto-launch > Nova ON",
                    "Settings > Battery > More settings > " +
                        "Optimize battery use > Nova > " +
                        "Don't optimize"
                ),
                autostartNote = "ColorOS auto-launch OFF hone " +
                    "par service dobara start nahi hota."
            )
            key.contains("vivo") || key.contains("iqoo") ->
                OemGuide(
                    brand = "Vivo / iQOO (FuntouchOS)",
                    steps = listOf(
                        "Settings > Battery > Background power " +
                            "consumption > Nova > Allow",
                        "Settings > Apps > Nova > Permissions > " +
                            "Autostart ON",
                        "iManager > App manager > Autostart > " +
                            "Nova ON"
                    ),
                    autostartNote = "FuntouchOS background power " +
                        "limit Accessibility ko rok deta hai."
                )
            key.contains("huawei") || key.contains("honor") ->
                OemGuide(
                    brand = "Huawei / Honor (EMUI/MagicOS)",
                    steps = listOf(
                        "Settings > Apps > Nova > Battery > " +
                            "App launch > Manage manually > " +
                            "Auto-launch + Secondary launch + " +
                            "Run in background ON"
                    ),
                    autostartNote = "EMUI manual app-launch ke " +
                        "bina service restart nahi hota."
                )
            key.contains("infinix") || key.contains("tecno") ||
                key.contains("itel") -> OemGuide(
                brand = "Infinix / Tecno / itel (XOS/HiOS)",
                steps = listOf(
                    "Settings > Apps > Nova > Battery > " +
                        "Unrestricted / Don't optimize",
                    "Phone Master / Hi Manager > Auto-start " +
                        "management > Nova ON",
                    "Settings > Battery > Power saving > " +
                        "Nova ko exception me rakho"
                ),
                autostartNote = "XOS/HiOS battery saver " +
                    "Accessibility service ko band kar sakta hai."
            )
            else -> OemGuide(
                brand = "Android (stock / other)",
                steps = listOf(
                    "Settings > Apps > Nova > Battery > " +
                        "Unrestricted",
                    "Settings > Accessibility > Installed apps " +
                        "> Nova ON (OFF karke dobara ON karne " +
                        "se reconnect hota hai)"
                ),
                autostartNote = "Battery optimization se Nova " +
                    "ko bahar rakho taaki service zinda rahe."
            )
        }
    }
}

/**
 * Live checker + reconnect-banner state. [check] always
 * re-reads Settings, AccessibilityManager and the live
 * instance; the StateFlow only mirrors the last check so UI
 * recomposes when the service connects/disconnects.
 */
object AccessibilityHealthChecker {

    private val _health = MutableStateFlow<AccessibilityHealth?>(
        null
    )
    val health: StateFlow<AccessibilityHealth?> =
        _health.asStateFlow()

    private val _reconnectBanner = MutableStateFlow(false)
    /** True after an update left the service enabled-but-dead. */
    val reconnectBanner: StateFlow<Boolean> =
        _reconnectBanner.asStateFlow()

    @Volatile
    private var bannerArmed = false

    /** Fresh three-check evaluation; also publishes to [health]. */
    fun check(context: Context): AccessibilityHealth {
        val appContext = context.applicationContext
        val settingsEnabled = runCatching {
            AccessibilityHealthLogic.settingsContains(
                Settings.Secure.getString(
                    appContext.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ),
                appContext.packageName
            )
        }.getOrDefault(false)
        val managerEnabled = runCatching {
            val manager = appContext.getSystemService(
                AccessibilityManager::class.java
            ) ?: return@runCatching false
            val enabled = manager
                .getEnabledAccessibilityServiceList(
                    android.accessibilityservice
                        .AccessibilityServiceInfo.FEEDBACK_ALL_MASK
                )
                .mapNotNull { info ->
                    val serviceInfo = info.resolveInfo?.serviceInfo
                        ?: return@mapNotNull null
                    serviceInfo.packageName to serviceInfo.name
                }
            AccessibilityHealthLogic.managerContains(
                enabled, appContext.packageName
            )
        }.getOrDefault(false)
        val health = AccessibilityHealthLogic.evaluate(
            settingsEnabled = settingsEnabled,
            managerEnabled = managerEnabled,
            liveInstance = ShadowAccessibilityService.instance != null
        )
        publish(health)
        return health
    }

    fun isHealthy(context: Context): Boolean = check(context).isHealthy

    private fun publish(health: AccessibilityHealth) {
        _health.value = health
        if (health.isHealthy) {
            bannerArmed = false
            _reconnectBanner.value = false
        } else if (bannerArmed && health.needsReconnect) {
            _reconnectBanner.value = true
        }
    }

    /** Service bound/connected: re-evaluate against reality. */
    fun onServiceConnected(context: Context) {
        check(context)
    }

    /** Service unbound/destroyed: instance is gone, say so. */
    fun onServiceDisconnected(context: Context) {
        check(context)
    }

    /**
     * MY_PACKAGE_REPLACED: after an update the toggle usually
     * stays ON but the service does not rebind on OEMs. Arm
     * the reconnect banner and evaluate immediately; it shows
     * only when the service really is enabled-but-dead.
     */
    fun onPackageReplaced(context: Context) {
        bannerArmed = true
        val health = check(context)
        _reconnectBanner.value = health.needsReconnect
    }

    fun dismissReconnectBanner() {
        bannerArmed = false
        _reconnectBanner.value = false
    }

    // ---- Battery whitelist -----------------------------------

    fun isBatteryWhitelisted(context: Context): Boolean =
        runCatching {
            val power = context.getSystemService(
                PowerManager::class.java
            ) ?: return false
            power.isIgnoringBatteryOptimizations(context.packageName)
        }.getOrDefault(false)

    /**
     * Direct whitelist request for Nova (needs
     * REQUEST_IGNORE_BATTERY_OPTIMIZATIONS in the manifest).
     * Caller falls back to [batterySettingsIntent] when the
     * OEM refuses the direct dialog.
     */
    fun batteryWhitelistIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun batterySettingsIntent(): Intent =
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Accessibility Settings screen (reconnect toggle lives here). */
    fun accessibilitySettingsIntent(): Intent =
        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun oemGuide(): OemGuide = OemGuideLogic.guideFor(
        Build.MANUFACTURER, Build.BRAND
    )
}
