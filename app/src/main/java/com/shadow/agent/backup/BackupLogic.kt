package com.shadow.agent.backup

import com.shadow.agent.study.Flashcard
import com.shadow.agent.study.FlashcardLogic
import com.shadow.agent.study.StudyProfile
import com.shadow.agent.superassistant.SuperAssistantLogic
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Pure .novabak backup codec (v1.5.7): versioned JSON bundling
 * the study profile, SM-2 flashcards, custom routines and safe
 * UI preferences for SAF export/import.
 *
 * Hard secret exclusion: export is built field-by-field from an
 * allowlist and safe prefs pass through [filterSafePrefs], so
 * Gemini API keys, AndroidKeyStore material and ephemeral
 * notification/clipboard data can never enter a backup — they
 * are never even read by the backup layer. Import validates the
 * whole file (schemaVersion, types, caps) before anything is
 * committed; see BackupManager for atomic rollback.
 */
object BackupLogic {

    const val SCHEMA_VERSION = 1

    /** Import guard: files larger than this are rejected unread. */
    const val MAX_IMPORT_BYTES = 1024 * 1024

    /** Export target: a normal backup stays well under this. */
    const val MAX_EXPORT_BYTES = 250 * 1024

    const val FILE_NAME = "nova-backup.novabak"
    const val MIME_TYPE = "application/json"

    /**
     * The only preference keys a backup may carry. Anything else
     * (api keys, keystore blobs, notification/clipboard caches,
     * update bookkeeping, onboarding/biometric flags) is stripped
     * on export and ignored on import.
     */
    val SAFE_PREF_KEYS = setOf(
        "appearanceMode",
        "cursorTheme",
        "safetyStrictMode",
        "voicePreset",
        "liveModel",
        "wakeWordOptIn"
    )

    private val BOOLEAN_PREF_KEYS = setOf(
        "safetyStrictMode", "wakeWordOptIn"
    )

    /** Allowlist filter: the secret-stripping core. */
    fun filterSafePrefs(
        prefs: Map<String, String>
    ): Map<String, String> =
        prefs.filterKeys { it in SAFE_PREF_KEYS }

    data class NovaBackup(
        val schemaVersion: Int = SCHEMA_VERSION,
        val exportedAtEpoch: Long = 0L,
        val studyProfile: StudyProfile? = null,
        val flashcards: List<Flashcard> = emptyList(),
        val customRoutines: List<SuperAssistantLogic.Routine> =
            emptyList(),
        val safePrefs: Map<String, String> = emptyMap()
    )

    sealed interface DecodeResult {
        data class Valid(val backup: NovaBackup) : DecodeResult
        data class Invalid(val reason: String) : DecodeResult
    }

    /**
     * Encodes a backup, or null when it would exceed
     * [MAX_EXPORT_BYTES] / the routine cap (callers must not
     * write a partial file then). Safe prefs are allowlist-
     * filtered here even if the caller passed extra keys.
     */
    fun encode(backup: NovaBackup): String? {
        val routinesJson = SuperAssistantLogic.encodeRoutines(
            backup.customRoutines.filter { !it.builtin }
        ) ?: return null
        val root = buildJsonObject {
            put("schemaVersion", SCHEMA_VERSION)
            put("exportedAtEpoch", backup.exportedAtEpoch)
            val profile = backup.studyProfile
            if (profile == null) {
                put("studyProfile", JsonNull)
            } else {
                put(
                    "studyProfile",
                    Json.parseToJsonElement(
                        StudyProfile.encode(profile)
                    )
                )
            }
            put(
                "flashcards",
                Json.parseToJsonElement(
                    FlashcardLogic.encode(
                        FlashcardLogic.prune(backup.flashcards)
                    )
                )
            )
            put(
                "customRoutines",
                Json.parseToJsonElement(routinesJson)
            )
            put("safePrefs", buildJsonObject {
                filterSafePrefs(backup.safePrefs)
                    .forEach { (key, value) -> put(key, value) }
            })
        }
        val text = root.toString()
        return text.takeIf {
            it.toByteArray(Charsets.UTF_8).size <= MAX_EXPORT_BYTES
        }
    }

