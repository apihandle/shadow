package com.shadow.agent.contacts

import com.shadow.agent.accessibility.ReliabilityLogic
import com.shadow.agent.control.ActionPlan
import com.shadow.agent.control.ControlStep
import com.shadow.agent.control.ControlStepKind
import com.shadow.agent.superassistant.SuperAssistantLogic
import java.net.URLEncoder

/**
 * Contacts + communications logic (v1.5.20 slice B). Pure Kotlin,
 * JVM unit-tested; the Android query side lives in
 * [ContactsProviderReader] (permission-guarded, read-only).
 *
 * Safety contract:
 * - Ambiguity is a hard stop: 2+ plausible matches never dial,
 *   message or open anything — the result asks the user to pick
 *   by name + last-4 digits.
 * - A relationship word ("bhai", "mummy") resolves only through an
 *   explicit Brain relationship hint or a contact literally saved
 *   under that alias. Nova never guesses who "bhai" is.
 * - Direct calling (ACTION_CALL) is planned only for an explicit
 *   user request; otherwise the dialler opens pre-filled (DIAL).
 * - SMS bodies shown to the model are redacted (OTP/banking/UPI).
 */

/** One contact with all its numbers, as read from ContactsContract. */
data class ContactEntry(
    val id: Long,
    val displayName: String,
    val phones: List<String>,
    val starred: Boolean = false,
    val lookupKey: String = ""
)

/**
 * Brain relationship hint, e.g. relation="bhai", contactName="Rohit".
 * Parent builds these from Nova Brain PERSON_CONTEXT memories (see
 * [ContactsAndCommsEngine.relationshipsFromBrainTexts]) or any map
 * of relation -> name via [ContactsAndCommsEngine.relationshipHints].
 */
data class RelationshipHint(
    val relation: String,
    val contactName: String = "",
    val phoneLast4: String = ""
)

enum class ContactMatchReason {
    EXACT, RELATIONSHIP, ALIAS, PHONETIC, PREFIX, FUZZY, NUMBER
}

data class ScoredContact(
    val contact: ContactEntry,
    val phone: String,
    val score: Double,
    val reason: ContactMatchReason
) {
    /** "Rahul Sharma (…4321)" — the only form used in prompts. */
    val promptLabel: String
        get() = "${contact.displayName} " +
            "(…${ContactsAndCommsEngine.last4(phone)})"
}

enum class ResolveStatus { RESOLVED, AMBIGUOUS, NOT_FOUND, INVALID }

data class ResolveResult(
    val status: ResolveStatus,
    val match: ScoredContact? = null,
    val candidates: List<ScoredContact> = emptyList(),
    val prompt: String = ""
) {
    val isResolved: Boolean get() = status == ResolveStatus.RESOLVED
}

/** One call-log row (CallLog.Calls type constants as raw ints). */
data class CallLogEntry(
    val number: String,
    val cachedName: String = "",
    val type: Int = 0,
    val dateMs: Long = 0L,
    val durationSec: Long = 0L
)

/** One SMS row, body already redacted by [ContactsAndCommsEngine]. */
data class SmsEntry(
    val address: String,
    val body: String,
    val dateMs: Long = 0L,
    val read: Boolean = true
)

object ContactsAndCommsEngine {

    /** Minimum score for a name to count as a plausible match. */
    const val MATCH_THRESHOLD = 70.0

    /** Top two within this margin = ambiguous, stop and ask. */
    const val AMBIGUITY_MARGIN = 8.0

    const val MAX_CANDIDATES = 6

    // ---- Normalisation / phonetics --------------------------------

    private val FILLER_WORDS = setOf(
        "ko", "call", "karo", "kar", "phone", "number", "wala",
        "wali", "wale", "ji", "please", "plz", "the", "to", "se",
        "baat", "lagao", "milao", "dial", "message", "sms",
        "bhejo", "send", "karke", "mera", "meri", "mere", "my"
    )

