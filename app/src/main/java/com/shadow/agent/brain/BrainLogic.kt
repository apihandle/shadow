package com.shadow.agent.brain

import com.shadow.agent.persona.NovaPersonaMode
import com.shadow.agent.persona.PersonaScope
import com.shadow.agent.safety.SafetyGate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Nova Brain (v1.5.19): pure memory logic — categories, privacy
 * filter, candidate extraction from user turns, dedupe/conflict
 * slots, relevance ranking, context-block packing and JSON
 * export/import. No Android APIs: JVM unit-tested. Persistence
 * (Room, encrypted text) lives in [NovaBrainRepository].
 *
 * Privacy contract: a memory is NEVER saved when it looks like a
 * PIN / pattern / password / OTP / CVV / bank / UPI secret (see
 * [containsSecret]). The filter is deliberately over-broad — a
 * harmless "I prefer UPI" is refused rather than risk storing a
 * real UPI id or PIN next to it.
 */

/** One stored memory. Exact public shape for UI/Camera/Chat. */
data class BrainMemory(
    val id: Long,
    val category: String,
    val text: String,
    val pinned: Boolean,
    val confidence: Float,
    val updatedAt: Long,
    /** Persona visibility (v1.5.23); legacy rows SHARED. */
    val personaScope: PersonaScope = PersonaScope.SHARED_PREFS
)

/** Aggregate counts for Settings / diagnostics. */
data class BrainStats(
    val total: Int,
    val pinned: Int,
    val byCategory: Map<String, Int>,
    val lastUpdatedAt: Long
)

/** One extracted candidate before dedupe/persistence. */
data class BrainCandidate(
    val category: String,
    val text: String,
    val confidence: Float,
    val personaScope: PersonaScope = PersonaScope.SHARED_PREFS
)

object BrainCategories {
    const val PROFILE = "PROFILE"
    const val PREFERENCE = "PREFERENCE"
    const val PROJECT_GOAL = "PROJECT_GOAL"
    const val PERSON_CONTEXT = "PERSON_CONTEXT"
    const val INSTRUCTION = "INSTRUCTION"
    const val OBSERVATION = "OBSERVATION"

    val ALL = listOf(
        PROFILE, PREFERENCE, PROJECT_GOAL,
        PERSON_CONTEXT, INSTRUCTION, OBSERVATION
    )

    /** Unknown/blank categories land in OBSERVATION, never crash. */
    fun sanitize(raw: String?): String =
        raw?.trim()?.uppercase()?.takeIf { it in ALL } ?: OBSERVATION
}

object BrainLogic {

    const val MAX_TEXT_CHARS = 240
    const val MAX_MEMORIES = 2000
    /** ~400 tokens at ~4 chars/token; floor is whatever exists. */
    const val CONTEXT_MAX_CHARS = 1600
    const val EXPORT_VERSION = 1
    const val MAX_IMPORT_CHARS = 512 * 1024
    const val MAX_IMPORT_ITEMS = 2000

    // ---- Privacy filter -------------------------------------------

    // Word-boundary secret phrases: "footpath" (contains
    // "otp") and "stupid" (contains "upi") must pass, while a
    // standalone otp/upi/password/... never does.
    private val SECRET_PHRASES = listOf(
        "otp", "cvv", "mpin", "upi", "password", "passwd",
        "passcode", "pattern lock", "lock pattern", "pin code",
        "upi pin", "bank account", "account number",
        "account no", "ifsc", "debit card", "credit card",
        "card number", "aadhaar", "aadhar", "pan card",
        "api key", "secret key", "private key", "seed phrase",
        "recovery code", "verification code", "login code",
        "one time password", "gate code", "door code",
        "lock code", "secret code", "security code",
        "access code", "unlock code", "pattern is",
        "my pattern", "mera pattern"
    )
    private val SECRET_PHRASE_REGEX = Regex(
        "(?i)(?<![\\p{L}\\p{N}])(?:" +
            SECRET_PHRASES.joinToString("|") { phrase ->
                phrase.split(' ').joinToString("[\\s\\-]+") {
                    Regex.escape(it)
                }
            } +
            ")(?![\\p{L}\\p{N}])"
    )

