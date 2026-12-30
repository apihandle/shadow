package com.shadow.agent.accessibility

/**
 * Precision text editing, pure logic (v1.5.20 slice C, no Android
 * APIs, JVM unit-tested).
 *
 * Everything here works on a snapshot of the focused field
 * ([FocusedTextState]) and returns a [TextEditResult] describing
 * the exact new field text + selection. Nothing touches a live
 * node: the caller applies the result (see
 * [PrecisionAccessibilityPlanner] for the step plan), then
 * verifies by re-reading the field ([PrecisionTextEditor.verifyReread]) before claiming success — the same
 * verify-by-reread rule [TextInjectionLogic] enforces for typing.
 *
 * Word definition: a run of letters/digits/underscore plus
 * combining marks (so Devanagari words stay one token), with an
 * apostrophe kept inside a word ("don't" is one token). Hyphens
 * and other punctuation are separators. All word matching is
 * whole-token, never substring: deleting "is" can never eat the
 * "is" inside "this" or "island".
 *
 * Occurrence indexes are 1-based and human-facing: INDEX with
 * index = 2 means the second occurrence, matching how the user
 * speaks ("dusra wala hatao").
 *
 * Safety: password fields are refused by every edit, and the
 * undo stack never records them. Non-editable fields are refused
 * by edits too (selection/copy planning for those lives in
 * [TextSelectionPlanner]).
 */

enum class WordOccurrence { FIRST, LAST, ALL, INDEX }

enum class InsertPosition {
    START, END, CURSOR, BEFORE_ANCHOR, AFTER_ANCHOR
}

enum class EditStatus {
    OK,
    NO_CHANGE,
    NOT_FOUND,
    INVALID_INDEX,
    INVALID_REQUEST,
    NOT_EDITABLE,
    PASSWORD_FIELD
}

/** Half-open character range [start, end) inside a field text. */
data class TextSpan(val start: Int, val end: Int) {
    init {
        require(start >= 0) { "span start < 0" }
        require(end >= start) { "span end < start" }
    }

    val length: Int get() = end - start
    val isEmpty: Boolean get() = length == 0

    fun slice(text: String): String =
        text.substring(
            start.coerceIn(0, text.length),
            end.coerceIn(0, text.length)
        )
}

/** One whole word and where it sits in the field text. */
data class WordToken(
    val text: String,
    val span: TextSpan,
    /** 0-based position among the field's words. */
    val index: Int
)

/** One sentence (terminator included) and where it sits. */
data class SentenceSpan(
    val text: String,
    val span: TextSpan,
    /** 0-based position among the field's sentences. */
    val index: Int
)

/**
 * Snapshot of the focused (or targeted) text field.
 *
 * [fieldKey] identifies the field for the per-field undo stack;
 * the caller builds it from package + viewId/bounds so two
 * different fields never share undo history. Selection is always
 * normalized (start <= end, inside the text); use [fromRaw] for
 * raw AccessibilityNodeInfo values, where -1 means "no
 * selection".
 */
data class FocusedTextState(
    val fieldKey: String,
    val text: String,
    val selectionStart: Int = text.length,
    val selectionEnd: Int = text.length,
    val isEditable: Boolean = true,
    val isPassword: Boolean = false,
    val isFocused: Boolean = true,
    /** Node supports text selection (ACTION_SET_SELECTION). */
    val isSelectable: Boolean = true,
    val label: String = "",
    val packageName: String = ""
) {
    init {
        require(selectionStart in 0..text.length) {
            "selectionStart out of bounds"
        }
        require(selectionEnd in selectionStart..text.length) {
            "selectionEnd out of bounds"
        }
    }

    val cursor: Int get() = selectionEnd
    val hasSelection: Boolean get() = selectionEnd > selectionStart
    val selectedText: String
        get() = text.substring(selectionStart, selectionEnd)

    fun withSelection(start: Int, end: Int): FocusedTextState {
        val s = start.coerceIn(0, text.length)
        val e = end.coerceIn(s, text.length)
        return copy(selectionStart = s, selectionEnd = e)
    }

    companion object {
        /**
         * Builds a state from raw node values. A -1 selection
         * (Android's "no selection") becomes a cursor at the end
         * of the text; reversed selections are swapped; values
         * are clamped into the text.
         */
        fun fromRaw(
            fieldKey: String,
            text: String,
            rawSelectionStart: Int,
            rawSelectionEnd: Int,
            isEditable: Boolean = true,
            isPassword: Boolean = false,
            isFocused: Boolean = true,
            isSelectable: Boolean = true,
            label: String = "",
            packageName: String = ""
        ): FocusedTextState {
            val start: Int
            val end: Int
            if (rawSelectionStart < 0 || rawSelectionEnd < 0) {
                start = text.length
                end = text.length
            } else {
                start = minOf(rawSelectionStart, rawSelectionEnd)
                    .coerceIn(0, text.length)
                end = maxOf(rawSelectionStart, rawSelectionEnd)
                    .coerceIn(0, text.length)
            }
            return FocusedTextState(
                fieldKey = fieldKey,
                text = text,
                selectionStart = start,
                selectionEnd = end,
                isEditable = isEditable,
                isPassword = isPassword,
                isFocused = isFocused,
                isSelectable = isSelectable,
                label = label,
                packageName = packageName
            )
        }
    }
}

/**
 * Outcome of one edit. On failure ([ok] false) [text] and the
 * selection are the untouched originals, so a caller that
 * blindly applies the result still cannot corrupt the field.
 * [clipboardText] is set only by cut operations.
 */
data class TextEditResult(
    val status: EditStatus,
    val text: String,
    val selectionStart: Int,
    val selectionEnd: Int,
    val changed: Boolean = false,
    val removedText: String = "",
    val insertedText: String = "",
    val clipboardText: String? = null,
    val detail: String = ""
) {
    val ok: Boolean
        get() = status == EditStatus.OK ||
            status == EditStatus.NO_CHANGE

    /** The state after this edit, for chaining / undo. */
    fun toState(before: FocusedTextState): FocusedTextState =
        before.copy(
            text = text,
            selectionStart = selectionStart
                .coerceIn(0, text.length),
            selectionEnd = selectionEnd
                .coerceIn(0, text.length)
        )
}

