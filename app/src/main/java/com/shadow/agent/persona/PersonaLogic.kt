package com.shadow.agent.persona

import java.io.File

/**
 * Nova persona modes (v1.5.23): NORMAL assistant vs GF
 * (caring close-companion) persona.
 *
 * Pure logic only — no Android APIs, JVM unit-tested.
 * Persistence lives in PreferencesStore (DataStore), chat /
 * voice-log partitioning in [PersonaChatRepository], memory
 * scoping in the Brain layer, prompt text in
 * [GfPersonaPromptBuilder].
 *
 * HARD LIMIT (non-negotiable, baked into every layer): the
 * user is a Class 10 minor. GF mode is affectionate,
 * caring, dost-like companionship ONLY — never sexual,
 * erotic, intimate or adult content, never explicit
 * romance. Sex/sexy talk is deflected sweetly to another
 * topic (see [GfPersonaPromptBuilder.GUARD]).
 */
enum class NovaPersonaMode {
    NORMAL, GF;

    val isGf: Boolean get() = this == GF

    companion object {
        fun decode(raw: String?): NovaPersonaMode =
            entries.firstOrNull {
                it.name.equals(raw?.trim(), ignoreCase = true)
            } ?: NORMAL

        fun encode(mode: NovaPersonaMode): String = mode.name
    }
}

/**
 * Which persona(s) a Brain memory belongs to (v1.5.23).
 * SHARED_PREFS (name, class, general likes) is visible in
 * both modes; NORMAL_ONLY never reaches GF, GF_ONLY
 * (likes/dislikes/routines/inside jokes learned in GF mode)
 * never reaches Normal — not in context injection, not in
 * the Brain tab, not in search.
 */
enum class PersonaScope {
    SHARED_PREFS, NORMAL_ONLY, GF_ONLY;

    /** Visible while [mode] is active? */
    fun visibleIn(mode: NovaPersonaMode): Boolean = when (this) {
        SHARED_PREFS -> true
        NORMAL_ONLY -> mode == NovaPersonaMode.NORMAL
        GF_ONLY -> mode == NovaPersonaMode.GF
    }

    companion object {
        fun decode(raw: String?): PersonaScope =
            entries.firstOrNull {
                it.name.equals(raw?.trim(), ignoreCase = true)
            } ?: SHARED_PREFS

        fun encode(scope: PersonaScope): String = scope.name

        /** Scope for a memory created while [mode] is active. */
        fun forMode(mode: NovaPersonaMode): PersonaScope =
            if (mode.isGf) GF_ONLY else NORMAL_ONLY
    }
}

/**
 * Legacy GF vibe presets. v1.5.26 removed the mood/vibe
 * preset chips from Settings and the preset directive from
 * the prompt (natural real-time emotion adaptation instead).
 * The enum + stored value stay only so PreferencesStore
 * decoding of old installs keeps working; nothing reads it
 * for UI or prompt behaviour any more.
 */
enum class GfVibe(val label: String) {
    SWEET_CARING("Sweet & Caring"),
    FUNNY_TEASING("Funny & Teasing"),
    PLAYFUL("Playful"),
    EMOTIONAL_CUTE_DRAMA("Emotional & Cute Drama");

    companion object {
        val DEFAULT = SWEET_CARING
        fun decode(raw: String?): GfVibe =
            entries.firstOrNull {
                it.name.equals(raw?.trim(), ignoreCase = true)
            } ?: DEFAULT
    }
}

/** GF reply language (Settings -> Persona & GF Mode). */
enum class GfLanguage(val label: String) {
    HINGLISH("Hinglish"),
    HINDI("Hindi"),
    ENGLISH("English");

    companion object {
        val DEFAULT = HINGLISH
        fun decode(raw: String?): GfLanguage =
            entries.firstOrNull {
                it.name.equals(raw?.trim(), ignoreCase = true)
            } ?: DEFAULT
    }
}

/**
 * Persisted persona settings snapshot. Defaults are the
 * spec defaults: GF auto-remember ON, phone control in GF
 * mode OFF, biometric protect GF chat OFF.
 */