    // Standalone "pin" (word-boundary) — "pinterest"/"spinning" pass.
    private val PIN_WORD = Regex("""(?i)\bpin\b""")
    // Card (13-19 digits, grouped or bare), account/Aadhaar/phone
    // digit runs: any bare run of 9+ digits is refused.
    private val LONG_DIGITS = Regex("""\d[\d\s-]{7,}\d""")
    private val BARE_DIGITS = Regex("""\b\d{9,}\b""")
    // Pattern-lock sequences: 0-1-2-5-8, 1.2.3.6.9, 14789-style
    // separated single digits (4+ dots in a row).
    private val PATTERN_SEQUENCE =
        Regex("""\b[0-8](?:\s*[-.>]\s*[0-8]){3,}\b""")
    // A code-ish label followed (within a few words) by digits:
    // "gate code is 4821", "code 4821", "pattern 1258".
    private val LABELLED_CODE = Regex(
        "(?i)\\b(?:code|pin|otp|password|passcode|pattern|" +
            "gate|door|lock|secret|account|aadhaar|aadhar|" +
            "phone|mobile|card|cvv|mpin|number|no)\\b" +
            "(?:\\s+\\w+){0,3}?\\s*[:=]?\\s*\\d{3,}"
    )
    private val UPI_ID = Regex("""[\w.\-]{2,}@[a-zA-Z]{2,}""")
    private val IFSC = Regex("""\b[A-Za-z]{4}0[A-Za-z0-9]{6}\b""")
    private val EMAIL = Regex("""[\w.+\-]+@[\w\-]+\.[\w.\-]+""")
    // Token shapes SafetyGate also redacts (defence in depth if
    // the redactor ever changes): ghp_..., JWT, Bearer, sk-.
    private val TOKEN_SHAPES = Regex(
        "(?i)(gh[pousr]_[A-Za-z0-9]{16,}|github_pat_\\S+|" +
            "eyJ[A-Za-z0-9_\\-]{8,}\\.[A-Za-z0-9_\\-]{8,}\\." +
            "[A-Za-z0-9_\\-]{8,}|bearer\\s+[A-Za-z0-9._\\-]{12,}|" +
            "sk-[A-Za-z0-9_\\-]{16,}|AIza[0-9A-Za-z_\\-]{10,}|" +
            "xox[baprs]-\\S+|AKIA[A-Z0-9]{16})"
    )

    /**
     * Normalizes digits an attacker/user might spell out:
     * Devanagari digits (०-९) become ASCII, and runs of 4+
     * spelled digit words (English + Roman Hindi: "four eight
     * two one", "chaar aath do ek") become a digit string so
     * the numeric checks below see them. Short runs ("ek din",
     * "do dost") are ordinary speech and stay untouched.
     */
    fun normalizeDigits(text: String): String {
        val devanagari = buildString(text.length) {
            for (ch in text) {
                append(
                    if (ch in '\u0966'..'\u096F') {
                        '0' + (ch - '\u0966')
                    } else {
                        ch
                    }
                )
            }
        }
        // Split on whitespace WITHOUT keeping separators:
        // keeping them made every separator flush the run,
        // so spelled digits never reached the 4-word minimum.
        val words = devanagari.split(Regex("""\s+"""))
            .filter { it.isNotEmpty() }
        val out = StringBuilder()
        var run = mutableListOf<String>()
        fun flushRun() {
            if (run.size >= 4) {
                out.append(
                    run.joinToString("") {
                        SPELLED_DIGITS[it.lowercase()]
                            .toString()
                    }
                )
                out.append(' ')
            } else {
                run.forEach { out.append(it).append(' ') }
            }
            run = mutableListOf()
        }
        for (word in words) {
            val clean = word.trim().lowercase()
                .trim('.', ',', '!', ':', ';')
            if (clean in SPELLED_DIGITS) {
                run += clean
            } else {
                flushRun()
                out.append(word).append(' ')
            }
        }
        flushRun()
        return out.toString().trim()
    }

    private val SPELLED_DIGITS = mapOf(
        "zero" to 0, "one" to 1, "two" to 2, "three" to 3,
        "four" to 4, "five" to 5, "six" to 6, "seven" to 7,
        "eight" to 8, "nine" to 9,
        "shunya" to 0, "sunya" to 0, "ek" to 1, "do" to 2,
        "teen" to 3, "tin" to 3, "chaar" to 4, "char" to 4,
        "paanch" to 5, "panch" to 5, "chhe" to 6, "chhah" to 6,
        "saat" to 7, "aath" to 8, "nau" to 9, "no" to 9
    )