/** What to select. Indexes inside specs are 1-based. */
sealed interface SelectionSpec {
    data class Word(
        val word: String,
        val occurrence: WordOccurrence = WordOccurrence.FIRST,
        val index: Int? = null,
        val ignoreCase: Boolean = true
    ) : SelectionSpec

    data class Phrase(
        val phrase: String,
        val occurrence: WordOccurrence = WordOccurrence.FIRST,
        val index: Int? = null,
        val ignoreCase: Boolean = true
    ) : SelectionSpec

    /**
     * From the start of [from] to the end of the first [to]
     * that begins at or after [from] ends ("select from hello
     * to world"). [toOccurrence] picks among those later
     * matches only.
     */
    data class FromTo(
        val from: String,
        val to: String,
        val fromOccurrence: WordOccurrence =
            WordOccurrence.FIRST,
        val fromIndex: Int? = null,
        val toOccurrence: WordOccurrence = WordOccurrence.FIRST,
        val toIndex: Int? = null,
        val ignoreCase: Boolean = true
    ) : SelectionSpec

    data object All : SelectionSpec
    data object WordAtCursor : SelectionSpec
    data object SentenceAtCursor : SelectionSpec
}

data class SelectionOutcome(
    val status: EditStatus,
    val span: TextSpan?,
    val selectedText: String = "",
    val detail: String = ""
) {
    val ok: Boolean get() = status == EditStatus.OK && span != null
}

enum class VerifyStatus {
    VERIFIED,
    VERIFIED_TRIMMED,
    MISMATCH,
    FIELD_MISSING,
    UNEXPECTED_EMPTY
}

data class VerifyOutcome(
    val status: VerifyStatus,
    val expected: String,
    val observed: String?,
    val detail: String = ""
) {
    val verified: Boolean
        get() = status == VerifyStatus.VERIFIED ||
            status == VerifyStatus.VERIFIED_TRIMMED
}

object PrecisionTextEditor {

    /** Fields longer than this are refused, never truncated. */
    const val MAX_TEXT_CHARS = 100_000

    // ---- Tokenizing ---------------------------------------------

    private fun isWordChar(c: Char): Boolean {
        if (c.isLetterOrDigit() || c == '_') return true
        val type = Character.getType(c)
        return type == Character.NON_SPACING_MARK.toInt() ||
            type == Character.COMBINING_SPACING_MARK.toInt()
    }

    private fun isApostrophe(c: Char): Boolean =
        c == '\'' || c == '’'

    /** All whole-word tokens of [text], in reading order. */
    fun tokens(text: String): List<WordToken> {
        val out = ArrayList<WordToken>()
        var i = 0
        while (i < text.length) {
            if (!isWordChar(text[i])) {
                i++
                continue
            }
            val start = i
            i++
            while (i < text.length) {
                val c = text[i]
                when {
                    isWordChar(c) -> i++
                    // Apostrophe only inside a word: "don't"
                    // stays one token, "'hello'" does not grow.
                    isApostrophe(c) && i + 1 < text.length &&
                        isWordChar(text[i + 1]) -> i++
                    else -> break
                }
            }
            out += WordToken(
                text = text.substring(start, i),
                span = TextSpan(start, i),
                index = out.size
            )
        }
        return out
    }

    /**
     * The single word inside [query] ("hello," -> "hello"), or
     * null when the query holds zero or several words. Word
     * operations take exactly one word; phrases go through
     * [findPhrase] / selection instead.
     */
    fun normalizeWordQuery(query: String): String? {
        val found = tokens(query.trim())
        return if (found.size == 1) found[0].text else null
    }

    /**
     * Every whole-token occurrence of [word]. Substring hits
     * inside longer words never match: "is" does not match
     * "this", "island" or "this_is".
     */
    fun findWord(
        text: String,
        word: String,
        ignoreCase: Boolean = true
    ): List<WordToken> {
        val needle = normalizeWordQuery(word) ?: return emptyList()
        return tokens(text).filter {
            it.text.equals(needle, ignoreCase = ignoreCase)
        }
    }

    /**
     * Every occurrence of a multi-word [phrase] as a span.
     * Words must be consecutive tokens; the gap between them in
     * the field may be spaces, commas or dashes, so "New York"
     * matches "New  York" and "New-York". Word boundaries hold
     * at both ends ("new york" never matches "anew yorkshire").
     */
    fun findPhrase(
        text: String,
        phrase: String,
        ignoreCase: Boolean = true
    ): List<TextSpan> {
        val needle = tokens(phrase).map { it.text }
        if (needle.isEmpty()) return emptyList()
        val words = tokens(text)
        if (needle.size == 1) {
            return words.filter {
                it.text.equals(needle[0], ignoreCase = ignoreCase)
            }.map { it.span }
        }
        val gapOk = Regex("[\\s,\\-–—/]+")
        val out = ArrayList<TextSpan>()
        for (i in 0..words.size - needle.size) {
            var matches = true
            for (j in needle.indices) {
                if (!words[i + j].text.equals(
                        needle[j], ignoreCase = ignoreCase
                    )
                ) {
                    matches = false
                    break
                }
                if (j > 0) {
                    val gap = text.substring(
                        words[i + j - 1].span.end,
                        words[i + j].span.start
                    )
                    if (!gapOk.matches(gap)) {
                        matches = false
                        break
                    }
                }
            }
            if (matches) {
                out += TextSpan(
                    words[i].span.start,
                    words[i + needle.size - 1].span.end
                )
            }
        }
        return out
    }