    /**
     * Validates and decodes an imported backup. Nothing is
     * committed by this function; any structural problem returns
     * [DecodeResult.Invalid] with a user-readable reason.
     * [byteSize] is the file's byte count when known (SAF read),
     * checked against the 1 MB cap before parsing.
     */
    fun decode(text: String, byteSize: Int? = null): DecodeResult {
        val size = byteSize ?: text.toByteArray(Charsets.UTF_8).size
        if (size > MAX_IMPORT_BYTES) {
            return DecodeResult.Invalid(
                "Backup file 1 MB se badi hai — restore nahi kiya."
            )
        }
        if (text.isBlank()) {
            return DecodeResult.Invalid("Backup file khaali hai.")
        }
        val root = runCatching {
            Json.parseToJsonElement(text).jsonObject
        }.getOrNull() ?: return DecodeResult.Invalid(
            "Backup file valid JSON nahi hai — restore nahi kiya."
        )

        val schema = root["schemaVersion"]?.let {
            runCatching { it.jsonPrimitive }.getOrNull()
        }
        if (schema == null || schema.isString ||
            schema.contentOrNull?.toIntOrNull() != SCHEMA_VERSION
        ) {
            return DecodeResult.Invalid(
                "Backup ka schemaVersion support nahi hota " +
                    "(chahiye $SCHEMA_VERSION) — restore nahi kiya."
            )
        }
        val exportedAt = root["exportedAtEpoch"]?.let { element ->
            runCatching { element.jsonPrimitive.longOrNull }
                .getOrNull()
                ?: return DecodeResult.Invalid(
                    "Backup me exportedAtEpoch galat hai."
                )
        } ?: 0L

        val profile = when (val parsed = parseProfile(root)) {
            is ProfileParse.Ok -> parsed.profile
            is ProfileParse.Bad -> return DecodeResult.Invalid(
                parsed.reason
            )
        }
        val flashcards = when (val parsed = parseFlashcards(root)) {
            is CardsParse.Ok -> parsed.cards
            is CardsParse.Bad -> return DecodeResult.Invalid(
                parsed.reason
            )
        }
        val routines = when (val parsed = parseRoutines(root)) {
            is RoutinesParse.Ok -> parsed.routines
            is RoutinesParse.Bad -> return DecodeResult.Invalid(
                parsed.reason
            )
        }
        val safePrefs = when (val parsed = parseSafePrefs(root)) {
            is PrefsParse.Ok -> parsed.prefs
            is PrefsParse.Bad -> return DecodeResult.Invalid(
                parsed.reason
            )
        }
        return DecodeResult.Valid(
            NovaBackup(
                schemaVersion = SCHEMA_VERSION,
                exportedAtEpoch = exportedAt,
                studyProfile = profile,
                flashcards = flashcards,
                customRoutines = routines,
                safePrefs = safePrefs
            )
        )
    }

    // ---- section parsers (strict types, no silent coercion) ----

    private sealed interface ProfileParse {
        data class Ok(val profile: StudyProfile?) : ProfileParse
        data class Bad(val reason: String) : ProfileParse
    }

    private fun parseProfile(root: JsonObject): ProfileParse {
        val element = root["studyProfile"]
            ?: return ProfileParse.Ok(null)
        if (element is JsonNull) return ProfileParse.Ok(null)
        val obj = runCatching { element.jsonObject }.getOrNull()
            ?: return ProfileParse.Bad(
                "Backup me studyProfile galat hai."
            )
        for (key in listOf("classOrLevel", "currentTopic",
            "language")) {
            val value = obj[key] ?: continue
            if (!isJsonString(value)) {
                return ProfileParse.Bad(
                    "Backup me studyProfile.$key galat hai."
                )
            }
        }
        for (key in listOf("subjects", "weakAreas")) {
            val value = obj[key] ?: continue
            val array = runCatching { value.jsonArray }.getOrNull()
                ?: return ProfileParse.Bad(
                    "Backup me studyProfile.$key galat hai."
                )
            if (array.any { !isJsonString(it) }) {
                return ProfileParse.Bad(
                    "Backup me studyProfile.$key galat hai."
                )
            }
        }
        return ProfileParse.Ok(StudyProfile.decode(obj.toString()))
    }

    private sealed interface CardsParse {
        data class Ok(val cards: List<Flashcard>) : CardsParse
        data class Bad(val reason: String) : CardsParse
    }

    private fun parseFlashcards(root: JsonObject): CardsParse {
        val element = root["flashcards"]
            ?: return CardsParse.Ok(emptyList())
        val array = runCatching { element.jsonArray }.getOrNull()
            ?: return CardsParse.Bad(
                "Backup me flashcards galat hain."
            )
        if (array.size > FlashcardLogic.MAX_CARDS) {
            return CardsParse.Bad(
                "Backup me flashcards ${FlashcardLogic.MAX_CARDS} " +
                    "se zyada hain."
            )
        }
        for (item in array) {
            val obj = runCatching { item.jsonObject }.getOrNull()
                ?: return CardsParse.Bad(
                    "Backup me ek flashcard galat hai."
                )
            for (key in listOf("id", "topic", "front", "back")) {
                val value = obj[key] ?: continue
                if (!isJsonString(value)) {
                    return CardsParse.Bad(
                        "Backup me flashcard.$key galat hai."
                    )
                }
            }
            for (key in listOf("intervalDays", "easeFactor",
                "repetitions", "nextReviewEpoch", "createdEpoch",
                "lastReviewedEpoch")) {
                val value = obj[key] ?: continue
                val primitive = runCatching {
                    value.jsonPrimitive
                }.getOrNull()
                if (primitive == null || primitive.isString ||
                    primitive.contentOrNull
                        ?.toDoubleOrNull() == null
                ) {
                    return CardsParse.Bad(
                        "Backup me flashcard.$key galat hai."
                    )
                }
            }
        }
        return CardsParse.Ok(
            FlashcardLogic.prune(
                FlashcardLogic.decode(array.toString())
            )
        )
    }

