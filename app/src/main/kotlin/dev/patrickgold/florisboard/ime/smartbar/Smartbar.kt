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

package dev.patrickgold.florisboard.ime.smartbar

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.patrickgold.florisboard.R
import dev.patrickgold.florisboard.app.FlorisPreferenceStore
import dev.patrickgold.florisboard.app.OwnkeyBrand
import dev.patrickgold.florisboard.ime.keyboard.FlorisImeSizing
import dev.patrickgold.florisboard.ime.nlp.NlpInlineAutofill
import dev.patrickgold.florisboard.ime.smartbar.quickaction.QuickAction
import dev.patrickgold.florisboard.ime.smartbar.quickaction.QuickActionButtonAspectRatio
import dev.patrickgold.florisboard.ime.smartbar.quickaction.QuickActionButton
import dev.patrickgold.florisboard.ime.smartbar.quickaction.QuickActionsRow
import dev.patrickgold.florisboard.ime.smartbar.quickaction.ToggleOverflowPanelAction
import dev.patrickgold.florisboard.ime.text.dictation.AudioSessionOwner
import dev.patrickgold.florisboard.ime.text.dictation.AudioSessionPhase
import dev.patrickgold.florisboard.ime.text.key.KeyCode
import dev.patrickgold.florisboard.ime.theme.FlorisImeUi
import dev.patrickgold.florisboard.audioLevelHistorySampler
import dev.patrickgold.florisboard.audioSessionCoordinator
import dev.patrickgold.florisboard.keyboardManager
import dev.patrickgold.florisboard.llmRewriteManager
import dev.patrickgold.florisboard.nlpManager
import dev.patrickgold.florisboard.voiceRewriteUiController
import dev.patrickgold.florisboard.voxtralDictationManager
import dev.patrickgold.jetpref.datastore.model.collectAsState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.florisboard.lib.android.AndroidVersion
import org.florisboard.lib.compose.horizontalTween
import org.florisboard.lib.compose.verticalTween
import org.florisboard.lib.compose.stringRes
import org.florisboard.lib.snygg.ui.SnyggBox
import org.florisboard.lib.snygg.ui.SnyggColumn
import org.florisboard.lib.snygg.ui.SnyggIcon
import org.florisboard.lib.snygg.ui.SnyggIconButton
import org.florisboard.lib.snygg.ui.SnyggRow

const val AnimationDuration = OwnkeyBrand.MotionStandardMillis

val VerticalEnterTransition = EnterTransition.verticalTween(AnimationDuration)
val VerticalExitTransition = ExitTransition.verticalTween(AnimationDuration)

private val HorizontalEnterTransition = EnterTransition.horizontalTween(AnimationDuration)
private val HorizontalExitTransition = ExitTransition.horizontalTween(AnimationDuration)

private val NoEnterTransition = EnterTransition.horizontalTween(0)
private val NoExitTransition = ExitTransition.horizontalTween(0)

private val AnimationTween = tween<Float>(AnimationDuration)
private val NoAnimationTween = tween<Float>(0)

@Composable
fun Smartbar() {
    val prefs by FlorisPreferenceStore
    val smartbarEnabled by prefs.smartbar.enabled.collectAsState()
    val extendedActionsPlacement by prefs.smartbar.extendedActionsPlacement.collectAsState()

    AnimatedVisibility(
        visible = smartbarEnabled,
        enter = VerticalEnterTransition,
        exit = VerticalExitTransition,
    ) {
        when (extendedActionsPlacement) {
            // Keep the legacy overlay preference from drawing expanded actions over the host app.
            ExtendedActionsPlacement.ABOVE_CANDIDATES,
            ExtendedActionsPlacement.OVERLAY_APP_UI -> {
                SnyggColumn(FlorisImeUi.Smartbar.elementName) {
                    SmartbarSecondaryRow()
                    SmartbarMainRow()
                }
            }

            ExtendedActionsPlacement.BELOW_CANDIDATES -> {
                SnyggColumn(FlorisImeUi.Smartbar.elementName) {
                    SmartbarMainRow()
                    SmartbarSecondaryRow()
                }
            }
        }
    }
}