    /** Token containing [offset]; a cursor right after a word
     *  still counts as on that word. Null in whitespace. */
    fun wordAt(text: String, offset: Int): WordToken? {
        val at = offset.coerceIn(0, text.length)
        return tokens(text).firstOrNull {
            at in it.span.start..it.span.end &&
                !(at == it.span.start && at > 0 &&
                    isWordChar(text[at - 1]))
        } ?: tokens(text).firstOrNull {
            at > it.span.start && at <= it.span.end
        }
    }

    // ---- Shared guards / occurrence picking ----------------------

    private fun guard(state: FocusedTextState): EditStatus? = when {
        state.isPassword -> EditStatus.PASSWORD_FIELD
        !state.isEditable -> EditStatus.NOT_EDITABLE
        state.text.length > MAX_TEXT_CHARS ->
            EditStatus.INVALID_REQUEST
        else -> null
    }

    private fun failure(
        state: FocusedTextState,
        status: EditStatus,
        detail: String
    ): TextEditResult = TextEditResult(
        status = status,
        text = state.text,
        selectionStart = state.selectionStart,
        selectionEnd = state.selectionEnd,
        changed = false,
        detail = detail
    )

    /**
     * Picks occurrences per [occurrence]. Returns null plus a
     * status in [error] when the request cannot be satisfied.
     */
    private fun <T> pick(
        matches: List<T>,
        occurrence: WordOccurrence,
        index: Int?,
        error: (EditStatus, String) -> Unit
    ): List<T>? {
        if (matches.isEmpty()) {
            error(EditStatus.NOT_FOUND, "not found")
            return null
        }
        return when (occurrence) {
            WordOccurrence.FIRST -> {
                if (index != null) {
                    error(
                        EditStatus.INVALID_REQUEST,
                        "index only applies to INDEX occurrence"
                    )
                    null
                } else listOf(matches.first())
            }
            WordOccurrence.LAST -> {
                if (index != null) {
                    error(
                        EditStatus.INVALID_REQUEST,
                        "index only applies to INDEX occurrence"
                    )
                    null
                } else listOf(matches.last())
            }
            WordOccurrence.ALL -> {
                if (index != null) {
                    error(
                        EditStatus.INVALID_REQUEST,
                        "index only applies to INDEX occurrence"
                    )
                    null
                } else matches
            }
            WordOccurrence.INDEX -> {
                if (index == null || index < 1) {
                    error(
                        EditStatus.INVALID_INDEX,
                        "index is 1-based and required"
                    )
                    null
                } else if (index > matches.size) {
                    error(
                        EditStatus.INVALID_INDEX,
                        "only ${matches.size} occurrence(s)"
                    )
                    null
                } else listOf(matches[index - 1])
            }
        }
    }

    /**
     * Expands a removal span to swallow one run of adjacent
     * spaces/tabs (following run preferred), so deleting a word
     * never leaves a double space or a leading/trailing space.
     * Newlines are never swallowed; punctuation is preserved.
     */
    private fun removalSpan(text: String, span: TextSpan): TextSpan {
        var start = span.start
        var end = span.end
        if (end < text.length &&
            (text[end] == ' ' || text[end] == '\t')
        ) {
            while (end < text.length &&
                (text[end] == ' ' || text[end] == '\t')
            ) end++
        } else if (start > 0 &&
            (text[start - 1] == ' ' || text[start - 1] == '\t')
        ) {
            while (start > 0 &&
                (text[start - 1] == ' ' || text[start - 1] == '\t')
            ) start--
        }
        return TextSpan(start, end)
    }

    /** Removes [spans] (merged when overlapping), cursor lands
     *  where the first removed span began. */
    private fun removeSpans(
        state: FocusedTextState,
        spans: List<TextSpan>,
        removedText: String,
        clipboardText: String?,
        detail: String
    ): TextEditResult {
        val expanded = spans
            .map { removalSpan(state.text, it) }
            .sortedBy { it.start }
        val merged = ArrayList<TextSpan>()
        for (span in expanded) {
            val last = merged.lastOrNull()
            if (last != null && span.start <= last.end) {
                merged[merged.lastIndex] = TextSpan(
                    last.start, maxOf(last.end, span.end)
                )
            } else {
                merged += span
            }
        }
        val builder = StringBuilder(state.text)
        for (span in merged.asReversed()) {
            builder.delete(span.start, span.end)
        }
        val untrimmed = builder.toString()
        // A removal can strand spaces at the edges when the
        // word sat next to punctuation ("is, this" -> ", this"
        // keeps its comma; only edge spaces are trimmed).
        val leadingTrimmed = untrimmed
            .takeWhile { it == ' ' || it == '\t' }.length
        val newText = untrimmed.trim(' ', '\t')
        val cursor = ((merged.firstOrNull()?.start ?: 0) -
            leadingTrimmed).coerceIn(0, newText.length)
        return TextEditResult(
            status = if (newText == state.text) {
                EditStatus.NO_CHANGE
            } else EditStatus.OK,
            text = newText,
            selectionStart = cursor,
            selectionEnd = cursor,
            changed = newText != state.text,
            removedText = removedText,
            clipboardText = clipboardText,
            detail = detail
        )
    }

    // ---- Delete / cut / replace one word -------------------------

    fun deleteWord(
        state: FocusedTextState,
        word: String,
        occurrence: WordOccurrence = WordOccurrence.FIRST,
        index: Int? = null,
        ignoreCase: Boolean = true
    ): TextEditResult = deleteOrCutWord(
        state, word, occurrence, index, ignoreCase, cut = false
    )

    /** Like [deleteWord], but the removed word(s) are returned
     *  as [TextEditResult.clipboardText] for the clipboard. */
    fun cutWord(
        state: FocusedTextState,
        word: String,
        occurrence: WordOccurrence = WordOccurrence.FIRST,
        index: Int? = null,
        ignoreCase: Boolean = true
    ): TextEditResult = deleteOrCutWord(
        state, word, occurrence, index, ignoreCase, cut = true
    )

