package com.shadow.agent

import com.shadow.agent.accessibility.AccessibilityStepKind
import com.shadow.agent.accessibility.EditStatus
import com.shadow.agent.accessibility.FocusedTextState
import com.shadow.agent.accessibility.InsertPosition
import com.shadow.agent.accessibility.PrecisionAccessibilityPlanner
import com.shadow.agent.accessibility.PrecisionTextEditor
import com.shadow.agent.accessibility.SelectionPlanStatus
import com.shadow.agent.accessibility.SelectionSpec
import com.shadow.agent.accessibility.SelectableItem
import com.shadow.agent.accessibility.TextEditSession
import com.shadow.agent.accessibility.TextSelectionPlanner
import com.shadow.agent.accessibility.TextSpan
import com.shadow.agent.accessibility.VerifyStatus
import com.shadow.agent.accessibility.WordOccurrence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.5.20 slice C: precision text editing (word-boundary
 * cut/delete/replace, insert anchors, selection ranges, undo)
 * and non-editable / multi-select planning. Pure JVM.
 */
class PrecisionTextEditorTest {

    private fun state(
        text: String,
        cursor: Int = text.length,
        fieldKey: String = "field-a",
        isEditable: Boolean = true,
        isPassword: Boolean = false
    ): FocusedTextState = FocusedTextState(
        fieldKey = fieldKey,
        text = text,
        selectionStart = cursor,
        selectionEnd = cursor,
        isEditable = isEditable,
        isPassword = isPassword
    )

    // ---- Word boundary: "is" vs "this" ---------------------------

    @Test
    fun `findWord matches whole tokens only`() {
        val text = "this is island is this_is"
        val found = PrecisionTextEditor.findWord(text, "is")
        assertEquals(2, found.size)
        assertEquals(TextSpan(5, 7), found[0].span)
        assertEquals(TextSpan(15, 17), found[1].span)
    }

    @Test
    fun `delete is never eats this`() {
        val result = PrecisionTextEditor.deleteWord(
            state("this is fine"), "is"
        )
        assertTrue(result.ok)
        assertEquals("this fine", result.text)
        assertEquals("is", result.removedText)
        assertNull(result.clipboardText)
    }

    @Test
    fun `cut first last all and index occurrences`() {
        val text = "is this is it is"
        assertEquals(
            "this is it is",
            PrecisionTextEditor.cutWord(
                state(text), "is", WordOccurrence.FIRST
            ).text
        )
        val last = PrecisionTextEditor.cutWord(
            state(text), "is", WordOccurrence.LAST
        )
        assertEquals("is this is it", last.text)
        assertEquals("is", last.clipboardText)
        val second = PrecisionTextEditor.cutWord(
            state(text), "is", WordOccurrence.INDEX, index = 2
        )
        assertEquals("is this it is", second.text)
        val all = PrecisionTextEditor.cutWord(
            state(text), "is", WordOccurrence.ALL
        )
        assertEquals("this it", all.text)
        assertEquals("is is is", all.clipboardText)
        assertTrue(
            PrecisionTextEditor.verifyWordCount(all.text, "is", 0)
        )
        // "this" survived every cut untouched.
        assertTrue(
            PrecisionTextEditor.verifyWordCount(all.text, "this", 1)
        )
    }

    @Test
    fun `adjacent duplicate words delete all cleanly`() {
        val result = PrecisionTextEditor.deleteWord(
            state("go is is is now"), "is", WordOccurrence.ALL
        )
        assertEquals("go now", result.text)
    }

    @Test
    fun `index out of range and missing word fail untouched`() {
        val s = state("hello world")
        val badIndex = PrecisionTextEditor.deleteWord(
            s, "hello", WordOccurrence.INDEX, index = 2
        )
        assertEquals(EditStatus.INVALID_INDEX, badIndex.status)
        assertEquals("hello world", badIndex.text)
        assertFalse(badIndex.changed)
        val missing = PrecisionTextEditor.deleteWord(s, "bye")
        assertEquals(EditStatus.NOT_FOUND, missing.status)
        assertEquals("hello world", missing.text)
        val phraseAsWord = PrecisionTextEditor.deleteWord(
            s, "hello world"
        )
        assertEquals(
            EditStatus.INVALID_REQUEST, phraseAsWord.status
        )
    }