    private sealed interface RoutinesParse {
        data class Ok(
            val routines: List<SuperAssistantLogic.Routine>
        ) : RoutinesParse
        data class Bad(val reason: String) : RoutinesParse
    }

    private fun parseRoutines(root: JsonObject): RoutinesParse {
        val element = root["customRoutines"]
            ?: return RoutinesParse.Ok(emptyList())
        val array = runCatching { element.jsonArray }.getOrNull()
            ?: return RoutinesParse.Bad(
                "Backup me customRoutines galat hain."
            )
        if (array.size > SuperAssistantLogic.MAX_ROUTINES) {
            return RoutinesParse.Bad(
                "Backup me routines " +
                    "${SuperAssistantLogic.MAX_ROUTINES} se zyada hain."
            )
        }
        if (array.toString().toByteArray(Charsets.UTF_8).size >=
            SuperAssistantLogic.MAX_ROUTINE_JSON_BYTES
        ) {
            return RoutinesParse.Bad(
                "Backup ke routines bahut bade hain."
            )
        }
        for (item in array) {
            val obj = runCatching { item.jsonObject }.getOrNull()
                ?: return RoutinesParse.Bad(
                    "Backup me ek routine galat hai."
                )
            val name = obj["name"]
            if (name == null || !isJsonString(name) ||
                name.jsonPrimitive.content.isBlank()
            ) {
                return RoutinesParse.Bad(
                    "Backup me routine ka name galat hai."
                )
            }
            val steps = obj["steps"] ?: continue
            val stepsArray = runCatching { steps.jsonArray }
                .getOrNull() ?: return RoutinesParse.Bad(
                    "Backup me routine steps galat hain."
                )
            if (stepsArray.size >
                SuperAssistantLogic.MAX_ROUTINE_STEPS
            ) {
                return RoutinesParse.Bad(
                    "Backup me routine steps zyada hain."
                )
            }
            for (step in stepsArray) {
                val stepObj = runCatching { step.jsonObject }
                    .getOrNull() ?: return RoutinesParse.Bad(
                        "Backup me routine step galat hai."
                    )
                val tool = stepObj["tool"]
                if (tool == null || !isJsonString(tool) ||
                    tool.jsonPrimitive.content.isBlank()
                ) {
                    return RoutinesParse.Bad(
                        "Backup me routine step ka tool galat hai."
                    )
                }
                val args = stepObj["args"]
                if (args != null && !isJsonString(args)) {
                    return RoutinesParse.Bad(
                        "Backup me routine step args galat hain."
                    )
                }
            }
        }
        // Built-ins are never imported; ids deduped (last wins).
        val decoded = SuperAssistantLogic.decodeRoutines(
            array.toString()
        ).map { it.copy(builtin = false) }
        val byId = LinkedHashMap<String,
            SuperAssistantLogic.Routine>()
        decoded.forEach { byId[it.id] = it }
        return RoutinesParse.Ok(byId.values.toList())
    }

    private sealed interface PrefsParse {
        data class Ok(val prefs: Map<String, String>) : PrefsParse
        data class Bad(val reason: String) : PrefsParse
    }

    private fun parseSafePrefs(root: JsonObject): PrefsParse {
        val element = root["safePrefs"]
            ?: return PrefsParse.Ok(emptyMap())
        val obj = runCatching { element.jsonObject }.getOrNull()
            ?: return PrefsParse.Bad(
                "Backup me safePrefs galat hain."
            )
        val raw = mutableMapOf<String, String>()
        for ((key, value) in obj) {
            if (!isJsonString(value)) {
                return PrefsParse.Bad(
                    "Backup me safePrefs.$key galat hai."
                )
            }
            raw[key] = value.jsonPrimitive.content
        }
        // Unknown/secret keys are stripped, never applied.
        val filtered = filterSafePrefs(raw)
        for ((key, value) in filtered) {
            when {
                key in BOOLEAN_PREF_KEYS &&
                    value != "true" && value != "false" ->
                    return PrefsParse.Bad(
                        "Backup me safePrefs.$key galat hai."
                    )
                key == "appearanceMode" &&
                    value.uppercase() !in setOf("LIGHT", "DARK") ->
                    return PrefsParse.Bad(
                        "Backup me safePrefs.appearanceMode galat hai."
                    )
            }
        }
        return PrefsParse.Ok(filtered)
    }

    private fun isJsonString(
        element: kotlinx.serialization.json.JsonElement
    ): Boolean =
        (element as? JsonPrimitive)?.isString == true
}
