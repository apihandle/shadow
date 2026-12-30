package com.shadow.agent.device

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.shadow.agent.accessibility.ReliabilityLogic

/**
 * Android side of [DeviceSettingsController] (v1.5.20): turns
 * pure [ReliabilityLogic.IntentSpec]s into real intents and
 * reads/writes volume, ringer and brightness through the
 * platform APIs. Every write returns whether it was accepted;
 * the parent must still read back and verify before claiming
 * success (see DeviceSettingsController.togglePlan /
 * volumePlan / brightnessPlan).
 */
object DeviceSettingsIntents {

    /** IntentSpec -> Intent, mirroring ToolExecutor.launchSpec. */
    fun intentFor(
        spec: ReliabilityLogic.IntentSpec
    ): Intent {
        val intent = Intent(spec.action)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // IntentSpec is String-only: __mime_type becomes
        // Intent.type (setDataAndType so the URI survives),
        // beginTime/endTime become Long extras (calendar),
        // allDay becomes a Boolean extra.
        val mime = spec.extras["__mime_type"]
        when {
            spec.uri != null && mime != null ->
                intent.setDataAndType(Uri.parse(spec.uri), mime)
            spec.uri != null -> intent.data = Uri.parse(spec.uri)
            mime != null -> intent.type = mime
        }
        spec.packageName?.let { intent.setPackage(it) }
        if (spec.componentPackage != null &&
            spec.componentClass != null
        ) {
            intent.component = ComponentName(
                spec.componentPackage, spec.componentClass
            )
        }
        spec.extras.forEach { (key, value) ->
            when (key) {
                "__mime_type" -> Unit
                "beginTime", "endTime" ->
                    value.toLongOrNull()?.let {
                        intent.putExtra(key, it)
                    } ?: intent.putExtra(key, value)
                "allDay" -> intent.putExtra(
                    key, value == "1" || value == "true"
                )
                else -> intent.putExtra(key, value)
            }
        }
        return intent
    }

    /**
     * First-choice intent for a category (panel on API 29+,
     * else deep link). For the full fallback chain use
     * [DeviceSettingsController.deepLinkPlan] + [intentFor].
     */
    fun settingsIntent(
        category: SettingsCategory,
        sdkInt: Int = Build.VERSION.SDK_INT,
        packageName: String? = null
    ): Intent = intentFor(
        DeviceSettingsController
            .deepLinkPlan(category, sdkInt, packageName)
            .first()
    )

    /** App-info page for [packageName]. */
    fun appDetailsIntent(packageName: String): Intent =
        settingsIntent(
            SettingsCategory.APP_DETAILS,
            packageName = packageName
        )

    /** "Modify system settings" grant page for our own app. */
    fun writeSettingsIntent(context: Context): Intent =
        settingsIntent(
            SettingsCategory.WRITE_SETTINGS,
            packageName = context.packageName
        )

    fun canWriteSettings(context: Context): Boolean =
        Settings.System.canWrite(context)

    /** DND policy-access grant page (needed for silent/DND). */
    fun dndPolicyAccessIntent(): Intent =
        settingsIntent(SettingsCategory.DND_POLICY_ACCESS)

    fun hasDndPolicyAccess(context: Context): Boolean {
        val manager = context.getSystemService(
            Context.NOTIFICATION_SERVICE
        ) as? NotificationManager ?: return false
        return manager.isNotificationPolicyAccessGranted
    }

    // ---- Volume / ringer -------------------------------------------

    private fun audioManager(context: Context): AudioManager? =
        context.getSystemService(Context.AUDIO_SERVICE)
            as? AudioManager

    /** Stream name (music/ring/alarm/...) -> AudioManager id. */
    fun streamId(stream: String): Int? = when (
        stream.lowercase().trim()
    ) {
        "music", "media" -> AudioManager.STREAM_MUSIC
        "ring", "ringer" -> AudioManager.STREAM_RING
        "alarm" -> AudioManager.STREAM_ALARM
        "notification" -> AudioManager.STREAM_NOTIFICATION
        "call", "voice", "voice_call" ->
            AudioManager.STREAM_VOICE_CALL
        "system" -> AudioManager.STREAM_SYSTEM
        else -> null
    }