    private fun deleteOrCutWord(
        state: FocusedTextState,
        word: String,
        occurrence: WordOccurrence,
        index: Int?,
        ignoreCase: Boolean,
        cut: Boolean
    ): TextEditResult {
        guard(state)?.let {
            return failure(state, it, "field cannot be edited")
        }
        if (normalizeWordQuery(word) == null) {
            return failure(
                state, EditStatus.INVALID_REQUEST,
                "expected exactly one word"
            )
        }
        var status = EditStatus.NOT_FOUND
        var detail = "word not found"
        val picked = pick(
            findWord(state.text, word, ignoreCase),
            occurrence, index
        ) { s, d -> status = s; detail = d }
            ?: return failure(state, status, detail)
        val removed = picked.joinToString(" ") { it.text }
        return removeSpans(
            state = state,
            spans = picked.map { it.span },
            removedText = removed,
            clipboardText = if (cut) removed else null,
            detail = if (cut) "cut word" else "deleted word"
        )
    }

    /**
     * Replaces whole-token occurrence(s) of [word]. With
     * [preserveCase], "Hello" -> "World" and "HELLO" -> "WORLD"
     * when the replacement is given lowercase. A blank
     * replacement deletes (with spacing cleanup).
     */
    fun replaceWord(
        state: FocusedTextState,
        word: String,
        replacement: String,
        occurrence: WordOccurrence = WordOccurrence.FIRST,
        index: Int? = null,
        ignoreCase: Boolean = true,
        preserveCase: Boolean = true
    ): TextEditResult {
        guard(state)?.let {
            return failure(state, it, "field cannot be edited")
        }
        if (normalizeWordQuery(word) == null) {
            return failure(
                state, EditStatus.INVALID_REQUEST,
                "expected exactly one word"
            )
        }
        if (replacement.isBlank()) {
            return deleteWord(
                state, word, occurrence, index, ignoreCase
            )
        }
        var status = EditStatus.NOT_FOUND
        var detail = "word not found"
        val picked = pick(
            findWord(state.text, word, ignoreCase),
            occurrence, index
        ) { s, d -> status = s; detail = d }
            ?: return failure(state, status, detail)
        val trimmed = replacement.trim()
        val builder = StringBuilder(state.text)
        // Applied replacement per token (case may differ), and
        // the running length shift before each token, so the
        // cursor can land after the rightmost replacement in
        // final-text coordinates.
        val appliedByStart = HashMap<Int, String>()
        val shiftByStart = HashMap<Int, Int>()
        var shift = 0
        for (token in picked) {
            val applied = if (preserveCase) {
                matchCase(token.text, trimmed)
            } else trimmed
            appliedByStart[token.span.start] = applied
            shiftByStart[token.span.start] = shift
            shift += applied.length - token.span.length
        }
        // Descending keeps earlier spans valid while replacing.
        for (token in picked.asReversed()) {
            builder.replace(
                token.span.start, token.span.end,
                appliedByStart.getValue(token.span.start)
            )
        }
        val last = picked.last()
        val cursor = last.span.start +
            (shiftByStart[last.span.start] ?: 0) +
            appliedByStart.getValue(last.span.start).length
        val newText = builder.toString()
        val at = cursor.coerceIn(0, newText.length)
        return TextEditResult(
            status = if (newText == state.text) {
                EditStatus.NO_CHANGE
            } else EditStatus.OK,
            text = newText,
            selectionStart = at,
            selectionEnd = at,
            changed = newText != state.text,
            removedText = picked.joinToString(" ") { it.text },
            insertedText = trimmed,
            detail = "replaced word"
        )
    }

    private fun matchCase(matched: String, replacement: String):
        String {
        val letters = matched.filter { it.isLetter() }
        if (letters.length > 1 &&
            letters.all { it.isUpperCase() }
        ) {
            return replacement.uppercase()
        }
        if (matched.firstOrNull()?.isUpperCase() == true &&
            replacement.firstOrNull()?.isLowerCase() == true
        ) {
            return replacement.replaceFirstChar {
                it.uppercaseChar()
            }
        }
        return replacement
    }

    // ---- Delete last N words / sentence / clear ------------------

    /**
     * Deletes the last [count] words and everything after the
     * first of them (trailing punctuation goes with them).
     * Asking for more words than the field holds clears it.
     */
    fun deleteLastWords(
        state: FocusedTextState,
        count: Int,
        cut: Boolean = false
    ): TextEditResult {
        guard(state)?.let {
            return failure(state, it, "field cannot be edited")
        }
        if (count < 1) {
            return failure(
                state, EditStatus.INVALID_REQUEST,
                "count must be at least 1"
            )
        }
        val words = tokens(state.text)
        if (words.isEmpty()) {
            return failure(
                state, EditStatus.NOT_FOUND, "no words to delete"
            )
        }
        if (count >= words.size) {
            return clear(state, cut = cut)
        }
        val first = words[words.size - count]
        val removed = state.text
            .substring(first.span.start).trim()
        val span = TextSpan(first.span.start, state.text.length)
        val result = removeSpans(
            state = state,
            spans = listOf(span),
            removedText = removed,
            clipboardText = if (cut) removed else null,
            detail = "deleted last $count word(s)"
        )
        // Cursor belongs at the new end, not the cut point
        // when trailing spaces were trimmed.
        return result.copy(
            selectionStart = result.text.length,
            selectionEnd = result.text.length
        )
    }

    private val ABBREVIATIONS = setOf(
        "mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st",
        "vs", "etc", "approx", "fig", "no"
    )