    /**
     * True when [text] must never be stored or injected:
     * secret keywords (word-boundary), labelled codes, pattern
     * sequences, card/account/phone/Aadhaar digit runs, UPI
     * ids, IFSC, emails, API-key/token shapes, Devanagari or
     * spelled-out digits, or anything
     * [SafetyGate.redactSensitiveText] would redact.
     */
    fun containsSecret(text: String): Boolean {
        val normalized = normalizeDigits(text)
        if (SECRET_PHRASE_REGEX.containsMatchIn(normalized)) {
            return true
        }
        if (PIN_WORD.containsMatchIn(normalized)) return true
        if (LABELLED_CODE.containsMatchIn(normalized)) {
            return true
        }
        if (PATTERN_SEQUENCE.containsMatchIn(normalized)) {
            return true
        }
        if (TOKEN_SHAPES.containsMatchIn(normalized)) return true
        if (BARE_DIGITS.containsMatchIn(normalized)) return true
        LONG_DIGITS.findAll(normalized).forEach { match ->
            if (match.value.count { it.isDigit() } >= 9) {
                return true
            }
        }
        if (UPI_ID.containsMatchIn(normalized)) return true
        if (IFSC.containsMatchIn(normalized)) return true
        if (EMAIL.containsMatchIn(normalized)) return true
        if (SafetyGate.redactSensitiveText(normalized) !=
            normalized
        ) {
            return true
        }
        return false
    }

    /** Cleaned memory text, or null when blank/secret/too long. */
    fun sanitizeText(raw: String): String? {
        val cleaned = raw.trim()
            .replace(Regex("""\s+"""), " ")
            .trim('.', ' ', '"', '\'')
            .take(MAX_TEXT_CHARS)
            .trim()
        if (cleaned.length < 3) return null
        if (containsSecret(cleaned)) return null
        return cleaned
    }

    // ---- Candidate extraction from user turns ----------------------
    // Deterministic patterns (English + Roman Hinglish). Only the
    // USER's own statements are extracted; questions never are.

    private data class Pattern(
        val regex: Regex,
        val category: String,
        val confidence: Float,
        val template: (MatchResult) -> String
    )

    private fun cap(value: String): String =
        value.trim().trim('.', ',', '!', ' ').take(120)