    /** Live volume snapshot for the main streams. */
    fun readVolumes(context: Context): List<VolumeState> {
        val audio = audioManager(context) ?: return emptyList()
        return listOf(
            "music", "ring", "alarm", "notification"
        ).mapNotNull { stream ->
            val id = streamId(stream) ?: return@mapNotNull null
            runCatching {
                VolumeState(
                    stream = stream,
                    index = audio.getStreamVolume(id),
                    maxIndex = audio.getStreamMaxVolume(id)
                )
            }.getOrNull()
        }
    }

    fun readVolume(
        context: Context,
        stream: String
    ): VolumeState? {
        val audio = audioManager(context) ?: return null
        val id = streamId(stream) ?: return null
        return runCatching {
            VolumeState(
                stream = stream,
                index = audio.getStreamVolume(id),
                maxIndex = audio.getStreamMaxVolume(id)
            )
        }.getOrNull()
    }

    /**
     * Sets a stream to [percent]. Returns the read-back state
     * (null when refused); caller compares with the plan.
     */
    fun setVolumePercent(
        context: Context,
        stream: String,
        percent: Int
    ): VolumeState? {
        val audio = audioManager(context) ?: return null
        val id = streamId(stream) ?: return null
        val current = readVolume(context, stream) ?: return null
        val plan = DeviceSettingsController.volumePlan(
            stream, percent, current.index, current.maxIndex
        )
        if (plan.alreadyInDesiredState) return current
        val applied = runCatching {
            audio.setStreamVolume(id, plan.targetIndex, 0)
            true
        }.getOrDefault(false)
        return if (applied) readVolume(context, stream) else null
    }

    fun readRingerMode(context: Context): RingerMode? {
        val audio = audioManager(context) ?: return null
        return runCatching {
            RingerMode.fromAudioManagerValue(audio.ringerMode)
        }.getOrNull()
    }

    /**
     * Sets ringer mode. SILENT (and leaving it) needs DND
     * policy access on modern Android; without it this returns
     * false and the parent reports PERMISSION_MISSING with
     * [dndPolicyAccessIntent] instead of claiming success.
     */
    fun setRingerMode(
        context: Context,
        mode: RingerMode
    ): Boolean {
        val audio = audioManager(context) ?: return false
        if (readRingerMode(context) == mode) return true
        if (!hasDndPolicyAccess(context) &&
            (mode == RingerMode.SILENT ||
                readRingerMode(context) == RingerMode.SILENT)
        ) {
            return false
        }
        return runCatching {
            audio.ringerMode = mode.audioManagerValue
            readRingerMode(context) == mode
        }.getOrDefault(false)
    }

    // ---- Brightness ---------------------------------------------------

    /** (raw 0..255, autoModeOn); null when unreadable. */
    fun readBrightness(context: Context): Pair<Int, Boolean>? =
        runCatching {
            val resolver = context.contentResolver
            val raw = Settings.System.getInt(
                resolver, Settings.System.SCREEN_BRIGHTNESS
            )
            val mode = Settings.System.getInt(
                resolver, Settings.System.SCREEN_BRIGHTNESS_MODE
            )
            raw to (mode ==
                Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
        }.getOrNull()

    /**
     * Manual brightness to [percent]. Needs WRITE_SETTINGS;
     * returns false (parent: PERMISSION_MISSING +
     * [writeSettingsIntent]) when not granted. Turns auto mode
     * off first so the manual value sticks, then verifies by
     * read-back within tolerance.
     */
    fun setBrightnessPercent(
        context: Context,
        percent: Int
    ): Boolean {
        if (!canWriteSettings(context)) return false
        val (currentRaw, autoOn) = readBrightness(context)
            ?: return false
        val plan = DeviceSettingsController.brightnessPlan(
            percent, currentRaw, autoOn, canWriteSettings = true
        )
        if (plan.alreadyInDesiredState) return true
        val resolver = context.contentResolver
        val applied = runCatching {
            Settings.System.putInt(
                resolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            )
            Settings.System.putInt(
                resolver,
                Settings.System.SCREEN_BRIGHTNESS,
                plan.targetRaw
            )
        }.getOrDefault(false)
        if (!applied) return false
        val (afterRaw, afterAuto) = readBrightness(context)
            ?: return false
        return !afterAuto &&
            kotlin.math.abs(afterRaw - plan.targetRaw) <= 3
    }
}