    /**
     * Sentences split on . ! ? । and …, terminator included.
     * Decimals ("3.14"), initials ("A. Kumar") and common
     * abbreviations ("Dr. Smith") do not split. A trailing
     * fragment without a terminator is its own sentence.
     */
    fun sentences(text: String): List<SentenceSpan> {
        val out = ArrayList<SentenceSpan>()
        var start = 0
        while (start < text.length && text[start].isWhitespace()) {
            start++
        }
        var i = start
        while (i < text.length) {
            val c = text[i]
            val isTerminator = c == '.' || c == '!' || c == '?' ||
                c == '।' || c == '…'
            if (!isTerminator) {
                i++
                continue
            }
            if (c == '.' && i > 0 && i + 1 < text.length &&
                text[i - 1].isDigit() && text[i + 1].isDigit()
            ) {
                i++
                continue
            }
            if (c == '.') {
                val before = tokens(text.substring(start, i))
                    .lastOrNull()?.text?.lowercase()
                if (before != null &&
                    (before.length == 1 ||
                        before in ABBREVIATIONS)
                ) {
                    i++
                    continue
                }
            }
            var end = i + 1
            while (end < text.length &&
                text[end] in ".!?।…\"'”’)]}"
            ) end++
            if (end < text.length && !text[end].isWhitespace()) {
                i = end
                continue
            }
            out += SentenceSpan(
                text = text.substring(start, end),
                span = TextSpan(start, end),
                index = out.size
            )
            start = end
            while (start < text.length &&
                text[start].isWhitespace()
            ) start++
            i = start
        }
        if (start < text.length) {
            var end = text.length
            while (end > start && text[end - 1].isWhitespace()) {
                end--
            }
            if (end > start) {
                out += SentenceSpan(
                    text = text.substring(start, end),
                    span = TextSpan(start, end),
                    index = out.size
                )
            }
        }
        return out
    }

    /** Sentence containing [offset]; in a gap, the sentence
     *  before the gap (or the first when before all). */
    fun sentenceAt(text: String, offset: Int): SentenceSpan? {
        val all = sentences(text)
        if (all.isEmpty()) return null
        val at = offset.coerceIn(0, text.length)
        return all.firstOrNull {
            at >= it.span.start && at <= it.span.end
        } ?: all.lastOrNull { it.span.end < at } ?: all.first()
    }

    /** Deletes the sentence the cursor is in. */
    fun deleteSentenceAtCursor(
        state: FocusedTextState,
        cut: Boolean = false
    ): TextEditResult {
        guard(state)?.let {
            return failure(state, it, "field cannot be edited")
        }
        val sentence = sentenceAt(state.text, state.cursor)
            ?: return failure(
                state, EditStatus.NOT_FOUND, "no sentence here"
            )
        return removeSpans(
            state, listOf(sentence.span), sentence.text,
            if (cut) sentence.text else null,
            "deleted sentence"
        )
    }

    /** Deletes the [index]-th sentence (1-based). */
    fun deleteSentence(
        state: FocusedTextState,
        index: Int,
        cut: Boolean = false
    ): TextEditResult {
        guard(state)?.let {
            return failure(state, it, "field cannot be edited")
        }
        val all = sentences(state.text)
        if (index < 1 || index > all.size) {
            return failure(
                state, EditStatus.INVALID_INDEX,
                "only ${all.size} sentence(s)"
            )
        }
        val sentence = all[index - 1]
        return removeSpans(
            state, listOf(sentence.span), sentence.text,
            if (cut) sentence.text else null,
            "deleted sentence $index"
        )
    }

    /** Deletes the sentence containing [phrase]. */
    fun deleteSentenceContaining(
        state: FocusedTextState,
        phrase: String,
        cut: Boolean = false
    ): TextEditResult {
        guard(state)?.let {
            return failure(state, it, "field cannot be edited")
        }
        val span = findPhrase(state.text, phrase).firstOrNull()
            ?: return failure(
                state, EditStatus.NOT_FOUND, "phrase not found"
            )
        val sentence = sentenceAt(state.text, span.start)
            ?: return failure(
                state, EditStatus.NOT_FOUND, "no sentence here"
            )
        return removeSpans(
            state, listOf(sentence.span), sentence.text,
            if (cut) sentence.text else null,
            "deleted sentence"
        )
    }

    /** Empties the field. [cut] puts the old text on the
     *  clipboard instead of discarding it. */
    fun clear(
        state: FocusedTextState,
        cut: Boolean = false
    ): TextEditResult {
        guard(state)?.let {
            return failure(state, it, "field cannot be edited")
        }
        if (state.text.isEmpty()) {
            return failure(
                state, EditStatus.NO_CHANGE, "already empty"
            )
        }
        return TextEditResult(
            status = EditStatus.OK,
            text = "",
            selectionStart = 0,
            selectionEnd = 0,
            changed = true,
            removedText = state.text,
            clipboardText = if (cut) state.text else null,
            detail = if (cut) "cut all text" else "cleared field"
        )
    }

    // ---- Insert ----------------------------------------------------