    /** Lowercase, punctuation-free, single-spaced name. */
    fun normalizeName(raw: String): String = raw.lowercase()
        .replace(Regex("""[^\p{L}\p{N} ]"""), " ")
        .replace(Regex("""\s+"""), " ")
        .trim()

    /**
     * Hinglish phonetic fold so spelling variants collide:
     * Vikash/Vikas, ph/f, v/w, z/j, sh/s, ch/c, bh/b, doubled
     * letters, long vowels (aa/ee/oo), silent trailing h/e.
     * Applied per token; deliberately lossy — used only for
     * scoring, never shown to the user.
     */
    fun phoneticKey(raw: String): String =
        normalizeName(raw).split(' ')
            .filter { it.isNotEmpty() }
            .joinToString(" ") { phoneticToken(it) }

    private fun phoneticToken(token: String): String {
        var t = token
        // Order matters: digraphs before single-letter folds.
        t = t.replace("ph", "f")
            .replace("sh", "s")
            .replace("chh", "c").replace("ch", "c")
            .replace("bh", "b").replace("dh", "d")
            .replace("gh", "g").replace("jh", "j")
            .replace("kh", "k").replace("th", "t")
            .replace("zh", "j")
            .replace('w', 'v').replace('z', 'j')
            .replace('q', 'k').replace('x', 'k')
            .replace("aa", "a").replace("ee", "i")
            .replace("oo", "u").replace("ai", "e")
            .replace("au", "o")
        // Collapse doubled letters (Mummy -> mumi after y->i below).
        t = t.replace(Regex("""(.)\1+"""), "$1")
        t = t.replace('y', 'i')
        if (t.length > 2 && (t.endsWith("h") || t.endsWith("e"))) {
            t = t.dropLast(1)
        }
        return t
    }