    @Test
    fun `apostrophe and devanagari stay one token`() {
        val text = "don't stop मेरा नाम"
        val words = PrecisionTextEditor.tokens(text)
        assertEquals(
            listOf("don't", "stop", "मेरा", "नाम"),
            words.map { it.text }
        )
        assertEquals(
            "don't मेरा नाम",
            PrecisionTextEditor.deleteWord(state(text), "stop").text
        )
    }

    @Test
    fun `case insensitive by default, exact on request`() {
        val s = state("Hello hello HELLO")
        assertEquals(
            3, PrecisionTextEditor.findWord(s.text, "hello").size
        )
        assertEquals(
            1,
            PrecisionTextEditor.findWord(
                s.text, "hello", ignoreCase = false
            ).size
        )
    }

    // ---- Replace ---------------------------------------------------

    @Test
    fun `replace preserves capitalization per occurrence`() {
        val result = PrecisionTextEditor.replaceWord(
            state("Hello hello HELLO"), "hello", "world",
            WordOccurrence.ALL
        )
        assertEquals("World world WORLD", result.text)
        assertEquals(result.text.length, result.selectionStart)
    }

    @Test
    fun `replace second occurrence only`() {
        val result = PrecisionTextEditor.replaceWord(
            state("cat dog cat"), "cat", "fox",
            WordOccurrence.INDEX, index = 2
        )
        assertEquals("cat dog fox", result.text)
    }

    @Test
    fun `replace with blank deletes with spacing cleanup`() {
        val result = PrecisionTextEditor.replaceWord(
            state("this is fine"), "is", ""
        )
        assertEquals("this fine", result.text)
    }

    // ---- Delete last N / sentence / clear ---------------------------

    @Test
    fun `delete last N words`() {
        assertEquals(
            "one two",
            PrecisionTextEditor.deleteLastWords(
                state("one two three four"), 2
            ).text
        )
        assertEquals(
            "hello",
            PrecisionTextEditor.deleteLastWords(
                state("hello world."), 1
            ).text
        )
        // More than the field holds clears it.
        assertEquals(
            "",
            PrecisionTextEditor.deleteLastWords(
                state("one two"), 5
            ).text
        )
        assertEquals(
            EditStatus.INVALID_REQUEST,
            PrecisionTextEditor.deleteLastWords(
                state("one two"), 0
            ).status
        )
    }

    @Test
    fun `sentences split without breaking decimals or titles`() {
        val text = "Dr. Smith paid 3.14 rupees. Really? Yes!"
        val sentences = PrecisionTextEditor.sentences(text)
        assertEquals(3, sentences.size)
        assertEquals("Dr. Smith paid 3.14 rupees.", sentences[0].text)
        assertEquals("Really?", sentences[1].text)
    }

    @Test
    fun `delete sentence by index cursor and phrase`() {
        val text = "One here. Two here. Three here."
        assertEquals(
            "One here. Three here.",
            PrecisionTextEditor.deleteSentence(state(text), 2).text
        )
        val cursorInTwo = text.indexOf("Two") + 2
        assertEquals(
            "One here. Three here.",
            PrecisionTextEditor.deleteSentenceAtCursor(
                state(text, cursor = cursorInTwo)
            ).text
        )
        assertEquals(
            "One here. Two here.",
            PrecisionTextEditor.deleteSentenceContaining(
                state(text), "three"
            ).text
        )
        assertEquals(
            EditStatus.INVALID_INDEX,
            PrecisionTextEditor.deleteSentence(state(text), 4)
                .status
        )
    }