    /**
     * Inserts [insertion] at START / END / CURSOR (replacing
     * any selection) / BEFORE_ANCHOR / AFTER_ANCHOR, where the
     * anchor is a word or phrase picked by occurrence. One
     * separating space is added only where the insertion would
     * otherwise fuse with a neighbouring word; inserting inside
     * a word at the cursor adds none. Cursor lands right after
     * the inserted text.
     */
    fun insert(
        state: FocusedTextState,
        insertion: String,
        position: InsertPosition,
        anchor: String? = null,
        anchorOccurrence: WordOccurrence = WordOccurrence.FIRST,
        anchorIndex: Int? = null,
        ignoreCase: Boolean = true
    ): TextEditResult {
        guard(state)?.let {
            return failure(state, it, "field cannot be edited")
        }
        val trimmed = insertion.trim()
        if (trimmed.isEmpty()) {
            return failure(
                state, EditStatus.INVALID_REQUEST,
                "nothing to insert"
            )
        }
        var removed = ""
        val at: Int = when (position) {
            InsertPosition.START -> 0
            InsertPosition.END -> state.text.length
            InsertPosition.CURSOR -> {
                removed = state.selectedText
                state.selectionStart
            }
            InsertPosition.BEFORE_ANCHOR,
            InsertPosition.AFTER_ANCHOR -> {
                if (anchor.isNullOrBlank()) {
                    return failure(
                        state, EditStatus.INVALID_REQUEST,
                        "anchor required for $position"
                    )
                }
                var status = EditStatus.NOT_FOUND
                var detail = "anchor not found"
                val picked = pick(
                    findPhrase(state.text, anchor, ignoreCase),
                    anchorOccurrence, anchorIndex
                ) { s, d -> status = s; detail = d }
                    ?: return failure(state, status, detail)
                if (picked.size != 1) {
                    return failure(
                        state, EditStatus.INVALID_REQUEST,
                        "anchor occurrence must pick one place"
                    )
                }
                if (position == InsertPosition.BEFORE_ANCHOR) {
                    picked[0].start
                } else picked[0].end
            }
        }
        val base = if (position == InsertPosition.CURSOR &&
            state.hasSelection
        ) {
            state.text.removeRange(
                state.selectionStart, state.selectionEnd
            )
        } else state.text
        val prev = base.getOrNull(at - 1)
        val next = base.getOrNull(at)
        val prevWord = prev != null && isWordChar(prev)
        val nextWord = next != null && isWordChar(next)
        val startsWord = isWordChar(trimmed.first())
        val endsWord = isWordChar(trimmed.last())
        val endsSentence = trimmed.last() in ".!?।"
        val spaceBefore = startsWord && prevWord && !nextWord
        val spaceAfter = nextWord && !prevWord &&
            (endsWord || endsSentence)
        val piece = buildString {
            if (spaceBefore) append(' ')
            append(trimmed)
            if (spaceAfter) append(' ')
        }
        val newText = base.substring(0, at) + piece +
            base.substring(at)
        val cursor = at + (if (spaceBefore) 1 else 0) +
            trimmed.length
        return TextEditResult(
            status = if (newText == state.text) {
                EditStatus.NO_CHANGE
            } else EditStatus.OK,
            text = newText,
            selectionStart = cursor,
            selectionEnd = cursor,
            changed = newText != state.text,
            removedText = removed,
            insertedText = trimmed,
            detail = "inserted at $position"
        )
    }

    // ---- Double-space cleanup --------------------------------------

    /**
     * Collapses runs of spaces/tabs to one space and drops
     * spaces stranded before a newline. Line-leading
     * indentation and newlines themselves are preserved.
     */
    fun cleanupDoubleSpaces(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        var lineStart = true
        while (i < text.length) {
            val c = text[i]
            if (c == ' ' || c == '\t') {
                var j = i
                while (j < text.length &&
                    (text[j] == ' ' || text[j] == '\t')
                ) j++
                val beforeNewline = j < text.length &&
                    text[j] == '\n'
                when {
                    beforeNewline || j == text.length -> Unit
                    lineStart -> out.append(text, i, j)
                    else -> out.append(' ')
                }
                i = j
            } else {
                out.append(c)
                lineStart = c == '\n'
                i++
            }
        }
        return out.toString()
    }

    fun cleanupDoubleSpaces(
        state: FocusedTextState
    ): TextEditResult {
        guard(state)?.let {
            return failure(state, it, "field cannot be edited")
        }
        val cleaned = cleanupDoubleSpaces(state.text)
        val cursor = state.cursor.coerceIn(0, cleaned.length)
        return TextEditResult(
            status = if (cleaned == state.text) {
                EditStatus.NO_CHANGE
            } else EditStatus.OK,
            text = cleaned,
            selectionStart = cursor,
            selectionEnd = cursor,
            changed = cleaned != state.text,
            detail = "cleaned double spaces"
        )
    }

    // ---- Selection ranges ------------------------------------------

    /**
     * Computes the selection range for [spec] without changing
     * anything. Selection is allowed on non-editable fields
     * (copy), never on password fields.
     */
    fun selectionRange(
        state: FocusedTextState,
        spec: SelectionSpec
    ): SelectionOutcome {
        if (state.isPassword) {
            return SelectionOutcome(
                EditStatus.PASSWORD_FIELD, null,
                detail = "password fields are never selected"
            )
        }
        fun ok(span: TextSpan): SelectionOutcome =
            SelectionOutcome(
                EditStatus.OK, span, span.slice(state.text),
                "selected"
            )
        fun fail(status: EditStatus, detail: String) =
            SelectionOutcome(status, null, detail = detail)
        return when (spec) {
            is SelectionSpec.All ->
                ok(TextSpan(0, state.text.length))
            is SelectionSpec.WordAtCursor -> {
                val token = wordAt(state.text, state.cursor)
                    ?: return fail(
                        EditStatus.NOT_FOUND,
                        "cursor is not on a word"
                    )
                ok(token.span)
            }
            is SelectionSpec.SentenceAtCursor -> {
                val sentence = sentenceAt(state.text, state.cursor)
                    ?: return fail(
                        EditStatus.NOT_FOUND, "no sentence here"
                    )
                ok(sentence.span)
            }
            is SelectionSpec.Word -> {
                if (normalizeWordQuery(spec.word) == null) {
                    return fail(
                        EditStatus.INVALID_REQUEST,
                        "expected exactly one word"
                    )
                }
                var status = EditStatus.NOT_FOUND
                var detail = "word not found"
                val picked = pick(
                    findWord(state.text, spec.word, spec.ignoreCase),
                    spec.occurrence, spec.index
                ) { s, d -> status = s; detail = d }
                    ?: return fail(status, detail)
                if (picked.size != 1) {
                    return fail(
                        EditStatus.INVALID_REQUEST,
                        "selection needs one occurrence"
                    )
                }
                ok(picked[0].span)
            }
            is SelectionSpec.Phrase -> {
                var status = EditStatus.NOT_FOUND
                var detail = "phrase not found"
                val picked = pick(
                    findPhrase(
                        state.text, spec.phrase, spec.ignoreCase
                    ),
                    spec.occurrence, spec.index
                ) { s, d -> status = s; detail = d }
                    ?: return fail(status, detail)
                if (picked.size != 1) {
                    return fail(
                        EditStatus.INVALID_REQUEST,
                        "selection needs one occurrence"
                    )
                }
                ok(picked[0])
            }
            is SelectionSpec.FromTo -> {
                if (spec.fromOccurrence == WordOccurrence.ALL ||
                    spec.toOccurrence == WordOccurrence.ALL
                ) {
                    return fail(
                        EditStatus.INVALID_REQUEST,
                        "from/to selection needs one occurrence"
                    )
                }
                var status = EditStatus.NOT_FOUND
                var detail = "from-phrase not found"
                val from = pick(
                    findPhrase(
                        state.text, spec.from, spec.ignoreCase
                    ),
                    spec.fromOccurrence, spec.fromIndex
                ) { s, d -> status = s; detail = d }
                    ?.firstOrNull() ?: return fail(status, detail)
                val later = findPhrase(
                    state.text, spec.to, spec.ignoreCase
                ).filter { it.start >= from.end }
                val to = pick(
                    later, spec.toOccurrence, spec.toIndex
                ) { s, d ->
                    status = s
                    detail = "to-phrase not found after from"
                }?.firstOrNull() ?: return fail(status, detail)
                ok(TextSpan(from.start, to.end))
            }
        }
    }