    private val PATTERNS = listOf(
        Pattern(
            Regex("""(?i)\b(?:my name is|mera naam|mera name)\s+([A-Za-z][A-Za-z ]{1,40}?)(?:\s+hai\b|\.|,|$)"""),
            BrainCategories.PROFILE, 0.95f
        ) { "User's name is ${cap(it.groupValues[1])}" },
        Pattern(
            Regex("""(?i)\b(?:i live in|i am from)\s+([A-Za-z][A-Za-z ]{1,40}?)(?:\.|,|$)"""),
            BrainCategories.PROFILE, 0.8f
        ) { "User lives in ${cap(it.groupValues[1])}" },
        Pattern(
            Regex("""(?i)\bmain\s+([A-Za-z][A-Za-z ]{1,40}?)\s+(?:me|mein)\s+(?:rehta|rehti)\b"""),
            BrainCategories.PROFILE, 0.8f
        ) { "User lives in ${cap(it.groupValues[1])}" },
        Pattern(
            Regex("""(?i)\bmain\s+([A-Za-z][A-Za-z ]{1,40}?)\s+se\s+(?:hun|hoon)\b"""),
            BrainCategories.PROFILE, 0.75f
        ) { "User lives in ${cap(it.groupValues[1])}" },
        Pattern(
            Regex("""(?i)\b(?:i am in|main)\s+(?:class|kaksha)\s+(\d{1,2})\b"""),
            BrainCategories.PROFILE, 0.9f
        ) { "User is in class ${it.groupValues[1]}" },
        Pattern(
            Regex("""(?i)\bmy (?:school|college) is\s+([A-Za-z0-9][A-Za-z0-9 ]{1,60})"""),
            BrainCategories.PROFILE, 0.85f
        ) { "User's school is ${cap(it.groupValues[1])}" },
        Pattern(
            Regex("""(?i)\bmy (mother|father|brother|sister|friend|teacher|mummy|papa|bhai|behen|dost)(?:'s)? name is\s+([A-Za-z][A-Za-z ]{1,40})"""),
            BrainCategories.PERSON_CONTEXT, 0.9f
        ) {
            "User's ${it.groupValues[1].lowercase()} is named " +
                cap(it.groupValues[2])
        },
        Pattern(
            Regex("""(?i)\b(?:meri|mere|mera)\s+(behen|bhai|mummy|papa|dost|teacher)\s+ka naam\s+([A-Za-z][A-Za-z ]{1,40}?)(?:\s+hai\b|\.|,|$)"""),
            BrainCategories.PERSON_CONTEXT, 0.9f
        ) {
            "User's ${it.groupValues[1].lowercase()} is named " +
                cap(it.groupValues[2])
        },
        Pattern(
            Regex("""(?i)\bmy favou?rite\s+([a-z]+)\s+is\s+([A-Za-z0-9][A-Za-z0-9 ]{1,40})"""),
            BrainCategories.PREFERENCE, 0.9f
        ) {
            "User's favourite ${it.groupValues[1].lowercase()} is " +
                cap(it.groupValues[2])
        },
        Pattern(
            Regex("""(?i)\bi (?:really )?(?:like|love|prefer)\s+([A-Za-z0-9][A-Za-z0-9 ]{1,60}?)(?:\.|,|$)"""),
            BrainCategories.PREFERENCE, 0.75f
        ) { "User likes ${cap(it.groupValues[1])}" },
        Pattern(
            Regex("""(?i)\bmujhe\s+([A-Za-z0-9][A-Za-z0-9 ]{1,60}?)\s+(?:bahut )?pasand hai\b"""),
            BrainCategories.PREFERENCE, 0.75f
        ) { "User likes ${cap(it.groupValues[1])}" },
        Pattern(
            Regex("""(?i)\bi (?:don't|do not|never) like\s+([A-Za-z0-9][A-Za-z0-9 ]{1,60}?)(?:\.|,|$)"""),
            BrainCategories.PREFERENCE, 0.75f
        ) { "User dislikes ${cap(it.groupValues[1])}" },
        Pattern(
            Regex("""(?i)\bmujhe\s+([A-Za-z0-9][A-Za-z0-9 ]{1,60}?)\s+(?:pasand nahi|nahi pasand)\b"""),
            BrainCategories.PREFERENCE, 0.75f
        ) { "User dislikes ${cap(it.groupValues[1])}" },
        Pattern(
            Regex("""(?i)\b(?:my goal is|mera goal(?: hai)?|my dream is|mera sapna(?: hai)?)\s+(?:to\s+)?(.{3,120})"""),
            BrainCategories.PROJECT_GOAL, 0.85f
        ) { "User's goal: ${cap(it.groupValues[1])}" },
        Pattern(
            Regex("""(?i)\bi am (?:working on|building|making)\s+(?:a |an |the )?(.{3,120}?)(?:\.|,|$)"""),
            BrainCategories.PROJECT_GOAL, 0.7f
        ) { "User is working on ${cap(it.groupValues[1])}" },
        Pattern(
            Regex("""(?i)\bmain\s+(?:ek\s+)?(.{3,120}?)\s+(?:bana raha|bana rahi|par kaam kar raha|par kaam kar rahi)\b"""),
            BrainCategories.PROJECT_GOAL, 0.7f
        ) { "User is working on ${cap(it.groupValues[1])}" },
        Pattern(
            Regex("""(?i)\b(?:remember that|yaad rakho|yaad rakhna|note kar lo)\s*[:,]?\s*(.{3,160})"""),
            BrainCategories.INSTRUCTION, 0.9f
        ) { cap(it.groupValues[1]) },
        Pattern(
            Regex("""(?i)\b(?:always|never|hamesha|kabhi mat|kabhi nahi)\s+(.{3,120})"""),
            BrainCategories.INSTRUCTION, 0.65f
        ) { cap(it.value) }
    )

