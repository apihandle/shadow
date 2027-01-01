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
 * Persisted persona settings snapshot. Defaults (v1.5.27):
 * GF auto-remember ON, phone control in GF mode ON (full
 * 66 tools in GF too; existing saved OFF auto-migrates to
 * ON once — see [PersonaLogic.migratePhoneControlInGf] —
 * after which the Settings toggle can turn it off again),
 * biometric protect GF chat OFF.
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
    /**
     * Allow phone control inside GF mode (v1.5.27 default
     * ON): GF exposes the full 66 tools, exactly like
     * Normal, spoken in her GF tone. The Settings toggle
     * can still turn it off; switch_persona_mode stays
     * available either way so GF is never a trap.
     */
    val phoneControlInGf: Boolean = true,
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

    /**
     * The explicit persona-switch tool (v1.5.27, tool #66),
     * declared in BOTH modes — even when GF phone control
     * is toggled off, this one tool is always declared and
     * always allowed, so the user is never trapped in GF.
     * It takes only `mode` (NORMAL|GF): there is NO
     * confirmed argument for the model to self-supply, so
     * no model-confirmation bypass exists on this path.
     */
    const val SWITCH_TOOL_NAME = "switch_persona_mode"

    /** Exact phrases that switch GF -> Normal (v1.5.27). */
    val TO_NORMAL_PHRASES: List<String> = listOf(
        "normal mode",
        "simple mode",
        "assistant mode",
        "normal me switch",
        "simple me switch",
        "gf mode band",
        "gf band karo",
        "exit gf",
        // Pre-v1.5.27 phrases, kept working.
        "simple mode me switch ho jao",
        "normal mode me aa jao",
        "normal mode on karo",
        "switch to normal mode",
        "exit gf mode"
    )

    /** Exact phrases that switch Normal -> GF (v1.5.27). */
    val TO_GF_PHRASES: List<String> = listOf(
        "gf mode",
        "girlfriend mode",
        "gf me switch",
        "girlfriend me switch",
        // Pre-v1.5.27 phrases, kept working.
        "gf mode me switch ho jao",
        "girlfriend mode on karo",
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

    // Command-shape patterns (v1.5.27): the whole utterance
    // must BE a switch command — a mode name plus only
    // switch/verb filler. A sentence merely mentioning a
    // mode ("gf mode kya hota hai", "normal mode me kal
    // kya hua tha", "simple mode wala phone chahiye") has
    // non-filler words and never matches, so conversation,
    // stories and quotes cannot flip the persona. This
    // covers transcript variants the exact list cannot:
    // "normal mode mein switch karo", "switch karo normal
    // mode me", "gf mode band kar do", "mujhe gf mode me
    // jana hai", ...
    private const val VERB_FILLER =
        "(?: me| switch| ho| jao| karo| kar| do| on| aa| aao| chalo)*"
    private val TO_NORMAL_PATTERNS: List<Regex> = listOf(
        Regex("^(?:normal|simple|assistant) mode$VERB_FILLER$"),
        Regex("^(?:normal|simple) me switch$VERB_FILLER$"),
        Regex("^switch(?: karo| kar do)? to " +
            "(?:normal|simple|assistant) mode(?: me)?$"),
        Regex("^switch karo (?:normal|simple|assistant) " +
            "mode(?: me)?$"),
        Regex("^gf(?: mode)? band(?: karo| kar do| kar)?$"),
        Regex("^exit gf(?: mode)?$"),
        Regex("^(?:mujhe )?(?:normal|simple|assistant) mode " +
            "me (?:jana|aana)(?: hai)?$"),
        Regex("^(?:नॉर्मल|सिंपल|असिस्टेंट) मोड$")
    )
    private val TO_GF_PATTERNS: List<Regex> = listOf(
        Regex("^(?:gf|girlfriend|jaan) mode$VERB_FILLER$"),
        Regex("^(?:gf|girlfriend) me switch$VERB_FILLER$"),
        Regex("^switch(?: karo| kar do)? to " +
            "(?:gf|girlfriend) mode(?: me)?$"),
        Regex("^switch karo (?:gf|girlfriend) mode(?: me)?$"),
        Regex("^(?:mujhe )?(?:gf|girlfriend|jaan) mode " +
            "me (?:jana|aana)(?: hai)?$"),
        Regex("^(?:जीएफ|गर्लफ्रेंड) मोड$")
    )

    /**
     * The mode [raw] asks to switch TO, or null. Deterministic
     * intercept (v1.5.27) run BEFORE/ALONGSIDE the LLM on
     * BOTH Live voice input transcription and Chat text
     * input. Conservative: optional leading "hey"/"nova"/
     * "ab"/"please" and trailing "please"/"pls" are stripped,
     * transcript spellings folded (mein->me, hojao->ho jao,
     * kardo->kar do, "g f"->gf), then the whole utterance
     * must be an exact phrase or a command-shape pattern.
     */
    fun detectSwitch(raw: String): NovaPersonaMode? {
        var text = normalize(raw)
            .replace(Regex("\\bmein\\b"), "me")
            .replace(Regex("\\bhojao\\b"), "ho jao")
            .replace(Regex("\\bkardo\\b"), "kar do")
            .replace(Regex("\\bg f\\b"), "gf")
        if (text.isEmpty()) return null
        var stripped = true
        while (stripped) {
            stripped = false
            for (prefix in listOf(
                "hey nova ", "hey ", "nova ", "ab ",
                "arre ", "please "
            )) {
                if (text.startsWith(prefix)) {
                    text = text.removePrefix(prefix)
                    stripped = true
                    break
                }
            }
        }
        for (suffix in listOf(" please", " pls")) {
            if (text.endsWith(suffix)) {
                text = text.removeSuffix(suffix).trim()
            }
        }
        return when {
            text in TO_GF_PHRASES ||
                TO_GF_PATTERNS.any { it.matches(text) } ->
                NovaPersonaMode.GF
            text in TO_NORMAL_PHRASES ||
                TO_NORMAL_PATTERNS.any { it.matches(text) } ->
                NovaPersonaMode.NORMAL
            else -> null
        }
    }

    /**
     * Target mode of a switch_persona_mode tool call, or
     * null when the model sent an unusable mode value.
     * Accepts mode/target/persona = NORMAL|GF (also
     * normal/simple/assistant/girlfriend spellings). Any
     * other argument (e.g. a model-invented confirmed=true)
     * is ignored unread — switching needs no confirmation
     * and the model cannot confirm anything through it.
     */
    fun switchToolTarget(
        args: Map<String, String>
    ): NovaPersonaMode? {
        val raw = (args["mode"] ?: args["target"]
            ?: args["persona"])?.trim()?.lowercase()
            ?: return null
        return when (raw) {
            "normal", "simple", "assistant" ->
                NovaPersonaMode.NORMAL
            "gf", "girlfriend", "jaan" -> NovaPersonaMode.GF
            else -> null
        }
    }

    /**
     * One-time GF phone-control migration (v1.5.27): until
     * the migration flag is set, the effective value is ON
     * whatever was saved before (old default OFF, or an old
     * explicit OFF — the spec orders auto-migrate to true).
     * Once migrated, the stored value rules, so turning the
     * Settings toggle off afterwards sticks.
     */
    fun migratePhoneControlInGf(
        stored: Boolean?,
        migrationDone: Boolean
    ): Boolean = if (migrationDone) stored ?: true else true

    /** What one persona switch must do (v1.5.27). */
    data class PersonaSwitchPlan(
        val target: NovaPersonaMode,
        val modeChanged: Boolean,
        /** Persist NovaPersonaMode in DataStore + StateFlow. */
        val persist: Boolean,
        /** Tear down + reconnect the live Gemini WS now. */
        val reconnectLive: Boolean,
        /** Swap Home UI / chat + voice thread partition. */
        val swapThread: Boolean
    )

    /**
     * Switch plan: a real change always persists and swaps
     * threads immediately, and reconnects the Live session
     * with the new prompt/voice/tools when one is active
     * (disconnected: the stored mode applies at next
     * connect — never stay on the old session's prompt).
     * Same-mode is a full no-op.
     */
    fun planSwitch(
        current: NovaPersonaMode,
        target: NovaPersonaMode,
        liveActive: Boolean
    ): PersonaSwitchPlan {
        val changed = current != target
        return PersonaSwitchPlan(
            target = target,
            modeChanged = changed,
            persist = changed,
            reconnectLive = changed && liveActive,
            swapThread = changed
        )
    }

    /**
     * Phone-control tool gating (v1.5.27): GF mode exposes
     * the full 66 tools by default ([PersonaSettings]
     * default ON + one-time migration); only an explicit
     * Settings toggle-off after migration gates the phone
     * tools in GF. Normal mode: always on. The
     * switch_persona_mode tool itself is never gated (see
     * [toolAllowed]).
     */
    fun toolsEnabled(
        mode: NovaPersonaMode,
        phoneControlInGf: Boolean
    ): Boolean = mode == NovaPersonaMode.NORMAL ||
        phoneControlInGf

    /**
     * True when [toolName] may run in [mode] right now.
     * switch_persona_mode is allowed in BOTH modes even
     * with GF phone control off — it is the escape hatch,
     * never gated, never refused.
     */
    fun toolAllowed(
        toolName: String,
        mode: NovaPersonaMode,
        phoneControlInGf: Boolean
    ): Boolean = toolName == SWITCH_TOOL_NAME ||
        toolsEnabled(mode, phoneControlInGf)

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
     * Pill label shown in UI for the active mode (v1.5.27).
     * Normal returns "" — no pill at all in Normal mode.
     * GF shows the short clean "GF" only: the old
     * "GF Mode · <name>" truncated to "GF Mod..." in the
     * top bar. [settings] kept for call-site stability.
     */
    fun pillLabel(
        mode: NovaPersonaMode,
        settings: PersonaSettings
    ): String = if (mode.isGf) "GF" else ""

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
enum class GfAvatarDisplay {
    ORB, PORTRAIT, BUNDLED_PORTRAIT, FALLBACK
}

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

    /** Bundled default character (assets/), shown when the
     * user has not picked a custom image; Reset returns
     * to this, never to the gradient placeholder. */
    const val BUNDLED_ASSET_NAME = "gf_character_default.jpg"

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
     * Centre-stage decision (v1.5.27): Normal always the
     * orb; GF resolves custom file > bundled default asset
     * > gradient/initial fallback (only if the bundled
     * asset somehow fails to decode).
     */
    fun display(
        mode: NovaPersonaMode,
        avatarFile: File,
        bundledAvailable: Boolean = true
    ): GfAvatarDisplay = resolve(
        mode, hasAvatar(avatarFile), bundledAvailable
    )

    /** Pure avatar resolution: custom > bundled > fallback. */
    fun resolve(
        mode: NovaPersonaMode,
        customExists: Boolean,
        bundledAvailable: Boolean
    ): GfAvatarDisplay = when {
        !mode.isGf -> GfAvatarDisplay.ORB
        customExists -> GfAvatarDisplay.PORTRAIT
        bundledAvailable -> GfAvatarDisplay.BUNDLED_PORTRAIT
        else -> GfAvatarDisplay.FALLBACK
    }
}