    @Test
    fun `clear and cut all`() {
        val cleared = PrecisionTextEditor.clear(state("some text"))
        assertEquals("", cleared.text)
        assertEquals("some text", cleared.removedText)
        assertNull(cleared.clipboardText)
        val cut = PrecisionTextEditor.clear(
            state("some text"), cut = true
        )
        assertEquals("some text", cut.clipboardText)
        assertEquals(
            EditStatus.NO_CHANGE,
            PrecisionTextEditor.clear(state("")).status
        )
    }

    // ---- Insert ------------------------------------------------------

    @Test
    fun `insert at start end and cursor adds one space`() {
        val s = state("hello world")
        assertEquals(
            "big hello world",
            PrecisionTextEditor.insert(
                s, "big", InsertPosition.START
            ).text
        )
        assertEquals(
            "hello world again",
            PrecisionTextEditor.insert(
                s, "again", InsertPosition.END
            ).text
        )
        val mid = state("hello world", cursor = 5)
        val inserted = PrecisionTextEditor.insert(
            mid, "big", InsertPosition.CURSOR
        )
        assertEquals("hello big world", inserted.text)
        assertEquals(9, inserted.selectionStart)
    }

    @Test
    fun `insert inside a word adds no spaces`() {
        val s = state("helo", cursor = 3)
        assertEquals(
            "hello",
            PrecisionTextEditor.insert(
                s, "l", InsertPosition.CURSOR
            ).text
        )
    }

    @Test
    fun `insert before and after anchor occurrence`() {
        val s = state("the cat and the dog")
        assertEquals(
            "the big cat and the dog",
            PrecisionTextEditor.insert(
                s, "big", InsertPosition.BEFORE_ANCHOR,
                anchor = "cat"
            ).text
        )
        assertEquals(
            "the cat and the big dog",
            PrecisionTextEditor.insert(
                s, "big", InsertPosition.AFTER_ANCHOR,
                anchor = "the",
                anchorOccurrence = WordOccurrence.LAST
            ).text
        )
        assertEquals(
            EditStatus.NOT_FOUND,
            PrecisionTextEditor.insert(
                s, "big", InsertPosition.BEFORE_ANCHOR,
                anchor = "bird"
            ).status
        )
        assertEquals(
            EditStatus.INVALID_REQUEST,
            PrecisionTextEditor.insert(
                s, "big", InsertPosition.BEFORE_ANCHOR
            ).status
        )
    }

    @Test
    fun `insert at cursor replaces selection`() {
        val s = FocusedTextState(
            fieldKey = "f", text = "hello world",
            selectionStart = 6, selectionEnd = 11
        )
        val result = PrecisionTextEditor.insert(
            s, "there", InsertPosition.CURSOR
        )
        assertEquals("hello there", result.text)
        assertEquals("world", result.removedText)
    }

    // ---- Selection ranges ---------------------------------------------

    @Test
    fun `selection word phrase from-to all and cursor word`() {
        val s = state("say hello brave new world today", cursor = 10)
        val word = PrecisionTextEditor.selectionRange(
            s, SelectionSpec.Word("hello")
        )
        assertEquals(TextSpan(4, 9), word.span)
        assertEquals("hello", word.selectedText)

        val phrase = PrecisionTextEditor.selectionRange(
            s, SelectionSpec.Phrase("brave new world")
        )
        assertEquals("brave new world", phrase.selectedText)

        val fromTo = PrecisionTextEditor.selectionRange(
            s, SelectionSpec.FromTo("hello", "world")
        )
        assertEquals("hello brave new world", fromTo.selectedText)

        val all = PrecisionTextEditor.selectionRange(
            s, SelectionSpec.All
        )
        assertEquals(TextSpan(0, s.text.length), all.span)

        val atCursor = PrecisionTextEditor.selectionRange(
            s, SelectionSpec.WordAtCursor
        )
        assertEquals("brave", atCursor.selectedText)
    }