    /**
     * Candidates from one user turn. Questions, commands to act
     * now, and secret-bearing text yield nothing. At most 5.
     */
    fun extractCandidates(userTurn: String): List<BrainCandidate> {
        val turn = userTurn.trim()
        if (turn.length < 4 || turn.endsWith("?")) return emptyList()
        if (containsSecret(turn)) return emptyList()
        val negatedPreference = Regex(
            "(?i)(pasand nahi|nahi pasand|don't like|" +
                "do not like|never like)"
        ).containsMatchIn(turn)
        val out = mutableListOf<BrainCandidate>()
        for (pattern in PATTERNS) {
            val match = pattern.regex.find(turn) ?: continue
            val text = sanitizeText(pattern.template(match))
                ?: continue
            // "mujhe X pasand nahi" must not also save a like.
            if (negatedPreference &&
                text.startsWith("User likes ")
            ) {
                continue
            }
            if (out.any { normalize(it.text) == normalize(text) }) {
                continue
            }
            out += BrainCandidate(
                pattern.category, text, pattern.confidence
            )
            if (out.size >= 5) break
        }
        return out
    }

    // ---- Dedupe / conflict slots -----------------------------------

    fun normalize(text: String): String = text.lowercase()
        .replace(Regex("""[^\p{L}\p{N} ]"""), " ")
        .replace(Regex("""\s+"""), " ")
        .trim()

    private val STOPWORDS = setOf(
        "the", "a", "an", "is", "are", "user", "users", "my",
        "i", "me", "mera", "meri", "mere", "mujhe", "hai",
        "mein", "me", "ka", "ki", "ke", "to", "of", "in",
        "on", "and", "aur", "bhi", "bahut"
    )

    fun tokens(text: String): Set<String> =
        normalize(text).split(' ')
            .filter { it.length >= 2 && it !in STOPWORDS }
            .toSet()

    /**
     * Single-valued slot for conflict resolution (recency wins):
     * name/city/class/school, one favourite per subject, one name
     * per relation. Null = multi-valued (goals, likes, notes).
     */
    fun slotKey(category: String, text: String): String? {
        if (category.isBlank()) return null
        val n = normalize(text)
        return when {
            n.startsWith("user s name is") -> "profile:name"
            n.startsWith("user lives in") -> "profile:city"
            n.startsWith("user is in class") -> "profile:class"
            n.startsWith("user s school is") -> "profile:school"
            n.startsWith("user s favourite ") ->
                "preference:favourite:" +
                    n.removePrefix("user s favourite ")
                        .substringBefore(" is")
            Regex("""^user s (\w+) is named""").find(n) != null ->
                "person:" + Regex("""^user s (\w+) is named""")
                    .find(n)!!.groupValues[1]
            else -> null
        }
    }

    /** Token Jaccard similarity 0..1. */
    fun similarity(a: String, b: String): Float {
        val ta = tokens(a)
        val tb = tokens(b)
        if (ta.isEmpty() || tb.isEmpty()) return 0f
        val union = (ta union tb).size
        return (ta intersect tb).size.toFloat() / union
    }

    /**
     * Existing memory a new (category, text) should update instead
     * of duplicating: exact normalized match (any category), same
     * conflict slot, or >=0.75 token similarity in the category.
     */
    fun findDuplicate(
        existing: List<BrainMemory>,
        category: String,
        text: String
    ): BrainMemory? {
        val normalized = normalize(text)
        existing.firstOrNull { normalize(it.text) == normalized }
            ?.let { return it }
        val slot = slotKey(category, text)
        if (slot != null) {
            existing.firstOrNull {
                slotKey(it.category, it.text) == slot
            }?.let { return it }
        }
        return existing
            .filter { it.category == category }
            .maxByOrNull { similarity(it.text, text) }
            ?.takeIf { similarity(it.text, text) >= 0.75f }
    }

    // ---- Retrieval ranking + context block -------------------------

    /**
     * Relevance score: query-token overlap dominates, pinned and
     * confident memories float up, recency decays over ~30 days.
     */
    fun score(
        memory: BrainMemory,
        query: String,
        nowMs: Long
    ): Float {
        val queryTokens = tokens(query)
        val overlap = if (queryTokens.isEmpty()) {
            0f
        } else {
            val memoryTokens = tokens(memory.text)
            (queryTokens intersect memoryTokens).size.toFloat() /
                queryTokens.size
        }
        val ageDays = ((nowMs - memory.updatedAt)
            .coerceAtLeast(0L)) / 86_400_000.0
        val recency = (1.0 / (1.0 + ageDays / 30.0)).toFloat()
        val categoryBoost = when (memory.category) {
            BrainCategories.PROFILE,
            BrainCategories.INSTRUCTION -> 0.3f
            else -> 0f
        }
        return overlap * 3f +
            (if (memory.pinned) 1.5f else 0f) +
            memory.confidence.coerceIn(0f, 1f) * 0.5f +
            recency * 0.5f + categoryBoost
    }