data class PersonaSettings(
    val mode: NovaPersonaMode = NovaPersonaMode.NORMAL,
    val gfName: String = DEFAULT_GF_NAME,
    val userNickname: String = "",
    /** Separate Live voice for GF mode (preset name). */
    val gfVoice: String = DEFAULT_GF_VOICE,
    val vibe: GfVibe = GfVibe.DEFAULT,
    val language: GfLanguage = GfLanguage.DEFAULT,
    val autoRemember: Boolean = true,
    /** Allow the 65 phone-control tools inside GF mode. */
    val phoneControlInGf: Boolean = false,
    val biometricProtectGfChat: Boolean = false
) {
    /** Name the GF persona calls herself (never blank). */
    val displayGfName: String
        get() = sanitizeName(gfName) ?: DEFAULT_GF_NAME

    /** What she calls the user; blank = no nickname. */
    val displayNickname: String?
        get() = sanitizeName(userNickname)

    companion object {
        const val DEFAULT_GF_NAME = "Nova"
        const val DEFAULT_GF_VOICE = "Aoede"
        const val MAX_NAME_CHARS = 24

        /** Trimmed, single-line, capped name or null. */
        fun sanitizeName(raw: String?): String? =
            raw?.replace(Regex("\\s+"), " ")?.trim()
                ?.take(MAX_NAME_CHARS)?.trim()
                ?.takeIf { it.isNotEmpty() }
    }
}

object PersonaLogic {

    /** Exact phrases that switch GF -> Normal. */
    val TO_NORMAL_PHRASES: List<String> = listOf(
        "simple mode me switch ho jao",
        "normal mode me aa jao",
        "normal mode on karo",
        "simple mode",
        "assistant mode",
        "switch to normal mode",
        "exit gf mode"
    )

    /** Exact phrases that switch Normal -> GF. */
    val TO_GF_PHRASES: List<String> = listOf(
        "gf mode me switch ho jao",
        "girlfriend mode on karo",
        "gf mode",
        "girlfriend mode",
        "switch to gf mode",
        "jaan mode"
    )