    @Test
    fun `phrase selection respects word boundaries`() {
        val s = state("anew yorkshire new york")
        val found = PrecisionTextEditor.selectionRange(
            s, SelectionSpec.Phrase("new york")
        )
        assertEquals("new york", found.selectedText)
        assertEquals(
            s.text.lastIndexOf("new york"), found.span?.start
        )
        val reversed = PrecisionTextEditor.selectionRange(
            s, SelectionSpec.FromTo("york", "anew")
        )
        assertFalse(reversed.ok)
    }

    @Test
    fun `selection allowed non-editable, never password`() {
        val readOnly = state("hello world", isEditable = false)
        assertTrue(
            PrecisionTextEditor.selectionRange(
                readOnly, SelectionSpec.Word("hello")
            ).ok
        )
        val password = state("secret", isPassword = true)
        assertEquals(
            EditStatus.PASSWORD_FIELD,
            PrecisionTextEditor.selectionRange(
                password, SelectionSpec.All
            ).status
        )
    }

    // ---- Guards, cleanup, verify ---------------------------------------

    @Test
    fun `password and non-editable fields refuse every edit`() {
        val password = state("hunter2", isPassword = true)
        assertEquals(
            EditStatus.PASSWORD_FIELD,
            PrecisionTextEditor.deleteWord(password, "hunter2")
                .status
        )
        assertEquals(
            EditStatus.PASSWORD_FIELD,
            PrecisionTextEditor.clear(password).status
        )
        val readOnly = state("hello", isEditable = false)
        assertEquals(
            EditStatus.NOT_EDITABLE,
            PrecisionTextEditor.insert(
                readOnly, "x", InsertPosition.END
            ).status
        )
    }

    @Test
    fun `double space cleanup keeps lines and indentation`() {
        assertEquals(
            "a b c\nd e",
            PrecisionTextEditor.cleanupDoubleSpaces(
                "a  b   c\nd  e"
            )
        )
        assertEquals(
            "  indented line",
            PrecisionTextEditor.cleanupDoubleSpaces(
                "  indented  line"
            )
        )
        assertEquals(
            "trailing\nnext",
            PrecisionTextEditor.cleanupDoubleSpaces(
                "trailing   \nnext"
            )
        )
    }

    @Test
    fun `verify by reread distinguishes exact trimmed missing`() {
        assertEquals(
            VerifyStatus.VERIFIED,
            PrecisionTextEditor.verifyReread("hello", "hello")
                .status
        )
        assertEquals(
            VerifyStatus.VERIFIED_TRIMMED,
            PrecisionTextEditor.verifyReread("hello", " hello ")
                .status
        )
        assertEquals(
            VerifyStatus.MISMATCH,
            PrecisionTextEditor.verifyReread("hello", "hallo")
                .status
        )
        assertEquals(
            VerifyStatus.FIELD_MISSING,
            PrecisionTextEditor.verifyReread("hello", null).status
        )
        assertEquals(
            VerifyStatus.UNEXPECTED_EMPTY,
            PrecisionTextEditor.verifyReread("hello", "").status
        )
        assertEquals(
            "SET_TEXT",
            PrecisionTextEditor.nextApplyStep(
                "hello", "old", setTextTried = false,
                pasteTried = false
            )
        )
        assertEquals(
            "PASTE",
            PrecisionTextEditor.nextApplyStep(
                "hello", "old", setTextTried = true,
                pasteTried = false
            )
        )
        assertEquals(
            "FAILED",
            PrecisionTextEditor.nextApplyStep(
                "hello", "old", setTextTried = true,
                pasteTried = true
            )
        )
        assertEquals(
            "VERIFIED",
            PrecisionTextEditor.nextApplyStep(
                "hello", "hello", setTextTried = true,
                pasteTried = false
            )
        )
    }