    /** [selectionRange] applied to a copy of [state]. */
    fun applySelection(
        state: FocusedTextState,
        spec: SelectionSpec
    ): Pair<SelectionOutcome, FocusedTextState> {
        val outcome = selectionRange(state, spec)
        val span = outcome.span ?: return outcome to state
        return outcome to state.withSelection(span.start, span.end)
    }

    // ---- Verify by re-read ------------------------------------------

    /**
     * Compares the field text re-read after an edit with what
     * the edit intended. Exact match verifies; a match that
     * only holds after trimming is reported separately so the
     * caller can decide (mirrors [TextInjectionLogic.isVerified],
     * which accepts the trimmed form). A null [observed] means
     * the field could not be re-read at all — never success.
     */
    fun verifyReread(
        expected: String,
        observed: String?
    ): VerifyOutcome = when {
        observed == null -> VerifyOutcome(
            VerifyStatus.FIELD_MISSING, expected, null,
            "field could not be re-read"
        )
        observed == expected -> VerifyOutcome(
            VerifyStatus.VERIFIED, expected, observed, "exact"
        )
        expected.isNotEmpty() && observed.isEmpty() ->
            VerifyOutcome(
                VerifyStatus.UNEXPECTED_EMPTY, expected, observed,
                "field is empty after the edit"
            )
        TextInjectionLogic.isVerified(observed, expected) ->
            VerifyOutcome(
                VerifyStatus.VERIFIED_TRIMMED, expected, observed,
                "matches after trimming edge whitespace"
            )
        else -> VerifyOutcome(
            VerifyStatus.MISMATCH, expected, observed,
            "field text differs from the intended edit"
        )
    }

    fun verifyEdit(
        result: TextEditResult,
        observed: String?
    ): VerifyOutcome = verifyReread(result.text, observed)

    /**
     * Next apply step, same discipline as text injection:
     * SET_TEXT first, paste fallback only after a failed
     * re-read, FAILED after both. The performAction return
     * value is never trusted; only [observed] decides.
     * Returns "VERIFIED" / "SET_TEXT" / "PASTE" / "FAILED".
     */
    fun nextApplyStep(
        expected: String,
        observed: String?,
        setTextTried: Boolean,
        pasteTried: Boolean
    ): String = when {
        verifyReread(expected, observed).verified -> "VERIFIED"
        !setTextTried -> "SET_TEXT"
        !pasteTried -> "PASTE"
        else -> "FAILED"
    }

    /** Exact selection check against re-read node values. */
    fun verifySelection(
        expected: TextSpan,
        observedStart: Int,
        observedEnd: Int
    ): Boolean = observedStart == expected.start &&
        observedEnd == expected.end

    /**
     * Whole-word count check, e.g. proving a delete removed
     * exactly the intended occurrences and no substring of a
     * longer word was touched.
     */
    fun verifyWordCount(
        text: String,
        word: String,
        expectedCount: Int,
        ignoreCase: Boolean = true
    ): Boolean = findWord(text, word, ignoreCase).size ==
        expectedCount
}

/**
 * Per-field undo/redo, RAM only. Each field keeps at most
 * [MAX_UNDO_PER_FIELD] snapshots; the oldest is evicted first.
 * Password fields are never recorded. A bounded number of
 * fields is retained so a long session cannot grow without
 * limit; the least recently edited field is dropped whole.
 *
 * Threading: confine to one thread (the accessibility executor)
 * or synchronize externally; snapshots themselves are immutable.
 */