    /** Ranked memories; blank query = pinned + recent first. */
    fun rank(
        memories: List<BrainMemory>,
        query: String,
        nowMs: Long,
        limit: Int = 20
    ): List<BrainMemory> = memories
        .sortedWith(
            compareByDescending<BrainMemory> {
                score(it, query, nowMs)
            }.thenByDescending { it.updatedAt }
        )
        // Full-store ranking is allowed so callers can
        // paginate with an honest total (v1.5.22).
        .take(limit.coerceIn(1, MAX_MEMORIES))

    /**
     * System-context block (~200-400 tokens when enough memories
     * exist; smaller honestly when they do not — never padded).
     * Empty string when there is nothing to inject.
     */
    fun contextBlockFrom(
        memories: List<BrainMemory>,
        query: String,
        nowMs: Long,
        maxChars: Int = CONTEXT_MAX_CHARS,
        mode: NovaPersonaMode = NovaPersonaMode.NORMAL
    ): String {
        // Injection-side filter (v1.5.22): a memory stored
        // before the filter was strengthened must still never
        // reach Gemini. Persona scope (v1.5.23): GF_ONLY
        // memories are injected ONLY in GF mode, NORMAL_ONLY
        // only in Normal; SHARED_PREFS in both.
        val safeMemories = memories.filter {
            !containsSecret(it.text) &&
                it.personaScope.visibleIn(mode)
        }
        if (safeMemories.isEmpty()) return ""
        val header = if (mode.isGf) {
            "GF BRAIN — uski pasand, na-pasand, routine aur " +
                "inside jokes. Natural tareeke se use karo, " +
                "list mat padho:\n"
        } else {
            "NOVA BRAIN — long-term memories about " +
                "the user. Use only when relevant; do not " +
                "recite them unprompted:\n"
        }
        val builder = StringBuilder(header)
        // GF consistency (v1.5.27): saved likes/dislikes
        // (PREFERENCE) and GF_ONLY memories go FIRST in GF
        // mode so the char cap can never crowd them out of
        // the block injected every turn / Live setup; the
        // rest follows in normal ranked order, de-duped.
        // Scope filtering above already ran, so nothing
        // NORMAL_ONLY can reach here in GF mode.
        val ranked = rank(
            safeMemories, query, nowMs, limit = 40
        )
        val ordered = if (mode.isGf) {
            // Likes/dislikes first within the priority set:
            // recency alone would let a fresh GF_ONLY
            // observation outrank an older PREFERENCE.
            val priority = safeMemories.filter {
                it.category == BrainCategories.PREFERENCE ||
                    it.personaScope == PersonaScope.GF_ONLY
            }.sortedWith(
                compareByDescending<BrainMemory> {
                    it.category == BrainCategories.PREFERENCE
                }.thenByDescending { it.updatedAt }
            )
            (priority + ranked).distinctBy { it.id to it.text }
        } else {
            ranked
        }
        for (memory in ordered) {
            val line = "- [${memory.category}] ${memory.text}\n"
            if (builder.length + line.length > maxChars) {
                if (builder.length > header.length) break
                // Single oversized memory: truncate, never drop all.
                builder.append(line.take(maxChars - builder.length))
                break
            }
            builder.append(line)
        }
        return if (builder.length <= header.length) {
            ""
        } else {
            builder.toString().trimEnd()
        }
    }

    // ---- Auto-learn extraction (v1.5.23 GF, v1.5.26 all modes) -----
    // Batched gemini-3.5-flash-lite extraction of durable facts
    // from completed user turns in BOTH modes. Pure prompt +
    // parse here; the network call and upsert live in
    // BrainAutoLearner / repository. Scope: PROFILE facts are
    // SHARED_PREFS, everything else is scoped to the mode it
    // was said in (GF_ONLY in GF, NORMAL_ONLY in Normal), so
    // GF memories never leak into Normal and vice versa. The
    // privacy filter still applies on every upsert.

    /** Toast/chip text after an explicit remember is saved. */
    const val EXPLICIT_SAVED_MESSAGE = "Brain me save ho gaya \u2713"