    @Test
    fun `fromRaw normalizes android selection values`() {
        val none = FocusedTextState.fromRaw("f", "hello", -1, -1)
        assertEquals(5, none.cursor)
        val reversed = FocusedTextState.fromRaw("f", "hello", 4, 1)
        assertEquals(1, reversed.selectionStart)
        assertEquals(4, reversed.selectionEnd)
        assertEquals("ell", reversed.selectedText)
    }

    // ---- Undo ------------------------------------------------------------

    @Test
    fun `undo stack caps at five per field and redoes`() {
        val session = TextEditSession()
        var current = state("w0")
        for (i in 1..7) {
            val result = PrecisionTextEditor.insert(
                current, "w$i", InsertPosition.END
            )
            session.record(current, result)
            current = result.toState(current)
        }
        assertEquals(5, session.undoDepth("field-a"))
        val undone = session.undo(current)
        assertEquals("w0 w1 w2 w3 w4 w5 w6", undone?.text)
        assertEquals(1, session.redoDepth("field-a"))
        val redone = session.redo(undone!!)
        assertEquals(current.text, redone?.text)
    }

    @Test
    fun `undo is per field and never records passwords`() {
        val session = TextEditSession()
        val a = state("alpha", fieldKey = "a")
        val b = state("beta", fieldKey = "b")
        session.record(
            a,
            PrecisionTextEditor.insert(a, "x", InsertPosition.END)
        )
        assertTrue(session.canUndo("a"))
        assertFalse(session.canUndo("b"))
        assertNull(session.undo(b))

        val password = state("secret", isPassword = true)
        session.record(
            password,
            PrecisionTextEditor.clear(password)
        )
        assertFalse(session.canUndo(password.fieldKey))
    }

    @Test
    fun `failed and unchanged edits create no undo point`() {
        val session = TextEditSession()
        val s = state("hello")
        session.record(
            s, PrecisionTextEditor.deleteWord(s, "missing")
        )
        session.record(
            s,
            PrecisionTextEditor.replaceWord(s, "hello", "hello")
        )
        assertEquals(0, session.undoDepth("field-a"))
    }

    // ---- Accessibility plans ----------------------------------------------

    @Test
    fun `apply plan is set-text selection read-back`() {
        val s = state("this is fine")
        val result = PrecisionTextEditor.deleteWord(s, "is")
        val plan = PrecisionAccessibilityPlanner.planApplyEdit(
            s, result
        )
        assertEquals(
            listOf(
                AccessibilityStepKind.SET_TEXT,
                AccessibilityStepKind.SET_SELECTION,
                AccessibilityStepKind.READ_BACK
            ),
            plan.map { it.kind }
        )
        assertEquals("this fine", plan[0].text)
        // Failed edit plans nothing.
        assertTrue(
            PrecisionAccessibilityPlanner.planApplyEdit(
                s, PrecisionTextEditor.deleteWord(s, "missing")
            ).isEmpty()
        )
    }

    @Test
    fun `cut selection plan requires editable selection`() {
        val selected = FocusedTextState(
            fieldKey = "f", text = "hello world",
            selectionStart = 0, selectionEnd = 5
        )
        val plan = PrecisionAccessibilityPlanner
            .planCutSelection(selected)
        assertEquals(
            AccessibilityStepKind.CUT, plan[1].kind
        )
        assertEquals("hello", plan[1].text)
        assertTrue(
            PrecisionAccessibilityPlanner.planCutSelection(
                state("hello world")
            ).isEmpty()
        )
    }

    // ---- Non-editable + multi-select planning ------------------------------

    @Test
    fun `non-editable long press plan re-resolves fresh`() {
        val item = SelectableItem(
            id = "msg-1", text = "hello there",
            isLongClickable = true, isClickable = true
        )
        val plan = TextSelectionPlanner.planLongPressSelection(
            item, phrase = "hello", thenCopy = true
        )
        assertTrue(plan.ok)
        assertTrue(plan.needsFreshResolve)
        assertEquals(
            AccessibilityStepKind.LONG_CLICK, plan.steps[0].kind
        )
        assertEquals(
            AccessibilityStepKind.READ_BACK,
            plan.steps.last().kind
        )
        val unsupported = TextSelectionPlanner
            .planLongPressSelection(
                SelectableItem(id = "x", text = "hi")
            )
        assertEquals(
            SelectionPlanStatus.NOT_SUPPORTED, unsupported.status
        )
    }

