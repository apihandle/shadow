package com.shadow.agent.language

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat

/**
 * Per-app language (v1.5.8): Hinglish / Hindi / English, switched
 * from Settings or by voice (set_nova_language) without touching
 * the device system language.
 *
 * - UI locales go through AppCompatDelegate (API 33+ platform
 *   per-app locales via generateLocaleConfig; API 26-32 via
 *   AppLocalesMetadataHolderService autoStoreLocales).
 * - Hinglish has no Android resource locale, so it maps to
 *   hi-Latn (Hindi in Latin script): resource lookup falls back
 *   to the default (Hinglish) strings, which is exactly right.
 * - The same mode drives Gemini Live's reply-language
 *   instruction (StudyPrompt), persisted in PreferencesStore.
 */
enum class NovaLanguage(
    val mode: String,
    val localeTag: String,
    val displayName: String,
    /** Directive appended to the Gemini system instruction. */
    val replyDirective: String
) {
    HINGLISH(
        mode = "hinglish",
        localeTag = "hi-Latn",
        displayName = "Hinglish",
        replyDirective = "Reply language is set to Hinglish: " +
            "speak natural Hindi in Latin script mixed with " +
            "common English words, the way the user talks."
    ),
    HINDI(
        mode = "hi",
        localeTag = "hi",
        displayName = "Hindi (हिन्दी)",
        replyDirective = "Reply language is set to Hindi: " +
            "speak pure, simple Hindi (Devanagari in text). " +
            "Switch only if the user asks."
    ),
    ENGLISH(
        mode = "en",
        localeTag = "en",
        displayName = "English",
        replyDirective = "Reply language is set to English: " +
            "speak simple, clear English. Switch only if " +
            "the user asks."
    );

    companion object {
        val DEFAULT = HINGLISH

        /** Parses tool/Settings input; null when unrecognised. */
        fun fromMode(raw: String?): NovaLanguage? =
            when (raw?.trim()?.lowercase()) {
                "hinglish", "hi-latn", "roman hindi" -> HINGLISH
                "hi", "hindi", "हिन्दी", "हिंदी" -> HINDI
                "en", "english", "angrezi", "angreji" -> ENGLISH
                else -> null
            }

        fun decode(stored: String?): NovaLanguage =
            fromMode(stored) ?: DEFAULT

        /**
         * Applies the per-app locale. Must run on the main
         * thread; AppCompat recreates AppCompatActivity hosts.
         */
        fun apply(language: NovaLanguage) {
            AppCompatDelegate.setApplicationLocales(
                LocaleListCompat.forLanguageTags(
                    language.localeTag
                )
            )
        }

        /** Currently applied app locale tag, for diagnostics. */
        fun appliedLocaleTag(): String =
            AppCompatDelegate.getApplicationLocales()
                .toLanguageTags()

        /**
         * Language-aware context for Services/Widgets that read
         * string resources outside an Activity.
         */
        fun localizedContext(context: Context): Context =
            androidx.core.content.ContextCompat
                .getContextForLanguage(context)
    }
}