    private val EXPLICIT_REMEMBER = Regex(
        "(?i)\\b(yaad\\s+rakhna|yaad\\s+rakho|yaad\\s+rakh\\s+" +
            "lena|yaad\\s+rakh\\s+lo|note\\s+kar\\s+lo|" +
            "brain\\s+me\\s+save|remember\\s+(that|this)|" +
            "please\\s+remember|save\\s+kar\\s+lo)\\b"
    )

    /**
     * True when the user explicitly asked Nova to remember
     * ("yaad rakhna ...", "remember that ..."). Questions
     * ("yaad hai?") are not explicit remembers.
     */
    fun isExplicitRemember(userTurn: String): Boolean {
        val turn = userTurn.trim()
        if (turn.isEmpty() || turn.endsWith("?")) return false
        return EXPLICIT_REMEMBER.containsMatchIn(turn)
    }

    /**
     * The fact after an explicit-remember phrase, cleaned, or
     * null when nothing follows it / it is secret-bearing.
     * "yaad rakhna, mera exam Monday ko hai" -> the exam fact.
     * A phrase at the END ("... ye yaad rakhna") keeps the
     * preceding statement as the payload.
     */
    fun explicitRememberPayload(userTurn: String): String? {
        val turn = userTurn.trim()
        val match = EXPLICIT_REMEMBER.find(turn) ?: return null
        val after = turn.substring(match.range.last + 1)
            .trim(' ', ',', ':', '-', '.')
        val payload = if (after.length >= 3) {
            after
        } else {
            turn.substring(0, match.range.first)
                .trim(' ', ',', ':', '-', '.')
        }
        return sanitizeText(payload)
    }

    /**
     * Candidates for an explicit remember: deterministic
     * extraction first (profile/preference slots dedupe
     * properly); otherwise the payload itself as an
     * INSTRUCTION so "yaad rakhna X" always saves X.
     * Secret-bearing turns yield nothing (privacy filter).
     */
    fun explicitRememberCandidates(
        userTurn: String,
        mode: NovaPersonaMode
    ): List<BrainCandidate> {
        if (!isExplicitRemember(userTurn)) return emptyList()
        if (containsSecret(userTurn)) return emptyList()
        val extracted = extractCandidates(userTurn)
        if (extracted.isNotEmpty()) {
            return extracted.map { candidate ->
                candidate.copy(
                    personaScope = scopeFor(
                        candidate.category, mode
                    )
                )
            }
        }
        val payload = explicitRememberPayload(userTurn)
            ?: return emptyList()
        return listOf(
            BrainCandidate(
                category = BrainCategories.INSTRUCTION,
                text = payload,
                confidence = 0.95f,
                personaScope = PersonaScope.forMode(mode)
            )
        )
    }

    /** Scope for a learned fact: profile shared, rest per-mode. */
    fun scopeFor(
        category: String,
        mode: NovaPersonaMode
    ): PersonaScope =
        if (category == BrainCategories.PROFILE) {
            PersonaScope.SHARED_PREFS
        } else {
            PersonaScope.forMode(mode)
        }

    fun extractionPrompt(
        userTurns: List<String>,
        mode: NovaPersonaMode
    ): String =
        "Extract long-term facts about the user from these " +
            "chat messages: name, class, city, school, family, " +
            "likes, dislikes, daily routines, goals, projects, " +
            "inside jokes, favourite things, mood patterns, " +
            "standing instructions. Only facts the user stated " +
            "about themselves; ignore questions, one-off " +
            "commands and small talk. " +
            "Reply ONLY with a JSON array, max 5 items, each " +
            "{\"category\":\"PROFILE|PREFERENCE|PROJECT_GOAL|" +
            "PERSON_CONTEXT|INSTRUCTION|OBSERVATION\"," +
            "\"text\":\"short fact in third person, e.g. " +
            "User likes lo-fi\"}. " +
            "Empty array [] if nothing durable. Never include " +
            "passwords, OTP, PIN, phone numbers or secrets.\n" +
            (if (mode.isGf) {
                "These are GF-mode messages; routines, mood " +
                    "and inside jokes matter most.\n"
            } else {
                "These are Normal-mode messages.\n"
            }) +
            userTurns.joinToString("\n") { "- $it" }

    /** GF prompt kept for GfMemoryLearner compatibility. */
    fun gfExtractionPrompt(userTurns: List<String>): String =
        extractionPrompt(userTurns, NovaPersonaMode.GF)