    /** Classic Levenshtein distance (names are short). */
    fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(
                    prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost
                )
            }
            val swap = prev; prev = curr; curr = swap
        }
        return prev[b.length]
    }

    // ---- Relationship aliases --------------------------------------

    /** Canonical relation -> every Hinglish/English alias for it. */
    val RELATION_ALIASES: Map<String, Set<String>> = mapOf(
        "mother" to setOf(
            "mother", "mom", "mummy", "mummi", "maa", "ma", "mata",
            "ammi", "mommy"
        ),
        "father" to setOf(
            "father", "dad", "papa", "pita", "abbu", "daddy", "baba"
        ),
        "brother" to setOf(
            "brother", "bhai", "bhaiya", "bhaiyya", "bro", "anna"
        ),
        "sister" to setOf(
            "sister", "behen", "behan", "didi", "sis", "akka"
        ),
        "friend" to setOf("friend", "dost", "yaar", "mitra"),
        "teacher" to setOf("teacher", "sir", "madam", "guru"),
        "grandmother" to setOf("grandmother", "dadi", "nani", "daadi"),
        "grandfather" to setOf("grandfather", "dada", "nana", "daada"),
        "wife" to setOf("wife", "biwi", "patni"),
        "husband" to setOf("husband", "pati")
    )

    private val ALIAS_TO_RELATION: Map<String, String> =
        RELATION_ALIASES.flatMap { (relation, aliases) ->
            aliases.map { it to relation }
        }.toMap()

    /**
     * Canonical relation for a query ("mummy" -> "mother",
     * "bhai ko call karo" -> "brother"), or null when the query is
     * a person's name rather than a relationship word. Only a
     * query that is *just* the relation (+ fillers) counts, so
     * "Rahul bhai" still resolves as the name Rahul.
     */
    fun canonicalRelation(query: String): String? {
        val tokens = meaningfulTokens(query)
        if (tokens.size != 1) return null
        return ALIAS_TO_RELATION[tokens[0]]
            ?: ALIAS_TO_RELATION[phoneticKey(tokens[0])]
    }

    /** Query tokens with Hinglish filler words removed. */
    fun meaningfulTokens(query: String): List<String> =
        normalizeName(query).split(' ')
            .filter { it.isNotEmpty() && it !in FILLER_WORDS }

    /** Map of relation -> name (any alias keys) into hints. */
    fun relationshipHints(
        byRelation: Map<String, String>
    ): List<RelationshipHint> = byRelation.entries
        .filter { it.value.isNotBlank() }
        .map { (relation, name) ->
            RelationshipHint(
                relation = ALIAS_TO_RELATION[
                    normalizeName(relation)
                ] ?: normalizeName(relation),
                contactName = name.trim()
            )
        }

    private val BRAIN_RELATION = Regex(
        """(?i)user'?s\s+(\w+)\s+is\s+named\s+(.+)"""
    )

    /**
     * Hints from Nova Brain PERSON_CONTEXT texts such as
     * "User's bhai is named Rohit" / "User's mother is named Sunita"
     * (the exact shape BrainLogic extraction produces).
     */
    fun relationshipsFromBrainTexts(
        texts: List<String>
    ): List<RelationshipHint> = texts.mapNotNull { text ->
        val match = BRAIN_RELATION.find(text.trim())
            ?: return@mapNotNull null
        val relation = ALIAS_TO_RELATION[
            normalizeName(match.groupValues[1])
        ] ?: return@mapNotNull null
        val name = match.groupValues[2].trim()
            .trim('.', ',', ' ')
        if (name.isEmpty()) {
            null
        } else {
            RelationshipHint(relation, name)
        }
    }

    // ---- Phone numbers ---------------------------------------------

    /**
     * Canonical digits for comparison: strips formatting, a leading
     * +91 / 91 country code (12-digit) or 0 trunk (11-digit) so
     * "+91 98765 43210", "09876543210" and "9876543210" all match.
     */
    fun canonicalPhoneDigits(raw: String): String {
        var digits = raw.filter { it.isDigit() }
        if (digits.length == 12 && digits.startsWith("91")) {
            digits = digits.drop(2)
        } else if (digits.length == 11 && digits.startsWith("0")) {
            digits = digits.drop(1)
        }
        return digits
    }

    fun last4(phone: String): String =
        canonicalPhoneDigits(phone).takeLast(4)
            .ifEmpty { "????" }

    /** "+91 ••••••3210" style mask; never the full number. */
    fun maskedPhone(phone: String): String {
        val digits = canonicalPhoneDigits(phone)
        return if (digits.length <= 4) {
            "…" + digits
        } else {
            "…" + digits.takeLast(4)
        }
    }

    fun isPlausiblePhone(raw: String): Boolean =
        ReliabilityLogic.sanitizePhone(raw) != null &&
            canonicalPhoneDigits(raw).length in 5..15

    // ---- Resolution -------------------------------------------------

    /**
     * Resolve a spoken/typed query to exactly one contact+number.
     *
     * Order: bare number -> relationship hint -> alias-saved
     * contact -> fuzzy/phonetic name scoring. [last4Hint] (the
     * user's answer to a disambiguation prompt) filters candidates
     * before the ambiguity check. AMBIGUOUS always stops: callers
     * must show [ResolveResult.prompt] and wait.
     */
    fun resolve(
        query: String,
        contacts: List<ContactEntry>,
        relationships: List<RelationshipHint> = emptyList(),
        last4Hint: String? = null
    ): ResolveResult {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            return ResolveResult(
                ResolveStatus.INVALID,
                prompt = "Kisko call/message karna hai? Naam batao."
            )
        }
        // Bare number query ("98765 43210 ko call karo").
        val digitsOnly = trimmed.filter { it.isDigit() }
        val letters = trimmed.count { it.isLetter() }
        if (digitsOnly.length >= 5 && letters <= 4) {
            return resolveByNumber(trimmed, contacts)
        }

        val relation = canonicalRelation(trimmed)
        if (relation != null) {
            return resolveRelation(
                relation, trimmed, contacts, relationships,
                last4Hint
            )
        }

        val scored = scoreAll(trimmed, contacts)
            .filter { candidate ->
                last4Hint.isNullOrBlank() ||
                    last4(candidate.phone) ==
                    last4Hint.filter { it.isDigit() }.takeLast(4)
            }
        return decide(scored, trimmed)
    }

    private fun resolveRelation(
        relation: String,
        originalQuery: String,
        contacts: List<ContactEntry>,
        relationships: List<RelationshipHint>,
        last4Hint: String?
    ): ResolveResult {
        val hint = relationships.firstOrNull {
            (ALIAS_TO_RELATION[normalizeName(it.relation)]
                ?: normalizeName(it.relation)) == relation
        }
        if (hint != null && hint.contactName.isNotBlank()) {
            // Resolve the hinted name, but keep the ambiguity stop:
            // two contacts with that name still ask the user.
            val scored = scoreAll(hint.contactName, contacts)
                .map {
                    it.copy(
                        score = maxOf(it.score, 96.0),
                        reason = ContactMatchReason.RELATIONSHIP
                    )
                }
                .filter { candidate ->
                    val wanted = last4Hint?.filter { c -> c.isDigit() }
                        ?.takeLast(4)?.takeIf { it.isNotEmpty() }
                        ?: hint.phoneLast4.filter { c -> c.isDigit() }
                            .takeLast(4).takeIf { it.isNotEmpty() }
                    wanted == null || last4(candidate.phone) == wanted
                }
            if (scored.isNotEmpty()) return decide(scored, originalQuery)
            return ResolveResult(
                ResolveStatus.NOT_FOUND,
                prompt = "Brain me $relation ka naam " +
                    "\"${hint.contactName}\" hai, par contacts me " +
                    "nahi mila. Number bata do ya contact save karu?"
            )
        }
        // No hint: only a contact literally saved under an alias
        // ("Mummy", "Bhai") may match — never a guessed person.
        val aliases = RELATION_ALIASES[relation].orEmpty()
        val aliasScored = contacts.flatMap { contact ->
            val tokens = normalizeName(contact.displayName)
                .split(' ').toSet()
            if (tokens.intersect(aliases).isEmpty()) {
                emptyList()
            } else {
                contact.phones.map { phone ->
                    ScoredContact(
                        contact, phone, 95.0,
                        ContactMatchReason.ALIAS
                    )
                }
            }
        }.filter { candidate ->
            last4Hint.isNullOrBlank() ||
                last4(candidate.phone) ==
                last4Hint.filter { it.isDigit() }.takeLast(4)
        }
        if (aliasScored.isNotEmpty()) {
            return decide(aliasScored, originalQuery)
        }
        return ResolveResult(
            ResolveStatus.NOT_FOUND,
            prompt = "$relation ka contact nahi mila. " +
                "Unka naam ya number bata do — main guess nahi karungi."
        )
    }

    /** Resolve by full/partial number (suffix match, last-4+). */
    fun resolveByNumber(
        number: String,
        contacts: List<ContactEntry>
    ): ResolveResult {
        val wanted = canonicalPhoneDigits(number)
        if (wanted.length < 4) {
            return ResolveResult(
                ResolveStatus.INVALID,
                prompt = "Number adhoora lag raha hai — " +
                    "poora number batao."
            )
        }
        val matches = contacts.flatMap { contact ->
            contact.phones.mapNotNull { phone ->
                val digits = canonicalPhoneDigits(phone)
                when {
                    digits == wanted -> ScoredContact(
                        contact, phone, 100.0,
                        ContactMatchReason.NUMBER
                    )
                    wanted.length >= 7 && digits.endsWith(wanted) ->
                        ScoredContact(
                            contact, phone, 92.0,
                            ContactMatchReason.NUMBER
                        )
                    wanted.length == 4 && digits.endsWith(wanted) ->
                        ScoredContact(
                            contact, phone, 85.0,
                            ContactMatchReason.NUMBER
                        )
                    else -> null
                }
            }
        }.sortedByDescending { it.score }
        if (matches.isEmpty()) {
            // Unknown number is still callable as a raw number:
            // report NOT_FOUND with the number in the prompt so the
            // parent can ask "ye number save nahi hai, call karu?".
            return ResolveResult(
                ResolveStatus.NOT_FOUND,
                prompt = "Ye number contacts me save nahi hai " +
                    "(${maskedPhone(number)})."
            )
        }
        return decide(matches, number)
    }

    private fun decide(
        scored: List<ScoredContact>,
        query: String
    ): ResolveResult {
        val plausible = scored
            .filter { it.score >= MATCH_THRESHOLD }
            .sortedWith(
                compareByDescending<ScoredContact> { it.score }
                    .thenBy { it.contact.displayName.lowercase() }
            )
            .take(MAX_CANDIDATES)
        if (plausible.isEmpty()) {
            return ResolveResult(
                ResolveStatus.NOT_FOUND,
                prompt = "\"$query\" naam ka contact nahi mila."
            )
        }
        val top = plausible[0]
        val second = plausible.getOrNull(1)
        val ambiguous = second != null &&
            top.score - second.score <= AMBIGUITY_MARGIN
        if (ambiguous) {
            val options = plausible.joinToString(", ") {
                it.promptLabel
            }
            return ResolveResult(
                status = ResolveStatus.AMBIGUOUS,
                candidates = plausible,
                prompt = "Ek se zyada match mile: $options. " +
                    "Kaun sa wala? Naam ke saath last 4 digit batao."
            )
        }
        return ResolveResult(
            status = ResolveStatus.RESOLVED,
            match = top,
            candidates = plausible,
            prompt = top.promptLabel
        )
    }

    /** Score every contact+phone against a name query. */
    fun scoreAll(
        query: String,
        contacts: List<ContactEntry>
    ): List<ScoredContact> {
        val queryName = meaningfulTokens(query).joinToString(" ")
            .ifEmpty { normalizeName(query) }
        return contacts.flatMap { contact ->
            val (score, reason) = scoreName(
                queryName, contact.displayName
            )
            if (score < MATCH_THRESHOLD) {
                emptyList()
            } else {
                contact.phones.map { phone ->
                    ScoredContact(contact, phone, score, reason)
                }
            }
        }
    }

    /**
     * Name similarity 0..100 with the reason. Exact > phonetic >
     * prefix > edit-distance fuzzy. Token-aware: "Vikas" matches
     * "Vikash Kushwaha" phonetically on the first token.
     */
    fun scoreName(
        query: String,
        displayName: String
    ): Pair<Double, ContactMatchReason> {
        val q = normalizeName(query)
        val name = normalizeName(displayName)
        if (q.isEmpty() || name.isEmpty()) {
            return 0.0 to ContactMatchReason.FUZZY
        }
        if (q == name) return 100.0 to ContactMatchReason.EXACT
        val qTokens = q.split(' ')
        val nameTokens = name.split(' ')
        if (qTokens.all { it in nameTokens }) {
            // "Rahul" inside "Rahul Sharma": strong but not exact,
            // so two Rahuls stay ambiguous.
            return 90.0 to ContactMatchReason.PREFIX
        }
        val qPhonetic = phoneticKey(q)
        val namePhonetic = phoneticKey(name)
        if (qPhonetic == namePhonetic) {
            return 94.0 to ContactMatchReason.PHONETIC
        }
        val namePhoneticTokens = namePhonetic.split(' ')
        if (qPhonetic.split(' ').all { it in namePhoneticTokens }) {
            return 88.0 to ContactMatchReason.PHONETIC
        }
        if (name.startsWith(q) || q.startsWith(name)) {
            return 84.0 to ContactMatchReason.PREFIX
        }
        if (nameTokens.any { it.startsWith(q) && q.length >= 3 }) {
            return 80.0 to ContactMatchReason.PREFIX
        }
        // Fuzzy: best token pair by edit-distance ratio.
        var best = 0.0
        for (qt in qTokens) {
            for (nt in nameTokens) {
                val maxLen = maxOf(qt.length, nt.length)
                if (maxLen == 0) continue
                val ratio = 1.0 -
                    levenshtein(phoneticKey(qt), phoneticKey(nt))
                        .toDouble() / maxLen
                if (ratio > best) best = ratio
            }
        }
        val fuzzy = best * 82.0
        return if (fuzzy >= MATCH_THRESHOLD) {
            fuzzy to ContactMatchReason.FUZZY
        } else {
            fuzzy to ContactMatchReason.FUZZY
        }
    }

    // ---- Save / edit contact intents --------------------------------
    // IntentSpec has no mime-type field, so builders put it in
    // extras[MIME_EXTRA]; the parent must apply it as Intent.type.
    // (Flagged in the slice-B report for parent integration.)

    const val MIME_EXTRA = "__mime_type"

    /**
     * Insert-contact intent (opens the system editor pre-filled;
     * the user taps Save — Nova never writes contacts silently).
     * Null when name/phone are not plausible.
     */
    fun saveContactIntent(
        name: String,
        phone: String,
        email: String = ""
    ): ReliabilityLogic.IntentSpec? {
        val cleanName = name.trim().take(80)
        val cleanPhone = ReliabilityLogic.sanitizePhone(phone)
            ?: return null
        if (cleanName.isEmpty()) return null
        val extras = mutableMapOf(
            MIME_EXTRA to "vnd.android.cursor.dir/contact",
            "name" to cleanName,
            "phone" to cleanPhone
        )
        if (email.contains("@")) extras["email"] = email.trim()
        return ReliabilityLogic.IntentSpec(
            action = "android.intent.action.INSERT",
            uri = "content://com.android.contacts/contacts",
            extras = extras
        )
    }

    /** Edit-contact intent for an existing contact id. */
    fun editContactIntent(
        contactId: Long,
        newPhone: String = "",
        newName: String = ""
    ): ReliabilityLogic.IntentSpec? {
        if (contactId <= 0) return null
        val extras = mutableMapOf<String, String>()
        if (newName.isNotBlank()) extras["name"] = newName.trim()
        if (newPhone.isNotBlank()) {
            extras["phone"] = ReliabilityLogic
                .sanitizePhone(newPhone) ?: return null
        }
        return ReliabilityLogic.IntentSpec(
            action = "android.intent.action.EDIT",
            uri = "content://com.android.contacts/contacts/" +
                contactId,
            extras = extras
        )
    }

    /** Save flow as a confirm-first plan (never silent write). */
    fun saveContactPlan(name: String, phone: String): ActionPlan {
        val intent = saveContactIntent(name, phone)
            ?: return ActionPlan.blocked(
                "Naam ya number sahi nahi lag raha — " +
                    "contact save nahi kiya."
            )
        return ActionPlan.of(
            steps = listOf(
                ControlStep(
                    ControlStepKind.OPEN_INTENT,
                    "Open contact editor for $name",
                    intent = intent
                )
            ),
            verification = "Contact editor shows $name / " +
                maskedPhone(phone) + "; user taps Save.",
            summary = "Save $name (${maskedPhone(phone)})?",
            requiresConfirmation = true
        )
    }

    // ---- Call / SMS plans -------------------------------------------

    /**
     * make_call plan. Direct ACTION_CALL only when
     * [explicitUserRequest] ("call karo" said by the user, already
     * confirmed by SafetyGate in the parent); otherwise ACTION_DIAL
     * pre-fills the dialler and the user taps call. Ambiguous /
     * unresolved results are a hard stop.
     */
    fun callPlan(
        result: ResolveResult,
        explicitUserRequest: Boolean
    ): ActionPlan {
        if (!result.isResolved) {
            return ActionPlan.blocked(
                result.prompt.ifEmpty { "Contact resolve nahi hua." }
            )
        }
        val match = result.match!!
        return callPlanForNumber(
            match.phone, match.contact.displayName,
            explicitUserRequest
        )
    }

    fun callPlanForNumber(
        phone: String,
        displayName: String = "",
        explicitUserRequest: Boolean
    ): ActionPlan {
        val clean = ReliabilityLogic.sanitizePhone(phone)
            ?: return ActionPlan.blocked(
                "Number sahi nahi hai — call nahi lagayi."
            )
        val label = displayName.ifBlank { maskedPhone(clean) }
        val intent = ReliabilityLogic.IntentSpec(
            action = if (explicitUserRequest) {
                "android.intent.action.CALL"
            } else {
                "android.intent.action.DIAL"
            },
            uri = "tel:" + URLEncoder.encode(clean, "UTF-8")
                .replace("+", "%2B")
        )
        return ActionPlan.of(
            steps = listOf(
                ControlStep(
                    ControlStepKind.OPEN_INTENT,
                    if (explicitUserRequest) {
                        "Call $label"
                    } else {
                        "Open dialler for $label"
                    },
                    target = clean,
                    intent = intent
                )
            ),
            verification = if (explicitUserRequest) {
                "In-call screen for $label is visible."
            } else {
                "Dialler shows ${maskedPhone(clean)}; " +
                    "user taps call."
            },
            summary = "Call $label (${maskedPhone(clean)})",
            requiresConfirmation = !explicitUserRequest
        )
    }

    /**
     * SMS plan: always a composer draft (SENDTO). Nova never sends
     * SMS directly (no SEND_SMS permission in this slice); the
     * user taps send. A message that itself contains an OTP /
     * password / card pattern needs explicit confirmation.
     */
    fun smsPlan(
        result: ResolveResult,
        message: String
    ): ActionPlan {
        if (!result.isResolved) {
            return ActionPlan.blocked(
                result.prompt.ifEmpty { "Contact resolve nahi hua." }
            )
        }
        val match = result.match!!
        val intent = ReliabilityLogic.prepareSms(
            match.phone, message.trim()
        ) ?: return ActionPlan.blocked(
            "Number sahi nahi hai — SMS draft nahi banaya."
        )
        val secretBearing =
            SuperAssistantLogic.redactNotificationText(message) !=
                message
        return ActionPlan.of(
            steps = listOf(
                ControlStep(
                    ControlStepKind.OPEN_INTENT,
                    "Open SMS composer for " +
                        match.contact.displayName,
                    target = match.phone,
                    text = message.trim(),
                    intent = intent
                )
            ),
            verification = "SMS composer shows " +
                match.promptLabel + " with the draft; user taps send.",
            summary = if (secretBearing) {
                "Message me OTP/secret jaisa kuch hai — " +
                    "bhejne se pehle confirm karo."
            } else {
                "SMS draft for ${match.promptLabel}"
            },
            requiresConfirmation = true
        )
    }

    /**
     * In-call control plan: speaker_on / speaker_off / mute /
     * unmute / end_call / hold / unhold. Executed by the parent
     * via AudioManager / TelecomManager (see ContactsProviderReader
     * CallAudioHelper); end_call always confirms first unless the
     * user just said it ([explicitUserRequest]).
     */
    fun callControlPlan(
        action: String,
        explicitUserRequest: Boolean = false
    ): ActionPlan {
        val key = action.trim().lowercase()
            .replace(' ', '_').replace('-', '_')
        val known = setOf(
            "speaker_on", "speaker_off", "mute", "unmute",
            "end_call", "hold", "unhold", "answer", "reject"
        )
        if (key !in known) {
            return ActionPlan.blocked(
                "Unknown call action '$action'. Use: " +
                    known.joinToString(", ") + "."
            )
        }
        return ActionPlan.of(
            steps = listOf(
                ControlStep(
                    ControlStepKind.SYSTEM_ACTION,
                    "Call control: $key",
                    target = key
                )
            ),
            verification = when (key) {
                "speaker_on" -> "Audio route is speaker."
                "speaker_off" -> "Audio route is earpiece/bluetooth."
                "mute" -> "Microphone is muted in the call UI."
                "unmute" -> "Microphone is unmuted in the call UI."
                "end_call", "reject" -> "Call UI is gone."
                "answer" -> "In-call screen is visible."
                else -> "Call state shows $key."
            },
            summary = key,
            requiresConfirmation =
                key in setOf("end_call", "reject", "answer") &&
                    !explicitUserRequest
        )
    }

    // ---- Call log ----------------------------------------------------

    /** CallLog.Calls type int -> short label. */
    fun callTypeLabel(type: Int): String = when (type) {
        1 -> "incoming"
        2 -> "outgoing"
        3 -> "missed"
        4 -> "voicemail"
        5 -> "rejected"
        6 -> "blocked"
        7 -> "answered elsewhere"
        else -> "call"
    }

    fun formatDuration(durationSec: Long): String {
        if (durationSec <= 0) return "0s"
        val minutes = durationSec / 60
        val seconds = durationSec % 60
        return if (minutes > 0) "${minutes}m ${seconds}s"
        else "${seconds}s"
    }

    /**
     * Model-safe call-log lines: contact name when known, else a
     * masked number (last-4 only). Newest first, capped.
     */
    fun formatCallLog(
        entries: List<CallLogEntry>,
        contacts: List<ContactEntry> = emptyList(),
        limit: Int = 20
    ): List<String> = entries
        .sortedByDescending { it.dateMs }
        .take(limit.coerceIn(1, 50))
        .map { entry ->
            val name = entry.cachedName.trim().ifEmpty {
                resolveByNumber(entry.number, contacts)
                    .match?.contact?.displayName.orEmpty()
            }
            val who = name.ifEmpty { maskedPhone(entry.number) }
            val duration = if (entry.durationSec > 0) {
                ", ${formatDuration(entry.durationSec)}"
            } else {
                ""
            }
            "$who — ${callTypeLabel(entry.type)}$duration"
        }

    // ---- SMS redaction / formatting ----------------------------------

    private val BARE_OTP_NEAR_KEYWORD = Regex(
        """(?i)\b(otp|code|pin|password)\b[^\d\n]{0,25}(\d{4,8})\b"""
    )
    private val LONG_PHONE_IN_BODY = Regex(
        """(?<!\d)(?:\+?91[\s-]?|0)?[6-9]\d{4}[\s-]?\d{5}(?!\d)"""
    )

    /**
     * Redact an SMS body before it reaches the model: OTP/banking/
     * UPI/card via SuperAssistantLogic, plus bare codes near OTP
     * keywords and full phone numbers inside the body.
     */
    fun redactSms(body: String): String {
        var out = SuperAssistantLogic.redactNotificationText(body)
        out = BARE_OTP_NEAR_KEYWORD.replace(out) { match ->
            match.value.replace(
                match.groupValues[2],
                SuperAssistantLogic.REDACTED
            )
        }
        out = LONG_PHONE_IN_BODY.replace(out) { match ->
            maskedPhone(match.value)
        }
        return out
    }

    /** True when an SMS looks like OTP/banking (withhold body). */
    fun isSensitiveSms(sender: String, body: String): Boolean =
        SuperAssistantLogic.isSensitiveNotification(
            sender, body, ""
        )

    /** Model-safe SMS lines; sensitive bodies withheld entirely. */
    fun formatSmsList(
        entries: List<SmsEntry>,
        limit: Int = 20
    ): List<String> = entries
        .sortedByDescending { it.dateMs }
        .take(limit.coerceIn(1, 50))
        .map { entry ->
            val sender = entry.address.trim()
                .ifEmpty { "unknown" }
            val safeSender =
                if (sender.count { it.isDigit() } >= 7) {
                    maskedPhone(sender)
                } else {
                    sender
                }
            val text = if (isSensitiveSms(sender, entry.body)) {
                "[sensitive SMS - content withheld]"
            } else {
                redactSms(entry.body).take(240)
            }
            val unread = if (entry.read) "" else " (unread)"
            "$safeSender$unread: $text"
        }
}
