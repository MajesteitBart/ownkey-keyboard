/*
 * Copyright (C) 2022-2025 The FlorisBoard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.patrickgold.florisboard.ime.editor

import android.content.Context
import android.inputmethodservice.InputMethodService
import android.os.SystemClock
import android.text.TextUtils
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.inputmethod.InputConnection
import dev.patrickgold.florisboard.FlorisImeService
import dev.patrickgold.florisboard.ime.nlp.BreakIteratorGroup
import dev.patrickgold.florisboard.ime.text.composing.Composer
import dev.patrickgold.florisboard.keyboardManager
import dev.patrickgold.florisboard.lib.ext.ExtensionComponentName
import dev.patrickgold.florisboard.nlpManager
import dev.patrickgold.florisboard.subtypeManager
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.florisboard.lib.kotlin.guardedByLock
import kotlin.math.max
import kotlin.math.min

enum class OperationUnit {
    CHARACTERS,
    WORDS;
}

enum class OperationScope {
    BEFORE_CURSOR,
    AFTER_CURSOR;
}

@Suppress("BlockingMethodInNonBlockingContext")
abstract class AbstractEditorInstance(context: Context) {
    companion object {
        private const val NumCharsBeforeCursor: Int = 256
        private const val NumCharsAfterCursor: Int = 128
        private const val NumCharsSafeMarginBeforeCursor: Int = 128
        internal const val MaxCachedCharsBeforeCursor: Int = 512
        //private const val NumCharsSafeMarginAfterCursor: Int = 0

        /**
         * Caps cached `textBeforeSelection` to at most [maxLength] UTF-16 code units without splitting a surrogate
         * pair. Keeping the window bounded avoids O(L) string copies and BreakIterator scans on every keystroke in
         * long typing sessions while staying well above [NumCharsSafeMarginBeforeCursor] and [NumCharsBeforeCursor].
         */
        internal fun capTextBeforeSelection(
            text: CharSequence,
            maxLength: Int = MaxCachedCharsBeforeCursor,
        ): String {
            if (text.length <= maxLength) return text.toString()
            var start = text.length - maxLength
            if (start < text.length && Character.isLowSurrogate(text[start])) {
                start++
            }
            return text.subSequence(start, text.length).toString()
        }

        internal fun capTextBeforeSelection(
            existing: CharSequence,
            appended: CharSequence,
            maxLength: Int = MaxCachedCharsBeforeCursor,
        ): String {
            val totalLength = existing.length + appended.length
            if (totalLength <= maxLength) {
                return buildString(totalLength) {
                    append(existing)
                    append(appended)
                }
            }
            val trimCount = totalLength - maxLength
            return if (trimCount < existing.length) {
                var start = trimCount
                if (Character.isLowSurrogate(existing[start])) start++
                buildString(existing.length - start + appended.length) {
                    append(existing, start, existing.length)
                    append(appended)
                }
            } else {
                var start = trimCount - existing.length
                if (start < appended.length && Character.isLowSurrogate(appended[start])) start++
                appended.subSequence(start, appended.length).toString()
            }
        }
    }

    private val keyboardManager by context.keyboardManager()
    private val subtypeManager by context.subtypeManager()
    private val nlpManager by context.nlpManager()
    private val scope = MainScope()
    protected val breakIterators = BreakIteratorGroup()

    private val _activeInfoFlow = MutableStateFlow(FlorisEditorInfo.Unspecified)
    val activeInfoFlow = _activeInfoFlow.asStateFlow()
    inline var activeInfo: FlorisEditorInfo
        get() = activeInfoFlow.value
        private set(v) {
            _activeInfoFlow.value = v
        }

    private val _activeCursorCapsModeFlow = MutableStateFlow(InputAttributes.CapsMode.NONE)
    val activeCursorCapsModeFlow = _activeCursorCapsModeFlow.asStateFlow()
    inline var activeCursorCapsMode: InputAttributes.CapsMode
        get() = activeCursorCapsModeFlow.value
        private set(v) {
            _activeCursorCapsModeFlow.value = v
        }

    private val _activeContentFlow = MutableStateFlow(EditorContent.Unspecified)
    val activeContentFlow = _activeContentFlow.asStateFlow()
    inline var activeContent: EditorContent
        get() = expectedContent() ?: activeContentFlow.value
        private set(v) {
            _activeContentFlow.value = v
        }
    private val expectedContentQueue = ExpectedContentQueue()
    private val _lastCommitPosition = LastCommitPosition()
    val lastCommitPosition
        get() = LastCommitPosition(_lastCommitPosition)

    fun expectedContent(): EditorContent? {
        return runBlocking { expectedContentQueue.peekNewestOrNull() }
    }

    private fun currentInputConnection() = FlorisImeService.currentInputConnection()

    open fun handleStartInput(editorInfo: FlorisEditorInfo) {
        activeInfo = editorInfo
        activeCursorCapsMode = editorInfo.initialCapsMode
        activeContent = EditorContent.Unspecified
    }

    open fun handleStartInputView(editorInfo: FlorisEditorInfo, isRestart: Boolean) {
        if (isRestart) {
            reset() // Just to make sure our state is correct after a restart
        }
        val ic = currentInputConnection()
        activeInfo = editorInfo
        var selection = editorInfo.initialSelection
        if (ic == null || selection.isNotValid || editorInfo.isRawInputEditor) {
            activeCursorCapsMode = InputAttributes.CapsMode.NONE
            activeContent = EditorContent.Unspecified
            keyboardManager.reevaluateInputShiftState()
            return
        }

        // Get text (ignore initial text of EditorInfo because some apps like to provide an old or invalid state)
        val textBeforeSelection = ic.getTextBeforeCursor(NumCharsBeforeCursor, 0) ?: ""
        val textAfterSelection = ic.getTextAfterCursor(NumCharsAfterCursor, 0) ?: ""
        val selectedText = ic.getSelectedText(0) ?: ""

        // Adjust initial selection issues as some apps like to do everything but provide the correct initial selection
        if (selection.length != selectedText.length) {
            selection = EditorRange(textBeforeSelection.length, textBeforeSelection.length + selectedText.length)
        } else if (selection.start > 0 || selection.end > 0) {
            if (textBeforeSelection.isEmpty() && textAfterSelection.isEmpty() && selectedText.isEmpty()) {
                selection = EditorRange(0, 0)
            }
        }

        scope.launch {
            val content = generateContent(
                editorInfo,
                selection,
                textBeforeSelection,
                textAfterSelection,
                selectedText,
            )
            activeCursorCapsMode = content.cursorCapsMode()
            activeContent = content
            keyboardManager.reevaluateInputShiftState()
            ic.setComposingRegion(content.composing)
        }
    }

    protected fun handleMassSelectionUpdate(newSelection: EditorRange, composing: EditorRange) {
        activeCursorCapsMode = InputAttributes.CapsMode.NONE
        activeContent = EditorContent.selectionOnly(newSelection)
        if (composing.isValid) {
            currentInputConnection()?.setComposingRegion(EditorRange.Unspecified)
        }
        _lastCommitPosition.handleUpdateSelection(newSelection)
    }

    open fun handleSelectionUpdate(oldSelection: EditorRange, newSelection: EditorRange, composing: EditorRange) {
        dictationDraft?.let { draft ->
            // Raw editors report no usable selection; keyboard edits end their dictation instead.
            if (draft.raw) {
                // An editor whose content wasn't known at the start: from its first selection on, moves count too.
                if (draft.adoptsSelection && newSelection.isValid) {
                    dictationDraft = DictationDraft(newSelection.start, "", "", "", newSelection, deferred = true)
                }
                return@let
            }
            // Updates for the draft's own edits can arrive late or mid-batch; they leave everything as is.
            if (draft.acknowledge(newSelection)) return
            interruptDraft(settle = false)
        }
        val ic = currentInputConnection()
        val editorInfo = activeInfo
        if (ic == null || newSelection.isNotValid || editorInfo.isRawInputEditor) {
            activeCursorCapsMode = InputAttributes.CapsMode.NONE
            activeContent = EditorContent.Unspecified
            keyboardManager.reevaluateInputShiftState()
            return
        }

        _lastCommitPosition.handleUpdateSelection(newSelection)
        val expected = runBlocking {
            expectedContentQueue.popUntilOrNull {
                it.selection == newSelection && it.composing == composing &&
                    it.textBeforeSelection.length >= NumCharsSafeMarginBeforeCursor.coerceAtMost(it.selection.start)
            }
        }
        if (expected != null) {
            activeCursorCapsMode = expected.cursorCapsMode()
            activeContent = expected
            keyboardManager.reevaluateInputShiftState()
            return
        }

        // Get Text
        val textBeforeSelection =
            if (newSelection.start > 0) ic.getTextBeforeCursor(NumCharsBeforeCursor, 0) ?: "" else ""
        val textAfterSelection = ic.getTextAfterCursor(NumCharsAfterCursor, 0) ?: ""
        val selectedText = if (newSelection.isSelectionMode) ic.getSelectedText(0) ?: "" else ""

        scope.launch {
            val content = generateContent(
                editorInfo,
                newSelection,
                textBeforeSelection,
                textAfterSelection,
                selectedText,
            )
            activeCursorCapsMode = content.cursorCapsMode()
            activeContent = content
            keyboardManager.reevaluateInputShiftState()
            if (content.composing != composing) {
                ic.setComposingRegion(content.composing)
            }
        }
    }

    open fun handleFinishInputView() {
        reset()
    }

    open fun handleFinishInput() {
        reset()
    }

    protected open fun reset() {
        dictationDraft = null
        activeInfo = FlorisEditorInfo.Unspecified
        activeCursorCapsMode = InputAttributes.CapsMode.NONE
        activeContent = EditorContent.Unspecified
        runBlocking { expectedContentQueue.clear() }
        _lastCommitPosition.reset()
    }

    private suspend fun generateContent(
        editorInfo: FlorisEditorInfo,
        selection: EditorRange,
        textBeforeSelection: CharSequence,
        textAfterSelection: CharSequence,
        selectedText: CharSequence,
    ): EditorContent {
        // Calculate offset and local selection
        val offset = selection.start - textBeforeSelection.length
        val localSelection = EditorRange(
            start = textBeforeSelection.length,
            end = textBeforeSelection.length + selectedText.length,
        )

        // Check consistency and exit if necessary
        if (offset < 0 || selection.translatedBy(-offset) != localSelection) {
            return EditorContent.Unspecified
        }

        // Determine local composing word range, if any
        val localCurrentWord =
            if (shouldDetermineComposingRegion(editorInfo) && localSelection.isCursorMode && textBeforeSelection.isNotEmpty()) {
                determineLocalComposing(textBeforeSelection, _lastCommitPosition.pos - offset)
            } else {
                EditorRange.Unspecified
            }
        val draft = dictationDraft
        val localComposing = when {
            draft != null -> if (draft.liveLength > 0 && localSelection.isCursorMode && selection.start == draft.end) {
                EditorRange(localSelection.start - draft.liveLength, localSelection.start)
            } else {
                EditorRange.Unspecified
            }
            determineComposingEnabled() -> localCurrentWord
            else -> EditorRange.Unspecified
        }

        // Build and publish text and content
        val text = buildString {
            append(textBeforeSelection)
            append(selectedText)
            append(textAfterSelection)
        }
        return EditorContent(text, offset, localSelection, localComposing, localCurrentWord)
    }

    private suspend fun EditorContent.generateCopy(
        editorInfo: FlorisEditorInfo = activeInfo,
        selection: EditorRange = this.selection,
        textBeforeSelection: CharSequence = this.textBeforeSelection,
        textAfterSelection: CharSequence = this.textAfterSelection,
        selectedText: CharSequence = this.selectedText,
    ): EditorContent {
        return generateContent(
            editorInfo, selection, textBeforeSelection, textAfterSelection, selectedText
        )
    }

    private fun EditorContent.cursorCapsMode(): InputAttributes.CapsMode {
        return when {
            localSelection.isNotValid -> InputAttributes.CapsMode.NONE
            else -> {
                InputAttributes.CapsMode.fromFlags(
                    TextUtils.getCapsMode(text, localSelection.start, activeInfo.inputAttributes.raw)
                )
            }
        }
    }

    abstract fun determineComposingEnabled(): Boolean

    abstract fun determineComposer(composerName: ExtensionComponentName): Composer

    protected open fun shouldDetermineComposingRegion(editorInfo: FlorisEditorInfo): Boolean {
        return editorInfo.isRichInputEditor && !editorInfo.inputAttributes.flagTextNoSuggestions
    }

    private suspend fun determineLocalComposing(
        textBeforeSelection: CharSequence, localLastCommitPosition: Int
    ): EditorRange {
        return nlpManager.determineLocalComposing(textBeforeSelection, breakIterators, localLastCommitPosition)
    }

    private fun InputConnection.setComposingRegion(composing: EditorRange) {
        if (composing.isValid) {
            this.setComposingRegion(composing.start, composing.end)
        } else {
            this.finishComposingText()
        }
    }

    protected fun setSelection(selection: EditorRange): Boolean {
        if (activeInfo.isRawInputEditor) return false
        val content = activeContent
        if (content.selection == selection) return true
        val ic = currentInputConnection() ?: return false
        ic.beginBatchEdit()
        return try {
            runBlocking {
                val newContent = content
                    .copy(localSelection = selection.translatedBy(-content.offset))
                    .generateCopy(selection = selection)
                val selectionApplied = ic.setSelection(selection.start, selection.end)
                if (selectionApplied) {
                    expectedContentQueue.push(newContent)
                    ic.setComposingRegion(newContent.composing)
                }
                selectionApplied
            }
        } finally {
            ic.endBatchEdit()
        }
    }

    open fun commitChar(char: String): Boolean {
        return commitChar(
            char = char,
            deletePreviousSpace = false,
            insertSpaceBeforeChar = false,
            insertSpaceAfterChar = false,
        )
    }

    protected fun commitChar(
        char: String,
        deletePreviousSpace: Boolean,
        insertSpaceBeforeChar: Boolean,
        insertSpaceAfterChar: Boolean,
    ): Boolean {
        val content = activeContent
        val selection = content.selection
        val isSingleChar = runBlocking {
            breakIterators.measureUChars(char, 1, subtypeManager.activeSubtype.primaryLocale)
        } == char.length
        if (!isSingleChar || selection.isNotValid || selection.isSelectionMode || activeInfo.isRawInputEditor) {
            return commitTextInternal(char)
        }
        val ic = currentInputConnection() ?: return false
        val composer = determineComposer(subtypeManager.activeSubtype.composer)
        val previous = content.textBeforeSelection.takeLast(composer.toRead.coerceAtLeast(if (deletePreviousSpace) 1 else 0))
        val (tempRm, tempText) = composer.getActions(previous, char)
        val rm = if (deletePreviousSpace && previous.isNotEmpty() && previous.last() == ' ') tempRm + 1 else tempRm
        val finalText = buildString(tempText.length + 2) {
            if (insertSpaceBeforeChar) append(' ')
            append(tempText)
            if (insertSpaceAfterChar) append(' ')
        }
        if (rm <= 0) {
            commitTextInternal(finalText)
        } else runBlocking {
            ic.beginBatchEdit()
            val newSelection = EditorRange.cursor(selection.start - rm + finalText.length)
            val newContent = content.generateCopy(
                selection = newSelection,
                textBeforeSelection = capTextBeforeSelection(
                    content.textBeforeSelection.dropLast(rm),
                    finalText,
                ),
                selectedText = "",
            )
            expectedContentQueue.push(newContent)
            // Utilize composing region to replace previous chars without using delete. This avoids flickering in the
            // target editor and improves the UX
            ic.setComposingRegion(content.selection.start - rm, content.selection.start)
            ic.setComposingText(finalText, 1)
            // Now set the proper composing region we expect
            ic.setComposingRegion(newContent.composing)
            ic.endBatchEdit()
        }
        return true
    }

    /**
     * Live dictation writes into the editor while the user talks. Words that became final are
     * committed as normal text; the live words after them stay composing text, so each preview
     * replaces them in one call. [start] is where the session's text begins. A deferred draft writes
     * nothing until the end; it only watches for the user taking over the field.
     */
    private class DictationDraft(
        val start: Int,
        val textBefore: String,
        val textAfter: String,
        val replacedText: String,
        val originalSelection: EditorRange,
        val deferred: Boolean,
        /** No usable selection, in a raw editor or before the content is known: only keyboard edits end the session. */
        val raw: Boolean = false,
        /** The content wasn't known at the start; the first valid selection becomes the one to watch. */
        val adoptsSelection: Boolean = false,
    ) {
        val committed = StringBuilder()
        var liveText = ""
        val liveLength: Int get() = liveText.length

        /** True once the draft wrote to the field; until then the original selection is untouched. */
        var touched = false
        val end: Int get() = start + committed.length + liveLength

        /** The selection the editor reports when nothing but the draft changed the field. */
        val expectedSelection: EditorRange get() = if (touched) EditorRange.cursor(end) else originalSelection

        private val pending = ArrayDeque<EditorRange>()
        private var acknowledged = originalSelection

        /** Records a selection one of the draft's own edits will produce, in order. */
        fun expect(selection: EditorRange) {
            pending.addLast(selection)
            while (pending.size > 32) pending.removeFirst()
        }

        /**
         * True for the draft's own edits. Updates can arrive late, coalesced or mid-batch, so an expected
         * selection is accepted together with every older one. Once acknowledged, older positions no
         * longer count: moving the cursor back to one of them is the user's doing.
         */
        fun acknowledge(selection: EditorRange): Boolean {
            if (selection == acknowledged) return true
            val index = pending.indexOf(selection)
            if (index < 0) return false
            repeat(index + 1) { pending.removeFirst() }
            acknowledged = selection
            return true
        }
    }

    private var dictationDraft: DictationDraft? = null

    /** Called when the user or the app changes the text or moves the cursor during a draft. The text stays. */
    var onDictationDraftInterrupted: (() -> Unit)? = null

    val isDictationDraftActive: Boolean get() = dictationDraft != null

    /**
     * Starts a draft at the cursor, or over the selection, which the first text replaces. Returns false
     * for editors that can't hold composing text; dictation then commits once at the end.
     */
    open fun beginDictationDraft(): Boolean = beginDraft(deferred = false)

    /**
     * For dictation that inserts its text only at Stop, as with TalkBack: watches for the user moving
     * the cursor or editing, which ends the session. Returns false when the editor can't report that.
     */
    fun beginDictationWatch(): Boolean = beginDraft(deferred = true)

    private fun beginDraft(deferred: Boolean): Boolean {
        val ic = currentInputConnection() ?: return false
        val content = activeContent
        if (deferred && (activeInfo.isRawInputEditor || content.selection.isNotValid || content.offset < 0)) {
            dictationDraft = DictationDraft(
                0, "", "", "", EditorRange.Unspecified, deferred = true, raw = true,
                adoptsSelection = !activeInfo.isRawInputEditor,
            )
            return true
        }
        if (activeInfo.isRawInputEditor || content.selection.isNotValid || content.offset < 0) return false
        val selection = content.selection
        if (!deferred) ic.finishComposingText()
        dictationDraft = DictationDraft(
            start = selection.start,
            textBefore = content.textBeforeSelection,
            textAfter = content.textAfterSelection,
            replacedText = content.selectedText,
            originalSelection = selection,
            deferred = deferred,
        )
        return true
    }

    /**
     * Commits [commit] after the draft's committed text and shows [live] as composing text after it.
     * Returns false, and ends the draft, when the field no longer looks the way the draft left it or the
     * editor turns the text down.
     */
    fun updateDictationDraft(commit: String, live: String): Boolean {
        val draft = dictationDraft?.takeIf { !it.deferred } ?: return false
        // Nothing to show yet: leave a selection in place until there is text to replace it with.
        if (!draft.touched && commit.isEmpty() && live.isEmpty()) return true
        if (!isDraftIntact(draft)) return false
        val ic = currentInputConnection() ?: return false
        ic.beginBatchEdit()
        try {
            draft.touched = true
            if (commit.isNotEmpty()) {
                // Replaces the previous live words (or the selection) with the newly final ones.
                if (!ic.setComposingText(commit, 1) || !ic.finishComposingText()) return dropDraft()
                draft.committed.append(commit)
                draft.liveText = ""
                draft.expect(EditorRange.cursor(draft.end))
            }
            if ((live.isNotEmpty() || commit.isEmpty()) && !ic.setComposingText(live, 1)) return dropDraft()
            draft.liveText = live
            draft.expect(EditorRange.cursor(draft.end))
            publishDraftContent(draft, live)
        } finally {
            ic.endBatchEdit()
        }
        return true
    }

    /** Replaces the live words with [commit], commits everything and ends the draft. */
    fun commitDictationDraft(commit: String): Boolean {
        val draft = dictationDraft?.takeIf { !it.deferred } ?: return false
        if (!draft.touched && commit.isEmpty()) {
            dictationDraft = null
            return true
        }
        if (!isDraftIntact(draft)) return false
        val ic = currentInputConnection() ?: return false
        ic.beginBatchEdit()
        try {
            if (!ic.setComposingText(commit, 1) || !ic.finishComposingText()) return dropDraft()
            draft.committed.append(commit)
            draft.liveText = ""
            dictationDraft = null
            val cursor = EditorRange.cursor(draft.end)
            _lastCommitPosition.handleCommit(cursor)
            runBlocking {
                val before = (draft.textBefore + draft.committed).takeLast(NumCharsBeforeCursor)
                val content = generateContent(activeInfo, cursor, before, draft.textAfter, "")
                expectedContentQueue.push(content)
                ic.setComposingRegion(content.composing)
            }
        } finally {
            ic.endBatchEdit()
        }
        return true
    }

    /** The editor turned down a draft write, usually because it went away. The draft ends; its text stays as it is. */
    private fun dropDraft(): Boolean {
        dictationDraft = null
        return false
    }

    /** Cancel, or nothing to insert: removes everything the draft added and puts back any text it replaced. */
    fun removeDictationDraft(): Boolean {
        val draft = dictationDraft ?: return false
        dictationDraft = null
        if (draft.deferred || !draft.touched) return true
        val ic = currentInputConnection() ?: return false
        ic.beginBatchEdit()
        try {
            ic.setComposingRegion(draft.start, draft.end)
            ic.setComposingText(draft.replacedText, 1)
            ic.finishComposingText()
        } finally {
            ic.endBatchEdit()
        }
        return true
    }

    /** Ends the draft and leaves its text as it is, for example when the session is invalidated. */
    fun abandonDictationDraft() {
        val draft = dictationDraft ?: return
        dictationDraft = null
        if (!draft.deferred && draft.touched) currentInputConnection()?.finishComposingText()
    }

    /**
     * Every keyboard edit records the state it expects next, so a selection other than the draft's own
     * means something else changed the field, for example the user typing. The draft then ends without
     * writing, so live text never lands after what the user typed.
     */
    private fun isDraftIntact(draft: DictationDraft): Boolean {
        if (activeContent.selection == draft.expectedSelection) return true
        interruptDraft(settle = false)
        return false
    }

    /**
     * The keyboard is about to edit the field or move the cursor: a key other than the voice key, a
     * suggestion, the clipboard, a gesture or a quick action. In every kind of editor, that ends dictation
     * first, so live text never mixes with what the user types.
     */
    fun notifyKeyboardEdit() {
        if (dictationDraft != null) interruptDraft(settle = true)
    }

    /**
     * Ends the draft and tells the dictation owner. With [settle], the cursor is still where the draft
     * left it: the live words become plain text and the keyboard's own view of the field is brought up
     * to date before the coming edit. Otherwise the field already changed and the normal update path
     * reads it again.
     */
    private fun interruptDraft(settle: Boolean) {
        val draft = dictationDraft ?: return
        dictationDraft = null
        if (settle && !draft.deferred && draft.touched) {
            currentInputConnection()?.let { ic ->
                ic.beginBatchEdit()
                try {
                    ic.finishComposingText()
                    val cursor = EditorRange.cursor(draft.end)
                    runBlocking {
                        // The live words stay in the field as plain text, so they are part of what precedes the cursor.
                        val before = (draft.textBefore + draft.committed + draft.liveText).takeLast(NumCharsBeforeCursor)
                        val content = generateContent(activeInfo, cursor, before, draft.textAfter, "")
                        expectedContentQueue.clear()
                        expectedContentQueue.push(content)
                        ic.setComposingRegion(content.composing)
                    }
                } finally {
                    ic.endBatchEdit()
                }
            }
        }
        onDictationDraftInterrupted?.invoke()
    }

    private fun publishDraftContent(draft: DictationDraft, live: String) {
        val cursor = EditorRange.cursor(draft.end)
        val before = (draft.textBefore + draft.committed + live).takeLast(NumCharsBeforeCursor)
        runBlocking {
            val content = generateContent(activeInfo, cursor, before, draft.textAfter, "")
            // Selection updates for the draft are acknowledged without the queue, so it holds only the newest state.
            expectedContentQueue.clear()
            expectedContentQueue.push(content)
            // Those updates also skip the usual shift re-evaluation, so a key typed next gets the right case.
            activeCursorCapsMode = content.cursorCapsMode()
            keyboardManager.reevaluateInputShiftState()
        }
    }

    open fun commitText(text: String): Boolean = commitTextInternal(text)

    /** Commits [text], handing the editor [styledText] (the same characters, with spans) instead. */
    protected fun commitStyledText(text: String, styledText: CharSequence): Boolean = commitTextInternal(text, styledText)

    private fun commitTextInternal(text: String, styledText: CharSequence = text): Boolean {
        val ic = currentInputConnection() ?: return false
        val content = activeContent
        val selection = content.selection
        ic.beginBatchEdit()
        return try {
            ic.finishComposingText()
            if (activeInfo.isRawInputEditor) {
                ic.commitText(styledText, 1)
            } else runBlocking {
                val newSelection = EditorRange.cursor(selection.start + text.length)
                val newContent = content.generateCopy(
                    selection = newSelection,
                    textBeforeSelection = capTextBeforeSelection(content.textBeforeSelection, text),
                    selectedText = "",
                )
                val committed = ic.commitText(styledText, 1)
                if (committed) {
                    expectedContentQueue.push(newContent)
                    ic.setComposingRegion(newContent.composing)
                }
                committed
            }
        } finally {
            ic.endBatchEdit()
        }
    }

    /** [styledText] is what the editor receives: [text] itself, or the same characters with spans. */
    /**
     * Replaces the text in the absolute range [start] until [end], which must lie before the cursor within the known
     * text before it, with [text], and puts the cursor back after the same following text (it moves by the length
     * difference). Used to revise or restore an earlier word without moving the user's cursor. One batch edit; the
     * replaced range is not left composing. Returns false, changing nothing, for a selection, a raw editor, a range
     * outside the text before the cursor, or when the editor's own text from [start] to the cursor is not the text
     * the keyboard expects there (the app changed it, for example with an input filter, and has not reported it yet).
     * Returns true once the text is replaced.
     */
    fun replaceTextBeforeCursor(start: Int, end: Int, text: String): Boolean {
        if (activeInfo.isRawInputEditor) return false
        val ic = currentInputConnection() ?: return false
        val content = activeContent
        val selection = content.selection
        if (!selection.isValid || !selection.isCursorMode) return false
        val before = content.textBeforeSelection
        val windowStart = selection.start - before.length
        if (start < windowStart || start > end || end > selection.start) return false
        // The positions come from the keyboard's own record of the text; check them against the editor first.
        val expectedTail = before.substring(start - windowStart)
        val actualTail = ic.getTextBeforeCursor(expectedTail.length, 0)?.toString() ?: return false
        if (!EditorTextMatch.sameText(actualTail, expectedTail)) return false
        val newCursor = selection.start + text.length - (end - start)
        ic.beginBatchEdit()
        return try {
            runBlocking {
                val newContent = content.generateCopy(
                    selection = EditorRange.cursor(newCursor),
                    textBeforeSelection = buildString {
                        append(before, 0, start - windowStart)
                        append(text)
                        append(before, end - windowStart, before.length)
                    },
                    selectedText = "",
                )
                ic.finishComposingText()
                if (!ic.setComposingRegion(start, end)) return@runBlocking false
                if (!ic.setComposingText(text, 1)) {
                    ic.finishComposingText()
                    return@runBlocking false
                }
                ic.finishComposingText()
                ic.setSelection(newCursor, newCursor)
                expectedContentQueue.push(newContent)
                ic.setComposingRegion(newContent.composing)
                _lastCommitPosition.handleCommit(newContent.selection)
                true
            }
        } finally {
            ic.endBatchEdit()
        }
    }

    open fun finalizeComposingText(text: String, cursorAdvanceAfterText: Int = 0, styledText: CharSequence = text): Boolean {
        val ic = currentInputConnection() ?: return false
        val content = activeContent
        val composing = content.composing
        ic.beginBatchEdit()
        if (activeInfo.isRawInputEditor || composing.isNotValid) {
            return false
        } else runBlocking {
            val safeCursorAdvance = cursorAdvanceAfterText.coerceIn(0, content.textAfterSelection.length)
            val newSelection = EditorRange.cursor(
                composing.end + (text.length - content.composingText.length) + safeCursorAdvance
            )
            val newContent = content.generateCopy(
                selection = newSelection,
                textBeforeSelection = capTextBeforeSelection(
                    buildString {
                        append(content.textBeforeSelection.removeSuffix(content.composingText))
                        append(text)
                        append(content.textAfterSelection.take(safeCursorAdvance))
                    },
                ),
                textAfterSelection = content.textAfterSelection.drop(safeCursorAdvance),
                selectedText = "",
            )
            expectedContentQueue.push(newContent)
            ic.setComposingText(styledText, 1)
            ic.finishComposingText()
            if (safeCursorAdvance > 0) {
                ic.setSelection(newSelection.start, newSelection.end)
            }
            _lastCommitPosition.handleCommit(newContent.selection)
        }
        ic.endBatchEdit()
        return true
    }

    protected suspend fun deleteAroundCursor(unit: OperationUnit, scope: OperationScope, n: Int = 0): Boolean {
        val ic = currentInputConnection()
        if (ic == null || n < 1) return false
        val content = activeContent
        // Cannot perform below check due to editors which lie about their correct selection
        //if (content.selection.isValid && content.selection.start == 0) return true
        val scopeText = when (scope) {
            OperationScope.BEFORE_CURSOR -> content.textBeforeSelection
            OperationScope.AFTER_CURSOR -> content.textAfterSelection
        }
        return (if (activeInfo.isRawInputEditor || scopeText.isEmpty()) {
            // If editor is rich and text before selection is empty we seem to have an invalid state here, so we fall
            // back to emulating a hardware backspace/forward delete.
            val keyEventCode = when (scope) {
                OperationScope.BEFORE_CURSOR -> KeyEvent.KEYCODE_DEL
                OperationScope.AFTER_CURSOR -> KeyEvent.KEYCODE_FORWARD_DEL
            }
            val metaState = when (unit) {
                OperationUnit.CHARACTERS -> meta()
                OperationUnit.WORDS -> meta(ctrl = true)
            }
            sendDownUpKeyEvent(keyEventCode, metaState, count = n)
        } else {
            val locale = subtypeManager.activeSubtype.primaryLocale
            when (scope) {
                OperationScope.BEFORE_CURSOR -> {
                    val length = when (unit) {
                        OperationUnit.CHARACTERS -> breakIterators.measureLastUChars(scopeText, n, locale)
                        OperationUnit.WORDS -> breakIterators.measureLastUWords(scopeText, n, locale)
                    }
                    val selection = content.selection
                    val newSelection = selection.translatedBy(-length)
                    val newContent = content.generateCopy(
                        selection = newSelection,
                        textBeforeSelection = scopeText.dropLast(length),
                    )
                    expectedContentQueue.push(newContent)
                    ic.beginBatchEdit()
                    ic.finishComposingText()
                    ic.deleteSurroundingText(length, 0)
                    ic.setComposingRegion(newContent.composing)
                    ic.endBatchEdit()
                }
                OperationScope.AFTER_CURSOR -> {
                    val length = when (unit) {
                        OperationUnit.CHARACTERS -> breakIterators.measureUChars(scopeText, n, locale)
                        OperationUnit.WORDS -> breakIterators.measureUWords(scopeText, n, locale)
                    }
                    val selection = content.selection
                    val newSelection = selection.translatedBy(length)
                    val newContent = content.generateCopy(
                        selection = newSelection,
                        textAfterSelection = scopeText.drop(length),
                    )
                    expectedContentQueue.push(newContent)
                    ic.beginBatchEdit()
                    ic.finishComposingText()
                    ic.deleteSurroundingText(0, length)
                    ic.setComposingRegion(newContent.composing)
                    ic.endBatchEdit()
                }
            }
            true
        }).also {
            deleteMoveLastCommitPosition()
        }
    }

    fun refreshComposing() {
        val content = activeContent
        val ic = currentInputConnection()
        if (activeInfo.isRawInputEditor || ic == null) return
        runBlocking {
            val newContent = content.generateCopy()
            if (newContent.composing != content.composing) {
                expectedContentQueue.push(newContent)
                ic.setComposingRegion(newContent.composing)
            }
        }
    }

    /**
     * Gets [n] characters before the cursor's current position. The resulting string may be any
     * length ranging from 0 to n.
     *
     * @param n The number of characters to get before the cursor. Must be greater than 0 or this
     *  method will fail. This number indicates the number of Unicode chars, so the returned string
     *  length may be greater than n, due to Java char encoding.
     *
     * @return [n] or less characters before the cursor.
     */
    fun EditorContent.getTextBeforeCursor(n: Int): String {
        if (n < 1 || text.isEmpty()) return ""
        return runBlocking {
            val text = textBeforeSelection
            val length = breakIterators.measureLastUChars(text, n, subtypeManager.activeSubtype.primaryLocale)
            text.takeLast(length)
        }
    }

    /**
     * Gets [n] characters after the cursor's current position. The resulting string may be any
     * length ranging from 0 to n.
     *
     * @param n The number of characters to get after the cursor. Must be greater than 0 or this
     *  method will fail. This number indicates the number of Unicode chars, so the returned string
     *  length may be greater than n, due to Java char encoding.
     *
     * @return [n] or less characters after the cursor.
     */
    fun EditorContent.getTextAfterCursor(n: Int): String {
        if (n < 1 || text.isEmpty()) return ""
        return runBlocking {
            val text = textAfterSelection
            val length = breakIterators.measureUChars(text, n, subtypeManager.activeSubtype.primaryLocale)
            text.take(length)
        }
    }

    /**
     * Constructs a meta state integer flag which can be used for setting the `metaState` field when sending a KeyEvent
     * to the input connection. If this method is called without a meta modifier set to true, the default value `0` is
     * returned.
     *
     * @param ctrl Set to true to enable the CTRL meta modifier. Defaults to false.
     * @param alt Set to true to enable the ALT meta modifier. Defaults to false.
     * @param shift Set to true to enable the SHIFT meta modifier. Defaults to false.
     *
     * @return An integer containing all meta flags passed and formatted for use in a [KeyEvent].
     */
    fun meta(
        ctrl: Boolean = false,
        alt: Boolean = false,
        shift: Boolean = false,
    ): Int {
        var metaState = 0
        if (ctrl) {
            metaState = metaState or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        }
        if (alt) {
            metaState = metaState or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        }
        if (shift) {
            metaState = metaState or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        }
        return metaState
    }

    private fun InputConnection.sendDownKeyEvent(eventTime: Long, keyEventCode: Int, metaState: Int, repeat: Int = 0): Boolean {
        return this.sendKeyEvent(
            KeyEvent(
                eventTime,
                eventTime,
                KeyEvent.ACTION_DOWN,
                keyEventCode,
                repeat,
                metaState,
                KeyCharacterMap.VIRTUAL_KEYBOARD,
                0,
                KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE,
                InputDevice.SOURCE_KEYBOARD,
            )
        )
    }

    private fun InputConnection.sendUpKeyEvent(eventTime: Long, keyEventCode: Int, metaState: Int): Boolean {
        return this.sendKeyEvent(
            KeyEvent(
                eventTime,
                SystemClock.uptimeMillis(),
                KeyEvent.ACTION_UP,
                keyEventCode,
                0,
                metaState,
                KeyCharacterMap.VIRTUAL_KEYBOARD,
                0,
                KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE,
                InputDevice.SOURCE_KEYBOARD,
            )
        )
    }

    /**
     * Same as [InputMethodService.sendDownUpKeyEvents] but also allows to set meta state.
     *
     * @param keyEventCode The key code to send, use a key code defined in Android's [KeyEvent].
     * @param metaState Flags indicating which meta keys are currently pressed.
     * @param count How often the key is pressed while the meta keys passed are down. Must be greater than or equal to
     *  `1`, else this method will immediately return false.
     *
     * @return True on success, false if an error occurred or the input connection is invalid.
     */
    fun sendDownUpKeyEvent(keyEventCode: Int, metaState: Int = meta(), count: Int = 1): Boolean {
        if (count < 1) return false
        notifyKeyboardEdit()
        val ic = currentInputConnection() ?: return false
        ic.beginBatchEdit()
        val eventTime = SystemClock.uptimeMillis()
        if (metaState and KeyEvent.META_CTRL_ON != 0) {
            ic.sendDownKeyEvent(eventTime, KeyEvent.KEYCODE_CTRL_LEFT, 0)
        }
        if (metaState and KeyEvent.META_ALT_ON != 0) {
            ic.sendDownKeyEvent(eventTime, KeyEvent.KEYCODE_ALT_LEFT, 0)
        }
        if (metaState and KeyEvent.META_SHIFT_ON != 0) {
            ic.sendDownKeyEvent(eventTime, KeyEvent.KEYCODE_SHIFT_LEFT, 0)
        }
        for (n in 0 until count) {
            ic.sendDownKeyEvent(eventTime, keyEventCode, metaState, n)
        }
        ic.sendUpKeyEvent(eventTime, keyEventCode, metaState)
        if (metaState and KeyEvent.META_SHIFT_ON != 0) {
            ic.sendUpKeyEvent(eventTime, KeyEvent.KEYCODE_SHIFT_LEFT, 0)
        }
        if (metaState and KeyEvent.META_ALT_ON != 0) {
            ic.sendUpKeyEvent(eventTime, KeyEvent.KEYCODE_ALT_LEFT, 0)
        }
        if (metaState and KeyEvent.META_CTRL_ON != 0) {
            ic.sendUpKeyEvent(eventTime, KeyEvent.KEYCODE_CTRL_LEFT, 0)
        }
        ic.endBatchEdit()
        return true
    }

    private class ExpectedContentQueue {
        private val list = guardedByLock { mutableListOf<EditorContent>() }

        suspend fun popUntilOrNull(predicate: (EditorContent) -> Boolean): EditorContent? {
            return list.withLock { list ->
                while (list.isNotEmpty()) {
                    val item = list.removeAt(0)
                    if (predicate(item)) return@withLock item
                }
                return@withLock null
            }
        }

        suspend fun push(item: EditorContent) {
            list.withLock { list ->
                list.add(item)
            }
        }

        suspend fun peekNewestOrNull(): EditorContent? {
            return list.withLock { list ->
                list.lastOrNull()
            }
        }

        suspend fun clear() {
            list.withLock { list ->
                list.clear()
            }
        }
    }

    fun updateLastCommitPosition() = _lastCommitPosition.handleCommit(activeContent.selection)
    fun deleteMoveLastCommitPosition() = _lastCommitPosition.handleDelete(activeContent.selection)

    /**
     * Class for handling history of last commit position.
     */
    data class LastCommitPosition(var pos: Int = -1) {

        constructor(other: LastCommitPosition): this(other.pos)

        fun reset() {
            pos = -1
        }

        fun handleCommit(selection: EditorRange) {
            if (selection.isValid) {
                pos = max(selection.start, selection.end)
            } else {
                reset()
            }
        }

        fun handleUpdateSelection(selection: EditorRange) {
            val start = min(selection.start, selection.end)
            if (start < pos) {
                reset()
            }
        }

        fun handleDelete(selection: EditorRange) {
            val start = min(selection.start, selection.end)
            if (start < pos) {
                pos = start
            }
        }
    }
}