/**
 * GF Home visibility + greeting rules (v1.5.27), pure and
 * JVM-tested; HomeScreen only renders what this decides.
 */
object GfHomeLogic {

    /** Study Mode pill is Normal-mode furniture; hidden in GF. */
    fun showStudyPill(mode: NovaPersonaMode): Boolean =
        !mode.isGf

    /**
     * Wake banner on Home: in GF mode the routine
     * "Wake word pause: Live session chal raha hai" banner
     * is hidden while a normal Live session is active —
     * only a real wake ERROR still shows. Normal mode
     * keeps the previous behaviour (any pill shows).
     */
    fun showWakeBanner(
        mode: NovaPersonaMode,
        hasBanner: Boolean,
        isWakeError: Boolean,
        liveActive: Boolean
    ): Boolean = when {
        !hasBanner -> false
        isWakeError -> true
        mode.isGf && liveActive -> false
        else -> true
    }

    /**
     * Warm GF greeting with his saved nickname instead of
     * the Normal "Good afternoon, dost". No nickname saved
     * -> her name carries it, still never "dost"-formal.
     */
    fun gfGreeting(
        hourOfDay: Int,
        nickname: String?,
        gfName: String
    ): String {
        val part = when (hourOfDay) {
            in 5..11 -> "Good morning"
            in 12..16 -> "Good afternoon"
            else -> "Good evening"
        }
        val nick = PersonaSettings.sanitizeName(nickname)
        return if (nick != null) {
            "$part, $nick! Main $gfName, batao aaj " +
                "kaisa din gaya?"
        } else {
            "$part! Main $gfName, batao aaj kaisa " +
                "din gaya?"
        }
    }

    /** Home greeting for [mode]; Normal keeps [normal]. */
    fun homeGreeting(
        mode: NovaPersonaMode,
        hourOfDay: Int,
        nickname: String?,
        gfName: String,
        normal: String
    ): String = if (mode.isGf) {
        gfGreeting(hourOfDay, nickname, gfName)
    } else {
        normal
    }
}