    @Test
    fun `selectable item gets exact phrase selection`() {
        val item = SelectableItem(
            id = "label", text = "say hello world",
            isSelectable = true
        )
        val plan = TextSelectionPlanner.planLongPressSelection(
            item, phrase = "hello", thenCopy = true
        )
        assertTrue(plan.ok)
        assertFalse(plan.needsFreshResolve)
        assertEquals(4, plan.steps[0].selectionStart)
        assertEquals(9, plan.steps[0].selectionEnd)
        assertEquals(
            AccessibilityStepKind.COPY, plan.steps[1].kind
        )
    }

    @Test
    fun `multi select long presses first then taps rest`() {
        val items = (1..4).map {
            SelectableItem(
                id = "item-$it", isClickable = true,
                isLongClickable = true, isCheckable = true
            )
        }
        val plan = TextSelectionPlanner.planMultiSelect(
            items, listOf("item-2", "item-4"),
            selectionModeActive = false
        )
        assertTrue(plan.ok)
        assertEquals(
            listOf(
                AccessibilityStepKind.LONG_CLICK,
                AccessibilityStepKind.WAIT_FOR_SELECTION_UI,
                AccessibilityStepKind.CLICK,
                AccessibilityStepKind.READ_BACK
            ),
            plan.steps.map { it.kind }
        )
        assertEquals("item-2", plan.steps[0].itemId)
        assertEquals("item-4", plan.steps[2].itemId)
    }

    @Test
    fun `multi select skips already checked and verifies exact`() {
        val items = listOf(
            SelectableItem(
                id = "a", isClickable = true,
                isLongClickable = true, isChecked = true
            ),
            SelectableItem(
                id = "b", isClickable = true,
                isLongClickable = true
            )
        )
        val plan = TextSelectionPlanner.planMultiSelect(
            items, listOf("a", "b"), selectionModeActive = true
        )
        assertEquals(listOf("a"), plan.alreadySelectedIds)
        assertEquals(
            listOf(
                AccessibilityStepKind.CLICK,
                AccessibilityStepKind.READ_BACK
            ),
            plan.steps.map { it.kind }
        )
        assertEquals("b", plan.steps[0].itemId)

        val exact = TextSelectionPlanner.verifyMultiSelect(
            listOf("b", "a"), listOf("a", "b")
        )
        assertTrue(exact.exact)
        val off = TextSelectionPlanner.verifyMultiSelect(
            listOf("a", "c"), listOf("a", "b")
        )
        assertFalse(off.exact)
        assertEquals(listOf("b"), off.missingIds)
        assertEquals(listOf("c"), off.extraIds)
    }

    @Test
    fun `multi select refuses unknown oversized and password`() {
        val items = listOf(
            SelectableItem(
                id = "a", isClickable = true,
                isLongClickable = true
            )
        )
        assertEquals(
            SelectionPlanStatus.NOT_FOUND,
            TextSelectionPlanner.planMultiSelect(
                items, listOf("ghost"),
                selectionModeActive = false
            ).status
        )
        assertEquals(
            SelectionPlanStatus.INVALID_REQUEST,
            TextSelectionPlanner.planMultiSelect(
                items, listOf("a"), selectionModeActive = false,
                maxItems = 0
            ).status
        )
        assertEquals(
            SelectionPlanStatus.PASSWORD_FIELD,
            TextSelectionPlanner.planMultiSelect(
                listOf(
                    SelectableItem(
                        id = "p", isClickable = true,
                        isLongClickable = true, isPassword = true
                    )
                ),
                listOf("p"), selectionModeActive = false
            ).status
        )
    }
}