@Composable
private fun SmartbarMainRow(
    modifier: Modifier = Modifier,
) {
    val prefs by FlorisPreferenceStore
    val context = LocalContext.current
    val keyboardManager by context.keyboardManager()
    val nlpManager by context.nlpManager()
    val scope = rememberCoroutineScope()

    val inlineSuggestions by NlpInlineAutofill.suggestions.collectAsState()
    LaunchedEffect(inlineSuggestions) {
        nlpManager.autoExpandCollapseSmartbarActions(null, inlineSuggestions)
    }
    val shouldShowInlineSuggestionsUi = AndroidVersion.ATLEAST_API30_R && inlineSuggestions.isNotEmpty()

    val smartbarLayout by prefs.smartbar.layout.collectAsState()
    val flipToggles by prefs.smartbar.flipToggles.collectAsState()
    val sharedActionsExpanded by nlpManager.sharedActionsExpandedFlow.collectAsState()
    val extendedActionsExpanded by prefs.smartbar.extendedActionsExpanded.collectAsState()
    val actionArrangement by prefs.smartbar.actionArrangement.collectAsState()

    val shouldAnimate by prefs.smartbar.sharedActionsExpandWithAnimation.collectAsState()

    val stickyAction = actionArrangement.stickyAction
    val isVoiceStickyAction = stickyAction is QuickAction.InsertKey &&
        stickyAction.data.code == KeyCode.VOICE_INPUT

    // The single audio session decides the dictation recording row. Voice rewrite never renders
    // here: the rewrite panel owns its recording, so the row's controls always mean dictation.
    val audioSessionCoordinator by context.audioSessionCoordinator()
    val audioLevelHistorySampler by context.audioLevelHistorySampler()
    val voxtralDictationManager by context.voxtralDictationManager()
    val audioSession by remember(audioSessionCoordinator) {
        audioSessionCoordinator.state
            .map { it?.copy(measuredLevel = 0f) }
            .distinctUntilChanged()
    }.collectAsState(initial = audioSessionCoordinator.state.value?.copy(measuredLevel = 0f))
    // Kept as State and read only inside the waveform's draw pass, so the twenty samples a second
    // published while recording redraw one canvas instead of recomposing the whole smartbar.
    val audioLevels = audioLevelHistorySampler.state.collectAsState()
    var recordingNowMs by remember { mutableLongStateOf(0L) }
    val recordingRowState = voiceRecordingRowState(
        session = audioSession,
        nowMs = recordingNowMs,
    )
    LaunchedEffect(audioSession?.sessionId, audioSession?.phase) {
        recordingNowMs = System.currentTimeMillis()
        // Only a dictation session drives this row's timer; the rewrite panel keeps its own clock,
        // so a voice-rewrite recording must not recompose the smartbar four times a second.
        while (
            audioSession?.owner == AudioSessionOwner.DICTATION &&
            audioSession?.phase == AudioSessionPhase.RECORDING
        ) {
            recordingNowMs = System.currentTimeMillis()
            delay(250L)
        }
    }
    val recordingActions = remember(voxtralDictationManager) {
        object : VoiceRecordingRowActions {
            override fun onPauseOrResume() = voxtralDictationManager.togglePauseResume()
            override fun onCancel() = voxtralDictationManager.cancelDictation()
            override fun onStop() = voxtralDictationManager.stopAndInsertTranscript()
        }
    }

    // While the AI rewrite panel is open the panel owns the editor's next action: suggestions and
    // the voice key are hidden, and the key slot holds the panel's single close affordance.
    // Closing cancels any voice-rewrite session and the preset flow explicitly, so no recorder or
    // provider job can outlive the panel even for the frame before it leaves the composition.
    val rewritePanelVisible = keyboardManager.isRewriteOptionsVisible
    val dictationFixController = remember(context) {
        (context.applicationContext as dev.patrickgold.florisboard.FlorisApplication).dictationFixController.value
    }
    // Only the two strip-relevant phases are observed, so preview updates while a word is retyped
    // never recompose the smartbar.
    fun phaseOf(state: dev.patrickgold.florisboard.ime.text.dictation.dictionary.DictationFixState): Int = when (state) {
        is dev.patrickgold.florisboard.ime.text.dictation.dictionary.DictationFixState.Offered -> 1
        is dev.patrickgold.florisboard.ime.text.dictation.dictionary.DictationFixState.Choosing -> 2
        else -> 0
    }
    // Seeded from the current state, so a recreated composition never flashes the wrong strip.
    val dictationFixPhase by remember(dictationFixController) {
        dictationFixController.state.map(::phaseOf).distinctUntilChanged()
    }.collectAsState(initial = phaseOf(dictationFixController.state.value))
    val dictationFixOffered = dictationFixPhase == 1
    val dictationFixChoosing = dictationFixPhase == 2
    val voiceRewriteUiController by context.voiceRewriteUiController()
    val llmRewriteManager by context.llmRewriteManager()
    val closeRewritePanel = remember(voiceRewriteUiController, llmRewriteManager) {
        {
            voiceRewriteUiController.dismissPanel()
            llmRewriteManager.closeOptions()
        }
    }

    @Composable
    fun SharedActionsToggle() {
        SnyggIconButton(
            elementName = FlorisImeUi.SmartbarSharedActionsToggle.elementName,
            onClick = {
                if (/* was */ sharedActionsExpanded) {
                    keyboardManager.activeState.isActionsOverflowVisible = false
                }
                nlpManager.setSharedActionsExpanded(!sharedActionsExpanded)
            },
            modifier = Modifier.sizeIn(maxHeight = FlorisImeSizing.smartbarHeight).aspectRatio(1f)
        ) {
            val transition = updateTransition(sharedActionsExpanded, label = "sharedActionsExpandedToggleBtn")
            val rotation by transition.animateFloat(
                transitionSpec = {
                    if (shouldAnimate) AnimationTween else NoAnimationTween
                },
                label = "rotation",
            ) {
                if (it) 180f else 0f
            }
            val arrowIcon = if (flipToggles) {
                ImageVector.vectorResource(id = R.drawable.ic_hero_chevron_left)
            } else {
                ImageVector.vectorResource(id = R.drawable.ic_hero_chevron_right)
            }
            val incognitoIcon = ImageVector.vectorResource(id = R.drawable.ic_incognito)
            val incognitoDisplayMode = prefs.keyboard.incognitoDisplayMode.collectAsState()
            val isIncognitoMode = keyboardManager.activeState.isIncognitoMode
            val icon = if (isIncognitoMode) {
                when (incognitoDisplayMode.value) {
                    IncognitoDisplayMode.REPLACE_SHARED_ACTIONS_TOGGLE -> incognitoIcon
                    IncognitoDisplayMode.DISPLAY_BEHIND_KEYBOARD -> arrowIcon
                }
            } else {
                arrowIcon
            }
            SnyggIcon(
                modifier = Modifier.rotate(if (incognitoDisplayMode.value == IncognitoDisplayMode.DISPLAY_BEHIND_KEYBOARD) rotation else 0f),
                imageVector = icon,
                contentDescription = stringRes(
                    if (sharedActionsExpanded) R.string.ime__toolbar__hide_actions else R.string.ime__toolbar__show_actions
                ),
            )
        }
    }

    @Composable
    fun RowScope.CenterContent() {
        val expanded = sharedActionsExpanded && smartbarLayout == SmartbarLayout.SUGGESTIONS_ACTIONS_SHARED
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
        ) {
            val activeRecordingRow = recordingRowState
            if (activeRecordingRow != null) {
                VoiceRecordingRowContent(
                    state = activeRecordingRow,
                    levels = audioLevels,
                    actions = recordingActions,
                    modifier = Modifier.fillMaxSize(),
                )
                return@Box
            }
            // Suggestions are replaced by the panel title, but an expanded shared-actions row is
            // still the user's toolbar and its toggle keeps working while the panel is open.
            if (rewritePanelVisible && !expanded) {
                RewritePanelSmartbarTitle(modifier = Modifier.fillMaxSize())
                return@Box
            }
            // Right after dictation inserted text there is no composing word, so the strip offers
            // the fix instead of predictions; the first keystroke brings the predictions back. The
            // offer is short-lived and explicit, so it also takes the expanded toolbar's place.
            if (dictationFixOffered) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    dev.patrickgold.florisboard.ime.text.dictation.dictionary.DictationFixChip()
                }
                return@Box
            }
            if (dictationFixChoosing && !expanded) {
                dev.patrickgold.florisboard.ime.text.dictation.dictionary.DictationFixSmartbarTitle(
                    modifier = Modifier.fillMaxSize(),
                )
                return@Box
            }
            val enterTransition = if (shouldAnimate) HorizontalEnterTransition else NoEnterTransition
            val exitTransition = if (shouldAnimate) HorizontalExitTransition else NoExitTransition
            this@CenterContent.AnimatedVisibility(
                visible = !expanded,
                enter = enterTransition,
                exit = exitTransition,
            ) {
                if (shouldShowInlineSuggestionsUi) {
                    InlineSuggestionsUi(inlineSuggestions)
                } else {
                    CandidatesRow()
                }
            }
            this@CenterContent.AnimatedVisibility(
                visible = expanded,
                enter = enterTransition,
                exit = exitTransition,
            ) {
                QuickActionsRow(
                    FlorisImeUi.SmartbarSharedActionsRow.elementName,
                    modifier = modifier.fillMaxSize(),
                )
            }
            if (isVoiceStickyAction && !rewritePanelVisible) {
                VoiceSmartbarOverlay(modifier = Modifier.align(Alignment.Center))
            }
        }
    }

    @Composable
    fun ExtendedActionsToggle() {
        SnyggIconButton(
            FlorisImeUi.SmartbarExtendedActionsToggle.elementName,
            onClick = {
                if (/* was */ extendedActionsExpanded) {
                    keyboardManager.activeState.isActionsOverflowVisible = false
                }
                scope.launch {
                    prefs.smartbar.extendedActionsExpanded.set(!extendedActionsExpanded)
                }
            },
            modifier = Modifier.sizeIn(maxHeight = FlorisImeSizing.smartbarHeight).aspectRatio(1f)
        ) {
            // Single chevron: points down (⌄) when the action pill is expanded, up (⌃) when
            // minimized, matching the target design.
            SnyggIcon(
                FlorisImeUi.SmartbarExtendedActionsToggle.elementName,
                imageVector = if (extendedActionsExpanded) {
                    ImageVector.vectorResource(id = R.drawable.ic_hero_chevron_down)
                } else {
                    ImageVector.vectorResource(id = R.drawable.ic_hero_chevron_up)
                },
                contentDescription = stringRes(
                    if (extendedActionsExpanded) R.string.ime__toolbar__hide_actions else R.string.ime__toolbar__show_actions
                ),
            )
        }
    }

    @Composable
    fun StickyAction() {
        val evaluator by keyboardManager.activeSmartbarEvaluator.collectAsState()

        val activeRecordingRow = recordingRowState
        if (activeRecordingRow != null) {
            // The sticky dictation-key position becomes the stop (or, while transcribing, cancel)
            // action for dictation, so the control exists regardless of the configured arrangement.
            VoiceRecordingStickyAction(
                state = activeRecordingRow,
                actions = recordingActions,
            )
            return
        }
        if (rewritePanelVisible) {
            RewritePanelCloseAction(onClose = closeRewritePanel)
            return
        }

        val action = when {
            actionArrangement.stickyAction != null -> {
                actionArrangement.stickyAction
            }

            smartbarLayout == SmartbarLayout.SUGGESTIONS_ACTIONS_SHARED && sharedActionsExpanded -> {
                ToggleOverflowPanelAction
            }

            else -> null
        }

        if (action != null) {
            QuickActionButton(
                action = action,
                evaluator = evaluator,
            )
        } else {
            Spacer(
                modifier = Modifier
                    .aspectRatio(QuickActionButtonAspectRatio),
            )
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(FlorisImeSizing.smartbarHeight),
    ) {
        val horizontalPadding = if (smartbarLayout == SmartbarLayout.SUGGESTIONS_ACTIONS_EXTENDED) {
            extendedActionRowEdgePadding(
                width = maxWidth,
                smartbarHeight = FlorisImeSizing.smartbarHeight,
                actionCount = actionArrangement.dynamicActions.size + 1,
            )
        } else {
            0.dp
        }

        SnyggRow(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = horizontalPadding),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when (smartbarLayout) {
                SmartbarLayout.SUGGESTIONS_ONLY -> {
                    // The fix offer and chooser title live in the centre content, so they need the
                    // same route as recording and the rewrite panel in the single-row layouts.
                    if (recordingRowState != null || rewritePanelVisible || dictationFixOffered || dictationFixChoosing) {
                        CenterContent()
                        StickyAction()
                    } else if (shouldShowInlineSuggestionsUi) {
                        InlineSuggestionsUi(inlineSuggestions)
                    } else {
                        CandidatesRow()
                    }
                }

                SmartbarLayout.ACTIONS_ONLY -> {
                    if (recordingRowState != null || rewritePanelVisible || dictationFixOffered || dictationFixChoosing) {
                        CenterContent()
                        StickyAction()
                    } else if (shouldShowInlineSuggestionsUi) {
                        InlineSuggestionsUi(inlineSuggestions)
                    } else {
                        QuickActionsRow(FlorisImeUi.SmartbarSharedActionsRow.elementName)
                    }
                }

                SmartbarLayout.SUGGESTIONS_ACTIONS_SHARED -> {
                    if (!flipToggles) {
                        SharedActionsToggle()
                        CenterContent()
                        StickyAction()
                    } else {
                        StickyAction()
                        CenterContent()
                        SharedActionsToggle()
                    }
                }

                SmartbarLayout.SUGGESTIONS_ACTIONS_EXTENDED -> {
                    if (!flipToggles) {
                        ExtendedActionsToggle()
                        CenterContent()
                        StickyAction()
                    } else {
                        StickyAction()
                        CenterContent()
                        ExtendedActionsToggle()
                    }
                }
            }
        }
    }
}

