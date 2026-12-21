/*
 * Copyright (C) 2021-2025 The FlorisBoard Contributors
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

package dev.patrickgold.florisboard.ime.keyboard

import android.content.Context
import android.view.KeyEvent
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.patrickgold.florisboard.FlorisImeService
import dev.patrickgold.florisboard.R
import dev.patrickgold.florisboard.app.FlorisPreferenceStore
import dev.patrickgold.florisboard.appContext
import dev.patrickgold.florisboard.dictationFixController
import dev.patrickgold.florisboard.clipboardManager
import dev.patrickgold.florisboard.editorInstance
import dev.patrickgold.florisboard.extensionManager
import dev.patrickgold.florisboard.ime.ImeUiMode
import dev.patrickgold.florisboard.ime.core.DisplayLanguageNamesIn
import dev.patrickgold.florisboard.ime.core.Subtype
import dev.patrickgold.florisboard.ime.core.SubtypePreset
import dev.patrickgold.florisboard.ime.editor.EditorContent
import dev.patrickgold.florisboard.ime.editor.FlorisEditorInfo
import dev.patrickgold.florisboard.ime.editor.ImeOptions
import dev.patrickgold.florisboard.ime.editor.InputAttributes
import dev.patrickgold.florisboard.ime.editor.OperationUnit
import dev.patrickgold.florisboard.ime.editor.PendingSeparatorSuggestionContent
import dev.patrickgold.florisboard.ime.input.CapitalizationBehavior
import dev.patrickgold.florisboard.ime.input.InputEventDispatcher
import dev.patrickgold.florisboard.ime.input.InputKeyEventReceiver
import dev.patrickgold.florisboard.ime.input.InputShiftState
import dev.patrickgold.florisboard.ime.media.emoji.Emoji
import dev.patrickgold.florisboard.ime.media.emoji.ConsumedKeyTracker
import dev.patrickgold.florisboard.ime.media.emoji.EmojiHistoryHelper
import dev.patrickgold.florisboard.ime.media.emoji.EmojiSearchHardwareKeyAction
import dev.patrickgold.florisboard.ime.media.emoji.EmojiSearchSession
import dev.patrickgold.florisboard.ime.nlp.AutocorrectRevertCandidate
import dev.patrickgold.florisboard.ime.nlp.ClipboardSuggestionCandidate
import dev.patrickgold.florisboard.ime.nlp.PunctuationRule
import dev.patrickgold.florisboard.ime.nlp.SuggestionCandidate
import dev.patrickgold.florisboard.ime.nlp.SuggestionProvider
import dev.patrickgold.florisboard.ime.nlp.TypingSpeedMetrics
import dev.patrickgold.florisboard.ime.nlp.WordRevisionRequest
import dev.patrickgold.florisboard.ime.nlp.WordRevisionTracker
import dev.patrickgold.florisboard.ime.nlp.WordSuggestionRequest
import dev.patrickgold.florisboard.ime.nlp.latin.KeyboardGeometrySource
import dev.patrickgold.florisboard.ime.nlp.latin.TapTrail
import dev.patrickgold.florisboard.ime.nlp.latin.engine.KeyGeometry
import dev.patrickgold.florisboard.ime.nlp.latin.engine.LatinTap
import dev.patrickgold.florisboard.ime.nlp.latin.engine.AutocorrectTriggerPolicy
import dev.patrickgold.florisboard.ime.popup.PopupMappingComponent
import dev.patrickgold.florisboard.ime.text.composing.Composer
import dev.patrickgold.florisboard.ime.text.gestures.SwipeAction
import dev.patrickgold.florisboard.ime.text.key.KeyCode
import dev.patrickgold.florisboard.ime.text.key.KeyType
import dev.patrickgold.florisboard.ime.text.key.UtilityKeyAction
import dev.patrickgold.florisboard.ime.text.keyboard.TextKeyData
import dev.patrickgold.florisboard.ime.text.keyboard.TextKeyboardCache
import dev.patrickgold.florisboard.lib.devtools.LogTopic
import dev.patrickgold.florisboard.lib.devtools.flogError
import dev.patrickgold.florisboard.lib.ext.ExtensionComponentName
import dev.patrickgold.florisboard.lib.titlecase
import dev.patrickgold.florisboard.lib.uppercase
import dev.patrickgold.florisboard.lib.util.InputMethodUtils
import dev.patrickgold.florisboard.nlpManager
import dev.patrickgold.florisboard.subtypeManager
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.florisboard.lib.android.AndroidKeyguardManager
import org.florisboard.lib.android.showLongToast
import org.florisboard.lib.android.showLongToastSync
import org.florisboard.lib.android.showShortToast
import org.florisboard.lib.android.showShortToastSync
import org.florisboard.lib.android.systemService
import org.florisboard.lib.kotlin.collectIn
import org.florisboard.lib.kotlin.collectLatestIn

private val DoubleSpacePeriodMatcher = """([^.!?‽\s]\s)""".toRegex()

class KeyboardManager(context: Context) : InputKeyEventReceiver {
    enum class CandidateCommitOrigin {
        MANUAL,
        AUTO_COMMIT,
    }

    private val prefs by FlorisPreferenceStore
    private val appContext by context.appContext()
    private val dictationFixController by appContext.dictationFixController()
    private val clipboardManager by context.clipboardManager()
    private val editorInstance by context.editorInstance()
    private val extensionManager by context.extensionManager()
    private val nlpManager by context.nlpManager()
    private val subtypeManager by context.subtypeManager()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    val layoutManager = LayoutManager(context)
    private val keyboardCache = TextKeyboardCache()
    private val autocorrectUndoTracker = AutocorrectUndoTracker()
    private val wordRevisionTracker = WordRevisionTracker()

    val resources = KeyboardManagerResources()
    val activeState = ObservableKeyboardState.new()
    var smartbarVisibleDynamicActionsCount by mutableIntStateOf(0)
    var isRewriteOptionsVisible by mutableStateOf(false)
    val emojiSearch = EmojiSearchSession()
    private val emojiSearchHardwareKeys = ConsumedKeyTracker()
    private var lastToastReference = WeakReference<Toast>(null)

    private val activeEvaluatorGuard = Mutex(locked = false)
    private var activeEvaluatorVersion = AtomicInteger(0)
    val activeEvaluator: StateFlow<ComputingEvaluator>
        field = MutableStateFlow<ComputingEvaluator>(DefaultComputingEvaluator)
    val activeSmartbarEvaluator: StateFlow<ComputingEvaluator>
        field = MutableStateFlow<ComputingEvaluator>(DefaultComputingEvaluator)
    val lastCharactersEvaluator: StateFlow<ComputingEvaluator>
        field = MutableStateFlow<ComputingEvaluator>(DefaultComputingEvaluator)

    val inputEventDispatcher = InputEventDispatcher.new(
        repeatableKeyCodes = intArrayOf(
            KeyCode.ARROW_DOWN,
            KeyCode.ARROW_LEFT,
            KeyCode.ARROW_RIGHT,
            KeyCode.ARROW_UP,
            KeyCode.DELETE,
            KeyCode.FORWARD_DELETE,
            KeyCode.UNDO,
            KeyCode.REDO,
        )
    ).also { it.keyEventReceiver = this }

    init {
        scope.launch(Dispatchers.Main.immediate) {
            resources.anyChangedVersion.collectIn(scope) {
                updateActiveEvaluators {
                    keyboardCache.clear()
                }
            }
            prefs.keyboard.numberRow.asFlow().collectLatestIn(scope) {
                updateActiveEvaluators {
                    keyboardCache.clear(KeyboardMode.CHARACTERS)
                }
            }
            prefs.keyboard.splitLayoutMode.asFlow().collectLatestIn(scope) {
                updateActiveEvaluators {
                    keyboardCache.clear()
                }
            }
            prefs.keyboard.hintedNumberRowEnabled.asFlow().collectLatestIn(scope) {
                updateActiveEvaluators()
            }
            prefs.keyboard.hintedSymbolsEnabled.asFlow().collectLatestIn(scope) {
                updateActiveEvaluators()
            }
            prefs.keyboard.utilityKeyEnabled.asFlow().collectLatestIn(scope) {
                updateActiveEvaluators()
            }
            prefs.keyboard.utilityKeyAction.asFlow().collectLatestIn(scope) {
                updateActiveEvaluators()
            }
            prefs.theme.iconStyle.asFlow().collectLatestIn(scope) {
                updateActiveEvaluators()
            }
            activeState.collectLatestIn(scope) {
                updateActiveEvaluators()
            }
            subtypeManager.subtypesFlow.collectLatestIn(scope) {
                updateActiveEvaluators()
            }
            subtypeManager.activeSubtypeFlow.collectLatestIn(scope) {
                reevaluateInputShiftState()
                updateActiveEvaluators()
                editorInstance.refreshComposing()
                resetSuggestions(editorInstance.activeContent)
            }
            clipboardManager.primaryClipFlow.collectLatestIn(scope) {
                updateActiveEvaluators()
            }
            editorInstance.activeContentFlow.collectIn(scope) { content ->
                resetSuggestions(content)
            }
            prefs.correction.highCertaintyAutocorrectEnabled.asFlow().collectLatestIn(scope) { isEnabled ->
                activeState.isAutocorrectEnabled = isEnabled
            }
            prefs.devtools.enabled.asFlow().collectLatestIn(scope) {
                reevaluateDebugFlags()
            }
            prefs.devtools.showDragAndDropHelpers.asFlow().collectLatestIn(scope) {
                reevaluateDebugFlags()
            }
        }
    }

    fun updateActiveEvaluators(action: () -> Unit = { }) = scope.launch {
        activeEvaluatorGuard.withLock {
            action()
            val editorInfo = editorInstance.activeInfo
            val state = activeState.snapshot()
            val subtype = subtypeManager.activeSubtype
            val mode = state.keyboardMode
            // We need to reset the snapshot input shift state for non-character layouts, because the shift mechanic
            // only makes sense for the character layouts.
            if (mode != KeyboardMode.CHARACTERS) {
                state.inputShiftState = InputShiftState.UNSHIFTED
            }
            val computedKeyboard = keyboardCache.getOrElseAsync(mode, subtype) {
                layoutManager.computeKeyboardAsync(
                    keyboardMode = mode,
                    subtype = subtype,
                ).await()
            }
            val computingEvaluator = ComputingEvaluatorImpl(
                version = activeEvaluatorVersion.getAndAdd(1),
                keyboard = computedKeyboard,
                editorInfo = editorInfo,
                state = state,
                subtype = subtype,
            )
            for (key in computedKeyboard.keys()) {
                key.compute(computingEvaluator)
                key.computeLabelsAndDrawables(computingEvaluator)
            }
            activeEvaluator.value = computingEvaluator
            activeSmartbarEvaluator.value = computingEvaluator.asSmartbarQuickActionsEvaluator()
            if (computedKeyboard.mode == KeyboardMode.CHARACTERS) {
                lastCharactersEvaluator.value = computingEvaluator
            }
        }
    }

    /**
     * Must be called when the system configuration changes (fold/unfold, rotation, screen size change), as cached
     * keyboard arrangements may depend on the available screen width (e.g. split layout space key duplication).
     */
    fun onConfigurationChanged() {
        updateActiveEvaluators {
            keyboardCache.clear()
        }
    }

    fun reevaluateInputShiftState() {
        if (activeState.inputShiftState != InputShiftState.CAPS_LOCK && !inputEventDispatcher.isPressed(KeyCode.SHIFT)) {
            // The emoji search query is not part of the app's text, so the app's capitalization does not apply
            val shift = !emojiSearch.isActive
                && prefs.correction.autoCapitalization.get()
                && subtypeManager.activeSubtype.primaryLocale.supportsCapitalization
                && editorInstance.activeCursorCapsMode != InputAttributes.CapsMode.NONE
            activeState.inputShiftState = when {
                shift -> InputShiftState.SHIFTED_AUTOMATIC
                else -> InputShiftState.UNSHIFTED
            }
        }
    }

    fun resetSuggestions(content: EditorContent) {
        if (!(activeState.isComposingEnabled || nlpManager.isSuggestionOn())) {
            nlpManager.clearSuggestions()
            return
        }
        val suggestionContent = PendingSeparatorSuggestionContent.forRefresh(
            content = content,
            hasPendingSeparator = editorInstance.phantomSpace.isActive,
        )
        nlpManager.suggest(subtypeManager.activeSubtype, suggestionContent)
    }

    /**
     * @return If the language switch should be shown.
     */
    fun shouldShowLanguageSwitch(): Boolean {
        return subtypeManager.subtypes.size > 1
    }

    fun executeSwipeAction(swipeAction: SwipeAction) {
        val keyData = when (swipeAction) {
            SwipeAction.CYCLE_TO_PREVIOUS_KEYBOARD_MODE -> when (activeState.keyboardMode) {
                KeyboardMode.CHARACTERS -> TextKeyData.VIEW_NUMERIC_ADVANCED
                KeyboardMode.NUMERIC_ADVANCED -> TextKeyData.VIEW_SYMBOLS2
                KeyboardMode.SYMBOLS2 -> TextKeyData.VIEW_SYMBOLS
                else -> TextKeyData.VIEW_CHARACTERS
            }
            SwipeAction.CYCLE_TO_NEXT_KEYBOARD_MODE -> when (activeState.keyboardMode) {
                KeyboardMode.CHARACTERS -> TextKeyData.VIEW_SYMBOLS
                KeyboardMode.SYMBOLS -> TextKeyData.VIEW_SYMBOLS2
                KeyboardMode.SYMBOLS2 -> TextKeyData.VIEW_NUMERIC_ADVANCED
                else -> TextKeyData.VIEW_CHARACTERS
            }
            SwipeAction.DELETE_WORD -> TextKeyData.DELETE_WORD
            SwipeAction.HIDE_KEYBOARD -> TextKeyData.IME_HIDE_UI
            SwipeAction.INSERT_SPACE -> TextKeyData.SPACE
            SwipeAction.MOVE_CURSOR_DOWN -> TextKeyData.ARROW_DOWN
            SwipeAction.MOVE_CURSOR_UP -> TextKeyData.ARROW_UP
            SwipeAction.MOVE_CURSOR_LEFT -> TextKeyData.ARROW_LEFT
            SwipeAction.MOVE_CURSOR_RIGHT -> TextKeyData.ARROW_RIGHT
            SwipeAction.MOVE_CURSOR_START_OF_LINE -> TextKeyData.MOVE_START_OF_LINE
            SwipeAction.MOVE_CURSOR_END_OF_LINE -> TextKeyData.MOVE_END_OF_LINE
            SwipeAction.MOVE_CURSOR_START_OF_PAGE -> TextKeyData.MOVE_START_OF_PAGE
            SwipeAction.MOVE_CURSOR_END_OF_PAGE -> TextKeyData.MOVE_END_OF_PAGE
            SwipeAction.SHIFT -> TextKeyData.SHIFT
            SwipeAction.REDO -> TextKeyData.REDO
            SwipeAction.UNDO -> TextKeyData.UNDO
            SwipeAction.SHOW_INPUT_METHOD_PICKER -> TextKeyData.SYSTEM_INPUT_METHOD_PICKER
            SwipeAction.SHOW_SUBTYPE_PICKER -> TextKeyData.SHOW_SUBTYPE_PICKER
            SwipeAction.SWITCH_TO_CLIPBOARD_CONTEXT -> TextKeyData.IME_UI_MODE_CLIPBOARD
            SwipeAction.SWITCH_TO_MEDIA_CONTEXT -> TextKeyData.IME_UI_MODE_MEDIA
            SwipeAction.SWITCH_TO_PREV_SUBTYPE -> TextKeyData.IME_PREV_SUBTYPE
            SwipeAction.SWITCH_TO_NEXT_SUBTYPE -> TextKeyData.IME_NEXT_SUBTYPE
            SwipeAction.SWITCH_TO_PREV_KEYBOARD -> TextKeyData.SYSTEM_PREV_INPUT_METHOD
            SwipeAction.TOGGLE_SMARTBAR_VISIBILITY -> TextKeyData.TOGGLE_SMARTBAR_VISIBILITY
            else -> null
        }
        if (keyData != null) {
            inputEventDispatcher.sendDownUp(keyData)
        }
    }

    fun commitCandidate(
        candidate: SuggestionCandidate,
        origin: CandidateCommitOrigin = CandidateCommitOrigin.MANUAL,
    ) {
        if (candidate is AutocorrectRevertCandidate) {
            handleUndoLastAutocorrect()
            return
        }
        val candidateIndex = nlpManager.activeCandidates.indexOf(candidate).takeIf { it >= 0 }
        TapTrail.clear()
        TypingSpeedMetrics.recordSuggestionAccepted(candidateIndex)
        TypingSpeedMetrics.recordWordCommittedBySuggestion()
        var autocorrectedFrom: String? = null
        if (origin == CandidateCommitOrigin.AUTO_COMMIT && candidate.isEligibleForAutoCommit) {
            TypingSpeedMetrics.recordAutoCorrectApplied()
            val content = editorInstance.activeContent
            val originalToken = content.composingText.ifBlank { content.currentWordText }
            val wordStart = when {
                content.composing.isValid -> content.composing.start
                content.currentWord.isValid -> content.currentWord.start
                else -> null
            }
            autocorrectUndoTracker.trackAutoCorrect(
                originalToken = originalToken,
                correctedCandidate = candidate,
                correctedEnd = wordStart?.plus(candidate.text.length),
                subtype = subtypeManager.activeSubtype,
            )
            autocorrectedFrom = originalToken
        } else {
            autocorrectUndoTracker.clearPending()
            // A tapped suggestion is not typed letter by letter: it is never revised and ends the revision chain.
            forgetWordRevision()
        }
        if (origin != CandidateCommitOrigin.AUTO_COMMIT) {
            scope.launch {
                candidate.sourceProvider?.notifySuggestionAccepted(subtypeManager.activeSubtype, candidate)
            }
        }
        when (candidate) {
            is ClipboardSuggestionCandidate -> editorInstance.commitClipboardItem(candidate.clipboardItem)
            else -> editorInstance.commitCompletion(candidate, autocorrectedFrom)
        }
    }

    /** The voice-only bar has no room for panels or sheets, so none may stay open behind or over it. */
    fun closePanelsForVoiceBar() {
        isRewriteOptionsVisible = false
        activeState.batchEdit {
            it.isActionsOverflowVisible = false
            it.isActionsEditorVisible = false
            it.isSubtypeSelectionVisible = false
        }
        dictationFixController.interrupt()
    }

    /**
     * Opens the rewrite panel from the voice-only bar. The full keyboard window shows the panel, and the bar
     * returns when the panel closes (see `ImeWindowController.isRewritePanelOpen`).
     */
    fun openRewriteFromVoiceBar() {
        activeState.batchEdit {
            // The panel lives in the text layout, so emoji or clipboard must not hide it.
            it.imeUiMode = ImeUiMode.TEXT
            it.isActionsOverflowVisible = false
        }
        dictationFixController.interrupt()
        isRewriteOptionsVisible = true
    }

    /**
     * Opens emoji search: the letter keyboard comes back, but typed characters go to the search query instead of the
     * app until [closeEmojiSearch].
     */
    fun startEmojiSearch() {
        isRewriteOptionsVisible = false
        dictationFixController.interrupt()
        emojiSearch.start()
        activeState.batchEdit {
            it.isActionsOverflowVisible = false
            it.keyboardMode = KeyboardMode.CHARACTERS
            // Caps lock stays on, as it does on the way through the emoji palette
            if (it.inputShiftState != InputShiftState.CAPS_LOCK) it.inputShiftState = InputShiftState.UNSHIFTED
            it.imeUiMode = ImeUiMode.TEXT
        }
    }

    /** Closes emoji search and returns to the emoji palette. */
    fun closeEmojiSearch() {
        emojiSearch.stop()
        reevaluateInputShiftState()
        activeState.imeUiMode = ImeUiMode.MEDIA
    }

    /** Inserts an emoji picked from the search results into the app, as a tap in the emoji palette would. */
    fun commitEmojiFromSearch(emoji: Emoji) {
        autocorrectUndoTracker.clearPending()
        nlpManager.autoCommitCandidateFor(editorInstance.activeContent)?.let {
            commitCandidate(it, origin = CandidateCommitOrigin.AUTO_COMMIT)
        }
        TypingSpeedMetrics.recordTextInput(emoji.value)
        editorInstance.commitText(emoji.value)
        scope.launch { EmojiHistoryHelper.markEmojiUsed(prefs, emoji) }
    }

    /**
     * Applies a key to the emoji search query while the search is open and returns true if the key was used. Shift,
     * the symbol layouts and layout switches work as usual. Any other key that is not text, such as hide keyboard or
     * voice input, closes the search and then does its normal job.
     */
    private fun handleEmojiSearchKey(data: KeyData): Boolean {
        when (data.code) {
            KeyCode.DELETE -> emojiSearch.deleteBackward()
            KeyCode.DELETE_WORD -> emojiSearch.deleteWordBackward()
            KeyCode.FORWARD_DELETE, KeyCode.FORWARD_DELETE_WORD -> Unit
            KeyCode.SPACE, KeyCode.CJK_SPACE -> emojiSearch.type(" ")
            KeyCode.ENTER -> emojiSearch.topResult?.let { commitEmojiFromSearch(it) }
            KeyCode.SHIFT,
            KeyCode.CAPS_LOCK,
            KeyCode.VIEW_CHARACTERS,
            KeyCode.VIEW_NUMERIC,
            KeyCode.VIEW_NUMERIC_ADVANCED,
            KeyCode.VIEW_PHONE,
            KeyCode.VIEW_PHONE2,
            KeyCode.VIEW_SYMBOLS,
            KeyCode.VIEW_SYMBOLS2,
            KeyCode.LANGUAGE_SWITCH,
            KeyCode.IME_PREV_SUBTYPE,
            KeyCode.IME_NEXT_SUBTYPE,
            KeyCode.CHAR_WIDTH_SWITCHER,
            KeyCode.CHAR_WIDTH_FULL,
            KeyCode.CHAR_WIDTH_HALF,
            KeyCode.KANA_SWITCHER,
            KeyCode.KANA_HIRA,
            KeyCode.KANA_KATA,
            KeyCode.KANA_HALF_KATA -> return false
            else -> when (data.type) {
                KeyType.CHARACTER, KeyType.NUMERIC -> {
                    emojiSearch.type(data.asString(isForDisplay = false))
                    if (activeState.inputShiftState != InputShiftState.CAPS_LOCK &&
                        !inputEventDispatcher.isPressed(KeyCode.SHIFT)
                    ) {
                        activeState.inputShiftState = InputShiftState.UNSHIFTED
                    }
                }
                else -> {
                    emojiSearch.stop()
                    reevaluateInputShiftState()
                    return false
                }
            }
        }
        return true
    }

    fun commitGesture(word: String) {
        // A glide word classified after emoji search opened must not land in the app
        if (emojiSearch.isActive) return
        forgetWordRevision()
        editorInstance.commitGesture(fixCase(word))
    }

    /**
     * Ends the right-context revision chain: the last typed word is forgotten, a running revision request is dropped
     * and backspace no longer undoes the last revision. Called on every edit other than typing letters and space.
     */
    private fun forgetWordRevision() {
        wordRevisionTracker.clear()
        autocorrectUndoTracker.clearRevision()
        nlpManager.cancelWordRevision()
    }

    /** A word typed before space: its letters, taps (null unless typed letter by letter) and key geometry. */
    private class TypedWord(val typed: String, val taps: List<LatinTap>?, val geometry: KeyGeometry?)

    /** The word before the cursor as the user typed it, with its taps if it was typed letter by letter. */
    private fun typedWordBeforeCursor(): TypedWord? {
        val typed = WordSuggestionRequest.inputOf(editorInstance.activeContent)
        if (typed.isEmpty()) return null
        return TypedWord(typed, TapTrail.tapsFor(typed), KeyboardGeometrySource.current())
    }

    /**
     * After the space key ended [word] (typed letters and taps, captured before autocorrect) and committed it as
     * [autocorrected] or as typed: records it and, when the word before it qualifies ([WordRevisionTracker]), asks the
     * provider to revise that word in the background. Autocorrect must be on and the field must compose; the provider
     * applies the field rules and the n-gram scorer's restriction to words that are not valid or were autocorrected.
     */
    private fun onWordEndedWithSpace(word: TypedWord?, autocorrected: SuggestionCandidate?) {
        if (word == null || !activeState.isComposingEnabled || !prefs.correction.highCertaintyAutocorrectEnabled.get()) {
            wordRevisionTracker.clear()
            return
        }
        val committed = autocorrected?.text?.toString() ?: word.typed
        val request = wordRevisionTracker.onWordEndedWithSpace(
            sessionId = editorInstance.activeInputSessionId,
            typed = word.typed,
            committed = committed,
            taps = word.taps,
            geometry = word.geometry,
            content = editorInstance.activeContent,
        ) ?: return
        if (!(activeState.isComposingEnabled || nlpManager.isSuggestionOn())) return
        val subtype = subtypeManager.activeSubtype
        nlpManager.requestWordRevision(subtype, request) { revision ->
            applyWordRevision(request, revision, subtype)
        }
    }

    /**
     * Replaces the previous word of [request] with [revision] if the editor is still exactly as the request saw it
     * (same session, cursor and text; see [WordRevisionRequest.matches]). The cursor stays at the end; backspace or
     * undo right afterwards restores the previous word ([AutocorrectUndoTracker]).
     */
    private fun applyWordRevision(request: WordRevisionRequest, revision: SuggestionCandidate, subtype: Subtype) {
        if (editorInstance.activeInputSessionId != request.sessionId) return
        if (!request.matches(editorInstance.activeContent)) return
        val text = revision.text.toString()
        if (text.isEmpty() || text == request.committed) return
        val end = request.wordStart + request.committed.length
        if (!editorInstance.replaceTextBeforeCursor(request.wordStart, end, text)) return
        val delta = text.length - request.committed.length
        wordRevisionTracker.onRevisionApplied(request, text)
        autocorrectUndoTracker.shiftPendingAutocorrect(delta)
        autocorrectUndoTracker.trackRevision(
            originalToken = request.committed,
            revisedCandidate = revision,
            suffix = request.suffix,
            cursor = request.cursor + delta,
            subtype = subtype,
        )
        // The next-word row was computed with the old word as context. A replacement of the same length does not move
        // the cursor, so the editor reports no update that would refresh it.
        resetSuggestions(editorInstance.activeContent)
    }

    /**
     * Changes a word to the current case.
     * eg if [KeyboardState.isUppercase] is true, abc -> ABC
     *    if [caps]     is true, abc -> Abc
     *    otherwise            , abc -> abc
     */
    fun fixCase(word: String): String {
        return when(activeState.inputShiftState) {
            InputShiftState.CAPS_LOCK -> {
                word.uppercase(subtypeManager.activeSubtype.primaryLocale)
            }
            InputShiftState.SHIFTED_MANUAL, InputShiftState.SHIFTED_AUTOMATIC -> {
                word.titlecase(subtypeManager.activeSubtype.primaryLocale)
            }
            else -> word
        }
    }

    /**
     * Handles [KeyCode] arrow and move events, behaves differently depending on text selection.
     */
    fun handleArrow(code: Int, count: Int = 1) = editorInstance.apply {
        forgetWordRevision()
        val isShiftPressed = activeState.isManualSelectionMode || inputEventDispatcher.isPressed(KeyCode.SHIFT)
        val content = activeContent
        val selection = content.selection
        when (code) {
            KeyCode.ARROW_LEFT -> {
                if (!selection.isSelectionMode && activeState.isManualSelectionMode) {
                    activeState.isManualSelectionModeStart = true
                    activeState.isManualSelectionModeEnd = false
                }
                sendDownUpKeyEvent(KeyEvent.KEYCODE_DPAD_LEFT, meta(shift = isShiftPressed), count)
            }
            KeyCode.ARROW_RIGHT -> {
                if (!selection.isSelectionMode && activeState.isManualSelectionMode) {
                    activeState.isManualSelectionModeStart = false
                    activeState.isManualSelectionModeEnd = true
                }
                sendDownUpKeyEvent(KeyEvent.KEYCODE_DPAD_RIGHT, meta(shift = isShiftPressed), count)
            }
            KeyCode.ARROW_UP -> {
                if (!selection.isSelectionMode && activeState.isManualSelectionMode) {
                    activeState.isManualSelectionModeStart = true
                    activeState.isManualSelectionModeEnd = false
                }
                sendDownUpKeyEvent(KeyEvent.KEYCODE_DPAD_UP, meta(shift = isShiftPressed), count)
            }
            KeyCode.ARROW_DOWN -> {
                if (!selection.isSelectionMode && activeState.isManualSelectionMode) {
                    activeState.isManualSelectionModeStart = false
                    activeState.isManualSelectionModeEnd = true
                }
                sendDownUpKeyEvent(KeyEvent.KEYCODE_DPAD_DOWN, meta(shift = isShiftPressed), count)
            }
            KeyCode.MOVE_START_OF_PAGE -> {
                if (!selection.isSelectionMode && activeState.isManualSelectionMode) {
                    activeState.isManualSelectionModeStart = true
                    activeState.isManualSelectionModeEnd = false
                }
                sendDownUpKeyEvent(KeyEvent.KEYCODE_DPAD_UP, meta(alt = true, shift = isShiftPressed), count)
            }
            KeyCode.MOVE_END_OF_PAGE -> {
                if (!selection.isSelectionMode && activeState.isManualSelectionMode) {
                    activeState.isManualSelectionModeStart = false
                    activeState.isManualSelectionModeEnd = true
                }
                sendDownUpKeyEvent(KeyEvent.KEYCODE_DPAD_DOWN, meta(alt = true, shift = isShiftPressed), count)
            }
            KeyCode.MOVE_START_OF_LINE -> {
                if (!selection.isSelectionMode && activeState.isManualSelectionMode) {
                    activeState.isManualSelectionModeStart = true
                    activeState.isManualSelectionModeEnd = false
                }
                sendDownUpKeyEvent(KeyEvent.KEYCODE_DPAD_LEFT, meta(alt = true, shift = isShiftPressed), count)
            }
            KeyCode.MOVE_END_OF_LINE -> {
                if (!selection.isSelectionMode && activeState.isManualSelectionMode) {
                    activeState.isManualSelectionModeStart = false
                    activeState.isManualSelectionModeEnd = true
                }
                sendDownUpKeyEvent(KeyEvent.KEYCODE_DPAD_RIGHT, meta(alt = true, shift = isShiftPressed), count)
            }
        }
    }

    /**
     * Handles a [KeyCode.CLIPBOARD_SELECT] event.
     */
    private fun handleClipboardSelect() {
        val activeSelection = editorInstance.activeContent.selection
        activeState.isManualSelectionMode = if (activeSelection.isSelectionMode) {
            if (activeState.isManualSelectionMode && activeState.isManualSelectionModeStart) {
                editorInstance.setSelection(activeSelection.start, activeSelection.start)
            } else {
                editorInstance.setSelection(activeSelection.end, activeSelection.end)
            }
            false
        } else {
            !activeState.isManualSelectionMode
        }
    }

    private fun revertPreviouslyAcceptedCandidate() {
        editorInstance.phantomSpace.candidateForRevert?.let { candidateForRevert ->
            val originalToken = autocorrectUndoTracker.originalTokenForCandidate(candidateForRevert)
            val subtype = autocorrectUndoTracker.subtypeForCandidate(candidateForRevert) ?: subtypeManager.activeSubtype
            if (candidateForRevert.isEligibleForAutoCommit) {
                TypingSpeedMetrics.recordAutoCorrectUndone()
            }
            candidateForRevert.sourceProvider?.let { sourceProvider ->
                notifyReverted(sourceProvider, candidateForRevert, originalToken, subtype)
            }
            autocorrectUndoTracker.clearIfCandidateMatches(candidateForRevert)
        }
    }

    /**
     * Tells [sourceProvider] in the background that [candidate], made on [subtype], was undone. Until it has stored
     * [originalToken] as a word to leave alone, a space pressed right away must not redo the autocorrection, so the
     * word is kept as typed for that long.
     */
    private fun notifyReverted(
        sourceProvider: SuggestionProvider,
        candidate: SuggestionCandidate,
        originalToken: String?,
        subtype: Subtype,
    ) {
        val guard = originalToken?.takeIf { candidate.isEligibleForAutoCommit }
            ?.let { nlpManager.noteAutocorrectReverted(it, subtype) }
        scope.launch {
            try {
                sourceProvider.notifySuggestionReverted(
                    subtype = subtype,
                    candidate = candidate,
                    originalToken = originalToken,
                )
            } finally {
                guard?.let { nlpManager.clearAutocorrectReverted(it) }
            }
        }
    }

    /** Forgets the last autocorrection, for example when another text field gets focus. */
    fun clearAutocorrectUndo() = autocorrectUndoTracker.clearPending()

    /** The typed word to offer in the suggestion strip while the last autocorrection can still be undone. */
    fun autocorrectRevertCandidate(): AutocorrectRevertCandidate? {
        val replacement = autocorrectUndoTracker.findUndoReplacement(editorInstance.activeContent) ?: return null
        if (!replacement.candidate.isEligibleForAutoCommit) return null
        return AutocorrectRevertCandidate(replacement.originalToken)
    }

    private fun handleUndoLastAutocorrect(): Boolean {
        val undoReplacement = autocorrectUndoTracker.findUndoReplacement(editorInstance.activeContent) ?: return false
        return restoreTrackedAutocorrect(undoReplacement, keepSeparator = true)
    }

    private fun handleBackspaceAutocorrectRestore(unit: OperationUnit): Boolean {
        if (unit != OperationUnit.CHARACTERS) return false
        val restoreReplacement = autocorrectUndoTracker.findBackspaceRestoreReplacement(editorInstance.activeContent) ?: return false
        return restoreTrackedAutocorrect(restoreReplacement, keepSeparator = false)
    }

    /**
     * Puts the typed word back in place of the correction. Backspace ([keepSeparator] false) also takes the space
     * typed after the word, so the cursor ends right after the restored word; undo and the revert chip keep the
     * space and put the cursor back where it was.
     */
    private fun restoreTrackedAutocorrect(replacement: AutocorrectUndoReplacement, keepSeparator: Boolean): Boolean {
        if (replacement.isRevision) return restoreRevisedWord(replacement)
        val content = editorInstance.activeContent
        val cursor = content.selection.end
        // The tracker only allows undo within one separator of the word, so this is the space (or nothing).
        val separator = if (cursor > replacement.range.end) {
            content.textBeforeSelection.takeLast(cursor - replacement.range.end)
        } else {
            ""
        }
        val restored = if (keepSeparator) replacement.originalToken + separator else replacement.originalToken
        if (!editorInstance.setSelection(replacement.range.start, maxOf(replacement.range.end, cursor))) return false
        if (!editorInstance.commitText(restored)) return false
        autocorrectUndoTracker.clearPending()
        if (replacement.candidate.isEligibleForAutoCommit) {
            TypingSpeedMetrics.recordAutoCorrectUndone()
        }
        replacement.candidate.sourceProvider?.let { sourceProvider ->
            val subtype = replacement.subtype ?: subtypeManager.activeSubtype
            notifyReverted(sourceProvider, replacement.candidate, replacement.originalToken, subtype)
        }
        return true
    }

    /**
     * Puts the previous word back as it was before a right-context revision, keeping the cursor at the end. Reported
     * like a reverted autocorrection: the restored word is kept as typed from now on (never-correct list).
     */
    private fun restoreRevisedWord(replacement: AutocorrectUndoReplacement): Boolean {
        val range = replacement.range
        if (!editorInstance.replaceTextBeforeCursor(range.start, range.end, replacement.originalToken)) return false
        val delta = replacement.originalToken.length - (range.end - range.start)
        autocorrectUndoTracker.clearRevision()
        autocorrectUndoTracker.shiftPendingAutocorrect(delta)
        wordRevisionTracker.clear()
        replacement.candidate.sourceProvider?.let { sourceProvider ->
            val subtype = replacement.subtype ?: subtypeManager.activeSubtype
            notifyReverted(sourceProvider, replacement.candidate, replacement.originalToken, subtype)
        }
        resetSuggestions(editorInstance.activeContent)
        return true
    }

    /**
     * Handles a [KeyCode.DELETE] event. Right after an autocorrection or a right-context revision, the first backspace
     * restores what was there before (see [AutocorrectUndoTracker]); otherwise it deletes.
     */
    private fun handleBackwardDelete(unit: OperationUnit) {
        if (inputEventDispatcher.isPressed(KeyCode.SHIFT)) {
            return handleForwardDelete(unit)
        }
        activeState.batchEdit {
            it.isManualSelectionMode = false
            it.isManualSelectionModeStart = false
            it.isManualSelectionModeEnd = false
        }
        nlpManager.cancelWordRevision()
        if (handleBackspaceAutocorrectRestore(unit)) {
            return
        }
        forgetWordRevision()
        val contentBeforeDelete = editorInstance.activeContent
        revertPreviouslyAcceptedCandidate()
        editorInstance.deleteBackwards(unit)
        if (unit == OperationUnit.CHARACTERS && !contentBeforeDelete.selection.isSelectionMode) {
            val deletedChar = contentBeforeDelete.textBeforeSelection.lastOrNull()
            if (deletedChar != null) TapTrail.removeLastIfMatches(deletedChar) else TapTrail.clear()
        } else {
            TapTrail.clear()
        }
    }

    /**
     * Handles a [KeyCode.FORWARD_DELETE] event.
     */
    private fun handleForwardDelete(unit: OperationUnit) {
        forgetWordRevision()
        activeState.batchEdit {
            it.isManualSelectionMode = false
            it.isManualSelectionModeStart = false
            it.isManualSelectionModeEnd = false
        }
        revertPreviouslyAcceptedCandidate()
        editorInstance.deleteForwards(unit)
    }

    /**
     * Handles a [KeyCode.ENTER] event.
     */
    private fun handleEnter() {
        TapTrail.clear()
        forgetWordRevision()
        val info = editorInstance.activeInfo
        val isShiftPressed = inputEventDispatcher.isPressed(KeyCode.SHIFT)
        if (editorInstance.tryPerformEnterCommitRaw()) {
            return
        }
        if (info.imeOptions.flagNoEnterAction || info.inputAttributes.flagTextMultiLine && isShiftPressed) {
            editorInstance.performEnter()
        } else {
            when (val action = info.imeOptions.action) {
                ImeOptions.Action.DONE,
                ImeOptions.Action.GO,
                ImeOptions.Action.NEXT,
                ImeOptions.Action.PREVIOUS,
                ImeOptions.Action.SEARCH,
                ImeOptions.Action.SEND -> {
                    editorInstance.performEnterAction(action)
                }
                else -> editorInstance.performEnter()
            }
        }
    }

    /**
     * Handles a [KeyCode.LANGUAGE_SWITCH] event. Also handles if the language switch should cycle
     * FlorisBoard internal or system-wide.
     */
    private fun handleLanguageSwitch() {
        when (prefs.keyboard.utilityKeyAction.get()) {
            UtilityKeyAction.DYNAMIC_SWITCH_LANGUAGE_EMOJIS,
            UtilityKeyAction.SWITCH_LANGUAGE -> subtypeManager.switchToNextSubtype()
            else -> FlorisImeService.switchToNextInputMethod()
        }
    }

    /**
     * Handles a [KeyCode.SHIFT] down event.
     */
    private fun handleShiftDown(data: KeyData) {
        val prefs = prefs.keyboard.capitalizationBehavior
        when (prefs.get()) {
            CapitalizationBehavior.CAPSLOCK_BY_DOUBLE_TAP -> {
                if (inputEventDispatcher.isConsecutiveDown(data)) {
                    activeState.inputShiftState = InputShiftState.CAPS_LOCK
                } else {
                    if (activeState.inputShiftState == InputShiftState.UNSHIFTED) {
                        activeState.inputShiftState = InputShiftState.SHIFTED_MANUAL
                    } else {
                        activeState.inputShiftState = InputShiftState.UNSHIFTED
                    }
                }
            }
            CapitalizationBehavior.CAPSLOCK_BY_CYCLE -> {
                activeState.inputShiftState = when (activeState.inputShiftState) {
                    InputShiftState.UNSHIFTED -> InputShiftState.SHIFTED_MANUAL
                    InputShiftState.SHIFTED_MANUAL -> InputShiftState.CAPS_LOCK
                    InputShiftState.SHIFTED_AUTOMATIC -> InputShiftState.UNSHIFTED
                    InputShiftState.CAPS_LOCK -> InputShiftState.UNSHIFTED
                }
            }
        }
    }

    /**
     * Handles a [KeyCode.SHIFT] up event.
     */
    private fun handleShiftUp(data: KeyData) {
        if (activeState.inputShiftState != InputShiftState.CAPS_LOCK && !inputEventDispatcher.isAnyPressed() &&
            !inputEventDispatcher.isUninterruptedEventSequence(data)) {
            activeState.inputShiftState = InputShiftState.UNSHIFTED
        }
    }

    /**
     * Handles a [KeyCode.CAPS_LOCK] event.
     */
    private fun handleCapsLock() {
        activeState.inputShiftState = InputShiftState.CAPS_LOCK
    }

    /**
     * Handles a [KeyCode.SHIFT] cancel event.
     */
    private fun handleShiftCancel() {
        activeState.inputShiftState = InputShiftState.UNSHIFTED
    }

    /**
     * Handles a hardware [KeyEvent.KEYCODE_SPACE] event. Same as [handleSpace],
     * but skips handling changing to characters keyboard and double space periods.
     */
    fun handleHardwareKeyboardSpace() {
        forgetWordRevision()
        val candidate = nlpManager.autoCommitCandidateFor(editorInstance.activeContent)
        candidate?.let { commitCandidate(it, origin = CandidateCommitOrigin.AUTO_COMMIT) }
        TapTrail.clear()
        TypingSpeedMetrics.recordTextInput(KeyCode.SPACE.toChar().toString())
        // Skip handling changing to characters keyboard and double space periods
        // TODO: this is whether we commit space after selecting candidate. Should be determined by SuggestionProvider
        if (!subtypeManager.activeSubtype.primaryLocale.supportsAutoSpace &&
                candidate != null) { /* Do nothing */ } else {
            editorInstance.commitText(KeyCode.SPACE.toChar().toString())
        }
    }

    /**
     * Handles a [KeyCode.SPACE] event. Also handles the auto-correction of two space taps if
     * enabled by the user.
     */
    private fun handleSpace(data: KeyData) {
        // The undo window of the last revision ends with the next word; capture the word before autocorrect clears
        // its taps.
        autocorrectUndoTracker.clearRevision()
        val typedWord = typedWordBeforeCursor()
        val candidate = nlpManager.autoCommitCandidateFor(editorInstance.activeContent)
        candidate?.let { commitCandidate(it, origin = CandidateCommitOrigin.AUTO_COMMIT) }
        TapTrail.clear()
        TypingSpeedMetrics.recordTextInput(KeyCode.SPACE.toChar().toString())
        if (prefs.keyboard.spaceBarSwitchesToCharacters.get()) {
            when (activeState.keyboardMode) {
                KeyboardMode.NUMERIC_ADVANCED,
                KeyboardMode.SYMBOLS,
                KeyboardMode.SYMBOLS2 -> {
                    activeState.keyboardMode = KeyboardMode.CHARACTERS
                }
                else -> { /* Do nothing */ }
            }
        }
        if (prefs.correction.doubleSpacePeriod.get()) {
            if (inputEventDispatcher.isConsecutiveUp(data)) {
                val text = editorInstance.run { activeContent.getTextBeforeCursor(2) }
                if (text.length == 2 && DoubleSpacePeriodMatcher.matches(text)) {
                    forgetWordRevision()
                    editorInstance.deleteBackwards(OperationUnit.CHARACTERS)
                    editorInstance.commitText(". ")
                    return
                }
            }
        }
        // TODO: this is whether we commit space after selecting candidate. Should be determined by SuggestionProvider
        if (!subtypeManager.activeSubtype.primaryLocale.supportsAutoSpace &&
                candidate != null) { /* Do nothing */ } else {
            editorInstance.commitText(KeyCode.SPACE.toChar().toString())
        }
        onWordEndedWithSpace(typedWord, candidate)
    }

    /**
     * Handles a [KeyCode.TOGGLE_INCOGNITO_MODE] event.
     */
    private suspend fun handleToggleIncognitoMode() {
        prefs.suggestion.forceIncognitoModeFromDynamic.set(!prefs.suggestion.forceIncognitoModeFromDynamic.get())
        val newState = !activeState.isIncognitoMode
        activeState.isIncognitoMode = newState
        lastToastReference.get()?.cancel()
        lastToastReference = WeakReference(
            if (newState) {
                appContext.showLongToast(
                    R.string.incognito_mode__toast_after_enabled,
                    "app_name" to appContext.getString(R.string.floris_app_name),
                )
            } else {
                appContext.showLongToast(
                    R.string.incognito_mode__toast_after_disabled,
                    "app_name" to appContext.getString(R.string.floris_app_name),
                )
            }
        )
    }

    /**
     * Handles a [KeyCode.TOGGLE_AUTOCORRECT] event.
     */
    private suspend fun handleToggleAutocorrect() {
        val isEnabled = !prefs.correction.highCertaintyAutocorrectEnabled.get()
        prefs.correction.highCertaintyAutocorrectEnabled.set(isEnabled)
        activeState.isAutocorrectEnabled = isEnabled
        lastToastReference.get()?.cancel()
        lastToastReference = WeakReference(
            appContext.showShortToast(
                if (isEnabled) R.string.autocorrect__toast_after_enabled else R.string.autocorrect__toast_after_disabled
            )
        )
    }

    /**
     * Handles a [KeyCode.KANA_SWITCHER] event
     */
    private fun handleKanaSwitch() {
        activeState.batchEdit {
            it.isKanaKata = !it.isKanaKata
            it.isCharHalfWidth = false
        }
    }

    /**
     * Handles a [KeyCode.KANA_HIRA] event
     */
    private fun handleKanaHira() {
        activeState.batchEdit {
            it.isKanaKata = false
            it.isCharHalfWidth = false
        }
    }

    /**
     * Handles a [KeyCode.KANA_KATA] event
     */
    private fun handleKanaKata() {
        activeState.batchEdit {
            it.isKanaKata = true
            it.isCharHalfWidth = false
        }
    }

    /**
     * Handles a [KeyCode.KANA_HALF_KATA] event
     */
    private fun handleKanaHalfKata() {
        activeState.batchEdit {
            it.isKanaKata = true
            it.isCharHalfWidth = true
        }
    }

    /**
     * Handles a [KeyCode.CHAR_WIDTH_SWITCHER] event
     */
    private fun handleCharWidthSwitch() {
        activeState.isCharHalfWidth = !activeState.isCharHalfWidth
    }

    /**
     * Handles a [KeyCode.CHAR_WIDTH_SWITCHER] event
     */
    private fun handleCharWidthFull() {
        activeState.isCharHalfWidth = false
    }

    /**
     * Handles a [KeyCode.CHAR_WIDTH_SWITCHER] event
     */
    private fun handleCharWidthHalf() {
        activeState.isCharHalfWidth = true
    }

    override fun onInputKeyDown(data: KeyData) {
        val windowController = FlorisImeService.windowControllerOrNull()
        windowController?.editor?.disableIfNoGestureInProgress()
        if (editsOrMovesCursor(data)) editorInstance.notifyKeyboardEdit()
        when (data.code) {
            KeyCode.ARROW_DOWN,
            KeyCode.ARROW_LEFT,
            KeyCode.ARROW_RIGHT,
            KeyCode.ARROW_UP,
            KeyCode.MOVE_START_OF_PAGE,
            KeyCode.MOVE_END_OF_PAGE,
            KeyCode.MOVE_START_OF_LINE,
            KeyCode.MOVE_END_OF_LINE -> {
                editorInstance.massSelection.begin()
            }
            KeyCode.SHIFT -> handleShiftDown(data)
        }
    }

    /** Special keys that change the text or move the cursor, as opposed to switching layouts, modes or shift. */
    private val editingKeyCodes = setOf(
        KeyCode.DELETE, KeyCode.DELETE_WORD, KeyCode.FORWARD_DELETE, KeyCode.FORWARD_DELETE_WORD,
        KeyCode.CLIPBOARD_CUT, KeyCode.CLIPBOARD_PASTE, KeyCode.CLIPBOARD_SELECT, KeyCode.CLIPBOARD_SELECT_ALL,
        KeyCode.UNDO, KeyCode.REDO,
        KeyCode.ARROW_DOWN, KeyCode.ARROW_LEFT, KeyCode.ARROW_RIGHT, KeyCode.ARROW_UP,
        KeyCode.MOVE_START_OF_PAGE, KeyCode.MOVE_END_OF_PAGE, KeyCode.MOVE_START_OF_LINE, KeyCode.MOVE_END_OF_LINE,
    )

    /**
     * Characters, space, enter and tab have positive codes; characters made of several code points and
     * emoji have none, so their key type counts too.
     */
    private fun editsOrMovesCursor(data: KeyData): Boolean = data.code > 0 || data.code in editingKeyCodes ||
        data.type == KeyType.CHARACTER || data.type == KeyType.NUMERIC

    override fun onInputKeyUp(data: KeyData) = activeState.batchEdit {
        val windowController = FlorisImeService.windowControllerOrNull() ?: return@batchEdit
        if (emojiSearch.isActive && handleEmojiSearchKey(data)) return@batchEdit
        // Any key other than backspace or undo makes the last autocorrection final; a new one may follow below.
        if (data.code != KeyCode.DELETE && data.code != KeyCode.UNDO) autocorrectUndoTracker.clearPending()
        when (data.code) {
            KeyCode.ARROW_DOWN,
            KeyCode.ARROW_LEFT,
            KeyCode.ARROW_RIGHT,
            KeyCode.ARROW_UP,
            KeyCode.MOVE_START_OF_PAGE,
            KeyCode.MOVE_END_OF_PAGE,
            KeyCode.MOVE_START_OF_LINE,
            KeyCode.MOVE_END_OF_LINE -> {
                editorInstance.massSelection.end()
                handleArrow(data.code)
            }
            KeyCode.CAPS_LOCK -> handleCapsLock()
            KeyCode.CHAR_WIDTH_SWITCHER -> handleCharWidthSwitch()
            KeyCode.CHAR_WIDTH_FULL -> handleCharWidthFull()
            KeyCode.CHAR_WIDTH_HALF -> handleCharWidthHalf()
            KeyCode.CLIPBOARD_CUT -> {
                forgetWordRevision()
                editorInstance.performClipboardCut()
            }
            KeyCode.CLIPBOARD_COPY -> editorInstance.performClipboardCopy()
            KeyCode.CLIPBOARD_PASTE -> {
                forgetWordRevision()
                editorInstance.performClipboardPaste()
            }
            KeyCode.CLIPBOARD_SELECT -> handleClipboardSelect()
            KeyCode.CLIPBOARD_SELECT_ALL -> editorInstance.performClipboardSelectAll()
            KeyCode.CLIPBOARD_CLEAR_HISTORY -> clipboardManager.clearHistory()
            KeyCode.CLIPBOARD_CLEAR_FULL_HISTORY -> clipboardManager.clearFullHistory()
            KeyCode.CLIPBOARD_CLEAR_PRIMARY_CLIP -> {
                if (prefs.clipboard.clearPrimaryClipAffectsHistoryIfUnpinned.get()) {
                    clipboardManager.primaryClip?.let { clipboardManager.deleteClip(it, onlyIfUnpinned = true) }
                }
                clipboardManager.updatePrimaryClip(null)
                appContext.showShortToastSync(R.string.clipboard__cleared_primary_clip)
            }
            KeyCode.TOGGLE_FLOATING_WINDOW -> windowController.actions.toggleFloatingWindow()
            KeyCode.TOGGLE_COMPACT_LAYOUT -> windowController.actions.toggleCompactLayout()
            KeyCode.COMPACT_LAYOUT_TO_LEFT -> windowController.actions.compactLayoutToLeft()
            KeyCode.COMPACT_LAYOUT_TO_RIGHT -> windowController.actions.compactLayoutToRight()
            KeyCode.TOGGLE_RESIZE_MODE -> windowController.editor.toggleEnabled()
            KeyCode.TOGGLE_VOICE_ONLY -> {
                // While the rewrite panel holds the bar back, voice-only is still on: the toggle returns to the
                // bar instead of turning voice-only off behind the user's back.
                val panelHoldsBar = isRewriteOptionsVisible && windowController.isVoiceOnlyRequested.value
                closePanelsForVoiceBar()
                if (!panelHoldsBar) windowController.actions.toggleVoiceOnly()
            }
            KeyCode.DELETE -> handleBackwardDelete(OperationUnit.CHARACTERS)
            KeyCode.DELETE_WORD -> handleBackwardDelete(OperationUnit.WORDS)
            KeyCode.ENTER -> handleEnter()
            KeyCode.FORWARD_DELETE -> handleForwardDelete(OperationUnit.CHARACTERS)
            KeyCode.FORWARD_DELETE_WORD -> handleForwardDelete(OperationUnit.WORDS)
            KeyCode.IME_SHOW_UI -> FlorisImeService.showUi()
            KeyCode.IME_HIDE_UI -> FlorisImeService.hideUi()
            KeyCode.IME_PREV_SUBTYPE -> subtypeManager.switchToPrevSubtype()
            KeyCode.IME_NEXT_SUBTYPE -> subtypeManager.switchToNextSubtype()
            KeyCode.IME_UI_MODE_TEXT -> activeState.imeUiMode = ImeUiMode.TEXT
            KeyCode.IME_UI_MODE_MEDIA -> {
                dictationFixController.interrupt()
                activeState.imeUiMode = ImeUiMode.MEDIA
            }
            KeyCode.IME_UI_MODE_CLIPBOARD -> {
                dictationFixController.interrupt()
                activeState.imeUiMode = ImeUiMode.CLIPBOARD
            }
            KeyCode.VOICE_INPUT -> {
                isRewriteOptionsVisible = false
                activeState.isActionsOverflowVisible = false
                FlorisImeService.handleVoiceInputAction()
            }
            KeyCode.KANA_SWITCHER -> handleKanaSwitch()
            KeyCode.KANA_HIRA -> handleKanaHira()
            KeyCode.KANA_KATA -> handleKanaKata()
            KeyCode.KANA_HALF_KATA -> handleKanaHalfKata()
            KeyCode.LANGUAGE_SWITCH -> handleLanguageSwitch()
            KeyCode.REDO -> {
                forgetWordRevision()
                editorInstance.performRedo()
            }
            KeyCode.SETTINGS -> {
                dictationFixController.interrupt()
                FlorisImeService.launchSettings()
            }
            KeyCode.SHIFT -> handleShiftUp(data)
            KeyCode.SPACE -> handleSpace(data)
            KeyCode.SYSTEM_INPUT_METHOD_PICKER -> {
                dictationFixController.interrupt()
                InputMethodUtils.showImePicker(appContext)
            }
            KeyCode.SHOW_SUBTYPE_PICKER -> {
                dictationFixController.interrupt()
                appContext.keyboardManager.value.activeState.isSubtypeSelectionVisible = true
            }
            KeyCode.SYSTEM_PREV_INPUT_METHOD -> FlorisImeService.switchToPrevInputMethod()
            KeyCode.SYSTEM_NEXT_INPUT_METHOD -> FlorisImeService.switchToNextInputMethod()
            KeyCode.TOGGLE_SMARTBAR_VISIBILITY -> {
                // The offer lives in the smartbar; hiding the bar must not bring a stale chip back later.
                dictationFixController.interrupt()
                scope.launch {
                    prefs.smartbar.enabled.let { it.set(!it.get()) }
                }
            }
            KeyCode.TOGGLE_ACTIONS_OVERFLOW -> {
                isRewriteOptionsVisible = false
                dictationFixController.interrupt()
                activeState.isActionsOverflowVisible = !activeState.isActionsOverflowVisible
            }
            KeyCode.TOGGLE_ACTIONS_EDITOR -> {
                dictationFixController.interrupt()
                activeState.isActionsEditorVisible = !activeState.isActionsEditorVisible
            }
            KeyCode.AI_REWRITE -> {
                activeState.isActionsOverflowVisible = false
                dictationFixController.interrupt()
                isRewriteOptionsVisible = !isRewriteOptionsVisible
            }
            KeyCode.TOGGLE_INCOGNITO_MODE -> {
                // Nothing may be learned in incognito, so the fix flow ends in every state.
                dictationFixController.abort()
                scope.launch { handleToggleIncognitoMode() }
            }
            KeyCode.TOGGLE_AUTOCORRECT -> scope.launch { handleToggleAutocorrect() }
            KeyCode.UNDO -> {
                nlpManager.cancelWordRevision()
                if (!handleUndoLastAutocorrect()) {
                    forgetWordRevision()
                    editorInstance.performUndo()
                }
            }
            KeyCode.VIEW_CHARACTERS -> activeState.keyboardMode = KeyboardMode.CHARACTERS
            KeyCode.VIEW_NUMERIC -> activeState.keyboardMode = KeyboardMode.NUMERIC
            KeyCode.VIEW_NUMERIC_ADVANCED -> activeState.keyboardMode = KeyboardMode.NUMERIC_ADVANCED
            KeyCode.VIEW_PHONE -> activeState.keyboardMode = KeyboardMode.PHONE
            KeyCode.VIEW_PHONE2 -> activeState.keyboardMode = KeyboardMode.PHONE2
            KeyCode.VIEW_SYMBOLS -> activeState.keyboardMode = KeyboardMode.SYMBOLS
            KeyCode.VIEW_SYMBOLS2 -> activeState.keyboardMode = KeyboardMode.SYMBOLS2
            else -> {
                if (activeState.imeUiMode == ImeUiMode.MEDIA) {
                    nlpManager.autoCommitCandidateFor(editorInstance.activeContent)?.let {
                        commitCandidate(it, origin = CandidateCommitOrigin.AUTO_COMMIT)
                    }
                    val text = data.asString(isForDisplay = false)
                    TapTrail.clear()
                    TypingSpeedMetrics.recordTextInput(text)
                    editorInstance.commitText(text)
                    return@batchEdit
                }
                when (activeState.keyboardMode) {
                    KeyboardMode.NUMERIC,
                    KeyboardMode.NUMERIC_ADVANCED,
                    KeyboardMode.PHONE,
                    KeyboardMode.PHONE2 -> when (data.type) {
                        KeyType.CHARACTER,
                        KeyType.NUMERIC -> {
                            val text = data.asString(isForDisplay = false)
                            TapTrail.clear()
                            TypingSpeedMetrics.recordTextInput(text)
                            editorInstance.commitText(text)
                        }
                        else -> when (data.code) {
                            KeyCode.PHONE_PAUSE,
                            KeyCode.PHONE_WAIT -> {
                                val text = data.asString(isForDisplay = false)
                                TapTrail.clear()
                                editorInstance.commitText(text)
                            }
                        }
                    }
                    else -> when (data.type) {
                        KeyType.CHARACTER, KeyType.NUMERIC ->{
                            val text = data.asString(isForDisplay = false)
                            if (AutocorrectTriggerPolicy.isTrigger(text)) {
                                nlpManager.autoCommitCandidateFor(editorInstance.activeContent, trigger = text)?.let {
                                    commitCandidate(it, origin = CandidateCommitOrigin.AUTO_COMMIT)
                                }
                                TapTrail.clear()
                            } else if (!TapTrail.isWordText(text)) {
                                TapTrail.clear()
                            }
                            TypingSpeedMetrics.recordTextInput(text)
                            editorInstance.commitChar(text)
                        }
                        else -> {
                            flogError(LogTopic.KEY_EVENTS) { "Received unknown key: $data" }
                        }
                    }
                }
                if (activeState.inputShiftState != InputShiftState.CAPS_LOCK && !inputEventDispatcher.isPressed(KeyCode.SHIFT)) {
                    activeState.inputShiftState = InputShiftState.UNSHIFTED
                }
            }
        }
    }

    override fun onInputKeyCancel(data: KeyData) {
        when (data.code) {
            KeyCode.ARROW_DOWN,
            KeyCode.ARROW_LEFT,
            KeyCode.ARROW_RIGHT,
            KeyCode.ARROW_UP,
            KeyCode.MOVE_START_OF_PAGE,
            KeyCode.MOVE_END_OF_PAGE,
            KeyCode.MOVE_START_OF_LINE,
            KeyCode.MOVE_END_OF_LINE -> {
                editorInstance.massSelection.end()
            }
            KeyCode.SHIFT -> handleShiftCancel()
        }
    }

    override fun onInputKeyRepeat(data: KeyData) {
        FlorisImeService.inputFeedbackController()?.keyRepeatedAction(data)
        // A held key goes through emoji search like a tap does, so a held arrow closes the search before it moves
        if (emojiSearch.isActive && handleEmojiSearchKey(data)) return
        when (data.code) {
            KeyCode.ARROW_DOWN,
            KeyCode.ARROW_LEFT,
            KeyCode.ARROW_RIGHT,
            KeyCode.ARROW_UP,
            KeyCode.MOVE_START_OF_PAGE,
            KeyCode.MOVE_END_OF_PAGE,
            KeyCode.MOVE_START_OF_LINE,
            KeyCode.MOVE_END_OF_LINE -> handleArrow(data.code)
            else -> onInputKeyUp(data)
        }
    }

    private fun reevaluateDebugFlags() {
        val devtoolsEnabled = prefs.devtools.enabled.get()
        activeState.batchEdit {
            activeState.debugShowDragAndDropHelpers = devtoolsEnabled && prefs.devtools.showDragAndDropHelpers.get()
        }
    }

    fun onHardwareKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (emojiSearch.isActive && handleEmojiSearchHardwareKey(keyCode, event)) {
            emojiSearchHardwareKeys.markConsumed(keyCode)
            return true
        }
        when (keyCode) {
            KeyEvent.KEYCODE_SPACE -> {
                handleHardwareKeyboardSpace()
                return true
            }
            KeyEvent.KEYCODE_ENTER -> {
                handleEnter()
                return true
            }
            KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT -> {
                inputEventDispatcher.sendDown(TextKeyData.SHIFT)
                return true
            }
            else -> return false
        }
    }

    fun onHardwareKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (emojiSearchHardwareKeys.releaseKey(keyCode)) {
            return true
        }
        when (keyCode) {
            KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT -> {
                inputEventDispatcher.sendUp(TextKeyData.SHIFT)
                return true
            }
            else -> return false
        }
    }

    private fun emojiSearchHardwareKeyAction(keyCode: Int, event: KeyEvent?): EmojiSearchHardwareKeyAction {
        return EmojiSearchHardwareKeyAction.of(
            keyCode = keyCode,
            unicodeChar = event?.unicodeChar ?: 0,
            isShortcut = event != null && (event.isCtrlPressed || event.isMetaPressed),
            isModifierOrSystem = KeyEvent.isModifierKey(keyCode) || event?.isSystem == true,
        )
    }

    /**
     * Sends physical keyboard input to the emoji search query, the same way as on-screen keys, and returns true if
     * the app must not receive the key.
     */
    private fun handleEmojiSearchHardwareKey(keyCode: Int, event: KeyEvent?): Boolean {
        val action = emojiSearchHardwareKeyAction(keyCode, event)
        when (action) {
            EmojiSearchHardwareKeyAction.TYPE -> {
                event?.unicodeChar?.let { emojiSearch.type(String(Character.toChars(it))) }
            }
            EmojiSearchHardwareKeyAction.DELETE -> emojiSearch.deleteBackward()
            EmojiSearchHardwareKeyAction.SPACE -> emojiSearch.type(" ")
            EmojiSearchHardwareKeyAction.ENTER -> emojiSearch.topResult?.let { commitEmojiFromSearch(it) }
            EmojiSearchHardwareKeyAction.IGNORE, EmojiSearchHardwareKeyAction.PASS -> Unit
            EmojiSearchHardwareKeyAction.CLOSE -> {
                emojiSearch.stop()
                reevaluateInputShiftState()
            }
        }
        return action.consumesKey
    }

    inner class KeyboardManagerResources {
        val composers = MutableStateFlow<Map<ExtensionComponentName, Composer>>(emptyMap())
        val currencySets = MutableStateFlow<Map<ExtensionComponentName, CurrencySet>>(emptyMap())
        val layouts = MutableStateFlow<Map<LayoutType, Map<ExtensionComponentName, LayoutArrangementComponent>>>(emptyMap())
        val popupMappings = MutableStateFlow<Map<ExtensionComponentName, PopupMappingComponent>>(emptyMap())
        val punctuationRules = MutableStateFlow<Map<ExtensionComponentName, PunctuationRule>>(emptyMap())
        val subtypePresets = MutableStateFlow<List<SubtypePreset>>(emptyList())

        val anyChangedVersion = MutableStateFlow(0)

        init {
            extensionManager.keyboardExtensions.collectIn(scope) { keyboardExtensions ->
                parseKeyboardExtensions(keyboardExtensions)
            }
        }

        private fun parseKeyboardExtensions(keyboardExtensions: List<KeyboardExtension>) {
            val localComposers = mutableMapOf<ExtensionComponentName, Composer>()
            val localCurrencySets = mutableMapOf<ExtensionComponentName, CurrencySet>()
            val localLayouts = mutableMapOf<LayoutType, MutableMap<ExtensionComponentName, LayoutArrangementComponent>>()
            val localPopupMappings = mutableMapOf<ExtensionComponentName, PopupMappingComponent>()
            val localPunctuationRules = mutableMapOf<ExtensionComponentName, PunctuationRule>()
            val localSubtypePresets = mutableListOf<SubtypePreset>()
            for (layoutType in LayoutType.entries) {
                localLayouts[layoutType] = mutableMapOf()
            }
            for (keyboardExtension in keyboardExtensions) {
                keyboardExtension.composers.forEach { composer ->
                    localComposers[ExtensionComponentName(keyboardExtension.meta.id, composer.id)] = composer
                }
                keyboardExtension.currencySets.forEach { currencySet ->
                    localCurrencySets[ExtensionComponentName(keyboardExtension.meta.id, currencySet.id)] = currencySet
                }
                keyboardExtension.layouts.forEach { (type, layoutComponents) ->
                    for (layoutComponent in layoutComponents) {
                        localLayouts[LayoutType.entries.first { it.id == type }]!![ExtensionComponentName(keyboardExtension.meta.id, layoutComponent.id)] = layoutComponent
                    }
                }
                keyboardExtension.popupMappings.forEach { popupMapping ->
                    localPopupMappings[ExtensionComponentName(keyboardExtension.meta.id, popupMapping.id)] = popupMapping
                }
                keyboardExtension.punctuationRules.forEach { punctuationRule ->
                    localPunctuationRules[ExtensionComponentName(keyboardExtension.meta.id, punctuationRule.id)] = punctuationRule
                }
                localSubtypePresets.addAll(keyboardExtension.subtypePresets)
            }
            localSubtypePresets.sortBy { it.locale.displayName() }
            for (languageCode in listOf("en-CA", "en-AU", "en-UK", "en-US")) {
                val index: Int = localSubtypePresets.indexOfFirst { it.locale.languageTag() == languageCode }
                if (index > 0) {
                    localSubtypePresets.add(0, localSubtypePresets.removeAt(index))
                }
            }
            subtypePresets.value = localSubtypePresets
            composers.value = localComposers
            currencySets.value = localCurrencySets
            layouts.value = localLayouts
            popupMappings.value = localPopupMappings
            punctuationRules.value = localPunctuationRules
            anyChangedVersion.update { it + 1 }
        }
    }

    private inner class ComputingEvaluatorImpl(
        override val version: Int,
        override val keyboard: Keyboard,
        override val editorInfo: FlorisEditorInfo,
        override val state: KeyboardState,
        override val subtype: Subtype,
    ) : ComputingEvaluator {

        override fun context(): Context = appContext

        val androidKeyguardManager = context().systemService(AndroidKeyguardManager::class)

        override fun displayLanguageNamesIn(): DisplayLanguageNamesIn {
            return prefs.localization.displayLanguageNamesIn.get()
        }

        override fun evaluateEnabled(data: KeyData): Boolean {
            return when (data.code) {
                KeyCode.CLIPBOARD_COPY,
                KeyCode.CLIPBOARD_CUT -> {
                    state.isSelectionMode && editorInfo.isRichInputEditor
                }
                KeyCode.CLIPBOARD_PASTE -> {
                    !androidKeyguardManager.let { it.isDeviceLocked || it.isKeyguardLocked }
                        && clipboardManager.canBePasted(clipboardManager.primaryClip)
                }
                KeyCode.CLIPBOARD_CLEAR_PRIMARY_CLIP -> {
                    clipboardManager.canBePasted(clipboardManager.primaryClip)
                }
                KeyCode.CLIPBOARD_SELECT_ALL -> {
                    editorInfo.isRichInputEditor
                }
                KeyCode.TOGGLE_INCOGNITO_MODE -> when (prefs.suggestion.incognitoMode.get()) {
                    IncognitoMode.FORCE_OFF, IncognitoMode.FORCE_ON -> false
                    IncognitoMode.DYNAMIC_ON_OFF -> !editorInfo.imeOptions.flagNoPersonalizedLearning
                }
                KeyCode.LANGUAGE_SWITCH -> {
                    subtypeManager.subtypes.size > 1
                }
                else -> true
            }
        }

        override fun evaluateVisible(data: KeyData): Boolean {
            return when (data.code) {
                KeyCode.IME_UI_MODE_TEXT,
                KeyCode.IME_UI_MODE_MEDIA -> {
                    val tempUtilityKeyAction = when {
                        prefs.keyboard.utilityKeyEnabled.get() -> prefs.keyboard.utilityKeyAction.get()
                        else -> UtilityKeyAction.DISABLED
                    }
                    when (tempUtilityKeyAction) {
                        UtilityKeyAction.DISABLED,
                        UtilityKeyAction.SWITCH_LANGUAGE,
                        UtilityKeyAction.SWITCH_KEYBOARD_APP -> false
                        UtilityKeyAction.SWITCH_TO_EMOJIS -> true
                        UtilityKeyAction.DYNAMIC_SWITCH_LANGUAGE_EMOJIS -> !shouldShowLanguageSwitch()
                    }
                }
                KeyCode.LANGUAGE_SWITCH -> {
                    val tempUtilityKeyAction = when {
                        prefs.keyboard.utilityKeyEnabled.get() -> prefs.keyboard.utilityKeyAction.get()
                        else -> UtilityKeyAction.DISABLED
                    }
                    when (tempUtilityKeyAction) {
                        UtilityKeyAction.DISABLED,
                        UtilityKeyAction.SWITCH_TO_EMOJIS -> false
                        UtilityKeyAction.SWITCH_LANGUAGE,
                        UtilityKeyAction.SWITCH_KEYBOARD_APP -> true
                        UtilityKeyAction.DYNAMIC_SWITCH_LANGUAGE_EMOJIS -> shouldShowLanguageSwitch()
                    }
                }
                else -> true
            }
        }

        override fun isSlot(data: KeyData): Boolean {
            return CurrencySet.isCurrencySlot(data.code)
        }

        override fun slotData(data: KeyData): KeyData? {
            return subtypeManager.getCurrencySet(subtype).getSlot(data.code)
        }

        fun asSmartbarQuickActionsEvaluator(): ComputingEvaluatorImpl {
            return ComputingEvaluatorImpl(
                version = version,
                keyboard = SmartbarQuickActionsKeyboard,
                editorInfo = editorInfo,
                state = state,
                subtype = Subtype.DEFAULT,
            )
        }
    }
}