    /**
     * Parses the flash-lite JSON array into scoped
     * candidates; malformed -> empty. Duplicate texts inside
     * one batch collapse (repository dedupes against stored
     * rows). Secret-bearing items are dropped by sanitize.
     */
    fun parseExtraction(
        raw: String,
        mode: NovaPersonaMode
    ): List<BrainCandidate> {
        val start = raw.indexOf('[')
        val end = raw.lastIndexOf(']')
        if (start < 0 || end <= start) return emptyList()
        return runCatching {
            val items = json.parseToJsonElement(
                raw.substring(start, end + 1)
            ).jsonArray
            val seen = mutableSetOf<String>()
            items.take(5).mapNotNull { element ->
                val obj = element as? JsonObject
                    ?: return@mapNotNull null
                val text = obj["text"]?.jsonPrimitive
                    ?.contentOrNull?.let { sanitizeText(it) }
                    ?: return@mapNotNull null
                if (!seen.add(normalize(text))) {
                    return@mapNotNull null
                }
                val category = BrainCategories.sanitize(
                    obj["category"]?.jsonPrimitive
                        ?.contentOrNull
                )
                BrainCandidate(
                    category = category,
                    text = text,
                    confidence = 0.8f,
                    personaScope = scopeFor(category, mode)
                )
            }
        }.getOrDefault(emptyList())
    }

    /** GF parse kept for GfMemoryLearner compatibility. */
    fun parseGfExtraction(raw: String): List<BrainCandidate> =
        parseExtraction(raw, NovaPersonaMode.GF)

    // ---- Export / import JSON ---------------------------------------

    private val json = Json { ignoreUnknownKeys = true }

    fun exportJson(memories: List<BrainMemory>, nowMs: Long): String =
        buildJsonObject {
            put("version", EXPORT_VERSION)
            put("exportedAt", nowMs)
            put(
                "memories",
                buildJsonArray {
                    memories.forEach { memory ->
                        add(
                            buildJsonObject {
                                put("id", memory.id)
                                put("category", memory.category)
                                put("text", memory.text)
                                put("pinned", memory.pinned)
                                put(
                                    "confidence",
                                    memory.confidence.toDouble()
                                )
                                put("updatedAt", memory.updatedAt)
                            put(
                                "personaScope",
                                PersonaScope.encode(
                                    memory.personaScope
                                )
                            )
                            }
                        )
                    }
                }
            )
        }.toString()

    /**
     * Parses an export payload. Secret/blank items are dropped,
     * categories sanitized, count/size capped. Null = malformed.
     */
    fun parseImport(raw: String): List<BrainCandidate>? {
        if (raw.length > MAX_IMPORT_CHARS) return null
        return runCatching {
            val root = json.parseToJsonElement(raw).jsonObject
            val items: JsonArray =
                root["memories"]?.jsonArray ?: return null
            items.take(MAX_IMPORT_ITEMS).mapNotNull { element ->
                val obj = element as? JsonObject
                    ?: return@mapNotNull null
                val text = obj["text"]?.jsonPrimitive
                    ?.contentOrNull?.let { sanitizeText(it) }
                    ?: return@mapNotNull null
                BrainCandidate(
                    category = BrainCategories.sanitize(
                        obj["category"]?.jsonPrimitive?.contentOrNull
                    ),
                    text = text,
                    confidence = obj["confidence"]?.jsonPrimitive
                        ?.contentOrNull?.toFloatOrNull()
                        ?.coerceIn(0f, 1f) ?: 0.8f
                )
            }
        }.getOrNull()
    }

    /** Pinned flags from an import payload, aligned by text. */
    fun parseImportPinned(raw: String): Set<String> =
        runCatching {
            val root = json.parseToJsonElement(raw).jsonObject
            root["memories"]?.jsonArray.orEmpty()
                .mapNotNull { element ->
                    val obj = element as? JsonObject
                        ?: return@mapNotNull null
                    val pinned = obj["pinned"]?.jsonPrimitive
                        ?.contentOrNull == "true"
                    val text = obj["text"]?.jsonPrimitive
                        ?.contentOrNull
                    if (pinned && text != null) {
                        normalize(text)
                    } else {
                        null
                    }
                }.toSet()
        }.getOrDefault(emptySet())
}