    /**
     * Same normalization family as SleepCommandLogic:
     * lowercase, punctuation to spaces, whitespace collapsed.
     * Devanagari preserved.
     */
    fun normalize(raw: String): String = raw.lowercase()
        .replace(Regex("[^a-z0-9\\u0900-\\u097F ]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    /**
     * The mode [raw] asks to switch TO, or null. Conservative
     * like the sleep command: the whole utterance (optional
     * leading "hey"/"nova", optional trailing "please") must
     * BE a switch phrase — a sentence merely mentioning
     * "gf mode" is conversation, never a switch, so a story
     * or quote cannot flip the persona.
     */
    fun detectSwitch(raw: String): NovaPersonaMode? {
        var text = normalize(raw)
        if (text.isEmpty()) return null
        for (prefix in listOf("hey nova ", "hey ", "nova ")) {
            if (text.startsWith(prefix)) {
                text = text.removePrefix(prefix)
                break
            }
        }
        for (suffix in listOf(" please", " pls")) {
            if (text.endsWith(suffix)) {
                text = text.removeSuffix(suffix).trim()
            }
        }
        return when (text) {
            in TO_GF_PHRASES -> NovaPersonaMode.GF
            in TO_NORMAL_PHRASES -> NovaPersonaMode.NORMAL
            else -> null
        }
    }

    /**
     * Tool gating (v1.5.23): in GF mode the 65 phone-control
     * tools are disabled by default — only mode-switch and
     * memory, which are handled locally and are not tools.
     * The Settings toggle "Allow phone control in GF Mode"
     * (default OFF) re-enables them. Normal mode: always on.
     */
    fun toolsEnabled(
        mode: NovaPersonaMode,
        phoneControlInGf: Boolean
    ): Boolean = mode == NovaPersonaMode.NORMAL ||
        phoneControlInGf

    /** True when [toolName] may run in [mode] right now. */
    fun toolAllowed(
        toolName: String,
        mode: NovaPersonaMode,
        phoneControlInGf: Boolean
    ): Boolean = toolsEnabled(mode, phoneControlInGf)

    /** Honest refusal spoken/shown when a GF tool is gated. */
    fun toolBlockedMessage(settings: PersonaSettings): String =
        "GF mode me phone control band hai. Kuch karwana hai " +
            "to bolo \"normal mode me aa jao\", ya Settings " +
            "-> Persona & GF Mode me phone control on karo."

    /** Confirm + greet line after switching INTO [target]. */
    fun switchGreeting(
        target: NovaPersonaMode,
        settings: PersonaSettings
    ): String = when (target) {
        NovaPersonaMode.GF -> {
            val nick = settings.displayNickname
            "Aa gayi main, " +
                (if (nick != null) "$nick! " else "") +
                "Main ${settings.displayGfName}, ab GF mode " +
                "me hun. Batao, aaj ka din kaisa gaya?"
        }
        NovaPersonaMode.NORMAL ->
            "Normal mode on. Main Nova, tumhari assistant. " +
                "Bolo, kya karna hai?"
    }

    /**
     * Pill label shown in UI for the active mode (v1.5.26).
     * Normal returns "" — no pill at all in Normal mode;
     * callers (Home/Brain/Chat headers) hide the pill when
     * the label is empty / mode is not GF. Only GF shows
     * "GF Mode · <name>".
     */
    fun pillLabel(
        mode: NovaPersonaMode,
        settings: PersonaSettings
    ): String = if (mode.isGf) {
        "GF Mode · ${settings.displayGfName}"
    } else {
        ""
    }

    /**
     * Mood continuity (v1.5.23): the last emotional note of a
     * GF conversation, carried into the next GF session so
     * she remembers he was sad/happy instead of resetting.
     * Pure keyword read of recent USER turns, newest first;
     * null when nothing emotional was said.
     */
    fun lastMoodNote(userTurns: List<String>): String? {
        val sad = listOf(
            "sad", "udaas", "dukhi", "rona", "akela",
            "tension", "pareshan", "thak gaya", "bore",
            "gussa", "naraz", "bura lag"
        )
        val happy = listOf(
            "khush", "happy", "maza", "mast", "badhiya",
            "great", "jeet", "pass ho", "party"
        )
        for (turn in userTurns.asReversed()) {
            val text = normalize(turn)
            if (sad.any { it in text }) {
                return "Pichhli baat me wo thoda udaas/" +
                    "pareshan tha — naram lehje me haal poochho."
            }
            if (happy.any { it in text }) {
                return "Pichhli baat me wo khush tha — " +
                    "usi khushi ko yaad karke baat shuru karo."
            }
        }
        return null
    }
}


/** What Home shows in the centre stage (v1.5.26). */
enum class GfAvatarDisplay { ORB, PORTRAIT, FALLBACK }

/**
 * GF 3D character image persistence (v1.5.26): one
 * app-private file, filesDir/gf_avatar.png — never in the
 * gallery, no duplicate copy. Settings writes it (Photo
 * Picker -> decode -> PNG re-encode, which also strips
 * EXIF), Home reads the same file, Reset deletes it.
 * Pure java.io logic, JVM unit-tested.
 */
object GfAvatarLogic {

    const val FILE_NAME = "gf_avatar.png"

    fun avatarFile(filesDir: File): File =
        File(filesDir, FILE_NAME)

    /** True only for a real, non-empty saved image file. */
    fun hasAvatar(file: File): Boolean =
        file.isFile && file.length() > 0L

    /**
     * Save [bytes] as the GF avatar. Empty bytes never
     * overwrite a good avatar. Writes via a temp file in
     * the same dir so a crash mid-write cannot leave a
     * truncated gf_avatar.png behind.
     */
    fun saveAvatar(filesDir: File, bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        return runCatching {
            if (!filesDir.exists()) filesDir.mkdirs()
            val target = avatarFile(filesDir)
            val tmp = File(filesDir, "$FILE_NAME.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            hasAvatar(target)
        }.getOrDefault(false)
    }

    /** Reset: delete the avatar; true when none remains. */
    fun deleteAvatar(filesDir: File): Boolean {
        val file = avatarFile(filesDir)
        if (!file.exists()) return true
        return file.delete() && !file.exists()
    }

    /** Initial shown on the gradient fallback avatar. */
    fun fallbackInitial(gfName: String?): String =
        PersonaSettings.sanitizeName(gfName)
            ?.firstOrNull()?.uppercase()
            ?: PersonaSettings.DEFAULT_GF_NAME.first()
                .uppercase()

    /**
     * Centre-stage decision: Normal always the orb; GF the
     * portrait stage, with the gradient/initial fallback
     * inside it when no image file is saved.
     */
    fun display(
        mode: NovaPersonaMode,
        avatarFile: File
    ): GfAvatarDisplay = when {
        !mode.isGf -> GfAvatarDisplay.ORB
        hasAvatar(avatarFile) -> GfAvatarDisplay.PORTRAIT
        else -> GfAvatarDisplay.FALLBACK
    }
}