private fun extendedActionRowEdgePadding(
    width: Dp,
    smartbarHeight: Dp,
    actionCount: Int,
): Dp {
    val visibleActionCount = actionCount
        .coerceAtMost((width / (smartbarHeight * QuickActionButtonAspectRatio)).toInt())
        .coerceAtLeast(1)
    val actionWidth = smartbarHeight * QuickActionButtonAspectRatio
    val freeWidth = (width - actionWidth * visibleActionCount).coerceAtLeast(0.dp)
    return freeWidth / (visibleActionCount + 1)
}

@Composable
private fun SmartbarSecondaryRow(modifier: Modifier = Modifier) {
    val prefs by FlorisPreferenceStore
    val smartbarLayout by prefs.smartbar.layout.collectAsState()
    val extendedActionsExpanded by prefs.smartbar.extendedActionsExpanded.collectAsState()

    // The action pill (rounded background, side margins, border) is drawn by QuickActionsRow
    // via the `smartbar-extended-actions-row` Snygg element. We must NOT paint a full-width
    // backdrop in the same color here, or it masks the pill's rounded corners and margins,
    // making it read as a flat edge-to-edge bar.

    if (smartbarLayout == SmartbarLayout.SUGGESTIONS_ACTIONS_EXTENDED && extendedActionsExpanded) {
        QuickActionsRow(
            FlorisImeUi.SmartbarExtendedActionsRow.elementName,
            modifier = modifier
                .fillMaxWidth()
                .height(FlorisImeSizing.smartbarSecondaryActionRowHeight),
        )
    }
}