class TextEditSession(
    private val maxUndoPerField: Int = MAX_UNDO_PER_FIELD,
    private val maxFields: Int = MAX_FIELDS
) {
    private val undoStacks =
        LinkedHashMap<String, ArrayDeque<FocusedTextState>>()
    private val redoStacks =
        LinkedHashMap<String, ArrayDeque<FocusedTextState>>()

    /**
     * Records [before] as an undo point for [result]. No-ops
     * for unchanged/failed results, password fields, and a
     * snapshot identical to the current top. A fresh edit
     * clears that field's redo stack.
     */
    fun record(before: FocusedTextState, result: TextEditResult) {
        if (!result.ok || !result.changed || before.isPassword) {
            return
        }
        push(undoStacks, before)
        redoStacks.remove(before.fieldKey)
    }

    /** Records [before] then returns [result] unchanged. */
    fun applyAndRecord(
        before: FocusedTextState,
        result: TextEditResult
    ): TextEditResult {
        record(before, result)
        return result
    }

    /**
     * Pops the previous state of [current]'s field, pushing
     * [current] onto redo. Null when there is nothing to undo.
     * The caller applies the returned state's text/selection
     * and verifies by re-read, exactly like a normal edit.
     */
    fun undo(current: FocusedTextState): FocusedTextState? {
        if (current.isPassword) return null
        val stack = undoStacks[current.fieldKey] ?: return null
        if (stack.isEmpty()) return null
        val previous = stack.removeLast()
        push(redoStacks, current)
        return previous
    }

    fun redo(current: FocusedTextState): FocusedTextState? {
        if (current.isPassword) return null
        val stack = redoStacks[current.fieldKey] ?: return null
        if (stack.isEmpty()) return null
        val next = stack.removeLast()
        push(undoStacks, current)
        return next
    }

    fun undoDepth(fieldKey: String): Int =
        undoStacks[fieldKey]?.size ?: 0

    fun redoDepth(fieldKey: String): Int =
        redoStacks[fieldKey]?.size ?: 0

    fun canUndo(fieldKey: String): Boolean = undoDepth(fieldKey) > 0

    fun clearField(fieldKey: String) {
        undoStacks.remove(fieldKey)
        redoStacks.remove(fieldKey)
    }

    fun clearAll() {
        undoStacks.clear()
        redoStacks.clear()
    }

    private fun push(
        stacks: LinkedHashMap<String, ArrayDeque<FocusedTextState>>,
        state: FocusedTextState
    ) {
        val stack = stacks.getOrPut(state.fieldKey) {
            ArrayDeque()
        }
        if (stack.lastOrNull()?.text == state.text &&
            stack.lastOrNull()?.selectionStart ==
            state.selectionStart &&
            stack.lastOrNull()?.selectionEnd == state.selectionEnd
        ) {
            return
        }
        stack.addLast(state)
        while (stack.size > maxUndoPerField) stack.removeFirst()
        // Bound retained fields (eldest edited first). The
        // field just touched is moved to the newest position.
        val touched = stacks.remove(state.fieldKey)
        if (touched != null) stacks[state.fieldKey] = touched
        while (stacks.size > maxFields) {
            stacks.remove(stacks.keys.first())
        }
    }

    companion object {
        const val MAX_UNDO_PER_FIELD = 5
        const val MAX_FIELDS = 20
    }
}

enum class AccessibilityStepKind {
    FOCUS,
    SET_TEXT,
    SET_SELECTION,
    CUT,
    COPY,
    PASTE,
    LONG_CLICK,
    CLICK,
    WAIT_FOR_SELECTION_UI,
    READ_BACK
}

/**
 * One abstract accessibility step for the executor to perform
 * on a freshly resolved node. Plans never carry coordinates:
 * nodes are re-resolved by id/label at execution time, so a
 * stale plan cannot tap whatever moved under old coordinates.
 */
data class AccessibilityStep(
    val kind: AccessibilityStepKind,
    val text: String = "",
    val selectionStart: Int = -1,
    val selectionEnd: Int = -1,
    val itemId: String = "",
    val detail: String = ""
)

/**
 * Step plans for applying precision edits through
 * AccessibilityNodeInfo actions. Applying an edit is a whole-
 * field SET_TEXT (the verified injection path) followed by
 * SET_SELECTION and a mandatory READ_BACK; the caller feeds
 * the re-read text to [PrecisionTextEditor.verifyEdit] and
 * only then reports success.
 */
object PrecisionAccessibilityPlanner {

    fun planApplyEdit(
        before: FocusedTextState,
        result: TextEditResult
    ): List<AccessibilityStep> {
        if (!result.ok || before.isPassword ||
            !before.isEditable
        ) {
            return emptyList()
        }
        val steps = ArrayList<AccessibilityStep>()
        if (!before.isFocused) {
            steps += AccessibilityStep(
                AccessibilityStepKind.FOCUS,
                detail = "focus the field before editing"
            )
        }
        if (result.changed) {
            steps += AccessibilityStep(
                AccessibilityStepKind.SET_TEXT,
                text = result.text,
                detail = "set exact new field text"
            )
        }
        steps += AccessibilityStep(
            AccessibilityStepKind.SET_SELECTION,
            selectionStart = result.selectionStart,
            selectionEnd = result.selectionEnd,
            detail = "restore cursor/selection"
        )
        steps += AccessibilityStep(
            AccessibilityStepKind.READ_BACK,
            text = result.text,
            detail = "re-read field and verifyReread; " +
                "paste fallback only on mismatch"
        )
        return steps
    }

    /** Select [span], optionally copy it. Works on selectable
     *  non-editable text too; never on password fields. */
    fun planSelection(
        state: FocusedTextState,
        span: TextSpan,
        thenCopy: Boolean = false
    ): List<AccessibilityStep> {
        if (state.isPassword || !state.isSelectable) {
            return emptyList()
        }
        val steps = arrayListOf(
            AccessibilityStep(
                AccessibilityStepKind.SET_SELECTION,
                selectionStart = span.start,
                selectionEnd = span.end,
                detail = "select exact range"
            )
        )
        if (thenCopy) {
            steps += AccessibilityStep(
                AccessibilityStepKind.COPY,
                detail = "copy selection (overwrites clipboard)"
            )
        }
        steps += AccessibilityStep(
            AccessibilityStepKind.READ_BACK,
            selectionStart = span.start,
            selectionEnd = span.end,
            detail = "re-read selection and verifySelection"
        )
        return steps
    }

    /** Native cut of the current selection (editable only). */
    fun planCutSelection(
        state: FocusedTextState
    ): List<AccessibilityStep> {
        if (state.isPassword || !state.isEditable ||
            !state.hasSelection
        ) {
            return emptyList()
        }
        return listOf(
            AccessibilityStep(
                AccessibilityStepKind.SET_SELECTION,
                selectionStart = state.selectionStart,
                selectionEnd = state.selectionEnd,
                detail = "re-assert selection before cut"
            ),
            AccessibilityStep(
                AccessibilityStepKind.CUT,
                text = state.selectedText,
                detail = "cut selection (overwrites clipboard)"
            ),
            AccessibilityStep(
                AccessibilityStepKind.READ_BACK,
                detail = "re-read field; selected text must be gone"
            )
        )
    }

    fun planCopySelection(
        state: FocusedTextState
    ): List<AccessibilityStep> {
        if (state.isPassword || !state.hasSelection) {
            return emptyList()
        }
        return planSelection(
            state,
            TextSpan(state.selectionStart, state.selectionEnd),
            thenCopy = true
        )
    }
}
